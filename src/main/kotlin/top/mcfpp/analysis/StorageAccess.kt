package top.mcfpp.analysis

import top.mcfpp.core.lang.*
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.obj.DataTemplateObject
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.type.*
import top.mcfpp.util.TempPool

/** Central boundary between Place/TypedView and the remaining Var-based backends. */
object StorageAccess {
    /** Capture without ensure/read/getter calls, allocations of program identities, or materialization. */
    internal fun checkpoint(values: Iterable<Var<*>>, stores: Iterable<StoredData> = emptyList()): StorageCheckpoint =
        StorageFlow.checkpoint(values, stores)

    internal fun checkpointGraph(roots: Iterable<Any>, collector: StorageCheckpointCollector? = null): StorageCheckpoint =
        StorageFlow.checkpointGraph(roots, collector)

    fun flowSnapshot(values: Iterable<Var<*>>): Map<StoredData, FlowFacts> =
        StorageFlow.flowSnapshot(values)

    fun restoreFlow(state: Map<StoredData, FlowFacts>) =
        StorageFlow.restoreFlow(state)

    fun joinFlow(branches: List<Map<StoredData, FlowFacts>>): Map<StoredData, FlowFacts> =
        StorageFlow.joinFlow(branches)

    fun exitFlow(state: Map<StoredData, FlowFacts>) =
        StorageFlow.exitFlow(state)

    fun widenLoop(entry: Map<StoredData, FlowFacts>): Map<StoredData, FlowFacts> =
        StorageFlow.widenLoop(entry)

    fun finishLoop(entry: Map<StoredData, FlowFacts>, backEdges: List<Map<StoredData, FlowFacts>>,
                   breakExits: List<Map<StoredData, FlowFacts>>, maySkip: Boolean = true,
                   naturalExits: List<Map<StoredData, FlowFacts>>? = null): Map<StoredData, FlowFacts> =
        StorageFlow.finishLoop(entry, backEdges, breakExits, maySkip, naturalExits)

    fun invalidateReads(values: Iterable<Var<*>>) =
        StorageFlow.invalidateReads(values)

    fun iterationLength(value: Var<*>): MCInt? =
        StorageIteration.iterationLength(value)

    /** Probe the next actual item without depending on a command's list-length return convention. */
    fun iterationHasElement(value: Var<*>): Var<*> =
        StorageIteration.iterationHasElement(value)

    /** The runtime head is guarded by iterationHasElement; its value changes each back edge. */
    fun iterationHead(value: Var<*>): Var<*> =
        StorageIteration.iterationHead(value)

    /** Consume the traversal's owned work list. */
    fun consumeIterationHead(value: Var<*>) =
        StorageIteration.consumeIterationHead(value)

    fun iterationElement(value: Var<*>, index: MCInt): Var<*> =
        StorageIteration.iterationElement(value, index)

    fun closedIterationElements(value: Var<*>): List<Var<*>>? =
        StorageIteration.closedIterationElements(value)

    /** Allocates the declaration of a return slot without publishing a result. */
    fun declareReturnSlot(value: Var<*>): StorageBinding =
        StorageFlow.declareReturnSlot(value)

    /** Return exits share the same facts as assignments; missing exits are not producers. */
    fun finishReturns(value: Var<*>, exits: List<Map<StoredData, FlowFacts>>): Boolean =
        StorageFlow.finishReturns(value, exits)

    fun hasActualPayload(value: Var<*>): Boolean =
        StoragePayloads.hasActualPayload(value)

    fun actualView(value: Var<*>): Var<*> =
        StoragePayloads.actualView(value)

    fun selectorProgram(binding: StorageBinding): top.mcfpp.lib.SelectorExpression? =
        StoragePayloads.selectorProgram(binding)

    /** Resolve the captured access structure at its current call-frame address. */
    fun entityTarget(binding: StorageBinding): top.mcfpp.lib.EntityTarget? =
        StoragePayloads.entityTarget(binding)

    fun capturePayload(type: MCFPPType, source: Var<*>, name: String,
                       sourceFrameOffset: Int = 0, targetFrame: Int = 0): Var<*>? =
        StoragePayloads.capturePayload(type, source, name, sourceFrameOffset, targetFrame)

    fun rebasePayload(value: Var<*>, frameOffset: Int): Var<*> =
        StoragePayloads.rebasePayload(value, frameOffset)

