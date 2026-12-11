package top.mcfpp.antlr

import top.mcfpp.syntax.SourceParser

fun mcfppParser.parseCompilationUnit(): mcfppParser.CompilationUnitContext =
    SourceParser.parse(this, SourceParser.Mode.STRICT)
