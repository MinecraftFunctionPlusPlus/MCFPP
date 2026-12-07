package top.mcfpp.mni

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.Place
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.ValueRef
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.BaseBool
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.entity.EntityPropertyView
import top.mcfpp.model.function.Function
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor

/**
 * Arguments and compiler state for one native MCFPP function call.
 * Built-in native implementations use this context while the compiler handles the call.
 * @property function MCFPP function receiving the generated commands.
 * @property declaredReturnType MCFPP result type declared by the native signature.
 */
class NativeCallContext internal constructor(
    val function: Function,
    receiver: Var<*>?,
    arguments: List<Var<*>>,
    val declaredReturnType: MCFPPType = MCFPPPrivateType.Void,
    contextArguments: Map<String, Var<*>> = emptyMap(),
    internal val discardResult: Boolean = false,
) {
    private val receiverAdapter = receiver?.let(::normalize)
    private val argumentAdapters = arguments.map(::normalize)
    private val contextAdapters = contextArguments.mapValues { normalize(it.value) }
    /** Scoped dependencies, separate from the provider's ordinary JVM argument order. */
    val contextArguments: Map<String, ValueRef> = contextAdapters.mapValues { reference(it.value) }

    internal fun withContextArguments(action: (Map<String, Var<*>>) -> Unit) {
        function.runInFunction { action(contextAdapters) }
    }
    private val binding = receiverAdapter?.let { StorageAccess.ensure((it as? EntityPropertyView)?.target ?: it) }
    private var publishedResult: Var<*>? = null
    internal var omittedResult: Boolean = false
        private set

    internal fun omitResult() {
        check(discardResult)
        omittedResult = true
    }

    /** Bound argument values in JVM call order. */
    val arguments: List<ValueRef> = argumentAdapters.map(::reference)

    /** The result published by the native implementation, or null before publication. */
    var result: ValueRef? = null
        private set

    /** Instance receiving the call, or null for a global or static call. */
    val receiver: ValueRef?
        get() = receiverAdapter?.let { reference((it as? EntityPropertyView)?.target ?: it) }

    /** Storage location of the instance receiving the call, when an instance exists. */
    val receiverPlace: Place?
        get() = binding?.place

    /** Instance value known during compilation, or null when its value requires runtime evaluation. */
    val receiverSnapshot: CompilerValue?
        get() = receiverAdapter?.let(StorageAccess::snapshot)

    /** Returns the compile-time value at zero-based [index], or null when the argument value requires runtime evaluation. */
    fun argumentSnapshot(index: Int): CompilerValue? = StorageAccess.snapshot(argumentAdapters[index])

    /** Bound read-only and normal arguments, in declaration order. Normal arguments own their captured values. */
    fun argument(index: Int): Var<*> = argumentAdapters[index]

    /** The bound receiver of a member native function. */
    fun receiverValue(): Var<*> = requireNotNull(receiverAdapter) { "Native call has no receiver" }

    private fun reference(value: Var<*>): ValueRef = StorageAccess.ensure(value).let {
        it.view ?: ValueRef.Read(value.type.typeId, it.place)
    }

    private fun normalize(value: Var<*>): Var<*> {
        var adapter = if (top.mcfpp.core.lang.context.ContextBorrowing.payload(value) != null) StorageAccess.read(value) else value
        function.runInFunction {
            if (value is BaseBool && value !is ScoreBool) adapter = value.toScoreBool(false)
        }
        return adapter
    }

    /** Compiler providers use adapters inside the explicit caller context. */
    internal fun withAdapters(action: (Var<*>, List<Var<*>>) -> Unit) {
        function.runInFunction {
            val receiver = receiverAdapter
            if (receiver == null) {
                LogProcessor.error("Native call has no receiver")
                return@runInFunction
            }
            action(receiver, argumentAdapters)
        }
    }

    internal fun withArguments(action: (List<Var<*>>) -> Unit) {
        function.runInFunction { action(argumentAdapters) }
    }

    /** Publish the MCFPP result of this native call. */
    fun publishResult(value: Var<*>) {
        top.mcfpp.core.lang.context.ContextBorrowing.escapeDiagnostic(value, "a native function return")?.let {
            LogProcessor.error(it)
            return
        }
        val adapter = normalize(value)
        if (adapter.isError) return
        val binding = StorageAccess.ensure(adapter)
        if (binding.data.facts.read(binding.place)?.state != top.mcfpp.analysis.ValueState.INITIALIZED) {
            LogProcessor.error("Native operation did not produce an initialized result '${adapter.identifier}'")
            return
        }
        val reference = reference(adapter)
        result = StorageAccess.snapshot(adapter)?.let { ValueRef.Constant(adapter.type.typeId, it) } ?: reference
        publishedResult = adapter
    }

    /** An accessor can expose a borrowed reference within the receiver's existing scope. */
    internal fun publishReferenceProperty(value: top.mcfpp.core.lang.ref.ReferenceVar) {
        top.mcfpp.core.lang.ref.ReferenceValues.provenance(value)
            .forEach(top.mcfpp.core.lang.context.ContextBorrowing::requireUsable)
        require(value.type == declaredReturnType)
        result = reference(value)
        publishedResult = value
    }

    /** Views stay attached to the entity selected by the property chain. */
    internal fun publishPropertyView(value: EntityPropertyView) {
        require(value.type == declaredReturnType)
        result = reference(value.target)
        publishedResult = value
    }

    internal fun resultAdapter(): Var<*>? = publishedResult

    /** Restores [payload] as the receiver's MCFPP type and writes it through the receiver's storage location. */
    fun writeReceiver(payload: CompilerValue) {
        function.runInFunction {
            val receiver = receiverAdapter
            if (receiver == null) {
                LogProcessor.error("Native call has no receiver to write")
                return@runInFunction
            }
            val stored = StorageAccess.ensure(receiver)
            val value = StorageAccess.restore(
                StorageAccess.actualType(receiver),
                payload,
                receiver.identifier,
                stored.data.types
            )
            if (value == null) {
                LogProcessor.error("Cannot restore native receiver payload as '${StorageAccess.actualType(receiver)}'")
                return@runInFunction
            }
            StorageAccess.write(receiver, value)
        }
    }
}
