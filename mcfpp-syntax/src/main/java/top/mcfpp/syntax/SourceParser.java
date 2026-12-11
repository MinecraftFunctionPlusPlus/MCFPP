package top.mcfpp.syntax;

import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import top.mcfpp.antlr.mcfppLexer;
import top.mcfpp.antlr.mcfppParser;

import java.util.ArrayList;
import java.util.List;

/** An entire source file, including diagnostics and source ranges usable by editor clients. */
public final class SourceParser {
    public enum Mode { STRICT, EDITOR }

    public record Problem(String code, String message, SourcePositions.Span span, SourcePositions.Span affected) {}
    public record Result(mcfppParser.CompilationUnitContext root, List<Token> tokens,
                         List<Problem> problems, SourcePositions positions) {}

    private SourceParser() {}

    public static Result parse(CommonTokenStream tokens, Mode mode) {
        var positions = new SourcePositions(tokens.getTokenSource().getInputStream().toString());
        var problems = new ArrayList<Problem>();
        var unparsedMethodBodies = new ArrayList<Token>();
        var parser = new mcfppParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offending, int line, int column,
                                    String message, RecognitionException exception) {
                Token token = offending instanceof Token t ? t : parser.getCurrentToken();
                var span = positions.span(token);
                var context = parser.getContext();
                if (context instanceof mcfppParser.TemplateFunctionDeclarationContext &&
                        token.getType() == mcfppLexer.LCURL && token.getTokenIndex() >= 0) {
                    unparsedMethodBodies.add(token);
                }
                var block = enclosingBlock(context);
                Token previous = previousBlockToken(tokens, token, block);
                if (previous != null) {
                    int insertion = positions.span(previous).end();
                    var anchor = new SourcePositions.Span(insertion, insertion);
                    problems.add(new Problem("missing-token", "Expected '}'", anchor,
                            new SourcePositions.Span(positions.span(block.getStart()).start(), insertion)));
                    return;
                }
                int start = context == null || context.getStart() == null
                        ? span.start() : positions.span(context.getStart()).start();
                if (exception instanceof NoViableAltException noAlternative) {
                    start = positions.span(noAlternative.getStartToken()).start();
                }
                var affected = new SourcePositions.Span(Math.min(start, span.start()), span.end());
                String code = token.getType() == mcfppLexer.InvalidCharacter ? "invalid-character"
                        : span.start() == span.end() && token.getType() != Token.EOF ? "missing-token" : "syntax";
                if (!message.equals("Expected a function body") ||
                        problems.stream().noneMatch(problem -> problem.span().equals(span))) {
                    problems.add(new Problem(code, SyntaxMessages.explain(parser, token, message, exception), span, affected));
                }
            }
        });
        var root = parse(parser, mode);
        var recovered = TemplateMethodRecovery.close(tokens, positions, unparsedMethodBodies);
        if (!recovered.isEmpty()) {
            problems.clear();
            parser.reset();
            root = parse(parser, mode);
            problems.addAll(recovered);
        }
        if (tokens.getTokenSource() instanceof mcfppLexer lexer) {
            for (var open : lexer.unterminatedConstructs()) {
                var opener = positions.span(open.opener());
                int end = positions.offset(open.end());
                problems.removeIf(problem -> problem.span().start() >= opener.start() &&
                        problem.span().start() <= end && (problem.affected().start() >= opener.start() ||
                        problem.message().equals("Expected '}'") && problem.span().end() == end));
                problems.add(new Problem("unterminated", "Expected " + open.expected(), opener,
                        new SourcePositions.Span(opener.start(), end)));
            }
        }
        return new Result(root, List.copyOf(tokens.getTokens()), List.copyOf(problems), positions);
    }

    private static mcfppParser.CurlBlockContext enclosingBlock(ParserRuleContext context) {
        while (context != null) {
            if (context instanceof mcfppParser.CurlBlockContext block) return block;
            context = context.getParent();
        }
        return null;
    }

    private static Token previousBlockToken(CommonTokenStream tokens, Token token, mcfppParser.CurlBlockContext block) {
        if (block == null || token.getTokenIndex() <= block.getStart().getTokenIndex()) return null;
        boolean declaration = switch (token.getType()) {
            case mcfppLexer.FUNCTION, mcfppLexer.INLINE, mcfppLexer.ENUM, mcfppLexer.NAMESPACE,
                 mcfppLexer.TYPEALIAS, mcfppLexer.PUBLIC, mcfppLexer.PRIVATE, mcfppLexer.PROTECTED,
                 mcfppLexer.OVERRIDE, mcfppLexer.CONSTRUCTOR, mcfppLexer.OPERATOR -> true;
            default -> false;
        };
        if (!declaration && token.getType() != Token.EOF) return null;
        int index = token.getTokenIndex() - 1;
        Token previous = tokens.get(index);
        while (previous.getType() == mcfppLexer.NL && index > block.getStart().getTokenIndex()) {
            previous = tokens.get(--index);
        }
        return !declaration || index < token.getTokenIndex() - 1 ? previous : null;
    }

    public static mcfppParser.CompilationUnitContext parse(mcfppParser parser, Mode mode) {
        var root = mode == Mode.EDITOR ? parseEditor(parser) : parseStrict(parser);
        for (var misplaced : root.misplacedTopStatement()) {
            parser.notifyErrorListeners(misplaced.getStart(),
                    "Move these top-level statements above the first function or type declaration, after the file header.", null);
        }
        return root;
    }

    private static mcfppParser.CompilationUnitContext parseEditor(mcfppParser parser) {
        parser.enableEditorRecovery();
        return parser.compilationUnit();
    }

    private static mcfppParser.CompilationUnitContext parseStrict(mcfppParser parser) {
        var strategy = parser.getErrorHandler();
        boolean recover = parser.isEditorRecovery();
        var mode = parser.getInterpreter().getPredictionMode();
        var listeners = List.copyOf(parser.getErrorListeners());
        parser.removeErrorListeners();
        parser.setEditorRecovery(false);
        parser.setErrorHandler(new BailErrorStrategy());
        parser.getInterpreter().setPredictionMode(PredictionMode.SLL);
        try {
            try {
                var root = parser.compilationUnit();
                if (parser.getCurrentToken().getType() == Token.EOF && parser.getNumberOfSyntaxErrors() == 0) return root;
            } catch (ParseCancellationException ignored) {
                // A second parse with full context distinguishes ambiguity from syntax errors.
            }
            parser.reset();
            parser.enableEditorRecovery();
            parser.setErrorHandler(strategy);
            parser.getInterpreter().setPredictionMode(PredictionMode.LL);
            listeners.forEach(parser::addErrorListener);
            return parser.compilationUnit();
        } finally {
            parser.setErrorHandler(strategy);
            parser.getInterpreter().setPredictionMode(mode);
            parser.setEditorRecovery(recover);
            parser.removeErrorListeners();
            listeners.forEach(parser::addErrorListener);
        }
    }
}
