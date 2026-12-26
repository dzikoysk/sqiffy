package com.dzikoysk.sqiffy.migrator

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.changelog.Enums
import com.dzikoysk.sqiffy.changelog.Version
import com.dzikoysk.sqiffy.dsl.eq
import com.dzikoysk.sqiffy.dsl.like
import com.dzikoysk.sqiffy.transaction.JdbiTransaction
import org.jdbi.v3.core.Handle
import org.slf4j.event.Level

private const val VERSION_KEY = "version"
private const val CHANGESET_KEY_PREFIX = "changeset:"

/** The current version and per-file checksums share one metadata table. */
internal class ChangelogHistory(
    private val database: SqiffyDatabase<*>,
    private val metadataTable: SqiffyMetadataTable
) {

    fun ensureTable(handle: Handle) {
        val query = database.sqlSchemeGenerator.createTable(
            name = metadataTable.getName(),
            properties = metadataTable.getColumns().map { it.getPropertyData() },
            enums = Enums()
        )
        database.logger.log(Level.DEBUG, query)
        handle.execute(query)
    }

    fun currentVersion(handle: Handle): Version? {
        val versions = database.with(JdbiTransaction(handle)).select(metadataTable)
            .slice(metadataTable.value)
            .where { metadataTable.key eq VERSION_KEY }
            .toList { it[metadataTable.value] }
            .distinct()
        check(versions.size <= 1) { "Multiple versions recorded in ${metadataTable.getName()}" }
        return versions.firstOrNull()
    }

    fun recordVersion(handle: Handle, current: Version?, latest: Version) {
        if (current == null) {
            insert(handle, VERSION_KEY, latest)
        } else {
            database.with(JdbiTransaction(handle))
                .update(metadataTable) { it[metadataTable.value] = latest }
                .where { metadataTable.key eq VERSION_KEY }
                .execute()
        }
    }

    fun loadApplied(handle: Handle): MutableMap<String, String> =
        database.with(JdbiTransaction(handle)).select(metadataTable)
            .where { metadataTable.key like "$CHANGESET_KEY_PREFIX%" }
            .map { it[metadataTable.key].removePrefix(CHANGESET_KEY_PREFIX) to it[metadataTable.value.nullable()].orEmpty() }
            .toMap(mutableMapOf())

    fun record(handle: Handle, path: String, checksum: String) =
        insert(handle, CHANGESET_KEY_PREFIX + path, checksum)

    private fun insert(handle: Handle, key: String, value: String) {
        database.with(JdbiTransaction(handle)).insert(metadataTable) {
            it[metadataTable.key] = key
            it[metadataTable.value] = value
        }.execute()
    }

}
