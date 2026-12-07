package top.mcfpp.doc

import top.mcfpp.analysis.lambda.LambdaCollections
import top.mcfpp.core.lang.context.ContextCallbackLowering
import top.mcfpp.core.lang.context.ContextCallbacks
import top.mcfpp.core.lang.context.ContextCallbacks.Operation.*
import top.mcfpp.core.lang.pool.PoolCallbacks
import java.lang.reflect.Method

/** Source intrinsics use compiler lowering entry points instead of @MNIFunction registration. */
internal object EditorBuiltinCatalogs {
    private data class Signature(
        val name: String,
        val result: String,
        val parameters: List<Pair<String, String>>,
        val documentation: String,
        val generics: List<String> = emptyList(),
        val inferFrom: Map<String, Int> = emptyMap(),
    )

    fun members(sources: EditorKotlinSources): List<Map<String, Any>> = buildList {
        val collection = LambdaCollections::class.java
        val plan = collection.declaredMethods.single { it.name == "plan" }
        val lists = listSignatures()
        check(lists.map { it.name }.toSet() == LambdaCollections.listMembers)
        for (owner in listOf("list", "ImmutableList")) {
            for (signature in lists) {
                val implementation = collection.declaredMethods.singleOrNull { it.name == signature.name } ?: plan
                val resolved = if (signature.name == "onEach") signature.copy(result = "$owner<E>") else signature
                add(member(owner, listOf("E"), resolved, implementation, sources))
            }
        }
        val map = listOf(
            signature("getOrElse", "V", "Returns the value for a key, or calls the fallback.", "key" to "string", "fallback" to "() -> V"),
            signature("getOrPut", "V", "Returns the value for a key, inserting the fallback result if absent.", "key" to "string", "fallback" to "() -> V"),
            signature("values", "list<V>", "Returns the map's values."),
            signature("entries", "list<mcfpp.lang:MapEntry<V>>", "Returns the map's key and value pairs."),
        )
        map.forEach { add(member("map", listOf("V"), it, plan, sources)) }
        add(member("*", emptyList(), signature("let", "R", "Calls the callback with the receiver and returns its result.",
            "callback" to "(Self) -> R").copy(generics = listOf("R")), plan, sources))
        add(member("*", emptyList(), signature("also", "Self", "Calls the callback with the receiver and returns the receiver.",
            "callback" to "(Self) -> void"), plan, sources))
        val copy = top.mcfpp.core.lang.ref.ReferenceAccess::class.java.getDeclaredMethod(
            "copyNbt", top.mcfpp.core.lang.Var::class.java, top.mcfpp.lib.NBTPath::class.java)
        for (owner in listOf("any", "nbt")) {
            add(member(owner, emptyList(), signature("copyFrom", "void",
                "Copies the reference's raw NBT into this variable or field. A missing source leaves the destination unchanged.",
                "source" to "NBTRef<T>").copy(generics = listOf("T")), copy, sources))
        }
        add(member("float", emptyList(), signature("copyFrom", "void", "Copies a float tag from the reference.",
            "source" to "NBTRef<float>"), copy, sources))
        for (owner in listOf("int", "float")) {
            add(member(owner, emptyList(), signature("coerceIn", owner, "Clamps the value to the given bounds.",
                "bound" to owner, "upper" to owner), plan, sources))
            add(member(owner, emptyList(), signature("coerceAtLeast", owner, "Raises the value to the lower bound if necessary.",
                "bound" to owner), plan, sources))
            add(member(owner, emptyList(), signature("coerceAtMost", owner, "Lowers the value to the upper bound if necessary.",
                "bound" to owner), plan, sources))
        }
        val invoke = collection.declaredMethods.single { it.name == "invoke" }
        add(member("string", emptyList(), signature("toIntOrElse", "int", "Parses a compile-time string as an integer, or calls the fallback.",
            "fallback" to "() -> int"), invoke, sources, constantReceiver = true))
        addAll(contextMembers(sources))
        addAll(poolMembers(sources))
        val dat = top.mcfpp.core.lang.ref.NbtHostAddresses::class.java.declaredMethods.single { it.name == "view" }
        val signature = signature("dat", "NBTView<S>", "Returns a view of the target's NBT using an optional compound schema.")
            .copy(generics = listOf("S"))
        for (owner in listOf("entity", "BlockRef", "mcfpp.minecraft.resource:Storage"))
            add(member(owner, emptyList(), signature, dat, sources) + ("readOnlyParams" to listOf("type")))
    }

