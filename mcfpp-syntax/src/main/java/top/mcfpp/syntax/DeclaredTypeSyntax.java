package top.mcfpp.syntax;

import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import top.mcfpp.antlr.mcfppParser;

import java.util.Map;
import java.util.function.Consumer;

/** Source type expressions used for inferred field signatures and declaration variance. */
public final class DeclaredTypeSyntax {
    private DeclaredTypeSyntax() {}

    /** A bare type name can refer to a readonly type parameter in the enclosing scope. */
    public static TerminalNode unqualifiedTypeName(mcfppParser.TypeBodyContext body) {
        if (body.Identifier() != null) return body.Identifier();
        var name = body.className();
        if (name == null || body.readOnlyArgs() != null || name.namespacePath() != null || !name.nestedClassName().isEmpty()) {
            return null;
        }
        return name.classWithoutNamespace().Identifier();
    }

    public static String substituteReadonlyArguments(ParseTree syntax, Map<String, String> arguments) {
        if (arguments.isEmpty()) return syntax.getText();
        var result = new StringBuilder();
        visitTokens(syntax, token -> {
            String text = token.getText();
            String actual = arguments.get(IdentifierSyntax.canonicalName(text));
            if (actual != null && isUnqualifiedReference(token)) result.append('(').append(actual).append(')');
            else result.append(text);
        });
        return result.toString();
    }

    public static void visitTokens(ParseTree node, Consumer<TerminalNode> visit) {
        if (node instanceof TerminalNode token) visit.accept(token);
        else for (int i = 0; i < node.getChildCount(); i++) visitTokens(node.getChild(i), visit);
    }

    public static boolean isUnqualifiedReference(TerminalNode token) {
        return switch (token.getParent()) {
            case mcfppParser.VarWithSuffixContext variable ->
                    token == variable.Identifier() && !(variable.getParent() instanceof mcfppParser.VarContext value
                            && value.getParent() instanceof mcfppParser.SelectorContext);
            case mcfppParser.TypeBodyContext body -> token == body.Identifier();
            case mcfppParser.ClassWithoutNamespaceContext simple ->
                    simple.getParent() instanceof mcfppParser.ClassNameContext name &&
                    name.getParent() instanceof mcfppParser.TypeBodyContext body && token == unqualifiedTypeName(body);
            default -> false;
        };
    }
}
