package top.mcfpp.syntax;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;

import java.util.Arrays;

/** Converts ANTLR code point offsets to UTF-16 offsets in its actual input. */
public final class SourcePositions {
    public record Span(int start, int end) {}
    public record Point(int line, int column) {}

    private final int length;
    private final int[] lineStarts;
    private final int[] codePointOffsets;

    public SourcePositions(String text) {
        length = text.length();
        int lineCount = 1;
        int supplementary = 0;
        for (int i = 0; i < length; i++) {
            if (text.charAt(i) == '\n') lineCount++;
            if (Character.isHighSurrogate(text.charAt(i)) && i + 1 < length &&
                    Character.isLowSurrogate(text.charAt(i + 1))) {
                supplementary++;
                i++;
            }
        }
        lineStarts = new int[lineCount];
        codePointOffsets = supplementary == 0 ? null : new int[length - supplementary + 1];
        int line = 1;
        int codePoint = 0;
        for (int i = 0; i < length; ) {
            if (codePointOffsets != null) codePointOffsets[codePoint++] = i;
            if (text.charAt(i) == '\n') lineStarts[line++] = i + 1;
            i += Character.charCount(text.codePointAt(i));
        }
        if (codePointOffsets != null) codePointOffsets[codePoint] = length;
    }

    public int offset(int codePoint) {
        if (codePointOffsets == null) return Math.clamp(codePoint, 0, length);
        return codePointOffsets[Math.clamp(codePoint, 0, codePointOffsets.length - 1)];
    }

    public int codePointOffset(int utf16) {
        int bounded = Math.clamp(utf16, 0, length);
        if (codePointOffsets == null) return bounded;
        int index = Arrays.binarySearch(codePointOffsets, bounded);
        return index >= 0 ? index : -index - 2;
    }

    public Span span(Token token) {
        int start = offset(token.getStartIndex());
        return new Span(start, Math.max(start, offset(token.getStopIndex() + 1)));
    }

    public Span span(ParserRuleContext ctx) {
        int start = span(ctx.getStart()).start();
        return new Span(start, Math.max(start, ctx.getStop() == null ? start : span(ctx.getStop()).end()));
    }

    public Point point(int utf16) {
        int bounded = Math.clamp(utf16, 0, length);
        int line = Arrays.binarySearch(lineStarts, bounded);
        if (line < 0) line = -line - 2;
        return new Point(line, bounded - lineStarts[line]);
    }
}
