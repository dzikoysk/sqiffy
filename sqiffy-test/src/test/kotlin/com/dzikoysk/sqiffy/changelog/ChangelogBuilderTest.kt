package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.generator.SqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.MySqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.PostgreSqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.definition.NamingStrategy.RAW
import com.dzikoysk.sqiffy.e2e.GuildDefinition
import com.dzikoysk.sqiffy.e2e.RoleDefinition
import com.dzikoysk.sqiffy.e2e.UserDefinition
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.processor.generators.LiquibaseGenerator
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
    fun `should catch conflicting numeric version order across independent tables`() {
        fun at(name: String, version: String) = table(name, DefinitionVersion(version = version, name = name, properties = first.properties))
        for (generator in listOf(SqliteSchemeGenerator, PostgreSqlSchemeGenerator, MySqlSchemeGenerator)) {
            val builder = ChangelogBuilder(generator, RAW)
            val tables = listOf(at("a", "1.0.9"), at("b", "1.0.10"))
            val changes = builder.generateChangeLog(emptyList(), tables)
            assertThatThrownBy { SqiffyMigrator(changes) }.hasMessageContaining("1.0.10").hasMessageContaining("1.0.9")
            val files = mutableListOf<String>()
            LiquibaseGenerator { path, _ -> files.add(path) }.generateLiquibaseChangeLog("sqiffy", changes)
            assertThat(files.map { it.substringBeforeLast('/') }).contains("liquibase/1.0.9", "liquibase/1.0.10")
            val valid = builder.generateChangeLog(emptyList(), listOf(at("b", "1.0.10"), at("a", "1.0.09")))
            assertDoesNotThrow { SqiffyMigrator(valid) }
            assertThat(valid.getAllChanges().map { it.version }).containsExactly("1.0.09", "1.0.10")
        }
    }

    @Test
    fun `should only resolve enum definitions on column creation`() {
        val role = Property(name = "role", type = DataType.ENUM, enumDefinition = RoleDefinition::class)
        val create = DefinitionVersion(version = "1.0.0", name = "items", properties = first.properties + role)
        val remove = DefinitionVersion(version = "1.0.1", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.REMOVE, name = "role", type = DataType.ENUM)
        ))
        for (generator in listOf(SqliteSchemeGenerator, PostgreSqlSchemeGenerator, MySqlSchemeGenerator)) {
            val builder = ChangelogBuilder(generator, RAW)
            assertDoesNotThrow { builder.generateChangeLog(emptyList(), listOf(table("Item", create, remove))) }
        }
    }

    @Test
    fun `should reject two definitions for the same table`() {
        val builder = ChangelogBuilder(SqliteSchemeGenerator, RAW)
        assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("A", first), table("B", first))) }
            .hasMessageContaining("items").hasMessageContaining("already defined")
    }

    @Test
    fun `should allow a foreign key and its supporting index to have the same name`() {
        val parent = table(UserDefinition::class.qualifiedName!!, first)
        val fk = Constraint(type = ConstraintType.FOREIGN_KEY, name = "owner_idx", on = arrayOf("owner"),
            referenced = UserDefinition::class, references = "id")
        val index = Index(type = IndexType.INDEX, name = "owner_idx", columns = arrayOf("owner"))
        for (indexFirst in listOf(false, true)) {
            val child = table("Child",
                DefinitionVersion(version = "1", name = "child", properties = arrayOf(Property(name = "owner", type = DataType.INT)),
                    indices = if (indexFirst) arrayOf(index) else emptyArray()),
                DefinitionVersion(version = "2", constraints = arrayOf(fk), indices = if (indexFirst) emptyArray() else arrayOf(index))
            )
            val changes = ChangelogBuilder(PostgreSqlSchemeGenerator, RAW).generateChangeLog(emptyList(), listOf(parent, child))
            assertThat(changes.getAllChanges().flatMap { it.changes }.count { "owner_idx" in it.query }).isEqualTo(2)
        }
    }

    @Test
    fun `should never remove a primary key as a foreign key`() {
        val remove = DefinitionVersion(version = "2", constraints = arrayOf(
            Constraint(ConstraintDefinitionType.REMOVE_CONSTRAINT, ConstraintType.FOREIGN_KEY, "pk")
        ))
        for (generator in listOf(SqliteSchemeGenerator, PostgreSqlSchemeGenerator, MySqlSchemeGenerator)) {
            val builder = ChangelogBuilder(generator, RAW)
            assertThatThrownBy { builder.generateChangeLog(emptyList(), listOf(table("Item", first, remove))) }.hasMessageContaining("FOREIGN_KEY")
        }
    }

    @Test
    fun `should respect database specific index and constraint namespaces`() {
        val postgres = ChangelogBuilder(PostgreSqlSchemeGenerator, RAW)
        val mysql = ChangelogBuilder(MySqlSchemeGenerator, RAW)
        val sqlite = ChangelogBuilder(SqliteSchemeGenerator, RAW)
        val index = Index(type = IndexType.INDEX, name = "pk", columns = arrayOf("id"))
        val shared = listOf(table("Items", first, DefinitionVersion(version = "2", indices = arrayOf(index))))
        val parent = table(UserDefinition::class.qualifiedName!!, first)
        val keys = listOf(parent, table("Copy", DefinitionVersion(version = "1", name = "copy",
            properties = first.properties, constraints = first.constraints)))
        val collision = listOf(parent, table("Copy", DefinitionVersion(version = "1", name = "copy",
            properties = first.properties, indices = arrayOf(index))))
        for (tables in listOf(shared, keys, collision)) {
            assertThatThrownBy { postgres.generateChangeLog(emptyList(), tables) }.hasMessageContaining("pk")
            assertDoesNotThrow { mysql.generateChangeLog(emptyList(), tables) }
            assertDoesNotThrow { sqlite.generateChangeLog(emptyList(), tables) }
        }

        fun child(name: String) = table(name, DefinitionVersion(version = "1", name = name, properties = first.properties,
            constraints = arrayOf(Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk", on = arrayOf("id"),
                referenced = UserDefinition::class, references = "id"))))
        val children = listOf(parent, child("one"), child("two"))
        assertThatThrownBy { mysql.generateChangeLog(emptyList(), children) }.hasMessageContaining("fk")
        assertDoesNotThrow { postgres.generateChangeLog(emptyList(), children) }
        assertDoesNotThrow { sqlite.generateChangeLog(emptyList(), children) }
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
    fun `should allow replacing a renamed index before retiring the old one`() {
        val create = DefinitionVersion(version = "1", name = "items", properties = first.properties,
            indices = arrayOf(Index(type = IndexType.INDEX, name = "original", columns = arrayOf("id"))))
        val rename = DefinitionVersion(version = "2",
            properties = arrayOf(Property(operation = PropertyDefinitionOperation.RENAME, name = "id", rename = "code")))
        val replace = DefinitionVersion(version = "3", indices = arrayOf(
            Index(type = IndexType.INDEX, name = "replacement", columns = arrayOf("code")),
            Index(operation = IndexDefinitionOperation.REMOVE_INDEX, type = IndexType.INDEX, name = "original")
        ))
        for (generator in listOf(SqliteSchemeGenerator, PostgreSqlSchemeGenerator, MySqlSchemeGenerator)) {
            val tables = listOf(table("Item", create, rename, replace))
            val changes = ChangelogBuilder(generator, RAW).generateChangeLog(emptyList(), tables)
            assertThat(changes.getAllChanges().last().changes.map { it.description })
                .containsExactlyInAnyOrder("create-index-replacement", "remove-index-original")
        }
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