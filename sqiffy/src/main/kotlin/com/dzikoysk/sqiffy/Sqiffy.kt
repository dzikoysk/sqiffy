package com.dzikoysk.sqiffy

import com.dzikoysk.sqiffy.dialect.MySqlDatabase
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.dialect.postgres.PostgresDatabase
import com.zaxxer.hikari.HikariDataSource

object Sqiffy {

    fun createDatabase(
        logger: SqiffyLogger = StdoutSqiffyLogger(),
        dataSource: HikariDataSource
    ): SqiffyDatabase<*> =
        with(dataSource.jdbcUrl) {
            when {
                startsWith("jdbc:sqlite:", ignoreCase = true) -> SqliteDatabase.createSqliteDatabase(logger, dataSource)
                startsWith("jdbc:postgresql:", ignoreCase = true) -> PostgresDatabase.createPostgresDatabase(logger, dataSource)
                startsWith("jdbc:mysql:", ignoreCase = true) ||
                    startsWith("jdbc:mariadb:", ignoreCase = true) ||
                    (startsWith("jdbc:h2:", ignoreCase = true) && contains(";MODE=MySQL", ignoreCase = true)) ->
                    MySqlDatabase.createMySQLDatabase(logger, dataSource)
                else -> throw IllegalArgumentException("Unsupported dialect for $this")
            }
        }

}
