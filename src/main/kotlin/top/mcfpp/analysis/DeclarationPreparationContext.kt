package top.mcfpp.analysis

import top.mcfpp.antlr.fieldName

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.ObjectDataTemplate
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as Parser

/** Input identities are the original owned AST declarations, never synthesized compiler members. */
internal class PreparedOwnedHeaderField(
    val owner: PreparedTemplateReservation,
    val declaration: Parser.TemplateFieldDeclarationContext,
    bound: DeclarationBinding.Bound
) {
    val name: String = declaration.fieldName
    val bound = bound.copy(
        dependencies = Collections.unmodifiableSet(LinkedHashSet(bound.dependencies)),
        descriptors = Collections.unmodifiableMap(LinkedHashMap(bound.descriptors))
    )
}

/** All formal names shadow free declarations, even before their values become available. */
internal class DeclarationPreparationContext private constructor(
    val lexical: DeclarationLexicalSnapshot,
    val readonlyIndex: Int = lexical.formals.count { it.readonly },
    predecessors: Map<String, DeclarationBinding.Bound> = emptyMap(),
    typeBindings: Map<String, MCFPPType> = emptyMap(),
    private val headers: SignaturePreparationSession?,
    private val reader: HeaderReadAccess?
) {
    constructor(
        lexical: DeclarationLexicalSnapshot,
        readonlyIndex: Int = lexical.formals.count { it.readonly },
        predecessors: Map<String, DeclarationBinding.Bound> = emptyMap(),
        typeBindings: Map<String, MCFPPType> = emptyMap(),
        headers: SignaturePreparationSession? = lexical.headerSession
    ) :
        this(lexical, readonlyIndex, predecessors, typeBindings, headers, null)

    private class HeaderReadAccess(
        val session: SignaturePreparationSession,
        val owner: PreparedTemplateReservation,
        val lexical: DeclarationLexicalSnapshot,
        val fields: Map<String, PreparedOwnedHeaderField>,
        val fieldNames: Set<String>,
        val allowReceiver: Boolean = true
    )

    private val admitted = Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())

    internal fun requireCurrentReader(site: ParserRuleContext) {
        val access = reader ?: return
        access.session.requireHeaderReader(access.owner, preparationSpan(site))
        if (access.lexical.template(access.owner.prototype, site) == null)
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Header prototype is outside its original declaration domain"
            )
        if (access.owner.type.checkpointPrivateState().elements.single() !== access.owner.model)
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Header receiver no longer refers to its canonical shell"
            )
    }

    /** Local signature facts carry the exact capability under which RESERVED types were admitted. */
    internal fun requirePreparedSignature(signature: PreparedCompilerSignature, site: ParserRuleContext) {
        val required = signature.headerReader ?: return
        requireCurrentReader(site)
        val access = reader
        if (access == null || access.owner !== required.owner || access.session !== required.lexical.headerSession)
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Prepared header call belongs to a foreign or unavailable reader"
            )
        access.session.requireHeaderReader(required.owner, preparationSpan(site))
        if (required.lexical.template(required.owner.prototype, site) == null)
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Prepared header call no longer has its original declaration domain"
            )
    }

    internal fun receiver(site: ParserRuleContext): DeclarationBinding.Bound {
        requireCurrentReader(site)
        val access = reader ?: throw PreparationFactFailure(
            PreparationFactCode.UNSUPPORTED_EXPRESSION,
            preparationSpan(site),
            "Receiver requires prepared declaration facts"
        )
        if (!access.allowReceiver) throw PreparationFactFailure(
            PreparationFactCode.UNSUPPORTED_EXPRESSION,
            preparationSpan(site),
            "A called declaration cannot borrow the header receiver"
        )
        return DeclarationBinding.Bound(access.owner.type, headerReceiver = access.owner)
    }

    internal fun ownedMember(
        receiver: DeclarationBinding.Bound,
        name: String,
        site: ParserRuleContext
    ): DeclarationBinding.Bound {
        requireCurrentReader(site)
        val access = reader
        if (access == null || receiver.headerReceiver !== access.owner)
            throw PreparationFactFailure(
                PreparationFactCode.UNSUPPORTED_EXPRESSION,
                preparationSpan(site),
                "Member access requires the current owned header receiver"
            )
        return ownedField(access, name, site)
            ?: throw PreparationFactFailure(PreparationFactCode.UNKNOWN_NAME, preparationSpan(site), "Unknown owned field '$name'")
    }

    private fun ownedField(access: HeaderReadAccess, name: String, site: ParserRuleContext): DeclarationBinding.Bound? {
        access.fields[name]?.let {
            return exportFact(it.bound, site)
        }
        if (name in access.fieldNames)
            throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Owned field '$name' requires prepared header facts"
            )
        return null
    }

    /** Reuse the shape-checked copier; canonical template shells remain identity leaves. */
    internal fun exportType(type: MCFPPType, site: ParserRuleContext, source: SourceSpan? = null): MCFPPType = DeclarationBinding(this).preparedDeclaredType(preparedType(type, site, source), source ?: preparationSpan(site))

    private fun exportFact(fact: DeclarationBinding.Bound, site: ParserRuleContext): DeclarationBinding.Bound = fact.copy(
        type = exportType(fact.type, site),
        dependencies = Collections.unmodifiableSet(LinkedHashSet(fact.dependencies)),
        descriptors = Collections.unmodifiableMap(fact.descriptors.mapValues { (_, type) -> exportType(type, site) })
    )

    /** Nested formal declarations retain shell admission, but never inherit the caller's fields. */
    private fun formalContext(
        declaration: DeclarationLexicalSnapshot,
        index: Int,
        previous: Map<String, DeclarationBinding.Bound>,
        bindings: Map<String, MCFPPType>
    ): DeclarationPreparationContext = DeclarationPreparationContext(
        declaration,
        index,
        previous,
        bindings,
        headers,
        reader?.let { HeaderReadAccess(it.session, it.owner, it.lexical, emptyMap(), emptySet(), false) }
    )

    /** Existing wrappers are inspected through the raw private slot, never the resolving getter. */
    private fun admitWrapper(type: MCFPPDataTemplateType, site: ParserRuleContext, source: SourceSpan?): Boolean {
        val origin = source ?: preparationSpan(site)
        val target = type.checkpointPrivateState().elements.single()
        if (target.javaClass == DataTemplate::class.java || target.javaClass == ObjectDataTemplate::class.java) {
            if (lexical.template(target, site) == null) return false
            if (!target.hasCompletedDeclaration) throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                origin,
                "Template wrapper requires declaration completion",
                CompletionTarget.Declaration.of(target)
            )
            admitted.add(type)
            return true
        }
        if (target.javaClass != top.mcfpp.model.compound.CompiledGenericDataTemplate::class.java &&
            target.javaClass != top.mcfpp.model.compound.CompiledGenericObjectDataTemplate::class.java
        ) return false
        val compiled = target as top.mcfpp.model.compound.CompiledGenericDataTemplate
        if (type.javaClass != MCFPPGenericDataTemplateType::class.java &&
            type.javaClass != MCFPPGenericObjectDataTemplateType::class.java
        ) return false
        if (type.typeId != compiled.inheritanceIdentity) return false
        val frozen = lexical.template(compiled.originTemplate, site) ?: return false
        val session = headers ?: return false
        val identity = compiled.inheritanceIdentity as? TypeId.Specialized ?: return false
        val key = SpecializationKey(
            compiled.originTemplate.declarationId,
            identity.arguments.map { SpecializationArgument.Constant(it) },
            session.generationOptions
        )
        if (compiled.originTemplate.compiledTemplates[key] !== compiled &&
            compiled.originTemplate.materializedTemplate(key) !== compiled
        ) return false
        val descriptors = listOf(
            MCFPPBaseType.Int,
            MCFPPBaseType.Float,
            MCFPPBaseType.Bool,
            MCFPPBaseType.String,
            MCFPPBaseType.Any,
            MCFPPBaseType.Object,
            MCFPPConcreteType.Type,
            MCFPPPrivateType.Null
        ).associateBy { it.typeId } + typeBindings.values.mapNotNull { candidate ->
            if (candidate.javaClass in leafClasses) candidate.typeId to candidate else null
        }
        if (key.arguments.size != frozen.readonly.size) return false
        val binder = DeclarationBinding(this)
        val declaration = frozen.declaration ?: return false
        val previous = linkedMapOf<String, DeclarationBinding.Bound>()
        val bindings = linkedMapOf<String, MCFPPType>()
        // This final compiler scope's allVars getter only copies its raw map. Do not use args,
        // getVar, Var.type, or restore an adapter to recover a canonical readonly descriptor.
        val slots = if (compiled.scope.javaClass == top.mcfpp.model.scope.CompoundDataScope::class.java)
            compiled.scope.allVars.associateBy { it.identifier } else emptyMap()
        val facts = key.arguments.mapIndexed { index, argument ->
            val proof = (argument as? SpecializationArgument.Constant)?.value as? CompilerValue.Typed ?: return false
            val formalBinder = DeclarationBinding(formalContext(declaration, index, previous, bindings))
            val sourceType = formalBinder.preparedDeclaredType(frozen.readonly[index].type, origin)
            if (proof.type != sourceType.typeId) return false
            val stored = slots[frozen.readonly[index].name]?.let { DeclarationLexicalSnapshot.rawValue(it) }
            if (stored != null && stored.constant != proof) return false
            PreparedExpressionFact.fromBound(
                DeclarationBinding.Bound(
                    sourceType,
                    proof,
                    descriptors = descriptors + stored?.descriptors.orEmpty() + (sourceType.typeId to sourceType)
                ),
                origin,
                binder
            ).also { fact ->
                previous[frozen.readonly[index].name] = fact.bound
                val value = (fact.value as CompilerValue.Typed).payload
                if (value is CompilerValue.TypeValue) bindings[frozen.readonly[index].name] = fact.bound.descriptors[value.id]
                    ?: throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, preparationSpan(site), "Readonly type has no prepared descriptor")
            }
        }
        val header = if (reader == null) session.stageHeader(compiled.originTemplate, facts, origin)
        else session.stageReaderHeader(reader.owner, compiled.originTemplate, facts, origin)
        requireComplete(header, site)
        admitted.add(type)
        return true
    }

    private fun requireComplete(header: PreparedTemplateReservation, site: ParserRuleContext) {
        if (reader != null) {
            requireCurrentReader(site)
            if (reader.session.ownsReaderHeaderType(reader.owner, header.type, preparationSpan(site))) return
        }
        if (header.phase != HeaderPhase.COMPLETE) throw PreparationFactFailure(
            PreparationFactCode.UNPREPARED_TYPE,
            preparationSpan(site),
            "Template header requires controlled declaration completion",
            CompletionTarget.Header(header)
        )
    }
    private val predecessors = Collections.unmodifiableMap(
        predecessors.mapValues { (_, fact) ->
            fact.copy(
                dependencies = Collections.unmodifiableSet(LinkedHashSet(fact.dependencies)),
                descriptors = Collections.unmodifiableMap(LinkedHashMap(fact.descriptors))
            )
        }
    )
    private val typeBindings = Collections.unmodifiableMap(LinkedHashMap(typeBindings))
    init {
        val readonly = lexical.formals.filter { it.readonly }
        require(lexical.formals.map { it.name }.distinct().size == lexical.formals.size) { "Duplicate declaration formal name" }
        require(readonlyIndex in 0..readonly.size)
        require(predecessors.keys.all { name -> readonly.take(readonlyIndex).any { it.name == name } })
        require(predecessors.values.all { it.constant != null }) { "Readonly predecessors need closed compiler proofs" }
    }

    fun variable(name: String, site: ParserRuleContext): DeclarationBinding.Bound {
        requireCurrentReader(site)
        val formal = lexical.formals.firstOrNull { it.name == name }
        if (formal != null) {
            predecessors[name]?.let {
                preparedFact(it, site)
                return exportFact(it.copy(dependencies = it.dependencies + name), site)
            }
            throw PreparationFactFailure(
                PreparationFactCode.FORMAL_DEPENDENCY,
                preparationSpan(site),
                "Readonly default cannot depend on unavailable formal '$name' (self, forward, cycle or runtime parameter)"
            )
        }
        reader?.let { ownedField(it, name, site)?.let { field -> return field } }
        lexical.value(name, site)?.let {
            preparedFact(it, site)
            return exportFact(it, site)
        }
        val type = (typeBindings[name] ?: lexical.type(null, name, site))?.let { exportType(it, site) }
        if (type != null) return DeclarationBinding.Bound(
            MCFPPConcreteType.Type,
            CompilerValue.Typed(MCFPPConcreteType.Type.typeId, CompilerValue.TypeValue(type.typeId)),
            descriptors = mapOf(type.typeId to type)
        )
        throw PreparationFactFailure(PreparationFactCode.UNKNOWN_NAME, preparationSpan(site), "Unknown declaration name '$name'")
    }

    private fun preparedFact(fact: DeclarationBinding.Bound, site: ParserRuleContext) {
        preparedType(fact.type, site)
        fun value(proof: CompilerValue) {
            when (proof) {
                is CompilerValue.TypeValue -> preparedType(
                    fact.descriptors[proof.id]
                        ?: throw PreparationFactFailure(
                            PreparationFactCode.UNPREPARED_TYPE,
                            preparationSpan(site),
                            "Type constant requires prepared descriptor facts"
                        ),
                    site
                )
                is CompilerValue.Typed -> value(proof.payload)
                is CompilerValue.Sequence -> proof.elements.forEach(::value)
                is CompilerValue.Record -> proof.fields.values.forEach(::value)
                else -> Unit
            }
        }
        fact.constant?.let(::value)
    }

    /** Check shapes before reading any open identity/name/template property. */
    fun preparedType(type: MCFPPType, site: ParserRuleContext, source: SourceSpan? = null): MCFPPType {
        requireCurrentReader(site)
        val active = Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
        val done = Collections.newSetFromMap(java.util.IdentityHashMap<MCFPPType, Boolean>())
        fun reject(): Nothing = throw PreparationFactFailure(
            PreparationFactCode.UNPREPARED_TYPE,
            preparationSpan(site),
            "Type requires prepared header facts"
        )
        fun visit(value: MCFPPType) {
            if (done.contains(value)) return
            if (!active.add(value)) reject() // These legacy identity getters cannot represent a recursive container.
            when (value.javaClass) {
                MCFPPObjectType::class.java -> (value as MCFPPObjectType).fields.forEach { visit(it.type) }
                MCFPPLiteralType::class.java -> visit((value as MCFPPLiteralType).primitive)
                MCFPPIntersectionType::class.java -> (value as MCFPPIntersectionType).components.forEach(::visit)
                MCFPPNeverType::class.java -> Unit
                MCFPPDataTemplateType::class.java, MCFPPObjectDataTemplateType::class.java,
                MCFPPGenericDataTemplateType::class.java, MCFPPGenericObjectDataTemplateType::class.java ->
                    if (value !in admitted &&
                        !(
                            reader != null &&
                                reader.session.ownsReaderHeaderType(
                                    reader.owner,
                                    value,
                                    source ?: preparationSpan(site)
                                )
                            ) &&
                        !admitWrapper(value as MCFPPDataTemplateType, site, source)
                    ) reject()
                MCFPPListType::class.java, MCFPPImmutableListType::class.java,
                MCFPPCompoundType::class.java, MCFPPDictType::class.java, MCFPPMapType::class.java ->
                    (value as MCFPPTypeWithGeneric).generic.forEach(::visit)
                MCFPPUnionType::class.java -> (value as MCFPPUnionType).types.forEach(::visit)
                MCFPPFunctionType::class.java -> (value as MCFPPFunctionType).generic.forEach(::visit)
                MCFPPNBTViewType::class.java, MCFPPNBTRefType::class.java -> visit((value as MCFPPReferenceType).valueType)
                in leafClasses -> Unit
                else -> reject()
            }
            active.remove(value)
            done.add(value)
        }
        visit(type)
        return type
    }

    fun syntax(source: SourceSpan? = null): TypeSyntaxContext = object : TypeSyntaxContext() {
        private fun origin(site: ParserRuleContext): SourceSpan = source ?: preparationSpan(site)
        override fun invalid(site: ParserRuleContext, message: String): MCFPPType? = throw PreparationFactFailure(PreparationFactCode.UNKNOWN_NAME, preparationSpan(site), message)
        override fun known(body: Parser.TypeBodyContext): MCFPPType? = typeBindings[body.text]?.let { finishNamed(it, body) }
        override fun named(namespace: String?, identifier: String, site: Parser.TypeBodyContext): MCFPPType? {
            requireCurrentReader(site)
            // All formal names shadow free templates, even before a readonly binding is available.
            if (namespace == null && lexical.formals.any { it.name == identifier }) {
                typeBindings[identifier]?.let { return exportType(it, site) }
                throw PreparationFactFailure(
                    PreparationFactCode.FORMAL_DEPENDENCY,
                    preparationSpan(site),
                    "Type depends on unavailable formal '$identifier'"
                )
            }
            val head = lexical.template(namespace, identifier, site)
            if (head != null) {
                val prototype = head.model
                if (prototype is GenericDataTemplate)
                    return specialize(prototype, site.readOnlyArgs()?.expressionList()?.expression().orEmpty(), site)
                if (site.readOnlyArgs() != null) return invalid(site, "Ordinary template '$identifier' does not accept readonly arguments")
                if (!prototype.hasCompletedDeclaration) throw PreparationFactFailure(
                    PreparationFactCode.UNPREPARED_TYPE,
                    preparationSpan(site),
                    "Template '$identifier' requires declaration completion",
                    CompletionTarget.Declaration.of(prototype)
                )
                return (
                    if (prototype is ObjectDataTemplate) MCFPPObjectDataTemplateType(prototype, arrayListOf())
                    else MCFPPDataTemplateType(prototype, arrayListOf())
                    ).also { admitted.add(it) }
            }
            return lexical.type(namespace, identifier, site)
                ?: enumMember(site) { name ->
                    if (namespace == null && lexical.formals.any { it.name == name }) typeBindings[name]
                    else lexical.type(namespace, name, site)
                } ?: invalid(site, "Unknown declaration type '$identifier'")
        }
        override fun specialize(
            head: GenericDataTemplate,
            arguments: List<Parser.ExpressionContext>,
            site: Parser.TypeBodyContext
        ): MCFPPType {
            val frozen = lexical.template(null, head.identifier, site)
                ?.takeIf { it.model === head } ?: lexical.template(head.namespace, head.identifier, site)
                ?.takeIf { it.model === head }
                ?: throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, preparationSpan(site), "Template is outside the frozen declaration domain")
            val session = headers ?: throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Template application requires a signature preparation session"
            )
            if (arguments.size > frozen.readonly.size || frozen.readonly.drop(arguments.size).any { it.defaultSyntax == null })
                throw PreparationFactFailure(
                PreparationFactCode.FORMAL_DEPENDENCY,
                preparationSpan(site),
                "Template readonly argument count does not match '${frozen.name}'"
            )
            if (frozen.readonly.map { it.name }.distinct().size != frozen.readonly.size)
                throw PreparationFactFailure(PreparationFactCode.FORMAL_DEPENDENCY, preparationSpan(site), "Duplicate template readonly formal name")
            val actual = DeclarationBinding(this@DeclarationPreparationContext)
            val declaration = frozen.declaration ?: throw PreparationFactFailure(
                PreparationFactCode.UNPREPARED_TYPE,
                preparationSpan(site),
                "Prototype has no frozen declaration environment"
            )
            val previous = linkedMapOf<String, DeclarationBinding.Bound>()
            val bindings = linkedMapOf<String, MCFPPType>()
            val facts = frozen.readonly.mapIndexed { index, formal ->
                val binder = DeclarationBinding(formalContext(declaration, index, previous, bindings))
                val supplied = arguments.getOrNull(index)
                val argument = supplied ?: checkNotNull(formal.defaultSyntax)
                val argumentBinder = if (supplied == null) binder else actual
                val target = binder.preparedDeclaredType(formal.type, origin(argument))
                val raw = argumentBinder.readonly(argument, target)
                if (TypeRelations.resolveImplicitConversion(raw.type, target) == null)
                    throw PreparationFactFailure(PreparationFactCode.NON_CLOSED_VALUE, preparationSpan(argument), "Readonly template argument does not adapt to its formal type")
                val converted = if (target == MCFPPBaseType.Any || target == MCFPPBaseType.Object)
                    raw.copy(type = target, constant = CompilerValue.Typed(target.typeId, checkNotNull(raw.constant)))
                else argumentBinder.constrain(raw, target)
                val fact = PreparedExpressionFact.fromBound(converted, origin(argument), argumentBinder)
                previous[formal.name] = fact.bound
                val value = (fact.value as CompilerValue.Typed).payload
                if (value is CompilerValue.TypeValue) bindings[formal.name] = fact.bound.descriptors[value.id]
                    ?: throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, preparationSpan(argument), "Readonly type has no prepared descriptor")
                fact
            }
            val header = if (reader == null) session.stageHeader(head, facts, origin(site))
            else session.stageReaderHeader(reader.owner, head, facts, origin(site))
            requireComplete(header, site)
            return header.type.also { admitted.add(it) }
        }
        override fun finishNamed(type: MCFPPType, site: Parser.TypeBodyContext): MCFPPType? {
            if (site.readOnlyArgs() != null &&
                type !in admitted &&
                !(reader != null && reader.session.ownsReaderHeaderType(reader.owner, type, origin(site)))
            )
                throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, preparationSpan(site), "Type requires prepared header facts")
            return exportType(type, site, source)
        }
        override fun intersect(types: List<MCFPPType>, site: Parser.UnionTemplateTypeContext): MCFPPType {
            types.forEach { preparedType(it, site, source) }
            return TypeCompositions.intersection(types)
        }
    }

    companion object {
        /** The capability admits shells, while every name and formal still belongs to the callee. */
        internal fun forHeaderDeclaration(
            lexical: DeclarationLexicalSnapshot,
            owner: PreparedTemplateReservation,
            ownerLexical: DeclarationLexicalSnapshot,
            readonlyIndex: Int = 0,
            predecessors: Map<String, DeclarationBinding.Bound> = emptyMap(),
            typeBindings: Map<String, MCFPPType> = emptyMap(),
            source: SourceSpan = owner.source
        ): DeclarationPreparationContext {
            fun reject(message: String): Nothing = throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, source, message)
            val session = ownerLexical.headerSession ?: reject("Header call requires its preparation session")
            session.requireHeaderReader(owner, source)
            if (lexical.headerSession !== session) reject("Called declaration belongs to a different preparation session")
            val head = ownerLexical.template(owner.prototype, owner.prototype.ctx)
                ?: reject("Header owner is outside its frozen declaration domain")
            val declaration = head.declaration ?: reject("Header owner has no original declaration environment")
            if (lexical.formals.map { it.name }.distinct().size != lexical.formals.size)
                throw PreparationFactFailure(PreparationFactCode.FORMAL_DEPENDENCY, source, "Duplicate declaration formal name")
            val readonly = lexical.formals.filter { it.readonly }
            if (readonlyIndex !in 0..readonly.size ||
                predecessors.keys.any { name ->
                    readonly.take(readonlyIndex).none { it.name == name }
                } ||
                predecessors.values.any { it.constant == null }
            )
                throw PreparationFactFailure(PreparationFactCode.FORMAL_DEPENDENCY, source, "Invalid called declaration formal progress")
            return DeclarationPreparationContext(
                lexical,
                readonlyIndex,
                predecessors,
                typeBindings,
                session,
                HeaderReadAccess(session, owner, declaration, emptyMap(), emptySet(), false)
            )
        }

        /** Only session-owned shells grant this capability; the original declaration supplies lookup. */
        internal fun forHeader(
            lexical: DeclarationLexicalSnapshot,
            owner: PreparedTemplateReservation,
            ownedFields: List<PreparedOwnedHeaderField> = emptyList(),
            source: SourceSpan = owner.source
        ): DeclarationPreparationContext {
            fun reject(message: String): Nothing = throw PreparationFactFailure(PreparationFactCode.UNPREPARED_TYPE, source, message)
            val session = lexical.headerSession ?: reject("Header reader requires its preparation session")
            session.requireHeaderReader(owner, source)
            val head = lexical.template(owner.prototype, owner.prototype.ctx)
                ?: reject("Header prototype is outside the frozen declaration domain")
            val declaration = head.declaration ?: reject("Header prototype has no original declaration environment")
            if (owner.readonlyFacts.size != head.readonly.size) reject("Header readonly formals have changed")
            if (head.readonly.map { it.name }.distinct().size != head.readonly.size) reject("Duplicate header readonly formal name")
            val declarations = owner.prototype.ctx.templateMemberDeclaration().mapNotNull { it.templateMember().templateFieldDeclaration() }
            val names = Collections.unmodifiableSet(declarations.mapTo(linkedSetOf()) { it.fieldName })
            val access = HeaderReadAccess(session, owner, declaration, emptyMap(), names)
            val previous = linkedMapOf<String, DeclarationBinding.Bound>()
            val bindings = linkedMapOf<String, MCFPPType>()
            for ((index, formal) in head.readonly.withIndex()) {
                val binder = DeclarationBinding(DeclarationPreparationContext(declaration, index, previous, bindings, session, access))
                val target = binder.preparedDeclaredType(formal.type, source)
                val fact = PreparedExpressionFact.fromBound(owner.readonlyFacts[index].bound, source, binder)
                if (fact.type.typeId != target.typeId) reject("Header readonly fact differs from its converted formal type")
                previous[formal.name] = fact.bound
                val value = (fact.value as CompilerValue.Typed).payload
                if (value is CompilerValue.TypeValue) bindings[formal.name] = fact.bound.descriptors[value.id]
                    ?: reject("Header readonly type lacks its canonical descriptor")
            }
            val base = DeclarationPreparationContext(declaration, head.readonly.size, previous, bindings, session, access)
            base.requireCurrentReader(owner.prototype.ctx)
            val binder = DeclarationBinding(base)
            val fields = linkedMapOf<String, PreparedOwnedHeaderField>()
            for (field in ownedFields) {
                if (field.owner !== owner || declarations.none { it === field.declaration })
                    reject("Field fact is not an original declaration of this header")
                if (fields.containsKey(field.name)) reject("Duplicate owned header field '${field.name}'")
                val origin = preparationSpan(field.declaration)
                val type = binder.preparedDeclaredType(field.bound.type, origin)
                val descriptors = field.bound.descriptors.mapValues { (_, descriptor) -> binder.preparedDeclaredType(descriptor, origin) }
                if (descriptors.any { (key, descriptor) -> key != descriptor.typeId }) reject("Field descriptor identity changed")
                val value = field.bound.copy(
                    type = type,
                    descriptors = descriptors,
                    superOwner = null,
                    headerReceiver = null,
                    constant = field.bound.constant.takeIf { field.declaration.CONST() != null }
                )
                val frozen = if (value.constant == null) value else PreparedExpressionFact.fromBound(value, origin, binder).bound
                fields[field.name] = PreparedOwnedHeaderField(owner, field.declaration, frozen)
            }
            return DeclarationPreparationContext(
                declaration,
                head.readonly.size,
                previous,
                bindings,
                session,
                HeaderReadAccess(session, owner, declaration, Collections.unmodifiableMap(fields), names)
            )
        }

        internal val leafClasses: Set<Class<*>> = setOf(
            MCFPPBaseType.Int::class.java, MCFPPBaseType.Bool::class.java, MCFPPBaseType.Float::class.java,
            MCFPPBaseType.String::class.java, MCFPPBaseType.Object::class.java, MCFPPBaseType.Any::class.java,
            MCFPPBaseType.JsonText::class.java, MCFPPBaseType.Range::class.java,
            MCFPPBaseType.Pos2::class.java, MCFPPBaseType.Pos3::class.java,
            MCFPPConcreteType.Type::class.java, MCFPPConcreteType.JavaVar::class.java,
            MCFPPNBTType.NBT::class.java, MCFPPNBTType.Byte::class.java, MCFPPNBTType.Short::class.java,
            MCFPPNBTType.Long::class.java, MCFPPNBTType.Double::class.java,
            MCFPPNBTType.ByteArray::class.java, MCFPPNBTType.IntArray::class.java, MCFPPNBTType.LongArray::class.java,
            MCFPPPrivateType.Null::class.java, MCFPPPrivateType.Wildcard::class.java,
            MCFPPPrivateType.Void::class.java, MCFPPPrivateType.MCFPPCoordinateDimension::class.java,
            MCFPPEntityType::class.java, MCFPPEntityType.Player::class.java, top.mcfpp.type.MCFPPEntityRefType::class.java,
            MCFPPVectorType::class.java, MCFPPEnumType::class.java,
            MCFPPFunctionType::class.java,
            MCFPPScoreRefType::class.java,
            MCFPPBlockRefType::class.java,
            MCFPPUUIDType::class.java,
            top.mcfpp.core.lang.context.MCFPPExecutionContextType::class.java,
            top.mcfpp.core.lang.context.MCFPPBoundPositionType::class.java,
            top.mcfpp.core.lang.context.MCFPPBoundComponentType::class.java
        )
    }
}
