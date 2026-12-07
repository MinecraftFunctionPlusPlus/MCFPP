package top.mcfpp.type

/** Pure language queries: these never build variables, emit commands, or mutate scopes. */
object TypeRelations {
    private val booleanOperators = setOf("&&", "||", "==", "!=")
    private val comparisonOperators = setOf("<", ">", "<=", ">=", "==", "!=")
    private val arithmeticOperators = setOf("+", "-", "*", "/", "%")
    private val equalityOperators = setOf("==", "!=")
    private val narrowNumerics = setOf(MCFPPNBTType.Byte.typeId, MCFPPNBTType.Short.typeId)
    private val wideNbtNumerics = setOf(MCFPPNBTType.Long.typeId, MCFPPNBTType.Double.typeId)

    fun arrayElementType(type: TypeId): MCFPPType? = when (type) {
        MCFPPNBTType.ByteArray.typeId -> MCFPPNBTType.Byte
        MCFPPNBTType.IntArray.typeId -> MCFPPBaseType.Int
        MCFPPNBTType.LongArray.typeId -> MCFPPNBTType.Long
        else -> null
    }

    fun checkReinterpretation(source: MCFPPType, target: MCFPPType): ReinterpretationCompatibility.Result =
        ReinterpretationCompatibility.check(source, target)

    enum class Conversion(val rank: Int) {
        EXACT(0), NOMINAL(1), INT_TO_FLOAT(2), NBT_ENCODING(3), OBJECT(4), ANY(5)
    }

    private val query = TypeRelationQuery(LiveTypeRelationModel)

    fun isSubtype(source: MCFPPType, target: MCFPPType): Boolean = query.isSubtype(source, target)

    /** Declaration ancestry remains independent from open structural compatibility. */
    fun isNominalSubtype(source: MCFPPType, target: MCFPPType): Boolean {
        val visited = hashSetOf<TypeId>()
        fun visit(current: MCFPPType): Boolean {
            if (current.typeId == target.typeId) return true
            if (!visited.add(current.typeId)) return false
            if (current is MCFPPDataTemplateType && target is MCFPPDataTemplateType &&
                target.typeId == top.mcfpp.model.compound.DataTemplate.baseDataTemplate.getType().typeId) return true
            return current.parentType.any(::visit)
        }
        return visit(source)
    }

    fun resolveImplicitConversion(source: MCFPPType, target: MCFPPType): Conversion? =
        query.implicit(source, target)

    internal fun resolveScoreOperator(operation: String, left: TypeId, right: TypeId): TypeId? {
        val score = MCFPPScoreRefType.typeId
        val int = MCFPPBaseType.Int.typeId
        val a = TypeCompositions.runtimeBase(left)
        val b = TypeCompositions.runtimeBase(right)
        if (a != score && b != score || (a != score && a != int) || (b != score && b != int)) return null
        return when (operation) {
            in comparisonOperators -> MCFPPBaseType.Bool.typeId
            in arithmeticOperators -> int
            else -> null
        }
    }

    fun resolveOperator(operation: String, left: TypeId, right: TypeId): TypeId? {
        val int = MCFPPBaseType.Int.typeId
        val float = MCFPPBaseType.Float.typeId
        val bool = MCFPPBaseType.Bool.typeId
        val string = MCFPPBaseType.String.typeId
        val a = TypeCompositions.runtimeBase(left)
        val b = TypeCompositions.runtimeBase(right)
        if (a == null || b == null) return bool.takeIf { isHeterogeneousUnionEquality(operation, left, right) }
        val firstVector = MCFPPVectorType.fromIdentity(a)
        val secondVector = MCFPPVectorType.fromIdentity(b)
        if (firstVector != null || secondVector != null) {
            if (!top.mcfpp.command.FloatProviders.enabled) return null
            if (firstVector != null && secondVector != null) return when {
                a != b -> null
                operation == "+" || operation == "-" -> a
                operation in equalityOperators -> bool
                else -> null
            }
            val vector = firstVector ?: requireNotNull(secondVector)
            val scalar = if (firstVector != null) b else a
            val scalarMatches = scalar == int || vector.floating && scalar == float
            return vector.typeId.takeIf { scalarMatches && (operation == "*" || operation == "/" && firstVector != null) }
        }
        if (a == b) {
            if (a == bool && operation in booleanOperators) return bool
            if (a == string) return when (operation) {
                "+" -> string
                in equalityOperators -> bool
                else -> null
            }
            if (operation in equalityOperators && (a is TypeId.Declaration && a.kind == "enum" ||
                    a is TypeId.Opaque && MCFPPType.resolveTypeId(a) is MCFPPEnumType)) return bool
            if ((a != left || b != right) && a in wideNbtNumerics && operation in equalityOperators) return bool
            if ((a != left || b != right) && a in narrowNumerics) return when (operation) {
                in arithmeticOperators -> a
                in comparisonOperators -> bool
                else -> null
            }
        }
        if ((a != int && a != float) || (b != int && b != float)) return null
        if (operation in comparisonOperators) return bool
        if (operation !in arithmeticOperators) return null
        return if (a == float || b == float) float else int
    }

    fun isHeterogeneousUnionEquality(operation: String, left: TypeId, right: TypeId): Boolean {
        if (operation !in equalityOperators || TypeCompositions.runtimeBase(left) != null &&
            TypeCompositions.runtimeBase(right) != null) return false
        fun bases(type: TypeId): Set<TypeId> = when (type) {
            is TypeId.Union -> type.alternatives.mapNotNull(TypeCompositions::runtimeBase).toSet()
            else -> setOfNotNull(TypeCompositions.runtimeBase(type))
        }
        val rightBases = bases(right)
        return bases(left).any { it in rightBases }
    }

    fun resolveUnaryOperator(operation: String, operand: TypeId): TypeId? {
        val base = TypeCompositions.runtimeBase(operand) ?: return null
        return when (operation) {
            "!", "not" -> base.takeIf { it == MCFPPBaseType.Bool.typeId }
            "-", "+", "negation" -> base.takeIf {
                it == MCFPPBaseType.Int.typeId || it == MCFPPBaseType.Float.typeId || it != operand && it in narrowNumerics ||
                    operation != "+" && MCFPPVectorType.fromIdentity(it) != null && top.mcfpp.command.FloatProviders.enabled
            }
            else -> null
        }
    }
}
