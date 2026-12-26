package com.dzikoysk.sqiffy.e2e

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.table
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import kotlin.reflect.KClass

internal fun SqiffyDatabase<*>.sql(vararg statements: String) {
    getJdbi().useHandle<Exception> { handle ->
        statements.forEach { handle.execute(it) }
    }
}

internal fun staffRoleDefinition(): KClass<*> {
    @EnumDefinition(name = "staff_role", mappedTo = "com.dzikoysk.sqiffy.api.Role", value = [
        EnumVersion(version = "1.0.0", values = ["ADMIN", "USER", "MODERATOR", "SPECTATOR"])
    ])
    class StaffRoleDefinition
    return StaffRoleDefinition::class
}

internal fun changelog(vararg versions: DefinitionVersion): Changelog =
    ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(table("Test", *versions)))

internal fun SqliteDatabase.applyLiquibaseVersion(changes: Changelog, version: String) {
    val plan = requireNotNull(changes.sqlitePlan)
    val change = changes.getAllChanges().single { it.version == version }
    getJdbi().useTransaction<Exception> { tx ->
        plan.liquibaseStatements(change).forEach { tx.execute(it) }
    }
}

internal fun items(vararg indices: Index) =
    DefinitionVersion(
        version = "1", name = "items", indices = arrayOf(*indices),
        properties = arrayOf(Property(name = "id", type = DataType.INT), Property(name = "title", type = DataType.TEXT))
    )

internal fun removeTitle(vararg indices: Index) =
    DefinitionVersion(
        version = "2", indices = arrayOf(*indices),
        properties = arrayOf(Property(operation = PropertyDefinitionOperation.REMOVE, name = "title"))
    )

internal fun testUpgrade(first: DefinitionVersion, second: DefinitionVersion, test: (SqliteDatabase, () -> Unit) -> Unit) {
    val changes = changelog(first, second)
    for (liquibase in listOf(false, true)) {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first)))
            test(db) {
                if (liquibase) db.applyLiquibaseVersion(changes, "2")
                else db.runMigrations(SqiffyMigrator(changes))
            }
        }
    }
}
