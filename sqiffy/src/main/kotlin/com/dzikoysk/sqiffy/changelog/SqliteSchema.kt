package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.literal
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.toQuoted
import com.dzikoysk.sqiffy.changelog.generator.dialects.sqliteTimeFunction
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.*

class SqliteMigrationPlan internal constructor(private val schemas: Map<Version, SqliteSchema>) {

    internal fun schemaAt(version: Version): SqliteSchema =
        checkNotNull(schemas[version]) {
            "SQLite version '$version' is missing from this changelog. Supply the complete migration history for this database."
        }

    /** Static scripts cannot capture and replay arbitrary SQL for external schema objects. */
    fun liquibaseStatements(version: SchemeChange): List<String> {
        val schema = schemaAt(version.version)
        val previous = schemas.entries.lastOrNull { it.key < version.version }?.value.orEmpty()
        val guards = schema.mapNotNull { (source, table) ->
            if (table.drop !in version.changes) return@mapNotNull null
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
            version.changes.mapTo(this) { it.query }
            add("INSERT INTO sqiffy_schema_check $INVALID_VIEW_COUNT")
            add("INSERT INTO sqiffy_schema_check SELECT count(*) FROM pragma_foreign_key_check")
            add("DROP TABLE sqiffy_schema_check")
            add("PRAGMA defer_foreign_keys=OFF")
        }
    }
}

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
    fun guardColumnChanges(removed: List<String>, previous: SqliteTable): List<Change> = buildList {
        val reason = "Check views, triggers and external indexes before changing $name ${removed.joinToString()}".trimEnd()
        add(Change("begin-column-check-$name", "SAVEPOINT sqiffy_column_check"))
        removed.forEachIndexed { index, column ->
            add(Change("probe-$name.$column", SqliteSchemeGenerator.renameColumn(name, column, "__sqiffy_probe_column_$index")))
        }
        // Wildcards, natural joins and positional trigger writes can depend on the table shape alone.
        add(Change("probe-table-$name", SqliteSchemeGenerator.renameTable(name, "__sqiffy_probe_table")))
        addAll(guard(reason, """
            SELECT count(*) FROM (SELECT * FROM sqlite_schema UNION ALL SELECT * FROM sqlite_temp_schema)
            WHERE (type='view' OR ${previous.externalObjects}) AND (
                instr(sql, '__sqiffy_probe_column_') > 0
                OR (instr(sql, '__sqiffy_probe_table') > 0 AND (
                    instr(replace(upper(sql), 'COUNT(*)', ''), '*') > 0 OR instr(upper(sql), 'NATURAL') > 0
                    OR (type='trigger' AND upper(sql) GLOB '*INTO*__SQIFFY_PROBE_TABLE*')
                ))
            )
            UNION ALL SELECT legacy_alter_table FROM pragma_legacy_alter_table
        """.trimIndent()))
        add(Change("undo-column-check-$name", "ROLLBACK TO sqiffy_column_check"))
        add(Change("finish-column-check-$name", "RELEASE sqiffy_column_check"))
    }

    private fun rowId(names: Set<String>): String =
        listOf("rowid", "_rowid_", "oid").firstOrNull { alias -> names.none { it.equals(alias, ignoreCase = true) } }
            ?: error("Cannot preserve the rowid of $name because all SQLite aliases are shadowed")

    fun rebuild(before: SqliteTable, existing: Map<String, PropertyData> = before.columns, repair: Boolean = false): List<Change> = buildList {
        val table = name.toQuoted()
        val target = temporary.toQuoted()
        val common = columns.values.filter { it.name in existing }
        require(common.isNotEmpty()) { "Cannot migrate $name without any retained columns" }

        add(Change("prepare-$name", "CREATE TABLE $target ($definition)"))
        // External-content FTS indexes can reference implicit rowids, including gaps left by deletes.
        val copy = linkedMapOf<String, String>()
        fun sourceId() = rowId(before.columns.keys + existing.keys)
        val serial = common.singleOrNull(PropertyData::isSerial)
        if (serial == null) {
            copy[rowId(columns.keys)] = sourceId()
        } else if (!existing.getValue(serial.name).isSerial) {
            // A generated key aliases rowid. Changing row identity requires a manual migration.
            addAll(guard(
                "Converting $name.${serial.name} would change rowids",
                "SELECT 1 FROM $table WHERE ${sourceId()} IS NOT ${serial.name.toQuoted()} LIMIT 1"
            ))
        }
        common.forEach {
            val column = it.name.toQuoted()
            val converting = repair || existing.getValue(it.name).type != it.type
            copy[column] = when {
                !converting -> column
                it.type == BINARY -> "CAST($column AS BLOB)"
                it.type == TEXT || it.type == VARCHAR || it.type == CHAR -> "CAST($column AS TEXT)"
                it.type == TIMESTAMP || it.type == DATE || it.type == DATETIME -> "${it.type.sqliteTimeFunction()}($column)"
                it.type == INT || it.type == LONG || it.isSerial ->
                    "CASE WHEN typeof($column)='text' THEN sqiffy_integer($column) ELSE $column END"
                it.type == DECIMAL || it.type == NUMERIC ->
                    "CASE WHEN typeof($column)='real' THEN sqiffy_real_text($column) ELSE CAST($column AS TEXT) END"
                else -> column
            }
        }
        add(Change("copy-$name", "INSERT INTO $target (${copy.keys.joinToString()}) SELECT ${copy.values.joinToString()} FROM $table"))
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

// Asking SQLite for the view's columns forces it to resolve underlying tables and columns.
internal const val INVALID_VIEW_COUNT = """
    SELECT count(*) FROM sqlite_schema AS s WHERE s.type='view'
    AND NOT EXISTS (SELECT 1 FROM pragma_table_info(s.name, 'main'))
"""

internal fun sqliteSchema(states: List<TableAnalysisState>, version: Version): SqliteSchema =
    states.associate { state ->
        val properties = state.properties.associateBy { it.name }
        require(properties.size == state.properties.size) { "Duplicate column in ${state.tableName}" }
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

internal fun SqliteSchema.changesFrom(previous: SqliteSchema, versions: Map<String, DefinitionVersionData>): List<Change> = buildList {
    // Let SQLite rewrite references across tables before replacing any of them.
    val retainedColumns = mutableMapOf<String, Map<String, PropertyData>>()
    val temporaryKeys = mutableSetOf<Pair<String, String>>()
    for ((source, table) in this@changesFrom) {
        val before = previous[source] ?: continue
        val version = versions[source] ?: continue
        val removesKey = version.constraints.any {
            it.type == ConstraintType.PRIMARY_KEY && it.definitionType == ConstraintDefinitionType.REMOVE_CONSTRAINT
        }
        require(!removesKey || table.columns.values.none(PropertyData::isSerial)) {
            "SQLite cannot drop the primary key while keeping a generated key in ${table.name}"
        }
        if (before.name != table.name) {
            add(Change("rename-table-${before.name}", SqliteSchemeGenerator.renameTable(before.name, table.name)))
        }

        val operations = version.properties
        val retained = before.columns.toMutableMap()
        val removed = mutableListOf<String>()
        val renames = mutableListOf<Change>()
        fun rename(from: String, to: String) {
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
        if (removed.isNotEmpty() || operations.any { it.operation == ADD }) {
            addAll(table.guardColumnChanges(removed, before))
        }
        addAll(renames)

        retainedColumns[source] = retained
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
            column.enumDefinition?.versions.orEmpty().any { it.version == table.version }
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
        (before.indices - table.indices).mapTo(this) {
            Change("remove-index-${it.name}", SqliteSchemeGenerator.removeIndex(table.name, it.name))
        }
        (table.indices - before.indices).mapTo(this, table::index)
    }
}

private fun PropertyData.canAddInPlace(): Boolean =
    !isSerial && !rawDefault && (nullable || (default != null && default != NULL_VALUE))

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
