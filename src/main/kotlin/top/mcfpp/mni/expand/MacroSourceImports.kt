package top.mcfpp.mni.expand

import top.mcfpp.library.syntax.canonicalName

import top.mcfpp.library.syntax.lookupName
import org.antlr.v4.runtime.tree.ParseTree
import top.mcfpp.Project
import top.mcfpp.analysis.StructuredBindings
import top.mcfpp.io.MCFPPFile
import top.mcfpp.mni.api.SourceSpan
import top.mcfpp.model.function.Function
import top.mcfpp.antlr.mcfppParser as P

internal object MacroSourceImports {
    data class Import(val namespace: String, val name: String, val alias: String)

    fun aliases(caller: Function): List<Import> {
        val file = StructuredBindings.frame(caller).declarationFile ?: MCFPPFile.currFile
        val unit = Project.trees[file] as? P.CompilationUnitContext ?: return emptyList()
        return unit.importDeclaration().mapNotNull { declaration ->
            val marker = declaration.AS() ?: return@mapNotNull null
            val imported = declaration.importType()
            val name = imported.Identifier()?.canonicalName ?: imported.MAP()?.text ?: return@mapNotNull null
            val alias = top.mcfpp.syntax.IdentifierSyntax.canonicalName(declaration.getChild(declaration.children.indexOf(marker) + 1).text)
            Import(imported.namespacePath().text, name, alias)
        }
    }

    fun prepare(
        root: ParseTree, aliases: List<Import>, environment: CompilerSourceEnvironment
    ): BindingEnvironment {
        val byAlias = aliases.groupBy(Import::alias).mapValues { (_, imports) ->
            imports.flatMap { imported ->
                environment.macros.namespaces[imported.namespace]?.find(imported.name).orEmpty()
                    .filter { it.receiverType == null }
                    .map { SourceFunction(it.identifier, it.reference) }
            }.distinctBy { it.declarationIdentity }
        }.filterValues { it.isNotEmpty() }
        val calls = linkedMapOf<SourceSpan, List<SourceFunction>>()
        fun visit(node: ParseTree) {
            if (node is P.FunctionCallContext && node.parent?.parent !is P.SelectorContext &&
                !StructuredBindings.isBound(node.namespaceID())) {
                byAlias[node.namespaceID().lookupName]?.let { candidates ->
                    calls[StructuredSourceFacts.span(node, environment.binding.sourceFile)] = candidates
                }
            }
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        visit(root)
        return environment.binding.withFrozenCalls(byAlias.values.flatten(), calls, byAlias)
    }
}
