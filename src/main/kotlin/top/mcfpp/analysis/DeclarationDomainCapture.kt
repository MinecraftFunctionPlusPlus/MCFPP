package top.mcfpp.analysis

import org.antlr.v4.runtime.ParserRuleContext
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

internal class DeclarationDomainCapture(private val source: SourceSpan) {
    private val facts = java.util.IdentityHashMap<Any, RawPreparationFact>()
    private val pending = java.util.ArrayDeque<Any>()
    val types = arrayListOf<MCFPPType>()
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
        is CompilerValue, is TypeId -> RawPreparationFact.closed(value)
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
                    item is IScope
                ) pending.addLast(item)
            }
            is RawPreparationFact.Sequence -> value.values.forEach(::follow)
            is RawPreparationFact.Unordered -> value.values.forEach(::follow)
            is RawPreparationFact.Scalar, is RawPreparationFact.Buffer -> Unit
        }
    }
    fun capture(roots: List<Any>): java.util.IdentityHashMap<Any, RawPreparationFact> {
        pending.addAll(roots)
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (facts.containsKey(value)) continue
            if (facts.size >= 65536) fail("Declaration domain exceeds its finite preparation budget")
            // Install before following edges; recursive fields and parent graphs are legal.
            facts[value] = RawPreparationFact.scalar(null)
            facts[value] = node(value)
        }
        return facts
    }
    private fun slots(owner: Any, names: Array<out String>, required: Boolean): RawPreparationFact {
        val selection = backingShapes.get(owner.javaClass).select(names)
        if (required && !selection.complete) fail("Missing required declaration backing slot in ${owner.javaClass.name}")
        val rows = ArrayList<RawPreparationFact>(selection.slots.size)
        for (slot in selection.slots) {
            val field = slot.field
            check(field.trySetAccessible()) { "Cannot read declaration backing slot ${field.name}" }
            rows.add(RawPreparationFact.row(slot.label, raw(field.get(owner))))
        }
        return RawPreparationFact.unordered(rows)
    }
    private fun fields(owner: Any, vararg names: String) = slots(owner, names, required = false)
    private fun required(owner: Any, vararg names: String) = slots(owner, names, required = true)
    private fun slot(owner: Any, name: String): Any? {
        val field = backingShapes.get(owner.javaClass).slots.firstOrNull { it.field.name == name }?.field
            ?: fail("Missing required declaration backing slot '$name' in ${owner.javaClass.name}")
        check(field.trySetAccessible()) { "Cannot read declaration backing slot '$name'" }
        return field.get(owner)
    }
    private fun relation(owner: Any, name: String, key: (Any?) -> Boolean, item: (Any?) -> Boolean) {
        val value = slot(owner, name)
        check(value is Map<*, *> && value.javaClass.name in maps) { "Unsupported declaration relation '$name'" }
        check(value.entries.all { key(it.key) && item(it.value) }) { "Invalid declaration relation role '$name'" }
    }
    private fun formals(owner: Any, name: String) {
        val value = slot(owner, name)
        check(value is List<*> && value.javaClass.name in lists) { "Unsupported declaration formal list '$name'" }
        check(value.all { it?.javaClass === top.mcfpp.model.function.FunctionParam::class.java }) {
            "Invalid declaration formal role '$name'"
        }
    }
    private fun admitted(type: Class<*>, names: Set<String>): Boolean = type.name in names &&
        Class.forName(type.name, false, DeclarationDomainStamp::class.java.classLoader) === type
    private fun supported(owner: Any, packageName: String, names: Set<String>) {
        if (!admitted(owner.javaClass, names.map { "$packageName.$it" }.toSet()))
            fail("Unsupported declaration domain shape: ${owner.javaClass.name}")
    }
    /** Generated input syntax is read through raw children/token slots, never getText(). */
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
                required(checked.token, "type", "text", "line", "charPositionInLine", "channel", "index", "start", "stop"),
                RawPreparationFact.identity(checked.pair),
                RawPreparationFact.identity(checked.lexer),
                ref(checked.stream)
            )
        }
        fun visit(node: org.antlr.v4.runtime.tree.ParseTree, depth: Int): RawPreparationFact {
            if (depth > 512 || !active.add(node)) fail("Invalid or excessive declaration syntax graph")
            val fact = when {
                node is ParserRuleContext && node.javaClass.enclosingClass === Parser::class.java -> {
                    val children: List<*>? = node.children
                    if (children != null && children.javaClass.name !in lists) fail("Unsupported syntax children container")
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
        if (value.javaClass.name !in lists) fail("Unsupported declaration list: ${value.javaClass.name}")
        return RawPreparationFact.sequence(value.map(::raw))
    }
    private fun map(value: Map<*, *>): RawPreparationFact {
        if (value.javaClass.name !in maps) fail("Unsupported declaration map: ${value.javaClass.name}")
        return RawPreparationFact.unordered(value.entries.map { RawPreparationFact.row(raw(it.key), raw(it.value)) })
    }
    private fun node(value: Any): RawPreparationFact = when (value) {
        is top.mcfpp.library.compiler.ProjectionSource -> DeclarationSyntaxToken.projectionInput(value).let { (name, text) ->
            RawPreparationFact.row(raw(name), raw(text.toString()))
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
            if (value.javaClass.name !in sets) fail("Unsupported declaration set: ${value.javaClass.name}")
            RawPreparationFact.unordered(value.map(::raw))
        }
        is Pair<*, *> -> RawPreparationFact.row(raw(value.first), raw(value.second))
        GlobalScope -> {
            fun registrations(values: Map<*, *>): RawPreparationFact {
                if (values.javaClass.name !in maps) fail("Unsupported namespace registration container")
                return RawPreparationFact.unordered(
                    values.entries.map {
                        if (it.key !is String || it.value?.javaClass !== top.mcfpp.model.Namespace::class.java)
                            fail("Invalid namespace registration role")
                        val namespace = it.value as top.mcfpp.model.Namespace
                        val annotations: Map<*, *> = namespace.scope.annotations
                        if (annotations.javaClass.name !in maps || annotations.entries.any { entry -> entry.key !is String || entry.value !is Class<*> })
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
            supported(value, "top.mcfpp.model.scope", setOf("SimpleLibScope", "NamespaceScope", "FileScope"))
            relation(value, "vars", { it is String }, { it is top.mcfpp.core.lang.Var<*> })
            relation(value, "typeAlias", { it is String }, { it is MCFPPType })
            relation(value, "template", { it is String }, { it is DataTemplate })
            relation(
                value,
                "genericTemplate",
                { it is Pair<*, *> && it.first is String && it.second is List<*> },
                { it is GenericDataTemplate }
            )
            relation(value, "functions", { it is String }, { it is List<*> && it.javaClass.name in lists && it.all { member -> member is Function } })
            val relations = arrayListOf(
                required(
                    value, "vars", "functions", "template", "genericTemplate",
                    "typeAlias", "annotations", "objects", "enums", "parent"
                )
            )
            if (value is NamespaceScope) relations.add(ref(value.journalFileFields))
            if (value is FileScope) {
                relations.add(required(value, "importField", "importedNamespaceField"))
                relations.add(RawPreparationFact.sequence(value.checkpointNamespaceField().elements.map(::ref)))
            }
            RawPreparationFact.sequence(relations)
        }
        is FunctionScope -> {
            if (value.javaClass !== top.mcfpp.analysis.lambda.LambdaCaptureScope::class.java)
                supported(value, "top.mcfpp.model.scope", setOf("FunctionScope", "InternalFunctionScope", "NoStackFunctionScope"))
            relation(value, "types", { it is String }, { it is MCFPPType })
            relation(value, "vars", { it is String }, { it is top.mcfpp.core.lang.Var<*> })
            RawPreparationFact.row(required(value, "vars", "types", "fieldVarSet", "fieldTypeSet", "parent"),
                if (value is top.mcfpp.analysis.lambda.LambdaCaptureScope)
                    required(value, "lexical", "sources", "aliases", "incomingEnvironment") else RawPreparationFact.scalar(null))
        }
        is top.mcfpp.io.MCFPPFile -> {
            if (value.javaClass !== MCFPPFile::class.java) fail("Unsupported declaration file receiver")
            required(value, "namespace", "field", "unsolvedImports")
        }
        is top.mcfpp.io.info.DeclarationEnvironmentInfo -> required(value, "namespace", "imports")
        is top.mcfpp.model.compound.DataTemplate -> {
            supported(
                value,
                "top.mcfpp.model.compound",
                setOf(
                    "DataTemplate",
                    "TypeDataTemplate",
                    "UnsolvedTemplate",
                    "UnsolvedObjectTemplate",
                    "ObjectDataTemplate",
                    "GenericDataTemplate",
                    "GenericObjectDataTemplate",
                    "CompiledGenericDataTemplate",
                    "CompiledGenericObjectDataTemplate"
                )
            )
            val privateFacts = value.preparationFacts() // exact receiver/role preflight before public slots
            if (value is GenericDataTemplate) required(value, "readOnlyParams", "ctx")
            if (value is top.mcfpp.model.compound.CompiledGenericDataTemplate) required(value, "originTemplate", "identity")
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
                required(
                    value, "identifier", "namespace", "parent", "parentID", "scope",
                    "annotations", "commonType", "isAbstract", "isFinal", "declarationFile", "declarationEnvironment",
                    "alwaysDynamic", "companionObject", "constructors", "deferredFields", "pendingFieldAnnotations",
                    "pendingDeclarationAnnotations", "processedExtends"
                ),
                fields(value, "readOnlyParams", "originTemplate", "ctx"),
                if (value is top.mcfpp.model.compound.TypeDataTemplate) required(value, "typeAs")
                    else RawPreparationFact.scalar(null),
                RawPreparationFact.sequence(loadingInputs.map { RawPreparationFact.identity(it) })
            )
        }
        is top.mcfpp.model.compound.CompoundData -> {
            supported(value, "top.mcfpp.model.compound", setOf("CompoundData", "Enum"))
            RawPreparationFact.row(
                required(value, "identifier", "namespace", "parent", "parentID", "scope", "annotations", "commonType", "processedExtends"),
                fields(value, "members")
            )
        }
        is Function -> {
            if (value.javaClass !== top.mcfpp.core.lang.entity.EntityTemplates.SummonFunction::class.java)
                supported(value, "top.mcfpp.model.function", functionShapes)
            formals(value, "normalParams")
            if (value is Generic<*> || value is NativeFunction) formals(value, "readOnlyParams")
            if (value is NativeFunction) required(value, "javaMethod", "javaMethodName", "caller", "returnsConstWhenArgsConst")
            RawPreparationFact.row(
                required(
                    value, "identifier", "namespace", "normalParams", "returnType", "owner", "scope", "accessModifier",
                    "isFinal", "isAbstract", "isOverride", "annotations", "runtimeEffect", "declarationFile", "declarationEnvironment", "hasDefaultValue"
                ),
                fields(
                    value, "readOnlyParams",
                    "accessModifier", "isStatic", "receiverless", "isFinal", "isAbstract", "isOverride", "annotations", "runtimeEffect", "scope",
                    "declarationFile", "declarationEnvironment", "javaMethod", "javaMethodName", "caller", "returnsConstWhenArgsConst"
                ),
                if (value is top.mcfpp.model.function.TemplateFactory) required(value, "template", "isImplicit")
                    else RawPreparationFact.scalar(null),
                RawPreparationFact.row(
                    RawPreparationFact.scalar("top.mcfpp.model.function.Function.ownerType"),
                    raw(value.declarationOwnerTypeState())
                )
            )
        }
        is top.mcfpp.model.function.FunctionParam -> {
            relation(value, "defaultTypes", { it is TypeId }, { it is MCFPPType })
            required(
                value, "identifier", "type", "typeName", "function",
                "hasDefault", "isReadOnly", "defaultValue", "defaultTypes", "defaultContext"
            )
        }
        is top.mcfpp.core.lang.Var<*> -> {
            if (!admitted(value.javaClass, variableShapes)) fail("Unsupported declaration field: ${value.javaClass.name}")
            val proof = DeclarationLexicalSnapshot.rawValue(value)
            RawPreparationFact.row(
                required(
                    value, "identifier", "type", "isConst", "declarationConstant", "isStatic", "nullable", "accessModifier",
                    "isFinal", "annotations", "parent", "declaredParentTemplate", "symbol"
                ),
                fields(value, "property", "field", "caller"),
                top.mcfpp.core.lang.context.ContextBorrowPayload.direct(value)?.let {
                    RawPreparationFact.closed(it.identity)
                } ?: RawPreparationFact.scalar(null),
                proof?.constant?.let { RawPreparationFact.closed(it) } ?: RawPreparationFact.scalar(null),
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
        is top.mcfpp.model.property.Property -> required(
            value, "identifier", "accessor", "mutator", "parent", "declaredParentTemplate",
            "accessModifier", "isStatic", "isFinal", "isInherited"
        )
        is top.mcfpp.model.annotation.Annotation -> {
            if (value.hasDeclarationStateSupport()) value.preparationFacts().also(::follow)
            else {
                // Legacy pure readers may retain an opaque annotation identity. Such a
                // snapshot is explicitly incapable of adoption; no subclass state is trusted.
                hasOpaqueAnnotation = true
                val base = top.mcfpp.model.annotation.Annotation::class.java
                RawPreparationFact.row(
                    RawPreparationFact.scalar("opaque annotation"),
                    RawPreparationFact.sequence(
                        listOf("identifier", "namespace", "params", "parents").map { name ->
                            val field = base.getDeclaredField(name)
                            check(field.trySetAccessible()) { "Cannot read annotation declaration slot" }
                            RawPreparationFact.row(raw(name), raw(field.get(value)))
                        }
                    )
                )
            }
        }
        is MCFPPObjectType -> {
            types.add(value)
            RawPreparationFact.row(raw(value.rawParentTypes()), RawPreparationFact.sequence(value.fields.map { field ->
                RawPreparationFact.row(raw(field.name), raw(field.type), raw(field.optional), raw(field.kind), raw(field.readable), raw(field.writable),
                    RawPreparationFact.sequence(field.origins.sortedBy { it.toString() }.map(::raw)))
            }))
        }
        is MCFPPLiteralType -> {
            types.add(value)
            RawPreparationFact.row(raw(value.rawParentTypes()), raw(value.primitive), raw(value.value))
        }
        is MCFPPIntersectionType -> {
            types.add(value)
            RawPreparationFact.row(raw(value.rawParentTypes()), RawPreparationFact.sequence(value.components.map(::raw)))
        }
        is MCFPPNeverType -> {
            types.add(value)
            raw(value.rawParentTypes())
        }
        is MCFPPType -> {
            val owned = top.mcfpp.model.compound.CompoundData.isOwnedCompoundDataType(value)
            if (!owned && !admitted(value.javaClass, typeShapes) && value.javaClass !in DeclarationPreparationContext.leafClasses)
                fail("Unsupported declaration type: ${value.javaClass.name}")
            if (value is MCFPPTypeWithGeneric && value !is MCFPPFunctionType && value.javaClass !== MCFPPEntityRefType::class.java) {
                val arguments = slot(value, "generic")
                if (arguments !is List<*> || arguments.javaClass.name !in lists || arguments.any { it !is MCFPPType })
                    fail("Invalid declaration generic argument relation")
                if (value.javaClass === MCFPPNBTRefType::class.java &&
                    arguments.singleOrNull() !== slot(value, "valueType"))
                    fail("Invalid declaration reference pointee relation")
            }
            types.add(value)
            val privateState = when (value) {
                is MCFPPTypeAliasType -> value.rawPreparationFacts()
                is MCFPPDataTemplateType -> value.rawPreparationFacts()
                else -> RawPreparationFact.scalar(null)
            }.also(::follow)
            RawPreparationFact.row(
                privateState,
                raw(value.rawParentTypes()),
                if (value is MCFPPFunctionType) RawPreparationFact.row(
                    RawPreparationFact.sequence(value.parameters.map(::raw)), raw(value.result), raw(value.executionCategory)
                ) else RawPreparationFact.scalar(null),
                if (value.javaClass === MCFPPNBTRefType::class.java) required(value, "valueType")
                    else RawPreparationFact.scalar(null),
                if (value.javaClass === MCFPPEntityRefType::class.java) required(value, "templateArgument")
                    else RawPreparationFact.scalar(null),
                fields(
                    value, "generic", "types", "deferredComposition", "identifier", "enum", "dimension",
                    "limit", "isName", "originalTypeString", "typeAs", "typeId", "type", "owner", "t"
                )
            )
        }
        is top.mcfpp.model.compound.EnumMember -> required(value, "identifier", "value", "data")
        is Effect -> when (value) {
            is Effect.Writes -> RawPreparationFact.row(ref(value.places), ref(value.contents))
            else -> RawPreparationFact.identity(value)
        }
        is Symbol -> RawPreparationFact.row(
            required(value, "id", "name", "declaredType", "mutable", "forceRuntime", "isLiteral", "readonly"),
            value.contextScope?.let { scope -> RawPreparationFact.row(
                RawPreparationFact.scalar(scope.session.id), RawPreparationFact.scalar(scope.id), RawPreparationFact.scalar(scope.isActive))
            } ?: RawPreparationFact.scalar(null))
        // Place is final and its constructor defensively owns this immutable path.
        is Place -> RawPreparationFact.row(raw(value.root.value), RawPreparationFact.sequence(value.path.map(::raw)))
        is PathSegment.Field -> raw(value.name)
        is PathSegment.Index -> raw(value.index)
        PathSegment.UnknownIndex -> RawPreparationFact.scalar("unknown index")
        else -> {
            val shape = value.javaClass
            when {
                admitted(shape, streamShapes) -> required(
                    value,
                    "size",
                    "name",
                    when (shape.simpleName) {
                        "CodePoint8BitCharStream" -> "byteArray"
                        "CodePoint16BitCharStream" -> "charArray"
                        else -> "intArray"
                    }
                )
                admitted(shape, accessorShapes.map { "top.mcfpp.model.property.$it" }.toSet()) -> fields(value, "function")
                shape === top.mcfpp.model.compound.DataTemplateParam::class.java -> required(value, "identifier", "type", "typeIdentifier", "variance")
                shape === top.mcfpp.io.info.MacroFunctionInfo::class.java -> required(value, "providerClass", "methodName", "jvmParameters", "returnClass", "identifier", "sourceParameters", "sourceReturnType")
                shape === top.mcfpp.io.info.MacroParameterInfo::class.java -> required(value, "name", "type", "mode")
                admitted(shape, setOf("top.mcfpp.model.compound.DataTemplate\$DeferredFieldDeclaration")) -> required(value, "context", "access", "annotations")
                shape === top.mcfpp.nbt.tags.primitive.IntTag::class.java || shape === top.mcfpp.nbt.tags.primitive.StringTag::class.java -> required(value, "value")
                else -> fail("Unsupported reachable declaration fact: ${shape.name}")
            }
        }
    }
    private class BackingSlot(val field: java.lang.reflect.Field, val label: RawPreparationFact)
    private class SlotSelection(val slots: List<BackingSlot>, val complete: Boolean)

    /** Class metadata is stable; each capture still reads the current backing values. */
    private class BackingShape(owner: Class<*>) {
        val names = linkedSetOf<String>()
        val slots = arrayListOf<BackingSlot>()
        private val selections = java.util.concurrent.ConcurrentHashMap<List<String>, SlotSelection>()

        fun select(names: Array<out String>): SlotSelection {
            val key = names.asList()
            selections[key]?.let { return it }
            val selection = SlotSelection(slots.filter { it.field.name in key }, this.names.containsAll(key))
            return selections.putIfAbsent(names.toList(), selection) ?: selection
        }

        init {
            var type: Class<*>? = owner
            while (type != null && type != Any::class.java) {
                for (field in type.declaredFields) {
                    names.add(field.name)
                    if (!java.lang.reflect.Modifier.isStatic(field.modifiers)) {
                        slots.add(BackingSlot(field, RawPreparationFact.scalar(type.name + "." + field.name)))
                    }
                }
                type = type.superclass
            }
        }
    }
    companion object {
        private val backingShapes = object : ClassValue<BackingShape>() {
            override fun computeValue(type: Class<*>): BackingShape = BackingShape(type)
        }

        private val lists = setOf(
            "java.util.ArrayList",
            "java.util.LinkedList",
            "java.util.Arrays\$ArrayList",
            "kotlin.collections.EmptyList",
            "java.util.Collections\$EmptyList",
            "java.util.Collections\$SingletonList",
            "java.util.ImmutableCollections\$List12",
            "java.util.ImmutableCollections\$ListN"
        )
        private val maps = setOf(
            "java.util.HashMap",
            "java.util.LinkedHashMap",
            "java.util.IdentityHashMap",
            "kotlin.collections.EmptyMap",
            "java.util.Collections\$EmptyMap",
            "java.util.Collections\$SingletonMap",
            "java.util.ImmutableCollections\$Map1",
            "java.util.ImmutableCollections\$MapN"
        )
        private val sets = setOf(
            "java.util.HashSet",
            "java.util.LinkedHashSet",
            "kotlin.collections.EmptySet",
            "java.util.Collections\$EmptySet",
            "java.util.Collections\$SingletonSet",
            "java.util.ImmutableCollections\$Set12",
            "java.util.ImmutableCollections\$SetN"
        )
        private val functionShapes = setOf(
            "Function", "NativeFunction", "GenericFunction", "ExtensionFunction", "GenericExtensionFunction",
            "InlineFunction", "InternalFunction", "NoStackFunction", "MCFunction", "DataTemplateConstructor", "TypeDataTemplateConstructor",
            "TemplateFactory",
            "UnknownFunction", "UnresolvedFunction", "UnresolvedNativeFunction"
        )
        private val streamShapes = setOf("CodePoint8BitCharStream", "CodePoint16BitCharStream", "CodePoint32BitCharStream")
            .map { "org.antlr.v4.runtime.CodePointCharStream\$$it" }.toSet()
        private val accessorShapes = setOf("FunctionAccessor", "NativeAccessor", "SimpleAccessor", "FunctionMutator", "NativeMutator", "SimpleMutator")
        private val variableShapes = setOf(
            "MCInt", "MCFloat", "MCAny", "MCObject", "PropertyVar", "MCFPPTypeVar", "UnknownVar",
            "UnresolvedVar", "RangeVar", "VectorVar", "Pos3Var", "Pos2Var", "PosDimension", "JsonText", "ImmutableList",
            "UnionTypeVar", "Null", "Void", "FunctionValue"
        ).map { "top.mcfpp.core.lang.$it" }.toSet() +
            setOf(
                "NBTBasedData", "NBTList", "NBTDictionary", "NBTMap", "MCString", "MCByte", "MCShort", "MCLong", "MCDouble",
                "NBTByteArray", "NBTIntArray", "NBTLongArray", "EntityUUIDVar"
            ).map { "top.mcfpp.core.lang.nbt.$it" } +
            setOf("DataTemplateObject", "TypeDataTemplateObject", "StaticMemberView", "EnumVar").map { "top.mcfpp.core.lang.obj.$it" } +
            setOf("top.mcfpp.type.UUIDVar", "top.mcfpp.core.lang.bool.ScoreBool", "top.mcfpp.core.lang.entity.SelectorVar",
                "top.mcfpp.core.lang.ref.ReferenceVar") +
            setOf("ExecutionContextVar", "BoundExecutorVar", "BoundPositionVar").map { "top.mcfpp.core.lang.context.$it" }
        private val typeShapes = setOf(
            "MCFPPType", "MCFPPConcreteType", "MCFPPGenericParamType", "UnresolvedType", "MCFPPTypeAliasType",
            "MCFPPNotCompiledGenericType", "MCFPPDataTemplateType", "MCFPPTypeDataTemplateType", "MCFPPObjectDataTemplateType",
            "MCFPPEnumType", "MCFPPGenericDataTemplateType", "MCFPPGenericObjectDataTemplateType", "MCFPPUnionType",
            "MCFPPListType", "MCFPPImmutableListType", "MCFPPCompoundType", "MCFPPDictType", "MCFPPMapType", "MCFPPFunctionType",
            "MCFPPReferenceType", "MCFPPScoreRefType", "MCFPPNBTRefType"
        ).map { "top.mcfpp.type.$it" }.toSet()
    }
}
