package top.mcfpp.syntax;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.Token;
import top.mcfpp.antlr.mcfppLexer;

/** Converts between a source identifier token and the name it denotes. */
public final class IdentifierSyntax {
    private IdentifierSyntax() {}

    public static String canonicalName(String sourceSpelling) {
        int length = sourceSpelling.length();
        return length >= 2 && sourceSpelling.charAt(0) == '`' && sourceSpelling.charAt(length - 1) == '`'
                ? sourceSpelling.substring(1, length - 1) : sourceSpelling;
    }

    public static boolean isRepresentable(String canonicalName) {
        return !canonicalName.isEmpty() && canonicalName.chars().noneMatch(c -> c == '`' || c == '\n' || c == '\r' || c == 0);
    }

    public static String sourceSpelling(String canonicalName) {
        if (!isRepresentable(canonicalName)) throw new IllegalArgumentException("Name cannot be represented as an identifier");
        int first = canonicalName.codePointAt(0);
        if ((first == '_' || Character.isLetter(first)) &&
                canonicalName.codePoints().allMatch(c -> c == '_' || Character.isLetterOrDigit(c))) {
            var lexer = new mcfppLexer(CharStreams.fromString(canonicalName));
            lexer.removeErrorListeners();
            if (lexer.nextToken().getType() == mcfppLexer.Identifier && lexer.nextToken().getType() == Token.EOF) {
                return canonicalName;
            }
        }
        return '`' + canonicalName + '`';
    }
}
