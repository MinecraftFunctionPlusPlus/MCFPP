package top.mcfpp.antlr

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageLayout
import top.mcfpp.analysis.StorageWriteContracts
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.ref.ReferenceAccess
import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.library.syntax.lookupName
import top.mcfpp.model.property.SimpleMutator
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.util.LogProcessor

internal fun mcfppParser.SelectorContext.copyFromCall(): mcfppParser.FunctionCallContext? =
    `var`()?.functionCall()?.takeIf { it.namespaceID().lookupName == "copyFrom" }

internal fun MCFPPExprVisitor.copyFrom(receiver: Var<*>, call: mcfppParser.FunctionCallContext): Var<*> {
    fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar("copy_from")
    }

    val arguments = call.arguments()
    val normal = arguments.normalArgs()
    val named = normal.callArgumentList()?.callArgument()?.singleOrNull()
    if (named != null && named.ASSIGNMENT() != null && named.Identifier()?.canonicalName != "source")
        return fail("Unknown parameter name '${named.Identifier()?.canonicalName}' for copyFrom")
    val expression = normal.expressionList()?.expression()?.singleOrNull() ?: named?.expression()
    if (arguments.readOnlyArgs() != null || expression == null)
        return fail("copyFrom expects one NBTRef<T> argument")
    val target = if (receiver is PropertyVar) {
        if (receiver.property.mutator !is SimpleMutator)
            return fail("copyFrom requires a directly writable NBT field")
        receiver.field
    } else receiver
    if (target.isError || !StorageAccess.canWrite(target)) return UnknownVar("copy_from")
    if (target.isConst || target.symbol?.mutable == false)
        return fail("copyFrom cannot initialize a constant from runtime NBT")
    val binding = StorageAccess.ensure(target)
    val layout = binding.data.layoutAt(binding.place)
    if (layout !is StorageLayout.Nbt && layout != StorageLayout.Constant)
        return fail("copyFrom requires an NBT-backed variable or field")

    val source = MCFPPExprVisitor(processVarCache = processVarCache).visitExpression(expression)
    if (source.isError) return source
    val type = source.type as? MCFPPNBTRefType ?: return fail("copyFrom expects an NBTRef<T> argument")
    val incompatible = StorageWriteContracts.requirements(target).firstOrNull {
        it != MCFPPBaseType.Any && it != MCFPPNBTType.NBT && !type.valueType.isSubOf(it)
    }
    if (incompatible != null) return fail("Cannot copy raw '${type.valueType}' NBT into '$incompatible'")

    // A missing source leaves the destination in place, including a prior constant value.
    binding.data.materialize(binding.place)
    return try {
        ReferenceAccess.copyNbt(source, binding.path)
        binding.data.facts.invalidate(binding.place)
        binding.data.versions.invalidate(binding.place)
        EffectAnalysis.recordWrite(binding.place)
        BranchNarrowing.invalidate(target)
        Void
    } catch (failure: ContextAccessException) {
        fail(failure.message.orEmpty())
    }
}
