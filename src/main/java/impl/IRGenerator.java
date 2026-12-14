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

    // Var 记录对象类型和存储地址（ptr），Val 记录表达式求值后的类型和 SSA 操作数。
    private record Var(Ty type, String ptr) {}

    private record Fun(Ty result, List<Ty> parameters, String llvmName) {}

    private record Val(Ty type, String value) {}

    private static final Map<Integer, String> ARITH_OPS = Map.of(
            SplLexer.PLUS, "add", SplLexer.MINUS, "sub", SplLexer.MUL, "mul",
            SplLexer.DIV, "sdiv", SplLexer.MOD, "srem");
    private static final Map<Integer, String> ICMP_PREDS = Map.of(
            SplLexer.LT, "slt", SplLexer.LE, "sle", SplLexer.GT, "sgt",
            SplLexer.GE, "sge", SplLexer.EQ, "eq", SplLexer.NEQ, "ne");
    private final IntTy INT = new IntTy();
    // declarations 放结构体/全局变量/外部函数声明；body 放函数定义；allocations 暂存当前函数所有 alloca。
    private final StringBuilder declarations = new StringBuilder(), body = new StringBuilder();
    private final StringBuilder allocations = new StringBuilder();
    private final Map<String, StructTy> structs = new LinkedHashMap<>();
    private final Map<String, Var> globals = new LinkedHashMap<>();
    private final Map<String, Fun> functions = new LinkedHashMap<>();
    // 词法作用域栈：栈顶为最内层局部作用域，查找时由内向外再查 globals。
    private final Deque<Map<String, Var>> scopes = new ArrayDeque<>();
    private int temporary, label;
    // terminated 标记当前基本块是否已出现 ret/br 等终结指令，避免生成死代码或无效 CFG。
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
            List<String> fs = s.fields.stream().map(Ty::ir).toList();
            declarations.append(s.ir()).append(" = type { ").append(String.join(", ", fs)).append(" }\n");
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
        allocations.setLength(0);
        body.append("define ").append(fun.result.ir()).append(' ').append(fun.llvmName).append('(');
        List<Splc.ParameterContext> params =
                c.parameterList() == null ? List.of() : c.parameterList().parameter();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) body.append(", ");
            Ty t = fun.parameters.get(i);
            body.append(parameterIr(t)).append(" %arg").append(i);
        }
        body.append(") {\nentry:\n");
        // 记录 entry 块起始位置，函数体生成完后将所有 alloca 统一插到此处，避免循环内重复分配栈空间。
        int entryStart = body.length();
        for (int i = 0; i < params.size(); i++) {
            String n = params.get(i).variableDecl().Identifier().getText();
            Ty t = fun.parameters.get(i);
            // 数组形参按地址传递直接复用 %arg；int 和 struct 按值传递，需复制到局部槽位。
            if (t instanceof ArrayTy) define(n, new Var(t, "%arg" + i));
            else {
                String p = allocate(t);
                line("store " + t.ir() + " %arg" + i + ", ptr " + p);
                define(n, new Var(t, p));
            }
        }
        block(c.block(), false);
        // 若函数控制流未在所有路径显式 return，补一条默认 ret 保证每个基本块都有终结指令。
        if (!terminated) line("ret " + returnType.ir() + " zeroinitializer");
        body.insert(entryStart, allocations);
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
            String p = allocate(t);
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

    // 可继续执行的分支跳到汇合块。以 return 结束的分支已经终结，不再追加 br。
    private void ifStmt(Splc.IfStatementContext c) {
        Val cond = truth(value(c.expression()));
        String yes = lab("if.then"), no = lab("if.else"), end = lab("if.end");
        line("br i1 %s, label %%%s, label %%%s".formatted(cond.value, yes, c.ELSE() != null ? no : end));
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
        // 只有存在 else 且两个分支均已终结时，汇合块才不可达，否则创建 end 块继续生成后续语句。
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
            Var v = address(e, true);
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
            // 返回右值本身以支持链式/嵌套赋值（如 a = b = 1）。
            return v;
        }
        if (e instanceof Splc.UnaryExprContext x) {
            Val a = value(x.expression());
            require(INT, a.type);
            int op = x.op.getType();
            if (op == SplLexer.PLUS) return a;
            if (op == SplLexer.MINUS) {
                Integer constant = integerConstant(a);
                if (constant != null) {
                    return new Val(INT, Integer.toString(-constant));
                }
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
        if (e instanceof Splc.PowerExprContext) {
            String r = tmp();
            line(r + " = call i32 @__spl_pow(i32 " + a.value + ", i32 " + b.value + ")");
            return new Val(INT, r);
        }
        int op;
        if (e instanceof Splc.MultiplicativeExprContext x) op = x.op.getType();
        else if (e instanceof Splc.AdditiveExprContext x) op = x.op.getType();
        else if (e instanceof Splc.RelationalExprContext x) op = x.op.getType();
        else if (e instanceof Splc.EqualityExprContext x) op = x.op.getType();
        else throw new IllegalStateException();
        String inst = ARITH_OPS.get(op);
        if (inst != null) {
            Integer rightConstant = integerConstant(b);
            if (rightConstant != null) {
                Integer leftConstant = integerConstant(a);
                if (leftConstant != null) {
                    Integer folded = switch (op) {
                        case SplLexer.PLUS -> leftConstant + rightConstant;
                        case SplLexer.MINUS -> leftConstant - rightConstant;
                        case SplLexer.MUL -> leftConstant * rightConstant;
                        default -> null;
                    };
                    if (folded != null) {
                        return new Val(INT, Integer.toString(folded));
                    }
                }
                if ((op == SplLexer.DIV || op == SplLexer.MOD)
                        && rightConstant != 0 && rightConstant != -1) {
                    return constantDivision(a, rightConstant, op == SplLexer.MOD);
                }
            }
            String r = tmp();
            line("%s = %s i32 %s, %s".formatted(r, inst, a.value, b.value));
            return new Val(INT, r);
        }
        String q = tmp(), r = tmp();
        line("%s = icmp %s i32 %s, %s".formatted(q, ICMP_PREDS.get(op), a.value, b.value));
        line(r + " = zext i1 " + q + " to i32");
        return new Val(INT, r);
    }

    private Integer integerConstant(Val value) {
        // 变量或表达式产生的临时值以 % 开头。这里只折叠可直接表示的 i32 常量。
        if (value.value.startsWith("%")) {
            return null;
        }
        try {
            return Integer.valueOf(value.value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Val constantDivision(Val dividend, int divisor, boolean remainder) {
        long magnitude = Math.abs((long) divisor);
        if (magnitude == 1) {
            return remainder ? new Val(INT, "0") : dividend;
        }

        String operand = dividend.value;
        String sign = emitTemporary("ashr i32 " + operand + ", 31");
        String quotient;
        if ((magnitude & (magnitude - 1)) == 0) {
            // 算术右移会向下取整。给负数先加上 d - 1，使商向零截断。
            String bias = emitTemporary("and i32 " + sign + ", " + (magnitude - 1));
            String adjusted = emitTemporary("add i32 " + operand + ", " + bias);
            int shift = Long.numberOfTrailingZeros(magnitude);
            quotient = emitTemporary("ashr i32 " + adjusted + ", " + shift);
        } else {
            // k = 31 + ceil(log2(d))。用 ceil(2^k / d) 近似倒数，乘以被除数再除以 2^k，所得商的近似误差小于 1/d。
            // 对负数，算术右移得到的商还需加 1。减去符号掩码即可向零截断。
            int shift = 31 + Long.SIZE - Long.numberOfLeadingZeros(magnitude - 1);
            long scale = 1L << shift;
            long reciprocal = (scale + magnitude - 1) / magnitude;
            String wide = emitTemporary("sext i32 " + operand + " to i64");
            String product = emitTemporary("mul i64 " + wide + ", " + reciprocal);
            String shifted = emitTemporary("ashr i64 " + product + ", " + shift);
            String truncated = emitTemporary("trunc i64 " + shifted + " to i32");
            quotient = emitTemporary("sub i32 " + truncated + ", " + sign);
        }

        // 此时 quotient 针对正除数。余数用 x - q*d 还原，符号随被除数。
        if (remainder) {
            String product = emitTemporary("mul i32 " + quotient + ", " + magnitude);
            return new Val(INT, emitTemporary("sub i32 " + operand + ", " + product));
        }
        return new Val(INT, divisor < 0 ? emitTemporary("sub i32 0, " + quotient) : quotient);
    }

    private String emitTemporary(String instruction) {
        String result = tmp();
        line(result + " = " + instruction);
        return result;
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
                Var v = address(as.get(i), true);
                require(expected, v.type);
                actuals.add("ptr " + v.ptr);
            } else {
                Val v = value(as.get(i));
                require(expected, v.type);
                actuals.add(v.type.ir() + " " + v.value);
            }
        }
        String r = tmp();
        line("%s = call %s %s(%s)".formatted(r, f.result.ir(), f.llvmName, String.join(", ", actuals)));
        return new Val(f.result, r);
    }

    // 短路求值：左操作数决定是否跳转至 rhs。用 currentLabel 记录实际前驱块，以兼容嵌套 &&/|| 后 phi 的来源块匹配。
    private Val logical(Splc.ExpressionContext left, Splc.ExpressionContext right, boolean and) {
        Val a = truth(value(left));
        String origin = currentLabel, rhs = lab("logic.rhs"), end = lab("logic.end");
        line("br i1 %s, label %%%s, label %%%s".formatted(a.value, and ? rhs : end, and ? end : rhs));
        mark(rhs);
        Val b = truth(value(right));
        String rhsBlock = currentLabel;
        line("br label %" + end);
        mark(end);
        String p = tmp(), z = tmp();
        line("%s = phi i1 [ %s, %%%s ], [ %s, %%%s ]".formatted(p, !and, origin, b.value, rhsBlock));
        line(z + " = zext i1 " + p + " to i32");
        return new Val(INT, z);
    }

    private String currentLabel = "entry";

    // 赋值目标必须从变量出发，不能把物化后的临时对象当成左值。
    private Var lvalue(Splc.ExpressionContext e) {
        return address(e, false);
    }

    // 读取和数组传参可使用临时聚合对象的地址；普通变量仍使用原地址。
    private Var address(Splc.ExpressionContext e, boolean allowTemporary) {
        if (e instanceof Splc.IdentifierExprContext x) {
            Var v = lookup(x.Identifier().getText());
            if (v == null) fail("unknown variable " + x.Identifier().getText());
            return v;
        }
        if (e instanceof Splc.ParenExprContext x) return address(x.expression(), allowTemporary);
        if (e instanceof Splc.IndexExprContext x) {
            Var base = address(x.expression(0), allowTemporary);
            if (!(base.type instanceof ArrayTy)) fail("indexing non-array");
            ArrayTy a = (ArrayTy) base.type;
            Val i = value(x.expression(1));
            require(INT, i.type);
            String p = tmp();
            // GEP 第一个 0 解引用基址指针，第二个索引定位数组第 i 个元素。
            line("%s = getelementptr inbounds %s, ptr %s, i32 0, i32 %s".formatted(p, a.ir(), base.ptr, i.value));
            return new Var(a.element, p);
        }
        if (e instanceof Splc.FieldExprContext x) {
            Var base = address(x.expression(), allowTemporary);
            if (!(base.type instanceof StructTy)) fail("field access on non-struct");
            StructTy s = (StructTy) base.type;
            int i = s.field(x.Identifier().getText());
            String p = tmp();
            // GEP 第一个 0 解引用结构体指针，第二个索引按声明顺序定位字段。
            line("%s = getelementptr inbounds %s, ptr %s, i32 0, i32 %d".formatted(p, s.ir(), base.ptr, i));
            return new Var(s.fields.get(i), p);
        }
        // 读取成员或数组传参时，若基表达式是函数调用/赋值产生的临时结构体，先物化到临时栈槽再取址。
        if (allowTemporary && (e instanceof Splc.CallExprContext
                || e instanceof Splc.AssignmentExprContext)) {
            Val aggregate = value(e);
            if (!(aggregate.type instanceof StructTy)) fail("expected struct temporary");
            String p = allocate(aggregate.type);
            line("store " + aggregate.type.ir() + " " + aggregate.value + ", ptr " + p);
            return new Var(aggregate.type, p);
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

    // 固定大小的槽位只在函数入口分配；绑定和初始化仍在声明处执行。
    private String allocate(Ty type) {
        String p = tmp();
        allocations.append("  ").append(p).append(" = alloca ").append(type.ir()).append('\n');
        return p;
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
