package top.mcfpp.analysis

import top.mcfpp.backend.UUIDOrigin
import top.mcfpp.core.lang.context.ContextBorrowPayload
import top.mcfpp.core.lang.entity.EntityMembers
import top.mcfpp.core.lang.ref.*
import top.mcfpp.lib.EntityFacts
import top.mcfpp.lib.SelectorExpression
import top.mcfpp.optimization.mir.NbtPathParser
import top.mcfpp.type.*

/** Reconstructs static reference descriptors and borrow metadata inside TypedIR [FlowAnalysis]. */
internal object ReferenceFlowEvidence {
    fun entityAddress(
        instruction: EntityAddress,
        value: (ValueRef) -> ValueFacts,
        types: Map<TypeId, MCFPPType>,
    ): ReferenceMetadata {
        val kind = if (instruction.objective == null) ReferenceKind.NBT_ENTITY else ReferenceKind.SCORE_ENTITY
        val fields = linkedMapOf<String, CompilerValue>("kind" to CompilerValue.Text(kind.key))
        instruction.field?.let { fields["path"] = CompilerValue.Text(StorageAccess.quotedKey(it)) }
        instruction.objective?.let { ref ->
            (value(ref).value as? ValueKnowledge.Constant)?.value?.textValue()?.let { fields["objective"] = CompilerValue.Text(it) }
        }
        val (shape, facts, targetField) = targetEvidence(instruction.target, types)
        targetField?.let { fields["target"] = it }
        return ReferenceMetadata(
            setOf(ReferenceDescriptor(kind, CompilerValue.Record(fields), shape, complete = false)),
            targetFacts = facts,
        )
    }

