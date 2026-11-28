package top.mcfpp.doc

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONWriter
import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.ProjectConfig
import top.mcfpp.compile
import top.mcfpp.antlr.mcfppParser.NativeFuncDeclarationContext
import top.mcfpp.library.compiler.LibraryExporter
import top.mcfpp.library.compiler.LibraryIdentity
import top.mcfpp.library.model.*
import top.mcfpp.library.syntax.DeclarationReference
import top.mcfpp.library.syntax.PackageKey
import top.mcfpp.model.Member
import top.mcfpp.model.function.NativeFunction
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import java.nio.file.Files
import java.nio.file.Path

/** Builds the reference inventory from the same declarations the compiler exports to the stdlib. */
object StdlibApiDocs {
    private data class Origin(val file: String, val line: Int)
    private data class Source(val origin: Origin, val declaration: SourceDocumentDeclaration)
    private data class Entry(val symbol: DocumentationSymbol, val provider: String?, val origin: Origin?,
                             val sourceSignature: String? = null, val construction: String? = null)

    @JvmStatic
    fun main(args: Array<String>) {
        val root = Path.of(args[0]).toAbsolutePath().normalize()
        val output = Path.of(args[1])
        val version = args[2]
        val target = args[3]
        Files.createDirectories(output.parent)
        CompileSettings.ignoreStdLib = true
        CompileSettings.isLib = true
        compile(ProjectConfig(version = target, rootNamespace = "mcfpp", root = root, name = "stdlib",
            sourcePath = root.resolve("src/main/mcfpp"), dataPath = root.resolve("src/main/resources/datapack/stdlib/data"),
            targetPath = output.parent.resolve("stdlib-work"), copyImport = false, noDatapack = true, noMcLib = true))
        check(Project.errorCount == 0) { "Standard library compilation failed for $target" }
        val identity = LibraryIdentity(PackageKey("top.mcfpp:stdlib", version), "main")
        val model = LibraryExporter.capture(LibraryExporter.snapshotCurrentProject(identity, LibraryTarget(target)))
        val packageId = "top.mcfpp:stdlib@$version/main"
        val sources = Project.journalState().sourceFiles.flatMap { file ->
            val path = root.relativize(file.toPath().toAbsolutePath().normalize()).joinToString("/")
            file.documentation.declarations.map { declaration ->
                Triple(file.namespace.identifier, declaration.owner, declaration.name) to
                    Source(Origin(path, declaration.syntax.start.line), declaration)
            }
        }.groupBy({ it.first }, { it.second })
        val entries = mutableListOf<Entry>()
        LibraryDocumentation(model, listOf(model)).symbols { record, symbol ->
            if (symbol.access == "private" || symbol.kind == "namespace" || symbol.namespace.endsWith(".internal")) return@symbols
            val owner = record.common.owner?.let(model.declarations::declaration) as? CompoundDeclaration
            if (record is ConstructorDeclaration && owner != null &&
                (owner.category == CompoundCategory.OBJECT || owner.common.flags and DeclarationFlags.ABSTRACT != 0L)) return@symbols
            val provider = binding(record, model)?.let { "${it.ownerClass}#${it.method}" }
            val declarations = sources[Triple(symbol.namespace, symbol.owner, symbol.name)].orEmpty()
            val source = declarations.singleOrNull { candidate ->
                val native = candidate.declaration.syntax as? NativeFuncDeclarationContext
                native != null && provider != null && native.javaRefer().text == provider.replace('#', '.')
            } ?: declarations.singleOrNull { candidate ->
                candidate.declaration.kind == symbol.kind &&
                    candidate.declaration.parameters.map { it.type } == symbol.parameters.map { it.type } &&
                    candidate.declaration.readonly.size == symbol.readonlyParameters.size
            }
            val construction = when {
                record is ConstructorDeclaration && symbol.namespace == "mcfpp.minecraft.entity" -> "entity"
                record.common.flags and DeclarationFlags.IMPLICIT_FACTORY != 0L -> "defaults"
                else -> null
            }
            entries += Entry(symbol, provider, source?.origin, source?.declaration?.signature, construction)
        }
        val parameter = MCFPPGenericParamType("T", arrayListOf(MCFPPBaseType.Any))
        val builtins = MCFPPType.builtinTypesById().values.filter {
            it !is MCFPPEntityType || it == MCFPPEntityType.NormalSelector
        } + listOf(
            MCFPPListType(parameter), MCFPPDictType(parameter), MCFPPMapType(parameter),
            MCFPPImmutableListType(parameter), MCFPPNBTRefType(parameter),
        )
        for (type in builtins.distinctBy { it.typeId }.filter { it.isValueType }) {
            val owner = type.simpleName.substringBefore('<')
            val functions = type.instanceData.scope.functions.values.flatten().filterIsInstance<NativeFunction>()
            for (function in functions.filter { it.accessModifier in setOf(Member.AccessModifier.PUBLIC, Member.AccessModifier.PROTECTED) }) {
                entries += builtin(function, owner, packageId)
            }
        }
        GlobalScope.stdNamespaces["mcfpp.lang"]?.scope?.getTemplate("DataObject")?.scope?.functions
            ?.values?.flatten()?.filterIsInstance<NativeFunction>()?.forEach { entries += builtin(it, "DataObject", packageId) }
        val sorted = entries.distinctBy { it.symbol.id }.sortedWith(compareBy({ it.symbol.namespace }, { it.symbol.owner ?: "" }, { it.symbol.name }, { it.symbol.signature }))
        val data = mapOf("target" to target, "entries" to sorted)
        Files.writeString(output, JSON.toJSONString(data, JSONWriter.Feature.PrettyFormat) + "\n")
        println("Exported ${sorted.size} stdlib declarations for $target to $output")
    }

    private fun binding(record: LibraryDeclaration, model: LibraryModel): NativeBinding? = when (record) {
        is FunctionDeclaration -> record.native
        is MacroDeclaration -> record.binding.native
        is OperatorDeclaration -> ((record.implementation as? DeclarationReference.Local)
            ?.let { model.declarations.declaration(it.target) } as? FunctionDeclaration)?.native
        else -> null
    }

    private fun builtin(function: NativeFunction, owner: String, packageId: String): Entry {
        val parameters = function.normalParams.map { DocumentationParameter(it.identifier, displayType(it.type)) }
        val readonly = function.readOnlyParams.map { DocumentationParameter(it.identifier, displayType(it.type)) }
        val namespace = "mcfpp.lang"
        val name = function.identifier
        val result = displayType(function.returnType)
        val angle = if (readonly.isEmpty()) "" else readonly.joinToString(", ", "<", ">") { "${it.name}: ${it.type}" }
        val arguments = parameters.joinToString(", ") { "${it.name}: ${it.type}" }
        val signature = "func $name$angle($arguments): $result"
        val id = DocumentationExport.symbolId(packageId, namespace, owner, name, "native", parameters, readonly, null)
        val symbol = DocumentationSymbol(id, packageId, namespace, name, "native", owner, signature,
            function.accessModifier.name.lowercase(), function.document.markdown, function.document.exportTags(),
            parameters, readonly, result, null, null)
        return Entry(symbol, "${function.javaMethod.declaringClass.name}#${function.javaMethod.name}", null)
    }

    private fun displayType(type: MCFPPType): String = when (type) {
        is MCFPPListType, is MCFPPImmutableListType, is MCFPPDictType, is MCFPPMapType ->
            type.typeName + (type as MCFPPTypeWithGeneric).generic.joinToString(", ", "<", ">", transform = ::displayType)
        else -> type.typeName
    }
}
