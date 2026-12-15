package com.dzikoysk.sqiffy.changelog

import com.dzikoysk.sqiffy.changelog.builders.ChangelogConstraintsBuilder
import com.dzikoysk.sqiffy.changelog.builders.ChangelogEnumBuilder
import com.dzikoysk.sqiffy.changelog.builders.ChangelogIndicesBuilder
import com.dzikoysk.sqiffy.changelog.builders.ChangelogPropertiesBuilder
import com.dzikoysk.sqiffy.changelog.builders.VersionedFunctionBuilder
import com.dzikoysk.sqiffy.changelog.generator.SqlAlterTableGenerator
import com.dzikoysk.sqiffy.changelog.generator.SqlFunctionGenerator
import com.dzikoysk.sqiffy.changelog.generator.SqlSchemeGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.definition.DataType
import com.dzikoysk.sqiffy.definition.Definition
import com.dzikoysk.sqiffy.definition.DefinitionVersionData
import com.dzikoysk.sqiffy.definition.FunctionDefinition
import com.dzikoysk.sqiffy.definition.FunctionDefinitionData
import com.dzikoysk.sqiffy.definition.NamingStrategy
import com.dzikoysk.sqiffy.definition.ParsedDefinition
import com.dzikoysk.sqiffy.definition.PropertyData
import com.dzikoysk.sqiffy.definition.RuntimeTypeFactory
import com.dzikoysk.sqiffy.definition.TypeFactory
import com.dzikoysk.sqiffy.definition.toData
import com.dzikoysk.sqiffy.definition.toFunctionData
import com.dzikoysk.sqiffy.definition.toPropertyData
import java.util.ArrayDeque
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.findAnnotations

