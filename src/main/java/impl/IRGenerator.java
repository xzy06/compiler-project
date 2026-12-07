package impl;

import generated.Splc;
import generated.SplLexer;
import java.util.*;

/** 将 SPL 语法树翻译成 LLVM IR。LLVM 19 的 ptr 不携带所指对象的类型。 */
public final class IRGenerator {
    private sealed interface Ty permits IntTy, ArrayTy, StructTy {
        String ir();
    }

    private record IntTy() implements Ty {
        public String ir() {
            return "i32";
        }
    }

    private record ArrayTy(Ty element, int count) implements Ty {
        public String ir() {
            return "[" + count + " x " + element.ir() + "]";
        }
    }

    private static final class StructTy implements Ty {
        final String name;
        final List<String> names = new ArrayList<>();
        final List<Ty> fields = new ArrayList<>();

        StructTy(String n) {
            name = n;
        }

        public String ir() {
            return "%struct." + name;
        }

        int field(String n) {
            int i = names.indexOf(n);
            if (i < 0) fail("unknown field " + n);
            return i;
        }
    }

    // Var 记录对象类型和地址，Val 记录表达式求值后的类型和操作数。
    private record Var(Ty type, String ptr) {}

    private record Fun(Ty result, List<Ty> parameters, String llvmName) {}

    private record Val(Ty type, String value) {}

    private final IntTy INT = new IntTy();
    private final StringBuilder declarations = new StringBuilder(), body = new StringBuilder();
    private final Map<String, StructTy> structs = new LinkedHashMap<>();
    private final Map<String, Var> globals = new LinkedHashMap<>();
    private final Map<String, Fun> functions = new LinkedHashMap<>();
    private final Deque<Map<String, Var>> scopes = new ArrayDeque<>();
    private int temporary, label;
    private boolean terminated;
    private Ty returnType;

    public String generate(Splc.ProgramContext tree) {
        declarations.setLength(0);
        body.setLength(0);
        structs.clear();
        globals.clear();
        functions.clear();
        temporary = label = 0;
        // 先登记结构体名，再解析字段，最后登记全局变量和函数签名。
        registerStructNames(tree);
        defineStructs(tree);
        registerGlobalsAndFunctions(tree);
        emitTypeAndRuntimeDeclarations();
        for (Splc.GlobalDefContext g : tree.globalDef())
            if (g.functionDef() != null) function(g.functionDef());
        return declarations.toString() + body;
    }

    private void registerStructNames(Splc.ProgramContext p) {
        for (var g : p.globalDef())
            if (g.structDef() != null) {
                String n = g.structDef().Identifier().getText();
                if (structs.putIfAbsent(n, new StructTy(n)) != null) fail("duplicate struct " + n);
            }
    }

    // 字段名和类型按声明顺序一一对应，位置就是 LLVM 字段索引。
    private void defineStructs(Splc.ProgramContext p) {
        for (var g : p.globalDef())
            if (g.structDef() != null) {
                var c = g.structDef();
                StructTy s = structs.get(c.Identifier().getText());
                for (var f : c.fieldDef()) {
                    var d = f.variableDecl();
                    String n = d.Identifier().getText();
                    if (s.names.contains(n)) fail("duplicate field " + n);
                    s.names.add(n);
                    s.fields.add(typeOf(d));
                }
            }
    }

    private void registerGlobalsAndFunctions(Splc.ProgramContext p) {
        for (var g : p.globalDef()) {
            if (g.globalVarDef() != null) {
                var d = g.globalVarDef().variableDecl();
                String n = d.Identifier().getText();
                if (globals.containsKey(n) || functions.containsKey(n))
                    fail("duplicate global " + n);
                Ty t = typeOf(d);
                globals.put(n, new Var(t, "@" + n));
                declarations
                        .append("@")
                        .append(n)
                        .append(" = global ")
                        .append(t.ir())
                        .append(" zeroinitializer\n");
            } else if (g.functionDef() != null) {
                var f = g.functionDef();
                String n = f.Identifier().getText();
                List<Ty> ps = new ArrayList<>();
                if (f.parameterList() != null)
                    for (var q : f.parameterList().parameter()) ps.add(typeOf(q.variableDecl()));
                if (functions.putIfAbsent(n, new Fun(typeOf(f.type()), ps, "@" + n)) != null
                        || globals.containsKey(n)) fail("duplicate function " + n);
            }
        }
    }

