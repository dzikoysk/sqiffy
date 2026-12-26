package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.literal
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.toQuoted
import com.dzikoysk.sqiffy.changelog.generator.dialects.sqliteTimeFunction
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.*
import java.util.NavigableMap

class SqliteMigrationPlan internal constructor(private val schemas: NavigableMap<Version, SqliteSchema>) {

    internal fun schemaAt(version: Version): SqliteSchema =
        checkNotNull(schemas[version]) {
            "SQLite version '$version' is missing from this changelog. Supply the complete migration history for this database."
        }

    /** Static scripts cannot capture and replay arbitrary SQL for external schema objects. */
    fun liquibaseStatements(version: SchemeChange): List<String> {
        val schema = schemaAt(version.version)
        val previous = schemas.lowerEntry(version.version)?.value.orEmpty()
        val pending = schema.filterValues { it.drop in version.changes }.toMutableMap()
        val guards = pending.keys.map { source ->
            val before = previous.getValue(source)
            val name = before.name.literal()
            """
                INSERT INTO sqiffy_schema_check
                ${before.schemaMismatch}
                UNION ALL
                SELECT count(*) FROM sqlite_schema WHERE tbl_name=$name COLLATE NOCASE AND ${before.externalObjects}
                UNION ALL
                SELECT count(*) FROM sqlite_temp_schema WHERE type='trigger' AND tbl_name=$name COLLATE NOCASE
                UNION ALL
                SELECT count(*) FROM sqlite_schema AS s, pragma_foreign_key_list(s.name) AS fk
                    WHERE s.type='table' AND fk."table"=$name COLLATE NOCASE AND fk.on_delete <> 'NO ACTION'
            """.trimIndent()
        }
        return buildList {
            add("PRAGMA defer_foreign_keys=ON")
            add("CREATE TEMP TABLE sqiffy_schema_check (violations INTEGER CHECK (violations = 0))")
            addAll(guards)
            // A self-reference or cycle still targets an old table during the copy. Give it a
            // unique key after native renames. The temporary index drops with the old table.
            val rebuilds = pending.entries.associateBy { it.value.prepare }
            val indexed = mutableSetOf<Pair<String, String>>()
            for (change in version.changes) {
                rebuilds[change]?.let { (source, table) ->
                    for (key in table.foreignKeys) {
                        val parent = pending[key.referenced.qualifiedName] ?: continue
                        if (indexed.add(parent.name to key.references)) {
                            add(SqliteSchemeGenerator.createUniqueIndex(parent.name, "__sqiffy_parent_${indexed.size}", listOf(key.references)))
                        }
                    }
                    pending.remove(source)
                }
                add(change.query)
            }
            addAll(schema.dependencyCheck())
            add("INSERT INTO sqiffy_schema_check SELECT count(*) FROM pragma_foreign_key_check")
            add("DROP TABLE sqiffy_schema_check")
            add("PRAGMA defer_foreign_keys=OFF")
        }
    }
}

private val rowIdAliases = listOf("rowid", "_rowid_", "oid")
private fun String.isRowIdAlias(): Boolean = lowercase() in rowIdAliases

