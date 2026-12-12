package com.dzikoysk.sqiffy.e2e

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.LiquibaseMigrator
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.migrator.repairSchema
import com.dzikoysk.sqiffy.shared.createHikariDataSource
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import com.dzikoysk.sqiffy.shared.createTestDatabaseFile
import com.zaxxer.hikari.HikariDataSource
import java.time.Instant
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

@Definition([
    DefinitionVersion(
        version = "1.0.0",
        name = "guild_memberships",
        properties = [
            Property(name = "userId", type = DataType.LONG),
            Property(name = "guildId", type = DataType.INT)
        ],
        constraints = [
            Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk_membership", on = ["userId"]),
            Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk_member_user", on = ["userId"], referenced = UserDefinition::class, references = "id"),
            Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk_member_guild", on = ["guildId"], referenced = GuildDefinition::class, references = "id")
        ]
    ),
    DefinitionVersion(
        version = "1.0.1",
        properties = [Property(name = "note", type = DataType.TEXT, nullable = true)]
    )
])
internal object GuildMembershipDefinition

internal class SqliteMigrationTest {
    private val tables = listOf(UserDefinition::class, GuildDefinition::class)
    private val uuid = "00000000-0000-0000-0000-000000000001"

    private fun SqiffyDatabase<*>.sql(vararg statements: String) {
        getJdbi().useHandle<Exception> { handle ->
            statements.forEach { handle.execute(it) }
        }
    }

    private fun assertMigrationPragmas(pool: HikariDataSource) {
        // Inspect the single pooled connection before another Jdbi checkout can re-enable foreign keys.
        pool.connection.use { connection ->
            connection.createStatement().use { statement ->
                for ((name, value) in mapOf("writable_schema" to 0, "foreign_keys" to 1)) {
                    statement.executeQuery("PRAGMA $name").use { rows ->
                        assertThat(rows.next()).isTrue()
                        assertThat(rows.getInt(1)).describedAs(name).isEqualTo(value)
                    }
                }
            }
        }
    }