    fun binary(left: Var<*>, right: Var<*>, operation: String): Var<*> =
        StorageConversions.binary(left, right, operation)

    fun unary(value: Var<*>, operation: String): Var<*> =
        StorageConversions.unary(value, operation)

    /** Primitive operations consume the parent layout while declarations retain literal types. */
    fun primitiveView(value: Var<*>): Var<*> =
        StorageConversions.primitiveView(value)

    fun satisfiesContract(value: Var<*>, target: MCFPPType): Boolean =
        StorageConversions.satisfiesContract(value, target)

    /** Literals own immutable facts before any runtime representation is allocated. */
    fun literal(type: MCFPPType, value: CompilerValue, name: String = TempPool.getVarIdentify(), types: Map<TypeId, MCFPPType> = emptyMap()): Var<*> =
        StorageLiterals.literal(type, value, name, types)

    fun <T : Var<*>> initializeLiteral(adapter: T, value: CompilerValue, types: Map<TypeId, MCFPPType> = emptyMap()): T =
        StorageLiterals.initializeLiteral(adapter, value, types)

    /** Descriptor provenance belongs to the existing binding, never a process-wide cache. */
    fun boundTypes(value: Var<*>): Map<TypeId, MCFPPType> =
        StorageLiterals.boundTypes(value)

    fun resolveTypeValue(value: Var<*>): MCFPPType? =
        StorageLiterals.resolveTypeValue(value)

