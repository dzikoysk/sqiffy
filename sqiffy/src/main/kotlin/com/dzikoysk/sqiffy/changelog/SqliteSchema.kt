package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.literal
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.toQuoted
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
            val managed = before.indices.joinToString { it.name.literal() }
            val name = before.name.literal()
            """
                INSERT INTO sqiffy_schema_check
                SELECT count(*) FROM sqlite_schema WHERE tbl_name=$name AND
                    (type='trigger' OR (type='index' AND sql IS NOT NULL AND name NOT IN ($managed)))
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
            if (guards.isNotEmpty()) add("INSERT INTO sqiffy_schema_check $INVALID_VIEW_COUNT")
            add("INSERT INTO sqiffy_schema_check SELECT count(*) FROM pragma_foreign_key_check")
            add("DROP TABLE sqiffy_schema_check")
            add("PRAGMA defer_foreign_keys=OFF")
        }
    }
}

internal class SqliteTable(
    val name: String,
    val properties: List<PropertyData>,
    val indices: List<IndexData>,
    val definition: String
) {
    val columns = properties.map { it.name }
    private val temporary = "__sqiffy_$name"
    val drop = Change("drop-$name", "DROP TABLE ${name.toQuoted()}")

    fun create(): Change =
        Change("create-table-$name", "CREATE TABLE ${name.toQuoted()} ($definition)")

    fun index(index: IndexData): Change {
        val sql = when (index.type) {
            IndexType.INDEX -> SqliteSchemeGenerator.createIndex(name, index.name, index.columns)
            IndexType.UNIQUE_INDEX -> SqliteSchemeGenerator.createUniqueIndex(name, index.name, index.columns)
        }
        return Change("create-index-${index.name}", sql)
    }

    fun rebuild(existing: List<String>, repair: Boolean = false): List<Change> = buildList {
        val table = name.toQuoted()
        val target = temporary.toQuoted()
        val common = properties.filter { it.name in existing }
        require(common.isNotEmpty()) { "Cannot migrate $name without any retained columns" }

        add(Change("prepare-$name", "CREATE TABLE $target ($definition)"))
        val columns = common.joinToString { it.name.toQuoted() }
        val values = common.joinToString {
            val column = it.name.toQuoted()
            when {
                repair && it.type == TIMESTAMP -> "sqiffy_instant($column)"
                repair && (it.type == DECIMAL || it.type == NUMERIC) ->
                    "CASE WHEN typeof($column)='real' THEN sqiffy_real_text($column) ELSE $column END"
                else -> column
            }
        }
        add(Change("copy-$name", "INSERT INTO $target ($columns) SELECT $values FROM $table"))
        if (properties.any(PropertyData::isSerial)) {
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
        val properties = state.properties.toList()
        // Different tables can map separate enum histories to the same Kotlin type.
        val enumStates = properties.mapNotNull { it.enumDefinition }.associate { enum ->
            val values = enum.versions.filter { it.version <= version }.flatMap { it.values }
            enum.getMappedTypeDefinition() to EnumState(enum.name, values)
        }
        val enums = Enums(availableEnums = { enumStates })
        val serial = properties.filter(PropertyData::isSerial)
        require(serial.size <= 1) { "SQLite supports only one generated key in ${state.tableName}" }
        val columns = properties.map { SqliteSchemeGenerator.column(it, enums) }
        val constraints = state.constraints.mapNotNull { key ->
            val clause = when (key) {
                is PrimaryKey -> {
                    require(key.on.all { name -> properties.any { it.name == name } }) { "Missing column in ${key.name}" }
                    if (serial.isNotEmpty()) {
                        require(key.on == listOf(serial.single().name)) { "SQLite's generated key must be the primary key in ${state.tableName}" }
                        return@mapNotNull null
                    }
                    "PRIMARY KEY (${key.on.joinToString { it.toQuoted() }})"
                }
                is ForeignKey -> {
                    val parent = states.single { it.source == key.referenced.qualifiedName }
                    require(properties.any { it.name == key.on } && parent.properties.any { it.name == key.references }) {
                        "Missing column in ${key.name}"
                    }
                    "FOREIGN KEY (${key.on.toQuoted()}) REFERENCES ${parent.tableName.toQuoted()} (${key.references.toQuoted()})"
                }
            }
            "CONSTRAINT ${key.name.toQuoted()} $clause"
        }
        state.source to SqliteTable(state.tableName, properties, state.indices.toList(), (columns + constraints).joinToString())
    }

internal fun SqliteSchema.changesFrom(previous: SqliteSchema, versions: Map<String, DefinitionVersionData>): List<Change> = buildList {
    for ((source, table) in this@changesFrom) {
        val before = previous[source] ?: continue
        val version = versions[source] ?: continue
        val removesKey = version.constraints.any {
            it.type == ConstraintType.PRIMARY_KEY && it.definitionType == ConstraintDefinitionType.REMOVE_CONSTRAINT
        }
        require(!removesKey || table.properties.none(PropertyData::isSerial)) {
            "SQLite cannot drop the primary key while keeping a generated key in ${table.name}"
        }
        if (before.name != table.name) {
            add(Change("rename-table-${before.name}", SqliteSchemeGenerator.renameTable(before.name, table.name)))
        }
        version.properties.filter { it.operation == RENAME }.forEach {
            add(Change("rename-column-${table.name}.${it.name}", SqliteSchemeGenerator.renameColumn(table.name, it.name, it.rename)))
        }
    }

    for ((source, table) in this@changesFrom) {
        val before = previous[source]
        when {
            before == null -> {
                add(table.create())
                table.indices.forEach { add(table.index(it)) }
            }
            before.definition != table.definition -> {
                val retained = before.columns.toMutableList()
                for (property in versions[source]?.properties.orEmpty()) {
                    when (property.operation) {
                        RENAME -> retained.replaceAll { if (it == property.name) property.rename else it }
                        REMOVE -> retained.remove(property.name)
                        else -> Unit
                    }
                }
                addAll(table.rebuild(retained))
            }
            else -> {
                (before.indices - table.indices).forEach {
                    add(Change("remove-index-${it.name}", SqliteSchemeGenerator.removeIndex(table.name, it.name)))
                }
                (table.indices - before.indices).forEach { add(table.index(it)) }
            }
        }
    }
}
