package top.mcfpp.syntax;

import org.antlr.v4.runtime.FailedPredicateException;
import org.antlr.v4.runtime.InputMismatchException;
import org.antlr.v4.runtime.NoViableAltException;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Token;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.antlr.mcfppParser;

import java.util.Arrays;
import java.util.stream.Collectors;

import static top.mcfpp.antlr.mcfppParser.*;

final class SyntaxMessages {
    private SyntaxMessages() {}

    static String explain(mcfppParser parser, Token token, String original, RecognitionException exception) {
        if (token.getType() == mcfppLexer.InvalidCharacter) return "Invalid character " + display(token);
        boolean missing = original.startsWith("missing ");
        if (!missing && !original.startsWith("extraneous input ") &&
                !(exception instanceof InputMismatchException || exception instanceof NoViableAltException ||
                        exception instanceof FailedPredicateException)) {
            return original;
        }

        String unexpected = "Unexpected " + display(token);
        if (exception instanceof FailedPredicateException failure && "expressionBoundary()".equals(failure.getPredicate())) {
            return unexpected + ". Expected an expression";
        }
        if (!(exception instanceof NoViableAltException || exception instanceof FailedPredicateException)) {
            var expected = exception == null ? parser.getExpectedTokens() : exception.getExpectedTokens();
            if (expected != null && expected.size() > 0 && expected.size() <= 4) {
                String labels = Arrays.stream(expected.toArray()).mapToObj(SyntaxMessages::label)
                        .distinct().collect(Collectors.joining(" or "));
                return missing ? "Expected " + labels + " before " + display(token)
                        : unexpected + ". Expected " + labels;
            }
        }

        for (ParserRuleContext context = parser.getContext(); context != null; context = context.getParent()) {
            String construct = switch (context.getRuleIndex()) {
                case RULE_parameter, RULE_parameterList -> "a parameter list";
                case RULE_callArgument, RULE_callArgumentList, RULE_normalArgs -> "an argument list";
                case RULE_annotationArgs -> "annotation arguments";
                case RULE_expression -> "an expression";
                case RULE_type, RULE_typeBody -> "a type";
                case RULE_statement, RULE_statementExpression -> "a statement";
                case RULE_functionDeclarationPart -> "a function signature";
                case RULE_templateBody, RULE_templateMemberDeclaration -> "a template member list";
                case RULE_curlBlock -> "a block";
                default -> null;
            };
            if (construct != null) return unexpected + " while parsing " + construct;
        }
        return unexpected;
    }

    private static String label(int type) {
        return switch (type) {
            case Token.EOF -> "end of file";
            case mcfppLexer.NL -> "a line break";
            case mcfppLexer.Identifier -> "an identifier";
            case mcfppLexer.LineString -> "a string";
            case mcfppLexer.NBTInt -> "an integer";
            default -> {
                String literal = VOCABULARY.getLiteralName(type);
                yield literal == null ? VOCABULARY.getDisplayName(type) : literal;
            }
        };
    }

    private static String display(Token token) {
        if (token.getType() == Token.EOF || token.getType() == mcfppLexer.NL) return label(token.getType());
        String value = token.getText();
        if (value == null || value.isEmpty()) return label(token.getType());
        if (value.length() > 24) {
            int end = Character.isHighSurrogate(value.charAt(23)) ? 23 : 24;
            value = value.substring(0, end) + "…";
        }
        return "'" + value.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "'";
    }
}
