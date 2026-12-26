package com.dzikoysk.sqiffy.e2e

import com.dzikoysk.sqiffy.Sqiffy
import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.api.Role
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.dialect.Dialect
import com.dzikoysk.sqiffy.dsl.*
import com.dzikoysk.sqiffy.dsl.statements.Order
import com.dzikoysk.sqiffy.infra.TestDefaultTable
import com.dzikoysk.sqiffy.infra.UserTable
import com.dzikoysk.sqiffy.migrator.FileMigrator
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import com.dzikoysk.sqiffy.shared.createTestDatabaseFile
import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

@Definition([
    DefinitionVersion(
        version = "1.0.0",
        name = "ledger",
        properties = [
            Property(name = "account", type = INT),
            Property(name = "entry", type = INT),
            Property(name = "amount", type = DECIMAL, details = "32,8"),
            Property(name = "moment", type = TIMESTAMP)
        ],
        constraints = [Constraint(type = ConstraintType.PRIMARY_KEY, name = "ledger_pk", on = ["account", "entry"])]
    )
])
internal object LedgerDefinition

internal class SqliteCompatibilityTest {

    private fun withDatabase(block: SqiffyDatabase<*>.() -> Unit) {
        Sqiffy.createDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(db.generateChangeLog(listOf(UserDefinition::class, GuildDefinition::class, LedgerDefinition::class))))
            db.block()
        }
    }

    @Test
    fun `should detect SQLite even with a PostgreSQL filename`() {
        Sqiffy.createDatabase(dataSource = createSQLiteDataSource(createTestDatabaseFile("postgresql-backup"))).use {
            assertThat(it.getDialect()).isEqualTo(Dialect.SQLITE)
        }
    }

    @Test
    fun `should recognize wrapped drivers and H2 modes without matching database names`() {
        val urls = mapOf(
            "jdbc:mysql+srv://cluster/db" to Dialect.MYSQL,
            "jdbc:log4jdbc:postgresql://localhost/db" to Dialect.POSTGRESQL,
            "jdbc:aws-wrapper:postgresql://localhost/db" to Dialect.POSTGRESQL,
            "jdbc-secretsmanager:postgresql://localhost/db" to Dialect.POSTGRESQL,
            "jdbc:tc:postgresql:15:///db" to Dialect.POSTGRESQL,
            "jdbc:p6spy:mysql://localhost/sqlite" to Dialect.MYSQL,
            "jdbc:otel:postgresql://localhost/mysql" to Dialect.POSTGRESQL,
            "jdbc:h2:mem:x;MODE=PostgreSQL;DB_CLOSE_DELAY=-1" to Dialect.POSTGRESQL,
            "jdbc:h2:mem:x;MODE=MariaDB" to Dialect.MYSQL,
            "jdbc:otel:p6spy:sqlite:postgresql.db" to Dialect.SQLITE
        )
        for ((url, dialect) in urls) {
            HikariDataSource().use { pool ->
                pool.jdbcUrl = url
                assertThat(Sqiffy.createDatabase(dataSource = pool).getDialect()).describedAs(url).isEqualTo(dialect)
            }
        }
        HikariDataSource().use { pool ->
            pool.jdbcUrl = "jdbc:h2:mem:postgresql;MODE=MySQLExtra"
            assertThatThrownBy { Sqiffy.createDatabase(dataSource = pool) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `should enforce constraints and apply retypes`() = withDatabase {
        assertThat(rawQuery("PRAGMA writable_schema") { it.getInt(1) }).containsExactly(0)
        assertThat(rawQuery("PRAGMA foreign_keys") { it.getInt(1) }).containsExactly(1)
        assertThat(rawQuery("PRAGMA foreign_key_list(guilds)") { it.getString("from") }).containsExactly("owner")
        assertThat(rawQuery("SELECT type FROM pragma_table_info('users') WHERE name='name'") { it.getString(1) }).containsExactly("VARCHAR(24)")
        assertThatThrownBy {
            getJdbi().useHandle<Exception> { it.execute("INSERT INTO guilds(name,owner,created_at) VALUES ('g',999,'2026-01-01T00:00')") }
        }.hasMessageContaining("FOREIGN KEY")
    }

    @Test
    fun `should apply SQL defaults and return the inserted row with its explicit key`() = withDatabase {
        val inserted = insert(UserTable) {
            it[UserTable.id] = 100L
            it[UserTable.uuid] = UUID.randomUUID()
            it[UserTable.name] = "User"
        }.map { Triple(it[UserTable.id], it[UserTable.wallet], it[UserTable.role]) }
        assertThat(inserted).containsExactly(Triple(100L, 0f, Role.USER))
    }

    @Test
    fun `should store defaults even when no Kotlin constructor runs`() {
        Sqiffy.createDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(db.generateChangeLog(listOf(TestDefaultDefinition::class))))
            db.insert(TestDefaultTable) {}.execute()
            db.select(TestDefaultTable).map {
                assertThat(it[TestDefaultTable.binary]).isEqualTo(DefaultConstants.BINARY_DEFAULT.toByteArray())
                assertThat(it[TestDefaultTable.timestamp]).isEqualTo(Instant.parse(DefaultConstants.TIMESTAMP_DEFAULT))
                assertThat(it[TestDefaultTable.decimal]).isEqualTo(BigDecimal(DefaultConstants.DECIMAL_DEFAULT))
                assertThat(it[TestDefaultTable.enum]).isEqualTo(Role.USER)
                assertThat(it[TestDefaultTable.boolean]).isTrue()
            }.single()
        }
    }

    @Test
    fun `should compare UUIDs by value and reject binary representations`() = withDatabase {
        val uuid = UUID.fromString("a0000000-0000-0000-0000-000000000001")
        sql("CREATE UNIQUE INDEX unique_uuid ON users(uuid)", "INSERT INTO users(uuid,name) VALUES ('${uuid.toString().uppercase()}','Ada')")
        assertThat(select(UserTable).where { UserTable.uuid eq uuid }.toList { it[UserTable.uuid] }).containsExactly(uuid)
        assertThatThrownBy { sql("INSERT INTO users(uuid,name) VALUES ('$uuid','Ben')") }.hasMessageContaining("UNIQUE")
        assertThatThrownBy { sql("INSERT INTO users(uuid,name) VALUES (CAST('$uuid' AS BLOB),'Ben')") }.hasMessageContaining("CHECK")
    }

    @Test
    fun `should reject invalid values in raw SQL`() = withDatabase {
        val uuid = UUID.randomUUID()
        for (row in listOf(
            "('invalid', 'Ada', 'USER')",
            "('$uuid', 'Ada', 'INVALID')",
            "('$uuid', '${"x".repeat(25)}', 'USER')"
        )) {
            assertThatThrownBy {
                getJdbi().useHandle<Exception> { it.execute("INSERT INTO users(uuid, name, role) VALUES $row") }
            }.hasMessageContaining("CHECK")
        }
    }

    @Test
    fun `should ignore only the selected conflict`() = withDatabase {
        fun create(target: Column<*>) = insertOrIgnore(UserTable, { listOf(target) }) {
            it[UserTable.name] = "Ada"
            it[UserTable.uuid] = UUID.randomUUID()
            it[UserTable.wallet] = 0f
            it[UserTable.role] = Role.USER
        }.execute()

        create(UserTable.name)
        create(UserTable.name)
        assertThatThrownBy { create(UserTable.id) }.hasMessageContaining("UNIQUE")
        assertThatThrownBy {
            insertOrIgnore(UserTable, { listOf(it.name) }) { it[UserTable.name] = "Missing" }.execute()
        }.hasMessageContaining("NOT NULL")
        assertThatThrownBy {
            insertOrIgnore(UserTable, { emptyList() }) { it[UserTable.name] = "Missing" }.execute()
        }.hasMessageContaining("NOT NULL")
        assertThatThrownBy {
            insertOrIgnore(UserTable, { emptyList() }) {
                it[UserTable.uuid] = UUID.randomUUID()
                it[UserTable.name] = "x".repeat(25)
            }.execute()
        }.hasMessageContaining("CHECK")
    }

    @Test
    fun `should return plain decimal text from SQLite helpers`() = withDatabase {
        val query = """
            SELECT sqiffy_real_text(1e10), sqiffy_decimal_math('100', '/', '0.01'),
                   sqiffy_sum('0.00000001'), sqiffy_avg('0.00000001')
        """.trimIndent()
        assertThat(rawQuery(query) { row -> (1..4).map { row.getString(it) } }.single())
            .containsExactly("10000000000", "10000", "0.00000001", "0.00000001")
    }

    @Test
    fun `should preserve decimal precision and compare instants chronologically`() = withDatabase {
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val amount = BigDecimal("1234567890123456.12345678")
        fun add(number: Int, price: BigDecimal, time: Instant) = insert(LedgerTable) {
            it[LedgerTable.account] = 1
            it[LedgerTable.entry] = number
            it[LedgerTable.amount] = price
            it[LedgerTable.moment] = time
        }.execute()

        add(1, amount, start)
        add(2, BigDecimal("2.50"), start.plusMillis(100))
        assertThat(select(LedgerTable).orderBy(LedgerTable.amount to Order.DESC).toList { it[LedgerTable.amount] })
            .containsExactly(amount, BigDecimal("2.50"))
        assertThat(select(LedgerTable).where { LedgerTable.moment greaterThan start }.toList { it[LedgerTable.entry] }).containsExactly(2)
        assertThat(select(LedgerTable).where { LedgerTable.amount greaterThan BigDecimal("10") }.toList { it[LedgerTable.entry] })
            .containsExactly(1)
        update(LedgerTable) { it[LedgerTable.amount] = LedgerTable.amount + BigDecimal("0.01") }.execute()
        val sum = LedgerTable.amount.sum()
        val avg = LedgerTable.amount.avg()
        val total = amount + BigDecimal("2.52")
        assertThat(select(LedgerTable).slice(sum, avg).toList { it[sum] to it[avg] })
            .containsExactly(total to total.divide(BigDecimal("2")))
        val groupedSum = Aggregation<BigDecimal>(AggregationType.SUM, BigDecimal::class.java, sum.rawIdentifier, sum.quotedIdentifier)
        assertThat(select(LedgerTable).slice(groupedSum).groupBy(LedgerTable.account)
            .having { groupedSum + BigDecimal.ONE greaterThan total }
            .toList { it[groupedSum] }).containsExactly(total)

        update(LedgerTable) {
            it[LedgerTable.amount] = MathExpression<Column<BigDecimal>, BigDecimal>(
                MathOperator.ADD, LedgerTable.amount, LedgerTable.amount
            )
        }.execute()
        assertThat(select(LedgerTable).slice(sum).toList { it[sum] }).containsExactly(total + total)
        assertThatThrownBy { add(3, BigDecimal("0.000000001"), start) }.hasMessageContaining("CHECK")
        assertThatThrownBy { add(1, amount, start) }.hasMessageContaining("UNIQUE")
    }

    @Test
    fun `should normalize legacy file migration timestamps before comparing instants`() {
        Sqiffy.createDatabase(dataSource = createSQLiteDataSource()).use { db ->
            val files = mapOf(
                "index" to "legacy.sql\nnormalize.sql",
                "legacy.sql" to """
                    CREATE TABLE ledger (entry INT, moment TEXT UNIQUE);
                    CREATE TABLE links (moment TEXT REFERENCES ledger(moment) ON UPDATE SET NULL);
                    INSERT INTO ledger VALUES (1, '2026-01-01T00:00:00Z'), (2, '2026-01-01T00:00:00.123Z');
                    INSERT INTO links SELECT moment FROM ledger;
                """,
                "normalize.sql" to """
                    -- sqiffy: foreign-keys-off
                    UPDATE ledger SET moment = sqiffy_instant(moment);
                    UPDATE links SET moment = sqiffy_instant(moment);
                """.trimIndent()
            )
            db.runMigrations(FileMigrator("index", resourceLoader = files::get))
            val start = Instant.parse("2026-01-01T00:00:00Z")
            assertThat(db.rawQuery("SELECT count(*) FROM links JOIN ledger USING(moment)") { it.getInt(1) }).containsExactly(2)
            assertThat(db.rawQuery("PRAGMA foreign_keys") { it.getInt(1) }).containsExactly(1)
            fun entriesAt(instant: Instant) = db.select(LedgerTable).slice(LedgerTable.entry)
                .where { LedgerTable.moment eq instant }.toList { it[LedgerTable.entry] }
            assertThat(entriesAt(start)).containsExactly(1)
            assertThat(entriesAt(start.plusMillis(123))).containsExactly(2)
            assertThat(db.select(LedgerTable).where { LedgerTable.moment greaterThan start.plusMillis(999) }.exists()).isFalse()
        }
    }

    @Test
    fun `should execute a complete trigger inside a file migration`() = withDatabase {
        val migration = FileMigrator("index", resourceLoader = { path ->
            if (path == "index") "trigger.sql"
            else """
                CREATE TABLE source(n INT);
                CREATE TABLE target(n INT);
                CREATE TRIGGER copy AFTER INSERT ON source BEGIN
                    INSERT INTO target VALUES (new.n);
                    INSERT INTO target VALUES (new.n + 1);
                END;
                INSERT INTO source VALUES (3);
            """.trimIndent()
        })
        runMigrations(migration)
        assertThat(rawQuery("SELECT n FROM target ORDER BY n") { it.getInt(1) }).containsExactly(3, 4)
    }
}
