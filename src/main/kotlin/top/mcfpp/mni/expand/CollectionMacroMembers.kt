package top.mcfpp.mni.expand

import top.mcfpp.mni.api.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.type.*

/** Enrolls native operations that collection macros can call through TypeService. */
internal object CollectionMacroMembers {
    fun prepare(sites: Map<SourceSpan, List<Pair<MemberMacroBinder.Specialization, MacroFunction>>>,
                catalog: SourceTypeCatalog, universe: Long, declarations: MutableMap<FunctionKey, Function>,
                members: MutableMap<Pair<TypeId, String>, MutableList<SourceFunction>>): List<SourceFunction> {
        val traversals = sites.values.flatten().map { it.first }
            .filter { it.base.javaMethod.declaringClass == top.mcfpp.mni.CollectionMacros::class.java }
        val sizes = traversals.map { it.receiver }.distinctBy { it.typeId }
        val outputs = traversals.mapNotNull { it.result as? MCFPPListType }.distinctBy { it.typeId }
        for ((receivers, name) in listOf(sizes to "size", outputs to "add")) {
            for (receiver in receivers) {
                val element = (receiver as MCFPPTypeWithGeneric).generic.single()
                val target = receiver.instanceData.scope.getFunctionCandidates(name)
                    .filterIsInstance<NativeFunction>().single().replaceGenericParams(mapOf("E" to element))
                val key = FunctionKey(universe, "collection:${receiver.typeId}:$name")
                val reference = ImmutableFunctionRef(key, "${receiver.typeName}.$name", FunctionSignature.of(
                    target.normalParams.map { ParameterView.of(it.identifier, catalog.ref(it.type), ParamMode.VALUE) },
                    catalog.ref(target.returnType)
                ), FunctionKind.NATIVE)
                declarations[key] = target
                val source = SourceFunction(name, reference, declaredReceiver = catalog.ref(receiver))
                members.getOrPut(receiver.typeId to name) { arrayListOf() }.add(source)
            }
        }
        return if (traversals.isEmpty()) emptyList() else listOf(CollectionCallbackCommand.prepare(catalog, universe, declarations))
    }
}