    fun nbtAddress(
        instruction: NbtAddress,
        value: (ValueRef) -> ValueFacts,
        origin: (ValueRef) -> Place?,
        state: FlowFacts,
        types: Map<TypeId, MCFPPType>,
    ): ReferenceMetadata {
        val inherited = instruction.inputs.firstOrNull()?.let { value(it).reference }
        val borrows = inherited?.borrows.orEmpty() + listOfNotNull(instruction.borrow)
        return when (instruction.operation) {
            NbtAddressOperation.BLOCK_AT -> {
                val fields = linkedMapOf<String, CompilerValue>(
                    "kind" to CompilerValue.Text(ReferenceKind.NBT_BLOCK.key),
                    "path" to CompilerValue.Text(""),
                )
                instruction.inputs.firstOrNull()?.let { dim ->
                    (value(dim).value as? ValueKnowledge.Constant)?.value?.textValue()?.let { fields["dimension"] = CompilerValue.Text(it) }
                }
                if (instruction.inputs.size == 4) {
                    listOf("x", "y", "z").forEachIndexed { index, key ->
                        ((value(instruction.inputs[index + 1]).value as? ValueKnowledge.Constant)?.value?.unwrapTyped() as? CompilerValue.Integral)
                            ?.let { fields[key] = it }
                    }
                }
                ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_BLOCK, CompilerValue.Record(fields))), borrows)
            }
            NbtAddressOperation.BOUND_BLOCK -> {
                val position = instruction.borrow as ContextBorrowPayload.Position
                val fields = CompilerValue.Record(mapOf(
                    "kind" to CompilerValue.Text(ReferenceKind.NBT_BLOCK.key),
                    "path" to CompilerValue.Text(""),
                    "target" to CompilerValue.Record(mapOf(
                        "kind" to CompilerValue.Text("bound_position"),
                        "borrow" to CompilerValue.Text(ReferenceValues.borrowIdentity(position)),
                    )),
                ))
                ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_BLOCK, fields, ReferenceTargetShape.BoundPosition)), borrows)
            }
            NbtAddressOperation.DAT -> datEvidence(instruction, value, origin, state, types, borrows, inherited)
            NbtAddressOperation.VIEW -> inherited ?: ReferenceMetadata(borrows = borrows)
            NbtAddressOperation.FIELD -> projectStaticPath(inherited, borrows) { base ->
                val segment = StorageAccess.quotedKey(requireNotNull(instruction.field))
                if (base.isEmpty()) segment else "$base.$segment"
            }
            NbtAddressOperation.INDEX -> {
                val key = (value(instruction.inputs[1]).value as? ValueKnowledge.Constant)?.value?.unwrapTyped()
                when (key) {
                    is CompilerValue.Integral -> projectStaticPath(inherited, borrows) { base -> "$base[${key.value}]" }
                    is CompilerValue.Text -> projectStaticPath(inherited, borrows) { base ->
                        val segment = StorageAccess.quotedKey(key.value)
                        if (base.isEmpty()) segment else "$base.$segment"
                    }
                    else -> clearPath(inherited, borrows)
                }
            }
            NbtAddressOperation.PATH -> {
                val suffix = (value(instruction.inputs[1]).value as? ValueKnowledge.Constant)?.value?.textValue()
                    ?.takeIf { NbtPathParser.parse(it) != null }
                if (suffix != null) projectStaticPath(inherited, borrows) { base ->
                    if (base.isEmpty() || suffix.first() in "[{") "$base$suffix" else "$base.$suffix"
                } else clearPath(inherited, borrows)
            }
        }
    }

    private fun datEvidence(
        instruction: NbtAddress,
        value: (ValueRef) -> ValueFacts,
        origin: (ValueRef) -> Place?,
        state: FlowFacts,
        types: Map<TypeId, MCFPPType>,
        borrows: Set<ContextBorrowPayload>,
        inherited: ReferenceMetadata?,
    ): ReferenceMetadata {
        val borrow = instruction.borrow as? ContextBorrowPayload.Executor
        if (borrow != null) {
            val fields = CompilerValue.Record(mapOf(
                "kind" to CompilerValue.Text(ReferenceKind.NBT_ENTITY.key),
                "path" to CompilerValue.Text(""),
                "target" to CompilerValue.Record(mapOf(
                    "kind" to CompilerValue.Text("bound_executor"),
                    "borrow" to CompilerValue.Text(ReferenceValues.borrowIdentity(borrow)),
                )),
            ))
            return ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_ENTITY, fields, ReferenceTargetShape.BoundExecutor)),
                borrows, borrow.binding.facts)
        }
        val host = instruction.inputs.single()
        val hostType = types[host.type]
        if (hostType == MCFPPBlockRefType) return inherited ?: ReferenceMetadata(borrows = borrows)
        if (NbtHostAddresses.isStorageType(hostType)) {
            val constantRecord = ((value(host).value as? ValueKnowledge.Constant)?.value?.unwrapTyped() as? CompilerValue.Record)
                ?.fields?.get("id")?.textValue()
            val fieldRecord = if (constantRecord == null)
                origin(host)?.let { (state.read(it.field("id"))?.value as? ValueKnowledge.Constant)?.value?.textValue() } else null
            val storageId = constantRecord ?: fieldRecord
            val fields = linkedMapOf<String, CompilerValue>(
                "kind" to CompilerValue.Text(ReferenceKind.NBT_STORAGE.key),
                "path" to CompilerValue.Text(""),
            )
            storageId?.let { fields["storage"] = CompilerValue.Text(it) }
            return ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_STORAGE, CompilerValue.Record(fields))), borrows)
        }
        if (hostType is MCFPPEntityType) {
            if (host is ValueRef.Constant) {
                val (shape, facts, targetField) = targetEvidence(EntityOperand.Literal(hostType, host), types)
                val fields = linkedMapOf<String, CompilerValue>(
                    "kind" to CompilerValue.Text(ReferenceKind.NBT_ENTITY.key),
                    "path" to CompilerValue.Text(""),
                )
                targetField?.let { fields["target"] = it }
                return ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_ENTITY, CompilerValue.Record(fields), shape)),
                    borrows, facts)
            }
            val fields = CompilerValue.Record(mapOf("kind" to CompilerValue.Text(ReferenceKind.NBT_ENTITY.key), "path" to CompilerValue.Text("")))
            return ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_ENTITY, fields)), borrows)
        }
        if (hostType is MCFPPEntityRefType) {
            val shape = if (UUIDOrigin.enabled) ReferenceTargetShape.UUIDValue else null
            val fields = CompilerValue.Record(mapOf("kind" to CompilerValue.Text(ReferenceKind.NBT_ENTITY.key), "path" to CompilerValue.Text("")))
            val facts = EntityMembers.facts(hostType, null) ?: EntityFacts.SINGLE
            return ReferenceMetadata(setOf(ReferenceDescriptor(ReferenceKind.NBT_ENTITY, fields, shape)), borrows, facts)
        }
        return ReferenceMetadata(borrows = borrows)
    }

    private fun projectStaticPath(
        inherited: ReferenceMetadata?,
        borrows: Set<ContextBorrowPayload>,
        append: (String) -> String,
    ): ReferenceMetadata {
        val descriptors = inherited?.descriptors.orEmpty().mapTo(linkedSetOf()) { descriptor ->
            val base = descriptor.fields.fields["path"]?.textValue()
            val fields = descriptor.fields.fields.toMutableMap()
            fields.remove("entityFieldProjection")
            if (base != null) fields["path"] = CompilerValue.Text(append(base)) else fields.remove("path")
            descriptor.copy(fields = CompilerValue.Record(fields), complete = false)
        }
        return ReferenceMetadata(descriptors, borrows, inherited?.targetFacts ?: EntityFacts.UNKNOWN)
    }

    private fun clearPath(inherited: ReferenceMetadata?, borrows: Set<ContextBorrowPayload>): ReferenceMetadata {
        val descriptors = inherited?.descriptors.orEmpty().mapTo(linkedSetOf()) { descriptor ->
            val fields = descriptor.fields.fields - "entityFieldProjection" - "path"
            descriptor.copy(fields = CompilerValue.Record(fields), complete = false)
        }
        return ReferenceMetadata(descriptors, borrows, inherited?.targetFacts ?: EntityFacts.UNKNOWN)
    }

    private fun targetEvidence(
        target: EntityOperand,
        types: Map<TypeId, MCFPPType>,
    ): Triple<ReferenceTargetShape?, EntityFacts, CompilerValue.Record?> = when (target) {
        is EntityOperand.Borrow -> Triple(ReferenceTargetShape.BoundExecutor, EntityFacts.SINGLE, null)
        is EntityOperand.Literal -> {
            val expression = SelectorExpression.restore(CompilerValue.Typed(target.type.typeId, target.value.value))
            if (expression == null) Triple(null, EntityFacts.UNKNOWN, null)
            else when (val direct = expression.directTarget) {
                null -> {
                    val shape = ReferenceTargetShape.Selector(expression.kind, expression.predicates.map {
                        ReferenceTargetShape.Filter(it.identifier, it.reverse, it.operand.reference.type)
                    })
                    val facts = expression.selector(emptyMap(), null)?.facts()
                        ?: EntityMembers.facts(target.type, null) ?: EntityFacts.UNKNOWN
                    val filters = expression.predicates.map { filter ->
                        val item = linkedMapOf<String, CompilerValue>(
                            "name" to CompilerValue.Text(filter.identifier),
                            "reverse" to CompilerValue.Bool(filter.reverse),
                        )
                        (filter.operand.reference as? ValueRef.Constant)?.let { item["operand"] = CompilerValue.Typed(it.type, it.value) }
                        CompilerValue.Record(item)
                    }
                    val targetRecord = CompilerValue.Record(mapOf(
                        "kind" to CompilerValue.Text("selector"),
                        "selectorKind" to CompilerValue.Text(expression.kind.name),
                        "filters" to CompilerValue.Sequence(filters),
                    ))
                    Triple(shape, facts, targetRecord)
                }
                else -> {
                    val shape = when (direct.kind) {
                        SelectorExpression.DirectKind.PLAYER_NAME -> ReferenceTargetShape.PlayerName
                        SelectorExpression.DirectKind.UUID_TEXT -> ReferenceTargetShape.UUIDText
                    }
                    val facts = if (direct.kind == SelectorExpression.DirectKind.PLAYER_NAME) EntityFacts.PLAYER else EntityFacts.SINGLE
                    val record = linkedMapOf<String, CompilerValue>("kind" to CompilerValue.Text(direct.kind.name.lowercase()))
                    (direct.operand.reference as? ValueRef.Constant)?.let { record["operand"] = CompilerValue.Typed(it.type, it.value) }
                    Triple(shape, facts, CompilerValue.Record(record))
                }
            }
        }
    }
}