    private fun poolMembers(sources: EditorKotlinSources): List<Map<String, Any>> {
        val invoke = PoolCallbacks::class.java.declaredMethods.single { it.name == "invoke" }
        return PoolCallbacks.Operation.entries.map { operation ->
            val generics = if (operation == PoolCallbacks.Operation.QUERY) listOf("R") else emptyList()
            member(operation.owner, listOf("T", "S"),
                Signature(operation.sourceName, operation.resultType, operation.parameters, operation.documentation, generics),
                invoke, sources, inlineCallback = operation != PoolCallbacks.Operation.REMOVE) +
                mapOf("validateInlineCallbacks" to true, "callbackRequiresValue" to (operation == PoolCallbacks.Operation.QUERY))
        }
    }

    private fun listSignatures(): List<Signature> = buildList {
        val predicate = "callback" to "(E) -> bool"
        val action = "callback" to "(E) -> void"
        val fallback = "fallback" to "() -> E"
        for (name in listOf("foreach", "forEach", "onEach")) {
            add(signature(name, if (name == "onEach") "list<E>" else "void", "Calls the callback for each element in order.", action))
        }
        add(signature("forEachIndexed", "void", "Calls the callback with each element and its index.",
            "callback" to "(int, E) -> void"))
        add(signature("mapIndexed", "list<R>", "Transforms each element and its index into a new list element.",
            "callback" to "(int, E) -> R").copy(generics = listOf("R")))
        for (list in listOf("list", "ImmutableList")) {
            add(signature("flatMap", "list<R>", "Concatenates the lists returned by the callback.",
                "callback" to "(E) -> $list<R>").copy(generics = listOf("R")))
        }
        add(signature("filterNot", "list<E>", "Keeps elements for which the callback returns false.", predicate))
        add(signature("any", "bool", "Returns whether the list is nonempty."))
        add(signature("any", "bool", "Returns whether any element matches.", predicate))
        add(signature("all", "bool", "Returns whether every element matches.", predicate))
        add(signature("none", "bool", "Returns whether the list is empty."))
        add(signature("none", "bool", "Returns whether no element matches.", predicate))
        add(signature("count", "int", "Counts elements."))
        add(signature("count", "int", "Counts matching elements.", predicate))
        add(signature("indexOfFirst", "int", "Returns the first matching index or -1.", predicate))
        add(signature("indexOfLast", "int", "Returns the last matching index or -1.", predicate))
        add(signature("firstOrElse", "E", "Returns the first element or calls the fallback.", fallback))
        add(signature("firstOrElse", "E", "Returns the first matching element or calls the fallback.", "predicate" to predicate.second, fallback))
        add(signature("lastOrElse", "E", "Returns the last element or calls the fallback.", fallback))
        add(signature("getOrElse", "E", "Returns the element at an index or calls the fallback.", "selected" to "int", fallback))
        add(signature("tryFirst", "bool", "Calls the action on the first matching element and reports whether it found one.",
            predicate, "action" to action.second))
        add(signature("sum", "E", "Adds the elements of an int or float list."))
        add(signature("sumOf", "R", "Adds the int or float results of the callback.",
            "callback" to "(E) -> R").copy(generics = listOf("R")))
        add(signature("takeWhile", "list<E>", "Takes the longest prefix that matches.", predicate))
        add(signature("dropWhile", "list<E>", "Skips the longest prefix that matches.", predicate))
        add(signature("take", "list<E>", "Takes the given number of elements from the start.", "bound" to "int"))
        add(signature("drop", "list<E>", "Skips the given number of elements from the start.", "bound" to "int"))
        add(signature("slice", "list<E>", "Takes elements from the start index up to the exclusive end.",
            "bound" to "int", "upper" to "int"))
        add(signature("reversed", "list<E>", "Returns a list in reverse order."))
        add(signature("distinct", "list<E>", "Keeps the first occurrence of each element."))
        add(signature("toList", "list<E>", "Copies the elements to a mutable list."))
        add(signature("toImmutableList", "ImmutableList<E>", "Copies the elements to an immutable list."))
    }

