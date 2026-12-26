package com.dzikoysk.sqiffy.processor

import com.dzikoysk.sqiffy.changelog.Changelog
import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.EnumState
import com.dzikoysk.sqiffy.changelog.builders.ChangelogEnumBuilder
import com.dzikoysk.sqiffy.changelog.generator.SqlFunctionGenerator
import com.dzikoysk.sqiffy.changelog.generator.dialects.getSchemeGenerator
import com.dzikoysk.sqiffy.definition.ChangelogDefinition
import com.dzikoysk.sqiffy.definition.ChangelogProvider.LIQUIBASE
import com.dzikoysk.sqiffy.definition.ChangelogProvider.SQIFFY
import com.dzikoysk.sqiffy.definition.Definition
import com.dzikoysk.sqiffy.definition.DslDefinition
import com.dzikoysk.sqiffy.definition.DtoDefinition
import com.dzikoysk.sqiffy.definition.DtoGroupData
import com.dzikoysk.sqiffy.definition.EnumDefinition
import com.dzikoysk.sqiffy.definition.FunctionDefinition
import com.dzikoysk.sqiffy.definition.Mode
import com.dzikoysk.sqiffy.definition.NamingStrategy
import com.dzikoysk.sqiffy.definition.NamingStrategyFormatter
import com.dzikoysk.sqiffy.definition.ParsedDefinition
import com.dzikoysk.sqiffy.definition.PropertyData
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.ADD
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.REMOVE
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.RENAME
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.RETYPE
import com.dzikoysk.sqiffy.definition.TypeDefinition
import com.dzikoysk.sqiffy.definition.TypeFactory
import com.dzikoysk.sqiffy.definition.toData
import com.dzikoysk.sqiffy.definition.toDtoDefinitionData
import com.dzikoysk.sqiffy.definition.toEnumData
import com.dzikoysk.sqiffy.definition.toFunctionData
import com.dzikoysk.sqiffy.definition.toPropertyData
import com.dzikoysk.sqiffy.dialect.Dialect
import com.dzikoysk.sqiffy.processor.SqiffySymbolProcessorProvider.KspContext
import com.dzikoysk.sqiffy.processor.generators.DslTableGenerator
import com.dzikoysk.sqiffy.processor.generators.DtoGenerator
import com.dzikoysk.sqiffy.processor.generators.EntityGenerator
import com.dzikoysk.sqiffy.processor.generators.EnumGenerator
import com.dzikoysk.sqiffy.processor.generators.FunctionGenerator
import com.dzikoysk.sqiffy.processor.generators.LiquibaseGenerator
import com.dzikoysk.sqiffy.processor.generators.TableNamesGenerator
import com.dzikoysk.sqiffy.shared.replaceFirst
import com.google.devtools.ksp.KspExperimental
import com.google.devtools.ksp.getAnnotationsByType
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.validate
import com.squareup.kotlinpoet.ClassName
import java.util.LinkedList

class SqiffySymbolProcessorProvider : SymbolProcessorProvider {

    data class KspContext(
        val logger: KSPLogger,
        val codeGenerator: CodeGenerator
    )

    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        if (environment.options["debug"] == "true") {
            println("Sqiffy: Debug mode enabled")
            Thread.sleep(10000) // wait for debugger xD
        }

        return SqiffySymbolProcessor(
            KspContext(
                logger = environment.logger,
                codeGenerator = environment.codeGenerator
            )
        )
    }

}

internal class SqiffySymbolProcessor(private val context: KspContext) : SymbolProcessor {

    private val enumGenerator = EnumGenerator(context)
    private val functionGenerator = FunctionGenerator(context)
    private val dtoGenerator = DtoGenerator(context)
    private val entityGenerator = EntityGenerator(context)
    private val tableNamesGenerator = TableNamesGenerator(context)
    private val dslTableGenerator = DslTableGenerator(context)

    @OptIn(KspExperimental::class)
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val typeFactory = KspTypeFactory(resolver)