    /** Element accesses are consumed now; no mutable adapter is retained by the collection. */
    fun listLiteral(type: MCFPPType, elements: List<Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> =
        StorageLiterals.listLiteral(type, elements, name)

    fun dictionaryLiteral(type: MCFPPType, elements: Map<String, Var<*>>, name: String = TempPool.getVarIdentify()): Var<*> =
        StorageLiterals.dictionaryLiteral(type, elements, name)

    fun rangeIterationBounds(value: Var<*>): Pair<Var<*>, Var<*>>? =
        StorageIteration.rangeIterationBounds(value)

    fun intRegister(value: MCInt): StorageLayout.Scoreboard =
        StorageTempAllocation.intRegister(value)

    fun publishScore(value: MCInt, score: StorageLayout.Scoreboard): MCInt =
        StorageTempAllocation.publishScore(value, score)

    /** Called only after commands have produced the value at its allocated NBT location. */
    fun <T : Var<*>> publishNbt(value: T): T =
        StorageTempAllocation.publishNbt(value)

    fun publishBoolean(value: ScoreBool, score: StorageLayout.Scoreboard): ScoreBool =
        StorageTempAllocation.publishBoolean(value, score)

    fun booleanRegister(value: ScoreBool): StorageLayout.Scoreboard =
        StorageTempAllocation.booleanRegister(value)

    fun publishLegacyFloat(value: MCFloat, components: List<StorageLayout.Scoreboard>): MCFloat =
        StorageTempAllocation.publishLegacyFloat(value, components)

    fun legacyFloatRegisters(value: MCFloat): List<StorageLayout.Scoreboard>? =
        StorageTempAllocation.legacyFloatRegisters(value)

    fun declare(value: Var<*>, symbol: Symbol): StorageBinding =
        StorageBindings.declare(value, symbol)

    /** Selector mutation reuses already captured operands and freezes newly added ones. */
    fun updateSelector(value: top.mcfpp.core.lang.entity.SelectorVar, selector: top.mcfpp.lib.EntitySelector = value.value) =
        StorageBindings.updateSelector(value, selector)

    /** Entity construction freezes its operands; subsequent source writes cannot retarget it. */
    fun updateEntityTarget(value: top.mcfpp.core.lang.entity.SelectorVar, target: top.mcfpp.lib.EntityTarget,
                           preserveOperands: Boolean = false) =
        StorageBindings.updateEntityTarget(value, target, preserveOperands)

    /** Freeze a readonly payload into an independent compiler-only declaration. */
    internal fun freezeReadonly(value: Var<*>, name: String): Var<*>? =
        StoragePayloads.freezeReadonly(value, name)

    /** Runtime parameters arrive in the callee frame; no writer may capture an uninitialized prototype register. */
    fun bindIncomingParameter(value: Var<*>): StorageBinding =
        StorageBindings.bindIncomingParameter(value)

    fun bindStaticField(value: Var<*>) =
        StorageBindings.bindStaticField(value)

    /** Allocate a runtime receiver without pretending erased defaults are complete constants. */
    internal fun initializeTemplateReceiver(value: DataTemplateObject) =
        StorageBindings.initializeTemplateReceiver(value)

    internal fun registerMember(declaration: Var<*>, binding: StorageBinding, actualDeclaration: Boolean = false) =
        StorageBindings.registerMember(declaration, binding, actualDeclaration)

    fun ensure(value: Var<*>): StorageBinding =
        StorageBindings.ensure(value)

    internal fun seedParts(data: StoredData, parent: Place, value: Var<*>) =
        StorageBindings.seedParts(data, parent, value)

    fun quotedKey(key: String) =
        StoragePathEncoding.quotedKey(key)

    fun element(container: Var<*>, index: Var<*>, type: MCFPPType): Var<*> =
        StorageReads.element(container, index, type)

    /** A temporary access to the source Place; assigning it uses the ordinary payload copy. */
    fun view(source: Var<*>, target: MCFPPType, diagnose: Boolean = true): Var<*> =
        StorageConversions.view(source, target, diagnose)

    fun adapter(type: MCFPPType, name: String, binding: StorageBinding): Var<*> =
        StorageConversions.adapter(type, name, binding)

    /** The public union contract determines lookup, even when one producer is known exactly. */
    fun unionMember(owner: Var<*>, key: String, accessModifier: top.mcfpp.model.Member.AccessModifier): Pair<Var<*>?, Boolean> =
        StorageConversions.unionMember(owner, key, accessModifier)

    fun snapshot(value: Var<*>): CompilerValue? =
        StorageReads.snapshot(value)

    internal fun runtimeOnly(binding: StorageBinding): Boolean =
        StorageReads.runtimeOnly(binding)

    /** Prove a constant view from the complete payload, including erased record literals. */
    internal fun constantLayoutMatches(value: CompilerValue, target: MCFPPType): Boolean =
        StorageReads.constantLayoutMatches(value, target)

    /** Loading a register is materialization, not a logical write. */
    fun read(value: Var<*>): Var<*> =
        StorageReads.read(value)

    /** Receiver calls mutate the same payload without changing the source's nominal type. */
    fun writeReceiver(target: Var<*>, source: Var<*>, effect: Effect? = null) =
        StorageWrites.writeReceiver(target, source, effect)

    internal fun presence(property: top.mcfpp.core.lang.PropertyVar, present: Boolean): Var<*> =
        StorageReads.presence(property, present)

    internal fun canReadOptional(property: top.mcfpp.core.lang.PropertyVar): Boolean =
        StorageReads.canReadOptional(property)

    internal fun removeField(property: top.mcfpp.core.lang.PropertyVar) =
        StorageWrites.removeField(property)

    /** Constructor-only fixed-field installation: no accessor or provider runs in this scope. */
    internal fun initializeFixedField(target: Var<*>, source: Var<*>): Var<*> =
        StorageWrites.initializeFixedField(target, source)

    fun write(target: Var<*>, source: Var<*>): Var<*> =
        StorageWrites.write(target, source)

    internal fun checkCallWrites(name: String, effect: Effect, values: List<Var<*>>): Boolean =
        StorageWrites.checkCallWrites(name, effect, values)

    fun canWrite(target: Var<*>): Boolean =
        StorageWrites.canWrite(target)

    fun materialize(value: Var<*>) =
        StorageWrites.materialize(value)

    fun capture(value: Var<*>): Var<*> =
        StoragePayloads.capture(value)

    internal fun capture(value: Var<*>, keepIntScore: Boolean): Var<*> =
        StoragePayloads.capture(value, keepIntScore)

    /**
     * Evidence accompanying an actual runtime payload copy. Only initialized layouts/types
     * and finite code targets transfer; the destination never inherits a constant claim.
     * Addresses are rebased by Place identity, so none refer back to the producer's frame.
     */
    internal fun copyRuntimeEvidence(source: StorageBinding, target: StorageBinding, includeRoot: Boolean = true,
                                     preserveShape: Boolean = true) =
        StoragePayloads.copyRuntimeEvidence(source, target, includeRoot, preserveShape)

    /** Bind all callable payloads in an owned value, including nested containers, before publishing it. */
    fun bindFunctionTargets(value: Var<*>, resolver: FunctionTargetResolver) =
        StoragePayloads.bindFunctionTargets(value, resolver)

    data class Spill(val value: Var<*>, val path: NBTPath, val layout: StorageLayout)

    /** Expression temporaries outlive calls but must not share the callee's scratch slots. */
    fun spill(values: Collection<Var<*>>): List<Spill> =
        StorageTempAllocation.spill(values)

    fun restore(spills: List<Spill>) =
        StorageTempAllocation.restore(spills)

    internal fun offsetFrame(path: NBTPath, offset: Int): NBTPath =
        StorageTempAllocation.offsetFrame(path, offset)

    internal fun inFrame(binding: StorageBinding, offset: Int): StorageBinding =
        StorageTempAllocation.inFrame(binding, offset)

    fun address(value: Var<*>, location: Location): NBTPath =
        StorageTempAllocation.address(value, location)

    /** Rebase an address while a callee frame is active; data identity and write versions stay shared. */
    fun callerValue(value: Var<*>): Var<*> =
        StorageTempAllocation.callerValue(value)

    fun restoreScore(value: Var<*>, player: String, objective: String): Boolean =
        StorageTempAllocation.restoreScore(value, player, objective)

    fun barrier(values: Collection<Var<*>>) =
        StorageFlow.barrier(values)

    /** Keep the usual barrier for values and cached layouts that can read the written objective. */
    internal fun barrierAfterScoreSet(values: Collection<Var<*>>, objective: String) =
        StorageFlow.barrierAfterScoreSet(values, objective)

    /** Apply an actual callee's mapped writes, rather than invalidating unrelated visible roots. */
    fun applyEffect(values: Collection<Var<*>>, effect: Effect) =
        StorageFlow.applyEffect(values, effect)

    /** Successful straight-line setters prove initialization, without proving their runtime values. */
    internal fun applyDefiniteGlobalInitializations(values: Collection<Var<*>>, places: Set<Place>) =
        StorageFlow.applyDefiniteGlobalInitializations(values, places)

    fun flush(values: Collection<Var<*>>) =
        StorageFlow.flush(values)

    fun visibleValues(scope: top.mcfpp.model.scope.IScope): List<Var<*>> =
        StorageFlow.visibleValues(scope)

    /** Object fields retain their global producers even when absent from a caller's lexical scope. */
    internal fun callGlobals(): List<Var<*>> =
        StorageFlow.callGlobals()

    internal fun invalidateMutableGlobals(values: List<Var<*>>) =
        StorageFlow.invalidateMutableGlobals(values)

    fun encodeTo(path: NBTPath, source: Var<*>) =
        StoragePathEncoding.encodeTo(path, source)

    fun constantEncoding(value: Var<*>): Tag<*>? =
        StoragePathEncoding.constantEncoding(value)

    /** Representation follows the actual producer and immutable child evidence. */
    fun hasRuntimeRepresentation(value: Var<*>): Boolean =
        StoragePathEncoding.hasRuntimeRepresentation(value)

    internal fun collectionEncodingSupported(value: Var<*>): Boolean =
        StoragePathEncoding.collectionEncodingSupported(value)

    internal fun sourceEncoding(value: Var<*>): Class<out Tag<*>>? =
        StoragePathEncoding.sourceEncoding(value)

    internal fun encoding(type: MCFPPType): Class<out Tag<*>>? =
        StoragePathEncoding.encoding(type)

    internal fun reportListEncoding() =
        StoragePathEncoding.reportListEncoding()

    internal fun scoreTag(type: TypeId?): String =
        StoragePathEncoding.scoreTag(type)

    internal fun scoreWriter(path: NBTPath, player: String, objective: String, tag: String): () -> Unit =
        StoragePathEncoding.scoreWriter(path, player, objective, tag)

    internal fun snapshotTag(value: CompilerValue, type: TypeId? = null, types: Map<TypeId, MCFPPType> = emptyMap()): Tag<*>? =
        StoragePathEncoding.snapshotTag(value, type, types)

    fun actualType(value: Var<*>): MCFPPType =
        StorageConversions.actualType(value)

    internal fun restore(type: MCFPPType, snapshot: CompilerValue, name: String,
                        types: Map<TypeId, MCFPPType> = emptyMap()): Var<*>? =
        StorageConversions.restore(type, snapshot, name, types)
}
