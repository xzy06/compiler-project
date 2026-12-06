parser grammar Splc;
options { tokenVocab=SplLexer; }
program: globalDef* EOF;
globalDef: structDef | functionDef | globalVarDef;
structDef: STRUCT Identifier LBRACE fieldDef* RBRACE SEMI;
fieldDef: variableDecl SEMI;
globalVarDef: variableDecl SEMI;
functionDef: type Identifier LPAREN parameterList? RPAREN block;
parameterList: parameter (COMMA parameter)*;
parameter: variableDecl;
type: INT | STRUCT Identifier;
variableDecl: type Identifier arrayDimension*;
arrayDimension: LBRACK Number RBRACK;
block: LBRACE statement* RBRACE;
statement: block | localVarDef | ifStatement | whileStatement | returnStatement | expressionStatement;
localVarDef: variableDecl (ASSIGN expression)? SEMI;
ifStatement: IF LPAREN expression RPAREN block (ELSE block)?;
whileStatement: WHILE LPAREN expression RPAREN block;
returnStatement: RETURN expression SEMI;
expressionStatement: expression SEMI;
argumentList: expression (COMMA expression)*;
expression
 : Number                                                   # numberExpr
 | Identifier LPAREN argumentList? RPAREN                    # callExpr
 | Identifier                                               # identifierExpr
 | LPAREN expression RPAREN                                 # parenExpr
 | expression LBRACK expression RBRACK                      # indexExpr
 | expression DOT Identifier                                # fieldExpr
 | <assoc=right> expression op=POW expression               # powerExpr
 | op=(PLUS | MINUS | NOT) expression                       # unaryExpr
 | expression op=(MUL | DIV | MOD) expression               # multiplicativeExpr
 | expression op=(PLUS | MINUS) expression                  # additiveExpr
 | expression op=(LT | LE | GT | GE) expression             # relationalExpr
 | expression op=(EQ | NEQ) expression                      # equalityExpr
 | expression op=AND expression                             # andExpr
 | expression op=OR expression                              # orExpr
 | <assoc=right> expression op=ASSIGN expression            # assignmentExpr
 ;