        val changelogDefinition = resolver.getSymbolsWithAnnotation(ChangelogDefinition::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()
            .flatMap { it.getAnnotationsByType(ChangelogDefinition::class) }
            .toList()
            .also { require(it.size <= 1) { "Only one ChangelogDefinition is allowed per project" } }
            .firstOrNull()

        val schemaGenerator = (changelogDefinition?.dialect ?: Dialect.POSTGRESQL)
            .getSchemeGenerator()

        val enums = resolver.getSymbolsWithAnnotation(EnumDefinition::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()
            .flatMap { declaration -> declaration.getAnnotationsByType(EnumDefinition::class).map { declaration to it } }

        val functions = resolver.getSymbolsWithAnnotation(FunctionDefinition::class.qualifiedName!!)
            .filterIsInstance<KSPropertyDeclaration>()
            .flatMap { it.getAnnotationsByType(FunctionDefinition::class) }
            .map { it.toFunctionData() }
            .toList()

        val dslDefinition = resolver.getSymbolsWithAnnotation(DslDefinition::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()
            .toList()

        require(dslDefinition.size <= 1) { "Only one DslDefinition is allowed per project" }

        val namingStrategy = dslDefinition
            .flatMap { it.getAnnotationsByType(DslDefinition::class) }
            .firstOrNull()
            ?.namingStrategy
            ?: NamingStrategy.RAW

        val tableDefinitions = resolver.getSymbolsWithAnnotation(Definition::class.qualifiedName!!)
            .filterIsInstance<KSClassDeclaration>()

        val tables = tableDefinitions
            .flatMap { it.getAnnotationsByType(Definition::class).map { annotation -> it to annotation } }
            .map { (clazz, annotation) ->
                val data = annotation.toData(typeFactory)

                val overrideProperties = mutableSetOf<String>()
                for (typeDef in data.implements) {
                    val declaration = resolver.getClassDeclarationByName(resolver.getKSNameFromString(typeDef.qualifiedName))
                    declaration?.getAllProperties()?.forEach { prop ->
                        overrideProperties.add(prop.simpleName.asString())
                    }
                }

                ParsedDefinition(
                    source = clazz.qualifiedName!!.asString(),
                    packageName = clazz.packageName.asString(),
                    name = clazz.simpleName.asString().substringBeforeLast("Definition"),
                    definition = data,
                    implements = data.implements,
                    overrideProperties = overrideProperties,
                )
            }
            .toList()

        val enumChangelogGenerator = ChangelogEnumBuilder(schemaGenerator)
        enums.forEach { (declaration, annotation) ->
            val mappedFrom = declaration.annotationClassMember(EnumDefinition::class.qualifiedName!!, "mappedFrom")
            enumChangelogGenerator.defineEnum(annotation.toEnumData(mappedFrom))
        }

        enumChangelogGenerator.generateChangelog(emptyMap())
            .finalEnumStates
            .entries
            .forEach { (enumData, finalState) ->
                val mappedTo = enumData.getMappedTypeDefinition()
                // When mappedTo resolves to an enum that already exists (a hand-written/library enum, or one we
                // generated in an earlier KSP round), reference it instead of generating — and validate its
                // constants against the declaration so adding a value on only one side fails the build.
                when (val existing = resolver.getClassDeclarationByName(resolver.getKSNameFromString(mappedTo.qualifiedName))) {
                    null -> enumGenerator.generateEnum(enumState = finalState, mappedTo = mappedTo)
                    else -> when (existing.classKind) {
                        ClassKind.ENUM_CLASS -> validateMappedEnum(mappedTo, finalState, existing)
                        else -> context.logger.error(
                            "@EnumDefinition mappedTo '${mappedTo.qualifiedName}' refers to an existing type that is not an enum"
                        )
                    }
                }
            }

        val baseSchemeGenerator = ChangelogBuilder(
            sqlSchemeGenerator = schemaGenerator,
            typeFactory = typeFactory,
            namingStrategy = namingStrategy,
        )
        val supportsFunctions = schemaGenerator is SqlFunctionGenerator
        if (!supportsFunctions && functions.isNotEmpty()) {
            context.logger.warn("SQLite has no stored functions. Excluding @FunctionDefinition from the SQLite changelog.")
        }
        val changelog = baseSchemeGenerator.generateChangeLog(
            functions = if (supportsFunctions) functions else emptyList(),
            tables = tables
        )

        if (changelogDefinition != null && resolver.getNewFiles().none { it.fileName.contains("Table.kt")}) {
            when (changelogDefinition.provider) {
                SQIFFY -> { /* currently only supported at runtime */ }
                LIQUIBASE -> LiquibaseGenerator(context).generateLiquibaseChangeLog(
                    projectName = changelogDefinition.projectName,
                    changeLog = changelog
                )
            }
        }

        if (tables.isNotEmpty()) {
            val dtoDefinitions = resolver.getSymbolsWithAnnotation(DtoDefinition::class.qualifiedName!!)
                .filterIsInstance<KSClassDeclaration>()
                .toList()

            when {
                resolver.getAllFiles().none { it.fileName == "${tables.first().name}Table.kt" } -> {
                    generateTableDls(
                        typeFactory = typeFactory,
                        namingStrategy = namingStrategy,
                        changeLog = changelog,
                    )
                    return dslDefinition + dtoDefinitions + tableDefinitions
                }
                else -> {
                    generateEntityDsl(
                        typeFactory = typeFactory,
                        namingStrategy = namingStrategy,
                        changeLog = changelog,
                        dtoGroups = dtoDefinitions
                            .filter { it.validate() }
                            .flatMap { it.getAnnotationsByType(DtoDefinition::class) }
                            .map { it.toDtoDefinitionData(typeFactory, namingStrategy) }
                    )
                }
            }
        }

        return emptyList()
    }

    private fun validateMappedEnum(mappedTo: TypeDefinition, finalState: EnumState, declaration: KSClassDeclaration) {
        val actual = declaration.declarations
            .filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.ENUM_ENTRY }
            .map { it.simpleName.asString() }
            .toSet()
        val declared = finalState.values.toSet()

        if (actual != declared) {
            context.logger.error(
                "Enum '${mappedTo.qualifiedName}' is out of sync with its @EnumDefinition: " +
                    "definition declares $declared but the enum defines $actual"
            )
        }
    }

    private fun generateTableDls(typeFactory: TypeFactory, namingStrategy: NamingStrategy, changeLog: Changelog) {
        changeLog.tables.forEach { (definition, name) ->
            val properties = generateProperties(
                typeFactory = typeFactory,
                namingStrategy = namingStrategy,
                table = definition
            )

            dslTableGenerator.generateTableClass(
                parsedDefinition = definition,
                tableName = name,
                properties = properties
            )

            tableNamesGenerator.generateTableNamesClass(
                parsedDefinition = definition,
                tableName = name,
                properties = properties
            )
        }
    }

    private fun generateEntityDsl(typeFactory: TypeFactory, namingStrategy: NamingStrategy, changeLog: Changelog, dtoGroups: List<DtoGroupData>) {
        changeLog.tables.forEach { (definition, _) ->
            val properties = generateProperties(
                typeFactory = typeFactory,
                namingStrategy = namingStrategy,
                table = definition
            )

            val dtoMethodsToAdd = dtoGroups
                .firstOrNull { it.from.qualifiedName == definition.source }
                ?.variants
                ?.map { variant ->
                    val baseProperties = when {
                        variant.properties.isEmpty() -> properties
                        variant.mode == Mode.INCLUDE -> properties.filter { property -> variant.properties.any { property.name == it.name } }
                        variant.mode == Mode.EXCLUDE -> properties.filterNot { property -> variant.properties.any { property.name == it.name } }
                        else -> throw IllegalStateException("Unsupported mode ${variant.mode}")
                    }

                    val (file, _) = dtoGenerator.generateDtoClass(
                        definition = definition,
                        variantData = variant,
                        selectedProperties = baseProperties,
                    )

                    EntityGenerator.DtoMetadata(
                        targetFile = file,
                        selectedProperties = baseProperties,
                        additionalProperties = variant.additionalProperties,
                    )
                }
                ?: emptyList()

            entityGenerator.generateEntityClass(
                parsedDefinition = definition,
                properties = properties,
                dtoMethods = dtoMethodsToAdd
            )
        }
    }

    private fun generateProperties(typeFactory: TypeFactory, namingStrategy: NamingStrategy, table: ParsedDefinition): LinkedList<PropertyData> {
        val properties = LinkedList<PropertyData>()

        when {
            table.definition.versions.isEmpty() -> throw IllegalStateException("No versions defined for ${table.source}")
            table.definition.versions.first().name == null -> throw IllegalStateException("First version definition of ${table.source} must have name")
        }

        for (definitionVersion in table.definition.versions) {
            for (property in definitionVersion.properties) {
                val convertedProperty = property.toPropertyData(typeFactory, namingStrategy)

                when (property.operation) {
                    ADD -> properties.add(convertedProperty)
                    REMOVE -> properties.removeIf { it.name == property.name }
                    RETYPE -> require(properties.replaceFirst({ it.name == property.name }, {
                        it.copy(
                            type = property.type,
                            details = property.details
                        )
                    }))
                    RENAME -> require(properties.replaceFirst({ it.name == property.name }, {
                        it.copy(
                            name = property.rename,
                            formattedName = NamingStrategyFormatter.format(namingStrategy, property.rename)
                        )
                    }))
                }
            }
        }

        return properties
    }

}

fun TypeDefinition.toClassName(): ClassName =
    ClassName.bestGuess(qualifiedName)