    // 这些外部函数由 Runtime 提供实现，此处生成 LLVM 声明。
    private void emitTypeAndRuntimeDeclarations() {
        for (StructTy s : structs.values()) {
            declarations.append(s.ir()).append(" = type { ");
            for (int i = 0; i < s.fields.size(); i++) {
                if (i > 0) declarations.append(", ");
                declarations.append(s.fields.get(i).ir());
            }
            declarations.append(" }\n");
        }
        declarations.append(
                "declare i32 @read()\ndeclare i32 @write(i32)\ndeclare i32 @__spl_pow(i32, i32)\n\n");
        functions.putIfAbsent("read", new Fun(INT, List.of(), "@read"));
        functions.putIfAbsent("write", new Fun(INT, List.of(INT), "@write"));
    }

    private void function(Splc.FunctionDefContext c) {
        String name = c.Identifier().getText();
        Fun fun = functions.get(name);
        returnType = fun.result;
        temporary = label = 0;
        scopes.clear();
        scopes.push(new HashMap<>());
        terminated = false;
        currentLabel = "entry";
        body.append("define ").append(fun.result.ir()).append(' ').append(fun.llvmName).append('(');
        List<Splc.ParameterContext> params =
                c.parameterList() == null ? List.of() : c.parameterList().parameter();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) body.append(", ");
            Ty t = fun.parameters.get(i);
            body.append(parameterIr(t)).append(" %arg").append(i);
        }
        body.append(") {\nentry:\n");
        for (int i = 0; i < params.size(); i++) {
            String n = params.get(i).variableDecl().Identifier().getText();
            Ty t = fun.parameters.get(i);
            // 数组形参沿用调用方地址，其余形参复制到当前函数的局部槽位。
            if (t instanceof ArrayTy) define(n, new Var(t, "%arg" + i));
            else {
                String p = tmp();
                line(p + " = alloca " + t.ir());
                line("store " + t.ir() + " %arg" + i + ", ptr " + p);
                define(n, new Var(t, p));
            }
        }
        block(c.block(), false);
        if (!terminated) line("ret " + returnType.ir() + " zeroinitializer");
        body.append("}\n\n");
        scopes.clear();
    }

    // 函数体最外层与形参共享作用域。进入嵌套块时才压入新作用域。
    private void block(Splc.BlockContext c, boolean nested) {
        if (nested) scopes.push(new HashMap<>());
        for (var s : c.statement()) {
            if (terminated) break;
            statement(s);
        }
        if (nested) scopes.pop();
    }

    private void statement(Splc.StatementContext s) {
        if (s.block() != null) block(s.block(), true);
        else if (s.localVarDef() != null) {
            var d = s.localVarDef().variableDecl();
            Ty t = typeOf(d);
            String p = tmp();
            line(p + " = alloca " + t.ir());
            define(d.Identifier().getText(), new Var(t, p));
            if (s.localVarDef().expression() != null) {
                Val v = value(s.localVarDef().expression());
                require(t, v.type);
                line("store " + t.ir() + " " + v.value + ", ptr " + p);
            } else line("store " + t.ir() + " zeroinitializer, ptr " + p);
        } else if (s.ifStatement() != null) ifStmt(s.ifStatement());
        else if (s.whileStatement() != null) whileStmt(s.whileStatement());
        else if (s.returnStatement() != null) {
            Val v = value(s.returnStatement().expression());
            require(returnType, v.type);
            line("ret " + returnType.ir() + " " + v.value);
            terminated = true;
        } else if (s.expressionStatement() != null) value(s.expressionStatement().expression());
    }

    // 可继续执行的分支跳到汇合块。以 return 结束的分支已经终结。
    private void ifStmt(Splc.IfStatementContext c) {
        Val cond = truth(value(c.expression()));
        String yes = lab("if.then"), no = lab("if.else"), end = lab("if.end");
        line(
                "br i1 "
                        + cond.value
                        + ", label %"
                        + yes
                        + ", label %"
                        + (c.ELSE() != null ? no : end));
        mark(yes);
        block(c.block(0), true);
        boolean yesTerm = terminated;
        if (!yesTerm) line("br label %" + end);
        boolean noTerm = false;
        if (c.ELSE() != null) {
            mark(no);
            block(c.block(1), true);
            noTerm = terminated;
            if (!noTerm) line("br label %" + end);
        }
        if (!(yesTerm && c.ELSE() != null && noTerm)) mark(end);
        else terminated = true;
    }

    // 循环体执行完回到条件块，所以每轮都会重新计算条件。
    private void whileStmt(Splc.WhileStatementContext c) {
        String test = lab("while.test"), loop = lab("while.body"), end = lab("while.end");
        line("br label %" + test);
        mark(test);
        Val cond = truth(value(c.expression()));
        line("br i1 " + cond.value + ", label %" + loop + ", label %" + end);
        mark(loop);
        block(c.block(), true);
        if (!terminated) line("br label %" + test);
        mark(end);
    }

    // 读取变量、字段和数组元素时先求地址，再用 load 取值。
    private Val value(Splc.ExpressionContext e) {
        if (e instanceof Splc.NumberExprContext x) return new Val(INT, x.Number().getText());
        if (e instanceof Splc.IdentifierExprContext) {
            Var v = lvalue(e);
            String r = tmp();
            line(r + " = load " + v.type.ir() + ", ptr " + v.ptr);
            return new Val(v.type, r);
        }
        if (e instanceof Splc.ParenExprContext x) return value(x.expression());
        if (e instanceof Splc.IndexExprContext || e instanceof Splc.FieldExprContext) {
            Var v = lvalue(e);
            String r = tmp();
            line(r + " = load " + v.type.ir() + ", ptr " + v.ptr);
            return new Val(v.type, r);
        }
        if (e instanceof Splc.CallExprContext x) return call(x);
        if (e instanceof Splc.AssignmentExprContext x) {
            Var dst = lvalue(x.expression(0));
            Val v = value(x.expression(1));
            require(dst.type, v.type);
            line("store " + dst.type.ir() + " " + v.value + ", ptr " + dst.ptr);
            return v;
        }
        if (e instanceof Splc.UnaryExprContext x) {
            Val a = value(x.expression());
            require(INT, a.type);
            int op = x.op.getType();
            if (op == SplLexer.PLUS) return a;
            if (op == SplLexer.MINUS) {
                String r = tmp();
                line(r + " = sub i32 0, " + a.value);
                return new Val(INT, r);
            }
            Val b = truth(a);
            String r = tmp();
            line(r + " = xor i1 " + b.value + ", true");
            String z = tmp();
            line(z + " = zext i1 " + r + " to i32");
            return new Val(INT, z);
        }
        if (e instanceof Splc.AndExprContext x)
            return logical(x.expression(0), x.expression(1), true);
        if (e instanceof Splc.OrExprContext x)
            return logical(x.expression(0), x.expression(1), false);
        List<Splc.ExpressionContext> es = e.getRuleContexts(Splc.ExpressionContext.class);
        Val a = value(es.get(0)), b = value(es.get(1));
        require(INT, a.type);
        require(INT, b.type);
        int op = e.getStart().getType();
        if (e instanceof Splc.PowerExprContext) return invokePow(a, b);
        if (e instanceof Splc.MultiplicativeExprContext x) op = x.op.getType();
        else if (e instanceof Splc.AdditiveExprContext x) op = x.op.getType();
        else if (e instanceof Splc.RelationalExprContext x) op = x.op.getType();
        else if (e instanceof Splc.EqualityExprContext x) op = x.op.getType();
        String inst =
                switch (op) {
                    case SplLexer.PLUS -> "add";
                    case SplLexer.MINUS -> "sub";
                    case SplLexer.MUL -> "mul";
                    case SplLexer.DIV -> "sdiv";
                    case SplLexer.MOD -> "srem";
                    default -> null;
                };
        if (inst != null) {
            String r = tmp();
            line(r + " = " + inst + " i32 " + a.value + ", " + b.value);
            return new Val(INT, r);
        }
        String pred =
                switch (op) {
                    case SplLexer.LT -> "slt";
                    case SplLexer.LE -> "sle";
                    case SplLexer.GT -> "sgt";
                    case SplLexer.GE -> "sge";
                    case SplLexer.EQ -> "eq";
                    case SplLexer.NEQ -> "ne";
                    default -> throw new IllegalStateException();
                };
        String q = tmp();
        line(q + " = icmp " + pred + " i32 " + a.value + ", " + b.value);
        String r = tmp();
        line(r + " = zext i1 " + q + " to i32");
        return new Val(INT, r);
    }

    private Val invokePow(Val a, Val b) {
        String r = tmp();
        line(r + " = call i32 @__spl_pow(i32 " + a.value + ", i32 " + b.value + ")");
        return new Val(INT, r);
    }

    private Val call(Splc.CallExprContext x) {
        String n = x.Identifier().getText();
        Fun f = functions.get(n);
        if (f == null) fail("unknown function " + n);
        List<Splc.ExpressionContext> as =
                x.argumentList() == null ? List.of() : x.argumentList().expression();
        if (as.size() != f.parameters.size()) fail("wrong argument count for " + n);
        List<String> actuals = new ArrayList<>();
        for (int i = 0; i < as.size(); i++) {
            Ty expected = f.parameters.get(i);
            if (expected instanceof ArrayTy) {
                Var v = lvalue(as.get(i));
                require(expected, v.type);
                actuals.add("ptr " + v.ptr);
            } else {
                Val v = value(as.get(i));
                require(expected, v.type);
                actuals.add(v.type.ir() + " " + v.value);
            }
        }
        String r = tmp(), args = "";
        for (int i = 0; i < actuals.size(); i++) {
            if (i > 0) args += ", ";
            args += actuals.get(i);
        }
        line(r + " = call " + f.result.ir() + " " + f.llvmName + "(" + args + ")");
        return new Val(f.result, r);
    }

    // 左操作数决定是否执行右侧。phi 按进入汇合块的路径选择结果。
    private Val logical(Splc.ExpressionContext left, Splc.ExpressionContext right, boolean and) {
        Val a = truth(value(left));
        String origin = currentLabel, rhs = lab("logic.rhs"), end = lab("logic.end");
        line(
                "br i1 "
                        + a.value
                        + ", label %"
                        + (and ? rhs : end)
                        + ", label %"
                        + (and ? end : rhs));
        mark(rhs);
        Val b = truth(value(right));
        String rhsBlock = currentLabel;
        line("br label %" + end);
        mark(end);
        String p = tmp();
        line(
                p
                        + " = phi i1 [ "
                        + (and ? "false" : "true")
                        + ", %"
                        + origin
                        + " ], [ "
                        + b.value
                        + ", %"
                        + rhsBlock
                        + " ]");
        String z = tmp();
        line(z + " = zext i1 " + p + " to i32");
        return new Val(INT, z);
    }

    private String currentLabel = "entry";

    // 逐层计算数组元素或结构体字段的地址，供后续 load 或 store 使用。
    private Var lvalue(Splc.ExpressionContext e) {
        if (e instanceof Splc.IdentifierExprContext x) {
            Var v = lookup(x.Identifier().getText());
            if (v == null) fail("unknown variable " + x.Identifier().getText());
            return v;
        }
        if (e instanceof Splc.ParenExprContext x) return lvalue(x.expression());
        if (e instanceof Splc.IndexExprContext x) {
            Var base = lvalue(x.expression(0));
            if (!(base.type instanceof ArrayTy)) fail("indexing non-array");
            ArrayTy a = (ArrayTy) base.type;
            Val i = value(x.expression(1));
            require(INT, i.type);
            String p = tmp();
            line(
                    p
                            + " = getelementptr inbounds "
                            + a.ir()
                            + ", ptr "
                            + base.ptr
                            + ", i32 0, i32 "
                            + i.value);
            return new Var(a.element, p);
        }
        if (e instanceof Splc.FieldExprContext x) {
            Var base = lvalue(x.expression());
            if (!(base.type instanceof StructTy)) fail("field access on non-struct");
            StructTy s = (StructTy) base.type;
            int i = s.field(x.Identifier().getText());
            String p = tmp();
            line(
                    p
                            + " = getelementptr inbounds "
                            + s.ir()
                            + ", ptr "
                            + base.ptr
                            + ", i32 0, i32 "
                            + i);
            return new Var(s.fields.get(i), p);
        }
        fail("expression is not assignable");
        return null;
    }

    private Val truth(Val v) {
        require(INT, v.type);
        String r = tmp();
        line(r + " = icmp ne i32 " + v.value + ", 0");
        return new Val(INT, r);
    }

    // 从最后一维往前构造数组类型。int a[2][3] 对应 [2 x [3 x i32]]。
    private Ty typeOf(Splc.VariableDeclContext d) {
        Ty t = typeOf(d.type());
        List<Splc.ArrayDimensionContext> ds = d.arrayDimension();
        for (int i = ds.size() - 1; i >= 0; i--)
            t = new ArrayTy(t, Integer.parseInt(ds.get(i).Number().getText()));
        return t;
    }

    private String parameterIr(Ty t) {
        return t instanceof ArrayTy ? "ptr" : t.ir();
    }

    private Ty typeOf(Splc.TypeContext t) {
        if (t.INT() != null) return INT;
        StructTy s = structs.get(t.Identifier().getText());
        if (s == null) fail("unknown struct " + t.Identifier().getText());
        return s;
    }

    private void define(String n, Var v) {
        if (scopes.peek().putIfAbsent(n, v) != null) fail("duplicate local " + n);
    }

    // 从最内层向外查找变量，最后再查全局变量。
    private Var lookup(String n) {
        for (var s : scopes) {
            Var v = s.get(n);
            if (v != null) return v;
        }
        return globals.get(n);
    }

    private void require(Ty a, Ty b) {
        if (!a.ir().equals(b.ir())) fail("type mismatch: " + a.ir() + " and " + b.ir());
    }

    private String tmp() {
        return "%t" + (temporary++);
    }

    private String lab(String p) {
        return p + "." + (label++);
    }

    private void line(String s) {
        body.append("  ").append(s).append('\n');
    }

    private void mark(String s) {
        body.append(s).append(":\n");
        currentLabel = s;
        terminated = false;
    }

    private static void fail(String s) {
        throw new IllegalArgumentException(s);
    }
}
// sed -i 's/\r$//' testcases/project5/in/*.in
// sed -i 's/\r$//' testcases/project5/out/*.out
// sed -i 's/\r$//' examples/*.stdout
// make test ANTLR_JAR=libs/antlr-4.13.2-complete.jar
// git config --global core.autocrlf input 提交文件时：将 CRLF 转换为 LF。检出文件时：不把 LF 转换成
// CRLF。--global：对当前用户以后操作的所有 Git 仓库生效。
// bash -c "$(sed 's/\r$//' scripts/handin.sh)" scripts/handin.sh
