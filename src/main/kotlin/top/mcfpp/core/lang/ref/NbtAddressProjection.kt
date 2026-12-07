package top.mcfpp.core.lang.ref

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.backend.StandardStringOperations
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.core.lang.MCInt
import top.mcfpp.core.lang.UnknownVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.Void
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.core.lang.context.ContextBorrowing
import top.mcfpp.core.lang.entity.EntityDataAddress
import top.mcfpp.core.lang.nbt.MCString
import top.mcfpp.lib.NBTPath
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.primitive.StringTag
import top.mcfpp.optimization.mir.NbtPathParser
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

internal object NbtAddressProjection {
    fun field(receiver: Var<*>, field: Var<*>): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        return EntityDataAddress.projected(append(receiver, MCFPPNBTRefType(field.type),
            MCString(StringTag(StorageAccess.quotedKey(field.identifier))), needsDot = true))
    }

    fun index(receiver: Var<*>, index: Var<*>): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        val layout = NbtSchemaResolver.index(receiver.type)
            ?: return fail("Cannot index address '${receiver.type}'")
        if (index.type != layout.keyType)
            return fail("NBT address index requires '${layout.keyType}'")
        val result = MCFPPNBTRefType(layout.valueType)
        if (index is MCInt) {
            val known = (snapshot(index) as? CompilerValue.Integral)?.value
            val fragment = if (known != null) MCString(StringTag("[$known]")) else {
                if (!hasMacros()) return fail("Runtime NBT projection requires a function-macro target")
                val path = slot()
                emit(Command("data modify").build(path.toCommandPart()).build("set value \"[")
                    .build(index.toCommandPart(), false).build("]\"", false))
                stringAt(path)
            }
            return EntityDataAddress.projected(append(receiver, result, fragment, needsDot = false))
        }
        val key = (snapshot(index) as? CompilerValue.Text)?.value
            ?: return fail("NBT dictionary projection requires a constant string key")
        return EntityDataAddress.projected(append(receiver, result,
            MCString(StringTag(StorageAccess.quotedKey(key))), needsDot = true))
    }

    fun path(receiver: Var<*>, valueType: MCFPPType, path: Var<*>): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        if (receiver.type !is MCFPPNBTRefType && receiver.type !is MCFPPNBTViewType)
            return fail("NBT path requires an NBT address")
        pathError(valueType, path)?.let { return fail(it) }
        val known = text(path)
        return append(receiver, MCFPPNBTRefType(valueType), path as MCString, known?.let { it.first() !in "[{" })
    }

    private fun pathError(type: MCFPPType, path: Var<*>): String? {
        if (path !is MCString) return "NBT path requires a string"
        if (type !is MCFPPGenericParamType && !type.hasRuntimeRepresentation)
            return "NBT path requires a type with a runtime storage layout"
        val known = text(path)
        return if (known != null && NbtPathParser.parse(known) == null) "Invalid relative NBT path '$known'" else null
    }

    fun immediateEntityRoot(receiver: Var<*>): ReferenceDescriptor? {
        if (!hasMacros() || Project.config.debugInfo || !Project.config.optimization.enabled(PassIds.COMMANDS) ||
            receiver.type !is MCFPPNBTViewType && receiver.type !is MCFPPNBTRefType) return null
        val descriptor = ReferenceValues.descriptor(receiver) ?: return null
        return descriptor.takeIf {
            it.kind == ReferenceKind.NBT_ENTITY && it.targetShape == ReferenceTargetShape.BoundExecutor &&
                it.pathShape.isEmpty() && it.fields.fields["path"]?.let(::unwrap) == CompilerValue.Text("") &&
                it.fields.fields["pathTail"]?.let(::unwrap) == CompilerValue.Text("")
        }
    }

    /** The selected root is a retained executor capability. Only the path needs a runtime snapshot. */
    fun writeImmediateEntityRoot(receiver: Var<*>, descriptor: ReferenceDescriptor, type: MCFPPType,
                                 fragment: Var<*>, evaluate: (Var<*>) -> Var<*>): Var<*> {
        return try {
            ReferenceValues.provenance(receiver).forEach(ContextBorrowing::requireUsable)
            pathError(type, fragment)?.let { return fail(it) }
            val path = if (fragment.symbol?.lambdaCaptureName == null) StorageAccess.capture(fragment) else fragment
            if (path.isError) return path
            val input = evaluate(path)
            ContextBorrowing.escapeDiagnostic(input, "an external reference target")?.let { return fail(it) }
            if (input.isError) return input
            if (!StorageAccess.satisfiesContract(input, type))
                return fail("Cannot assign '${input.type.typeName}' to '${type.typeName}' reference target")
            val value = input.implicitCast(type)
            if (value.isError) return value
            val literal = StorageAccess.constantEncoding(value)?.let(NbtEncoding::snbt)
            if (literal == null) StorageAccess.materialize(value)
            val command = ReferenceAccess.knownCommand(receiver, descriptor) { target ->
                val command = Command("data modify entity").build(requireNotNull(target)).build(path.toCommandPart())
                if (literal == null) command.build("set from").build(StorageAccess.ensure(value).path.toCommandPart())
                else command.build("set value").build(literal)
            }
            val macro = command.buildMacroFunctionWithStoredField(path, StorageAccess.ensure(path).path)
            if (macro != null) Function.addCommand(macro)
            else Function.addCommands(command.buildMacroFunction())
            EffectAnalysis.recordEffect(Effect.Unknown)
            Void
        } catch (failure: ContextAccessException) {
            fail(failure.message.orEmpty())
        }
    }

    fun view(receiver: Var<*>, schema: MCFPPType): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        if (receiver.type !is MCFPPNBTRefType && receiver.type !is MCFPPNBTViewType)
            return fail("NBT view requires an NBT address")
        NbtSchemaResolver.viewConflict(receiver.type, schema)?.let { return fail(it) }
        return copyAddress(receiver, MCFPPNBTViewType(schema))
    }

    fun blockView(receiver: Var<*>, type: MCFPPNBTViewType): ReferenceVar = copyAddress(receiver, type)

    /** Null [needsDot] means the runtime fragment determines the separator. */
    private fun append(receiver: Var<*>, type: MCFPPNBTRefType, fragment: MCString, needsDot: Boolean?): Var<*> {
        val source = EntityDataAddress.selected(receiver)?.bareRead() ?: receiver
        val metadata = ReferenceValues.metadata(source)
        val descriptor = metadata?.staticDescriptor
        val suffix = text(fragment)
        val base = descriptor?.fields?.fields?.get("path")?.let(::unwrap) as? CompilerValue.Text
        val tail = descriptor?.fields?.fields?.get("pathTail")?.let(::unwrap) as? CompilerValue.Text
        val root = if (base != null && tail != null)
            base.value.isEmpty() && tail.value.isEmpty() && descriptor?.pathShape.orEmpty().isEmpty() else null
        if (suffix != null && tail != null && (root != null || needsDot == false)) {
            val appended = tail.value + (if (root == false && needsDot == true) "." else "") + suffix
            if (base != null && descriptor?.pathShape.orEmpty().isEmpty() && NbtPathParser.parse(base.value + appended) == null)
                return fail("NBT path '$suffix' cannot be appended to '${base.value}${tail.value}'")
            return copyAddress(source, type, appended)
        }
        if (!hasMacros())
            return fail("Runtime NBT projection requires a function-macro target")
        val result = copyAddress(source, type, dynamicTail = true)
        val record = result.nbtPath
        val tailPath = record.memberIndex("pathTail")
        val args = slot()
        emit(Commands.dataSetValue(args, top.mcfpp.nbt.tags.CompoundTag()))
        val segment = args.memberIndex("segment")
        StorageAccess.encodeTo(segment, fragment)
        // An empty dynamic fragment represents an invalid address, including at the entity root.
        if (suffix == null)
            Function.addCommand("execute if data ${args.command()}{segment:\"\"} run data modify ${segment.command()} set value \"[\"")
        if (needsDot != false && root != true) {
            val condition = Command("execute")
            if (root == null) condition.build("unless data ${record.command()}{path:\"\",pathTail:\"\"}")
            if (needsDot == null) {
                val first = args.memberIndex("first")
                Function.addCommand("data modify ${first.command()} set string ${segment.command()} 0 1")
                condition.build("unless data ${args.command()}{first:\"[\"} unless data ${args.command()}{first:\"{\"}")
            }
            val dotted = if (suffix != null) Commands.dataSetValue(segment, StringTag(".$suffix"))
            else {
                val joined = StandardStringOperations.concatenate(MCString(StringTag(".")), stringAt(segment))
                Commands.dataSetFrom(segment, joined.nbtPath)
            }
            emit(if (root == false && needsDot == true) dotted else condition.build("run").build(dotted))
        }
        if (tail?.value == "") emit(Commands.dataSetFrom(tailPath, segment))
        else {
            val joined = StandardStringOperations.concatenate(stringAt(tailPath), stringAt(segment))
            emit(Commands.dataSetFrom(tailPath, joined.nbtPath))
        }
        return result
    }

    private fun copyAddress(receiver: Var<*>, type: MCFPPReferenceType, tail: String? = null,
                            dynamicTail: Boolean = false): ReferenceVar {
        val source = EntityDataAddress.selected(receiver)?.bareRead() ?: receiver
        ReferenceValues.provenance(source).forEach(ContextBorrowing::requireUsable)
        val metadata = ReferenceValues.metadata(source)
        val descriptors = metadata?.descriptors.orEmpty().mapTo(linkedSetOf()) { descriptor ->
            val fields = descriptor.fields.fields.toMutableMap()
            if (dynamicTail) fields.remove("pathTail")
            else if (tail != null) fields["pathTail"] = CompilerValue.Text(tail)
            descriptor.copy(fields = CompilerValue.Record(fields), complete = descriptor.complete && !dynamicTail)
        }
        // A complete local address can retain its scope evidence while remaining
        // a source constant. Library export still rejects scoped references.
        val constant = if (dynamicTail) null else
            (StorageAccess.snapshot(source) as? CompilerValue.Typed)?.takeIf { it.payload is CompilerValue.Record }
                ?: ReferenceValues.addressSnapshot(source)
        val result = if (constant != null) {
            val fields = (constant.payload as CompilerValue.Record).fields
            StorageAccess.literal(type, CompilerValue.Record(if (tail == null) fields
                else fields + ("pathTail" to CompilerValue.Text(tail))), types = StorageAccess.boundTypes(source)) as ReferenceVar
        } else {
            val runtime = type.buildUnConcrete(TempPool.getVarIdentify()).apply {
                nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
            }
            StorageAccess.encodeTo(runtime.nbtPath, source)
            if (tail != null) emit(Commands.dataSetValue(runtime.nbtPath.memberIndex("pathTail"), StringTag(tail)))
            StorageAccess.publishNbt(runtime)
            runtime
        }
        val binding = StorageAccess.ensure(result)
        binding.data.types.putAll(StorageAccess.boundTypes(source))
        val fact = binding.data.facts.read(binding.place)!!
        binding.data.facts.refine(binding.place, fact.copy(reference = ReferenceMetadata(descriptors,
            ReferenceValues.provenance(source), metadata?.targetFacts ?: top.mcfpp.lib.EntityFacts.UNKNOWN)))
        return result
    }

    private fun emit(command: Command) = Function.addCommands(command.buildMacroFunction())
    private fun hasMacros() = TargetCapabilities.forVersion(Project.config.version)?.functionMacros == true
    private fun slot() = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
    private fun NBTPath.command() = toCommandPart().analyze()
    private fun stringAt(path: NBTPath) = MCString().apply {
        nbtPath = path
        StorageAccess.publishNbt(this)
    }
    private fun unwrap(value: CompilerValue): CompilerValue = if (value is CompilerValue.Typed) unwrap(value.payload) else value
    private fun snapshot(value: Var<*>) = StorageAccess.snapshot(value)?.let(::unwrap)
    private fun text(value: Var<*>) = (snapshot(value) as? CompilerValue.Text)?.value

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar(TempPool.getVarIdentify())
    }
}
