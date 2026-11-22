package top.mcfpp.model.function

import top.mcfpp.command.*
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.model.*
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.type.*

internal fun Function.captureFunctionState(
    hasDefaultValue: kotlin.reflect.KMutableProperty0<Boolean>,
    rawOwnerType: kotlin.reflect.KMutableProperty0<Function.Companion.OwnerType>,
    boundReceiver: kotlin.reflect.KMutableProperty0<DataTemplateObject?>,
    declarationAccessOwner: kotlin.reflect.KMutableProperty0<CompoundData?>,
    declarationAccessActive: kotlin.reflect.KMutableProperty0<Boolean>,
    returnExits: MutableList<Map<top.mcfpp.analysis.StoredData, top.mcfpp.analysis.FlowFacts>>,
    restoreScalars: (() -> Unit) -> Unit,
): () -> Unit {
    check(normalParams.javaClass == java.util.ArrayList::class.java) {
        "Function journal cannot capture parameter list ${normalParams.javaClass.name}"
    }
    check(excludedArgIndex.javaClass in setOf<Class<*>>(java.util.HashSet::class.java, java.util.LinkedHashSet::class.java)) {
        "Function journal cannot capture excluded-argument set ${excludedArgIndex.javaClass.name}"
    }
    fun <T> save(property: kotlin.reflect.KMutableProperty0<T>): () -> Unit {
        val value = property.get()
        return { property.set(value) }
    }
    fun <T> list(values: MutableList<T>): () -> Unit {
        check(values.javaClass == java.util.ArrayList::class.java) {
            "Function journal cannot capture list ${values.javaClass.name}"
        }
        val saved = values.toList()
        return { values.clear(); values.addAll(saved) }
    }
    fun <K, V> map(values: MutableMap<K, V>): () -> Unit {
        check(values.javaClass in setOf<Class<*>>(java.util.HashMap::class.java, java.util.LinkedHashMap::class.java)) {
            "Function journal cannot capture map ${values.javaClass.name}"
        }
        val saved = LinkedHashMap(values)
        return { values.clear(); values.putAll(saved) }
    }
    val scalars = listOf(
        save(this::declarationFile), save(this::declarationEnvironment), save(this::structuredSignatureBindings),
        save(this::sourceDeclarationContext), save(this::isDerivedImplementation), save(this::isCollectionHelper),
        save(this::contextParametersPrepared), save(this::boundContextArguments), save(this::callbackContextArguments), save(this::callbackFrameType),
        save(this::contextRegion), save(this::contextGenerated), save(this::scoreReadCallback),
        save(this::nbtReadCallback), save(this::nativeResultSlots),
        save(this::returnType), save(this::returnVar), save(this::commands),
        save(this::identifier), save(this::namespace), save(this::normalParams), save(this::scope),
        save(this::isReturned), save(this::isEnded), save(this::isAbstract), save(this::isEntityMember), save(this::receiverless), save(this::hasReturnStatement),
        save(this::accessModifier), save(this::owner), save(this::excludedArgIndex), save(hasDefaultValue),
        save(this::ast), save(this::bodyHandle), save(this::bodyCompiled), save(this::bodyBeingCompiled), save(this::runtimeEffect),
        save(this::context), save(this::typedIR), save(this::typedCallTargets), save(this::optimizedIR),
        save(this::backendValid), save(this::optimizedScalar), save(this::optimizedRegisters),
        save(this::optimizedStaticFrame), save(this::optimizationTrace), save(this::minecraftIR), save(this::pendingBackend), save(this::isFinal), save(this::document),
        save(this::isOverride), save(this::superFunction), save(rawOwnerType),
        save(this::constructedReceiver), save(this::actualCallBody), save(this::initializesReceiver), save(boundReceiver),
        save(this::accessorField), save(this::boundReadonlyNames),
        save(declarationAccessOwner), save(declarationAccessActive)
    )
    val indices = excludedArgIndex.toSet()
    val originalIndices = excludedArgIndex
    val originalReadonly = boundReadonlyNames
    check(originalReadonly.javaClass in setOf<Class<*>>(java.util.HashSet::class.java, java.util.LinkedHashSet::class.java) || originalReadonly.javaClass.name in setOf(
        "kotlin.collections.EmptySet", "java.util.Collections\$EmptySet", "java.util.Collections\$SingletonSet"
    )) { "Function journal cannot capture readonly-name set ${originalReadonly.javaClass.name}" }
    val readonly = originalReadonly.toSet()
    val contents = listOf(
        list(tags), list(normalParams), list(declaredContextParameters), list(child), list(parent), list(innerFunction),
        list(frameExits), list(annotations), map(compiledFunctions), map(staticRefValue)
    )
    val exits = returnExits.toList()
    val exitFacts = exits.flatMap { it.values }.map { it to it.fork() }
    return {
        restoreScalars { scalars.forEach { it() } }
        contents.forEach { it() }
        originalIndices.clear(); originalIndices.addAll(indices)
        // This set is normally immutable, but a caller can supply a mutable set.
        if (originalReadonly is java.util.HashSet<*>) {
            @Suppress("UNCHECKED_CAST")
            (originalReadonly as MutableSet<String>).apply { clear(); addAll(readonly) }
        }
        exitFacts.forEach { (facts, saved) -> facts.replaceWith(saved) }
        returnExits.clear(); returnExits.addAll(exits)
    }
}
