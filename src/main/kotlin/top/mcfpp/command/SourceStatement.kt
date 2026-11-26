package top.mcfpp.command

import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.misc.Interval
import top.mcfpp.Project
import top.mcfpp.antlr.mcfppParser

internal object SourceStatement {
    val enabled get() = !Project.config.debugInfo && Project.config.commentLevel <= CommentLevel.INFO

    fun capture(context: ParserRuleContext): String? {
        if (!enabled) return null
        val start = context.start ?: return null
        val end = context.stop ?: return null
        val input = start.inputStream ?: return null
        if (start.startIndex < 0 || end.stopIndex < start.startIndex) return null
        return input.getText(Interval.of(start.startIndex, end.stopIndex))
            .lineSequence().first().trim().takeIf(String::isNotEmpty)
    }

    fun current(): List<String> {
        if (!enabled) return emptyList()
        val statement = Project.ctx.firstOrNull {
            it is mcfppParser.StatementContext || it is mcfppParser.TopStatementContext
        } ?: return emptyList()
        return listOfNotNull(capture(statement))
    }
}