internal class SqliteTable(
    val name: String,
    val columns: Map<String, PropertyData>,
    val indices: List<IndexData>,
    val foreignKeys: List<ForeignKey>,
    val version: Version,
    constraints: List<String>
) {
    private val columnSql = columns.mapValues { SqliteSchemeGenerator.column(it.value, version) }
    val definition = (columnSql.values + constraints).joinToString()
    private val temporary = "__sqiffy_$name"
    val prepare = Change("prepare-$name", "CREATE TABLE ${temporary.toQuoted()} ($definition)")
    val drop = Change("drop-$name", "DROP TABLE ${name.toQuoted()}")

    // A name-only comparison misses inline constraints and a different index under the same name.
    val schemaMismatch: String
        get() {
            val expected = listOf(create()) + indices.map(::index)
            return "SELECT count(*) <> ${expected.size} FROM sqlite_schema WHERE tbl_name=${name.literal()} " +
                "AND sql IN (${expected.joinToString { it.query.literal() }})"
        }

    val externalObjects: String
        get() {
            val managed = indices.joinToString { it.name.literal() }
            return "(type='trigger' OR (type='index' AND sql IS NOT NULL AND name NOT IN ($managed)))"
        }

    fun create(): Change =
        Change("create-table-$name", "CREATE TABLE ${name.toQuoted()} ($definition)")

    fun addColumn(column: PropertyData): Change =
        Change("create-column-$name.${column.name}", "ALTER TABLE ${name.toQuoted()} ADD COLUMN ${columnSql.getValue(column.name)}")

    fun index(index: IndexData): Change {
        val sql = when (index.type) {
            IndexType.INDEX -> SqliteSchemeGenerator.createIndex(name, index.name, index.columns)
            IndexType.UNIQUE_INDEX -> SqliteSchemeGenerator.createUniqueIndex(name, index.name, index.columns)
        }
        return Change("create-index-${index.name}", sql)
    }

    private fun guard(reason: String, violations: String): List<Change> = listOf(
        Change("prepare-check-$name", "CREATE TEMP TABLE sqiffy_check (n INTEGER CONSTRAINT ${reason.toQuoted()} CHECK (n = 0))"),
        Change("check-$name", "INSERT INTO sqiffy_check $violations"),
        Change("finish-check-$name", "DROP TABLE sqiffy_check")
    )

    // Let SQLite rewrite references inside a savepoint. After a drop it can silently read "missing" as a string.
    fun guardColumnChanges(removed: List<String>, previous: SqliteTable, changesRowIdAlias: Boolean): List<Change> = buildList {
        val reason = "Check views, triggers and external indexes before changing $name ${removed.joinToString()}".trimEnd()
        add(Change("begin-column-check-$name", "SAVEPOINT sqiffy_column_check"))
        // SQLite 3.54 rejects native renames of rowid aliases. Check all dependencies in that case.
        removed.filterNot { it.isRowIdAlias() }.forEachIndexed { index, column ->
            add(Change("probe-$name.$column", SqliteSchemeGenerator.renameColumn(name, column, "__sqiffy_probe_column_$index")))
        }
        // Wildcards, natural joins and positional trigger writes can depend on the table shape alone.
        add(Change("probe-table-$name", SqliteSchemeGenerator.renameTable(name, "__sqiffy_probe_table")))
        addAll(guard(reason, """
            SELECT count(*) FROM (SELECT * FROM sqlite_schema UNION ALL SELECT * FROM sqlite_temp_schema)
            WHERE (type='view' OR ${previous.externalObjects}) AND (
                instr(sql, '__sqiffy_probe_column_') > 0
                OR (instr(sql, '__sqiffy_probe_table') > 0 AND (
                    $changesRowIdAlias OR instr(replace(upper(sql), 'COUNT(*)', ''), '*') > 0 OR instr(upper(sql), 'NATURAL') > 0
                    OR (type='trigger' AND upper(sql) GLOB '*INTO*__SQIFFY_PROBE_TABLE*')
                ))
            )
            UNION ALL SELECT legacy_alter_table FROM pragma_legacy_alter_table
        """.trimIndent()))
        add(Change("undo-column-check-$name", "ROLLBACK TO sqiffy_column_check"))
        add(Change("finish-column-check-$name", "RELEASE sqiffy_column_check"))
    }

    // SQLite does not rewrite the content table or column names in FTS virtual table arguments.
    fun guardExternalSearch(condition: String = "1"): List<Change> {
        val spellings = listOf(name, name.replace("'", "''"), name.replace("\"", "\"\""), name.replace("`", "``"))
        val matches = spellings.distinct().joinToString(" OR ") { "instr(upper(sql), upper(${it.literal()})) > 0" }
        return guard("Review external FTS indexes before changing $name", """
            SELECT count(*) FROM (SELECT sql FROM sqlite_schema UNION ALL SELECT sql FROM sqlite_temp_schema)
            WHERE upper(sql) GLOB '*VIRTUAL*TABLE*USING*FTS*CONTENT*' AND ($matches) AND $condition
        """.trimIndent())
    }

    private fun rowId(names: Set<String>): String =
        rowIdAliases.firstOrNull { alias -> names.none { it.equals(alias, ignoreCase = true) } }
            ?: error("Cannot preserve the rowid of $name because all SQLite aliases are shadowed")

    fun rebuild(before: SqliteTable, existing: Map<String, PropertyData> = before.columns, repair: Boolean = false): List<Change> = buildList {
        val table = name.toQuoted()
        val target = temporary.toQuoted()
        val common = columns.values.filter { it.name in existing }
        require(common.isNotEmpty()) { "Cannot migrate $name without any retained columns" }

        add(prepare)
        // External-content FTS indexes can reference implicit rowids, including gaps left by deletes.
        val copy = linkedMapOf<String, String>()
        val conversions = mutableListOf<String>()
        fun sourceId() = rowId(before.columns.keys + existing.keys)
        if (common.none(PropertyData::isSerial)) {
            copy[rowId(columns.keys)] = sourceId()
        }
        common.forEach {
            val column = it.name.toQuoted()
            val converting = repair || existing.getValue(it.name).type != it.type
            if (converting) conversions.add("CAST(src.$column AS BLOB) IS NOT CAST(dst.$column AS BLOB)")
            val value = when {
                !converting -> column
                it.type == BINARY -> "CAST($column AS BLOB)"
                it.type == TEXT || it.type == VARCHAR || it.type == CHAR || it.type == UUID_TYPE -> "CAST($column AS TEXT)"
                it.type == TIMESTAMP || it.type == DATE || it.type == DATETIME -> "${it.type.sqliteTimeFunction()}($column)"
                it.type == INT || it.type == LONG || it.isSerial ->
                    "CASE WHEN typeof($column)='text' THEN sqiffy_integer($column) ELSE $column END"
                it.type == DECIMAL || it.type == NUMERIC ->
                    "CASE WHEN typeof($column)='real' THEN sqiffy_real_text($column) ELSE CAST($column AS TEXT) END"
                else -> column
            }
            // Repair cannot trust the recorded source type. Compare the exact value we will insert.
            if (converting && it.isSerial) {
                addAll(guard(
                    "Converting $name.${it.name} would change rowids",
                    "SELECT 1 FROM $table WHERE ${sourceId()} IS NOT $value LIMIT 1"
                ))
            }
            copy[column] = value
        }
        add(Change("copy-$name", "INSERT INTO $target (${copy.keys.joinToString()}) SELECT ${copy.values.joinToString()} FROM $table"))
        // FTS can go stale even with identical rowids, e.g. when "001" becomes 1.
        if (conversions.isNotEmpty()) {
            addAll(guardExternalSearch("""
                EXISTS (SELECT 1 FROM $table src JOIN $target dst ON src.${sourceId()} = dst.${rowId(columns.keys)}
                        WHERE ${conversions.joinToString(" OR ")})
            """.trimIndent()))
        }
        if (columns.values.any(PropertyData::isSerial)) {
            // Preserve the high water mark even if the largest ID was deleted.
            add(Change("sequence-$name", """
                UPDATE sqlite_sequence SET seq = max(seq, coalesce(
                    (SELECT seq FROM sqlite_sequence WHERE name = ${name.literal()}), 0
                )) WHERE name = ${temporary.literal()}
            """.trimIndent()))
        }
        add(drop)
        // Views briefly reference a missing table. Validate them after all replacements.
        add(Change("begin-replace-$name", "PRAGMA legacy_alter_table=ON"))
        add(Change("replace-$name", SqliteSchemeGenerator.renameTable(temporary, name)))
        add(Change("end-replace-$name", "PRAGMA legacy_alter_table=OFF"))
        this@SqliteTable.indices.forEach { add(index(it)) }
    }
}

