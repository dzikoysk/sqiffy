package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.DataType
import com.dzikoysk.sqiffy.definition.DataType.*
import com.dzikoysk.sqiffy.definition.DefinitionVersion
import com.dzikoysk.sqiffy.definition.Index
import com.dzikoysk.sqiffy.definition.IndexType
import com.dzikoysk.sqiffy.definition.NamingStrategy
import com.dzikoysk.sqiffy.definition.Property
import com.dzikoysk.sqiffy.e2e.RoleDefinition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

internal class SqliteSchemaTest {

    private fun createTable(column: Property): String {
        val version = DefinitionVersion(version = "1.0.0", name = "items", properties = arrayOf(column))
        val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW)
            .generateChangeLog(emptyList(), listOf(table("Items", version)))
        return changes.getAllChanges().first().changes.single().query
    }

    @Test
    fun `should identify the column when a varchar size is missing or invalid`() {
        for (size in listOf(null, "zero", "0")) {
            val column = if (size == null) Property(name = "title", type = VARCHAR)
                else Property(name = "title", type = VARCHAR, details = size)
            assertThatThrownBy { createTable(column) }.isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("varchar size").hasMessageContaining("title")
        }
    }

    @Test
    fun `should require enum values when the column is created`() {
        val role = Property(name = "role", type = ENUM, enumDefinition = RoleDefinition::class)
        val version = DefinitionVersion(version = "0.9.0", name = "items", properties = arrayOf(role))
        val builder = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW)
        assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("Items", version))) }
            .hasMessageContaining("No values for enum role")
    }

    @Test
    fun `should check SQLite table index and column names before generating migrations`() {
        val builder = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW)
        val id = Property(name = "id", type = INT)
        val items = table("Items", DefinitionVersion(version = "1", name = "items", properties = arrayOf(id)))
        val index = Index(type = IndexType.INDEX, name = "ITEMS", columns = arrayOf("id"))
        for (invalid in listOf(
            DefinitionVersion(version = "1", name = "Items", properties = arrayOf(id)),
            DefinitionVersion(version = "1", name = "other", properties = arrayOf(id), indices = arrayOf(index)),
            DefinitionVersion(version = "1", name = "other", properties = arrayOf(id, Property(name = "ID", type = INT)))
        )) {
            assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(items, table("Other", invalid))) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    // Verification compares sqlite_schema.sql exactly, including the two spaces before NOT NULL.
    @Test
    fun `should keep the stored SQLite column definitions stable`() {
        fun check(type: DataType, expected: String, details: String = "") {
            val property = when {
                type == ENUM -> Property(name = "v", type = type, enumDefinition = RoleDefinition::class)
                details.isEmpty() -> Property(name = "v", type = type)
                else -> Property(name = "v", type = type, details = details)
            }
            assertThat(createTable(property)).describedAs(type.name).isEqualTo("""CREATE TABLE "items" ("v" $expected)""")
        }

        check(SERIAL, """INTEGER PRIMARY KEY AUTOINCREMENT  NOT NULL CHECK (typeof("v") = 'integer' AND "v" BETWEEN -2147483648 AND 2147483647)""")
        check(BIGSERIAL, "INTEGER PRIMARY KEY AUTOINCREMENT  NOT NULL")
        check(INT, """INT  NOT NULL CHECK (typeof("v") = 'integer' AND "v" BETWEEN -2147483648 AND 2147483647)""")
        check(LONG, """BIGINT  NOT NULL CHECK (typeof("v") = 'integer')""")
        check(FLOAT, """FLOAT  NOT NULL CHECK (typeof("v") IN ('integer', 'real'))""")
        check(DOUBLE, """REAL  NOT NULL CHECK (typeof("v") IN ('integer', 'real'))""")
        check(NUMERIC, """TEXT COLLATE sqiffy_decimal  NOT NULL CHECK (typeof("v") = 'text' AND sqiffy_decimal_valid("v", 0, 0))""")
        check(DECIMAL, """TEXT COLLATE sqiffy_decimal  NOT NULL CHECK (typeof("v") = 'text' AND sqiffy_decimal_valid("v", 8, 2))""", "8,2")
        check(BOOLEAN, """BOOLEAN  NOT NULL CHECK ("v" IN (0, 1))""")
        check(BINARY, """BLOB  NOT NULL CHECK (typeof("v") = 'blob')""")
        check(TEXT, "TEXT  NOT NULL")
        check(CHAR, """CHAR(1)  NOT NULL CHECK (typeof("v") = 'text' AND length("v") = 1 AND unicode("v") <= 65535 AND instr("v", char(0)) = 0)""", "1")
        check(VARCHAR, """VARCHAR(24)  NOT NULL CHECK (typeof("v") = 'text' AND length("v") <= 24 AND instr("v", char(0)) = 0)""", "24")
        check(ENUM, """TEXT  NOT NULL CHECK ("v" IN ('ADMIN', 'USER'))""")
        check(UUID_TYPE, """TEXT COLLATE NOCASE  NOT NULL CHECK (typeof("v") = 'text' AND length("v") = 36 AND "v" GLOB '????????-????-????-????-????????????' """ +
            """AND length(replace("v", '-', '')) = 32 AND "v" NOT GLOB '*[^0-9a-fA-F-]*' AND instr("v", char(0)) = 0)""")
        check(DATE, """TEXT  NOT NULL CHECK ("v" = sqiffy_date("v"))""")
        check(DATETIME, """TEXT  NOT NULL CHECK ("v" = sqiffy_datetime("v"))""")
        check(TIMESTAMP, """TEXT  NOT NULL CHECK ("v" = sqiffy_instant("v"))""")
    }
}
