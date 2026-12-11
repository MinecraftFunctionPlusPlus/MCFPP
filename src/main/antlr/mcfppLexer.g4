lexer grammar mcfppLexer;

@members {
boolean afterNewline = true;
boolean afterMemberDot = false;

public record Unterminated(Token opener, int end, String expected) {}
private record OpenConstruct(Token opener, int depth, String expected) {}
private final java.util.ArrayDeque<OpenConstruct> openConstructs = new java.util.ArrayDeque<>();
private final java.util.ArrayList<Unterminated> unterminated = new java.util.ArrayList<>();

public java.util.List<Unterminated> unterminatedConstructs() {
    return java.util.List.copyOf(unterminated);
}

@Override
public void reset() {
    super.reset();
    afterNewline = true;
    afterMemberDot = false;
    openConstructs.clear();
    unterminated.clear();
}

private void trackConstruct(Token token) {
    int depth = _modeStack.size();
    while (!openConstructs.isEmpty() && openConstructs.peek().depth() > depth) {
        OpenConstruct closed = openConstructs.pop();
        if (token.getType() == NL && closed.opener().getType() == DOUBLE_QUOTE_OPEN) {
            unterminated.add(new Unterminated(closed.opener(), token.getStartIndex(), closed.expected()));
        }
    }
    String expected = switch (token.getType()) {
        case TRIPLE_QUOTE_OPEN -> "closing triple quotes";
        case DOUBLE_QUOTE_OPEN -> "a closing quote";
        case MultiLineStrExprStart, OrgCommandExprStart -> "'}' to close the interpolation";
        case COMMAND_BLOCK_OPEN -> "'}' to close the command block";
        default -> null;
    };
    if (expected != null) openConstructs.push(new OpenConstruct(token, depth, expected));
    if (token.getType() == Token.EOF && !openConstructs.isEmpty()) {
        OpenConstruct open = openConstructs.pop();
        unterminated.add(new Unterminated(open.opener(), token.getStartIndex(), open.expected()));
        openConstructs.clear();
    }
}

@Override
public Token nextToken() {
    // Command blocks use the existing command tokens. Supply the implicit slash
    // before each command line without consuming any of its text.
    if (_mode == CommandBlock) {
        while (_input.LA(1) == ' ' || _input.LA(1) == '\t' || _input.LA(1) == '\f') {
            getInterpreter().consume(_input);
        }
        int next = _input.LA(1);
        if (next != '/' && next != '}' && next != '\r' && next != '\n' && next != IntStream.EOF) {
            afterNewline = false;
            pushMode(OrgCommand);
            return _factory.create(_tokenFactorySourcePair, SLASH, "/", DEFAULT_TOKEN_CHANNEL,
                getCharIndex(), getCharIndex() - 1, getLine(), getCharPositionInLine());
        }
    }
    Token token = super.nextToken();
    if (!openConstructs.isEmpty() || token.getType() == TRIPLE_QUOTE_OPEN ||
        token.getType() == DOUBLE_QUOTE_OPEN || token.getType() == COMMAND_BLOCK_OPEN ||
        token.getType() == MultiLineStrExprStart || token.getType() == OrgCommandExprStart) trackConstruct(token);
    if (token.getType() != NL && token.getType() != WS) {
        afterNewline = false;
        if (token.getChannel() == DEFAULT_TOKEN_CHANNEL)
            afterMemberDot = token.getType() == DOT || token.getType() == SAFE_DOT;
    }
    return token;
}
}

//Base Character Set
RESERVED: '...' ;
DOT: '.' ;
COMMA: ',' ;
LPAREN: '(';
RPAREN: ')';
LSQUARE: '[';
RSQUARE: ']';
LCURL: '{' -> pushMode(DEFAULT_MODE);
RCURL: '}' {if (!_modeStack.isEmpty()) popMode();};
MULT: '*' ;
MOD: '%' ;
SLASH
    : '/' {if(afterNewline){afterNewline = false; pushMode(OrgCommand);}}
    ;