internal typealias SqliteSchema = Map<String, SqliteTable>

// A native rename makes SQLite resolve views and trigger bodies against the final schema.
internal fun SqliteSchema.dependencyCheck(): List<String> {
    val table = values.firstOrNull() ?: return emptyList()
    return listOf(
        "SAVEPOINT sqiffy_dependency_check",
        SqliteSchemeGenerator.renameTable(table.name, "__sqiffy_dependency_probe"),
        "ROLLBACK TO sqiffy_dependency_check",
        "RELEASE sqiffy_dependency_check"
    )
}

internal fun sqliteSchema(states: List<TableAnalysisState>, version: Version): SqliteSchema {
    // SQLite resolves ASCII identifiers without regard to case. Tables and indexes share a namespace.
    val names = mutableSetOf<String>()
    return states.sortedBy { it.tableName }.associate { state ->
        for (name in listOf(state.tableName) + state.indices.map { it.name }) {
            require(names.add(name.sqliteIdentifier())) { "SQLite table or index $name already exists" }
        }
        val properties = state.properties.associateBy { it.name }
        require(properties.keys.map { it.sqliteIdentifier() }.distinct().size == state.properties.size) {
            "Duplicate column in ${state.tableName}"
        }
        val serial = properties.values.filter(PropertyData::isSerial)
        require(serial.size <= 1) { "SQLite supports only one generated key in ${state.tableName}" }
        require(serial.none { it.nullable }) { "SQLite generated keys cannot be nullable in ${state.tableName}" }
        for (index in state.indices) {
            for (column in index.columns) {
                require(column in properties) {
                    "Index ${index.name} references missing column ${state.tableName}.$column. Remove or replace the index in version $version."
                }
            }
        }
        val constraints = state.constraints.mapNotNull { key ->
            val clause = when (key) {
                is PrimaryKey -> {
                    for (name in key.on) {
                        val column = requireNotNull(properties[name]) { "Missing column $name in ${key.name}" }
                        require(!column.nullable) { "Primary key ${key.name} contains nullable column $name" }
                    }
                    if (serial.isNotEmpty()) {
                        require(key.on == listOf(serial.single().name)) { "SQLite's generated key must be the primary key in ${state.tableName}" }
                        return@mapNotNull null
                    }
                    "PRIMARY KEY (${key.on.joinToString { it.toQuoted() }})"
                }
                is ForeignKey -> {
                    val parent = states.single { it.source == key.referenced.qualifiedName }
                    require(key.on in properties && parent.properties.any { it.name == key.references }) {
                        "Missing column in ${key.name}"
                    }
                    "FOREIGN KEY (${key.on.toQuoted()}) REFERENCES ${parent.tableName.toQuoted()} (${key.references.toQuoted()})"
                }
            }
            "CONSTRAINT ${key.name.toQuoted()} $clause"
        }
        state.source to SqliteTable(
            state.tableName, properties, state.indices.toList(), state.constraints.filterIsInstance<ForeignKey>(),
            version, constraints
        )
    }
}