    private fun contextMembers(sources: EditorKotlinSources): List<Map<String, Any>> = buildList {
        val implementation = ContextCallbackLowering::class.java.declaredMethods.single { it.name == "invoke" && it.parameterCount == 3 }
        fun register(owner: String, name: String, context: String, documentation: String, vararg operands: Pair<String, String>) {
            add(member(owner, emptyList(), signature(name, "void", documentation,
                *operands, "callback" to "($context) -> void"), implementation, sources, inlineCallback = true))
        }
        for ((name, operation) in ContextCallbacks.operations) {
            val documentation = when (operation) {
                POSITION -> "Runs the callback at the specified position."
                ENTITY -> "Runs the callback as each selected entity."
                ENTITY_AT -> "Runs the callback as and at each selected entity."
                POSITIONED -> "Runs the callback positioned at each selected entity."
                ROTATION -> "Runs the callback with a different rotation."
                FACING -> "Runs the callback facing a position or entity."
                DIMENSION -> "Runs the callback in the specified dimension."
                ALIGN -> "Runs the callback with the position aligned to block coordinates."
                ANCHOR -> "Runs the callback with the specified anchor."
                HEIGHTMAP -> "Runs the callback at the specified heightmap."
                SUMMON -> "Summons an entity and runs the callback as that entity."
                CURRENT -> "Runs the callback in the current execution context."
                RELATION -> error("Relations are registered separately")
            }
            val inputs = when (operation) {
                POSITION -> listOf("position" to "pos3", "position" to "ContextPosition")
                ROTATION -> listOf("rotation" to "Rotation", "rotation" to "ContextRotation")
                FACING -> listOf("position" to "pos3")
                DIMENSION -> listOf("dimension" to "Dimension", "dimension" to "ContextDimension")
                ALIGN -> listOf("axes" to "Axes")
                ANCHOR -> listOf("anchor" to "Anchor", "anchor" to "ContextAnchor")
                HEIGHTMAP -> listOf("heightmap" to "Heightmap")
                SUMMON -> listOf("type" to "EntityType")
                else -> emptyList()
            }
            if (ContextCallbacks.recognizesGlobal(name) && operation !in setOf(ENTITY, POSITIONED)) {
                val context = if (operation == SUMMON) "EntityExecutionContext" else "ExecutionContext"
                if (inputs.isEmpty()) register("", name, context, documentation)
                else inputs.forEach { register("", name, context, documentation, it) }
            }
            val context = if (operation in setOf(ENTITY, ENTITY_AT, SUMMON)) "EntityExecutionContext" else "ExecutionContext"
            when (operation) {
                FACING -> register("entity", name, context, documentation, "anchor" to "Anchor")
                POSITION, ENTITY, ENTITY_AT, POSITIONED, ROTATION, CURRENT -> register("entity", name, context, documentation)
                else -> inputs.forEach { register("entity", name, context, documentation, it) }
            }
        }
        ContextCallbacks.relations.keys.forEach { name ->
            for (owner in listOf("ExecutionContext", "EntityExecutionContext", "RelationContext")) {
                register(owner, name, "RelationContext", "Runs the callback as an entity related to the current executor.")
            }
        }
        for (owner in listOf("ExecutionContext", "EntityExecutionContext", "RelationContext")) {
            add(member(owner, emptyList(), signature(ContextCallbacks.FIRST_PASSENGER, "bool",
                "Runs the action for the first matching direct passenger and reports whether one matched.",
                "predicate" to "(RelationContext) -> bool", "action" to "(RelationContext) -> void"),
                implementation, sources, inlineCallback = true))
        }
    }

    private fun signature(name: String, result: String, documentation: String, vararg parameters: Pair<String, String>) =
        Signature(name, result, parameters.toList(), documentation)

    private fun member(owner: String, receiver: List<String>, signature: Signature, method: Method,
                       sources: EditorKotlinSources, constantReceiver: Boolean = false, inlineCallback: Boolean = false): Map<String, Any> {
        val source = sources.find(method)
        return linkedMapOf<String, Any>(
            "caller" to owner,
            "receiverParameters" to receiver,
            "typeParameters" to signature.generics,
            "name" to signature.name,
            "returnType" to signature.result,
            "normalParams" to signature.parameters.map { it.second },
            "parameterNames" to signature.parameters.map { it.first },
            "documentation" to signature.documentation,
            "inferTypesFromArguments" to signature.inferFrom,
            "requiresConstantReceiver" to constantReceiver,
            "inlineCallback" to inlineCallback,
            "jvmBinding" to EditorValueMembersExporter.binding(method),
        ).apply {
            if (source != null) put("implementation", EditorValueMembersExporter.sourceLocation(source, method.name.length))
        }
    }
}
