package top.mcfpp.io

import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.compound.CompoundData
import java.util.Collections
import java.util.IdentityHashMap

/** Read declarations already created in this compilation. */
internal object InitializedBuiltinData {
    fun all(): List<CompoundData> {
        val builtins = CompilationSession.currentState.builtins
        val seen = Collections.newSetFromMap(IdentityHashMap<CompoundData, Boolean>())
        return (builtins.members.values + builtins.defaultObjects.values).filter(seen::add)
    }
}
