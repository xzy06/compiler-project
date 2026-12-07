parser grammar Splc;

options {
    tokenVocab = SplLexer;
}

// 顶层定义
program: globalDef* EOF;
globalDef
    : structDef
    | functionDef
    | globalVarDef
    ;
structDef: STRUCT Identifier LBRACE fieldDef* RBRACE SEMI;
fieldDef: variableDecl SEMI;
globalVarDef: variableDecl SEMI;

// 函数与形参
functionDef: type Identifier LPAREN parameterList? RPAREN block;
parameterList: parameter (COMMA parameter)*;
parameter: variableDecl;

// 类型与变量声明
type: INT | STRUCT Identifier;
variableDecl: type Identifier arrayDimension*;
arrayDimension: LBRACK Number RBRACK;

// 语句块与语句
block: LBRACE statement* RBRACE;
statement
    : block
    | localVarDef
    | ifStatement
    | whileStatement
    | returnStatement
    | expressionStatement
    ;
localVarDef: variableDecl (ASSIGN expression)? SEMI;
ifStatement: IF LPAREN expression RPAREN block (ELSE block)?;
whileStatement: WHILE LPAREN expression RPAREN block;
returnStatement: RETURN expression SEMI;
expressionStatement: expression SEMI;

// 函数调用的实参列表
argumentList: expression (COMMA expression)*;

// 分支标签生成对应的 Context 类。递归分支的顺序影响运算符优先级。
// op 保留匹配到的运算符。幂运算和赋值使用右结合。
expression
    : Number                                         # numberExpr
    | Identifier LPAREN argumentList? RPAREN         # callExpr
    | Identifier                                     # identifierExpr
    | LPAREN expression RPAREN                       # parenExpr
    | expression LBRACK expression RBRACK            # indexExpr
    | expression DOT Identifier                      # fieldExpr
    | <assoc=right> expression op=POW expression     # powerExpr
    | op=(PLUS | MINUS | NOT) expression             # unaryExpr
    | expression op=(MUL | DIV | MOD) expression     # multiplicativeExpr
    | expression op=(PLUS | MINUS) expression        # additiveExpr
    | expression op=(LT | LE | GT | GE) expression   # relationalExpr
    | expression op=(EQ | NEQ) expression            # equalityExpr
    | expression op=AND expression                   # andExpr
    | expression op=OR expression                    # orExpr
    | <assoc=right> expression op=ASSIGN expression  # assignmentExpr
    ;
