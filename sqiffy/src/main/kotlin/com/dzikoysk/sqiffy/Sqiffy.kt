package com.dzikoysk.sqiffy

import com.dzikoysk.sqiffy.dialect.MySqlDatabase
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.dialect.postgres.PostgresDatabase
import com.dzikoysk.sqiffy.shared.jdbcDriver
import com.zaxxer.hikari.HikariDataSource

object Sqiffy {

    private val h2Mode = Regex(";MODE=(PostgreSQL|MySQL|MariaDB)(?:;|$)", RegexOption.IGNORE_CASE)

    fun createDatabase(
        logger: SqiffyLogger = StdoutSqiffyLogger(),
        dataSource: HikariDataSource
    ): SqiffyDatabase<*> {
        val url = requireNotNull(dataSource.jdbcUrl) { "A JDBC URL is required for dialect detection" }
        val driver = url.jdbcDriver()
        val dialect = if (driver == "h2") h2Mode.find(url)?.groupValues?.get(1)?.lowercase() else driver
        return when (dialect) {
            "sqlite" -> SqliteDatabase.createSqliteDatabase(logger, dataSource)
            "postgresql" -> PostgresDatabase.createPostgresDatabase(logger, dataSource)
            "mysql", "mysql+srv", "mariadb" -> MySqlDatabase.createMySQLDatabase(logger, dataSource)
            else -> throw IllegalArgumentException("Unsupported dialect for JDBC driver ${driver ?: "unknown"}")
        }
    }

}
