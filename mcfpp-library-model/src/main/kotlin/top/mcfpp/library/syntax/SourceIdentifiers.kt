package top.mcfpp.library.syntax

import org.antlr.v4.runtime.tree.TerminalNode
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.syntax.IdentifierSyntax

val TerminalNode.canonicalName: String
    get() = IdentifierSyntax.canonicalName(text)

val mcfppParser.ClassWithoutNamespaceContext.canonicalName: String
    get() = Identifier().canonicalName

val mcfppParser.ClassNameContext.canonicalLocalName: String
    get() = (listOf(classWithoutNamespace().canonicalName) + nestedClassName().map { it.Identifier().canonicalName }).joinToString(".")

/** Preserve the qualified spelling for consumers that resolve both namespace and name. */
val mcfppParser.NamespaceIDContext.lookupName: String
    get() = if (namespacePath() == null) Identifier()?.canonicalName?.takeUnless { ':' in it } ?: text else text
