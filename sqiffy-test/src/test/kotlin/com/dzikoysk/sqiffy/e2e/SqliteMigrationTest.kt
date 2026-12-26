package com.dzikoysk.sqiffy.e2e

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.SchemeChange
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.table
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.FileMigrator
import com.dzikoysk.sqiffy.migrator.LiquibaseMigrator
import com.dzikoysk.sqiffy.migrator.SqiffyMetadataTable
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.migrator.repairSchema
import com.dzikoysk.sqiffy.shared.createHikariDataSource
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import com.dzikoysk.sqiffy.shared.createTestDatabaseFile
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.reflect.KClass
import liquibase.Scope
import liquibase.resource.DirectoryResourceAccessor
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.Function as SqliteFunction
import org.sqlite.SQLiteConnection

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

    private fun changelog(vararg versions: DefinitionVersion): Changelog =
        ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(table("Test", *versions)))

    private fun SqliteDatabase.applyLiquibaseVersion(changes: Changelog, version: String) {
        val plan = requireNotNull(changes.sqlitePlan)
        val change = changes.getAllChanges().single { it.version == version }
        getJdbi().useTransaction<Exception> { tx ->
            plan.liquibaseStatements(change).forEach { tx.execute(it) }
        }
    }

    private fun assertMigrationPragmas(pool: HikariDataSource) {
        // Inspect the single pooled connection before another Jdbi checkout can re-enable foreign keys.
        pool.connection.use { connection ->
            connection.createStatement().use { statement ->
                for ((name, value) in mapOf("writable_schema" to 0, "foreign_keys" to 1, "legacy_alter_table" to 0)) {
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
                "CREATE TRIGGER uq_name AFTER INSERT ON USERS BEGIN INSERT INTO audit VALUES (new.id); END"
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
    fun `should keep views and the last generated id when rebuilding an empty table`() {
        for (liquibase in listOf(false, true)) {
            val pool = createSQLiteDataSource()
            SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
                db.install("1.0.0")
                db.sql(
                    "INSERT INTO users (id, uuid, name) VALUES (500, '$uuid', 'Ada')",
                    "DELETE FROM users",
                    "CREATE VIEW names AS SELECT name FROM users"
                )
                val changes = db.generateChangeLog(tables)
                if (liquibase) {
                    db.applyLiquibaseVersion(changes, "1.0.1")
                    db.applyLiquibaseVersion(changes, "1.0.2")
                } else {
                    db.runMigrations(SqiffyMigrator(changes))
                }
                assertMigrationPragmas(pool)
                db.sql("INSERT INTO users (uuid, name) VALUES ('$uuid', 'Ben')")
                assertThat(db.rawQuery("SELECT id FROM users") { it.getInt(1) }).containsExactly(501)
                assertThat(db.rawQuery("SELECT name FROM names") { it.getString(1) }).containsExactly("Ben")
            }
        }
    }

    @Test
    fun `should keep separate enum histories for columns using the same Kotlin type`() {
        @EnumDefinition(name = "staff_role", mappedTo = "com.dzikoysk.sqiffy.api.Role", value = [
            EnumVersion(version = "1.0.0", values = ["ADMIN", "USER", "MODERATOR", "SPECTATOR"])
        ])
        class StaffRoleDefinition

        fun roles(name: String, definition: KClass<*>): ParsedDefinition {
            val role = Property(name = "role", type = DataType.ENUM, enumDefinition = definition)
            return table(name, DefinitionVersion(version = "1.0.0", name = name, properties = arrayOf(role)))
        }

        val both = DefinitionVersion(
            version = "1.0.0", name = "both_roles",
            properties = arrayOf(
                Property(name = "member", type = DataType.ENUM, enumDefinition = RoleDefinition::class),
                Property(name = "staff", type = DataType.ENUM, enumDefinition = StaffRoleDefinition::class)
            )
        )
        val tables = listOf(roles("staff", StaffRoleDefinition::class), roles("members", RoleDefinition::class), table("Both", both))
        val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), tables)
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.applyLiquibaseVersion(changes, "1.0.0")
            db.sql("INSERT INTO staff VALUES ('MODERATOR')")
            assertThatThrownBy { db.sql("INSERT INTO members VALUES ('MODERATOR')") }.hasMessageContaining("CHECK")
            db.sql("INSERT INTO both_roles VALUES ('USER', 'MODERATOR')")
            assertThatThrownBy { db.sql("INSERT INTO both_roles VALUES ('MODERATOR', 'USER')") }.hasMessageContaining("CHECK")
            db.applyLiquibaseVersion(changes, "1.0.1")
            db.sql("INSERT INTO members VALUES ('MODERATOR')")
            db.sql("INSERT INTO both_roles VALUES ('MODERATOR', 'USER')")
        }
    }

    private fun items(vararg indices: Index) =
        DefinitionVersion(
            version = "1", name = "items", indices = arrayOf(*indices),
            properties = arrayOf(Property(name = "id", type = DataType.INT), Property(name = "title", type = DataType.TEXT))
        )

    private fun removeTitle(vararg indices: Index) =
        DefinitionVersion(
            version = "2", indices = arrayOf(*indices),
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.REMOVE, name = "title"))
        )

    @Test
    fun `should keep rowids used by external content search during a rebuild`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.LONG)
        ))
        testUpgrade(items(), change) { db, upgrade ->
            db.sql(
                "INSERT INTO items VALUES (1, 'Junk'), (2, 'Apple'), (3, 'Pear')",
                "DELETE FROM items WHERE id=1",
                "CREATE VIRTUAL TABLE search USING fts5(title, content='items', content_rowid='rowid')",
                "INSERT INTO search(search) VALUES ('rebuild')"
            )
            upgrade()
            assertThat(db.rawQuery("SELECT title FROM search WHERE search MATCH 'Apple'") { it.getString(1) }).containsExactly("Apple")
        }
    }

    @Test
    fun `should refuse to change row identities when promoting a column to serial`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.SERIAL)
        ))
        testUpgrade(items(), change) { db, upgrade ->
            db.sql("INSERT INTO items VALUES (2, 'Apple'), (1, 'Pear')")
            assertThatThrownBy { upgrade() }.hasMessageContaining("rowids")
            assertThat(db.rawQuery("SELECT title FROM items WHERE rowid=1") { it.getString(1) }).containsExactly("Apple")
            db.sql("UPDATE items SET id=rowid")
            upgrade()
            db.sql("INSERT INTO items(title) VALUES ('Kiwi')")
            assertThat(db.rawQuery("SELECT id FROM items WHERE title='Kiwi'") { it.getInt(1) }).containsExactly(3)
        }
    }

    @Test
    fun `should distinguish a user column named rowid from the implicit rowid`() {
        val first = DefinitionVersion(version = "1", name = "items", properties = arrayOf(
            Property(name = "RowID", type = DataType.TEXT), Property(name = "title", type = DataType.TEXT)
        ))
        testUpgrade(first, removeTitle()) { db, upgrade ->
            db.sql("INSERT INTO items (_rowid_, RowID, title) VALUES (10, 'custom', 'old')")
            upgrade()
            assertThat(db.rawQuery("SELECT _rowid_, RowID FROM items") { it.getInt(1) to it.getString(2) }).containsExactly(10 to "custom")
        }
    }

    @Test
    fun `should use native column changes for additions and renames`() {
        val first = DefinitionVersion(version = "1.0.09", name = "items", properties = createItems.properties)
        val add = DefinitionVersion(version = "1.0.10", properties = arrayOf(Property(name = "title", type = DataType.TEXT, default = "kept")))
        val rename = DefinitionVersion(version = "1.0.11", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RENAME, name = "title", rename = "label")
        ))
        val changes = changelog(first, add, rename)
        val sql = changes.getAllChanges().flatMap { it.changes }.map { it.query }
        assertThat(sql).anyMatch { "ADD COLUMN" in it }.doesNotContain("""DROP TABLE "items"""")
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first)))
            db.sql("INSERT INTO items VALUES (1)", "CREATE VIEW totals AS SELECT count(*) FROM items")
            assertThat(db.runMigrations(SqiffyMigrator(changes))).containsExactly("1.0.10", "1.0.11")
            assertThat(db.rawQuery("SELECT label FROM items") { it.getString(1) }).containsExactly("kept")
            assertThat(db.rawQuery("SELECT * FROM totals") { it.getInt(1) }).containsExactly(1)
        }
        val unpadded = DefinitionVersion(version = "1.0.9", name = "items", properties = createItems.properties)
        assertThatThrownBy { changelog(unpadded, add) }.hasMessageContaining("lexicographic")
        assertThatThrownBy { changelog(first, add, add) }.hasMessageContaining("unique")
    }

    @Test
    fun `should require removing a managed index along with its column`() {
        val first = items(Index(type = IndexType.UNIQUE_INDEX, name = "uq_title", columns = arrayOf("title")))
        assertThatThrownBy { changelog(first, removeTitle()) }.hasMessageContaining("uq_title").hasMessageContaining("title")

        val removeIndex = Index(operation = IndexDefinitionOperation.REMOVE_INDEX, type = IndexType.UNIQUE_INDEX, name = "uq_title")
        testUpgrade(first, removeTitle(removeIndex)) { db, upgrade ->
            db.sql(
                "INSERT INTO items VALUES (1, 'kept')",
                "CREATE VIEW other_items AS SELECT 'items' AS label",
                "CREATE VIEW ids AS SELECT id FROM items"
            )
            upgrade()
            db.sql("INSERT INTO items VALUES (2)")
            assertThat(db.rawQuery("SELECT id FROM ids ORDER BY id") { it.getInt(1) }).containsExactly(1, 2)
            assertThat(db.rawQuery("SELECT label FROM other_items") { it.getString(1) }).containsExactly("items")
        }
    }

    @Test
    fun `should refuse column removal with dependent views triggers or external indexes`() {
        val first = items()
        val changes = changelog(first, removeTitle())
        val dependencies = listOf(
            "CREATE VIEW titles AS SELECT title FROM items",
            """CREATE VIEW titles AS SELECT "title" FROM items""",
            """CREATE TEMP VIEW titles AS SELECT "title" FROM items""",
            "CREATE VIEW ids AS SELECT id FROM items NATURAL JOIN other",
            "CREATE VIEW everything AS SELECT * FROM items",
            """CREATE UNIQUE INDEX uq_title ON items ("title")""",
            "CREATE TRIGGER saved AFTER INSERT ON items BEGIN SELECT new.title; END",
            "CREATE TRIGGER positional AFTER INSERT ON audit BEGIN INSERT INTO items VALUES (2,'new'); END",
            "CREATE TRIGGER remote AFTER INSERT ON audit BEGIN SELECT title FROM items; END"
        )
        for (liquibase in listOf(false, true)) {
            for (dependency in dependencies) {
                val pool = createSQLiteDataSource()
                SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
                    db.runMigrations(SqiffyMigrator(changelog(first)))
                    db.sql("INSERT INTO items VALUES (1, 'kept')", "CREATE TABLE audit(n INT)", "CREATE TABLE other(title TEXT)", dependency)
                    assertThatThrownBy {
                        if (liquibase) db.applyLiquibaseVersion(changes, "2")
                        else db.runMigrations(SqiffyMigrator(changes))
                    }.describedAs(dependency).hasMessageContaining(if (liquibase) "CHECK" else "title")
                    assertMigrationPragmas(pool)
                    assertThat(db.rawQuery("SELECT value FROM sqiffy_metadata") { it.getString(1) }).containsExactly("1")
                    assertThat(db.rawQuery("SELECT title FROM items") { it.getString(1) }).containsExactly("kept")
                    db.sql("INSERT INTO items VALUES (2, 'second')", "INSERT INTO audit VALUES (1)")
                    if ("VIEW titles" in dependency) {
                        assertThat(db.rawQuery("SELECT title FROM titles") { it.getString(1) }).containsExactly("kept", "second")
                    }
                }
            }
        }
    }

    @Test
    fun `should detect dependencies on a table with escaped quotes`() {
        val first = DefinitionVersion(
            version = "1", name = "it\"ems",
            properties = arrayOf(Property(name = "id", type = DataType.INT), Property(name = "title", type = DataType.TEXT))
        )
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first)))
            db.sql(
                """INSERT INTO "it""ems" VALUES (1, 'kept')""",
                """CREATE VIEW titles AS SELECT "title" FROM "it""ems""""
            )
            assertThatThrownBy { db.runMigrations(SqiffyMigrator(changelog(first, removeTitle()))) }.hasMessageContaining("title")
            assertThat(db.rawQuery("SELECT * FROM titles") { it.getString(1) }).containsExactly("kept")
        }
    }

    @Test
    fun `should reject incompatible SQLite timestamp defaults before migration`() {
        for (type in listOf(DataType.TIMESTAMP, DataType.DATETIME, DataType.DATE)) {
            val moment = Property(name = "moment", type = type, default = "(CURRENT_TIMESTAMP)", rawDefault = true)
            val events = DefinitionVersion(version = "1", name = "events", properties = arrayOf(moment))
            assertThatThrownBy { changelog(events) }.hasMessageContaining("CURRENT_TIMESTAMP").hasMessageContaining("moment")
        }
    }

    @Test
    fun `should validate and normalize timestamps even when the previous column was text`() {
        val first = DefinitionVersion(
            version = "1", name = "events",
            properties = arrayOf(Property(name = "moment", type = DataType.TEXT, nullable = true))
        )
        val second = DefinitionVersion(
            version = "2",
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.RETYPE, name = "moment", type = DataType.TIMESTAMP))
        )
        testUpgrade(first, second) { db, upgrade ->
            db.sql("INSERT INTO events VALUES ('invalid'), ('2026-01-01T00:00:00Z'), (NULL)")
            assertThatThrownBy { upgrade() }.hasMessageContaining("invalid")
            assertThat(db.rawQuery("SELECT value FROM sqiffy_metadata") { it.getString(1) }).containsExactly("1")
            db.sql("UPDATE events SET moment='2026-01-01T00:00:00.123Z' WHERE moment='invalid'")
            upgrade()
            assertThat(db.rawQuery("SELECT moment FROM events ORDER BY moment") { it.getString(1) })
                .containsExactly(null, "2026-01-01T00:00:00.000000000Z", "2026-01-01T00:00:00.123000000Z")
            assertThatThrownBy { db.sql("INSERT INTO events VALUES ('2026-01-01T00:00:00Z')") }.hasMessageContaining("CHECK")
        }
    }

    private val createItems = DefinitionVersion(version = "1", name = "items", properties = arrayOf(Property(name = "id", type = DataType.INT)))
    private val addTitle = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "title", type = DataType.TEXT)))

    @Test
    fun `should roll back a native addition that makes a view ambiguous`() {
        val added = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "note", type = DataType.TEXT, nullable = true)))
        testUpgrade(createItems, added) { db, upgrade ->
            db.sql(
                "CREATE TABLE other(item_id INT, note TEXT)",
                "CREATE VIEW notes AS SELECT note FROM items JOIN other ON items.id=other.item_id"
            )
            assertThatThrownBy { upgrade() }
            assertThat(db.rawQuery("PRAGMA table_info(items)") { it.getString("name") }).containsExactly("id")
            assertThat(db.rawQuery("SELECT * FROM notes") { it.getString(1) }).isEmpty()
        }
    }

    @Test
    fun `should refuse an added column that breaks a positional insert from another table`() {
        val added = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "note", type = DataType.TEXT, nullable = true)))
        testUpgrade(createItems, added) { db, upgrade ->
            db.sql(
                "CREATE TABLE audit(n INT)",
                "CREATE TRIGGER copy AFTER INSERT ON audit BEGIN INSERT INTO items VALUES (new.n); END"
            )
            assertThatThrownBy { upgrade() }.hasMessageContaining("CHECK")
            db.sql("INSERT INTO audit VALUES (1)")
            assertThat(db.rawQuery("SELECT id FROM items") { it.getInt(1) }).containsExactly(1)
        }
    }

    @Test
    fun `should preserve file checksums when updating the version in a custom metadata table`() {
        val metadata = SqiffyMetadataTable("custom_history")
        val files = FileMigrator("filemigrator-sqlite/changelog.index", metadataTable = metadata)
        val upgrade = SqiffyMigrator(changelog(createItems, addTitle), metadata)
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            assertThat(db.runMigrations(files)).hasSize(1)
            assertThat(db.runMigrations(SqiffyMigrator(changelog(createItems), metadata))).containsExactly("1")
            assertThat(db.runMigrations(upgrade)).containsExactly("2")
            assertThat(db.runMigrations(files)).isEmpty()
            assertThat(db.runMigrations(upgrade)).isEmpty()
        }
    }

    @Test
    fun `should reject an unknown recorded version before migration or repair`() {
        val current = SqiffyMigrator(changelog(createItems, addTitle))
        val older = changelog(createItems)
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            db.runMigrations(current)
            assertThatThrownBy { db.runMigrations(SqiffyMigrator(older)) }
                .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("version '2'").hasMessageContaining("changelog")
            assertMigrationPragmas(pool)
            assertThatThrownBy { db.repairSchema(older) }
                .isInstanceOf(IllegalStateException::class.java).hasMessageContaining("version '2'").hasMessageContaining("changelog")
            assertMigrationPragmas(pool)
            assertThat(db.runMigrations(current)).isEmpty()
        }
    }

    @Test
    fun `should protect inline unique constraints during Liquibase rebuilds and repair`() {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.sql("CREATE TABLE items(id INT NOT NULL UNIQUE, title TEXT NOT NULL)", "INSERT INTO items VALUES(1, 'kept')")
            assertThatThrownBy { db.applyLiquibaseVersion(changelog(items(), removeTitle()), "2") }.hasMessageContaining("CHECK")
            db.sql("CREATE TABLE sqiffy_metadata (key TEXT, value TEXT)", "INSERT INTO sqiffy_metadata VALUES ('version', '1')")
            assertThatThrownBy { db.repairSchema(changelog(items())) }.hasMessageContaining("UNIQUE")
            assertThatThrownBy { db.sql("INSERT INTO items VALUES(1, 'duplicate')") }.hasMessageContaining("UNIQUE")
        }
    }

    @Test
    fun `should install a parent unique index before copying child rows in Liquibase`() {
        val parent = table(UserDefinition::class.qualifiedName!!, createItems, DefinitionVersion(
            version = "2", indices = arrayOf(Index(type = IndexType.UNIQUE_INDEX, name = "uq", columns = arrayOf("id")))
        ))
        val child = table("Child",
            DefinitionVersion(version = "1", name = "child", properties = arrayOf(Property(name = "pid", type = DataType.INT))),
            DefinitionVersion(version = "2", constraints = arrayOf(Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk",
                on = arrayOf("pid"), referenced = UserDefinition::class, references = "id")))
        )
        val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(child, parent))
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.applyLiquibaseVersion(changes, "1")
            db.sql("INSERT INTO items VALUES(1)", "INSERT INTO child VALUES(1)")
            db.applyLiquibaseVersion(changes, "2")
            assertThat(db.rawQuery("SELECT pid FROM child") { it.getInt(1) }).containsExactly(1)
            assertThatThrownBy { db.sql("INSERT INTO child VALUES(2)") }.hasMessageContaining("FOREIGN KEY")
        }
    }

    @Test
    fun `should stop a Liquibase rebuild before losing external schema objects or cascading deletes`() {
        val externalObjects = listOf(
            "ALTER TABLE users ADD COLUMN local_tag TEXT DEFAULT 'keep'",
            "CREATE TABLE child(ref INT REFERENCES users(id) ON DELETE CASCADE)",
            "DROP INDEX uq_name",
            "CREATE INDEX external ON users(wallet)",
            "CREATE TRIGGER extra AFTER INSERT ON USERS BEGIN SELECT 1; END",
            "CREATE TEMP TRIGGER extra AFTER INSERT ON users BEGIN SELECT 1; END"
        )
        for (statement in externalObjects) {
            SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
                val changes = db.generateChangeLog(tables)
                db.applyLiquibaseVersion(changes, "1.0.0")
                db.sql(statement)
                assertThatThrownBy { db.applyLiquibaseVersion(changes, "1.0.1") }.describedAs(statement).hasMessageContaining("CHECK")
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
        val upgrade = SqiffyMigrator(changelog(first, second))

        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first)))
            db.sql("INSERT INTO original VALUES ('invalid')")
            assertThatThrownBy { db.runMigrations(upgrade) }.hasMessageContaining("invalid")
            db.sql("UPDATE original SET code='7'")
            assertThat(db.runMigrations(upgrade)).containsExactly("2")
            db.sql("INSERT INTO replacement(code) VALUES (7)")
            assertThat(db.rawQuery("SELECT * FROM replacement") { Triple(it.getInt(1), it.getInt(2), it.getString(3)) })
                .containsOnly(Triple(7, 42, "O'Brien")).hasSize(2)
        }
    }

    @Test
    fun `should apply a generated rebuild through Liquibase with populated foreign keys`(@TempDir directory: Path) {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            val changes = db.generateChangeLog(tables)
            val plan = requireNotNull(changes.sqlitePlan)
            fun migrate(file: String, versions: List<SchemeChange>) {
                val script = versions.joinToString("\n") { version ->
                    "--changeset sqiffy:${version.version} splitStatements:true\n" +
                        plan.liquibaseStatements(version).joinToString(";\n", postfix = ";")
                }
                directory.resolve(file).writeText("--liquibase formatted sql\n$script\n")
                DirectoryResourceAccessor(directory).use { resources ->
                    Scope.child(Scope.Attr.resourceAccessor.name, resources) {
                        db.runMigrations(LiquibaseMigrator(file))
                    }
                }
            }

            val versions = changes.getAllChanges().filter { it.changes.isNotEmpty() }
            migrate("initial.sql", versions.take(1))
            db.sql(
                "INSERT INTO users (id, uuid, name) VALUES (10, '$uuid', 'Ada')",
                "INSERT INTO guilds (name, owner, created_at) VALUES ('g', 10, '2026-01-01T00:00')"
            )
            migrate("upgrade.sql", versions.drop(1))
            assertMigrationPragmas(pool)
            assertThat(db.rawQuery("SELECT users.name FROM users JOIN guilds ON guilds.owner=users.id") { it.getString(1) })
                .containsExactly("Ada")
            assertThatThrownBy { db.sql("DELETE FROM users WHERE id=10") }.hasMessageContaining("FOREIGN KEY")
        }
    }

    @Test
    fun `should reset legacy alter mode after a failed Liquibase rename`() {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            assertThatThrownBy { db.runMigrations(LiquibaseMigrator("sqlite-failed-rebuild.sql")) }
                .hasMessageContaining("__sqiffy_missing")
            assertMigrationPragmas(pool)
        }
    }

    @Test
    fun `should register functions once per physical SQLite connection`() {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            db.getJdbi().useHandle<Exception> { handle ->
                val sqlite = handle.connection.unwrap(SQLiteConnection::class.java)
                SqliteFunction.create(sqlite, "sqiffy_real_text", object : SqliteFunction() {
                    override fun xFunc() = result("reused")
                }, 1, SqliteFunction.FLAG_DETERMINISTIC)
            }
            assertThat(db.rawQuery("SELECT sqiffy_real_text(42)") { it.getString(1) }).containsExactly("reused")
            pool.hikariPoolMXBean.softEvictConnections()
            assertThat(db.rawQuery("SELECT sqiffy_real_text(42)") { it.getString(1) }).containsExactly("42.0")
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
                        assertThat(handle.select("SELECT sqiffy_sum('2')").mapTo(String::class.java).one()).isEqualTo("2")
                        handle.execute("PRAGMA foreign_keys=OFF")
                    }
                }
            }
            assertThat(db.rawQuery("PRAGMA foreign_keys") { it.getInt(1) }).containsExactly(1)
            assertThatThrownBy { db.runMigrations(LiquibaseMigrator("/missing.xml")) }.hasMessageContaining("missing.xml")
            assertThat(pool.hikariPoolMXBean.activeConnections).isZero()
        }
    }

    @Test
    fun `should protect parent rebuilds in pending SQLite files and roll back invalid copies`() {
        val pool = createSQLiteDataSource()
        SqliteDatabase.createSqliteDatabase(dataSource = pool).use { db ->
            db.sql(
                "CREATE TABLE parent (id INTEGER PRIMARY KEY)",
                "CREATE TABLE child (pid INT REFERENCES parent(id) ON DELETE CASCADE)",
                "INSERT INTO parent VALUES (1)", "INSERT INTO child VALUES (1)"
            )
            val rebuild = """
                PRAGMA foreign_keys=OFF;
                CREATE TABLE replacement (id INTEGER PRIMARY KEY);
                INSERT INTO replacement SELECT id FROM parent;
                DROP /* old */ TABLE parent;
                ALTER TABLE replacement RENAME TO parent;
                PRAGMA foreign_keys=ON;
            """.trimIndent()
            fun run(body: String): List<String> {
                val files = mapOf("index" to "pending.sql", "pending.sql" to body)
                return db.runMigrations(FileMigrator("index", resourceLoader = files::get))
            }
            val marked = "-- sqiffy: foreign-keys-off\n$rebuild"
            assertThatThrownBy { run(rebuild) }.hasMessageContaining("foreign-keys-off")
            assertThatThrownBy { run("$marked\n-- sqiffy: no-transaction") }.hasMessageContaining("no-transaction")
            assertThatThrownBy { run(marked.replace("SELECT id", "SELECT id+1")) }.hasStackTraceContaining("foreign key")
            assertMigrationPragmas(pool)
            assertThat(db.rawQuery("SELECT id FROM parent") { it.getInt(1) }).containsExactly(1)
            db.sql("CREATE TRIGGER reject_log BEFORE INSERT ON sqiffy_metadata BEGIN SELECT RAISE(ABORT, 'log failed'); END")
            assertThatThrownBy { run("$marked\nCREATE TABLE extra(n INT);") }.hasStackTraceContaining("log failed")
            assertMigrationPragmas(pool)
            assertThat(db.rawQuery("SELECT name FROM sqlite_schema WHERE name='extra'") { it.getString(1) }).isEmpty()
            db.sql("DROP TRIGGER reject_log")
            assertThat(run(marked)).containsExactly("pending.sql")
            assertMigrationPragmas(pool)
            assertThat(run(marked)).isEmpty()
            assertThat(db.rawQuery("SELECT pid FROM child") { it.getInt(1) }).containsExactly(1)
            val delete = mapOf("index" to "delete.sql", "delete.sql" to "-- DROP TABLE parent\nDELETE FROM parent")
            db.runMigrations(FileMigrator("index", resourceLoader = delete::get))
            assertThat(db.rawQuery("SELECT pid FROM child") { it.getInt(1) }).isEmpty()
        }
    }

    @Test
    fun `should reject nullable replacements of existing primary key columns`() {
        val first = DefinitionVersion(
            version = "1", name = "items",
            properties = items().properties,
            constraints = arrayOf(Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk", on = arrayOf("id", "title")))
        )
        val second = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.REMOVE, name = "id"),
            Property(name = "id", type = DataType.TEXT, nullable = true)
        ))
        assertThatThrownBy { changelog(first, second) }.hasMessageContaining("pk").hasMessageContaining("nullable")
    }

    @Test
    fun `should preserve the replacement when a rename reuses a removed column name`() {
        val first = items()
        val second = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.REMOVE, name = "title"),
            Property(operation = PropertyDefinitionOperation.RENAME, name = "id", rename = "title")
        ))
        testUpgrade(first, second) { db, upgrade ->
            db.sql("INSERT INTO items VALUES (42, 'old')", "CREATE VIEW old_titles AS SELECT title FROM items")
            assertThatThrownBy { upgrade() }.hasMessageContaining("CHECK")
            db.sql("DROP VIEW old_titles", "CREATE VIEW ids AS SELECT id FROM items")
            upgrade()
            assertThat(db.rawQuery("SELECT title FROM items") { it.getInt(1) }).containsExactly(42)
            assertThat(db.rawQuery("SELECT * FROM ids") { it.getInt(1) }).containsExactly(42)
        }
    }

    private fun testUpgrade(first: DefinitionVersion, second: DefinitionVersion, test: (SqliteDatabase, () -> Unit) -> Unit) {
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

    private fun retype(from: DataType, to: DataType, test: (SqliteDatabase, () -> Unit) -> Unit) {
        val first = DefinitionVersion(
            version = "1", name = "samples",
            properties = arrayOf(Property(name = "value", type = from, nullable = true))
        )
        val second = DefinitionVersion(
            version = "2",
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.RETYPE, name = "value", type = to))
        )
        testUpgrade(first, second, test)
    }

    @Test
    fun `should convert exact integers without rounding and reject fractional or overflowing values`() {
        retype(DataType.DECIMAL, DataType.LONG) { db, upgrade ->
            db.sql("INSERT INTO samples VALUES ('9007199254740993.00'), (NULL)")
            for (invalid in listOf("1000000000000000.00000001", "9223372036854775808")) {
                db.sql("INSERT INTO samples VALUES ('$invalid')")
                assertThatThrownBy { upgrade() }.hasMessageContaining(invalid)
                assertThat(db.rawQuery("SELECT value FROM samples") { it.getString(1) })
                    .containsExactly("9007199254740993.00", null, invalid)
                db.sql("DELETE FROM samples WHERE value='$invalid'")
            }
            upgrade()
            assertThat(db.rawQuery("SELECT value FROM samples") { it.getString(1) }).containsExactly("9007199254740993", null)
        }
    }

    @Test
    fun `should compare converted binary and text values using the target storage class`() {
        retype(DataType.TEXT, DataType.BINARY) { db, upgrade ->
            db.sql("INSERT INTO samples VALUES ('abc'), (NULL)")
            upgrade()
            assertThat(db.rawQuery("SELECT typeof(value) FROM samples WHERE value=X'616263'") { it.getString(1) })
                .containsExactly("blob")
        }
        retype(DataType.BINARY, DataType.TEXT) { db, upgrade ->
            db.sql("INSERT INTO samples VALUES (X'616263'), (NULL)")
            upgrade()
            assertThat(db.rawQuery("SELECT typeof(value) FROM samples WHERE value='abc'") { it.getString(1) })
                .containsExactly("text")
        }
    }

    @Test
    fun `should compare decimal values converted from binary and reject blob writes`() {
        retype(DataType.BINARY, DataType.DECIMAL) { db, upgrade ->
            db.sql("INSERT INTO samples VALUES (X'312E3530'), (NULL)")
            upgrade()
            assertThat(db.rawQuery("SELECT typeof(value) FROM samples WHERE value='1.5'") { it.getString(1) })
                .containsExactly("text")
            assertThatThrownBy { db.sql("INSERT INTO samples VALUES (X'312E3530')") }.hasMessageContaining("CHECK")
        }
    }

    @Test
    fun `should reject a raw text default inherited by a binary column`() {
        val first = DefinitionVersion(
            version = "1", name = "samples",
            properties = arrayOf(Property(name = "value", type = DataType.TEXT, default = "'abc'", rawDefault = true))
        )
        val second = DefinitionVersion(
            version = "2",
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.RETYPE, name = "value", type = DataType.BINARY))
        )
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first, second)))
            assertThatThrownBy { db.sql("INSERT INTO samples DEFAULT VALUES") }.hasMessageContaining("CHECK")
            db.sql("INSERT INTO samples VALUES (X'616263')")
        }
    }

    @Test
    fun `should repair legacy binary defaults stored as text`() {
        val first = DefinitionVersion(
            version = "1", name = "samples",
            properties = arrayOf(Property(name = "value", type = DataType.BINARY, default = "abc"))
        )
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.sql(
                "CREATE TABLE sqiffy_metadata (key TEXT, value TEXT)",
                "INSERT INTO sqiffy_metadata VALUES ('version', '1')",
                "CREATE TABLE samples (value TEXT DEFAULT 'abc')",
                "INSERT INTO samples DEFAULT VALUES"
            )
            db.repairSchema(changelog(first))
            db.sql("INSERT INTO samples DEFAULT VALUES")
            assertThat(db.rawQuery("SELECT count(*) FROM samples WHERE value=X'616263'") { it.getInt(1) }).containsExactly(2)
        }
    }

    @Test
    fun `should validate logical date and datetime retypes even with identical SQLite storage`() {
        for ((target, valid) in mapOf(DataType.DATE to "2026-03-04", DataType.DATETIME to "2026-03-04T10:15")) {
            retype(DataType.TEXT, target) { db, upgrade ->
                db.sql("INSERT INTO samples VALUES ('invalid'), ('$valid'), (NULL)")
                assertThatThrownBy { upgrade() }.hasMessageContaining("invalid")
                assertThat(db.rawQuery("SELECT value FROM sqiffy_metadata") { it.getString(1) }).containsExactly("1")
                db.sql("DELETE FROM samples WHERE value='invalid'")
                upgrade()
                assertThat(db.rawQuery("SELECT value FROM samples") { it.getString(1) }).containsExactly(valid, null)
                assertThatThrownBy { db.sql("INSERT INTO samples VALUES ('invalid')") }.hasMessageContaining("invalid")
            }
        }
        retype(DataType.TIMESTAMP, DataType.DATETIME) { db, upgrade ->
            db.sql("INSERT INTO samples VALUES ('2026-03-04T10:15:00.000000000Z')")
            assertThatThrownBy { upgrade() }.hasMessageContaining("2026-03-04")
        }
    }

    @Test
    fun `should stop serial keys at Int MAX without limiting bigserial`() {
        for (type in listOf(DataType.SERIAL, DataType.BIGSERIAL)) {
            val first = DefinitionVersion(version = "1", name = "table1", properties = arrayOf(Property(name = "id", type = type)))
            SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
                db.runMigrations(SqiffyMigrator(changelog(first)))
                db.sql("INSERT INTO table1 VALUES (2147483647)")
                if (type == DataType.SERIAL) {
                    assertThatThrownBy { db.insert(Table1Table) {}.map { it[Table1Table.id] } }.hasMessageContaining("CHECK")
                    assertThat(db.rawQuery("SELECT id FROM table1") { it.getLong(1) }).containsExactly(2147483647L)
                } else {
                    db.sql("INSERT INTO table1 DEFAULT VALUES")
                    assertThat(db.rawQuery("SELECT max(id) FROM table1") { it.getLong(1) }).containsExactly(2147483648L)
                }
            }
        }
    }

    @Test
    fun `should skip unrelated foreign key scans when no version is pending`() {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            val current = SqiffyMigrator(changelog(createItems))
            db.runMigrations(current)
            db.sql("PRAGMA foreign_keys=OFF", "CREATE TABLE other(pid REFERENCES missing(id))", "INSERT INTO other VALUES (1)", "PRAGMA foreign_keys=ON")
            assertThat(db.runMigrations(current)).isEmpty()
            assertThatThrownBy { db.runMigrations(SqiffyMigrator(changelog(createItems, addTitle))) }.hasMessageContaining("foreign key")
        }
    }

    @Test
    fun `should accept only the new foreign keys header on already applied scripts`() {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            fun run(body: String): List<String> {
                val files = mapOf("index" to "pending.sql", "pending.sql" to body)
                return db.runMigrations(FileMigrator("index", resourceLoader = files::get))
            }
            val script = "CREATE TABLE items (id INT);"
            val marked = "-- sqiffy: foreign-keys-off\n$script"
            assertThat(run(script)).containsExactly("pending.sql")
            assertThat(run(marked)).isEmpty()
            assertThatThrownBy { run("$marked\nDELETE FROM items") }.hasMessageContaining("Checksum mismatch")
        }
    }

    @Test
    fun `should validate defaults and implicit generated keys after retyping`() {
        fun change(from: DataType, to: DataType, default: String = NULL_STRING): Changelog {
            val first = DefinitionVersion(
                version = "1", name = "samples",
                properties = arrayOf(Property(name = "value", type = from, nullable = true, default = default))
            )
            val second = DefinitionVersion(
                version = "2",
                properties = arrayOf(Property(operation = PropertyDefinitionOperation.RETYPE, name = "value", type = to))
            )
            return changelog(first, second)
        }
        assertThatThrownBy { change(DataType.INT, DataType.SERIAL) }.hasMessageContaining("nullable")
        assertThatThrownBy { change(DataType.TEXT, DataType.DATE, "unknown") }.hasMessageContaining("unknown")
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(change(DataType.DECIMAL, DataType.LONG, "9007199254740993.00")))
            db.sql("INSERT INTO samples DEFAULT VALUES")
            assertThat(db.rawQuery("SELECT value FROM samples") { it.getLong(1) }).containsExactly(9007199254740993L)
        }
    }

    @Test
    fun `should keep foreign keys pointing to a reused parent key name`() {
        val first = DefinitionVersion(
            version = "1", name = "parent",
            properties = arrayOf(Property(name = "id", type = DataType.INT), Property(name = "replacement", type = DataType.INT)),
            constraints = arrayOf(Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk", on = arrayOf("id")))
        )
        val second = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.REMOVE, name = "id"),
            Property(operation = PropertyDefinitionOperation.RENAME, name = "replacement", rename = "id")
        ))
        val child = table("Child", DefinitionVersion(
            version = "1", name = "child",
            properties = arrayOf(Property(name = "pid", type = DataType.INT)),
            constraints = arrayOf(Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk", on = arrayOf("pid"),
                referenced = UserDefinition::class, references = "id"))
        ))
        fun changes(vararg versions: DefinitionVersion): Changelog {
            val parent = table(UserDefinition::class.qualifiedName!!, *versions)
            return ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(child, parent))
        }
        for (liquibase in listOf(false, true)) {
            SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
                db.runMigrations(SqiffyMigrator(changes(first)))
                db.sql("INSERT INTO parent VALUES (1, 1)", "INSERT INTO child VALUES (1)")
                if (liquibase) db.applyLiquibaseVersion(changes(first, second), "2")
                else db.runMigrations(SqiffyMigrator(changes(first, second)))
                assertThat(db.rawQuery("PRAGMA foreign_key_list(child)") { it.getString("to") }).containsExactly("id")
                assertThatThrownBy { db.sql("DELETE FROM parent") }.hasMessageContaining("FOREIGN KEY")
            }
        }
    }
}
