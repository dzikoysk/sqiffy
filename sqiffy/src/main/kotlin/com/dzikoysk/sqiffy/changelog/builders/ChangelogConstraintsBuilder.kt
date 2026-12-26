package com.dzikoysk.sqiffy.changelog.builders

import com.dzikoysk.sqiffy.changelog.ChangelogBuilder.ChangeLogGeneratorContext
import com.dzikoysk.sqiffy.definition.ConstraintDefinitionType.REMOVE_CONSTRAINT
import com.dzikoysk.sqiffy.definition.ConstraintType.FOREIGN_KEY
import com.dzikoysk.sqiffy.definition.ConstraintType.PRIMARY_KEY
import com.dzikoysk.sqiffy.definition.DataType
import com.dzikoysk.sqiffy.definition.ForeignKey
import com.dzikoysk.sqiffy.definition.PrimaryKey
import com.dzikoysk.sqiffy.definition.toData

internal class ChangelogConstraintsBuilder {

    fun generateConstraints(context: ChangeLogGeneratorContext) = with(context) {
        for (constraint in changeToApply.constraints) {
            val name = constraint.name
            if (constraint.definitionType == REMOVE_CONSTRAINT) {
                val removed = state.constraints.removeIf { it.name == name && it.type == constraint.type }
                require(removed) { "Table ${state.tableName} has no ${constraint.type} named $name" }
                registerAlter {
                    when (constraint.type) {
                        PRIMARY_KEY -> "remove-primary-key-$name" to removePrimaryKey(state.tableName, name)
                        FOREIGN_KEY -> "remove-foreign-key-$name" to removeForeignKey(state.tableName, name)
                    }
                }
                continue
            }

            val key = constraint.toData(typeFactory)
            checkConstraintName(key)
            when (key) {
                is PrimaryKey -> {
                    val columns = key.on.map { column ->
                        state.properties.firstOrNull { it.name == column }
                            ?: error("Column $column marked as primary key not found in table ${state.tableName}")
                    }
                    require(columns.none { it.nullable }) { "Column marked as primary key is nullable ($name = ${key.on})" }
                    require(state.constraints.none { it.type == PRIMARY_KEY }) { "Table ${state.tableName} already has primary key" }
                    registerAlter {
                        "create-primary-key-$name" to createPrimaryKey(state.tableName, name, columns)
                    }
                }
                is ForeignKey -> {
                    val column = state.properties.firstOrNull { it.name == key.on }
                        ?: error("Column ${key.on} marked as foreign key not found in table ${state.tableName}")
                    check(column.type != DataType.SERIAL) { "Column ${key.on} marked as foreign key cannot be of type SERIAL" }
                    val parent = currentScheme.firstOrNull { it.source == key.referenced.qualifiedName }
                        ?: error("Foreign table ${key.referenced} not found")
                    val referenced = parent.properties.firstOrNull { it.name == key.references }
                        ?: error("Foreign table ${key.referenced} does not have column ${key.references}")
                    registerAlter {
                        "create-foreign-key-$name" to createForeignKey(state.tableName, name, column, parent.tableName, referenced)
                    }
                }
            }
            state.constraints.add(key)
        }
    }

}
