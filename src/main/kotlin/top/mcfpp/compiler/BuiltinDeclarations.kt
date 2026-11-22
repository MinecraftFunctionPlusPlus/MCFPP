package top.mcfpp.compiler

import top.mcfpp.model.compound.CompoundData
import top.mcfpp.type.MCFPPType
import java.util.IdentityHashMap

/** Intrinsic type identities are shared. Their mutable member declarations belong to the compiler. */
internal class BuiltinDeclarations {
    val members = IdentityHashMap<Any, CompoundData>()
    val defaultObjects = IdentityHashMap<MCFPPType, CompoundData>()
    val parents = IdentityHashMap<MCFPPType, ArrayList<out MCFPPType>>()
    val registeredTypes = linkedMapOf<String, MCFPPType>()
}

internal fun <T : CompoundData> compilerBuiltin(owner: Any, initialize: () -> T): T {
    val members = CompilationSession.currentState.builtins.members
    @Suppress("UNCHECKED_CAST")
    return members.getOrPut(owner, initialize) as T
}
