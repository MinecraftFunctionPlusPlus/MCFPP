package top.mcfpp.doc

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.Project
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.model.Member
import top.mcfpp.model.compound.CompoundData
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.mni.expand.PreparedNativeDirectory
import top.mcfpp.mni.minecraft.GameRuleData
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPEntityRefType
import top.mcfpp.type.MCFPPEntityType
import top.mcfpp.type.MCFPPFunctionType
import top.mcfpp.type.MCFPPGenericParamType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPTypeWithGeneric
import top.mcfpp.type.TypeId
import java.nio.file.Files
import java.nio.file.Path
import java.lang.reflect.Method

/**
 * Exports registered builtin native members as a lightweight JSON resource
 * so editor tooling (LSP / IDE plugins) can inspect them without loading compiler runtime classes.
 */
object EditorValueMembersExporter {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "Usage: EditorValueMembersExporter <output-json-path> <kotlin-source-root>" }
        val output = Path.of(args[0])
        val kotlinRoot = Path.of(args[1])
        val sources = EditorKotlinSources(kotlinRoot, output.resolveSibling("kotlin-sources"))
        val catalogue = CompilationSession.runIsolated {
            Project.init()
            Project.prepareLibraryKernel()
            EditorAnnotations.writeBuiltins(output.resolveSibling("annotations.json"), kotlinRoot)
            Project.indexType()
            val element = MCFPPGenericParamType("E", arrayListOf(MCFPPBaseType.Any))
            val builtins = MCFPPType.builtinTypesById().values.associateBy { it.simpleName }
            val mapValue = MCFPPGenericParamType("V", arrayListOf(MCFPPBaseType.Any))
            val generics = MCFPPType.builtinGenericTypes(element) + ("map" to top.mcfpp.type.MCFPPMapType(mapValue))
            val ruleOwner = GameRuleData.OWNER
            val ruleTemplate = GlobalScope.getCanonicalTemplate("mcfpp.minecraft", "GameRule") as GenericDataTemplate
            val ruleParameter = ruleTemplate.readOnlyParams.single().identifier
            val rule = requireNotNull(ruleTemplate.compile(listOf(
                MCFPPTypeVar(MCFPPGenericParamType(ruleParameter, arrayListOf(MCFPPBaseType.Any)))
            )))
            Project.completePreparedTemplateDeclarations { listOf(rule) }
            val ruleType = rule.getType()
            val entityAliases = builtins.filterValues { it is MCFPPEntityType && it !== MCFPPEntityType.NormalSelector }
                .mapValues { MCFPPEntityType.NormalSelector.simpleName } + ("selector" to MCFPPEntityType.NormalSelector.simpleName)
            val entries = (builtins + generics + (ruleOwner to ruleType)).filterKeys { it !in entityAliases }.flatMap { (owner, type) ->
                // EntityRef inherits members from the actual entity template, resolved at its use site.
                if (type is MCFPPEntityRefType) emptyList() else {
                    val data = type.instanceData
                    val receiverParameters = when (owner) {
                        "map" -> listOf("V")
                        ruleOwner -> listOf(ruleParameter)
                        in generics -> listOf("E")
                        else -> emptyList()
                    }
                    val names = linkedSetOf<String>()
                    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CompoundData, Boolean>())
                    fun collect(scope: CompoundData) {
                        if (!seen.add(scope)) return
                        scope.scope.forEachFunction { names += it.identifier }
                        scope.parent.forEach(::collect)
                    }
                    collect(data)
                    names.flatMap { name ->
                        data.scope.getFunctionCandidates(name).filterIsInstance<NativeFunction>()
                            .filter { it.accessModifier == Member.AccessModifier.PUBLIC && !it.isStatic && !it.actualCallBody }
                            .map { native(owner, receiverParameters, it, sources) }
                    }
                }
            } + EditorInjectedMembers.members(kotlinRoot.resolveSibling("mcfpp"), sources, setOf(ruleOwner)) + EditorBuiltinCatalogs.members(sources) +
                EditorMacroMembers.members(kotlinRoot.resolveSibling("mcfpp"), output.resolveSibling("stdlib-sources"), sources)
            val linkedMethods = PreparedNativeDirectory.current()?.linkedMethods().orEmpty()
            val implementations = linkedMethods.mapNotNull { method ->
                sources.find(method)?.let { source ->
                    mapOf("binding" to binding(method), "source" to sourceLocation(source, method.name.length))
                }
            }
            val declarations = EditorNativeDeclarations.locations(
                kotlinRoot.resolveSibling("mcfpp"), output.resolveSibling("stdlib-sources"), linkedMethods)
            mapOf("formatVersion" to 2, "members" to entries, "receiverAliases" to entityAliases,
                "implementations" to implementations, "declarations" to declarations)
        }
        Files.createDirectories(output.parent)
        Files.write(output, JSON.toJSONBytes(catalogue, JSONWriter.Feature.PrettyFormat))
    }

    private fun native(owner: String, receiverParameters: List<String>, function: NativeFunction,
                       sources: EditorKotlinSources): Map<String, Any> {
        val method = function.javaMethod
        val annotation = method.getAnnotation(MNIFunction::class.java)
        val documentation = method.getAnnotation(EditorMemberDocumentation::class.java)
        val source = sources.find(method)
        val receiverTypeNames = if (owner == "map") mapOf("E" to "V") else emptyMap()
        fun sourceType(type: MCFPPType): String {
            if (type is MCFPPGenericParamType) return receiverTypeNames[type.identifier] ?: type.identifier
            if (type is MCFPPFunctionType) return type.formatSignature(::sourceType)
            if (type is MCFPPDataTemplateType && type.javaClass == MCFPPDataTemplateType::class.java) {
                return type.template.namespaceID
            }
            val constructor = (type.typeId as? TypeId.Applied)?.constructor as? TypeId.Builtin
            return if (constructor != null && type is MCFPPTypeWithGeneric) {
                type.generic.joinToString(", ", constructor.key + "<", ">", transform = ::sourceType)
            } else type.typeName
        }
        return linkedMapOf<String, Any>(
            "caller" to owner,
            "name" to function.identifier,
            "receiverParameters" to receiverParameters,
            "typeParameters" to annotation?.genericType.orEmpty().filter { name ->
                (receiverTypeNames[name] ?: name) !in receiverParameters
            },
            "returnType" to sourceType(function.returnType),
            "readOnlyParams" to function.readOnlyParams.map { sourceType(it.type) },
            "normalParams" to function.normalParams.map { sourceType(it.type) },
            "parameterNames" to function.normalParams.mapIndexed { index, parameter ->
                parameter.identifier.takeUnless { annotation != null && it == "p" + (index + function.readOnlyParams.size) }.orEmpty()
            },
            "documentation" to (documentation?.text ?: source?.documentation).orEmpty(),
            "requiresConstantReceiver" to (documentation?.requiresConstantReceiver == true),
            "compoundNbtOperands" to method.isAnnotationPresent(top.mcfpp.annotations.CompoundNbtOperands::class.java),
            "jvmBinding" to binding(method),
        ).apply {
            if (top.mcfpp.mni.ReferenceData.isReader(method)) put("inlineCallback", true)
            if (source != null) put("implementation", sourceLocation(source, method.name.length))
        }
    }

    internal fun binding(method: Method) = mapOf("owner" to method.declaringClass.name, "method" to method.name,
        "parameterTypes" to method.parameterTypes.map { it.name }, "returnType" to method.returnType.name)

    internal fun sourceLocation(source: EditorKotlinSources.Location, length: Int) =
        mapOf("path" to source.path, "line" to source.line, "column" to source.column, "length" to length)

}