private fun String.sqliteIdentifier(): String =
    buildString { for (char in this@sqliteIdentifier) append(if (char in 'A'..'Z') char.lowercaseChar() else char) }

internal fun SqliteSchema.changesFrom(previous: SqliteSchema, versions: Map<String, DefinitionVersionData>): List<Change> = buildList {
    // Let SQLite rewrite references across tables before replacing any of them.
    val retainedColumns = mutableMapOf<String, Map<String, PropertyData>>()
    val temporaryKeys = mutableSetOf<Pair<String, String>>()
    // Keep the validated order for chained renames such as b -> c, a -> b.
    for ((source, version) in versions) {
        val before = previous[source] ?: continue
        val table = getValue(source)
        val removesKey = version.constraints.any {
            it.type == ConstraintType.PRIMARY_KEY && it.definitionType == ConstraintDefinitionType.REMOVE_CONSTRAINT
        }
        require(!removesKey || table.columns.values.none(PropertyData::isSerial)) {
            "SQLite cannot drop the primary key while keeping a generated key in ${table.name}"
        }
        val operations = version.properties
        val changesRowIdAlias = operations.any { (it.operation == ADD || it.operation == REMOVE) && it.name.isRowIdAlias() }
        if (before.name != table.name || changesRowIdAlias || operations.any { it.operation == RENAME || it.operation == REMOVE }) {
            addAll(before.guardExternalSearch())
        }
        if (before.name != table.name) {
            var from = before.name
            if (from.equals(table.name, ignoreCase = true)) {
                add(Change("prepare-rename-$from", SqliteSchemeGenerator.renameTable(from, "__sqiffy_rename")))
                from = "__sqiffy_rename"
            }
            add(Change("rename-table-${before.name}", SqliteSchemeGenerator.renameTable(from, table.name)))
        }

        val retained = before.columns.toMutableMap()
        val removed = mutableListOf<String>()
        val renames = mutableListOf<Change>()
        fun rename(from: String, to: String) {
            require(!from.isRowIdAlias() && !to.isRowIdAlias()) {
                "SQLite cannot rename ${table.name}.$from to $to using a rowid alias. Use a manual migration."
            }
            renames.add(Change("rename-column-${table.name}.$from", SqliteSchemeGenerator.renameColumn(table.name, from, to)))
        }
        for (operation in operations) {
            when (operation.operation) {
                REMOVE -> {
                    val original = retained.remove(operation.name) ?: continue
                    // Free the name for a later rename while keeping the old column available for dependency checks.
                    if (operations.any { it.operation == RENAME && it.rename.equals(operation.name, ignoreCase = true) }) {
                        temporaryKeys.add(source to original.name)
                        rename(operation.name, "__sqiffy_removed_${removed.size}")
                    }
                    removed.add(original.name)
                }
                RENAME -> {
                    val original = retained.remove(operation.name) ?: continue
                    retained[operation.rename] = original
                    rename(operation.name, operation.rename)
                }
                else -> Unit
            }
        }
        // A later rename or addition can reuse the name of a removed indexed column.
        for (index in before.indices) {
            val column = index.columns.firstOrNull { it in removed } ?: continue
            require(version.indices.any { it.operation == IndexDefinitionOperation.REMOVE_INDEX && it.name == index.name }) {
                "Remove or replace index ${index.name} when dropping ${table.name}.$column"
            }
        }
        if (removed.isNotEmpty() || operations.any { it.operation == ADD }) {
            addAll(table.guardColumnChanges(removed, before, changesRowIdAlias))
        }
        addAll(renames)

        retainedColumns[source] = retained
    }

    // Native column renames already rewrote existing indexes. Free moved names before creating any new indexes.
    val existingIndices = previous.mapValues { (source, before) ->
        val retained = retainedColumns[source] ?: return@mapValues before.indices
        val names = retained.entries.associate { (name, column) -> column.name to name }
        before.indices.map { index -> index.copy(columns = index.columns.map { names[it] ?: it }) }
    }
    for ((source, indices) in existingIndices) {
        val table = getValue(source)
        (indices - table.indices).mapTo(this) {
            Change("remove-index-${it.name}", SqliteSchemeGenerator.removeIndex(table.name, it.name))
        }
    }

    for (source in parentFirst()) {
        val table = getValue(source)
        val before = previous[source]
        if (before == null) {
            add(table.create())
            table.indices.mapTo(this, table::index)
            continue
        }

        val retained = retainedColumns[source] ?: before.columns
        val added = table.columns.values.filter { it.name !in retained }
        val version = versions[source]
        // Native renames already updated references, except when an old key was renamed out of the way.
        val enumChanged = before.columns.values.any { column ->
            column.type == ENUM && column.enumDefinition?.raw == false &&
                column.enumDefinition.versions.any { it.version == table.version }
        }
        val rebuild = enumChanged || retained.size != before.columns.size ||
            version?.properties.orEmpty().any { it.operation == RETYPE } ||
            !version?.constraints.isNullOrEmpty() ||
            before.foreignKeys.any { (it.referenced.qualifiedName to it.references) in temporaryKeys } ||
            added.any { !it.canAddInPlace() }

        if (rebuild) {
            addAll(table.rebuild(before, retained))
            continue
        }

        added.mapTo(this, table::addColumn)
        (table.indices - existingIndices.getValue(source)).mapTo(this, table::index)
    }
}

private fun PropertyData.canAddInPlace(): Boolean =
    !name.isRowIdAlias() && !isSerial && !rawDefault && (nullable || (default != null && default != NULL_VALUE))

// Liquibase enforces foreign keys during the copy. Install parent keys before copying dependent rows.
private fun SqliteSchema.parentFirst(): List<String> = buildList {
    val visited = mutableSetOf<String>()
    fun visit(source: String) {
        if (!visited.add(source)) return
        getValue(source).foreignKeys.forEach { visit(it.referenced.qualifiedName) }
        add(source)
    }
    keys.forEach(::visit)
}
