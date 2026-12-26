package com.dzikoysk.sqiffy.migrator

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.Version
import com.dzikoysk.sqiffy.dialect.Dialect
import com.dzikoysk.sqiffy.dsl.Column
import com.dzikoysk.sqiffy.dsl.Table
import java.math.BigInteger
import org.jdbi.v3.core.Handle
import org.slf4j.event.Level

class SqiffyMetadataTable(name: String = "sqiffy_metadata") : Table(name) {
    val key: Column<String> = text("key", "varchar(32)")
    val value: Column<String> = text("value", "text")
}

internal data class VersionCallback(
    val before: (() -> Unit)? = null,
    val after: (() -> Unit)? = null
)

class VersionCallbacks {
    internal val versionCallbacks = mutableMapOf<Version, VersionCallback>()
    fun before(version: Version, callback: () -> Unit): VersionCallbacks = also { versionCallbacks.merge(version, VersionCallback(before = callback)) { old, new -> old.copy(before = new.before) } }
    fun after(version: Version, callback: () -> Unit): VersionCallbacks = also { versionCallbacks.merge(version, VersionCallback(after = callback)) { old, new -> old.copy(after = new.after) } }
}

class SqiffyMigrator(
    private val changeLog: Changelog,
    private val metadataTable: SqiffyMetadataTable = SqiffyMetadataTable(),
    private val versionCallbacks: VersionCallbacks = VersionCallbacks(),
) : Migrator<List<Version>> {

    private val allChanges = changeLog.getAllChanges()

    init {
        // Preserve the deployed lexical order, but catch e.g. 1.0.10 before 1.0.9 across different tables.
        val numbers = Regex("[0-9]+")
        val previous = mutableMapOf<String, Pair<Version, BigInteger>>()
        for ((version) in allChanges) {
            for (part in numbers.findAll(version)) {
                val prefix = version.substring(0, part.range.first)
                val number = part.value.toBigInteger()
                val earlier = previous.put(prefix, version to number) ?: continue
                require(earlier.second <= number) {
                    "Conflicting lexicographic and numeric version order: '${earlier.first}' before '$version'. Zero-pad numeric components."
                }
            }
        }
    }

    override fun runMigrations(database: SqiffyDatabase<*>): List<Version> {
        require((changeLog.sqlitePlan != null) == (database.getDialect() == Dialect.SQLITE)) {
            "Generate the changelog for the target database dialect"
        }
        val history = ChangelogHistory(database, metadataTable)
        database.getJdbi().useHandle<Exception>(history::ensureTable)

        fun migrate(transaction: Handle): List<Version> {
            val currentVersion = history.currentVersion(transaction)
            database.logger.log(Level.INFO, "Current version of database scheme: $currentVersion")

            val currentIndex = currentVersion?.let { version ->
                allChanges.indexOfFirst { it.version == version }.also {
                    check(it >= 0) { "Recorded version '$version' is missing from this changelog. Supply the complete migration history." }
                }
            } ?: -1
            var previous = currentVersion?.let { changeLog.sqlitePlan?.schemaAt(it) }
            previous?.let { transaction.verifySchema(it) }
            val changesToApply = allChanges.drop(currentIndex + 1)

            if (changesToApply.isEmpty()) {
                database.logger.log(Level.INFO, "Database scheme is up to date")
                return emptyList()
            }

            database.logger.log(Level.INFO, "Changes to apply: ${changesToApply.joinToString(", ")}")

            val latestVersion = changesToApply.last().version

            database.logger.log(Level.INFO, "Latest version of database scheme: $latestVersion")

            changesToApply.forEach { (version, changes) ->
                database.logger.log(Level.INFO, "Applying changes for version $version")

                val callback = versionCallbacks.versionCallbacks[version]
                callback?.before?.invoke()

                val schema = changeLog.sqlitePlan?.schemaAt(version)
                if (schema != null) {
                    transaction.applySqliteChanges(changes, previous.orEmpty(), schema, database.logger)
                    previous = schema
                } else {
                    changes.forEach {
                        database.logger.log(Level.DEBUG, it.query)
                        transaction.execute(it.query)
                    }
                }

                callback?.after?.invoke()
            }

            previous?.let { transaction.verifySchema(it) }

            history.recordVersion(transaction, currentVersion, latestVersion)
            return changesToApply.map { it.version }
        }

        return when (database.getDialect()) {
            Dialect.SQLITE -> database.getJdbi().withHandle<List<Version>, Exception> { handle ->
                handle.sqliteMigration(changed = { it.isNotEmpty() }, block = ::migrate)
            }
            else -> database.getJdbi().inTransaction<List<Version>, Exception> { migrate(it) }
        }
    }

}
