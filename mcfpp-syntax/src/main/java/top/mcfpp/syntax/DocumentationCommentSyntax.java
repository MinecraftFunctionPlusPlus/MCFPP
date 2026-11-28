package top.mcfpp.syntax;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Shared block tag syntax for the compiler and editors. Offsets refer to the supplied text. */
public final class DocumentationCommentSyntax {
    public static final List<String> TAG_NAMES = List.of(
            "param", "return", "throws", "receiver", "property", "constructor", "sample",
            "see", "since", "deprecated", "version", "author", "base", "context");
    private static final Pattern TAG = Pattern.compile("@([A-Za-z][A-Za-z0-9_-]*)(?:[ \\t]+(.*))?");

    private DocumentationCommentSyntax() {}

    public record Line(String text, int contentStart, boolean tagAllowed, String tag, String tagContent) {}

    /** Scan portable comment text or a source token containing consecutive /// lines. */
    public static List<Line> lines(String text, boolean source) {
        List<Line> result = new ArrayList<>();
        char fence = 0;
        int fenceSize = 0;
        int start = 0;
        while (start <= text.length()) {
            int end = start;
            while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') end++;
            int contentStart = start;
            boolean comment = !source;
            if (source) {
                int delimiter = start;
                while (delimiter < end && Character.isWhitespace(text.charAt(delimiter))) delimiter++;
                comment = delimiter + 3 <= end && text.startsWith("///", delimiter);
                if (comment) {
                    contentStart = delimiter + 3;
                    if (contentStart < end && text.charAt(contentStart) == ' ') contentStart++;
                }
            }
            String content = text.substring(contentStart, end);
            boolean tagAllowed = comment && fence == 0;
            var tag = tagAllowed && content.startsWith("@") ? TAG.matcher(content) : null;
            if (tag != null && tag.matches()) {
                result.add(new Line(content, contentStart, true, tag.group(1), tag.group(2) == null ? "" : tag.group(2)));
            } else {
                result.add(new Line(content, contentStart, tagAllowed, null, null));
            }
            if (comment) {
                String trimmed = content.stripLeading();
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    char marker = trimmed.charAt(0);
                    int count = 3;
                    while (count < trimmed.length() && trimmed.charAt(count) == marker) count++;
                    if (fence == 0) {
                        fence = marker;
                        fenceSize = count;
                    } else if (marker == fence && count >= fenceSize && trimmed.substring(count).isBlank()) {
                        fence = 0;
                    }
                }
            }
            if (end == text.length()) break;
            start = end + (text.charAt(end) == '\r' && end + 1 < text.length() && text.charAt(end + 1) == '\n' ? 2 : 1);
        }
        return result;
    }

    public static int tagPrefixStart(String comment, int caret) {
        for (Line line : lines(comment, true)) {
            int start = line.contentStart() + 1;
            int end = caret - line.contentStart();
            if (!line.tagAllowed() || !line.text().startsWith("@") || caret < start || end > line.text().length()) continue;
            for (int i = 1; i < end; i++) {
                char ch = line.text().charAt(i);
                boolean letter = ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z';
                if (!letter && (i == 1 || !(ch >= '0' && ch <= '9' || ch == '_' || ch == '-'))) return -1;
            }
            return start;
        }
        return -1;
    }
}