    @Test
    fun `should preserve the membership primary key and both foreign keys through generated migrations`() {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            val changes = db.generateChangeLog(tables + GuildMembershipDefinition::class)
            db.runMigrations(SqiffyMigrator(changes))
            assertMigrationPragmas(pool)
            assertThat(db.rawQuery("PRAGMA table_info(guild_memberships)") { it.getString("name") to it.getInt("pk") })
                .containsExactlyInAnyOrder("userId" to 1, "guildId" to 0, "note" to 0)
            assertThat(db.rawQuery("PRAGMA foreign_key_list(guild_memberships)") {
                Triple(it.getString("from"), it.getString("table"), it.getString("to"))
            }).containsExactlyInAnyOrder(Triple("userId", "users", "id"), Triple("guildId", "guilds", "id"))

            db.sql(
                "INSERT INTO users(id, uuid, name) VALUES (1, '$uuid', 'Ada'), (2, '$uuid', 'Ben')",
                "INSERT INTO guilds(id, name, owner, created_at) VALUES (10, 'g', 1, '2026-01-01T00:00')"
            )
            fun join(user: Int, guild: Int) =
                db.sql("INSERT INTO guild_memberships(userId, guildId) VALUES ($user, $guild)")

            join(1, 10)
            assertThatThrownBy { join(1, 10) }.hasMessageContaining("UNIQUE")
            assertThatThrownBy { join(999, 10) }.hasMessageContaining("FOREIGN KEY")
            assertThatThrownBy { join(2, 999) }.hasMessageContaining("FOREIGN KEY")
        }
    }

    private fun SqiffyDatabase<*>.install(version: String) {
        val changes = generateChangeLog(tables).getAllChanges().filter { it.version <= version }.flatMap { it.changes }
        sql(
            "CREATE TABLE sqiffy_metadata (key TEXT, value TEXT)",
            "INSERT INTO sqiffy_metadata VALUES ('version', '$version')",
            *changes.map { it.query }.toTypedArray()
        )
    }

    @Test
    fun `should preserve rows, references, sequence, triggers, views and indices during upgrades`() {
        val path = createTestDatabaseFile("upgrade")
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource(path)).use { db ->
            db.install("1.0.0")
            db.sql(
                "INSERT INTO users (id, uuid, name) VALUES (10, '$uuid', 'Ada'), (20, '$uuid', 'Ben')",
                "DELETE FROM users WHERE id=20",
                "INSERT INTO guilds (name, owner, created_at) VALUES ('g', 10, '2026-01-01T00:00')",
                "CREATE UNIQUE INDEX extra ON users(uuid)",
                "CREATE VIEW names AS SELECT name FROM users",
                "CREATE TABLE audit (id INT)",
                "CREATE TRIGGER uq_name AFTER INSERT ON users BEGIN INSERT INTO audit VALUES (new.id); END"
            )
            val changeLog = db.generateChangeLog(tables).copy()
            assertThat(db.runMigrations(SqiffyMigrator(changeLog))).containsExactly("1.0.1", "1.0.2")
            db.sql("INSERT INTO users (uuid, name, role) VALUES ('00000000-0000-0000-0000-000000000002', 'Charles', 'MODERATOR')")
            assertThat(db.rawQuery("SELECT id FROM audit") { it.getInt(1) }).containsExactly(21)
            assertThat(db.rawQuery("SELECT name FROM names ORDER BY name") { it.getString(1) }).containsExactly("Ada", "Charles")
            assertThat(db.rawQuery("SELECT owner FROM guilds") { it.getInt(1) }).containsExactly(10)
            assertThatThrownBy { db.sql("INSERT INTO users (uuid, name) VALUES ('$uuid','duplicate')") }.hasMessageContaining("UNIQUE")
        }
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource(path)).use { db ->
            val migrator = SqiffyMigrator(db.generateChangeLog(tables))
            assertThat(db.runMigrations(migrator)).isEmpty()
            assertThatThrownBy { db.sql("DELETE FROM users WHERE id=10") }.hasMessageContaining("FOREIGN KEY")
            db.sql("DROP INDEX uq_name", "CREATE INDEX uq_name ON users(wallet)")
            assertThatThrownBy { db.runMigrations(migrator) }.hasMessageContaining("uq_name")
        }
    }

    @Test
    fun `should stop a Liquibase rebuild before losing external schema objects or cascading deletes`() {
        val externalObjects = listOf(
            "CREATE TABLE child(ref INT REFERENCES users(id) ON DELETE CASCADE)",
            "CREATE INDEX external ON users(wallet)",
            "CREATE TRIGGER extra AFTER INSERT ON users BEGIN SELECT 1; END"
        )
        for (statement in externalObjects) {
            SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
                val changes = db.generateChangeLog(tables)
                val plan = requireNotNull(changes.sqlitePlan)
                val versions = changes.getAllChanges().associateBy { it.version }
                db.getJdbi().useHandle<Exception> { handle ->
                    fun migrate(version: String) {
                        handle.useTransaction<Exception> { tx ->
                            plan.liquibaseStatements(versions.getValue(version)).forEach { tx.execute(it) }
                        }
                    }
                    migrate("1.0.0")
                    handle.execute(statement)
                    assertThatThrownBy { migrate("1.0.1") }.describedAs(statement).hasMessageContaining("CHECK")
                }
            }
        }
    }

    @Test
    fun `should roll back a failed upgrade and reenable foreign keys`() {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            db.install("1.0.1")
            db.sql("INSERT INTO guilds (name, owner, created_at) VALUES ('orphan', 42, '2026-01-01T00:00')")
            val migrator = SqiffyMigrator(db.generateChangeLog(tables))
            assertThatThrownBy { db.runMigrations(migrator) }.hasMessageContaining("foreign key")
            assertMigrationPragmas(pool)
            assertThat(db.rawQuery("SELECT value FROM sqiffy_metadata") { it.getString(1) }).containsExactly("1.0.1")
            db.sql("DELETE FROM guilds")
            assertThat(db.runMigrations(migrator)).containsExactly("1.0.2")
        }
    }

    @Test
    fun `should require explicit repair of an old file and reject duplicate keys without discarding data`() {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.sql(
                "CREATE TABLE sqiffy_metadata (key TEXT, value TEXT)",
                "INSERT INTO sqiffy_metadata VALUES ('version', '1.0.0')",
                "CREATE TABLE ledger (account INT, entry INT, amount DECIMAL, moment TEXT)",
                "INSERT INTO ledger VALUES (1, 1, 123456789.12345678, '2026-01-01T00:00:00Z'), (1, 1, 2, '2026-01-01T00:00:00Z')"
            )
            val changeLog = db.generateChangeLog(listOf(LedgerDefinition::class))
            assertThatThrownBy { db.runMigrations(SqiffyMigrator(changeLog)) }.hasMessageContaining("repairSchema")
            assertThatThrownBy { db.repairSchema(changeLog) }.hasMessageContaining("UNIQUE")
            assertThat(db.rawQuery("SELECT count(*) FROM ledger") { it.getInt(1) }).containsExactly(2)
            db.sql("DELETE FROM ledger WHERE amount=2")
            db.repairSchema(changeLog)
            assertThat(db.runMigrations(SqiffyMigrator(changeLog))).isEmpty()
            assertThat(db.rawQuery("SELECT moment FROM ledger") { it.getString(1) }).containsExactly("2026-01-01T00:00:00.000000000Z")
            assertThat(db.select(LedgerTable).toList { it[LedgerTable.moment] }).containsExactly(Instant.parse("2026-01-01T00:00:00Z"))
            assertThat(db.rawQuery("SELECT amount FROM ledger") { it.getString(1) }).containsExactly(123456789.12345678.toBigDecimal().toString())
        }
    }

    @Test
    fun `should rename a table, retype safely and add defaults while removing a primary key`() {
        val first = DefinitionVersion(
            version = "1",
            name = "original",
            properties = arrayOf(Property(name = "code", type = DataType.TEXT)),
            constraints = arrayOf(Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk", on = arrayOf("code")))
        )
        val second = DefinitionVersion(
            version = "2",
            name = "replacement",
            properties = arrayOf(
                Property(operation = PropertyDefinitionOperation.RETYPE, name = "code", type = DataType.INT),
                Property(name = "amount", type = DataType.INT, default = "(40 + 2)", rawDefault = true),
                Property(name = "title", type = DataType.TEXT, default = "O'Brien")
            ),
            constraints = arrayOf(Constraint(ConstraintDefinitionType.REMOVE_CONSTRAINT, ConstraintType.PRIMARY_KEY, "pk"))
        )
        fun migration(vararg versions: DefinitionVersion): SqiffyMigrator {
            val definition = Definition(versions = arrayOf(*versions)).toData(RuntimeTypeFactory())
            val table = ParsedDefinition("test", "example", "Test", definition, emptyList())
            return SqiffyMigrator(ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(table)))
        }

        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(migration(first))
            db.sql("INSERT INTO original VALUES ('invalid')")
            assertThatThrownBy { db.runMigrations(migration(first, second)) }.hasMessageContaining("CHECK")
            db.sql("UPDATE original SET code='7'")
            assertThat(db.runMigrations(migration(first, second))).containsExactly("2")
            db.sql("INSERT INTO replacement(code) VALUES (7)")
            assertThat(db.rawQuery("SELECT * FROM replacement") { Triple(it.getInt(1), it.getInt(2), it.getString(3)) })
                .containsOnly(Triple(7, 42, "O'Brien")).hasSize(2)
        }
    }

    @Test
    fun `should configure every pooled connection and return failed Liquibase connections`() {
        val path = createTestDatabaseFile("pool")
        val pool = createHikariDataSource("org.sqlite.JDBC", "jdbc:sqlite:$path", threadPool = 2)
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            db.getJdbi().open().use { a ->
                db.getJdbi().open().use { b ->
                    for (handle in listOf(a, b)) {
                        assertThat(handle.select("PRAGMA foreign_keys").mapTo(Int::class.java).one()).isEqualTo(1)
                    }
                }
            }
            assertThatThrownBy { db.runMigrations(LiquibaseMigrator("/missing.xml")) }.hasMessageContaining("missing.xml")
            assertThat(pool.hikariPoolMXBean.activeConnections).isZero()
        }
    }
}