ADD: '+' ;
SUB: '-' ;
INCR: '++' ;
DECR: '--' ;
CONJ: '&&' ;
DISJ: '||' ;
EXCL: '!';
COLON: ':' ;
SEMICOLON: ';' ;
ASSIGNMENT: '=' ;
ADD_ASSIGNMENT: '+=' ;
SUB_ASSIGNMENT: '-=' ;
MULT_ASSIGNMENT: '*=' ;
DIV_ASSIGNMENT: '/=' ;
MOD_ASSIGNMENT: '%=' ;
RANGE: '..' ;
COLONCOLON: '::' ;
//DOUBLE_SEMICOLON: ';;' ;
HASH: '#' ;
AT: '@' ;
QUEST: '?' ;
SAFE_DOT: '?.' ;
ELVIS: '?:' ;
LANGLE: '<' ;
RANGLE: '>' ;
LE: '<=' ;
GE: '>=' ;
EXCL_EQ: '!=' ;
//EXCL_EQEQ: '!==' ;
EQEQ: '==' ;
//EQEQEQ: '===' ;
WVEQ: '~=';
SINGLE_QUOTE: '\'' ;
//RIGHT_SHIFT_ARITHMETIC:           '>>';
//LEFT_SHIFT_ARITHMETIC:            '<<';
//RIGHT_SHIFT_LOGICAL:              '>>>';
UNION:                         '&';
//BIT_X_OR:                         '^';
//BIT_OR:                          '|';
//LEFT_SHIFT_ARITHMETIC_ASSIGN:      '<<=';
//RIGHT_SHIFT_ARITHMETIC_ASSIGN:     '>>=';
//RIGHT_SHIFT_LOGICAL_ASSIGN:        '>>>=';
//BIT_AND_ASSIGN:                   '&=';
//BIT_XOR_ASSIGN:                   '^=';
//BIT_OR_ASSIGN:                    '|=';
PIPE: '|';
TRIPLE_QUOTE_OPEN: '"""' -> pushMode(MultiLineString) ;

//KeyWords
THIS:'this';
SUPER:'super';
IF:'if';
ELSE:'else';
WHILE:'while';
FOR:'for';
DO:'do';
TRY:'try';
STORE:'store';
AS:'as';
IS:'is';
FROM:'from';
EXECUTE:'execute';
CONTEXT:'context';

BREAK:'break';
CONTINUE:'continue';
RETURN:'return';

EXTENDS:'extends';
NATIVE:'native';
CONCRETE:'concrete';
FINAL:'final';

PUBLIC:'public';
PROTECTED:'protected';
PRIVATE:'private';

OVERRIDE: 'override';
ABSTRACT: 'abstract';
IMPL: 'impl';

CONST:'const';
EXTERNAL:'external';
IMPORT: 'import';

INLINE:'inline';

OBJECT:'object';
DATA:'data' {!afterMemberDot}?;
FUNCTION:'func';
ENUM:'enum';
OPERATOR:'operator';
TYPEALIAS: 'typealias';
OUT: 'out';
IN: 'in';

CONSTRUCTOR:'constructor';
NEW:'new';

GLOBAL:'global';
VAR:'var';

GET:'get';
SET:'set';

NAMESPACE:  'namespace';
VEC:        'vec';
INT:        'int';
ENTITY:     'entity';
BOOL:       'bool';
BYTE:       'byte';
SHORT:      'short';
LONG:       'long';
FLOAT:      'float';
DOUBLE:     'double';
SELECTOR:   'selector';
STRING:     'string';
JTEXT:      'text';
NBT:        'nbt';
ANY:        'any';
VOID:       'void';
LIST:       'list';
IMMUTABLE_LIST: 'ImmutableList';
MAP:        'map';
DICT:       'dict';
TYPE:       'Type';
BYTEARRAY:  'ByteArray';
INTARRAY:   'IntArray';
LONGARRAY:  'LongArray';

TRUE:   'true';
FALSE:  'false';
NULL:   'null';

VecType: ('i' | 'f')? VEC DigitSequence;

//Identifiers
TargetSelector
    :   '@' ('a'|'r'|'p'|'s'|'e')
    ;

fragment DigitSequence: [0-9]+;
fragment HexDigit: [0-9a-fA-F];
fragment HexSequence: HexDigit+;
fragment OctalSequence: [0-7]+;

fragment DecimalConstant: DigitSequence;
fragment HexadecimalConstant: '0x' HexSequence;
fragment OctalConstant: '0' | '0' OctalSequence;
fragment FractionalConstant: DigitSequence DOT DigitSequence;

fragment ExponentPart
    :   [eE] (ADD|SUB)? DigitSequence;

