package top.mcfpp.doc

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.Project
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.mni.expand.PreparedMacroParameter
import top.mcfpp.mni.expand.PreparedMacroType
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.syntax.DeclaredTypeSyntax
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.invariantSeparatorsPathString

/** Export the registered signatures and match them to the authored stdlib declarations. */
internal object EditorMacroMembers {
    fun members(root: Path, destination: Path, kotlinSources: EditorKotlinSources): List<Map<String, Any>> {
        val declarations = GlobalScope.stdNamespaces.values.flatMap { namespace ->
            val imported = top.mcfpp.mni.expand.PreparedNativeDirectory.current()?.memberMacros(namespace.identifier).orEmpty()
            (namespace.macroDeclarations().filter { it.receiverType != null } + imported).distinct().map { namespace.identifier to it }
        }
        if (declarations.isEmpty()) return emptyList()
        val providers = declarations.groupBy { (_, macro) -> "${macro.providerClass}.${macro.methodName}" }
        return Files.walk(root).use { files ->
            files.filter { it.toString().endsWith(".mcfpp") }.sorted().toList().flatMap { path ->
                val text = Files.readString(path)
                if (providers.keys.none(text::contains)) return@flatMap emptyList()
                val parser = mcfppParser(CommonTokenStream(mcfppLexer(CharStreams.fromString(text, path.toString()))))
                parser.compilationUnit().typeDeclaration().mapNotNull { declaration ->
                    val native = declaration.declarations()?.nativeFuncDeclaration() ?: return@mapNotNull null
                    val header = native.receiverNativeFunctionDeclarationPart() ?: return@mapNotNull null
                    val name = header.Identifier() ?: header.MAP()
                    val receiver = header.type().text
                    val parameters = header.functionParams().normalParams().parameterList()?.parameter().orEmpty()
                    val (namespace, descriptor) = providers[native.javaRefer().text]?.singleOrNull { (_, macro) ->
                        macro.identifier == name.text && compact(macro.receiverType.orEmpty()) == compact(receiver) &&
                            macro.parameters.map { compact(it.type) } == parameters.map { compact(it.type().text) }
                    } ?: return@mapNotNull null
                    val method = descriptor.method(Project.classLoader)
                    val implementation = kotlinSources.find(method)
                    val relative = root.relativize(path)
                    val target = destination.resolve(relative)
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING)
                    val receiverNames = buildSet {
                        DeclaredTypeSyntax.visitTokens(header.type()) { token ->
                            if (DeclaredTypeSyntax.isUnqualifiedReference(token)) add(token.text)
                        }
                    }
                    val receiverParameters = descriptor.genericParameters.filter { it in receiverNames }
                    linkedMapOf<String, Any>(
                        "caller" to receiver.substringBefore('<').trim(),
                        "receiverType" to receiver,
                        "name" to descriptor.identifier,
                        "namespace" to namespace,
                        "receiverParameters" to receiverParameters,
                        "typeParameters" to (descriptor.genericParameters - receiverParameters.toSet()),
                        "returnType" to descriptor.sourceReturnType,
                        "readOnlyParams" to emptyList<String>(),
                        "normalParams" to descriptor.parameters.map { it.type },
                        "parameterNames" to descriptor.parameters.map { it.name },
                        "macroParameters" to descriptor.prepare(method).parameters.map(::parameter),
                        "acceptsFunctionValues" to (method.declaringClass == top.mcfpp.mni.CollectionMacros::class.java),
                        "documentation" to descriptor.documentation.ifBlank { implementation?.documentation.orEmpty() },
                        "jvmBinding" to EditorValueMembersExporter.binding(method),
                        "declaration" to mapOf("path" to relative.invariantSeparatorsPathString, "line" to name.symbol.line - 1,
                            "column" to name.symbol.charPositionInLine, "length" to name.text.length)
                    ).apply {
                        implementation?.let { put("implementation", EditorValueMembersExporter.sourceLocation(it, method.name.length)) }
                    }
                }
            }
        }
    }

    private fun parameter(value: PreparedMacroParameter): Map<String, Any> = buildMap {
        put("name", value.name)
        put("type", spelling(value.type))
        put("mode", value.mode.name)
        put("callbackParameters", (value.type as? PreparedMacroType.Callback)?.signature?.parameters?.map(::parameter).orEmpty())
        value.resourceKind?.let { put("resourceKind", it) }
    }

    private fun spelling(type: PreparedMacroType): String = when (type) {
        is PreparedMacroType.Source -> type.expression
        is PreparedMacroType.Callback -> type.signature.parameters.joinToString(", ", "(", ")") { spelling(it.type) } +
            " -> " + spelling(type.signature.returnType)
    }

    private fun compact(type: String) = type.filterNot(Char::isWhitespace)
}
