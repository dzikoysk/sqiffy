package com.dzikoysk.sqiffy.changelog.generator.dialects

import com.dzikoysk.sqiffy.changelog.EnumState
import com.dzikoysk.sqiffy.changelog.Enums
import com.dzikoysk.sqiffy.changelog.generator.SqlFunctionGenerator
import com.dzikoysk.sqiffy.definition.DataType
import com.dzikoysk.sqiffy.definition.DataType.BINARY
import com.dzikoysk.sqiffy.definition.DataType.DATE
import com.dzikoysk.sqiffy.definition.DataType.DATETIME
import com.dzikoysk.sqiffy.definition.DataType.DOUBLE
import com.dzikoysk.sqiffy.definition.DataType.ENUM
import com.dzikoysk.sqiffy.definition.DataType.SERIAL
import com.dzikoysk.sqiffy.definition.DataType.BIGSERIAL
import com.dzikoysk.sqiffy.definition.DataType.TIMESTAMP
import com.dzikoysk.sqiffy.definition.DataType.UUID_TYPE
import com.dzikoysk.sqiffy.definition.PropertyData
import com.dzikoysk.sqiffy.shared.multiline

object PostgreSqlSchemeGenerator : AlterableSqlSchemeGenerator(), SqlFunctionGenerator {

    override fun retypeColumn(tableName: String, oldProperty: PropertyData, newProperty: PropertyData, enums: Enums): String =
        multiline(
            """
            ALTER TABLE ${tableName.toQuoted()} ALTER COLUMN ${newProperty.name.toQuoted()} SET DATA TYPE ${createDataType(newProperty, enums)};
            ALTER TABLE ${tableName.toQuoted()} ALTER COLUMN ${newProperty.name.toQuoted()} ${
                when {
                    newProperty.nullable -> "DROP NOT NULL;"
                    else -> "SET NOT NULL;"
                }
            }
        """
        )

    override fun createEnum(name: String, values: List<String>): String =
        """CREATE TYPE ${name.toQuoted()} AS ENUM (${values.joinToString(separator = ", ") { "'$it'" }});"""

    override fun addEnumValues(enum: EnumState, values: List<String>, inUse: List<Pair<String, PropertyData>>): String =
        values.joinToString(separator = "\n") {
            """ALTER TYPE ${enum.name.toQuoted()} ADD VALUE '$it';"""
        }

    override fun removeForeignKey(tableName: String, name: String): String =
        """ALTER TABLE ${tableName.toQuoted()} DROP CONSTRAINT ${name.toQuoted()}"""

    override fun removeIndex(tableName: String, name: String): String =
        """DROP INDEX ${name.toQuoted()}"""

    override fun createDataType(property: PropertyData, availableEnums: Enums): String =
        when (property.type) {
            SERIAL -> "SERIAL"
            BIGSERIAL -> "BIGSERIAL"
            UUID_TYPE -> "UUID"
            ENUM -> property.enumDefinition
                ?.let { availableEnums.getEnum(it.getMappedTypeDefinition()) }
                ?.name
                ?.toQuoted()
                ?: throw IllegalStateException("Missing enum data for property '${property.name}'")
            BINARY -> "BYTEA"
            DOUBLE -> "DOUBLE PRECISION"
            DATETIME -> "TIMESTAMP WITHOUT TIME ZONE"
            TIMESTAMP -> "TIMESTAMP WITH TIME ZONE"
            else -> createRegularDataType(property)
        }

    override fun createSqlDefault(rawDefault: String, property: PropertyData, dataType: DataType): String? =
        when (dataType) {
            BINARY -> "BYTEA('$rawDefault')"
            DATE -> "TO_DATE('$rawDefault','YYYY-MM-DD')"
            DATETIME-> "TO_TIMESTAMP('$rawDefault', 'YYYY-MM-DDTHH24:MI:SS')"
            TIMESTAMP -> "TO_TIMESTAMP('$rawDefault', 'YYYY-MM-DDTHH24:MI:SS.MSZ')"
            else -> null
        }

    override fun createFunction(name: String, parameters: Array<String>, returnType: String, body: String): String =
        """
            CREATE OR REPLACE FUNCTION $name(${parameters.joinToString(separator = ", ")}) RETURNS $returnType AS
            %s
        """.trimIndent().format(body)

}