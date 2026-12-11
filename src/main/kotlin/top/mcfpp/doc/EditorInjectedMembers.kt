package top.mcfpp.doc

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.Project
import top.mcfpp.annotations.EditorMemberDocumentation
import top.mcfpp.annotations.MNIFunction
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.language.VersionPreprocessor
import top.mcfpp.mni.NativeSignatureValidator
import top.mcfpp.model.compound.GenericDataTemplate
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.syntax.IdentifierSyntax
import java.nio.file.Files
import java.nio.file.Path

/** Generic templates receive @From members only when specialized. Export the provider headers once. */
internal object EditorInjectedMembers {
    fun members(root: Path, sources: EditorKotlinSources, alreadyExported: Set<String>): List<Map<String, Any>> =
        providers(root).filterNot { (template, _) -> template.namespaceID in alreadyExported }.flatMap { (template, provider) ->
            val receiver = template.readOnlyParams.map { it.identifier }
            NativeSignatureValidator.methods(Class.forName(provider)).mapNotNull { method ->
                val signature = method.getAnnotation(MNIFunction::class.java) ?: return@mapNotNull null
                val source = sources.find(method)
                val docs = method.getAnnotation(EditorMemberDocumentation::class.java)
                linkedMapOf<String, Any>(
                    "caller" to template.namespaceID,
                    "namespace" to template.namespace,
                    "name" to signature.identifier.ifEmpty { method.name },
                    "receiverParameters" to receiver,
                    "typeParameters" to signature.genericType.filterNot { it in receiver },
                    "readOnlyParams" to signature.readOnlyParams.toList(),
                    "normalParams" to signature.normalParams.toList(),
                    "parameterNames" to signature.parameterNames.toList(),
                    "returnType" to signature.returnType,
                    "documentation" to (docs?.text ?: source?.documentation).orEmpty(),
                    "requiresConstantReceiver" to (docs?.requiresConstantReceiver == true),
                    "jvmBinding" to EditorValueMembersExporter.binding(method),
                ).apply {
                    source?.let { put("implementation", EditorValueMembersExporter.sourceLocation(it, method.name.length)) }
                }
            }
        }

    private fun providers(root: Path): List<Pair<GenericDataTemplate, String>> = Files.walk(root).use { files ->
        files.filter { it.toString().endsWith(".mcfpp") }.sorted().toList().flatMap { path ->
            val text = Files.readString(path)
            if ("@From" !in text) return@flatMap emptyList()
            val active = VersionPreprocessor.process(text, Project.config.version)
            val parser = mcfppParser(CommonTokenStream(mcfppLexer(CharStreams.fromString(active, path.toString()))))
            val unit = parser.compilationUnit()
            val namespace = unit.namespaceDeclaration()?.namespacePath()?.text
                ?: (listOf("mcfpp") + root.relativize(path).parent?.map(Path::toString).orEmpty()).joinToString(".")
            buildList {
                val pending = mutableListOf<String>()
                for (item in unit.typeDeclaration()) {
                    val declaration = item.declarations() ?: continue
                    val annotation = declaration.annotation()
                    if (annotation != null) {
                        if (annotation.id.text == "From") {
                            annotation.annotationArgs()?.expressionList()?.expression()?.singleOrNull()?.text
                                ?.removeSurrounding("\"")?.let(pending::add)
                        }
                        continue
                    }
                    val name = declaration.templateDeclaration()?.compoundDeclaration()?.declarationName()
                    if (pending.isNotEmpty() && name?.readOnlyParams() != null) {
                        val template = GlobalScope.getCanonicalTemplate(namespace, IdentifierSyntax.canonicalName(name.classWithoutNamespace().text))
                            as? GenericDataTemplate
                        if (template != null) pending.forEach { add(template to it) }
                    }
                    pending.clear()
                }
            }
        }
    }
}
