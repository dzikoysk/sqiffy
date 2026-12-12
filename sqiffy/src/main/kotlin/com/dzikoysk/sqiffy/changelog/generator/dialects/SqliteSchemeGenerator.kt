package com.dzikoysk.sqiffy.changelog.generator.dialects

import com.dzikoysk.sqiffy.changelog.EnumState
import com.dzikoysk.sqiffy.changelog.Enums
import com.dzikoysk.sqiffy.definition.DataType
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.definition.PropertyData
import com.dzikoysk.sqiffy.shared.sqliteInstantFormat
import java.time.Instant
import java.time.LocalDateTime

object SqliteSchemeGenerator : GenericSqlSchemeGenerator() {

    override fun createEnum(name: String, values: List<String>): String? =
        null

    override fun addEnumValues(enum: EnumState, values: List<String>, inUse: List<Pair<String, PropertyData>>): String? =
        null

    override fun renameTable(currentName: String, renameTo: String): String =
        "ALTER TABLE ${currentName.toQuoted()} RENAME TO ${renameTo.toQuoted()}"

    override fun removeIndex(tableName: String, name: String): String =
        "DROP INDEX ${name.toQuoted()}"

    override fun createDataType(property: PropertyData, availableEnums: Enums): String =
        when (property.type) {
            SERIAL, BIGSERIAL -> "INTEGER PRIMARY KEY AUTOINCREMENT"
            UUID_TYPE, ENUM, DATE, DATETIME, TIMESTAMP -> "TEXT"
            BINARY -> "BLOB"
            DOUBLE -> "REAL"
            DECIMAL, NUMERIC -> "TEXT COLLATE sqiffy_decimal"
            else -> createRegularDataType(property)
        }

    internal fun column(property: PropertyData, enums: Enums): String =
        "${property.name.toQuoted()} ${createDataTypeWithAttributes(property, enums)}"

    override fun createDataTypeWithAttributes(property: PropertyData, availableEnums: Enums): String {
        val column = property.name.toQuoted()
        val check = when (property.type) {
            INT -> "typeof($column) = 'integer' AND $column BETWEEN -2147483648 AND 2147483647"
            LONG -> "typeof($column) = 'integer'"
            FLOAT, DOUBLE -> "typeof($column) IN ('integer', 'real')"
            NUMERIC, DECIMAL -> {
                val parts = property.details?.split(',')?.map { it.trim().toInt() }.orEmpty()
                val precision = parts.firstOrNull() ?: 0
                val scale = parts.getOrNull(1) ?: 0
                require(parts.isEmpty() || (parts.size <= 2 && precision > 0 && scale in 0..precision)) {
                    "Invalid SQLite decimal precision for ${property.name}"
                }
                "sqiffy_decimal_valid($column, $precision, $scale)"
            }
            BOOLEAN -> "$column IN (0, 1)"
            CHAR, VARCHAR -> "length($column) <= ${property.details!!.toInt()}"
            UUID_TYPE -> "length($column) = 36 AND $column GLOB '????????-????-????-????-????????????' " +
                "AND length(replace($column, '-', '')) = 32 AND $column NOT GLOB '*[^0-9a-fA-F-]*'"
            ENUM -> {
                val definition = requireNotNull(property.enumDefinition)
                val values = availableEnums.getEnum(definition.getMappedTypeDefinition())?.values
                    ?: error("No values for enum ${definition.name} in this version")
                "$column IN (${values.joinToString { it.literal() }})"
            }
            else -> null
        }
        return super.createDataTypeWithAttributes(property, availableEnums).trimEnd() +
            (check?.let { if (property.nullable) " CHECK ($column IS NULL OR ($it))" else " CHECK ($it)" } ?: "")
    }

    override fun createSqlDefault(rawDefault: String, property: PropertyData, dataType: DataType): String? =
        when (dataType) {
            BINARY -> "X'${rawDefault.toByteArray().joinToString("") { "%02x".format(it) }}'"
            TIMESTAMP -> sqliteInstantFormat.format(Instant.parse(rawDefault)).literal()
            DATETIME -> LocalDateTime.parse(rawDefault).toString().literal()
            DATE, CHAR, VARCHAR, TEXT, UUID_TYPE, ENUM, NUMERIC, DECIMAL -> rawDefault.literal()
            else -> null
        }

    internal fun String.literal(): String =
        "'${replace("'", "''")}'"

    override fun String.toQuoted(): String =
        "\"${replace("\"", "\"\"")}\""
}
