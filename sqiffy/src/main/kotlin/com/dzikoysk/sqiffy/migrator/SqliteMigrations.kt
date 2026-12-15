package com.dzikoysk.sqiffy.migrator

import com.dzikoysk.sqiffy.changelog.Change
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.INVALID_VIEW_COUNT
import com.dzikoysk.sqiffy.changelog.SqliteSchema
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator.toQuoted
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import java.sql.Connection
import org.jdbi.v3.core.Handle

// Unlike schema changes, this connection setting survives a rollback.
internal fun <T> Connection.withSqliteAlterMode(block: () -> T): T =
    createStatement().use { statement ->
        val previous = statement.executeQuery("PRAGMA legacy_alter_table").use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
        if (previous != 0) statement.execute("PRAGMA legacy_alter_table=OFF")
        try {
            block()
        } finally {
            statement.execute("PRAGMA legacy_alter_table=$previous")
        }
    }

internal fun <T> Handle.sqliteMigration(block: (Handle) -> T): T {
    check(!isInTransaction) { "A SQLite migration needs its own transaction" }
    execute("PRAGMA foreign_keys=OFF")
    try {
        return inTransaction<T, Exception> { handle ->
            val result = handle.connection.withSqliteAlterMode { block(handle) }
            val violation = handle.select("PRAGMA foreign_key_check").map { row, _ ->
                "${row.getString(1)} row ${row.getString(2)} references ${row.getString(3)}"
            }.findFirst()
            check(violation.isEmpty) { "SQLite foreign key violation: ${violation.get()}" }
            result
        }
    } finally {
        execute("PRAGMA foreign_keys=ON")
    }
}

internal fun Handle.verifySchema(schema: SqliteSchema) {
    for (table in schema.values) {
        val sql = select("SELECT sql FROM sqlite_schema WHERE type='table' AND name=?", table.name)
            .mapTo(String::class.java).firstOrNull()
        check(sql?.substringAfter('(') == "${table.definition})") {
            "SQLite table ${table.name} differs from its recorded version. Inspect the file before running repairSchema."
        }
        for (index in table.indices) {
            val actual = select("SELECT sql FROM sqlite_schema WHERE type='index' AND tbl_name=? AND name=?", table.name, index.name)
                .mapTo(String::class.java).firstOrNull()
            check(actual == table.index(index).query) { "Missing or incompatible SQLite index ${index.name}" }
        }
    }
}

internal fun Handle.applySqliteChanges(changes: List<Change>, previous: SqliteSchema, schema: SqliteSchema) {
    val dependencies = mutableListOf<String>()
    val drops = schema.entries.associateBy { it.value.drop }
    var rebuilt = false
    for (change in changes) {
        drops[change]?.let { (source, table) ->
            rebuilt = true
            val managed = previous.getValue(source).indices.map { it.name }
            select("""
                SELECT CASE WHEN type='index' THEN name END, sql FROM sqlite_schema
                WHERE tbl_name=? AND type IN ('index','trigger') AND sql IS NOT NULL
            """.trimIndent(), table.name)
                .map { row, _ -> row.getString(1) to row.getString(2) }.list()
                .filterNot { it.first in managed }
                .forEach { dependencies.add(it.second) }
        }
        execute(change.query)
    }
    if (rebuilt) {
        check(select(INVALID_VIEW_COUNT).mapTo(Int::class.java).one() == 0) { "Invalid SQLite view after table rebuild" }
    }
    dependencies.forEach { sql -> connection.createStatement().use { it.execute(sql) } }
}

/** Rebuild the recorded version of a legacy Sqiffy-managed SQLite file after checking its columns. */
fun SqliteDatabase.repairSchema(changeLog: Changelog, metadataTable: SqiffyMetadataTable = SqiffyMetadataTable()) {
    val plan = requireNotNull(changeLog.sqlitePlan) { "Generate the changelog for SQLite before repairing the schema" }
    getJdbi().useHandle<Exception> { handle ->
        handle.sqliteMigration { transaction ->
            val version = transaction.select("SELECT value FROM ${metadataTable.getName().toQuoted()} WHERE key='version'")
                .mapTo(String::class.java).one()
            val schema = plan.schemaAt(version)
            val repairs = schema.values.flatMap { table ->
                val columns = transaction.select("SELECT name FROM pragma_table_xinfo(?)", table.name).mapTo(String::class.java).list()
                check(columns.toSet() == table.columns.toSet()) { "Unexpected columns in ${table.name}, refusing to rebuild" }
                table.rebuild(columns, repair = true)
            }
            transaction.applySqliteChanges(repairs, schema, schema)
            transaction.verifySchema(schema)
        }
    }
}
