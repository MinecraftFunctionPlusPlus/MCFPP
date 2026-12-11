package top.mcfpp.syntax;

import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.WritableToken;

import java.util.ArrayList;
import java.util.List;

import static top.mcfpp.antlr.mcfppLexer.*;

/** Recovers method bodies that prediction rejected before entering the optional block. */
final class TemplateMethodRecovery {
    private TemplateMethodRecovery() {}

    static List<SourceParser.Problem> close(CommonTokenStream stream, SourcePositions positions, List<Token> openers) {
        if (openers.isEmpty()) return List.of();
        List<Token> tokens = stream.getTokens();
        List<SourceParser.Problem> problems = new ArrayList<>();
        int earliestChange = tokens.size();
        for (Token opener : openers.reversed()) {
            int depth = 1;
            for (int index = opener.getTokenIndex() + 1; index < tokens.size(); index++) {
                Token token = tokens.get(index);
                if (token.getType() == RCURL && --depth == 0) break;
                if (token.getType() == LCURL || token.getType() == COMMAND_BLOCK_OPEN ||
                        token.getType() == MultiLineStrExprStart || token.getType() == OrgCommandExprStart) depth++;
                if (token.getType() != FUNCTION) continue;

                int end = index - 1;
                while (end > opener.getTokenIndex() && memberPrefix(tokens.get(end).getType())) end--;
                int insert = end + 1;
                if (insert == index || tokens.subList(insert, index).stream().noneMatch(t -> t.getType() == NL)) break;
                Token previous = tokens.get(end);
                int codePoint = previous.getStopIndex() + 1;
                for (int count = 0; count < depth; count++) {
                    CommonToken close = new CommonToken(previous);
                    close.setType(RCURL);
                    close.setText("}");
                    close.setStartIndex(codePoint);
                    close.setStopIndex(codePoint - 1);
                    tokens.add(insert, close);
                }
                var anchor = new SourcePositions.Span(positions.offset(codePoint), positions.offset(codePoint));
                problems.add(new SourceParser.Problem("missing-token", "Expected '}'", anchor,
                        new SourcePositions.Span(positions.span(opener).start(), anchor.end())));
                earliestChange = Math.min(earliestChange, insert);
                break;
            }
        }
        for (int index = earliestChange; index < tokens.size(); index++) {
            if (tokens.get(index) instanceof WritableToken token) token.setTokenIndex(index);
        }
        return problems;
    }

    private static boolean memberPrefix(int type) {
        return switch (type) {
            case NL, DOC_COMMENT, PUBLIC, PROTECTED, PRIVATE, ENTITY, OVERRIDE, ABSTRACT -> true;
            default -> false;
        };
    }
}
