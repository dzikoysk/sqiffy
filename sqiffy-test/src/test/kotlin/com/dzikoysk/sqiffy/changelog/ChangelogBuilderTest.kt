package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.SqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.MySqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.PostgreSqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.NamingStrategy.RAW
import com.dzikoysk.sqiffy.e2e.GuildDefinition
import com.dzikoysk.sqiffy.e2e.UserDefinition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow

internal fun table(name: String, vararg versions: DefinitionVersion): ParsedDefinition {
    val definition = Definition(versions = arrayOf(*versions)).toData(RuntimeTypeFactory())
    return ParsedDefinition(name, "example", name, definition, emptyList())
}

class ChangelogBuilderTest {

    private val first = DefinitionVersion(
        version = "1", name = "items",
        properties = arrayOf(Property(name = "id", type = DataType.INT)),
        constraints = arrayOf(Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk", on = arrayOf("id")))
    )

    @Test
    fun `should reject two definitions for the same table`() {
        val builder = ChangelogBuilder(SqliteSchemeGenerator, RAW)
        assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("A", first), table("B", first))) }
            .hasMessageContaining("items").hasMessageContaining("already defined")
    }

    @Test
    fun `should never remove a primary key as a foreign key`() {
        val remove = DefinitionVersion(version = "2", constraints = arrayOf(
            Constraint(ConstraintDefinitionType.REMOVE_CONSTRAINT, ConstraintType.FOREIGN_KEY, "pk")
        ))
        val duplicate = DefinitionVersion(version = "2", indices = arrayOf(Index(type = IndexType.INDEX, name = "pk", columns = arrayOf("id"))))
        for (generator in listOf(SqliteSchemeGenerator, PostgreSqlSchemeGenerator, MySqlSchemeGenerator)) {
            val builder = ChangelogBuilder(generator, RAW)
            assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("Item", first, remove))) }.hasMessageContaining("FOREIGN_KEY")
            assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("Item", first, duplicate))) }.hasMessageContaining("pk")
        }
    }

    @Test
    fun `should only require alter support for operations that need it`() {
        val custom = object : SqlSchemeGenerator by PostgreSqlSchemeGenerator {}
        val builder = ChangelogBuilder(custom, RAW)
        val plain = DefinitionVersion(version = "1", name = "items", properties = first.properties)
        val changes = builder.generateChangeLog(emptyList(), listOf(table("Item", plain)))
        assertThat(changes.getAllChanges().single().changes.single().query).startsWith("CREATE TABLE")
        assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("Item", first))) }.hasMessageContaining("ALTER TABLE")
    }

    @Test
    fun `should allow a unique index before retiring a regular index on a renamed column`() {
        val create = DefinitionVersion(version = "1", name = "items", properties = first.properties,
            indices = arrayOf(Index(type = IndexType.INDEX, name = "i", columns = arrayOf("id"))))
        val change = DefinitionVersion(version = "2",
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.RENAME, name = "id", rename = "code")),
            indices = arrayOf(
                Index(type = IndexType.UNIQUE_INDEX, name = "u", columns = arrayOf("code")),
                Index(operation = IndexDefinitionOperation.REMOVE_INDEX, type = IndexType.INDEX, name = "i")
            )
        )
        val changes = ChangelogBuilder(PostgreSqlSchemeGenerator, RAW).generateChangeLog(emptyList(), listOf(table("Item", create, change)))
        assertThat(changes.getAllChanges().last().changes.map { it.query }).containsExactly(
            """ALTER TABLE "items" RENAME COLUMN "id" TO "code"""",
            """CREATE UNIQUE INDEX "u" ON "items" ("code")""",
            """DROP INDEX "i""""
        )
    }


    @Test
    fun testBaseSchemeGenerator() {
        val baseSchemeGenerator = ChangelogBuilder(MySqlSchemeGenerator, RAW)
        val changeLog = baseSchemeGenerator.generateChangeLogAtRuntime(tables = listOf(UserDefinition::class, GuildDefinition::class))

        changeLog.getAllChanges().forEach { (version, changes) ->
            println(version)
            changes.forEach { println("  $it") }
        }
    }

    @Test
    fun `should ignore duplicated classes`() {
        assertDoesNotThrow {
            val builder = ChangelogBuilder(MySqlSchemeGenerator, RAW)
            builder.generateChangeLogAtRuntime(tables = listOf(UserDefinition::class, UserDefinition::class))
        }
    }

}