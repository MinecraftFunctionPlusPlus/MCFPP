package top.mcfpp.syntax;

import java.util.List;
import top.mcfpp.antlr.mcfppParser;

/** The last bare expression is the result unless a semicolon terminates it. */
public final class LambdaBodySyntax {
    private LambdaBodySyntax() {}

    public static mcfppParser.ExpressionContext tail(mcfppParser.LambdaBodyContext body) {
        if (body == null) return null;
        var statements = body.statement();
        if (statements.isEmpty()) return null;
        var last = statements.getLast();
        var expression = last.statementExpression();
        if (expression == null || expression.assignmentOperator() != null) return null;
        var separators = body.separator();
        if (!separators.isEmpty()) {
            var end = separators.getLast();
            if (end.getStart().getTokenIndex() > last.getStop().getTokenIndex() && !end.SEMICOLON().isEmpty()) return null;
        }
        return expression.expression();
    }

    public static List<mcfppParser.StatementContext> statements(mcfppParser.LambdaBodyContext body) {
        var statements = body.statement();
        return tail(body) == null ? statements : statements.subList(0, statements.size() - 1);
    }
}
