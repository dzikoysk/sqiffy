package com.dzikoysk.sqiffy.dialect

import com.dzikoysk.sqiffy.shared.sqliteInstantFormat
import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.math.MathContext
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.Collections
import java.util.WeakHashMap
import org.sqlite.Collation
import org.sqlite.Function
import org.sqlite.SQLiteConnection

private val configuredConnections = Collections.synchronizedMap(WeakHashMap<SQLiteConnection, Unit>())

internal fun HikariDataSource.openSqliteConnection(): Connection {
    val connection = getConnection()
    try {
        connection.configureSqlite()
        return connection
    } catch (failure: Throwable) {
        connection.close()
        throw failure
    }
}

private fun Connection.configureSqlite() {
    val sqlite = unwrap(SQLiteConnection::class.java)
    createStatement().use { statement ->
        statement.execute("PRAGMA foreign_keys=ON")
        statement.executeQuery("PRAGMA foreign_keys").use {
            check(it.next() && it.getInt(1) == 1) { "SQLite foreign keys must be enabled before starting a transaction" }
        }
    }

    configuredConnections.computeIfAbsent(sqlite, ::registerSqliteFunctions)
}

private fun SQLiteConnection.textFunction(name: String, convert: (String) -> String) {
    Function.create(this, name, object : Function() {
        override fun xFunc() {
            val value = value_text(0) ?: return result()
            result(convert(value))
        }
    }, 1, Function.FLAG_DETERMINISTIC)
}

private fun registerSqliteFunctions(sqlite: SQLiteConnection) {
    Function.create(sqlite, "sqiffy_decimal_valid", object : Function() {
        override fun xFunc() {
            val value = value_text(0)?.toBigDecimalOrNull() ?: return result(0)
            val precision = value_int(1)
            val scale = value_int(2)
            val normalized = value.stripTrailingZeros()
            val valid = precision == 0 || (normalized.scale() <= scale && normalized.precision() - normalized.scale() <= precision - scale)
            result(if (valid || value.signum() == 0) 1 else 0)
        }
    }, 3, Function.FLAG_DETERMINISTIC)
    sqlite.textFunction("sqiffy_instant") { sqliteInstantFormat.format(Instant.parse(it)) }
    sqlite.textFunction("sqiffy_date") { LocalDate.parse(it).toString() }
    sqlite.textFunction("sqiffy_datetime") { LocalDateTime.parse(it).toString() }
    Function.create(sqlite, "sqiffy_integer", object : Function() {
        override fun xFunc() {
            val value = value_text(0) ?: return result()
            val decimal = value.toBigDecimalOrNull() ?: return error("Invalid SQLite integer '$value'")
            try {
                result(decimal.longValueExact())
            } catch (_: ArithmeticException) {
                error("Cannot convert '$value' to an exact SQLite integer")
            }
        }
    }, 1, Function.FLAG_DETERMINISTIC)
    Function.create(sqlite, "sqiffy_real_text", object : Function() {
        override fun xFunc() {
            result(value_double(0).toBigDecimal().toPlainString())
        }
    }, 1, Function.FLAG_DETERMINISTIC)
    Function.create(sqlite, "sqiffy_sum", DecimalAggregate(average = false), 1, 0)
    Function.create(sqlite, "sqiffy_avg", DecimalAggregate(average = true), 1, 0)
    Collation.create(sqlite, "sqiffy_decimal", object : Collation() {
        override fun xCompare(left: String, right: String): Int =
            left.toBigDecimal().compareTo(right.toBigDecimal())
    })
    Function.create(sqlite, "sqiffy_decimal_math", object : Function() {
        override fun xFunc() {
            val left = value_text(0)?.toBigDecimal() ?: return result()
            val right = value_text(2)?.toBigDecimal() ?: return result()
            val number = when (value_text(1)) {
                "+" -> left.add(right)
                "-" -> left.subtract(right)
                "*" -> left.multiply(right)
                "/" -> left.divide(right, MathContext.DECIMAL128)
                "%" -> left.remainder(right)
                else -> return error("Unknown decimal operator")
            }
            result(number.toPlainString())
        }
    }, 3, Function.FLAG_DETERMINISTIC)
}

private class DecimalAggregate(private val average: Boolean) : Function.Aggregate() {
    private var total = BigDecimal.ZERO
    private var count = 0L

    override fun xStep() {
        val value = value_text(0) ?: return
        total = total.add(value.toBigDecimal())
        count++
    }

    override fun xFinal() {
        if (count == 0L) return result()
        val value = if (average) total.divide(count.toBigDecimal(), MathContext.DECIMAL128) else total
        result(value.toPlainString())
    }
}
