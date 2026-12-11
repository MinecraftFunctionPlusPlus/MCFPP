package top.mcfpp.analysis

import top.mcfpp.library.syntax.canonicalName
import top.mcfpp.model.scope.FieldContract
import top.mcfpp.model.scope.FieldCandidate
import top.mcfpp.model.scope.InheritedFields
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.antlr.fieldName
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.Member.AccessModifier
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.compound.CompiledGenericObjectDataTemplate
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericObjectDataTemplate
import top.mcfpp.model.compound.ObjectDataTemplate
import top.mcfpp.model.scope.CompoundDataScope
import top.mcfpp.type.*
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPGenericDataTemplateType
import top.mcfpp.type.MCFPPGenericObjectDataTemplateType
import top.mcfpp.type.TypeId
import top.mcfpp.util.StringHelper.splitNamespaceID
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as P

/** Reads compiler syntax and pure facts; it never invokes a field/body visitor or creates adapters. */
internal class PreparedTemplateHeaderReader(
    private val session: SignaturePreparationSession,
    private val lexical: DeclarationLexicalSnapshot,
    private val limits: HeaderReadLimits
) {
    private class Entry(
        val owner: PreparedTemplateReservation,
        val lexical: DeclarationLexicalSnapshot,
        val path: List<String>
    )
    private class Completion(val requests: List<DeclarationCompletionRequest>) : RuntimeException()
    private var nodes = 0
    private val domains = arrayListOf(lexical)
    private val entries = linkedMapOf<SpecializationKey, Entry>()
    private val queue = ArrayDeque<Entry>()
    private val completed = arrayListOf<PreparedTemplateHeader>()
    private lateinit var active: Entry

    fun read(batch: PreparedHeaderBatch): HeaderReadResult {
        val origin = batch.headers.firstOrNull()?.source ?: SourceSpan.unknown()
        var restore: () -> Unit = {}
        try {
            restore = session.checkpointHeaderReader(batch, origin)
            if (lexical.headerSession !== session) fail(origin, "Header queue belongs to a foreign lexical domain")
            for (header in batch.headers) enqueue(header, null)
            while (queue.isNotEmpty()) {
                active = queue.removeFirst()
                session.requireHeaderReader(active.owner, active.owner.source)
                val record = readLocal(active)
                completed.add(record)
                discover()
            }
            val inherited = inheritedHeaders().map { session.recordReaderHeader(it.owner, it) }
            val updated = if (batch.headers.isEmpty()) batch else session.refreshHeaderReaderBatch(batch.headers.first())
            return HeaderReadResult.LocalHeaders(inherited, updated)
        } catch (completion: Completion) {
            // These are explicit declaration requests, not proof that an unfinished header is ready.
            val owner = batch.headers.firstOrNull()
            val updated = if (owner == null) batch else session.refreshHeaderReaderBatch(owner, owner.source, completion.requests)
            return HeaderReadResult.NeedsCompletion(completion.requests, updated)
        } catch (failure: PreparationFactFailure) {
            restore()
            return HeaderReadResult.Rejected(listOf(PreparationDiagnostic(failure.code, failure.source, failure.message.orEmpty())))
        }
    }

    private fun label(owner: PreparedTemplateReservation) = "${owner.prototype.namespace}:${owner.prototype.identifier}${owner.identity.arguments}"

    private fun fail(source: SourceSpan, message: String, code: PreparationFactCode = PreparationFactCode.UNPREPARED_TYPE): Nothing {
        val path = if (::active.isInitialized) active.path.joinToString(" -> ") else entries.values.firstOrNull()?.path?.joinToString(" -> ").orEmpty()
        throw PreparationFactFailure(code, source, "$message; header path: $path")
    }

    private fun enqueue(owner: PreparedTemplateReservation, parent: Entry?) {
        if (owner.key in entries) return
        val path = parent?.path.orEmpty() + label(owner)
        if (entries.size >= limits.maxSpecializations) fail(owner.source, "Header specialization budget exceeded: ${path.joinToString(" -> ")}")
        if (path.size > limits.maxDepth) fail(owner.source, "Header depth budget exceeded: ${path.joinToString(" -> ")}")
        if (path.size > limits.maxRounds) fail(owner.source, "Header queue round budget exceeded: ${path.joinToString(" -> ")}")
        val domain = domains.firstOrNull { it.template(owner.prototype, owner.prototype.ctx) != null }
            ?: fail(owner.source, "No original declaration domain for ${label(owner)}")
        Entry(owner, domain, headerList(path)).also {
            entries[owner.key] = it
            queue.addLast(it)
        }
    }

    private fun discover() {
        for (header in session.readerReservations(active.owner)) enqueue(header, active)
    }

    private class InheritanceNode(
        val identity: TypeId,
        val parents: List<TypeId>,
        val fields: List<PreparedVisibleField>,
        val source: SourceSpan,
        val completedLayout: Boolean = false
    )
    private class CompletedParent(val model: CompoundData, val source: SourceSpan, val entry: Entry)

    /** Finish the whole graph before installing records: reference cycles are not inheritance cycles. */
    private fun inheritedHeaders(): List<PreparedTemplateHeader> {
        fun fieldBound(bound: DeclarationBinding.Bound, constant: Boolean): DeclarationBinding.Bound {
            if (!constant || bound.type is MCFPPLiteralType || bound.constant == null) return bound
            val literal = TypeCompositions.literalOrNull(bound.type, bound.constant) ?: return bound
            val descriptors = LinkedHashMap(bound.descriptors)
            descriptors[bound.type.typeId] = bound.type
            descriptors[literal.typeId] = literal
            return bound.copy(type = literal, constant = CompilerValue.Typed(literal.typeId, literal.value),
                descriptors = Collections.unmodifiableMap(descriptors))
        }
        val records = completed.associateBy { it.owner.identity }
        val graph = linkedMapOf<TypeId, InheritanceNode>()
        val models = linkedMapOf<TypeId, CompoundData>()
        completed.forEach { models[it.owner.identity] = it.owner.model }
        val actual = ArrayDeque<CompletedParent>()
        fun supported(model: CompoundData, source: SourceSpan) {
            // The production default chain ends at this exact compiler-owned object declaration.
            // A same-named CompoundData or an arbitrary subclass is not a builtin capability.
            if (model.javaClass == CompoundData::class.java && model === MCFPPBaseType.Object.instanceData) return
            if (model.javaClass !in setOf<Class<*>>(
                    DataTemplate::class.java,
                    ObjectDataTemplate::class.java,
                    CompiledGenericDataTemplate::class.java,
                    CompiledGenericObjectDataTemplate::class.java
                )
            )
                fail(source, "Unsupported inherited declaration shape ${model.javaClass.name}")
        }
        fun parent(type: MCFPPType, source: SourceSpan): TypeId {
            if (type.javaClass !in setOf<Class<*>>(
                    MCFPPDataTemplateType::class.java,
                    MCFPPObjectDataTemplateType::class.java,
                    MCFPPGenericDataTemplateType::class.java,
                    MCFPPGenericObjectDataTemplateType::class.java
                )
            )
                fail(source, "An inherited header parent must be a template")
            val model = (type as MCFPPDataTemplateType).checkpointPrivateState().elements.single() as? DataTemplate
                ?: fail(source, "Inherited parent has no canonical template")
            supported(model, source)
            if (model.isFinal) fail(source, "Cannot extend final template ${model.inheritanceIdentity}")
            val id = model.inheritanceIdentity
            val reserved = records[id]
            if (reserved != null) {
                if (reserved.owner.model !== model) fail(source, "Inherited parent is not the canonical reserved model $id")
            } else actual.addLast(CompletedParent(model, source, active))
            return id
        }
        for (record in completed) {
            active = entries.getValue(record.owner.key)
            graph[record.owner.identity] = InheritanceNode(
                record.owner.identity,
                record.parents.map { parent(it.type, it.source) },
                record.fields.map { field ->
                    val bound = fieldBound(field.bound, field.isConst)
                    PreparedVisibleField(
                        field.name,
                        record.owner.identity,
                        bound,
                        FieldContract(
                            bound.type.typeId,
                            field.nullable,
                            field.isStatic,
                            field.isConst,
                            field.access,
                            false
                        ),
                        field.property,
                        field.declaration,
                        field.source
                    )
                },
                record.owner.source
            )
        }
        val knownFields = setOf(
            top.mcfpp.core.lang.MCInt::class.java, top.mcfpp.core.lang.MCFloat::class.java,
            top.mcfpp.core.lang.bool.ScoreBool::class.java, top.mcfpp.core.lang.nbt.MCString::class.java,
            top.mcfpp.core.lang.MCFPPTypeVar::class.java, top.mcfpp.core.lang.nbt.NBTList::class.java,
            top.mcfpp.core.lang.nbt.NBTDictionary::class.java, top.mcfpp.core.lang.nbt.NBTMap::class.java,
            top.mcfpp.core.lang.obj.DataTemplateObject::class.java,
            top.mcfpp.core.lang.MCAny::class.java, top.mcfpp.core.lang.MCObject::class.java,
            top.mcfpp.core.lang.obj.EnumVar::class.java, top.mcfpp.core.lang.UnionTypeVar::class.java,
            top.mcfpp.core.lang.ImmutableList::class.java, top.mcfpp.core.lang.nbt.NBTBasedData::class.java,
            top.mcfpp.core.lang.nbt.MCByte::class.java, top.mcfpp.core.lang.nbt.MCShort::class.java,
            top.mcfpp.core.lang.nbt.MCLong::class.java, top.mcfpp.core.lang.nbt.MCDouble::class.java,
            top.mcfpp.core.lang.nbt.NBTByteArray::class.java, top.mcfpp.core.lang.nbt.NBTIntArray::class.java,
            top.mcfpp.core.lang.nbt.NBTLongArray::class.java
        )
        while (actual.isNotEmpty()) {
            val item = actual.removeFirst()
            val model = item.model
            val source = item.source
            active = item.entry
            supported(model, source)
            val id = model.inheritanceIdentity
            if (id in graph) {
                if (models[id] !== model) fail(source, "Inherited declaration $id has conflicting canonical models")
                continue
            }
            if (graph.size >= limits.maxNodes) fail(source, "Inherited declaration node budget exceeded")
            models[id] = model
            if (model is DataTemplate &&
                model !== DataTemplate.baseDataTemplate &&
                (!model.hasCompletedDeclaration || model.hasPendingParentTypes)
            )
                fail(source, "Inherited declaration $id requires completed layout facts")
            val parents = model.parent.map { ancestor ->
                supported(ancestor, source)
                actual.addLast(CompletedParent(ancestor, source, active))
                ancestor.inheritanceIdentity
            }
            val readonlyNames = (model as? CompiledGenericDataTemplate)?.originTemplate?.readOnlyParams?.map { it.identifier }.orEmpty()
            val binder = DeclarationBinding(context(active))
            val fields = model.scope.allVars.filter { it.identifier !in readonlyNames }.map { field ->
                if (++nodes > limits.maxNodes) fail(source, "Inherited field node budget exceeded")
                if (field.javaClass !in knownFields) fail(source, "Unsupported completed parent field shape ${field.javaClass.name}")
                val property = model.scope.getProperty(field.identifier)
                val origin = model.scope.fieldOrigins[field.identifier]?.singleOrNull()?.owner
                    ?: field.declaredParentTemplate ?: model
                val declaration = origin
                supported(declaration, source)
                val type = binder.preparedDeclaredType(field.type, source)
                val raw = DeclarationLexicalSnapshot.rawValue(field)
                if (raw != null && binder.preparedDeclaredType(raw.type, source).typeId != type.typeId)
                    fail(source, "Inherited field proof has a different declared type")
                val descriptors = linkedMapOf<TypeId, MCFPPType>()
                raw?.descriptors?.forEach { (id, descriptor) ->
                    val frozen = binder.preparedDeclaredType(descriptor, source)
                    if (frozen.typeId != id) fail(source, "Inherited field descriptor identity does not match its key")
                    descriptors[id] = frozen
                }
                var bound = (raw ?: DeclarationBinding.Bound(type)).copy(
                    type = type,
                    headerReceiver = null,
                    superOwner = null,
                    dependencies = Collections.unmodifiableSet(LinkedHashSet(raw?.dependencies.orEmpty())),
                    descriptors = Collections.unmodifiableMap(LinkedHashMap(descriptors))
                )
                if (bound.constant != null) {
                    val proof = PreparedExpressionFact.fromBound(bound, source, binder).bound
                    // Keep the entire storage descriptor set as well as proof-reachable types:
                    // published facts must also detect drift in a currently unused descriptor.
                    descriptors.putAll(proof.descriptors)
                    bound = proof.copy(descriptors = Collections.unmodifiableMap(LinkedHashMap(descriptors)))
                }
                bound = fieldBound(bound, field.isConst)
                val contract = FieldContract(
                    bound.type.typeId,
                    field.nullable,
                    field.isStatic,
                    field.isConst,
                    field.accessModifier,
                    field.isFinal || property?.isFinal == true
                )
                val kind = property?.let {
                    when {
                        it.accessor != null && it.mutator != null -> PreparedHeaderProperty.GET_SET
                        it.accessor != null -> PreparedHeaderProperty.GET
                        it.mutator != null -> PreparedHeaderProperty.SET
                        else -> PreparedHeaderProperty.DEFAULT
                    }
                }
                PreparedVisibleField(
                    field.identifier,
                    declaration.inheritanceIdentity,
                    bound,
                    contract,
                    kind,
                    null,
                    source,
                    model.scope.fieldOrigins[field.identifier]?.map { it.owner.inheritanceIdentity to it.contract }
                        ?: listOf(declaration.inheritanceIdentity to contract)
                )
            }
            graph[id] = InheritanceNode(id, parents, fields, source, true)
        }
        val ordered = arrayListOf<InheritanceNode>()
        val states = hashMapOf<TypeId, Int>()
        for (root in graph.values) {
            if (states[root.identity] == 2) continue
            val stack = arrayListOf(root to root.parents.iterator())
            states[root.identity] = 1
            while (stack.isNotEmpty()) {
                if (stack.size > limits.maxDepth) fail(root.source, "Inherited header depth budget exceeded")
                val (current, parents) = stack.last()
                if (!parents.hasNext()) {
                    states[current.identity] = 2
                    ordered.add(current)
                    stack.removeAt(stack.lastIndex)
                } else {
                    val id = parents.next()
                    val next = graph[id] ?: fail(current.source, "Inherited header $id has no prepared facts")
                    when (states[id]) {
                        1 -> fail(current.source, "Cyclic inheritance: " + (stack.map { it.first.identity } + id).joinToString(" -> "))
                        2 -> Unit
                        else -> {
                            states[id] = 1
                            stack.add(next to next.parents.iterator())
                        }
                    }
                }
            }
        }
        val ancestors = linkedMapOf<TypeId, Set<TypeId>>()
        val visible = linkedMapOf<TypeId, List<PreparedVisibleField>>()
        for (node in ordered) {
            ancestors[node.identity] = node.parents.flatMap { listOf(it) + ancestors.getValue(it) }.toSet()
            if (node.completedLayout) {
                visible[node.identity] = node.fields
                continue
            }
            val inherited = node.parents.flatMap { visible.getValue(it) }.groupBy { it.name }.toSortedMap()
            val locals = node.fields.associateBy { it.name }
            val result = linkedMapOf<String, PreparedVisibleField>()
            for ((name, paths) in inherited) {
                val merge = InheritedFields.merge(
                    paths.flatMap { field -> field.origins.map { (origin, contract) ->
                        FieldCandidate(origin, ancestors[origin].orEmpty(), contract, field)
                    } },
                    { it.bound.type }
                )
                val labels = merge.origins.joinToString { it.owner.toString() }
                if (merge.conflicts.isNotEmpty()) fail(
                    node.source,
                    "Incompatible inherited field '$name' in ${node.identity} from $labels (${merge.conflicts.joinToString()})"
                )
                val local = locals[name]
                if (local != null) {
                    for (origin in merge.origins) {
                        val differences = buildList {
                            if (origin.contract.isStatic != local.contract.isStatic) add("static")
                            if (origin.contract.isConst != local.contract.isConst) add("var/const")
                            if (local.contract.access > origin.contract.access) add("access")
                            if (origin.contract.isFinal) add("final")
                        }
                        if (differences.isNotEmpty()) fail(
                            local.source,
                            "Incompatible inherited field '$name': ${origin.owner} -> ${node.identity} (${differences.joinToString()})"
                        )
                    }
                    val type = TypeCompositions.intersection(merge.type, local.bound.type)
                    val nullable = merge.nullable && local.contract.nullable
                    if (type.typeId == MCFPPNeverType.typeId && !nullable) fail(
                        local.source, "Incompatible inherited field '$name': required field type is never"
                    )
                    result[name] = PreparedVisibleField(name, local.origin, local.bound.copy(type = type),
                        local.contract.copy(typeId = type.typeId, nullable = nullable), local.property,
                        local.declaration, local.source)
                } else {
                    val selected = merge.effective.firstOrNull { it.value.bound.type.typeId == merge.type.typeId }
                        ?: merge.effective.first()
                    val field = selected.value
                    result[name] = PreparedVisibleField(name, selected.owner, field.bound.copy(type = merge.type),
                        field.contract.copy(typeId = merge.type.typeId, nullable = merge.nullable,
                            access = merge.origins.minOf { it.contract.access },
                            isFinal = merge.origins.any { it.contract.isFinal }),
                        field.property, field.declaration, field.source, merge.origins.map { it.owner to it.contract })
                }
            }
            node.fields.forEach { result.putIfAbsent(it.name, it) }
            visible[node.identity] = headerList(result.toSortedMap().values)
        }
        return completed.map { record ->
            PreparedTemplateHeader(
                record.owner,
                record.parents,
                record.fields,
                record.members,
                record.implicitBaseParent,
                visible.getValue(record.owner.identity)
            )
        }
    }

    /** Iterative postorder preserves source sibling order and puts nested calls before their users. */
    private fun syntax(root: ParseTree): List<ParseTree> {
        val result = arrayListOf<ParseTree>()
        val pending = ArrayDeque<Pair<ParseTree, Boolean>>()
        pending.addLast(root to false)
        while (pending.isNotEmpty()) {
            val (node, visited) = pending.removeLast()
            if (visited) {
                result.add(node)
                continue
            }
            if (++nodes > limits.maxNodes) fail((node as? ParserRuleContext)?.let(::preparationSpan) ?: preparationSpan(root as ParserRuleContext), "Header syntax node budget exceeded")
            pending.addLast(node to true)
            for (index in node.childCount - 1 downTo 0) pending.addLast(node.getChild(index) to false)
        }
        return result
    }

    private fun access(declaration: P.TemplateMemberDeclarationContext): AccessModifier = when {
        declaration.accessModifier()?.PRIVATE() != null -> AccessModifier.PRIVATE
        declaration.accessModifier()?.PROTECTED() != null -> AccessModifier.PROTECTED
        else -> AccessModifier.PUBLIC
    }

    private fun context(entry: Entry, fields: Collection<PreparedFieldHeader> = emptyList()): DeclarationPreparationContext = DeclarationPreparationContext.forHeader(
        entry.lexical,
        entry.owner,
        fields.map { PreparedOwnedHeaderField(entry.owner, it.declaration, it.bound) }
    )

    private fun expression(entry: Entry, fields: Collection<PreparedFieldHeader>, expression: P.ExpressionContext,
                           expected: MCFPPType? = null): DeclarationBinding.Bound {
        val context = context(entry, fields)
        val calls = java.util.IdentityHashMap<P.FunctionCallContext, top.mcfpp.model.function.ParameterMatcher.PreparedCallFacts>()
        for (call in syntax(expression).filterIsInstance<P.FunctionCallContext>()) {
            val binder = DeclarationBinding(context, calls)
            val readonly = call.arguments().readOnlyArgs()?.expressionList()?.expression().orEmpty().map {
                PreparedExpressionFact.fromBound(binder.readonly(it), preparationSpan(it), binder)
            }
            val (namespace, name) = call.namespaceID().text.splitNamespaceID()
            val request = SignaturePreparationRequest(context.lexical.functions(namespace, name), readonly, preparationSpan(call))
            when (val prepared = session.prepareReaderCall(entry.owner, entry.lexical, request)) {
                is HeaderCallPreparationResult.Prepared -> {
                    prepared.facts.declarations.signatures.forEach { domains.add(it.lexical) }
                    calls[call] = prepared.facts
                }
                is HeaderCallPreparationResult.NeedsCompletion -> throw Completion(prepared.requests)
                is HeaderCallPreparationResult.Rejected -> {
                    val first = prepared.diagnostics.first()
                    fail(first.source, first.message, first.code)
                }
            }
        }
        return DeclarationBinding(context, calls).expression(expression, expected)
    }

    private fun fieldType(binder: DeclarationBinding, syntax: P.TemplateTypeContext): Pair<MCFPPType, Boolean> {
        this.syntax(syntax)
        val single = syntax.singleTemplateFieldType()
        if (single != null) return binder.type(single.type()) to (single.QUEST() != null)
        val union = syntax.unionTemplateFieldType()
        return MCFPPUnionType(*union.type().map(binder::type).toTypedArray()) to (union.QUEST() != null)
    }

    private fun readLocal(entry: Entry): PreparedTemplateHeader {
        val owner = entry.owner
        if (owner.prototype.hasPendingParentTypes) fail(owner.source, "Restored parent identities require declaration completion")
        val declarations = owner.prototype.ctx.templateMemberDeclaration()
        val fields = linkedMapOf<String, PreparedFieldHeader>()
        val pending = arrayListOf<Pair<P.TemplateMemberDeclarationContext, List<P.AnnotationContext>>>()
        val memberSources = arrayListOf<Pair<P.TemplateMemberDeclarationContext, List<P.AnnotationContext>>>()
        var annotations = arrayListOf<P.AnnotationContext>()
        for (declaration in declarations) {
            val annotation = declaration.templateMember().annotation()
            if (annotation != null) {
                annotations.add(annotation)
                continue
            }
            val saved = headerList(annotations)
            annotations = arrayListOf()
            if (declaration.templateMember().templateFieldDeclaration() != null) pending.add(declaration to saved)
            else memberSources.add(declaration to saved)
        }
        val names = pending.map { it.first.templateMember().templateFieldDeclaration().fieldName }
        if (names.distinct().size != names.size) fail(owner.source, "Duplicate local field declaration", PreparationFactCode.FORMAL_DEPENDENCY)
        var rounds = 0
        while (pending.isNotEmpty()) {
            if (++rounds > limits.maxRounds) fail(preparationSpan(pending.first().first), "Field inference round budget exceeded")
            var progressed = false
            var blocked: PreparationFactFailure? = null
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val (declaration, savedAnnotations) = iterator.next()
                val field = declaration.templateMember().templateFieldDeclaration()
                val source = preparationSpan(field)
                try {
                    val binder = DeclarationBinding(context(entry, fields.values))
                    val declared = field.templateType()?.let { fieldType(binder, it) }
                    val inferred = if (declared == null || field.CONST() != null)
                        field.expression()?.let { expression(entry, fields.values, it, declared?.first) } else null
                    val bound = if (declared != null) {
                        if (inferred != null && TypeRelations.resolveImplicitConversion(inferred.type, declared.first) == null)
                            fail(source, "Initializer does not adapt to its declared field type", PreparationFactCode.NON_CLOSED_VALUE)
                        if (inferred == null) DeclarationBinding.Bound(declared.first)
                        else if ((declared.first == MCFPPBaseType.Any || declared.first == MCFPPBaseType.Object) && inferred.constant != null)
                            inferred.copy(type = declared.first, constant = CompilerValue.Typed(declared.first.typeId, inferred.constant))
                        else binder.constrain(inferred, declared.first)
                    } else inferred ?: fail(source, "Field has neither a declared type nor an initializer", PreparationFactCode.UNKNOWN_NAME)
                    val frozenType = binder.preparedDeclaredType(bound.type, source)
                    var frozen = bound.copy(
                        type = frozenType,
                        headerReceiver = null,
                        superOwner = null,
                        constant = bound.constant.takeIf { field.CONST() != null },
                        dependencies = Collections.unmodifiableSet(LinkedHashSet(bound.dependencies)),
                        descriptors = Collections.unmodifiableMap(bound.descriptors.mapValues { (_, type) -> binder.preparedDeclaredType(type, source) })
                    )
                    if (frozen.constant != null) frozen = PreparedExpressionFact.fromBound(frozen, source, binder).bound
                    val accessor = field.accessor()
                    if (declared?.second == true && (accessor?.getter() != null || accessor?.setter() != null))
                        fail(source, "Field '${field.fieldName}' with a getter or setter cannot be optional")
                    val property = when {
                        accessor?.getter() != null && accessor.setter() != null -> PreparedHeaderProperty.GET_SET
                        accessor?.getter() != null -> PreparedHeaderProperty.GET
                        accessor?.setter() != null -> PreparedHeaderProperty.SET
                        else -> PreparedHeaderProperty.DEFAULT
                    }
                    fields[field.fieldName] = PreparedFieldHeader(
                        field, frozen, declared?.second == true,
                        field.CONST() != null, owner.prototype is GenericObjectDataTemplate,
                        access(declaration), property, savedAnnotations, source
                    )
                    iterator.remove()
                    progressed = true
                } catch (failure: PreparationFactFailure) {
                    if (failure.code != PreparationFactCode.UNPREPARED_TYPE) throw failure
                    blocked = failure
                }
            }
            if (!progressed) {
                val failure = checkNotNull(blocked)
                fail(failure.source, "Field inference made no progress (${pending.joinToString { it.first.templateMember().templateFieldDeclaration().fieldName }}): ${failure.message}")
            }
        }
        val binder = DeclarationBinding(context(entry, fields.values))
        val parentSyntax = generateSequence(owner.prototype.ctx.parent) { it.parent }.firstNotNullOfOrNull {
            when (it) {
                is P.TemplateDeclarationContext -> it.compoundDeclaration()
                is P.ObjectTemplateDeclarationContext -> it.compoundDeclaration()
                else -> null
            }
        }?.extendName().orEmpty()
        val parents = if (parentSyntax.isNotEmpty()) parentSyntax.map { parent ->
            syntax(parent)
            PreparedParentHeader(parent, binder.preparedDeclaredType(UnresolvedType(parent.text), preparationSpan(parent)), preparationSpan(parent))
        } else owner.prototype.parentID.map { spelling ->
            PreparedParentHeader(owner.prototype.ctx, binder.preparedDeclaredType(UnresolvedType(spelling), owner.source), owner.source)
        }
        val members = memberSources.map { (declaration, saved) -> member(entry, declaration, saved) }
        val ordered = names.map(fields::getValue)
        return PreparedTemplateHeader(owner, parents, ordered, members, parents.isEmpty())
    }

    private fun member(
        entry: Entry,
        declaration: P.TemplateMemberDeclarationContext,
        annotations: List<P.AnnotationContext>
    ): PreparedCallableHeader {
        val member = declaration.templateMember()
        val function = member.templateFunctionDeclaration()
        val constructor = member.templateConstructorDeclaration()
        val factory = member.templateFactoryDeclaration()
        val operation = member.operationOverrideDeclaration()
        val nativeOperation = member.nativeOperationOverrideDeclaration()
        val part = function?.functionDeclarationPart()
        val params = part?.functionParams() ?: operation?.functionParams() ?: nativeOperation?.functionParams()
        val readonly = params?.readOnlyParams()?.readOnlyParameterList()?.readOnlyParameter().orEmpty()
        val normal = (params?.normalParams() ?: factory?.normalParams() ?: constructor?.normalParams())
            ?.parameterList()?.parameter().orEmpty()
        val names = (
            readonly.map { parameter -> parameter.Identifier().canonicalName } +
                normal.map { parameter -> parameter.Identifier().canonicalName }
            )
        if (names.distinct().size != names.size) fail(preparationSpan(declaration), "Duplicate member formal name", PreparationFactCode.FORMAL_DEPENDENCY)
        val ownNames = names.take(readonly.size).toSet()
        val normalNames = names.drop(readonly.size).toSet()
        // Keep the already frozen original environment. A member's own unbound formals
        // remain syntax patterns; recapturing its file here would admit later import changes.
        val binder = DeclarationBinding(context(entry))
        fun dependencies(root: ParserRuleContext): Set<String> {
            val references = linkedSetOf<String>()
            for (node in syntax(root)) {
                if (factory != null && node is P.PrimaryContext && (node.THIS() != null || node.SUPER() != null))
                    fail(preparationSpan(node), "Factory signatures have no implicit this or super", PreparationFactCode.FORMAL_DEPENDENCY)
                when (node) {
                    is P.TypeBodyContext -> {
                        val name = node.className()?.takeIf { it.namespacePath() == null }?.classWithoutNamespace()?.canonicalName
                            ?: node.Identifier()?.canonicalName
                        if (name != null) references.add(name)
                    }
                    is P.VarWithSuffixContext -> node.Identifier()?.canonicalName?.let(references::add)
                }
            }
            if (references.any { it in normalNames }) fail(
                preparationSpan(root),
                "Member type/default depends on an unavailable runtime formal",
                PreparationFactCode.FORMAL_DEPENDENCY
            )
            return references.intersect(ownNames)
        }
        fun type(syntax: P.TypeContext): PreparedHeaderType {
            val pending = dependencies(syntax)
            return if (pending.isEmpty()) PreparedHeaderType(syntax, binder.type(syntax))
            else PreparedHeaderType(syntax, null, pending)
        }
        fun formal(parameter: ParserRuleContext, name: String, declaredType: P.TypeContext?,
                   default: org.antlr.v4.runtime.ParserRuleContext?, isReadonly: Boolean): PreparedHeaderParameter {
            val target = declaredType?.let(::type) ?: PreparedHeaderType(null, MCFPPConcreteType.Type)
            val pending = default?.let(::dependencies).orEmpty()
            val fact = if (default != null && pending.isEmpty()) {
                val bound = binder.readonly(default, target.type)
                if (target.type != null && TypeRelations.resolveImplicitConversion(bound.type, target.type) == null)
                    fail(preparationSpan(default), "Member default does not adapt to its declared type", PreparationFactCode.NON_CLOSED_VALUE)
                val converted = when (target.type) {
                    null -> bound
                    MCFPPBaseType.Any, MCFPPBaseType.Object -> bound.copy(
                        type = target.type,
                        constant = CompilerValue.Typed(target.type.typeId, checkNotNull(bound.constant))
                    )
                    else -> binder.constrain(bound, target.type)
                }
                PreparedExpressionFact.fromBound(converted, preparationSpan(default), binder)
            } else null
            return PreparedHeaderParameter(
                parameter, name, isReadonly,
                target, default, fact?.value, fact?.bound?.descriptors.orEmpty(), pending, preparationSpan(parameter)
            )
        }
        val returnSyntax = part?.functionReturnType() ?: operation?.functionReturnType() ?: nativeOperation?.functionReturnType()
        val result = if (factory != null) PreparedHeaderType(null, entry.owner.type)
            else if (part?.typePredicate() != null) PreparedHeaderType(null, MCFPPBaseType.Bool)
            else returnSyntax?.type()?.let(::type) ?: PreparedHeaderType(null, MCFPPPrivateType.Void)
        val kind = when {
            function != null -> PreparedHeaderMemberKind.FUNCTION
            factory != null -> PreparedHeaderMemberKind.FACTORY
            constructor != null -> PreparedHeaderMemberKind.CONSTRUCTOR
            nativeOperation != null -> PreparedHeaderMemberKind.NATIVE_OPERATOR
            operation != null -> PreparedHeaderMemberKind.OPERATOR
            else -> fail(preparationSpan(declaration), "Unsupported header member", PreparationFactCode.UNSUPPORTED_EXPRESSION)
        }
        val name = part?.Identifier()?.canonicalName ?: operation?.supportOperator()?.text ?: nativeOperation?.supportOperator()?.text
            ?: if (factory != null) "new" else "<constructor>"
        return PreparedCallableHeader(
            declaration, name, kind, access(declaration), function?.ABSTRACT() != null,
            function?.OVERRIDE() != null, factory != null || entry.owner.prototype is GenericObjectDataTemplate,
            readonly.map { formal(it, it.Identifier().canonicalName, it.type(), it.expression(), true) },
            normal.map { formal(it, it.Identifier().canonicalName, it.type(), it.expression(), false) }, result,
            annotations, preparationSpan(declaration)
        )
    }
}