fragment IntConstant : DecimalConstant|HexadecimalConstant|OctalConstant;

Identifier
    : [\p{L}_] [\p{L}\p{Nd}_]*
    | '`' ~[`\r\n\u0000]+ '`'
  ;

NBT_BYTE_ARRAY_BEGIN: '[B;';
NBT_INT_ARRAY_BEGIN: '[I;';
NBT_LONG_ARRAY_BEGIN: '[L;';

fragment NBTByteSuffix: [bB];
fragment NBTShortSuffix: [sS];
fragment NBTLongSuffix: [lL];
fragment NBTFloatSuffix: [fF];
fragment NBTDoubleSuffix: [dD];

NBTByte: IntConstant NBTByteSuffix;
NBTShort: IntConstant NBTShortSuffix;
NBTInt: IntConstant;
NBTLong: IntConstant NBTLongSuffix;
NBTFloat: (DigitSequence|FractionalConstant) ExponentPart? NBTFloatSuffix? ;
NBTDouble: (DigitSequence|FractionalConstant) ExponentPart? NBTDoubleSuffix;
NBTBool: BooleanConstant;

FloatConstant
    : DigitSequence NBTFloatSuffix
    | FractionalConstant ExponentPart? NBTFloatSuffix?
    ;

RelativeValue
    :   ('~' | '^') (('+' | '-')? (IntConstant | FloatConstant))?
    ;

BooleanConstant
    :   TRUE
    |   FALSE
    ;

LineString
    : '"' ('\\' (["\\nrtbf] | 'u' HexDigit HexDigit HexDigit HexDigit | '${')
          | '$' {_input.LA(1) != '{'}? | ~["$\\\r\n])* '"'
    | '\'' ('\\' ['\\] | ~['\\\r\n])* '\''
    ;

NL
    :   ('\r'? '\n')+ {
            afterNewline = true;
            if (!_modeStack.isEmpty() && _modeStack.peek() == CommandBlock) popMode();
        }
    ;

WS  :  [ \t\u000C]+ -> skip
    ;

DOC_COMMENT
    :   '///' ~[\r\n]* ('\r'? '\n' [ \t]* '///' ~[\r\n]*)*
    ;

LINE_COMMENT
    :   '//' ~[\r\n]* -> skip
    ;

mode OrgCommand ;

OrgCommandText
    :   ~[$\r\n]+ | '$'
    ;

OrgCommandExprStart
    :   '${' -> pushMode(DEFAULT_MODE)
    ;

OrgCommandEnd
    :   ('\r'? '\n')+ {afterNewline = true;} -> type(NL), popMode
    ;

mode MultiLineString ;

TRIPLE_QUOTE_CLOSE
    : MultiLineStringQuote? '"""' -> popMode
    ;

MultiLineStringQuote
    : '"'+
    ;


MultiLineStrExprStart
    : '${' -> pushMode(DEFAULT_MODE)
    ;


MultiLineStrText
    :  ~('"' | '$')+ | '$'
    ;

mode DEFAULT_MODE;
ARROW: '->' ;

COMMAND_BLOCK_OPEN: '/{' -> pushMode(CommandBlock);

mode CommandBlock;
CommandBlockEnd: '}' -> type(RCURL), popMode;
CommandBlockNewline: ('\r'? '\n')+ {afterNewline = true;} -> type(NL);
CommandBlockStatement: '/' {afterNewline = false;} -> skip, pushMode(DEFAULT_MODE);

// Reuse interpolation content token kinds.
mode DEFAULT_MODE;
DOUBLE_QUOTE_OPEN: '"' -> pushMode(InterpolatedLineString);
// Keep invalid source characters visible to the parser and its diagnostic listener.
InvalidCharacter: .;

mode InterpolatedLineString;
DOUBLE_QUOTE_CLOSE: '"' -> popMode;
LineInterpolationStart: '${' -> type(MultiLineStrExprStart), pushMode(DEFAULT_MODE);
LineInterpolationEscape: '\\' (["\\] | '${') {setText(getText().substring(1));} -> type(MultiLineStrText);
LineInterpolationText: (~["$\\\r\n]+ | '$') -> type(MultiLineStrText);
LineInterpolationNewline: '\r'? '\n' {afterNewline = true;} -> type(NL), popMode;
InvalidLineInterpolationEscape: '\\';
