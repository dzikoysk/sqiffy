package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.literal
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.toQuoted
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.*

class SqliteMigrationPlan internal constructor(internal val schemas: Map<Version, SqliteSchema>) {

    /** Static scripts cannot capture and replay arbitrary SQL for external schema objects. */
    fun liquibaseStatements(version: SchemeChange): List<String> {
        val schema = schemas.getValue(version.version)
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
        return listOf(
            "PRAGMA defer_foreign_keys=ON",
            "CREATE TEMP TABLE sqiffy_schema_check (violations INTEGER CHECK (violations = 0))"
        ) + guards + version.changes.map { it.query } + listOf(
            "INSERT INTO sqiffy_schema_check SELECT count(*) FROM pragma_foreign_key_check",
            "DROP TABLE sqiffy_schema_check",
            "PRAGMA defer_foreign_keys=OFF"
        )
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
    val replace = Change("replace-$name", SqliteSchemeGenerator.renameTable(temporary, name))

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
        if (properties.any { it.type == SERIAL || it.type == BIGSERIAL }) {
            // Preserve the high water mark even if the largest ID was deleted.
            add(Change("sequence-$name", """
                UPDATE sqlite_sequence SET seq = max(seq, coalesce(
                    (SELECT seq FROM sqlite_sequence WHERE name = ${name.literal()}), 0
                )) WHERE name = ${temporary.literal()}
            """.trimIndent()))
        }
        add(drop)
        add(replace)
        this@SqliteTable.indices.forEach { add(index(it)) }
    }
}

internal typealias SqliteSchema = Map<String, SqliteTable>

internal fun sqliteSchema(states: List<TableAnalysisState>, version: Version): SqliteSchema =
    states.associate { state ->
        val properties = state.properties.toList()
        val enums = Enums(availableEnums = {
            properties.mapNotNull { it.enumDefinition }.associate { enum ->
                enum.getMappedTypeDefinition() to EnumState(enum.name, enum.versions.filter { it.version <= version }.flatMap { it.values })
            }
        })
        val serial = properties.filter { it.type == SERIAL || it.type == BIGSERIAL }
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
        val removesKey = versions[source]?.constraints.orEmpty().any {
            it.type == ConstraintType.PRIMARY_KEY && it.definitionType == ConstraintDefinitionType.REMOVE_CONSTRAINT
        }
        require(!removesKey || table.properties.none { it.type == SERIAL || it.type == BIGSERIAL }) {
            "SQLite cannot drop the primary key while keeping a generated key in ${table.name}"
        }
        if (before.name != table.name) {
            add(Change("rename-table-${before.name}", SqliteSchemeGenerator.renameTable(before.name, table.name)))
        }
        versions[source]?.properties?.filter { it.operation == RENAME }?.forEach {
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
