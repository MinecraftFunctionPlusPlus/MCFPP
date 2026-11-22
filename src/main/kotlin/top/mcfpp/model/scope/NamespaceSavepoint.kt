package top.mcfpp.model.scope

import org.antlr.v4.runtime.ParserRuleContext
import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.requireCompilerIdentity
import top.mcfpp.compiler.listRestoration
import top.mcfpp.compiler.mapRestoration
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageCheckpoint
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.compiler.CompilerState
import top.mcfpp.core.lang.Var
import top.mcfpp.io.MCFPPFile
import top.mcfpp.io.info.MacroFunctionInfo
import top.mcfpp.lib.SbObject
import top.mcfpp.mni.expand.TemplateProcessorRegistration
import top.mcfpp.mni.expand.TemplateProcessorRegistry
import top.mcfpp.mni.expand.TemplateProcessorRequest
import top.mcfpp.mni.expand.TemplateProcessorSourceOrder
import top.mcfpp.model.Namespace
import top.mcfpp.model.annotation.Annotation
import top.mcfpp.model.compound.*
import top.mcfpp.model.compound.Enum
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.FunctionTag
import top.mcfpp.type.*
import java.util.Collections
import java.util.IdentityHashMap
import top.mcfpp.antlr.mcfppParser as P

/**
 * Registration relationships only. [elements] are identity roots for the declaration,
 * object, function and storage journals; publishing them does not restore their internals.
 * Function tags and scoreboard metadata are included here because they are registry objects.
 */
