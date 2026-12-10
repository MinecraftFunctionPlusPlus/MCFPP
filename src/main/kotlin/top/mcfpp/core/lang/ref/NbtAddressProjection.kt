package top.mcfpp.core.lang.ref

import top.mcfpp.Project
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.EffectAnalysis
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.textValue
import top.mcfpp.analysis.unwrapTyped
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
        EntityNbtField.requirePolicyIntact(receiver)?.let { return fail(it) }
        return append(receiver, MCFPPNBTRefType(field.type),
            MCString(StringTag(StorageAccess.quotedKey(field.identifier))), needsDot = true)
    }

    fun index(receiver: Var<*>, index: Var<*>): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        EntityNbtField.requirePolicyIntact(receiver)?.let { return fail(it) }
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
            return append(receiver, result, fragment, needsDot = false)
        }
        val key = (snapshot(index) as? CompilerValue.Text)?.value
            ?: return fail("NBT dictionary projection requires a constant string key")
        return append(receiver, result, MCString(StringTag(StorageAccess.quotedKey(key))), needsDot = true)
    }

    fun path(receiver: Var<*>, valueType: MCFPPType, path: Var<*>): Var<*> {
        ContextBorrowing.diagnostic(receiver)?.let { return fail(it) }
        EntityNbtField.requirePolicyIntact(receiver)?.let { return fail(it) }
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
                it.fields.fields["path"]?.textValue() == ""
        }
    }

    /** The selected root is a retained executor capability. Only the path needs a runtime snapshot. */
    fun writeImmediateEntityRoot(receiver: Var<*>, descriptor: ReferenceDescriptor, type: MCFPPType,
                                 fragment: Var<*>, evaluate: (Var<*>) -> Var<*>): Var<*> {
        return try {
            ReferenceValues.provenance(receiver).forEach(ContextBorrowing::requireUsable)
            pathError(type, fragment)?.let { return fail(it) }
            val known = text(fragment)
            val path = if (known != null) {
                StorageAccess.literal(MCFPPBaseType.String, CompilerValue.Text(known))
            } else {
                val targetSlot = slot()
                StorageAccess.encodeTo(targetSlot, fragment)
                if (Project.config.behavior.checkedNbtPath) {
                    val key = StorageAccess.quotedKey((targetSlot.pathList.last() as top.mcfpp.lib.MemberPath).value.value.value)
                    val parent = targetSlot.parent()!!.toCommandPart()
                    Function.addCommand(Command("execute if data").build(parent).build("{$key:\"\"} run", false)
                        .build(Commands.dataSetValue(targetSlot, StringTag("["))))
                }
                stringAt(targetSlot)
            }
            val input = evaluate(path)
            ContextBorrowing.escapeDiagnostic(input, "an external reference target")?.let { return fail(it) }
            if (input.isError) return input
            if (!StorageAccess.satisfiesContract(input, type))
                return fail("Cannot assign '${input.type.typeName}' to '${type.typeName}' reference target")
            val converted = input.implicitCast(type)
            if (converted.isError) return converted
            val value = StorageAccess.capture(converted)
            if (value.isError) return value
            val literal = StorageAccess.constantEncoding(value)?.let(NbtEncoding::snbt)
            if (literal == null) StorageAccess.materialize(value)
            val command = ReferenceAccess.knownCommand(receiver, descriptor) { target ->
                val command = Command("data modify entity").build(requireNotNull(target)).build(path.toCommandPart())
                if (literal == null) command.build("set from").build(StorageAccess.ensure(value).path.toCommandPart())
                else command.build("set value").build(literal)
            }
            val macro = if (known == null) command.buildMacroFunctionWithStoredField(path, StorageAccess.ensure(path).path) else null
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
        EntityNbtField.policyDiagnostic(receiver)?.let { return fail(it) }
        if (receiver.type !is MCFPPNBTRefType && receiver.type !is MCFPPNBTViewType)
            return fail("NBT view requires an NBT address")
        NbtSchemaResolver.viewConflict(receiver.type, schema)?.let { return fail(it) }
        return copyAddress(receiver, MCFPPNBTViewType(schema))
    }

    fun blockView(receiver: Var<*>, type: MCFPPNBTViewType): ReferenceVar = copyAddress(receiver, type)

    /** Null [needsDot] means the runtime fragment determines the separator. */
    private fun append(receiver: Var<*>, type: MCFPPNBTRefType, fragment: MCString, needsDot: Boolean?): Var<*> {
        val metadata = ReferenceValues.metadata(receiver)
        val descriptor = metadata?.staticDescriptor
        val suffix = text(fragment)
        val base = descriptor?.fields?.fields?.get("path")?.textValue()
        val root = base?.isEmpty()
        if (suffix != null && base != null) {
            val appended = base + (if (root == false && needsDot == true) "." else "") + suffix
            if (NbtPathParser.parse(appended) == null)
                return fail("NBT path '$suffix' cannot be appended to '$base'")
            return copyAddress(receiver, type, appended)
        }
        if (!hasMacros())
            return fail("Runtime NBT projection requires a function-macro target")
        val result = copyAddress(receiver, type, dynamicPath = true)
        val record = result.nbtPath
        val pathSlot = record.memberIndex("path")
        val checked = Project.config.behavior.checkedNbtPath
        if (!checked && base != null) {
            if (base.isEmpty()) StorageAccess.encodeTo(pathSlot, fragment)
            else {
                // Unchecked dynamic strings are member-relative. Typed index projection carries
                // its separator statically; bracket/filter-leading strings need checked mode.
                val prefix = base + if (needsDot == false) "" else "."
                val joined = StandardStringOperations.concatenate(MCString(StringTag(prefix)), fragment)
                emit(Commands.dataSetFrom(pathSlot, joined.nbtPath))
            }
            return result
        }
        val args = slot()
        emit(Commands.dataSetValue(args, top.mcfpp.nbt.tags.CompoundTag()))
        val segment = args.memberIndex("segment")
        StorageAccess.encodeTo(segment, fragment)
        // An empty dynamic fragment represents an invalid address, including at the entity root.
        if (checked && suffix == null)
            Function.addCommand("execute if data ${args.command()}{segment:\"\"} run data modify ${segment.command()} set value \"[\"")
        if (needsDot != false && root != true) {
            val condition = Command("execute")
            if (root == null) condition.build("unless data ${record.command()}{path:\"\"}")
            if (checked && needsDot == null) {
                val first = args.memberIndex("first")
                Function.addCommand("data modify ${first.command()} set string ${segment.command()} 0 1")
                condition.build("unless data ${args.command()}{first:\"[\"} unless data ${args.command()}{first:\"{\"}")
            }
            val dotted = if (suffix != null) Commands.dataSetValue(segment, StringTag(".$suffix"))
            else {
                val joined = StandardStringOperations.concatenate(MCString(StringTag(".")), stringAt(segment))
                Commands.dataSetFrom(segment, joined.nbtPath)
            }
            emit(if (root == false && (needsDot == true || !checked)) dotted else condition.build("run").build(dotted))
        }
        if (base == "") emit(Commands.dataSetFrom(pathSlot, segment))
        else {
            val joined = StandardStringOperations.concatenate(stringAt(pathSlot), stringAt(segment))
            emit(Commands.dataSetFrom(pathSlot, joined.nbtPath))
        }
        return result
    }

    private fun copyAddress(receiver: Var<*>, type: MCFPPReferenceType, path: String? = null,
                            dynamicPath: Boolean = false): ReferenceVar {
        ReferenceValues.provenance(receiver).forEach(ContextBorrowing::requireUsable)
        val metadata = ReferenceValues.metadata(receiver)
        val derivedChild = path != null || dynamicPath
        val descriptors = metadata?.descriptors.orEmpty().mapTo(linkedSetOf()) { descriptor ->
            val fields = descriptor.fields.fields.toMutableMap()
            if (derivedChild) fields.remove("entityFieldProjection")
            if (dynamicPath) fields.remove("path")
            else if (path != null) fields["path"] = CompilerValue.Text(path)
            descriptor.copy(fields = CompilerValue.Record(fields), complete = descriptor.complete && !dynamicPath)
        }
        // A complete local address can retain its scope evidence while remaining
        // a source constant. Library export still rejects scoped references.
        val constant = if (dynamicPath) null else
            (StorageAccess.snapshot(receiver) as? CompilerValue.Typed)?.takeIf { it.payload is CompilerValue.Record }
                ?: ReferenceValues.addressSnapshot(receiver)
        val result = if (constant != null) {
            val baseFields = (constant.payload as CompilerValue.Record).fields
            val fields = if (derivedChild) baseFields - "entityFieldProjection" else baseFields
            StorageAccess.literal(type, CompilerValue.Record(if (path == null) fields
                else fields + ("path" to CompilerValue.Text(path))), types = StorageAccess.boundTypes(receiver)) as ReferenceVar
        } else {
            val runtime = type.buildUnConcrete(TempPool.getVarIdentify()).apply {
                nbtPath = NBTPath.stack.intIndex(0).memberIndex(identifier)
            }
            StorageAccess.encodeTo(runtime.nbtPath, receiver)
            if (derivedChild) emit(Command("data remove").build(runtime.nbtPath.memberIndex("entityFieldProjection").toCommandPart()))
            if (path != null) emit(Commands.dataSetValue(runtime.nbtPath.memberIndex("path"), StringTag(path)))
            StorageAccess.publishNbt(runtime)
            runtime
        }
        val binding = StorageAccess.ensure(result)
        binding.data.types.putAll(StorageAccess.boundTypes(receiver))
        val fact = binding.data.facts.read(binding.place)!!
        binding.data.facts.refine(binding.place, fact.copy(reference = ReferenceMetadata(descriptors,
            ReferenceValues.provenance(receiver), metadata?.targetFacts ?: top.mcfpp.lib.EntityFacts.UNKNOWN)))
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
    private fun snapshot(value: Var<*>) = StorageAccess.snapshot(value)?.unwrapTyped()
    private fun text(value: Var<*>) = (snapshot(value) as? CompilerValue.Text)?.value

    private fun fail(message: String): Var<*> {
        LogProcessor.error(message)
        return UnknownVar(TempPool.getVarIdentify())
    }
}
