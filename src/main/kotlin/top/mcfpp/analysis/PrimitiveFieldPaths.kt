package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.antlr.mcfppParser as Parser
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPObjectType
import top.mcfpp.type.ObjectFieldContract
import top.mcfpp.type.ObjectMemberKind
import top.mcfpp.type.TypeCompositions

/** A fixed field chain uses the same read/write and presence contracts at every depth. */
internal data class PrimitiveFieldPath(val base: Symbol, val fields: List<ObjectFieldContract>) {
    val field get() = fields.last()
}

internal fun PrimitiveLowering.fieldPath(target: Parser.VarWithSelectorContext, writing: Boolean = false,
                                         optional: Boolean = false): PrimitiveFieldPath? {
    val selections = target.selector().map { selector ->
        if (selector.SAFE_DOT() != null || selector.EXCL().isNotEmpty()) return null
        selector.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() } ?: return null
    }
    if (selections.isEmpty()) return null
    val property = target.jvmAccessExpression().propertyOperator()
    if (property.propertyOperatorExpression().isNotEmpty()) return null
    val primary = property.primary()
    val base = if (primary.THIS() != null) receiver else
        primary.`var`()?.varWithSuffix()?.takeIf { it.identifierSuffix().isEmpty() && it.Identifier().canonicalName in visible }
            ?.let { lookup(it.Identifier().canonicalName, it) }
    base ?: return null
    var type = types[base.declaredType] as? MCFPPDataTemplateType ?: return null
    val fields = ArrayList<ObjectFieldContract>(selections.size)
    for ((index, selection) in selections.withIndex()) {
        val name = selection.Identifier().canonicalName
        val last = index == selections.lastIndex
        val field = TypeCompositions.objectShape(type)?.fieldsByName?.get(name) ?: return null
        if (last && optional && !field.optional) return null
        if (!field.readable && (!last || !writing) || writing && (!field.writable || field.kind != ObjectMemberKind.VAR)) return null
        if (type !is MCFPPObjectType) storedTemplateField(type, name, selection, writing, allowOptional = true)
        fields += field
        if (!last) type = field.type as? MCFPPDataTemplateType ?: return null
    }
    return PrimitiveFieldPath(base, fields)
}

internal fun PrimitiveLowering.readFieldParents(path: PrimitiveFieldPath): Location {
    read(path.base)
    var address = location(path.base)
    for (field in path.fields.dropLast(1)) {
        address = address.child(PathSegment.Field(field.name))
        read(address, register(field.type).typeId, null, requiresPresence = field.optional)
    }
    return address.child(PathSegment.Field(path.field.name))
}