class ChangelogBuilder(
    private val sqlSchemeGenerator: SqlSchemeGenerator,
    private val namingStrategy: NamingStrategy,
    private val typeFactory: TypeFactory = RuntimeTypeFactory(),
) {

    private val propertiesBuilder = ChangelogPropertiesBuilder()
    private val constraintsBuilder = ChangelogConstraintsBuilder()
    private val indicesBuilder = ChangelogIndicesBuilder()

    internal class ChangeLogGeneratorContext(
        val typeFactory: TypeFactory,
        private val sqlSchemeGenerator: SqlSchemeGenerator,
        val currentEnums: Enums,
        val currentScheme: MutableList<TableAnalysisState>,
        val changeToApply: DefinitionVersionData,
        private val changes: MutableList<Change>,
        val state: TableAnalysisState
    ) {

        fun registerChange(supplier: SqlAlterTableGenerator.() -> Pair<String, String>) {
            // SQLite renders the entire version once all constraints and indices have been resolved.
            if (sqlSchemeGenerator === SqliteSchemeGenerator) return
            require(sqlSchemeGenerator is SqlAlterTableGenerator) { "Missing ALTER TABLE support for $sqlSchemeGenerator" }
            val (description, query) = sqlSchemeGenerator.supplier()
            if (query.isNotBlank()) changes.add(Change(description, query))
        }

        fun checkIfConstraintOrIndexNameAlreadyUsed(name: String) =
            currentScheme
                .flatMap { table ->
                    val constraints = table.constraints.map { table.tableName to it }
                    val indices = table.indices.map { table.tableName to it.name }
                    constraints + indices
                }
                .firstOrNull { (_, constraint) -> constraint == name }
                ?.also { (table, constraint) ->
                    throw IllegalStateException("Constraint (or Index) with name '${constraint}' defined in table '${this.state.tableName}' already exists in table '$table'")
                }
    }

    fun generateChangeLogAtRuntime(tables: Collection<KClass<*>>): Changelog =
        generateChangeLogAtRuntime(emptyList(), tables)

    internal fun generateChangeLogAtRuntime(functions: Collection<KProperty<*>>, tables: Collection<KClass<*>>): Changelog =
        generateChangeLog(
            functions = functions
                .toSet()
                .flatMap { it.findAnnotations<FunctionDefinition>() }
                .map { it.toFunctionData() },
            tables = tables
                .toSet()
                .map {
                    it.findAnnotation<Definition>()!!.toData(typeFactory).let { data ->
                        ParsedDefinition(
                            source = it.qualifiedName!!,
                            packageName = it.java.`package`.name,
                            name = it::class.simpleName!!.substringBeforeLast("Definition"),
                            definition = data,
                            implements = data.implements,
                        )
                    }
                }
        )

    fun generateChangeLog(functions: List<FunctionDefinitionData>, tables: List<ParsedDefinition>): Changelog {
        val propertiesState = mutableMapOf<Version, MutableMap<String, List<PropertyData>>>()

        val tableStates = tables.associateWith {
            TableAnalysisState(
                changesToApply = ArrayDeque(it.definition.versions),
                source = it.source,
                tableName = it.definition.versions
                    .firstOrNull()
                    ?.name
                    ?: throw IllegalStateException("Class ${it.source} has @Definition annotation without any scheme version"),
            )
        }

        val sqlite = sqlSchemeGenerator === SqliteSchemeGenerator
        val schemas = linkedMapOf<Version, SqliteSchema>()
        val tableVersions = tables.flatMap { it.definition.versions }
        val allVersions = tableVersions.mapTo(sortedSetOf()) { it.version }
        if (sqlite) {
            // SQLite CHECK constraints also change on versions that only add enum values.
            tableVersions.flatMap { it.properties }
                .filter { it.type == DataType.ENUM }
                .flatMap { it.toPropertyData(typeFactory, namingStrategy).enumDefinition!!.versions }
                .mapTo(allVersions) { it.version }
        }

        val changelogEnumBuilder = ChangelogEnumBuilder(
            sqlSchemeGenerator = sqlSchemeGenerator,
            allVersions = allVersions.toList()
        )

        val schemeChanges = mutableListOf<SchemeChange>()
        val currentScheme = mutableListOf<TableAnalysisState>()

        for (version in allVersions) {
            val changes = mutableListOf<Change>()
            val currentEnums = Enums(
                availableEnums = { changelogEnumBuilder.enumStates[version].orEmpty() },
                defineEnum = changelogEnumBuilder::defineEnum
            )
            val contexts = mutableListOf<ChangeLogGeneratorContext>()

            for (state in tableStates.values) {
                if (state.changesToApply.peek()?.version != version) continue
                val context = ChangeLogGeneratorContext(
                    typeFactory = typeFactory,
                    sqlSchemeGenerator = sqlSchemeGenerator,
                    currentEnums = currentEnums,
                    currentScheme = currentScheme,
                    changeToApply = state.changesToApply.poll(),
                    changes = changes,
                    state = state
                )

                propertiesBuilder.generateProperties(context, namingStrategy)
                contexts.add(context)
                propertiesState.getOrPut(version) { mutableMapOf() }[state.tableName] = state.properties.toList()

                if (state.properties.count { it.type == DataType.SERIAL } > 1) {
                    throw IllegalStateException("Table '${state.tableName}' has more than one SERIAL column")
                }
            }

            contexts.forEach(constraintsBuilder::generateConstraints)
            contexts.forEach(indicesBuilder::generateIndices)
            if (sqlite) {
                val snapshot = sqliteSchema(currentScheme, version)
                val versions = contexts.associate { it.state.source to it.changeToApply }
                changes.addAll(snapshot.changesFrom(schemas.values.lastOrNull().orEmpty(), versions))
                schemas[version] = snapshot
            }
            schemeChanges.add(SchemeChange(version, changes))
        }

        val (latestEnumState, enumChangelog) = changelogEnumBuilder.generateChangelog(
            propertiesState = propertiesState
        )

        val (latestFunctionState, functionChangelog) = VersionedFunctionBuilder(sqlSchemeGenerator as? SqlFunctionGenerator).generateFunctionChangelog(
            definitions = functions
        )

        return Changelog(
            enums = latestEnumState,
            functions = latestFunctionState,
            tables = tableStates.mapValues { it.value.tableName },
            enumChanges = enumChangelog.map { (version, changes) -> SchemeChange(version, changes) },
            functionChanges = functionChangelog.map { (version, changes) -> SchemeChange(version, changes) },
            schemeChanges = schemeChanges,
            sqlitePlan = if (sqlite) SqliteMigrationPlan(schemas) else null
        )
    }

}
