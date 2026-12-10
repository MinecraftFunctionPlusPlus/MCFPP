package top.mcfpp.antlr

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.DeclarationBinding
import top.mcfpp.model.MemberLookup


import top.mcfpp.Project.withCompilationContext
import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.entity.EntityFieldAccessor
import top.mcfpp.core.lang.nbt.*
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.core.lang.obj.StaticMemberView
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TextTranslator
import top.mcfpp.util.TextTranslator.translate
import java.util.*

internal fun MCFPPExprVisitor.evaluateVarWithSuffix(ctx: mcfppParser.VarWithSuffixContext): Var<*> = withCompilationContext(ctx) {
    //变量
    //没有数组选取
    val qwq: String = ctx.Identifier().canonicalName
    val bound = if (currSelector == null) top.mcfpp.analysis.StructuredBindings.name(ctx, Function.currFunction) else null
    var re = if (bound is top.mcfpp.analysis.StructuredNameBinding.Type) {
        StaticMemberView(bound.type)
    } else if (bound != null) {
        val value = top.mcfpp.analysis.StructuredBindings.variable(ctx, Function.currFunction)
            ?: throw top.mcfpp.analysis.DeclarationBinding.Failure("Bound name '$qwq' is not a variable")
        if (ctx === assignmentTarget || (preserveFieldLocations && value.nullable)) value else BranchNarrowing.read(value)
    } else if(currSelector == null) {
        val member = Function.currFunction.scope.getVar(qwq, Function.currFunction)
        if (member is MemberLookup.Inaccessible) {
            LogProcessor.error("Cannot access member $qwq")
            return@withCompilationContext UnknownVar(qwq)
        }
        val pwp = member.candidate ?: EnumEvaluation.current.variable(qwq)
        if(pwp != null) {
            if (ctx === assignmentTarget || (preserveFieldLocations && pwp.nullable)) {
                pwp
            }else{
                BranchNarrowing.read(pwp)
            }
        }else{
            resolveUnqualifiedName(ctx)
        }
    }else{
        if(currSelector is PropertyVar) currSelector = selectedMember(currSelector!!)
        //获取成员
        if (writeTarget?.selector()?.any { it.`var`()?.varWithSuffix() === ctx } == true) {
            val receiver = currSelector
            val enum = (receiver as? StaticMemberView)?.declaration as? MCFPPEnumType
            if (receiver is top.mcfpp.core.lang.obj.EnumVar && qwq in setOf("value", "identifier", "data") ||
                enum?.enum?.members?.containsKey(qwq) == true) {
                LogProcessor.error("Enum member '$qwq' is read-only")
                return@withCompilationContext UnknownVar(qwq)
            }
        }
        val re = if (superSelector != null && currSelector is DataTemplateObject) {
            try {
                MemberLookup.Found(Function.currFunction.superMember(currSelector as DataTemplateObject, superSelector!!, qwq))
            } catch (failure: Function.SuperFailure) {
                LogProcessor.error(failure.message ?: "Cannot bind super field")
                return@withCompilationContext UnknownVar(qwq)
            }
        } else if (currSelector!!.isError) return@withCompilationContext currSelector!!
        else currSelector!!.getMemberVar(qwq, Function.currFunction)
        val member = Var.checkMember(re, qwq)
        if (member.isError || ctx === assignmentTarget || preserveFieldLocations) member
        else if (member is PropertyVar && member.property.accessor is top.mcfpp.core.lang.pool.PoolStateAccessor) {
            val destination = entityFieldInitializer?.takeIf { (expression, target) ->
                target.type == member.type && ctx.isFinalMemberOf(expression)
            }?.second
            val accessor = member.property.accessor
            destination?.let(accessor::readInto) ?: selectedMember(member)
        }
        else if (member is PropertyVar && member.property.accessor !is top.mcfpp.model.property.SimpleAccessor) {
                val accessor = member.property.accessor as? EntityFieldAccessor
                val destination = entityFieldInitializer?.takeIf { (expression, target) ->
                    accessor != null && target.type == member.type && ctx.isFinalMemberOf(expression)
                }?.second
                if (accessor != null && destination != null) accessor.readInto(destination) else member.get()
        } else top.mcfpp.analysis.StorageAccess.read(member)
    }
    // Identifier identifierSuffix*
    if (ctx.identifierSuffix() == null || ctx.identifierSuffix().size == 0) {
        return if (ctx === assignmentTarget || preserveFieldLocations) re
        else (re as? PropertyVar)?.referenceForAssignment() ?: re
    } else {
        if (re.isError) return re
        for (value in ctx.identifierSuffix()) {
            if(re is PropertyVar){
                re = selectedMember(re)
            }
            if (re is MCAny && re !is MCObject) re = StorageAccess.actualView(re)
            if(value.expression() != null){
                if(re !is Indexable){
                    LogProcessor.error("Cannot index ${re.type}")
                    return UnknownVar("${re.identifier}_index_" + UUID.randomUUID())
                }
                //索引
                re = evaluateIndex(re) { visit(value.expression()) } ?: UnknownVar("index")
            }else {
                if(re !is Indexable){
                    LogProcessor.error("Cannot index ${re.type}")
                    return UnknownVar("${re.identifier}_index_" + UUID.randomUUID())
                }
                //TODO 遍历索引
            }
        }
        return if (ctx === assignmentTarget || preserveFieldLocations) re
        else (re as? PropertyVar)?.referenceForAssignment() ?: re
    }
}

internal fun MCFPPExprVisitor.evaluateIndex(receiver: Var<*>, index: () -> Var<*>?): Var<*>? {
    val indexed = if (top.mcfpp.core.lang.ref.NbtSchemaResolver.isAddress(receiver.type))
        StorageAccess.capture(receiver) else receiver
    if (indexed.isError) return indexed
    if (indexed !is Indexable) return null
    val pending = processVarCache.size
    if (indexed !== receiver) processVarCache.add(indexed)
    return try { index()?.let(indexed::getByIndex) }
    finally { if (indexed !== receiver) processVarCache.removeAt(pending) }
}

private fun MCFPPExprVisitor.resolveUnqualifiedName(ctx: mcfppParser.VarWithSuffixContext): Var<*> {
    val name = ctx.Identifier().canonicalName
    val function = Function.currFunction
    val chain = generateSequence(ctx.parent as org.antlr.v4.runtime.tree.ParseTree?) { it.parent }
        .filterIsInstance<mcfppParser.VarWithSelectorContext>().firstOrNull()
    val owner = if (chain?.start?.tokenIndex == ctx.start.tokenIndex && chain.selector().isNotEmpty())
        GlobalScope.getTemplate(null, name) else null
    val type = owner?.getType() ?: MCFPPType.parseExpressionType(name, function.scope, function)
    if (type != null) return StaticMemberView(type)
    val expectedEnum = enumType
    if (expectedEnum != null) {
        val lookup = StaticMemberView(expectedEnum).getMemberVar(name, function)
        if (lookup is MemberLookup.Found) return lookup.candidate
        if (lookup is MemberLookup.Rejected) return lookup.candidate
        LogProcessor.error(if (lookup is MemberLookup.Missing) "Cannot get member ${expectedEnum.simpleName}.$name"
            else "Cannot access member ${expectedEnum.simpleName}.$name")
    } else LogProcessor.error(TextTranslator.SYMBOL_NOT_DEFINED.translate(name))
    return UnknownVar(name)
}
