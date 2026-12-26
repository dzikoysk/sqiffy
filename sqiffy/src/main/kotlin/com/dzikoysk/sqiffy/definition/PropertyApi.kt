package com.dzikoysk.sqiffy.definition

import com.dzikoysk.sqiffy.definition.DataType.ENUM
import com.dzikoysk.sqiffy.definition.DataType.NULL_TYPE
import com.dzikoysk.sqiffy.definition.PropertyDefinitionOperation.ADD
import kotlin.reflect.KClass

enum class PropertyDefinitionOperation {
    ADD,
    RENAME,
    RETYPE,
    REMOVE,
}

@Target()
annotation class Property(
    val operation: PropertyDefinitionOperation = ADD,
    val name: String,
    val type: DataType = NULL_TYPE,
    val mappedTo: KClass<*> = NULL_CLASS::class,
    val details: String = NULL_STRING,
    val enumDefinition: KClass<*> = NULL_CLASS::class,
    val rename: String = NULL_STRING,
    val default: String = NULL_STRING,
    val rawDefault: Boolean = false,
    val nullable: Boolean = false,
)

data class PropertyData(
    val name: String,
    val formattedName: String,
    val type: DataType?,
    val mappedTo: TypeDefinition?,
    val details: String?,
    val enumDefinition: EnumDefinitionData?,
    val default: String?,
    val rawDefault: Boolean,
    val nullable: Boolean,
)

val PropertyData.isSerial: Boolean
    get() = type == DataType.SERIAL || type == DataType.BIGSERIAL

fun Property.toPropertyData(typeFactory: TypeFactory, namingStrategy: NamingStrategy): PropertyData =
    PropertyData(
        name = name,
        formattedName = NamingStrategyFormatter.format(namingStrategy, name),
        type = type.takeIf { it != NULL_TYPE },
        mappedTo = typeFactory.getTypeDefinition(this) { mappedTo }.takeIf { it.qualifiedName != NULL_CLASS::class.qualifiedName },
        details = details.takeIf { it != NULL_STRING },
        enumDefinition =
            when (type) {
                ENUM ->
                    typeFactory.getTypeAnnotation(this, EnumDefinition::class) { enumDefinition }
                        ?.toEnumData(typeFactory.getAnnotationClassMember(this, EnumDefinition::class, "mappedFrom") { enumDefinition })
                        ?: run {
                            val enumName = typeFactory.getTypeDefinition(this) { enumDefinition }.qualifiedName
                            val rawEnum = typeFactory.getTypeAnnotation(this, RawEnum::class) { enumDefinition }

                            when {
                                rawEnum != null ->
                                    EnumDefinitionData(
                                        name = rawEnum.name,
                                        raw = true,
                                        mappedTo = enumName,
                                        versions = listOf(
                                            EnumVersionData(
                                                version = "0.0.0",
                                                operation = EnumOperation.ADD_VALUES,
                                                values = typeFactory.getEnumValues(this) { enumDefinition }?.toList() ?: emptyList()
                                            )
                                        )
                                    )
                                else -> throw IllegalStateException("@EnumDefinition is not defined for property '$name' of type $enumName")
                            }
                        }
                else -> null
            },
        default = default.takeIf { it != NULL_STRING },
        rawDefault = rawDefault,
        nullable = nullable,
    )
