package com.dzikoysk.sqiffy.migrator

import com.dzikoysk.sqiffy.SqiffyLogger
import com.dzikoysk.sqiffy.changelog.Change
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.INVALID_VIEW_COUNT
import com.dzikoysk.sqiffy.changelog.SqliteSchema
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import java.sql.Connection
import org.jdbi.v3.core.Handle
import org.slf4j.event.Level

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

internal fun <T> Handle.sqliteMigration(
    changed: (T) -> Boolean = { true },
    block: (Handle) -> T
): T {
    check(!isInTransaction) { "A SQLite migration needs its own transaction" }
    execute("PRAGMA foreign_keys=OFF")
    try {
        return inTransaction<T, Exception> { handle ->
            val result = handle.connection.withSqliteAlterMode { block(handle) }
            if (!changed(result)) return@inTransaction result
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
        check(select(table.schemaMismatch).mapTo(Int::class.java).one() == 0) {
            val names = table.indices.joinToString { it.name }
            "SQLite table ${table.name} or its indexes [$names] differ from the recorded version. Inspect the file before running repairSchema."
        }
    }
}

internal fun Handle.applySqliteChanges(
    changes: List<Change>,
    previous: SqliteSchema,
    schema: SqliteSchema,
    logger: SqiffyLogger
) {
    val dependencies = mutableListOf<String>()
    val drops = schema.entries.associateBy { it.value.drop }
    for (change in changes) {
        drops[change]?.let { (source, table) ->
            val before = previous.getValue(source)
            val temporary = select("SELECT name FROM sqlite_temp_schema WHERE type='trigger' AND tbl_name=? COLLATE NOCASE", table.name)
                .mapTo(String::class.java).firstOrNull()
            check(temporary == null) { "Remove temporary trigger $temporary before rebuilding ${table.name}" }
            val objects = select("SELECT sql FROM sqlite_schema WHERE tbl_name=? COLLATE NOCASE AND ${before.externalObjects}", table.name)
            dependencies.addAll(objects.mapTo(String::class.java).list())
        }
        logger.log(Level.DEBUG, change.query)
        execute(change.query)
    }
    check(select(INVALID_VIEW_COUNT).mapTo(Int::class.java).one() == 0) { "Invalid SQLite view after migration" }
    dependencies.forEach { sql -> connection.createStatement().use { it.execute(sql) } }
}

/** Rebuild the recorded version of a legacy Sqiffy-managed SQLite file after checking its columns. */
fun SqliteDatabase.repairSchema(changeLog: Changelog, metadataTable: SqiffyMetadataTable = SqiffyMetadataTable()) {
    val plan = requireNotNull(changeLog.sqlitePlan) { "Generate the changelog for SQLite before repairing the schema" }
    getJdbi().useHandle<Exception> { handle ->
        handle.sqliteMigration { transaction ->
            val version = checkNotNull(ChangelogHistory(this, metadataTable).currentVersion(transaction)) {
                "Cannot repair a SQLite database without a recorded version"
            }
            val schema = plan.schemaAt(version)
            val repairs = schema.values.flatMap { table ->
                val columns = transaction.select("SELECT name FROM pragma_table_xinfo(?)", table.name).mapTo(String::class.java).list()
                check(columns.toSet() == table.columns.keys) { "Unexpected columns in ${table.name}, refusing to rebuild" }
                val unique = transaction.select("SELECT name FROM pragma_index_list(?, 'main') WHERE origin='u'", table.name)
                check(unique.mapTo(String::class.java).firstOrNull() == null) {
                    "Cannot repair ${table.name} without losing an inline UNIQUE constraint"
                }
                table.rebuild(table, repair = true)
            }
            transaction.applySqliteChanges(repairs, schema, schema, logger)
            transaction.verifySchema(schema)
        }
    }
}
