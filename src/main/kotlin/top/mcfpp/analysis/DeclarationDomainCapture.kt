package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.compiler.CompilerModelShapes
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.DataTemplateParam
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.compound.EnumMember
import top.mcfpp.model.compound.TypeDataTemplate
import top.mcfpp.model.function.TemplateFactory
import top.mcfpp.model.property.*
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.Generic
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.compound.GenericObjectDataTemplate
import top.mcfpp.model.compound.ObjectDataTemplate
import top.mcfpp.model.compound.RawPreparationFact
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.*
import top.mcfpp.type.*
import java.util.Collections
import top.mcfpp.antlr.mcfppParser as Parser

internal class DeclarationDomainCapture(private var source: SourceSpan, private val maxFacts: Int = 65536) {
    private val facts = java.util.IdentityHashMap<Any, RawPreparationFact>()
    private val pending = java.util.ArrayDeque<Any>()
    private val annotationAdmission = top.mcfpp.model.annotation.AnnotationAdmission()
    private val closedFacts = top.mcfpp.model.compound.ClosedFactCapture()
    var hasOpaqueAnnotation = false
        private set
    private fun fail(message: String): Nothing = throw PreparationFactFailure(
        PreparationFactCode.UNSUPPORTED_EXPRESSION,
        source,
        message
    )
    private fun ref(value: Any?): RawPreparationFact {
        if (value != null) pending.addLast(value)
        return RawPreparationFact.identity(value)
    }
    private fun raw(value: Any?): RawPreparationFact = when (value) {
        null, is String, is Boolean, is Int, is Long -> RawPreparationFact.scalar(value)
        is Byte -> RawPreparationFact.scalar(value.toInt())
        is Short -> RawPreparationFact.scalar(value.toInt())
        is Float -> RawPreparationFact.scalar(value.toRawBits())
        is Double -> RawPreparationFact.scalar(value.toRawBits())
        is kotlin.Enum<*> -> RawPreparationFact.scalar(value.name)
        is CompilerValue, is TypeId -> closedFacts.closed(value)
        is SymbolId -> RawPreparationFact.scalar(value.value)
        is RawPreparationFact -> value.also(::follow)
        is ParserRuleContext -> syntax(value)
        is Class<*>, is java.lang.reflect.Method, is kotlin.reflect.KClass<*> -> RawPreparationFact.identity(value)
        // These exact final adapters have no state or descendants. The owning property
        // retains their identities, so replacing an adapter still invalidates the stamp.
        is top.mcfpp.model.property.SimpleAccessor, is top.mcfpp.model.property.SimpleMutator -> RawPreparationFact.identity(value)
        else -> ref(value)
    }
    private fun follow(value: RawPreparationFact) {
        when (value) {
            is RawPreparationFact.Identity -> value.value?.let { item ->
                // Raw records also contain private implementation records and syntax roots.
                // Their contents are already represented by the owning validated record.
                if (item is MCFPPType ||
                    item is top.mcfpp.model.compound.CompoundData ||
                    item is Function ||
                    item is top.mcfpp.core.lang.Var<*> ||
                    item is top.mcfpp.model.property.Property ||
                    item is top.mcfpp.model.annotation.Annotation ||
                    item is top.mcfpp.model.Namespace ||
                    item is IScope
                ) pending.addLast(item)
            }
            is RawPreparationFact.Sequence -> value.values.forEach(::follow)
            is RawPreparationFact.Unordered -> value.values.forEach(::follow)
            is RawPreparationFact.Scalar, is RawPreparationFact.Buffer -> Unit
        }
    }
    fun capture(roots: List<Any>, source: SourceSpan = this.source): java.util.IdentityHashMap<Any, RawPreparationFact> {
        this.source = source
        pending.addAll(roots)
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (facts.containsKey(value)) continue
            if (facts.size >= maxFacts) fail("Declaration domain exceeds its finite preparation budget")
            // Install before following edges; recursive fields and parent graphs are legal.
            facts[value] = RawPreparationFact.scalar(null)
            facts[value] = node(value)
        }
        return facts
    }
    private fun row(vararg values: Any?): RawPreparationFact = RawPreparationFact.sequence(values.map(::raw))
    private fun relation(value: Map<*, *>, name: String, key: (Any?) -> Boolean, item: (Any?) -> Boolean) {
        check(value.javaClass in maps) { "Unsupported declaration relation '$name'" }
        check(value.entries.all { key(it.key) && item(it.value) }) { "Invalid declaration relation role '$name'" }
    }
    private fun formals(value: List<*>, name: String) {
        check(value.javaClass in lists) { "Unsupported declaration formal list '$name'" }
        check(value.all { it?.javaClass === top.mcfpp.model.function.FunctionParam::class.java }) {
            "Invalid declaration formal role '$name'"
        }
    }
    private fun supported(owner: Any, shapes: Set<Class<*>>) {
        if (owner.javaClass !in shapes)
            fail("Unsupported declaration domain shape: ${owner.javaClass.name}")
    }
    /** Traverse generated syntax and admit token sources before reading their text. */
    private fun syntax(root: ParserRuleContext): RawPreparationFact {
        val active = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        fun tokenFact(value: org.antlr.v4.runtime.Token?, optional: Boolean = false): RawPreparationFact {
            if (value == null) {
                check(optional) { "Missing required declaration syntax token" }
                return RawPreparationFact.scalar(null)
            }
            val checked = DeclarationSyntaxToken.read(value)
            return RawPreparationFact.row(
                RawPreparationFact.identity(checked.token),
                RawPreparationFact.row(raw(checked.token.type), raw(checked.spelling()), raw(checked.line), raw(checked.column),
                    raw(checked.token.channel), raw(checked.token.tokenIndex), raw(checked.start), raw(checked.stop)),
                RawPreparationFact.identity(checked.lexer),
                ref(checked.stream)
            )
        }
        fun visit(node: org.antlr.v4.runtime.tree.ParseTree, depth: Int): RawPreparationFact {
            if (depth > 512 || !active.add(node)) fail("Invalid or excessive declaration syntax graph")
            val fact = when {
                node is ParserRuleContext && node.javaClass.enclosingClass === Parser::class.java -> {
                    val children: List<*>? = node.children
                    if (children != null && children.javaClass !in lists) fail("Unsupported syntax children container")
                    RawPreparationFact.row(
                        RawPreparationFact.identity(node),
                        tokenFact(node.start),
                        tokenFact(node.stop, optional = true),
                        RawPreparationFact.sequence(
                            children.orEmpty().map {
                                if (it !is org.antlr.v4.runtime.tree.ParseTree) fail("Invalid syntax child role")
                                visit(it, depth + 1)
                            }
                        )
                    )
                }
                node.javaClass === org.antlr.v4.runtime.tree.TerminalNodeImpl::class.java ||
                    node.javaClass === org.antlr.v4.runtime.tree.ErrorNodeImpl::class.java -> {
                    RawPreparationFact.row(
                        RawPreparationFact.identity(node),
                        tokenFact((node as org.antlr.v4.runtime.tree.TerminalNodeImpl).symbol)
                    )
                }
                else -> fail("Unsupported declaration syntax receiver: ${node.javaClass.name}")
            }
            active.remove(node)
            return fact
        }
        return visit(root, 0)
    }
    private fun list(value: List<*>): RawPreparationFact {
        if (value.javaClass !in lists) fail("Unsupported declaration list: ${value.javaClass.name}")
        return RawPreparationFact.sequence(value.map(::raw))
    }
    private fun map(value: Map<*, *>): RawPreparationFact {
        if (value.javaClass !in maps) fail("Unsupported declaration map: ${value.javaClass.name}")
        return RawPreparationFact.unordered(value.entries.map { RawPreparationFact.row(raw(it.key), raw(it.value)) })
    }
    private fun node(value: Any): RawPreparationFact = when (value) {
        is org.antlr.v4.runtime.CharStream -> DeclarationSyntaxToken.sourceInput(value).let { (name, text) ->
            RawPreparationFact.row(raw(name), raw(text))
        }
        is ByteArray -> RawPreparationFact.buffer(value)
        is CharArray -> RawPreparationFact.buffer(value)
        is IntArray -> RawPreparationFact.buffer(value)
        is Array<*> -> {
            if (value.javaClass.componentType !== MCFPPType::class.java || value.any { it !is MCFPPType })
                fail("Unsupported declaration array role")
            RawPreparationFact.sequence(value.map(::raw))
        }
        is List<*> -> list(value)
        is Map<*, *> -> map(value)
        is Set<*> -> {
            if (value.javaClass !in sets) fail("Unsupported declaration set: ${value.javaClass.name}")
            RawPreparationFact.unordered(value.map(::raw))
        }
        is Pair<*, *> -> RawPreparationFact.row(raw(value.first), raw(value.second))
        GlobalScope -> {
            fun registrations(values: Map<*, *>): RawPreparationFact {
                if (values.javaClass !in maps) fail("Unsupported namespace registration container")
                return RawPreparationFact.unordered(
                    values.entries.map {
                        if (it.key !is String || it.value?.javaClass !== top.mcfpp.model.Namespace::class.java)
                            fail("Invalid namespace registration role")
                        val namespace = it.value as top.mcfpp.model.Namespace
                        val annotations: Map<*, *> = namespace.scope.annotations
                        if (annotations.javaClass !in maps || annotations.entries.any { entry -> entry.key !is String || entry.value !is Class<*> })
                            fail("Invalid annotation registration relation")
                        RawPreparationFact.row(
                            RawPreparationFact.scalar(it.key),
                            RawPreparationFact.identity(namespace),
                            RawPreparationFact.identity(annotations),
                            RawPreparationFact.unordered(
                                annotations.entries.map { entry ->
                                    RawPreparationFact.row(raw(entry.key), RawPreparationFact.identity(entry.value))
                                }
                            )
                        )
                    }
                )
            }
            RawPreparationFact.row(
                registrations(GlobalScope.localNamespaces),
                registrations(GlobalScope.importedLibNamespaces),
                registrations(GlobalScope.libNamespaces),
                registrations(GlobalScope.stdNamespaces)
            )
        }
        is top.mcfpp.model.Namespace -> RawPreparationFact.row(raw(value.identifier), ref(value.scope), ref(value.journalMacroDeclarations))
        is CompoundDataScope -> value.preparationRelations().also(::follow)
        is SimpleLibScope -> {
            supported(value, setOf(SimpleLibScope::class.java, NamespaceScope::class.java, FileScope::class.java))
            relation(value.vars, "vars", { it is String }, { it is top.mcfpp.core.lang.Var<*> })
            relation(value.journalTypeAliases, "typeAlias", { it is String }, { it is MCFPPType })
            relation(value.template, "template", { it is String }, { it is DataTemplate })
            relation(
                value.genericTemplate,
                "genericTemplate",
                { it is Pair<*, *> && it.first is String && it.second is List<*> },
                { it is GenericDataTemplate }
            )
            relation(value.functions, "functions", { it is String }, { it is List<*> && it.javaClass in lists && it.all { member -> member is Function } })
            val relations = arrayListOf(
                row(
                    value.vars, value.functions, value.template, value.genericTemplate,
                    value.journalTypeAliases, value.annotations, value.objects, value.enums, value.parent
                )
            )
            if (value is NamespaceScope) relations.add(ref(value.journalFileFields))
            if (value is FileScope) {
                relations.add(row(value.importField, value.importedNamespaceField))
                relations.add(RawPreparationFact.sequence(value.checkpointNamespaceField().elements.map(::ref)))
            }
            RawPreparationFact.sequence(relations)
        }
        is FunctionScope -> {
            supported(value, CompilerModelShapes.functionScopes)
            relation(value.types, "types", { it is String }, { it is MCFPPType })
            relation(value.vars, "vars", { it is String }, { it is top.mcfpp.core.lang.Var<*> })
            RawPreparationFact.row(row(value.vars, value.types, value.fieldVarSet, value.fieldTypeSet, value.parent),
                if (value is top.mcfpp.analysis.lambda.LambdaCaptureScope)
                    RawPreparationFact.sequence(value.declarationCaptureInputs().map(::raw)) else RawPreparationFact.scalar(null))
        }
        is top.mcfpp.io.MCFPPFile -> {
            if (value.javaClass !== MCFPPFile::class.java) fail("Unsupported declaration file receiver")
            row(value.namespace, value.field, value.unsolvedImports)
        }
        is top.mcfpp.io.info.DeclarationEnvironmentInfo -> row(value.namespace, value.imports)
        is top.mcfpp.model.compound.DataTemplate -> {
            supported(value, CompilerModelShapes.declarationCompounds)
            val privateFacts = value.preparationFacts() // exact receiver/role preflight before public slots
            val privateRows = RawPreparationFact.unordered(
                privateFacts.values.map { (key, fact) ->
                    RawPreparationFact.row(raw(key), fact.also(::follow))
                }
            )
            // Loading metadata is opaque input. Observe only the raw slot identity;
            // resolving it here would change the domain while checking its version.
            val loadingInputs = when (value) {
                is top.mcfpp.model.compound.UnsolvedTemplate -> value.checkpointUnsolvedState().elements
                is top.mcfpp.model.compound.UnsolvedObjectTemplate -> value.checkpointUnsolvedState().elements
                else -> emptyList()
            }
            RawPreparationFact.row(
                privateRows,
                row(
                    value.identifier, value.namespace, value.parent, value.parentID, value.scope,
                    value.annotations, value.commonType, value.isAbstract, value.isFinal, value.declarationFile, value.declarationEnvironment,
                    value.alwaysDynamic, value.companionObject, value.constructors, value.deferredFields, value.pendingFieldAnnotations,
                    value.pendingDeclarationAnnotations, value.processedExtends
                ),
                when (value) {
                    is GenericDataTemplate -> row(value.readOnlyParams, value.ctx)
                    is CompiledGenericDataTemplate -> row(value.originTemplate, value.inheritanceIdentity)
                    is TypeDataTemplate -> raw(value.typeAs)
                    else -> RawPreparationFact.scalar(null)
                },
                RawPreparationFact.sequence(loadingInputs.map { RawPreparationFact.identity(it) })
            )
        }
        is top.mcfpp.model.compound.CompoundData -> {
            supported(value, setOf(CompoundData::class.java, Enum::class.java))
            RawPreparationFact.row(
                row(value.identifier, value.namespace, value.parent, value.parentID, value.scope, value.annotations, value.commonType, value.processedExtends),
                raw((value as? Enum)?.members)
            )
        }
        is Function -> {
            supported(value, CompilerModelShapes.functions)
            formals(value.normalParams, "normalParams")
            val readonly = when (value) {
                is Generic<*> -> value.readOnlyParams
                is NativeFunction -> value.readOnlyParams
                else -> null
            }
            readonly?.let { formals(it, "readOnlyParams") }
            RawPreparationFact.row(
                row(
                    value.identifier, value.namespace, value.normalParams, value.returnType, value.owner, value.scope, value.accessModifier,
                    value.isFinal, value.isAbstract, value.isOverride, value.annotations, value.runtimeEffect, value.declarationFile,
                    value.declarationEnvironment, value.declarationHasDefaultValue(), value.receiverless, readonly,
                    value.declarationOwnerTypeState(), value.declaredContextParameters, value.contextParametersPrepared
                ),
                when (value) {
                    is NativeFunction -> row(value.javaMethod, value.javaMethodName, value.caller, value.returnsConstWhenArgsConst)
                    is TemplateFactory -> row(value.template, value.isImplicit)
                    else -> RawPreparationFact.scalar(null)
                }
            )
        }
        is top.mcfpp.model.function.FunctionParam -> {
            relation(value.defaultTypes, "defaultTypes", { it is TypeId }, { it is MCFPPType })
            row(
                value.identifier, value.type, value.typeName, value.function,
                value.hasDefault, value.isReadOnly, value.defaultValue, value.defaultTypes, value.defaultContext, value.resourceKind
            )
        }
        is top.mcfpp.core.lang.Var<*> -> {
            if (value.javaClass !in CompilerModelShapes.declarationValues)
                fail("Unsupported declaration field: ${value.javaClass.name}")
            val proof = DeclarationLexicalSnapshot.rawValue(value)
            RawPreparationFact.row(
                row(
                    value.identifier, value.type, value.isConst, value.declarationConstant, value.isStatic, value.nullable, value.accessModifier,
                    value.isFinal, value.annotations, value.parent, value.declaredParentTemplate, value.symbol
                ),
                if (value is PropertyVar) row(value.property, value.field, value.caller) else RawPreparationFact.scalar(null),
                top.mcfpp.core.lang.context.ContextBorrowPayload.direct(value)?.let {
                    closedFacts.closed(it.identity)
                } ?: RawPreparationFact.scalar(null),
                proof?.constant?.let(closedFacts::closed) ?: RawPreparationFact.scalar(null),
                // rawValue owns this defensive LinkedHashMap snapshot; no borrowed view is admitted.
                proof?.descriptors?.let { descriptors ->
                    RawPreparationFact.unordered(
                        descriptors.entries.map {
                            RawPreparationFact.row(raw(it.key), raw(it.value))
                        }
                    )
                } ?: RawPreparationFact.scalar(null)
            )
        }
        is top.mcfpp.model.property.Property -> row(
            value.identifier, value.accessor, value.mutator, value.parent, value.declaredParentTemplate,
            value.accessModifier, value.isStatic, value.isFinal, value.isInherited
        )
        is top.mcfpp.model.annotation.Annotation -> {
            if (value.hasDeclarationStateSupport(annotationAdmission)) value.preparationFacts(annotationAdmission).also(::follow)
            else {
                // Legacy pure readers may retain an opaque annotation identity. Such a
                // snapshot is explicitly incapable of adoption; no subclass state is trusted.
                hasOpaqueAnnotation = true
                RawPreparationFact.row(
                    RawPreparationFact.scalar("opaque annotation"),
                    row(value.identifier, value.namespace, value.params, value.parents)
                )
            }
        }
        is MCFPPObjectType -> RawPreparationFact.row(raw(value.rawParentTypes()), RawPreparationFact.sequence(value.fields.map { field ->
            RawPreparationFact.row(raw(field.name), raw(field.type), raw(field.optional), raw(field.kind), raw(field.readable), raw(field.writable),
                RawPreparationFact.sequence(field.origins.sortedBy { it.toString() }.map(::raw)))
        }))
        is MCFPPLiteralType -> RawPreparationFact.row(raw(value.rawParentTypes()), raw(value.primitive), raw(value.value))
        is MCFPPIntersectionType -> RawPreparationFact.row(raw(value.rawParentTypes()), RawPreparationFact.sequence(value.components.map(::raw)))
        is MCFPPNeverType -> raw(value.rawParentTypes())
        is MCFPPType -> {
            val owned = CompoundData.ownedCompoundDataTypeOwner(value)
            if (owned == null) supported(value, CompilerModelShapes.declarationTypes)
            val generic = if (value is MCFPPTypeWithGeneric && value !is MCFPPFunctionType && value !is MCFPPEntityRefType) {
                val arguments: List<*> = value.generic
                if (arguments.javaClass !in lists || arguments.any { it !is MCFPPType })
                    fail("Invalid declaration generic argument relation")
                if (value is MCFPPReferenceType && arguments.singleOrNull() !== value.valueType)
                    fail("Invalid declaration reference pointee relation")
                raw(arguments)
            } else RawPreparationFact.scalar(null)
            val privateState = when (value) {
                is MCFPPTypeAliasType -> value.rawPreparationFacts()
                is MCFPPDataTemplateType -> value.rawPreparationFacts()
                else -> RawPreparationFact.scalar(null)
            }.also(::follow)
            RawPreparationFact.row(privateState, raw(value.rawParentTypes()), generic, raw(owned),
                when (value) {
                    is MCFPPFunctionType -> RawPreparationFact.row(
                        RawPreparationFact.sequence(value.parameters.map(::raw)), raw(value.result), raw(value.executionCategory),
                        RawPreparationFact.sequence(value.contexts.map(::raw))
                    )
                    is MCFPPReferenceType -> raw(value.valueType)
                    is MCFPPEntityRefType -> raw(value.templateArgument)
                    is MCFPPUnionType -> row(value.types, value.deferredComposition)
                    is MCFPPGenericParamType -> row(value.identifier, value.typeId)
                    is MCFPPEnumType -> raw(value.enum)
                    is MCFPPVectorType -> raw(value.typeId)
                    is MCFPPEntityType -> row(value.limit, value.types, value.isName, value.entityKinds, value.entityName)
                    is UnresolvedType -> row(value.originalTypeString, value.typeId)
                    is MCFPPNotCompiledGenericType -> raw(value.type)
                    is MCFPPGenericDataTemplateType -> raw(value.typeId)
                    is MCFPPGenericObjectDataTemplateType -> raw(value.typeId)
                    else -> RawPreparationFact.scalar(null)
                }
            )
        }
        is EnumMember -> row(value.identifier, value.value, value.data, value.dataType, value.dataValue)
        is Effect -> when (value) {
            is Effect.Writes -> RawPreparationFact.row(ref(value.places), ref(value.contents))
            else -> RawPreparationFact.identity(value)
        }
        is Symbol -> RawPreparationFact.row(
            row(value.id, value.name, value.declaredType, value.mutable, value.forceRuntime, value.isLiteral, value.readonly),
            value.contextScope?.let { scope -> RawPreparationFact.row(
                RawPreparationFact.scalar(scope.session.id), RawPreparationFact.scalar(scope.id), RawPreparationFact.scalar(scope.isActive))
            } ?: RawPreparationFact.scalar(null))
        is Place -> RawPreparationFact.row(raw(value.root.value), RawPreparationFact.sequence(value.path.map(::raw)))
        is PathSegment.Field -> raw(value.name)
        is PathSegment.Index -> raw(value.index)
        PathSegment.UnknownIndex -> RawPreparationFact.scalar("unknown index")
        is FunctionAccessor -> raw(value.function)
        is NativeAccessor -> raw(value.function)
        is FunctionMutator -> raw(value.function)
        is NativeMutator -> raw(value.function)
        is DataTemplateParam -> row(value.identifier, value.type, value.typeIdentifier, value.variance)
        is top.mcfpp.io.info.MacroFunctionInfo -> RawPreparationFact.sequence(value.declarationInputs().map(::raw))
        is top.mcfpp.io.info.MacroParameterInfo -> row(value.name, value.type, value.mode, value.resourceKind)
        is DataTemplate.DeferredFieldDeclaration -> row(value.context, value.access, value.annotations)
        is top.mcfpp.nbt.tags.primitive.IntTag -> {
            supported(value, setOf(top.mcfpp.nbt.tags.primitive.IntTag::class.java))
            raw(value.value)
        }
        is top.mcfpp.nbt.tags.primitive.StringTag -> {
            supported(value, setOf(top.mcfpp.nbt.tags.primitive.StringTag::class.java))
            raw(value.value)
        }
        else -> fail("Unsupported reachable declaration fact: ${value.javaClass.name}")
    }
    companion object {
        private val lists = top.mcfpp.compiler.CompilerCollectionShapes.lists
        private val maps = top.mcfpp.compiler.CompilerCollectionShapes.maps +
            top.mcfpp.compiler.CompilerCollectionShapes.jdkImmutableMaps + java.util.IdentityHashMap::class.java
        private val sets = top.mcfpp.compiler.CompilerCollectionShapes.sets + top.mcfpp.compiler.CompilerCollectionShapes.jdkImmutableSets
    }
}