internal class NamespaceSavepoint private constructor(
    private val owner: CompilerState,
    private val retained: List<Root>,
    private val restores: List<() -> Unit>,
    private val keyRestores: List<() -> Unit>,
    private val storage: StorageCheckpoint,
    val elements: List<Any>,
    /** External source inputs for the composing global journal; never declaration-deep roots. */
    val sourceFiles: List<MCFPPFile>,
    private val processors: IdentityHashMap<TemplateProcessorRegistry, TemplateProcessorRegistry.RawCheckpoint>
) {
    fun restore() {
        owner.requireActive()
        // Mutable generic keys must regain their old hash before their owning maps are rebuilt.
        keyRestores.forEach { it() }
        restores.forEach { it() }
        storage.restore()
    }

    fun captureCurrent(): NamespaceSavepoint = Capture(owner, this).finish()

    private class Root(val target: Any, val read: (Capture) -> Unit)
    private enum class Items { FUNCTION, ENUM, OBJECT, SCOPE, FILE, TYPE, MACRO }
    private enum class Entries { NAMESPACE, TAG, SCORE, VARIABLE, FUNCTIONS, TEMPLATE, GENERIC, ALIAS, ANNOTATION, SCOPE }

    companion object {
        fun checkpoint(scopes: List<SimpleLibScope> = emptyList()): NamespaceSavepoint =
            Capture(CompilationSession.currentState).apply { enroll(scopes) }.finish()

        private val mapClasses = setOf<Class<*>>(HashMap::class.java, LinkedHashMap::class.java)
        private val fixedList = java.util.Arrays.asList("").javaClass
        private val immutableLists = setOf<Class<*>>(
            emptyList<Any>().javaClass,
            Collections.emptyList<Any>().javaClass,
            Collections.singletonList("").javaClass,
            java.util.List.of("").javaClass,
            java.util.List.of("", "", "").javaClass
        )
        private val scopeClasses = setOf<Class<*>>(SimpleLibScope::class.java, NamespaceScope::class.java, FileScope::class.java)
        private val ownedList = Collections.unmodifiableList(ArrayList<Any>()).javaClass
        private val processorTargets = setOf<Class<*>>(
            DataTemplate::class.java, ObjectDataTemplate::class.java,
            GenericDataTemplate::class.java, GenericObjectDataTemplate::class.java, CompiledGenericDataTemplate::class.java,
            CompiledGenericObjectDataTemplate::class.java, TypeDataTemplate::class.java, UnionDataTemplate::class.java,
            UnknownTemplate::class.java, UnsolvedTemplate::class.java, UnsolvedObjectTemplate::class.java,
            UnsolvedGenericTemplate::class.java, UnsolvedGenericObjectTemplate::class.java
        )
        private val processorSyntax = setOf<Class<*>>(
            P.TemplateDeclarationContext::class.java,
            P.ObjectTemplateDeclarationContext::class.java,
        )
        private val hashTypes = setOf<Class<*>>(
            top.mcfpp.type.MCFPPEntityRefType::class.java,
            MCFPPReferenceType::class.java, MCFPPScoreRefType::class.java, MCFPPNBTRefType::class.java,
            MCFPPType::class.java, MCFPPConcreteType::class.java, MCFPPGenericParamType::class.java, MCFPPFunctionType::class.java,
            MCFPPObjectType::class.java, MCFPPLiteralType::class.java, MCFPPIntersectionType::class.java, MCFPPNeverType::class.java,
            UnresolvedType::class.java, MCFPPTypeAliasType::class.java, MCFPPNotCompiledGenericType::class.java,
            MCFPPDataTemplateType::class.java, MCFPPTypeDataTemplateType::class.java,
            MCFPPObjectDataTemplateType::class.java, MCFPPEnumType::class.java,
            MCFPPGenericDataTemplateType::class.java, MCFPPGenericObjectDataTemplateType::class.java,
            MCFPPUnionType::class.java, MCFPPVectorType::class.java,
            MCFPPEntityType::class.java, MCFPPEntityType.Player::class.java,
            MCFPPListType::class.java, MCFPPImmutableListType::class.java, MCFPPCompoundType::class.java,
            MCFPPDictType::class.java, MCFPPMapType::class.java,
            MCFPPBaseType.Object::class.java, MCFPPBaseType.Any::class.java, MCFPPBaseType.Int::class.java,
            MCFPPBaseType.String::class.java, MCFPPBaseType.Float::class.java, MCFPPBaseType.Bool::class.java,
            MCFPPBaseType.JsonText::class.java, MCFPPBaseType.Range::class.java,
            MCFPPBaseType.Pos2::class.java, MCFPPBaseType.Pos3::class.java,
            MCFPPConcreteType.Type::class.java, MCFPPConcreteType.JavaVar::class.java,
            MCFPPPrivateType.StaticMemberViewType::class.java, MCFPPPrivateType.MCFPPCoordinateDimension::class.java,
            MCFPPPrivateType.Void::class.java, MCFPPPrivateType.Null::class.java, MCFPPPrivateType.Wildcard::class.java,
            MCFPPNBTType.NBT::class.java, MCFPPNBTType.Byte::class.java, MCFPPNBTType.Short::class.java,
            MCFPPNBTType.Long::class.java, MCFPPNBTType.Double::class.java, MCFPPNBTType.ByteArray::class.java,
            MCFPPNBTType.IntArray::class.java, MCFPPNBTType.LongArray::class.java
        )
    }

    /** Collects every registry and detached scope once during one compiler savepoint. */
    internal class Capture(private val owner: CompilerState, private val previous: NamespaceSavepoint? = null) {
        private val retained = arrayListOf<Root>()
        private val restores = arrayListOf<() -> Unit>()
        private val keyRestores = arrayListOf<() -> Unit>()
        private val publishedElements = arrayListOf<Any>()
        private val publishedSourceFiles = arrayListOf<MCFPPFile>()
        private val processors = IdentityHashMap<TemplateProcessorRegistry, TemplateProcessorRegistry.RawCheckpoint>()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        private val published = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        private val publishedFiles = Collections.newSetFromMap(IdentityHashMap<MCFPPFile, Boolean>())
        private var nextElement = 0
        private var nextFile = 0

        init {
            owner.requireActive()
            global(owner.globalScope)
            previous?.retained?.forEach { it.read(this) }
        }

        fun enroll(target: SimpleLibScope) = scope(target)
        fun enroll(target: Namespace) = namespace(target)
        fun enroll(scopes: List<SimpleLibScope>) = list(scopes, Items.SCOPE)

        fun visitNewRoots(visit: (Any) -> Unit) {
            while (nextElement < publishedElements.size) visit(publishedElements[nextElement++])
            while (nextFile < publishedSourceFiles.size) visit(publishedSourceFiles[nextFile++])
        }

        fun finish(): NamespaceSavepoint {
            val scores = publishedElements.filterIsInstance<SbObject>()
            return NamespaceSavepoint(owner, retained.toList(), restores.toList(), keyRestores.toList(),
                previous?.storage?.captureCurrent(scores) ?: StorageAccess.checkpointGraph(scores),
                java.util.List.copyOf(publishedElements), java.util.List.copyOf(publishedSourceFiles), processors)
        }

        private fun retain(target: Any, read: (Capture) -> Unit, snapshot: () -> Unit) {
            if (!seen.add(target)) return
            retained.add(Root(target, read))
            snapshot()
        }

        private fun publish(value: Any) {
            if (published.add(value)) publishedElements.add(value)
            retain(value, { it.follow(value) }) { }
        }

        private fun follow(value: Any?) {
            when (value) {
                null -> Unit
                is Namespace -> namespace(value)
                is SimpleLibScope -> scope(value)
                is FunctionTag -> tag(value)
                else -> publish(value)
            }
        }

        private fun global(global: GlobalScope.State) {
            map(global.localNamespaces, Entries.NAMESPACE)
            map(global.importedLibNamespaces, Entries.NAMESPACE)
            map(global.libNamespaces, Entries.NAMESPACE)
            map(global.stdNamespaces, Entries.NAMESPACE)
            val tags = global.functionTags
            val scores = global.scoreboards
            val parents = global.parent
            restores.add {
                global.functionTags = tags
                global.scoreboards = scores
                global.parent = parents
            }
            map(tags, Entries.TAG)
            map(scores, Entries.SCORE)
            list(parents, Items.SCOPE)
        }

        private fun namespace(target: Namespace) {
            check(target.javaClass == Namespace::class.java) { "Namespace journal cannot capture namespace ${target.javaClass.name}" }
            if (published.add(target)) publishedElements.add(target)
            retain(target, { it.namespace(target) }) {
                processorRegistry(target.templateProcessors)
                list(target.journalMacroDeclarations, Items.MACRO)
                scope(target.scope)
            }
        }

        /** Raw request records own their lists. Validate all roles before publishing or restoring. */
        private fun processorRegistry(registry: TemplateProcessorRegistry) {
            check(registry.javaClass == TemplateProcessorRegistry::class.java)
            val snapshot = previous?.processors?.get(registry)?.captureCurrent() ?: registry.checkpoint()
            check(snapshot.javaClass == TemplateProcessorRegistry.RawCheckpoint::class.java)
            fun owned(values: List<*>): List<*> {
                check(values.javaClass == ownedList) { "Namespace journal found an unsupported processor snapshot list" }
                return values
            }
            fun registration(value: Any?) {
                check(value?.javaClass == TemplateProcessorRegistration::class.java) { "Invalid template processor registration" }
                value as TemplateProcessorRegistration
                check(value.annotationName.startsWith("${registry.namespace}:")) { "Processor registration belongs to another namespace" }
                val type = value.processorClass
                check(top.mcfpp.mni.api.TemplateProcessor::class.java.isAssignableFrom(type))
                check(
                    !type.isInterface &&
                        !java.lang.reflect.Modifier.isAbstract(type.modifiers) &&
                        !type.isAnonymousClass &&
                        !type.isLocalClass &&
                        generateSequence<Class<*>>(type) { it.enclosingClass }.all { java.lang.reflect.Modifier.isPublic(it.modifiers) }
                )
                check(type.constructors.any { it.parameterCount == 0 }) { "Processor requires a public no-argument constructor" }
            }
            owned(snapshot.registrations).forEach(::registration)
            owned(snapshot.retainedRegistrations).forEach(::registration)
            owned(snapshot.retainedRequests).forEach { value ->
                check(value?.javaClass == TemplateProcessorRequest::class.java) { "Invalid template processor request" }
                value as TemplateProcessorRequest
                registration(value.registration)
                check(snapshot.retainedRegistrations.any { it === value.registration }) { "Unretained processor registration" }
                check(value.target.javaClass in processorTargets) { "Unsupported processor target ${value.target.javaClass.name}" }
                check(value.target.scope.javaClass == CompoundDataScope::class.java)
                check(value.sourceFile.javaClass == MCFPPFile::class.java)
                check(value.sourceFile.field.javaClass == FileScope::class.java)
                check(value.declarationSyntax.javaClass in processorSyntax && value.annotationSyntax.javaClass == P.AnnotationContext::class.java)
                check(value.order.javaClass == TemplateProcessorSourceOrder::class.java)
                check(value.order.file >= 0 && value.order.declaration >= 0 && value.order.annotation >= 0)
                owned(value.arguments).forEach { argument ->
                    check(argument is CompilerValue.Typed) { "Processor arguments require complete typed compiler values" }
                    requireCompilerIdentity(argument)
                }
            }
            owned(snapshot.requests).forEach { request ->
                check(snapshot.retainedRequests.any { it === request }) { "Unretained processor request" }
                check(request is TemplateProcessorRequest && snapshot.registrations.any { it === request.registration })
            }
            owned(snapshot.targets).forEach { check(it is DataTemplate && it.javaClass in processorTargets) }
            owned(snapshot.sourceFiles).forEach { check(it?.javaClass == MCFPPFile::class.java) }
            owned(snapshot.syntax).forEach { check(it is ParserRuleContext && (it.javaClass in processorSyntax || it.javaClass == P.AnnotationContext::class.java)) }
            processors[registry] = snapshot
            restores.add { snapshot.restore() }
            // Keep AST/file identities in the raw checkpoint, and publish only supported deep roles.
            snapshot.retainedRequests.forEach { request ->
                publish(request.target)
                publish(request.target.scope)
                request.arguments.forEach(::publish)
                val file = request.sourceFile
                if (publishedFiles.add(file)) publishedSourceFiles.add(file)
                scope(file.field)
                publish(file.topFunction)
            }
        }

        private fun scope(target: SimpleLibScope) {
            check(target.javaClass in scopeClasses) { "Namespace journal cannot capture scope ${target.javaClass.name}" }
            if (published.add(target)) publishedElements.add(target)
            retain(target, { it.scope(target) }) {
                val functions = target.functions
                val templates = target.template
                val generic = target.genericTemplate
                val enums = target.enums
                val objects = target.objects
                val annotations = target.annotations
                val aliases = target.journalTypeAliases
                val parents = target.parent
                restores.add {
                    target.functions = functions
                    target.template = templates
                    target.genericTemplate = generic
                    target.enums = enums
                    target.objects = objects
                    target.annotations = annotations
                    target.journalTypeAliases = aliases
                    target.parent = parents
                }
                map(target.vars, Entries.VARIABLE)
                map(functions, Entries.FUNCTIONS)
                map(templates, Entries.TEMPLATE)
                map(generic, Entries.GENERIC)
                map(annotations, Entries.ANNOTATION)
                map(aliases, Entries.ALIAS)
                list(enums, Items.ENUM)
                list(objects, Items.OBJECT)
                list(parents, Items.SCOPE)
                if (target is NamespaceScope) {
                    val files = target.journalFileFields
                    restores.add { target.journalFileFields = files }
                    list(files, Items.FILE)
                }
                if (target is FileScope) {
                    val slot = target.checkpointNamespaceField()
                    restores.add { slot.restore() }
                    slot.elements.forEach(::scope)
                    map(target.importField, Entries.SCOPE)
                    map(target.importedNamespaceField, Entries.SCOPE)
                }
            }
        }

        private fun tag(target: FunctionTag) {
            if (published.add(target)) publishedElements.add(target)
            retain(target, { it.tag(target) }) {
                val namespace = target.namespace
                val identifier = target.identifier
                val functions = target.functions
                restores.add {
                    target.namespace = namespace
                    target.identifier = identifier
                    target.functions = functions
                }
                list(functions, Items.FUNCTION)
            }
        }

        private fun checkList(target: List<*>) {
            check(
                target.javaClass == ArrayList::class.java ||
                    target.javaClass == java.util.LinkedList::class.java ||
                    target.javaClass == fixedList ||
                    target.javaClass in immutableLists
            ) {
                "Namespace journal cannot capture list ${target.javaClass.name}"
            }
        }

        private fun list(target: List<*>, kind: Items) {
            checkList(target)
            target.forEach { item ->
                check(
                    when (kind) {
                        Items.FUNCTION -> item is Function
                        Items.ENUM -> item is Enum
                        Items.OBJECT -> item is CompoundData
                        Items.SCOPE -> item == null || item is IScope
                        Items.FILE -> item is FileScope
                        Items.TYPE -> item is MCFPPType
                        Items.MACRO -> item is MacroFunctionInfo
                    }
                ) { "Namespace journal found an unsupported $kind list element" }
            }
            retain(target, { it.list(target, kind) }) {
                val values = target.toList()
                if (target.javaClass !in immutableLists) {
                    val restore = listRestoration(target, values, fixedSize = target.javaClass == fixedList)
                    if (kind == Items.TYPE) keyRestores.add(restore) else restores.add(restore)
                }
                values.forEach(::follow)
            }
        }

        private fun map(target: MutableMap<*, *>, kind: Entries) {
            check(target.javaClass in mapClasses) { "Namespace journal cannot capture map ${target.javaClass.name}" }
            // Save entries without constructing another hash table: generic keys may contain mutable lists.
            val values = target.entries.map { entry ->
                val key = entry.key
                val value = entry.value
                if (kind == Entries.GENERIC) {
                    check(key is Pair<*, *> && key.first is String && key.second is List<*>) {
                        "Namespace journal found an unsupported generic key"
                    }
                    val arguments = key.second as List<*>
                    checkList(arguments)
                    arguments.forEach { check(it is MCFPPType) { "Namespace journal found an unsupported generic type" } }
                    arguments.forEach { safeType(it as MCFPPType) }
                } else check(key is String) { "Namespace journal found a non-string registration key" }
                check(
                    when (kind) {
                        Entries.NAMESPACE -> value is Namespace
                        Entries.TAG -> value is FunctionTag
                        Entries.SCORE -> value is SbObject
                        Entries.VARIABLE -> value is Var<*>
                        Entries.FUNCTIONS -> value is ArrayList<*>
                        Entries.TEMPLATE -> value is DataTemplate
                        Entries.GENERIC -> value is GenericDataTemplate
                        Entries.ALIAS -> value is MCFPPType
                        Entries.ANNOTATION -> value is Class<*> && Annotation::class.java.isAssignableFrom(value)
                        Entries.SCOPE -> value is NamespaceScope
                    }
                ) { "Namespace journal found an unsupported $kind registration" }
                key to value
            }
            retain(target, { it.map(target, kind) }) {
                val restore = mapRestoration(target, values)
                restores.add {
                    if (kind == Entries.GENERIC) values.forEach { (key, _) ->
                        ((key as Pair<*, *>).second as List<*>).forEach { safeType(it as MCFPPType) }
                    }
                    restore()
                }
                values.forEach { (key, value) ->
                    if (kind == Entries.GENERIC) list((key as Pair<*, *>).second as List<*>, Items.TYPE)
                    if (kind == Entries.FUNCTIONS) list(value as List<*>, Items.FUNCTION) else follow(value)
                }
            }
        }

        /** Only hash known compiler implementations, after checking every nested input to their getters. */
        private fun safeType(type: MCFPPType, active: MutableSet<MCFPPType> = Collections.newSetFromMap(IdentityHashMap<MCFPPType, Boolean>())) {
            check(type.javaClass in hashTypes) { "Namespace journal cannot hash type ${type.javaClass.name}" }
            check(active.add(type)) { "Namespace journal cannot hash a cyclic generic type" }
            try {
                when (type) {
                    is MCFPPObjectType -> type.fields.forEach { safeType(it.type, active) }
                    is MCFPPLiteralType -> safeType(type.primitive, active)
                    is MCFPPIntersectionType -> type.components.forEach { safeType(it, active) }
                }
                if (type is MCFPPTypeWithGeneric) {
                    val generic = type.generic
                    checkList(generic)
                    (generic as List<*>).forEach {
                        check(it is MCFPPType)
                        safeType(it, active)
                    }
                }
                if (type is MCFPPUnionType) (type.types as Array<*>).forEach {
                    check(it is MCFPPType)
                    safeType(it, active)
                }
                if (type is MCFPPEntityType) type.types?.let {
                    checkList(it)
                    check((it as List<*>).all { item -> item is String })
                }
                requireCompilerIdentity(type.typeId)
            } finally {
                active.remove(type)
            }
        }
    }
}
