package com.dzikoysk.sqiffy.dialect

import com.dzikoysk.sqiffy.SqiffyDatabase
import com.dzikoysk.sqiffy.SqiffyDatabaseConfig
import com.dzikoysk.sqiffy.SqiffyLogger
import com.dzikoysk.sqiffy.StdoutSqiffyLogger
import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.generator.dialects.MySqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.NamingStrategy.RAW
import com.dzikoysk.sqiffy.dialect.Dialect.MYSQL
import com.dzikoysk.sqiffy.dialect.Dialect.SQLITE
import com.dzikoysk.sqiffy.dsl.generator.dialects.MySqlQueryGenerator
import com.dzikoysk.sqiffy.dsl.generator.dialects.SqliteQueryGenerator
import com.dzikoysk.sqiffy.shared.InstantArgumentFactory
import com.dzikoysk.sqiffy.shared.InstantColumnMapper
import com.dzikoysk.sqiffy.shared.LocalDateArgumentFactory
import com.dzikoysk.sqiffy.shared.LocalDateColumnMapper
import com.dzikoysk.sqiffy.shared.LocalDateTimeArgumentFactory
import com.dzikoysk.sqiffy.shared.LocalDateTimeColumnMapper
import com.dzikoysk.sqiffy.shared.UUIDArgumentFactory
import com.zaxxer.hikari.HikariDataSource
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import org.jdbi.v3.core.ConnectionFactory
import org.jdbi.v3.core.Jdbi
import org.jdbi.v3.core.kotlin.KotlinPlugin
import org.jdbi.v3.core.statement.SqlStatements
import org.jdbi.v3.jackson2.Jackson2Plugin
import org.jdbi.v3.sqlite3.SQLitePlugin
import org.jdbi.v3.sqlobject.SqlObjectPlugin
import org.jdbi.v3.sqlobject.kotlin.KotlinSqlObjectPlugin

enum class Dialect {
    MYSQL,
    POSTGRESQL,
    SQLITE
}

class MySqlDatabase(state: SqiffyDatabaseConfig) : SqiffyDatabase<MySqlDatabase>(state) {
    fun generateChangeLog(tables: List<KClass<*>>, functions: List<KProperty<*>>): Changelog =
        changelogBuilder.generateChangeLogAtRuntime(tables = tables, functions = functions)

    companion object {
        fun createMySQLDatabase(
            logger: SqiffyLogger = StdoutSqiffyLogger(),
            dataSource: HikariDataSource
        ): MySqlDatabase {
            return MySqlDatabase(
                state = SqiffyDatabaseConfig(
                    logger = logger,
                    dataSource = dataSource,
                    localJdbi = createGenericJdbi(dataSource).also {
                        it.registerArgument(UUIDArgumentFactory())
                    },
                    dialect = MYSQL,
                    sqlQueryGenerator = MySqlQueryGenerator,
                    changelogBuilder = ChangelogBuilder(MySqlSchemeGenerator, RAW)
                )
            )
        }
    }
}

class SqliteDatabase(state: SqiffyDatabaseConfig) : SqiffyDatabase<SqliteDatabase>(state) {
    companion object {
        fun createSqliteDatabase(
            logger: SqiffyLogger = StdoutSqiffyLogger(),
            dataSource: HikariDataSource
        ): SqliteDatabase {
            return SqliteDatabase(
                state = SqiffyDatabaseConfig(
                    logger = logger,
                    dataSource = dataSource,
                    localJdbi = Jdbi.create(ConnectionFactory {
                        val connection = dataSource.connection
                        try {
                            connection.configureSqlite()
                            connection
                        } catch (failure: Throwable) {
                            connection.close()
                            throw failure
                        }
                    }).installGenericPlugins().also {
                        it.registerArgument(UUIDArgumentFactory())
                        it.registerArgument(LocalDateArgumentFactory())
                        it.registerArgument(LocalDateTimeArgumentFactory())
                        it.registerArgument(InstantArgumentFactory())
                        it.registerColumnMapper(LocalDate::class.java, LocalDateColumnMapper)
                        it.registerColumnMapper(LocalDateTime::class.java, LocalDateTimeColumnMapper)
                        it.registerColumnMapper(Instant::class.java, InstantColumnMapper)
                        it.installPlugin(SQLitePlugin())
                    },
                    dialect = SQLITE,
                    sqlQueryGenerator = SqliteQueryGenerator,
                    changelogBuilder = ChangelogBuilder(SqliteSchemeGenerator, RAW)
                )
            )
        }
    }
}

fun createGenericJdbi(dataSource: HikariDataSource): Jdbi =
    Jdbi.create(dataSource).installGenericPlugins()

private fun Jdbi.installGenericPlugins(): Jdbi =
    installPlugin(SqlObjectPlugin())
        .installPlugin(Jackson2Plugin())
        .installPlugin(KotlinPlugin())
        .installPlugin(KotlinSqlObjectPlugin())
        .also {
            it.configure(SqlStatements::class.java) { statements -> statements.isUnusedBindingAllowed = false }
        }