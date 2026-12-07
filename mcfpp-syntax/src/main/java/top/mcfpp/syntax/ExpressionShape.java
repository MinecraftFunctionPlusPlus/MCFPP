package top.mcfpp.syntax;

import org.antlr.v4.runtime.tree.ParseTree;
import top.mcfpp.antlr.mcfppParser;

/** Looks through the precedence rules of an unadorned expression. */
public final class ExpressionShape {
    private ExpressionShape() {}

    public static mcfppParser.InlineLambdaContext inlineLambda(ParseTree expression) {
        ParseTree node = expression;
        while (node != null && !(node instanceof mcfppParser.PrimaryContext) && node.getChildCount() == 1) {
            node = node.getChild(0);
        }
        return node instanceof mcfppParser.PrimaryContext primary ? primary.inlineLambda() :
            node instanceof mcfppParser.InlineLambdaContext lambda ? lambda : null;
    }

    /** Returns the call that supplies the value of an expression, including a final member call. */
    public static mcfppParser.FunctionCallContext resultCall(ParseTree expression) {
        var result = resultSite(expression);
        if (result instanceof mcfppParser.FunctionCallContext call) return call;
        return result instanceof mcfppParser.SelectorContext selector && selector.SAFE_DOT() == null && selector.var() != null
            ? selector.var().functionCall() : null;
    }

    /** Returns the final member selector, including a receiver call with a trailing lambda. */
    public static mcfppParser.SelectorContext resultSelector(ParseTree expression) {
        return resultSite(expression) instanceof mcfppParser.SelectorContext selector ? selector : null;
    }

    private static ParseTree resultSite(ParseTree expression) {
        ParseTree node = expression;
        while (node != null) {
            if (node instanceof mcfppParser.FunctionCallContext call) return call;
            if (node instanceof mcfppParser.BucketExpressionContext group) {
                node = group.expression();
            } else if (node instanceof mcfppParser.VarWithSelectorContext chain && !chain.selector().isEmpty()) {
                return chain.selector().getLast();
            } else if (node instanceof mcfppParser.LambdaCallExpressionContext lambda && !lambda.selector().isEmpty()) {
                return lambda.selector().getLast();
            } else {
                node = node.getChildCount() == 1 ? node.getChild(0) : null;
            }
        }
        return null;
    }
}
