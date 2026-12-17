package impl;

import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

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
    private record DivisorParam(Splc.FunctionDefContext function, int index) {}
    private final Map<String, DivisorParam> divisors = new HashMap<>();
    private final Map<String, String> specialized = new LinkedHashMap<>();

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
    private final List<String> writeBack = new ArrayList<>();
    private record InlineStep(String name, Splc.ExpressionContext expression, boolean declaration) {}
    private record Guard(Splc.ExpressionContext test, Splc.ExpressionContext result) {}
    private record Inline(List<String> params, List<InlineStep> defs, List<Guard> guards,
                          Splc.ExpressionContext result, int selector, String literal,
                          Splc.ExpressionContext alternative, Splc.ExpressionContext condition, int cost) {
        Splc.ExpressionContext choose(List<Splc.ExpressionContext> args) {
            if (!guards.isEmpty()) return null;
            if (condition == null) return result;
            if (selector < 0) return null;
            var arg = args.get(selector);
            if (!(arg instanceof Splc.NumberExprContext)) return null;
            return literal.equals(arg.getText()) ? result : alternative;
        }
    }
    private final Map<String, Inline> inlineable = new HashMap<>();
    private final Map<String, Fun> functions = new LinkedHashMap<>();
    // 词法作用域栈：栈顶为最内层局部作用域，查找时由内向外再查 globals。
    private final Deque<Map<String, Var>> scopes = new ArrayDeque<>();
    private int temporary, label;
    // terminated 标记当前基本块是否已出现 ret/br 等终结指令，避免生成死代码或无效 CFG。
    private boolean terminated;
    private Ty returnType;
    private String tailFunction;
    private record Recurrence(Splc.ExpressionContext result, Splc.CallExprContext call,
                              Splc.ExpressionContext term, String op, boolean callFirst) {}
    private Recurrence recurrence;
    private String accumulator;
    private final List<List<String>> tailEdges = new ArrayList<>();
    // 局部 int 不可取址。用唯一的声明编号区分同名变量，记录当前路径上的 SSA 值。
    private Map<String, String> locals = new LinkedHashMap<>();
    // 只在同一基本块内按相同指针转发整数。任何写操作和调用都可能经别名改变内存。
    private final Map<String, String> memory = new HashMap<>();
    private final Map<String, List<Var>> parts = new HashMap<>();
    private final Map<String, Integer> maxIndex = new HashMap<>();
    private final Map<String, Set<String>> effects = new HashMap<>();
    private final Set<String> pureFunctions = new HashSet<>();
    private final Map<String, String> expressions = new HashMap<>();
    // 上界记录数学绝对值，只有不会发生 i32 回绕的乘加才能分配到宽乘法上。
    private record Product(String input, int factor) {}
    private record Sum(String left, String right) {}
    // 闭区间表示有符号 i32。可能回绕时放弃推断，不能把数学整数的上下界套到回绕结果。
    private record Range(long lo, long hi) {
        static final Range FULL = new Range(Integer.MIN_VALUE, Integer.MAX_VALUE);
        static final Range BOOL = new Range(0, 1);

        static Range checked(long lo, long hi) {
            return lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE ? FULL : new Range(lo, hi);
        }

        Range union(Range other) {
            return new Range(Math.min(lo, other.lo), Math.max(hi, other.hi));
        }

        long magnitude() { return Math.max(-lo, hi); }

        Range apply(String op, Range b) {
            return switch (op) {
                case "add" -> checked(lo + b.lo, hi + b.hi);
                case "sub" -> checked(lo - b.hi, hi - b.lo);
                case "mul" -> {
                    long x = lo * b.lo, y = lo * b.hi, z = hi * b.lo, w = hi * b.hi;
                    yield checked(Math.min(Math.min(x, y), Math.min(z, w)), Math.max(Math.max(x, y), Math.max(z, w)));
                }
                case "srem" -> {
                    long max = b.magnitude() - 1;
                    yield max < 0 ? FULL : new Range(Math.max(-max, Math.min(lo, 0)), Math.min(max, Math.max(hi, 0)));
                }
                case "sdiv" -> b.lo == b.hi && b.lo != 0
                        ? checked(Math.min(lo / b.lo, hi / b.lo), Math.max(lo / b.lo, hi / b.lo)) : FULL;
                default -> FULL;
            };
        }
    }
    private final Map<String, Range> ranges = new HashMap<>();
    private final Map<String, Product> products = new HashMap<>();
    private record ConstantOp(String input, int literal, boolean multiply) {}
    private final Map<String, ConstantOp> constantOps = new HashMap<>();
    private final Map<String, Sum> sums = new HashMap<>();
    private final Map<String, String> predicates = new HashMap<>();

    private boolean usesAffine, usesModAffine, usesCtlz;
    private int memoTables, batchTables;

    public String generate(Splc.ProgramContext tree) {
        usesAffine = usesModAffine = usesCtlz = false;
        memoTables = batchTables = 0;
        declarations.setLength(0);
        body.setLength(0);
        structs.clear();
        globals.clear();
        functions.clear();
        inlineable.clear();
        divisors.clear();
        specialized.clear();
        temporary = label = 0;
        // 先登记结构体名，再解析字段，最后登记全局变量和函数签名。
        registerStructNames(tree);
        defineStructs(tree);
        registerGlobalsAndFunctions(tree);
        emitTypeAndRuntimeDeclarations();
        summarize(tree);
        for (Splc.GlobalDefContext g : tree.globalDef())
            if (g.functionDef() != null) function(g.functionDef(), null);
        for (var entry : specialized.entrySet())
            function(divisors.get(entry.getKey()).function, entry.getValue());
        if (usesCtlz) declarations.append("declare i32 @llvm.ctlz.i32(i32, i1 immarg)\n");
        if (usesAffine) declarations.append(OptimizationIR.AFFINE);
        if (usesModAffine) declarations.append(OptimizationIR.MOD_AFFINE);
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
                declarations.append("@").append(n).append(" = global ").append(t.ir()).append(" zeroinitializer\n");
            } else if (g.functionDef() != null) {
                var f = g.functionDef();
                String n = f.Identifier().getText();
                List<Ty> ps = new ArrayList<>();
                if (f.parameterList() != null)
                    for (var q : f.parameterList().parameter()) ps.add(typeOf(q.variableDecl()));
                if (functions.putIfAbsent(n, new Fun(typeOf(f.type()), ps, "@" + n)) != null
                        || globals.containsKey(n)) fail("duplicate function " + n);
                if (functions.get(n).result == INT && ps.stream().allMatch(t -> t == INT || t instanceof ArrayTy))
                    registerInline(n, f);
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

    // 只缓存分支递归。排除全局访问、聚合对象、其他调用和 I/O。
    private int selfCalls(ParseTree node, String name) {
        if (node instanceof Splc.IdentifierExprContext id && globals.containsKey(id.getText())) return -1;
        if (node instanceof Splc.LocalVarDefContext local && typeOf(local.variableDecl()) != INT) return -1;
        int calls = 0;
        if (node instanceof Splc.CallExprContext call) {
            if (!call.Identifier().getText().equals(name)) return -1;
            calls++;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            int child = selfCalls(node.getChild(i), name);
            if (child < 0) return -1;
            calls += child;
        }
        return calls;
    }

    // 仅处理纯整数、单一自调用的加法或乘法。交换结合在 i32 回绕语义下成立。
    private Recurrence recurrence(ParseTree node, String name) {
        if (node instanceof Splc.ReturnStatementContext r) {
            var e = unparen(r.expression());
            String op;
            if (e instanceof Splc.AdditiveExprContext a && a.op.getType() == SplLexer.PLUS) op = "add";
            else if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL) op = "mul";
            else return null;
            var args = e.getRuleContexts(Splc.ExpressionContext.class);
            for (int j = 0; j < 2; j++)
                if (unparen(args.get(j)) instanceof Splc.CallExprContext call && name.equals(call.Identifier().getText()))
                    return new Recurrence(r.expression(), call, args.get(1 - j), op, j == 0);
        }
        for (int j = 0; j < node.getChildCount(); j++) {
            Recurrence found = recurrence(node.getChild(j), name);
            if (found != null) return found;
        }
        return null;
    }

    private void function(Splc.FunctionDefContext c, String divisor) {
        String name = c.Identifier().getText();
        Fun fun = functions.get(name);
        returnType = fun.result;
        temporary = label = 0;
        loops.clear();
        scopes.clear();
        scopes.push(new HashMap<>());
        terminated = false;
        locals.clear();
        parts.clear();
        maxIndex.clear();
        checkArrayUses(c.block());
        memory.clear();
        expressions.clear();
        predicates.clear();
        ranges.clear();
        products.clear();
        constantOps.clear();
        sums.clear();
        currentLabel = "entry";
        allocations.setLength(0);
        boolean intOnly = returnType == INT && fun.parameters.stream().allMatch(t -> t == INT);
        int calls = intOnly ? selfCalls(c.block(), name) : -1;
        recurrence = calls == 1 ? recurrence(c.block(), name) : null;
        tailFunction = intOnly && (recurrence != null || hasTailCall(c.block(), name)) ? name : null;
        int arity = fun.parameters.size();
        boolean memo = intOnly && tailFunction == null && arity > 0 && arity <= 3 && memoTables < 8
                && calls >= 2;
        if (memo) {
            memoTables++;
            declarations.append(OptimizationIR.memoized(name, arity));
        }
        body.append(memo || divisor != null ? "define internal " : "define ").append(fun.result.ir()).append(' ')
                .append(fun.llvmName).append(divisor != null ? ".const(" : memo ? ".impl(" : "(");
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
            // 数组形参按地址传递直接复用 %arg；int 直接绑定参数值，struct 复制到局部槽位。
            if (t instanceof ArrayTy) define(n, new Var(t, "%arg" + i));
            else if (t == INT) scalar(n, divisor != null && divisors.get(name).index == i ? divisor : "%arg" + i);
            else if (scalarSize(t) <= 16) {
                Var v = split(t);
                define(n, v);
                store(v, new Val(t, "%arg" + i));
            } else {
                String p = allocate(t);
                line("store " + t.ir() + " %arg" + i + ", ptr " + p);
                define(n, new Var(t, p));
            }
        }
        promoteGlobals(c.block());
        List<String> tailArgs = new ArrayList<>();
        tailEdges.clear();
        int tailHeader = 0;
        if (tailFunction != null) {
            line("br label %recur");
            mark("recur");
            tailHeader = body.length();
            for (var param : params) {
                Var v = lookup(param.variableDecl().Identifier().getText());
                String arg = tmp();
                tailArgs.add(arg);
                locals.put(v.ptr, arg);
            }
            if (recurrence != null) {
                accumulator = tmp();
                tailArgs.add(accumulator);
            }
        }
        block(c.block(), false);
        if (tailFunction != null) {
            StringBuilder prefix = new StringBuilder();
            for (int j = 0; j < tailArgs.size(); j++) {
                String seed = j < arity ? "%arg" + j : (recurrence.op.equals("add") ? "0" : "1");
                prefix.append("  ").append(tailArgs.get(j)).append(" = phi i32 [ ")
                        .append(seed).append(", %entry ]");
                for (var edge : tailEdges) prefix.append(", ").append(edge.get(j));
                prefix.append('\n');
            }
            body.insert(tailHeader, prefix);
        }
        // 若函数控制流未在所有路径显式 return，补一条默认 ret 保证每个基本块都有终结指令。
        if (!terminated) finishReturn("zeroinitializer");
        body.insert(entryStart, allocations);
        FlowOptimizer.optimize(body, entryStart, pureFunctions);
        removeUnused(entryStart);
        body.append("}\n\n");
        scopes.clear();
    }

    // 仅处理本生成器的 %t编号。从终结指令、写内存和调用出发逆向标记，保留跨块 phi 依赖。
    private static final java.util.regex.Pattern TEMP = java.util.regex.Pattern.compile("%t[0-9]+");

    private void removeUnused(int start) {
        String[] lines = body.substring(start).split("\n");
        Map<String, String> definitions = new HashMap<>();
        Deque<String> work = new ArrayDeque<>();
        for (String line : lines) {
            if (line.startsWith("  %t") && !line.contains(" = call "))
                definitions.put(line.substring(2, line.indexOf(" = ")), line);
            else work.push(line);
        }
        while (!work.isEmpty()) {
            var uses = TEMP.matcher(work.pop());
            while (uses.find()) {
                String definition = definitions.remove(uses.group());
                if (definition != null) work.push(definition);
            }
        }
        if (definitions.isEmpty()) return;
        body.setLength(start);
        for (String line : lines) {
            if (line.startsWith("  %t") && definitions.containsKey(line.substring(2, line.indexOf(" = ")))) continue;
            body.append(line).append('\n');
        }
    }

    // 函数体最外层与形参共享作用域。进入嵌套块时才压入新作用域。
    private void block(Splc.BlockContext c, boolean nested) {
        if (nested) scopes.push(new HashMap<>());
        for (var s : c.statement()) {
            if (terminated) break;
            statement(s);
        }
        if (nested) popScope();
    }

    private void popScope() {
        for (Var v : scopes.pop().values()) release(v);
    }

    private void release(Var v) {
        locals.remove(v.ptr);
        var fields = parts.remove(v.ptr);
        if (fields != null) fields.forEach(this::release);
    }

    // 只有全部使用都是直接常量下标时才能拆分数组。传址、动态下标、同名遮蔽都保守处理。
    private void checkArrayUses(ParseTree node) {
        if (node instanceof Splc.IdentifierExprContext id) {
            int index = Integer.MAX_VALUE;
            if (id.getParent() instanceof Splc.IndexExprContext item && item.expression(0) == id
                    && unparen(item.expression(1)) instanceof Splc.NumberExprContext n) {
                int value = Integer.parseUnsignedInt(n.getText());
                if (value >= 0) index = value;
            }
            maxIndex.merge(id.getText(), index, Math::max);
        }
        for (int j = 0; j < node.getChildCount(); j++) checkArrayUses(node.getChild(j));
    }

    // 仅拆分由整数构成的小结构体。含数组的对象可能传址，保留连续的内存布局。
    private int scalarSize(Ty type) {
        if (type == INT) return 1;
        if (!(type instanceof StructTy s)) return 17;
        int size = 0;
        for (Ty field : s.fields) {
            size += scalarSize(field);
            if (size > 16) break;
        }
        return Math.max(1, size);
    }

    private Var split(Ty type) {
        Var v = new Var(type, tmp());
        if (type == INT) locals.put(v.ptr, "0");
        else parts.put(v.ptr, ((StructTy) type).fields.stream().map(this::split).toList());
        return v;
    }

    private void scalar(String name, String initial) {
        String id = tmp();
        define(name, new Var(INT, id));
        locals.put(id, initial);
    }

    private boolean hasTailCall(ParseTree node, String name) {
        if (node instanceof Splc.ReturnStatementContext r)
            return r.expression() instanceof Splc.CallExprContext call && name.equals(call.Identifier().getText());
        for (int i = 0; i < node.getChildCount(); i++)
            if (hasTailCall(node.getChild(i), name)) return true;
        return false;
    }

    private void statement(Splc.StatementContext s) {
        if (s.block() != null) block(s.block(), true);
        else if (s.localVarDef() != null) local(s.localVarDef());
        else if (s.ifStatement() != null) ifStmt(s.ifStatement());
        else if (s.whileStatement() != null) whileStmt(s.whileStatement());
        else if (s.returnStatement() != null) emitReturn(s.returnStatement().expression());
        else if (s.expressionStatement() != null) value(s.expressionStatement().expression());
    }

    private void local(Splc.LocalVarDefContext def) {
        var d = def.variableDecl();
        String name = d.Identifier().getText();
        Ty type = typeOf(d);
        if (type == INT) scalar(name, "0");
        else if (type instanceof ArrayTy a && a.element == INT && a.count > 0 && a.count <= 16
                && def.expression() == null && maxIndex.getOrDefault(name, -1) < a.count) {
            Var array = new Var(type, tmp());
            List<Var> items = new ArrayList<>();
            for (int j = 0; j < a.count; j++) items.add(split(INT));
            parts.put(array.ptr, items);
            define(name, array);
            return;
        } else define(name, scalarSize(type) <= 16 ? split(type) : new Var(type, allocate(type)));
        Var dst = lookup(name);
        if (def.expression() != null) store(dst, value(def.expression()));
        else if (type != INT) store(dst, new Val(type, "zeroinitializer"));
    }

    private void store(Var dst, Val v) {
        require(dst.type, v.type);
        if (locals.containsKey(dst.ptr)) locals.put(dst.ptr, v.value);
        else if (parts.containsKey(dst.ptr)) {
            var fields = parts.get(dst.ptr);
            for (int j = 0; j < fields.size(); j++) {
                Var field = fields.get(j);
                String item = v.value.equals("zeroinitializer") ? (field.type == INT ? "0" : "zeroinitializer")
                        : pure("extractvalue " + v.type.ir() + " " + v.value + ", " + j);
                store(field, new Val(field.type, item));
            }
        } else {
            line("store " + dst.type.ir() + " " + v.value + ", ptr " + dst.ptr);
            if (dst.type == INT) memory.put(dst.ptr, v.value);
        }
    }

    // 调用图上迭代传播引用的全局名。局部同名遮蔽只会使分析更保守。
    private void collectEffects(ParseTree node, Set<String> used, Set<String> calls) {
        if (node instanceof Splc.CallExprContext call) calls.add(call.Identifier().getText());
        if (node instanceof Splc.IdentifierExprContext id && globals.containsKey(id.getText()))
            used.add(id.getText());
        for (int j = 0; j < node.getChildCount(); j++) collectEffects(node.getChild(j), used, calls);
    }

    // 一个短函数至多特化一个循环除数。其他调用仍然进入通用版本。
    private int loopDivisor(ParseTree node, List<Splc.ParameterContext> params, boolean inLoop) {
        if (inLoop && node instanceof Splc.MultiplicativeExprContext m && m.op.getType() != SplLexer.MUL
                && unparen(m.expression(1)) instanceof Splc.IdentifierExprContext id) {
            for (int i = 0; i < params.size(); i++)
                if (params.get(i).variableDecl().Identifier().getText().equals(id.getText())) return i;
        }
        for (int j = 0; j < node.getChildCount(); j++) {
            int found = loopDivisor(node.getChild(j), params, inLoop || node instanceof Splc.WhileStatementContext);
            if (found >= 0) return found;
        }
        return -1;
    }

    private void summarize(Splc.ProgramContext tree) {
        effects.clear();
        pureFunctions.clear();
        Map<String, Set<String>> calls = new HashMap<>();
        for (var g : tree.globalDef()) {
            var f = g.functionDef();
            if (f == null) continue;
            String name = f.Identifier().getText();
            Set<String> used = new HashSet<>(), callees = new HashSet<>();
            collectEffects(f.block(), used, callees);
            var sig = functions.get(name);
            if (sig.result != INT || sig.parameters.stream().anyMatch(t -> t != INT)) used.add("*");
            if (callees.isEmpty() && f.parameterList() != null && sig.result == INT
                    && f.getStop().getTokenIndex() - f.getStart().getTokenIndex() <= 160) {
                int pos = loopDivisor(f.block(), f.parameterList().parameter(), false);
                if (pos >= 0 && sig.parameters.get(pos) == INT) divisors.put(name, new DivisorParam(f, pos));
            }
            calls.put(name, callees);
            effects.put(name, used);
        }
        boolean changed;
        do {
            changed = false;
            for (String name : calls.keySet())
                for (String callee : calls.get(name))
                    changed |= effects.get(name).addAll(effects.getOrDefault(callee, Set.of("*")));
        } while (changed);
        effects.forEach((name, used) -> { if (used.isEmpty()) pureFunctions.add(name); });
    }

    // 只阻止被调函数可能观察到的全局整数提升，其他变量仍然可以进入 SSA。
    private void promoteGlobals(Splc.BlockContext block) {
        writeBack.clear();
        if (globals.isEmpty()) return;
        Set<String> used = new LinkedHashSet<>(), written = new HashSet<>(), calls = new HashSet<>();
        collectEffects(block, used, calls);
        for (String name : calls) used.removeAll(effects.getOrDefault(name, Set.of()));
        assignments(block, written);
        for (String name : used) {
            Var g = globals.get(name);
            if (g.type != INT || lookup(name) != g) continue;
            locals.put(g.ptr, load(g).value);
            if (written.contains(name)) writeBack.add(g.ptr);
        }
    }

    private void finishReturn(String result) {
        if (recurrence != null)
            result = calc(recurrence.op, accumulator, result.equals("zeroinitializer") ? "0" : result);
        for (String ptr : writeBack) line("store i32 " + locals.get(ptr) + ", ptr " + ptr);
        line("ret " + returnType.ir() + " " + result);
    }

    private void emitReturn(Splc.ExpressionContext result) {
        boolean combine = recurrence != null && result == recurrence.result;
        var expr = combine ? recurrence.call : result;
        if (expr instanceof Splc.CallExprContext call && call.Identifier().getText().equals(tailFunction)) {
            // 实参和本层的项按原顺序求值。短路表达式可能改变回边的前驱标签。
            List<String> args = new ArrayList<>();
            String term = combine && !recurrence.callFirst ? value(recurrence.term).value : null;
            for (var arg : arguments(call)) args.add(value(arg).value);
            if (combine) {
                if (recurrence.callFirst) term = value(recurrence.term).value;
                args.add(calc(recurrence.op, accumulator, term));
            }
            tailEdges.add(args.stream().map(v -> "[ " + v + ", %" + currentLabel + " ]").toList());
            line("br label %recur");
        } else {
            Val v = value(result);
            require(returnType, v.type);
            finishReturn(v.value);
        }
        terminated = true;
    }

    // 只合并真正到达汇合点的路径，未改变的值直接复用。
    private void merge(Map<String, String> other, String from, String here) {
        locals.replaceAll((id, b) -> {
            String a = other.get(id);
            if (a.equals(b)) return b;
            return mergedInt(a, b, "phi i32 [ " + a + ", %" + from + " ], [ " + b + ", %" + here + " ]");
        });
    }

    // select 会同时求出两个候选值，仅对无副作用、不会触发异常的局部整数表达式使用。
    private boolean safeCandidate(Splc.ExpressionContext e) {
        if (e instanceof Splc.NumberExprContext) return true;
        if (e instanceof Splc.IdentifierExprContext id) {
            Var v = lookup(id.getText());
            return v != null && locals.containsKey(v.ptr);
        }
        if (e instanceof Splc.ParenExprContext p) return safeCandidate(p.expression());
        if (e instanceof Splc.UnaryExprContext u) return safeCandidate(u.expression());
        if (e instanceof Splc.AdditiveExprContext a)
            return safeCandidate(a.expression(0)) && safeCandidate(a.expression(1));
        return e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL
                && safeCandidate(m.expression(0)) && safeCandidate(m.expression(1));
    }

    private Splc.AssignmentExprContext assignment(Splc.BlockContext b) {
        if (b.statement().size() != 1 || b.statement(0).expressionStatement() == null) return null;
        var e = b.statement(0).expressionStatement().expression();
        if (e instanceof Splc.AssignmentExprContext a && a.expression(0) instanceof Splc.IdentifierExprContext
                && safeCandidate(a.expression(0)) && safeCandidate(a.expression(1))) return a;
        return null;
    }

    private boolean canSelect(Splc.IfStatementContext c) {
        var yes = assignment(c.block(0));
        if (yes == null) return false;
        if (c.ELSE() == null) return true;
        var no = assignment(c.block(1));
        return no != null && no.expression(0).getText().equals(yes.expression(0).getText());
    }

    // 只在这条边内收窄范围。单前驱 phi 隔离其他路径上共用的 SSA 值，随后由 GVN 消去。
    private void refineEdge(Splc.ExpressionContext condition, boolean yes, String from) {
        if (!(unparen(condition) instanceof Splc.RelationalExprContext test)
                || !(test.expression(0) instanceof Splc.IdentifierExprContext id) || !safeCandidate(id)) return;
        Integer limit = literal(test.expression(1));
        if (limit == null) return;
        String slot = lookup(id.getText()).ptr, value = locals.get(slot);
        if (constant(value)) return;
        Range old = range(value);
        boolean less = test.op.getType() == SplLexer.LT || test.op.getType() == SplLexer.LE;
        // 把关系转成 < cut 或 >= cut。使用 long 存储 INT_MAX + 1。
        long cut = (long) limit + (test.op.getType() == SplLexer.LE || test.op.getType() == SplLexer.GT ? 1 : 0);
        Range next = less == yes ? new Range(old.lo, Math.min(old.hi, cut - 1))
                : new Range(Math.max(old.lo, cut), old.hi);
        if (next.lo > next.hi || next.equals(old)) return;
        String local = emitTemporary("phi i32 [ " + value + ", %" + from + " ]");
        ranges.put(local, next);
        locals.put(slot, local);
    }

    private void ifStmt(Splc.IfStatementContext c) {
        String cond = truth(value(c.expression()));
        if (constant(cond)) {
            if (cond.equals("true")) block(c.block(0), true);
            else if (c.ELSE() != null) block(c.block(1), true);
            return;
        }
        if (canSelect(c)) {
            var yesAssign = assignment(c.block(0));
            String id = lookup(yesAssign.expression(0).getText()).ptr;
            String yesValue = value(yesAssign.expression(1)).value;
            String noValue = c.ELSE() == null ? locals.get(id) : value(assignment(c.block(1)).expression(1)).value;
            String selected = pure("select i1 " + cond + ", i32 " + yesValue + ", i32 " + noValue);
            ranges.put(selected, range(yesValue).union(range(noValue)));
            locals.put(id, selected);
            return;
        }
        String yes = lab("if.then"), no = lab("if.else"), end = lab("if.end");
        String origin = currentLabel;
        var before = new LinkedHashMap<>(locals);
        line("br i1 " + cond + ", label %" + yes + ", label %" + (c.ELSE() == null ? end : no));
        mark(yes);
        refineEdge(c.expression(), true, origin);
        block(c.block(0), true);
        String left = jumpIfOpen(end);
        var afterYes = locals;
        locals = before;
        String right = origin;
        if (c.ELSE() != null) {
            mark(no);
            refineEdge(c.expression(), false, origin);
            block(c.block(1), true);
            right = jumpIfOpen(end);
        }
        if (left == null && right == null) return;
        mark(end);
        if (right == null) locals = afterYes;
        else if (left != null) merge(afterYes, left, right);
    }

    // 字段和下标写入也要为拆分后的对象生成循环 phi，未改变的分量由 GVN 清理。
    private void assignments(ParseTree node, Set<String> names) {
        if (node instanceof Splc.AssignmentExprContext a) {
            var target = a.expression(0);
            target = unparen(target);
            while (target instanceof Splc.FieldExprContext || target instanceof Splc.IndexExprContext)
                target = unparen(target.getRuleContext(Splc.ExpressionContext.class, 0));
            if (target instanceof Splc.IdentifierExprContext id) names.add(id.getText());
        }
        for (int i = 0; i < node.getChildCount(); i++) assignments(node.getChild(i), names);
    }

    // 纯指令可提到所有操作数均已定义的最外层循环入口。编号小于边界的值在进入循环前已生成。
    private static final class Preheader {
        final int boundary;
        boolean scalarTail;
        final Map<String, String> values = new HashMap<>();
        final Set<String> moved = new HashSet<>();
        final StringBuilder code = new StringBuilder();

        Preheader(int boundary) {
            this.boundary = boundary;
        }

        boolean available(String instruction) {
            var uses = TEMP.matcher(instruction);
            while (uses.find()) {
                String v = uses.group();
                if (Integer.parseInt(v.substring(2)) >= boundary && !moved.contains(v)) return false;
            }
            return true;
        }
    }

    private final Deque<Preheader> loops = new ArrayDeque<>();

    private void whileStmt(Splc.WhileStatementContext c) {
        int start = body.length();
        Preheader header = new Preheader(temporary);
        loops.addLast(header);
        generateLoop(c);
        loops.removeLast();
        if (!header.code.isEmpty()) body.insert(start, header.code);
    }

    private void generateLoop(Splc.WhileStatementContext c) {
        Set<String> written = new LinkedHashSet<>();
        assignments(c, written);
        if (unswitch(c, written)) return;
        int step = unrollStep(c, written);
        if (step == 0) {
            dynamicStride(c, written);
        } else {
            if (foldReduction(c, step)) return;
            if (fullyUnroll(c, step)) return;
            if (promoteElement(c, written, step)) return;
            var mods = moduloChain(c, written);
            if (step == 1 && c.expression() instanceof Splc.RelationalExprContext test
                    && test.op.getType() == SplLexer.LT && needsPeel(mods)) {
                // 首轮输入无界，执行一次后回边上的值均为余数。零次循环直接跳过。
                String active = truth(value(test));
                if (active.equals("false")) return;
                String origin = currentLabel, run = lab("peel.first"), end = lab("peel.end");
                var before = new LinkedHashMap<>(locals);
                line("br i1 " + active + ", label %" + run + ", label %" + end);
                mark(run);
                block(c.block(), true);
                runBatches(c, written, step, mods);
                loops.getLast().scalarTail = true;
                emitLoop(c, written);
                String latch = jumpIfOpen(end);
                mark(end);
                merge(before, origin, latch);
                return;
            }
            runBatches(c, written, step, mods);
            loops.getLast().scalarTail = true;
        }
        emitLoop(c, written);
    }

    // 仅复制两个单赋值分支。条件必须是无访存、无异常、无副作用的循环不变量。
    private boolean unswitch(Splc.WhileStatementContext c, Set<String> written) {
        var stmts = c.block().statement();
        if (stmts.size() != 2 || stmts.get(0).ifStatement() == null
                || stmts.get(1).expressionStatement() == null) return false;
        var branch = stmts.get(0).ifStatement();
        if (branch.ELSE() == null || branch.getStop().getTokenIndex() - branch.getStart().getTokenIndex() > 55)
            return false;
        for (var block : branch.block())
            if (block.statement().size() != 1 || block.statement(0).expressionStatement() == null) return false;
        var test = unparen(branch.expression());
        if (test instanceof Splc.RelationalExprContext || test instanceof Splc.EqualityExprContext) {
            for (var arg : test.getRuleContexts(Splc.ExpressionContext.class))
                if (!safeCandidate(arg)) return false;
        } else if (!safeCandidate(test)) return false;
        if (written.stream().anyMatch(id -> reads(test, id))) return false;
        String cond = truth(value(test));
        if (constant(cond)) {
            whileStmt(specialize(c, branch.block(cond.equals("true") ? 0 : 1)));
            return true;
        }
        String yes = lab("mode.yes"), no = lab("mode.no"), end = lab("mode.end");
        var before = new LinkedHashMap<>(locals);
        line("br i1 " + cond + ", label %" + yes + ", label %" + no);
        mark(yes);
        whileStmt(specialize(c, branch.block(0)));
        String left = jumpIfOpen(end);
        var after = locals;
        locals = before;
        mark(no);
        whileStmt(specialize(c, branch.block(1)));
        String right = jumpIfOpen(end);
        mark(end);
        merge(after, left, right);
        return true;
    }

    // 只构造只读视图，不改写原语法树。复用后续的向量化、归约与标量回退。
    private Splc.WhileStatementContext specialize(Splc.WhileStatementContext c, Splc.BlockContext arm) {
        var loop = new Splc.WhileStatementContext(null, -1);
        var body = new Splc.BlockContext(loop, -1);
        body.start = c.block().start;
        body.stop = c.block().stop;
        body.children = List.of(arm.statement(0), c.block().statement(1));
        loop.children = List.of(c.expression(), body);
        return loop;
    }

    // 只在计数器、界限和步长都确定时消除全部循环控制；先演算轮数，避免编译期展开过多。
    private boolean fullyUnroll(Splc.WhileStatementContext c, int step) {
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        Integer i = integerConstant(value(args.get(0)).value), n = integerConstant(value(args.get(1)).value);
        if (i == null || n == null) return false;
        int op = c.expression() instanceof Splc.RelationalExprContext r ? r.op.getType() : SplLexer.NEQ;
        int count = 0;
        while (switch (op) {
            case SplLexer.LT -> i < n;
            case SplLexer.LE -> i <= n;
            case SplLexer.GT -> i > n;
            case SplLexer.GE -> i >= n;
            default -> !i.equals(n);
        }) {
            if (++count > 16) return false;
            i += step;
        }
        for (int j = 0; j < count; j++) block(c.block(), true);
        return true;
    }

    // 0 表示保留普通循环。只允许末句更新计数器，界限不能在循环内改变。
    private int unrollStep(Splc.WhileStatementContext c, Set<String> written) {
        int op;
        if (c.expression() instanceof Splc.RelationalExprContext test) op = test.op.getType();
        else if (c.expression() instanceof Splc.EqualityExprContext eq && eq.op.getType() == SplLexer.NEQ)
            op = SplLexer.NEQ;
        else return 0;
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        if (!(args.get(0) instanceof Splc.IdentifierExprContext counter) || !safeCandidate(counter)) return 0;
        String i = counter.getText();
        if (args.get(1) instanceof Splc.IdentifierExprContext limit) {
            if (!safeCandidate(limit) || written.contains(limit.getText())) return 0;
        } else if (!(args.get(1) instanceof Splc.NumberExprContext)) return 0;
        var statements = c.block().statement();
        if (statements.isEmpty() || c.block().getStop().getTokenIndex()
                - c.block().getStart().getTokenIndex() > 100) return 0;
        var last = statements.get(statements.size() - 1).expressionStatement();
        if (last == null || !(last.expression() instanceof Splc.AssignmentExprContext step)
                || !step.expression(0).getText().equals(i)
                || !(step.expression(1) instanceof Splc.AdditiveExprContext add)
                || !add.expression(0).getText().equals(i)
                || !(add.expression(1) instanceof Splc.NumberExprContext n)) return 0;
        int stride = Integer.parseUnsignedInt(n.getText());
        if (stride < 1 || stride > 1024 || (op == SplLexer.NEQ && stride != 1)) return 0;
        if (add.op.getType() == SplLexer.MINUS) stride = -stride;
        if (op != SplLexer.NEQ && (stride > 0) != (op == SplLexer.LT || op == SplLexer.LE)) return 0;
        Set<String> changes = new HashSet<>();
        for (int j = 0; j < statements.size() - 1; j++) {
            var s = statements.get(j);
            if (s.localVarDef() != null) {
                var decl = s.localVarDef().variableDecl();
                if (decl.Identifier().getText().equals(i) || typeOf(decl) != INT) return 0;
            } else if (s.ifStatement() != null) {
                // 仅复制单一表达式分支，不能跨过 return 或内层循环。计数器的写入在下方统一检查。
                for (var arm : s.ifStatement().block())
                    if (arm.statement().size() != 1 || arm.statement(0).expressionStatement() == null) return 0;
            } else if (s.expressionStatement() == null) return 0;
            assignments(s, changes);
        }
        return changes.contains(i) ? 0 : stride;
    }

    // 计数器只在末句改变；向量化另行检查步长为一。
    // 只接受一个局部整数的加减归约，拒绝任何额外语句和对累加器的二次读取。
    private Splc.AdditiveExprContext reduction(Splc.WhileStatementContext c) {
        if (c.block().statement().size() != 2) return null;
        return reduction(c.block().statement(0));
    }

    private Splc.AdditiveExprContext reduction(Splc.StatementContext stmt) {
        var statement = stmt.expressionStatement();
        if (statement == null || !(statement.expression() instanceof Splc.AssignmentExprContext a)
                || !(a.expression(0) instanceof Splc.IdentifierExprContext target)
                || !safeCandidate(target) || !(a.expression(1) instanceof Splc.AdditiveExprContext sum)
                || !sum.expression(0).getText().equals(target.getText())) return null;
        return sum;
    }

    // 求多项式次数上界。3 表示不支持。加法归约禁止增量读取累加器，仿射递推则允许。
    private int degree(Splc.ExpressionContext e, String index, String target, boolean affine) {
        return degree(e, id -> {
            if (!safeCandidate(id)) return 3;
            if (id.getText().equals(target)) return affine ? 1 : 3;
            return id.getText().equals(index) ? 1 : 0;
        });
    }

    private int degree(Splc.ExpressionContext e, java.util.function.ToIntFunction<Splc.IdentifierExprContext> env) {
        if (e instanceof Splc.NumberExprContext) return 0;
        if (e instanceof Splc.IdentifierExprContext id) return env.applyAsInt(id);
        if (e instanceof Splc.ParenExprContext p) return degree(p.expression(), env);
        if (e instanceof Splc.UnaryExprContext u && u.op.getType() != SplLexer.NOT)
            return degree(u.expression(), env);
        if (e instanceof Splc.AdditiveExprContext a)
            return Math.max(degree(a.expression(0), env), degree(a.expression(1), env));
        if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL)
            return Math.min(3, degree(m.expression(0), env) + degree(m.expression(1), env));
        if (e instanceof Splc.CallExprContext call) {
            Inline f = inlineable.get(call.Identifier().getText());
            var args = arguments(call);
            if (f == null || f.choose(args) == null) return 3;
            Map<String, Integer> slots = new HashMap<>();
            java.util.function.ToIntFunction<Splc.IdentifierExprContext> inner = id -> slots.getOrDefault(id.getText(), 3);
            for (int i = 0; i < args.size(); i++) {
                int d = degree(args.get(i), env);
                if (d == 3) return 3;
                slots.put(f.params.get(i), d);
            }
            for (var def : f.defs) {
                int d = degree(def.expression(), inner);
                if (d == 3) return 3;
                slots.put(def.name, d);
            }
            return degree(f.choose(args), inner);
        }
        return 3;
    }

    private String calc(String op, String a, String b) {
        return arithmetic(op, a, b).value;
    }

    // 仅对无调用、无副作用、无异常的整数多项式代入 SSA 操作数。
    private String sample(Splc.ExpressionContext e, String i, String x, String index, String acc) {
        String oldI = locals.put(i, index), oldX = locals.put(x, acc);
        String result = value(e).value;
        locals.put(i, oldI);
        locals.put(x, oldX);
        return result;
    }

    // 前 n 项和 = n*t0 + C(n,2)*一阶差分 + C(n,3)*二阶差分。
    private String series(String count, String initial, String diff, String second) {
        String total = calc("mul", count, initial);
        if (diff.equals("0") && second.equals("0")) return total;
        String n = pure("zext i32 " + count + " to i64");
        String half = triangle(n);
        String pairs = pure("trunc i64 " + half + " to i32");
        total = calc("add", total, calc("mul", pairs, diff));
        if (second.equals("0")) return total;
        // C(n,3) = C(n,2)*(n-2)/3。模 2^32 下，3 的乘法逆元为 0xAAAAAAAB。
        String triples = calc("mul", calc("mul", pairs, calc("sub", count, "2")), "-1431655765");
        return calc("add", total, calc("mul", triples, second));
    }

    private Splc.ExpressionContext unparen(Splc.ExpressionContext e) {
        while (e instanceof Splc.ParenExprContext p) e = p.expression();
        return e;
    }

    private String triangle(String n) {
        String prev = pure("sub i64 " + n + ", 1");
        return pure("lshr i64 " + pure("mul i64 " + n + ", " + prev) + ", 1");
    }

    // 前 n 个非负下标分成 q 个完整周期和 r 个尾项。所有前缀和均小于 2^62。
    private String prefix(String n, int period, boolean quotient) {
        String wide = pure("zext i32 " + n + " to i64");
        if (period == 0) return triangle(wide);
        String q = pure("udiv i64 " + wide + ", " + period);
        String r = pure("sub i64 " + wide + ", " + pure("mul i64 " + q + ", " + period));
        String full = quotient ? pure("mul i64 " + triangle(q) + ", " + period)
                : pure("mul i64 " + q + ", " + (period * (period - 1L) / 2));
        String tail = quotient ? pure("mul i64 " + q + ", " + r) : triangle(r);
        return pure("add i64 " + full + ", " + tail);
    }

    // s += i%d、s += i/d 和带外层取模的非负累加。若加法可能回绕则保留逐轮语义。
    private boolean foldPeriodic(Splc.WhileStatementContext c, Splc.ExpressionContext rhs,
                                 String i, String x, String index,
                                 String target, Splc.ExpressionContext end) {
        String first = locals.get(i), seed = locals.get(x);
        if (!constant(first) || Integer.parseInt(first) < 0) return false;
        int mod = 0, period = 0;
        boolean quotient = false;
        rhs = unparen(rhs);
        if (rhs instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MOD
                && m.expression(1) instanceof Splc.NumberExprContext n) {
            mod = Integer.parseUnsignedInt(n.getText());
            if (mod <= 0 || !constant(seed) || Integer.parseInt(seed) < 0 || Integer.parseInt(seed) >= mod)
                return false;
            rhs = unparen(m.expression(0));
        }
        if (!(rhs instanceof Splc.AdditiveExprContext sum) || !sum.expression(0).getText().equals(target)
                || (mod > 0 && sum.op.getType() != SplLexer.PLUS)) return false;
        var term = unparen(sum.expression(1));
        if (term instanceof Splc.MultiplicativeExprContext m && m.op.getType() != SplLexer.MUL
                && m.expression(1) instanceof Splc.NumberExprContext n) {
            period = Integer.parseUnsignedInt(n.getText());
            if (period <= 0) return false;
            quotient = m.op.getType() == SplLexer.DIV;
            term = unparen(m.expression(0));
        }
        if (!term.getText().equals(index) || (mod == 0 && period == 0)) return false;
        String limit = value(end).value;
        boolean needsTail = false;
        if (mod > 0) {
            int maxIndex = constant(limit) ? Math.max(1, Integer.parseInt(limit)) - 1 : Integer.MAX_VALUE - 1;
            int maxTerm = period == 0 ? maxIndex : quotient ? maxIndex / period : period - 1;
            if ((long) maxTerm + mod - 1 > Integer.MAX_VALUE) {
                if (period != 0) return false;
                // 接近 INT_MAX 的下标可能让 s+i 回绕，超出证明范围的部分仍用原循环。
                int cap = Integer.MAX_VALUE - mod + 2;
                String high = pure("icmp sgt i32 " + limit + ", " + cap);
                limit = pure("select i1 " + high + ", i32 " + cap + ", i32 " + limit);
                needsTail = true;
            }
        }
        String active = pure("icmp slt i32 " + first + ", " + limit);
        String last = pure("select i1 " + active + ", i32 " + limit + ", i32 " + first);
        String delta = pure("sub i64 " + prefix(last, period, quotient) + ", " + prefix(first, period, quotient));
        if (mod != 0) {
            String total = pure("add i64 " + delta + ", " + seed);
            String rem = pure("urem i64 " + total + ", " + mod);
            locals.put(x, pure("trunc i64 " + rem + " to i32"));
        } else {
            String amount = pure("trunc i64 " + delta + " to i32");
            locals.put(x, calc(ARITH_OPS.get(sum.op.getType()), seed, amount));
        }
        locals.put(i, last);
        if (needsTail) emitLoop(c, new LinkedHashSet<>(List.of(target, index)));
        return true;
    }

    // 已确认循环中只更新两个整数。对固定数组元素的纯读也可以归约，不能有赋值或调用。
    private boolean invariantTerm(ParseTree node, String index, String target) {
        if (node instanceof Splc.AssignmentExprContext || node instanceof Splc.CallExprContext) return false;
        if (node instanceof Splc.IdentifierExprContext id)
            return !id.getText().equals(index) && !id.getText().equals(target);
        for (int i = 0; i < node.getChildCount(); i++)
            if (!invariantTerm(node.getChild(i), index, target)) return false;
        return true;
    }

    // 只折叠不含变量和调用的整数运算。这里沿用源程序的 i32 回绕语义。
    private Integer literal(Splc.ExpressionContext expr) {
        var e = unparen(expr);
        if (e instanceof Splc.NumberExprContext n) return Integer.parseUnsignedInt(n.getText());
        if (e instanceof Splc.UnaryExprContext u && u.op.getType() != SplLexer.NOT) {
            Integer v = literal(u.expression());
            if (v != null) return u.op.getType() == SplLexer.MINUS ? -v : v;
        }
        if (e instanceof Splc.AdditiveExprContext a) {
            Integer x = literal(a.expression(0)), y = literal(a.expression(1));
            if (x != null && y != null) return a.op.getType() == SplLexer.PLUS ? x + y : x - y;
        }
        if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL) {
            Integer x = literal(m.expression(0)), y = literal(m.expression(1));
            if (x != null && y != null) return x * y;
        }
        return null;
    }

    // 已由 degree 证明是仿射式。只提取编译时已知的累加器系数。
    private Integer coefficient(Splc.ExpressionContext expr, String target) {
        var e = unparen(expr);
        if (!reads(e, target)) return 0;
        if (e instanceof Splc.IdentifierExprContext) return 1;
        if (e instanceof Splc.UnaryExprContext u) {
            Integer k = coefficient(u.expression(), target);
            if (k == null) return null;
            return u.op.getType() == SplLexer.MINUS ? -k : k;
        }
        if (e instanceof Splc.AdditiveExprContext sum) {
            Integer a = coefficient(sum.expression(0), target), b = coefficient(sum.expression(1), target);
            if (a == null || b == null) return null;
            return sum.op.getType() == SplLexer.PLUS ? a + b : a - b;
        }
        if (e instanceof Splc.MultiplicativeExprContext mul) {
            for (int j = 0; j < 2; j++) {
                Integer n = literal(mul.expression(j));
                if (n != null) {
                    Integer k = coefficient(mul.expression(1 - j), target);
                    if (k != null) return k * n;
                }
            }
        }
        return null;
    }

    // 第 j 步是 x' = a*x + d + j*b。二进制合成 n 步后得到 m*x + u*d + v*b。
    // Java int 与无溢出标记的 LLVM i32 都按模 2^32 运算。
    private String fixedAffine(Splc.ExpressionContext rhs, String i, String x, int a, long n) {
        int m = 1, u = 0, v = 0, len = 0;
        for (long bit = Long.highestOneBit(n); bit != 0; bit >>>= 1) {
            v = m * v + v + len * u;
            u = m * u + u;
            m *= m;
            len *= 2;
            if ((n & bit) != 0) {
                m *= a;
                u = a * u + 1;
                v = a * v + len;
                len++;
            }
        }
        String first = locals.get(i);
        String d = sample(rhs, i, x, first, "0");
        String result = calc("add", calc("mul", "" + m, locals.get(x)), calc("mul", "" + u, d));
        if (v == 0) return result;
        String b = calc("sub", sample(rhs, i, x, calc("add", first, "1"), "0"), d);
        return calc("add", result, calc("mul", "" + v, b));
    }

    // x' = (a*x+b*i+c) % m。只有整段递推都在非负 i32 范围内时才可在模 m 下合成。
    private boolean foldModAffine(Splc.WhileStatementContext loop, Splc.ExpressionContext expr,
                                  String index, String target, Splc.ExpressionContext end) {
        if (!(unparen(expr) instanceof Splc.MultiplicativeExprContext rem) || rem.op.getType() != SplLexer.MOD)
            return false;
        var divisor = unparen(rem.expression(1));
        if (!(divisor instanceof Splc.NumberExprContext || divisor instanceof Splc.IdentifierExprContext
                && safeCandidate(divisor) && !divisor.getText().equals(target) && !divisor.getText().equals(index)))
            return false;
        Integer mod = integerConstant(value(divisor).value);
        var formula = rem.expression(0);
        if (mod == null || mod <= 1 || degree(formula, index, target, true) > 1) return false;
        String i = lookup(index).ptr, x = lookup(target).ptr;
        Integer first = integerConstant(locals.get(i));
        if (first == null || first < 0) return false;
        String seed = locals.get(x), limit = value(end).value;
        Integer bias = integerConstant(sample(formula, i, x, "0", "0"));
        if (bias == null || bias < 0) return false;
        Integer atX = integerConstant(sample(formula, i, x, "0", "1"));
        Integer atI = integerConstant(sample(formula, i, x, "1", "0"));
        if (atX == null || atI == null || atX < bias || atI < bias) return false;
        int a = atX - bias, b = atI - bias;
        long room = Integer.MAX_VALUE - bias - (long) a * (mod - 1);
        if (room < 0) return false;
        long cap = b == 0 ? Integer.MAX_VALUE : Math.min(Integer.MAX_VALUE, room / b + 1);
        // 短循环不值得做宽除法；初值、界限或溢出条件不满足时走原有展开和尾循环。
        long threshold = first + 128L;
        if (threshold > cap || constant(limit) && (Integer.parseInt(limit) < threshold || Integer.parseInt(limit) > cap)
                || constant(seed) && Integer.compareUnsigned(Integer.parseInt(seed), mod) >= 0) return false;
        String ok = pure("icmp sge i32 " + limit + ", " + threshold);
        if (cap < Integer.MAX_VALUE)
            ok = pure("and i1 " + ok + ", " + pure("icmp sle i32 " + limit + ", " + cap));
        if (!constant(seed))
            ok = pure("and i1 " + ok + ", " + pure("icmp ult i32 " + seed + ", " + mod));
        String fast = lab("mod.fast"), slow = lab("mod.slow"), done = lab("mod.end");
        line("br i1 " + ok + ", label %" + fast + ", label %" + slow);
        mark(fast);
        usesModAffine = true;
        String n = calc("sub", limit, first.toString());
        String result = emitTemporary("call i32 @.spl.mod.affine(i32 " + n + ", i32 " + seed
                + ", i64 " + first + ", i64 " + a + ", i64 " + b + ", i64 " + bias + ", i64 " + mod + ")");
        var solved = new LinkedHashMap<>(locals);
        solved.put(x, result);
        solved.put(i, limit);
        line("br label %" + done);
        mark(slow);
        Set<String> written = new LinkedHashSet<>(List.of(target, index));
        unrolled(loop, written, 1, moduloChain(loop, written));
        loops.getLast().scalarTail = true;
        emitLoop(loop, written);
        String latch = jumpIfOpen(done);
        mark(done);
        merge(solved, fast, latch);
        return true;
    }

    // 用迭代编号 t 代替下标 i：i = first + step*t。复用单位步长的变换合成。
    private String affineSteps(String count, String seed, String first, String step,
                               String a, String b, String bias) {
        usesAffine = true;
        // 如果外层每次进入内层时次数和乘数不变，先在外层入口算出三个基向量的像。
        // 内层结果对初值、常数项和斜率都是线性的，外层每轮只需做点积。
        if (loops.size() > 1 && loops.getFirst().available(count) && loops.getFirst().available(a)) {
            String initWeight = affineWeight(count, a, "1", "0", "0");
            String biasWeight = affineWeight(count, a, "0", "0", "1");
            String init = calc("add", bias, calc("mul", b, first));
            String result = calc("add", calc("mul", initWeight, seed), calc("mul", biasWeight, init));
            if (b.equals("0")) return result;
            String slopeWeight = affineWeight(count, a, "0", "1", "0");
            return calc("add", result, calc("mul", slopeWeight, calc("mul", b, step)));
        }
        if (!step.equals("1")) {
            bias = calc("add", bias, calc("mul", b, first));
            b = calc("mul", b, step);
            first = "0";
        }
        return emitTemporary("call i32 @.spl.affine(i32 " +
                String.join(", i32 ", count, seed, first, a, b, bias) + ")");
    }

    // 此内部函数只含整数计算，次数为零时也安全，允许外提。
    private String affineWeight(String count, String a, String seed, String slope, String bias) {
        return pure("call i32 @.spl.affine(i32 " +
                String.join(", i32 ", count, seed, "0", a, slope, bias) + ")");
    }

    // 步长是循环外传入的变量。只跳过完整的正向步数，非正步长仍按原语义运行。
    private void dynamicStride(Splc.WhileStatementContext c, Set<String> written) {
        var ss = c.block().statement();
        if (ss.size() != 2 || !(c.expression() instanceof Splc.RelationalExprContext test)
                || test.op.getType() != SplLexer.LT
                || !(test.expression(0) instanceof Splc.IdentifierExprContext index) || !safeCandidate(index)
                || !safeCandidate(test.expression(1))) return;
        var update = ss.get(0).expressionStatement();
        var advance = ss.get(1).expressionStatement();
        if (update == null || advance == null
                || !(update.expression() instanceof Splc.AssignmentExprContext set)
                || !(set.expression(0) instanceof Splc.IdentifierExprContext dst) || !safeCandidate(dst)
                || dst.getText().equals(index.getText())
                || !(advance.expression() instanceof Splc.AssignmentExprContext inc)
                || !inc.expression(0).getText().equals(index.getText())
                || !(inc.expression(1) instanceof Splc.AdditiveExprContext plus)
                || plus.op.getType() != SplLexer.PLUS || !plus.expression(0).getText().equals(index.getText())
                || !(plus.expression(1) instanceof Splc.IdentifierExprContext stride) || !safeCandidate(stride)
                || written.contains(stride.getText()) || reads(test.expression(1), index.getText())
                || reads(test.expression(1), dst.getText())) return;
        var rhs = set.expression(1);
        if (!safeCandidate(rhs) || degree(rhs, index.getText(), dst.getText(), true) > 1) return;
        String i = lookup(index.getText()).ptr, x = lookup(dst.getText()).ptr;
        String first = locals.get(i), seed = locals.get(x), step = value(stride).value;
        String limit = value(test.expression(1)).value;
        String positive = pure("icmp sgt i32 " + step + ", 0");
        String active = pure("and i1 " + positive + ", " + pure("icmp slt i32 " + first + ", " + limit));
        String safe = pure("select i1 " + positive + ", i32 " + step + ", i32 1");
        String distance = pure("select i1 " + active + ", i32 " + calc("sub", limit, first) + ", i32 0");
        String count = pure("udiv i32 " + distance + ", " + safe);
        String bias = sample(rhs, i, x, "0", "0");
        String a = calc("sub", sample(rhs, i, x, "0", "1"), bias);
        String b = calc("sub", sample(rhs, i, x, "1", "0"), bias);
        locals.put(x, affineSteps(count, seed, first, step, a, b, bias));
        locals.put(i, calc("add", first, calc("mul", count, step)));
    }

    private boolean foldReduction(Splc.WhileStatementContext c, int step) {
        var ss = c.block().statement();
        if (ss.size() != 2 || ss.get(0).expressionStatement() == null
                || !(ss.get(0).expressionStatement().expression() instanceof Splc.AssignmentExprContext set)
                || !(set.expression(0) instanceof Splc.IdentifierExprContext dst) || !safeCandidate(dst)) return false;
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        int op = c.expression() instanceof Splc.RelationalExprContext r ? r.op.getType() : SplLexer.NEQ;
        boolean simple = step == 1 && op == SplLexer.LT;
        String index = args.get(0).getText(), target = dst.getText();
        String i = lookup(index).ptr, x = lookup(target).ptr;
        var rhs = set.expression(1);
        if (simple && foldPeriodic(c, rhs, i, x, index, target, args.get(1))) return true;
        if (simple && foldModAffine(c, rhs, index, target, args.get(1))) return true;
        var sum = reduction(c);
        int order = sum == null ? 3 : degree(sum.expression(1), index, target, false);
        // 非单位步长也可按迭代编号合成，但不能跳过原循环的越界尾项。
        boolean guarded = simple && order > 2 && sum != null && invariantTerm(sum.expression(1), index, target);
        if (order > 2 && !guarded && degree(rhs, index, target, true) > 1) return false;
        String first = locals.get(i), seed = locals.get(x), limit = value(args.get(1)).value;
        if (simple && order > 2 && !guarded && constant(first) && constant(limit)) {
            long n = (long) Integer.parseInt(limit) - Integer.parseInt(first);
            if (n <= 0) return true;
            Integer a = coefficient(rhs, target);
            if (a != null) {
                locals.put(x, fixedAffine(rhs, i, x, a, n));
                locals.put(i, limit);
                return true;
            }
            if (n <= 8) return false; // 系数未知时，短循环直接展开更便宜。
        }
        String lo = step > 0 ? first : limit, hi = step > 0 ? limit : first;
        String active = pure("icmp slt i32 " + lo + ", " + hi);
        String distance = pure("sub i32 " + hi + ", " + lo);
        String count = pure("select i1 " + active + ", i32 " + distance + ", i32 0");
        // 只合并不会越过界限的完整步数。下标差可能超过 INT_MAX，按无符号数相除。
        if (Math.abs(step) > 1) count = pure("udiv i32 " + count + ", " + Math.abs(step));
        String result;
        if (guarded) {
            // 零次循环不得访问数组或执行除法。先判定进入，再把相同增量只计算一次。
            String origin = currentLabel, run = lab("sum.run"), end = lab("sum.end");
            line("br i1 " + active + ", label %" + run + ", label %" + end);
            mark(run);
            String delta = calc("mul", count, value(sum.expression(1)).value);
            String changed = calc(ARITH_OPS.get(sum.op.getType()), seed, delta);
            String from = jumpIfOpen(end);
            mark(end);
            result = emitTemporary("phi i32 [ " + seed + ", %" + origin + " ], [ " + changed + ", %" + from + " ]");
        } else if (order <= 2) {
            var term = sum.expression(1);
            String t0 = value(term).value, d1 = "0", d2 = "0";
            if (order > 0) {
                String t1 = sample(term, i, x, calc("add", first, Integer.toString(step)), seed);
                d1 = calc("sub", t1, t0);
                if (order == 2) {
                    String t2 = sample(term, i, x, calc("add", first, Integer.toString(2 * step)), seed);
                    d2 = calc("sub", calc("sub", t2, t1), d1);
                }
            }
            result = calc(ARITH_OPS.get(sum.op.getType()), seed, series(count, t0, d1, d2));
        } else {
            // f(x,i) = a*x + b*i + c。用三个基点确定系数，再通过变换自合成实现 O(log n)。
            String bias = sample(rhs, i, x, "0", "0");
            String a = calc("sub", sample(rhs, i, x, "0", "1"), bias);
            String b = calc("sub", sample(rhs, i, x, "1", "0"), bias);
            result = affineSteps(count, seed, first, Integer.toString(step), a, b, bias);
        }
        locals.put(x, result);
        locals.put(i, calc("add", first, calc("mul", count, Integer.toString(step))));
        if (!simple && !(step == -1 && op == SplLexer.GT))
            emitLoop(c, new LinkedHashSet<>(List.of(target, index)));
        return true;
    }

    // 向量化时行号不能依赖计数器或累加器，且不可包含调用、赋值和内存读。
    private boolean fixedIndex(Splc.ExpressionContext e, String counter, String acc) {
        return e instanceof Splc.NumberExprContext || (e instanceof Splc.IdentifierExprContext
                && !e.getText().equals(counter) && !e.getText().equals(acc) && safeCandidate(e));
    }

    private boolean contiguous(Splc.ExpressionContext e, String counter, String acc) {
        if (!(e instanceof Splc.IndexExprContext index)
                || !index.expression(1).getText().equals(counter)) return false;
        var base = index.expression(0);
        int depth = 1;
        while (base instanceof Splc.IndexExprContext row) {
            if (!fixedIndex(row.expression(1), counter, acc)) return false;
            depth++;
            base = row.expression(0);
        }
        if (!(base instanceof Splc.IdentifierExprContext)) return false;
        Ty type = lookup(base.getText()).type;
        while (depth-- > 0 && type instanceof ArrayTy a) type = a.element;
        return type == INT;
    }

    // stride 表示相邻两项相隔多少个 i32。列访问仅允许二维整数数组和固定列号。
    private int stride(Splc.ExpressionContext e, String counter, String acc) {
        if (contiguous(e, counter, acc)) return 1;
        if (e instanceof Splc.IndexExprContext item && item.expression(0) instanceof Splc.IdentifierExprContext id
                && lookup(id.getText()).type instanceof ArrayTy a && a.element == INT) {
            var index = item.expression(1);
            if (index instanceof Splc.AdditiveExprContext shift && fixedIndex(shift.expression(1), counter, acc))
                index = shift.expression(0);
            if (index.getText().equals(counter)) return 1;
            if (index instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL
                    && m.expression(0).getText().equals(counter) && m.expression(1) instanceof Splc.NumberExprContext n)
                return Math.max(0, Integer.parseUnsignedInt(n.getText()));
        }
        if (e instanceof Splc.IndexExprContext col && fixedIndex(col.expression(1), counter, acc)
                && col.expression(0) instanceof Splc.IndexExprContext row
                && row.expression(1).getText().equals(counter)
                && row.expression(0) instanceof Splc.IdentifierExprContext base
                && lookup(base.getText()).type instanceof ArrayTy matrix
                && matrix.element instanceof ArrayTy line && line.element == INT) return line.count;
        return 0;
    }

    private String offset(String ptr, long distance) {
        return distance == 0 ? ptr : pure("getelementptr i32, ptr " + ptr + ", i64 " + distance);
    }

    private String vectorLoad(String ptr, int stride, int start) {
        if (stride == 1) {
            return emitTemporary("load <4 x i32>, ptr " + offset(ptr, start) + ", align 4");
        }
        // 跨行元素不连续，四个标量分别读取，不能直接加载相邻的四个数。
        String packed = "poison";
        for (int j = 0; j < 4; j++) {
            String p = offset(ptr, (long) (start + j) * stride);
            String v = load(new Var(INT, p)).value;
            packed = pure("insertelement <4 x i32> " + packed + ", i32 " + v + ", i32 " + j);
        }
        return packed;
    }

    // 先分析读写集合，成功后才生成代码。形参和全局数组可能指向同一片存储。
    private record ArrayAccess(Var dst, Set<Var> checks) {
        ArrayAccess(Var dst) { this(dst, new LinkedHashSet<>()); }

        boolean accepts(Var src, boolean sameIndex) {
            if (src.ptr.equals(dst.ptr)) return sameIndex;
            if (src.ptr.startsWith("%arg") || dst.ptr.startsWith("%arg")) checks.add(src);
            return true;
        }
    }

    // 用整个数组的半开区间做保守检查。只计算地址，零次循环不解引用指针。
    private String guardArrays(String enter, ArrayAccess access) {
        if (access.checks.isEmpty()) return enter;
        Var dst = access.dst;
        String end = pure("getelementptr " + dst.type.ir() + ", ptr " + dst.ptr + ", i64 1");
        for (Var src : access.checks) {
            String other = pure("getelementptr " + src.type.ir() + ", ptr " + src.ptr + ", i64 1");
            String before = pure("icmp ule ptr " + end + ", " + src.ptr);
            String after = pure("icmp ule ptr " + other + ", " + dst.ptr);
            String disjoint = pure("or i1 " + before + ", " + after);
            enter = pure("and i1 " + enter + ", " + disjoint);
        }
        return enter;
    }

    // 连续窗口允许 i、i+c 和 i-c。起点由原下标表达式求值，每次只加载实际执行的四个元素。
    private boolean mapOperand(Splc.ExpressionContext e, String index, ArrayAccess dst) {
        return mapOperand(e, index, dst, Set.of());
    }

    private boolean mapOperand(Splc.ExpressionContext e, String index, ArrayAccess dst, Set<String> temps) {
        if (e instanceof Splc.ParenExprContext p) return mapOperand(p.expression(), index, dst, temps);
        if (e instanceof Splc.IdentifierExprContext && temps.contains(e.getText())) return true;
        if (e instanceof Splc.IndexExprContext x && x.expression(0) instanceof Splc.IdentifierExprContext id) {
            Var src = lookup(id.getText());
            if (!(src.type instanceof ArrayTy a) || a.element != INT) return false;
            var subscript = unparen(x.expression(1));
            boolean same = subscript.getText().equals(index);
            if (!same && !(subscript instanceof Splc.AdditiveExprContext shift
                    && unparen(shift.expression(0)).getText().equals(index)
                    && unparen(shift.expression(1)) instanceof Splc.NumberExprContext)) return false;
            // 原地更新只有同下标读写才独立。数组形参可能别名到全局数组或另一个形参。
            return dst == null || dst.accepts(src, same);
        }
        if (e instanceof Splc.AdditiveExprContext a)
            return mapOperand(a.expression(0), index, dst, temps) && mapOperand(a.expression(1), index, dst, temps);
        if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL)
            return mapOperand(m.expression(0), index, dst, temps) && mapOperand(m.expression(1), index, dst, temps);
        return e instanceof Splc.NumberExprContext || (e instanceof Splc.IdentifierExprContext && safeCandidate(e));
    }

    private String broadcast(String scalar) {
        if (constant(scalar)) return "<" + String.join(", ", Collections.nCopies(4, "i32 " + scalar)) + ">";
        String first = pure("insertelement <4 x i32> poison, i32 " + scalar + ", i32 0");
        return pure("shufflevector <4 x i32> " + first + ", <4 x i32> poison, <4 x i32> zeroinitializer");
    }

    private String vectorValue(Splc.ExpressionContext e, String index, int start, Map<String, String> temps) {
        if (e instanceof Splc.ParenExprContext p) return vectorValue(p.expression(), index, start, temps);
        if (e instanceof Splc.IdentifierExprContext && temps.containsKey(e.getText())) return temps.get(e.getText());
        if (e instanceof Splc.IndexExprContext)
            return temps.computeIfAbsent(e.getText(), key -> vectorLoad(lvalue(e).ptr, 1, start));
        if (e instanceof Splc.NumberExprContext || e instanceof Splc.IdentifierExprContext) {
            String base = broadcast(value(e).value);
            if (!e.getText().equals(index)) return base;
            String offsets = start == 0 ? "<i32 0, i32 1, i32 2, i32 3>" : "<i32 4, i32 5, i32 6, i32 7>";
            return pure("add <4 x i32> " + base + ", " + offsets);
        }
        var args = e.getRuleContexts(Splc.ExpressionContext.class);
        String op = e instanceof Splc.AdditiveExprContext a ? ARITH_OPS.get(a.op.getType()) : "mul";
        return pure(op + " <4 x i32> " + vectorValue(args.get(0), index, start, temps)
                + ", " + vectorValue(args.get(1), index, start, temps));
    }

    // 所有临时量都必须逐轮重新定义，不能遮蔽循环外的名字或读取累加器。
    private Map<String, Splc.ExpressionContext> vectorDefs(List<Splc.StatementContext> prefix,
                                                          String index, ArrayAccess dst, Set<String> targets) {
        Map<String, Splc.ExpressionContext> defs = new LinkedHashMap<>();
        for (var stmt : prefix) {
            var decl = stmt.localVarDef();
            if (decl == null || decl.expression() == null) return null;
            String name = decl.variableDecl().Identifier().getText();
            if (lookup(name) != null || defs.containsKey(name)
                    || targets.stream().anyMatch(t -> reads(decl.expression(), t))
                    || !mapOperand(decl.expression(), index, dst, defs.keySet())) return null;
            defs.put(name, decl.expression());
        }
        return defs;
    }

    private Map<String, String> vectorTemps(Map<String, Splc.ExpressionContext> defs, String index, int start) {
        Map<String, String> temps = new HashMap<>();
        for (var def : defs.entrySet())
            temps.put(def.getKey(), vectorValue(def.getValue(), index, start, temps));
        return temps;
    }

    private Splc.AssignmentExprContext arrayStore(Splc.StatementContext stmt, String index) {
        var s = stmt.expressionStatement();
        if (s == null || !(s.expression() instanceof Splc.AssignmentExprContext a)
                || !(a.expression(0) instanceof Splc.IndexExprContext dst)
                || !(dst.expression(0) instanceof Splc.IdentifierExprContext)
                || !dst.expression(1).getText().equals(index)) return null;
        return a;
    }

    private boolean arrayChoice(Splc.IfStatementContext branch, String index) {
        if (branch.ELSE() == null || branch.block(0).statement().size() != 1
                || branch.block(1).statement().size() != 1) return false;
        var yes = arrayStore(branch.block(0).statement(0), index);
        var no = arrayStore(branch.block(1).statement(0), index);
        return yes != null && no != null && yes.expression(0).getText().equals(no.expression(0).getText());
    }

    private record VectorMap(ArrayAccess access, String index, Map<String, Splc.ExpressionContext> defs,
                             Splc.AssignmentExprContext assign, String pred,
                             List<Splc.ExpressionContext> args, Splc.ExpressionContext other) {}

    private VectorMap planMap(Splc.WhileStatementContext c) {
        var stmts = c.block().statement();
        if (stmts.size() < 2) return null;
        String index = ((Splc.RelationalExprContext) c.expression()).expression(0).getText();
        var stmt = stmts.get(stmts.size() - 2);
        var branch = stmt.ifStatement();
        if (branch != null && !arrayChoice(branch, index)) return null;
        var assign = arrayStore(branch == null ? stmt : branch.block(0).statement(0), index);
        if (assign == null) return null;
        var dst = (Splc.IndexExprContext) assign.expression(0);
        Var base = lookup(dst.expression(0).getText());
        if (!(base.type instanceof ArrayTy a) || a.element != INT) return null;
        var access = new ArrayAccess(base);
        var defs = vectorDefs(stmts.subList(0, stmts.size() - 2), index, access, Set.of());
        if (defs == null || !mapOperand(assign.expression(1), index, access, defs.keySet())) return null;
        List<Splc.ExpressionContext> args = null;
        Splc.ExpressionContext other = null;
        String pred = null;
        if (branch != null) {
            var test = unparen(branch.expression());
            if (test instanceof Splc.RelationalExprContext r) pred = ICMP_PREDS.get(r.op.getType());
            else if (test instanceof Splc.EqualityExprContext eq) pred = ICMP_PREDS.get(eq.op.getType());
            else return null;
            args = test.getRuleContexts(Splc.ExpressionContext.class);
            for (var arg : args) if (!mapOperand(arg, index, access, defs.keySet())) return null;
            other = arrayStore(branch.block(1).statement(0), index).expression(1);
            // select 同时计算两边，禁止新增原分支未必执行的数组读取。
            if (!mapOperand(other, index, access, defs.keySet())
                    || hasIndex(assign.expression(1)) || hasIndex(other)) return null;
        }
        return new VectorMap(access, index, defs, assign, pred, args, other);
    }

    private void vectorMap(VectorMap plan) {
        String index = plan.index;
        String ptr = lvalue(plan.assign.expression(0)).ptr;
        for (int start = 0; start < 8; start += 4) {
            var temps = vectorTemps(plan.defs, index, start);
            String v = vectorValue(plan.assign.expression(1), index, start, temps);
            if (plan.other != null) {
                String cond = pure("icmp " + plan.pred + " <4 x i32> " + vectorValue(plan.args.get(0), index, start, temps)
                        + ", " + vectorValue(plan.args.get(1), index, start, temps));
                v = pure("select <4 x i1> " + cond + ", <4 x i32> " + v + ", <4 x i32> "
                        + vectorValue(plan.other, index, start, temps));
            }
            line("store <4 x i32> " + v + ", ptr " + offset(ptr, start) + ", align 4");
        }
    }

    private boolean hasIndex(ParseTree node) {
        if (node instanceof Splc.IndexExprContext) return true;
        for (int i = 0; i < node.getChildCount(); i++) if (hasIndex(node.getChild(i))) return true;
        return false;
    }

    private record VectorDelta(String id, String op, String amount) {}
    private record Filter(String target, Splc.IndexExprContext element, Splc.ExpressionContext limit,
                          String predicate, int lowBits,
                          Splc.AdditiveExprContext yes, Splc.AdditiveExprContext no) {}

    // 分支只能加减常量、固定标量或条件已经读取的同一个元素，绝不投机读取另一个数组。
    private Splc.AdditiveExprContext contribution(Splc.BlockContext block, String element, String index) {
        if (block.statement().size() != 1) return null;
        var stmt = block.statement(0).expressionStatement();
        if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                || !(a.expression(0) instanceof Splc.IdentifierExprContext id) || !safeCandidate(id)
                || !(a.expression(1) instanceof Splc.AdditiveExprContext sum)
                || !id.getText().equals(sum.expression(0).getText())) return null;
        var term = sum.expression(1);
        return term.getText().equals(element) || fixedIndex(term, index, id.getText()) ? sum : null;
    }

    private Filter filterPlan(Splc.IfStatementContext branch, String index) {
        var test = branch.expression();
        int op;
        if (test instanceof Splc.RelationalExprContext r) op = r.op.getType();
        else if (test instanceof Splc.EqualityExprContext eq) op = eq.op.getType();
        else return null;
        var args = test.getRuleContexts(Splc.ExpressionContext.class);
        var left = args.get(0);
        var limit = args.get(1);
        int mask = -1;
        while (left instanceof Splc.ParenExprContext p) left = p.expression();
        // 只判断整除性：负数同样能用低位判零，但不能把一般的有符号余数替换为按位与。
        if (left instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MOD
                && test instanceof Splc.EqualityExprContext && limit.getText().equals("0")
                && m.expression(1) instanceof Splc.NumberExprContext n) {
            int d = Integer.parseUnsignedInt(n.getText());
            if (d <= 0 || Integer.bitCount(d) != 1) return null;
            mask = d - 1;
            left = m.expression(0);
        }
        if (!(left instanceof Splc.IndexExprContext element) || !mapOperand(element, index, null)) return null;
        var yes = contribution(branch.block(0), element.getText(), index);
        if (yes == null) return null;
        String name = yes.expression(0).getText();
        if (name.equals(index) || !fixedIndex(limit, index, name)) return null;
        var no = branch.ELSE() == null ? null : contribution(branch.block(1), element.getText(), index);
        if (branch.ELSE() != null && (no == null || !no.expression(0).getText().equals(name))) return null;
        return new Filter(name, element, limit, ICMP_PREDS.get(op), mask, yes, no);
    }

    private String signedPart(Splc.AdditiveExprContext sum, String elements) {
        if (sum == null) return "zeroinitializer";
        var term = sum.expression(1);
        String v = term instanceof Splc.IndexExprContext ? elements : broadcast(value(term).value);
        return sum.op.getType() == SplLexer.PLUS ? v : pure("sub <4 x i32> zeroinitializer, " + v);
    }

    private VectorDelta filterDelta(Filter f) {
        String ptr = lvalue(f.element).ptr;
        String limit = broadcast(value(f.limit).value);
        String total = null;
        for (int start = 0; start < 8; start += 4) {
            String v = vectorLoad(ptr, 1, start);
            String input = f.lowBits < 0 ? v : pure("and <4 x i32> " + v + ", " + broadcast("" + f.lowBits));
            String mask = pure("icmp " + f.predicate + " <4 x i32> " + input + ", " + limit);
            String part = pure("select <4 x i1> " + mask + ", <4 x i32> " + signedPart(f.yes, v)
                    + ", <4 x i32> " + signedPart(f.no, v));
            total = total == null ? part : pure("add <4 x i32> " + total + ", " + part);
        }
        return new VectorDelta(lookup(f.target).ptr, "add", total);
    }

    private boolean reads(ParseTree node, String name) {
        if (node instanceof Splc.IdentifierExprContext id) return id.getText().equals(name);
        for (int j = 0; j < node.getChildCount(); j++)
            if (reads(node.getChild(j), name)) return true;
        return false;
    }

    private List<VectorDelta> vectorReductions(Splc.WhileStatementContext c) {
        String index = ((Splc.RelationalExprContext) c.expression()).expression(0).getText();
        var stmts = c.block().statement();
        var branch = stmts.get(0).ifStatement();
        if (branch != null && stmts.size() == 2) {
            Filter f = filterPlan(branch, index);
            return f == null ? List.of() : List.of(filterDelta(f));
        }
        int k = 0;
        while (k < stmts.size() - 1 && stmts.get(k).localVarDef() != null) k++;
        if (k == stmts.size() - 1 || stmts.size() - 1 - k > 3) return List.of();
        List<Splc.AdditiveExprContext> reductions = new ArrayList<>();
        Set<String> targets = new HashSet<>();
        for (int j = k; j < stmts.size() - 1; j++) {
            var sum = reduction(stmts.get(j));
            if (sum == null || !targets.add(sum.expression(0).getText())) return List.of();
            reductions.add(sum);
        }
        var defs = vectorDefs(stmts.subList(0, k), index, null, targets);
        if (defs == null) return List.of();
        for (var sum : reductions)
            if (targets.stream().anyMatch(t -> reads(sum.expression(1), t))) return List.of();
        if (reductions.size() == 1 && k == 0) {
            var sum = reductions.get(0);
            var direct = strides(sum, index);
            if (direct != null) return List.of(stridedReduction(direct, lookup(sum.expression(0).getText()).ptr));
        }
        for (var sum : reductions)
            if (!mapOperand(sum.expression(1), index, null, defs.keySet())) return List.of();
        // 两组向量共享已读取的同下标元素，各个累加器之间不得有数据依赖。
        var lo = vectorTemps(defs, index, 0);
        var hi = vectorTemps(defs, index, 4);
        List<VectorDelta> result = new ArrayList<>();
        for (var sum : reductions) {
            String a = vectorValue(sum.expression(1), index, 0, lo);
            String b = vectorValue(sum.expression(1), index, 4, hi);
            result.add(new VectorDelta(lookup(sum.expression(0).getText()).ptr, ARITH_OPS.get(sum.op.getType()),
                    pure("add <4 x i32> " + a + ", " + b)));
        }
        return result;
    }

    private record Strides(Splc.ExpressionContext left, int stepA, Splc.ExpressionContext right, int stepB,
                           String op) {}

    private Strides strides(Splc.AdditiveExprContext sum, String index) {
        var term = sum.expression(1);
        String target = sum.expression(0).getText();
        Splc.ExpressionContext left = term, right = null;
        if (term instanceof Splc.MultiplicativeExprContext mul && mul.op.getType() == SplLexer.MUL) {
            left = mul.expression(0);
            right = mul.expression(1);
        }
        int stepA = stride(left, index, target);
        int stepB = right == null ? 1 : stride(right, index, target);
        if (stepA == 0 || stepB == 0) return null;
        return new Strides(left, stepA, right, stepB, ARITH_OPS.get(sum.op.getType()));
    }

    private Var arrayRoot(Splc.ExpressionContext e) {
        while (e instanceof Splc.IndexExprContext item) e = item.expression(0);
        return lookup(e.getText());
    }

    private record ArrayReduction(ArrayAccess access, Splc.IndexExprContext dst, Strides inputs) {}

    // 确认每个数组访问的基址。目标数组只允许同一元素，其他数组要么独立，要么由入口检查。
    private boolean elementUses(ParseTree node, String target, ArrayAccess access) {
        if (node instanceof Splc.AssignmentExprContext || node instanceof Splc.CallExprContext) return false;
        if (node instanceof Splc.IndexExprContext item) {
            if (item.getText().equals(target)) return true;
            Splc.ExpressionContext base = item;
            while (base instanceof Splc.IndexExprContext index) {
                if (!elementUses(index.expression(1), target, access)) return false;
                base = index.expression(0);
            }
            if (!(base instanceof Splc.IdentifierExprContext)) return false;
            Var src = lookup(base.getText());
            // 拆成标量的局部数组没有实际指针，也不可能与形参共享存储。
            return parts.containsKey(src.ptr) || access.accepts(src, false);
        }
        if (node instanceof Splc.FieldExprContext) return false;
        for (int j = 0; j < node.getChildCount(); j++)
            if (!elementUses(node.getChild(j), target, access)) return false;
        return true;
    }

    private String promotedElement;

    // 对无法向量化的单元素更新保留逐轮求值顺序。两个分支都必须写同一个地址。
    private boolean promoteElement(Splc.WhileStatementContext c, Set<String> written, int step) {
        if (c.block().statement().size() != 2 || !(c.expression() instanceof Splc.RelationalExprContext test))
            return false;
        var stmt = c.block().statement(0);
        var branch = stmt.ifStatement();
        if (branch != null && branch.ELSE() == null) return false;
        var first = branch == null ? stmt : branch.block(0).statement(0);
        var expr = first.expressionStatement();
        if (expr == null || !(expr.expression() instanceof Splc.AssignmentExprContext set)
                || !(set.expression(0) instanceof Splc.IndexExprContext dst)) return false;
        String index = test.expression(0).getText(), key = dst.getText();
        Splc.ExpressionContext root = dst;
        while (root instanceof Splc.IndexExprContext item) {
            if (!fixedIndex(item.expression(1), index, "")) return false;
            root = item.expression(0);
        }
        if (!(root instanceof Splc.IdentifierExprContext)) return false;
        Var base = lookup(root.getText());
        Ty type = base.type;
        for (var e = (Splc.ExpressionContext) dst; e instanceof Splc.IndexExprContext item; e = item.expression(0))
            type = ((ArrayTy) type).element;
        if (type != INT || parts.containsKey(base.ptr)) return false;
        if (step == 1 && planArrayReduction(c, index) != null) return false;
        var access = new ArrayAccess(base);
        if (!elementUses(set.expression(1), key, access)) return false;
        if (branch != null) {
            var other = branch.block(1).statement(0).expressionStatement();
            if (other == null || !(other.expression() instanceof Splc.AssignmentExprContext alt)
                    || !alt.expression(0).getText().equals(key)
                    || !elementUses(branch.expression(), key, access)
                    || !elementUses(alt.expression(1), key, access)) return false;
        }
        String active = guardArrays(truth(value(test)), access);
        String origin = currentLabel, run = lab("element.run"), end = lab("element.end");
        var before = new LinkedHashMap<>(locals);
        line("br i1 " + active + ", label %" + run + ", label %" + end);
        mark(run);
        Var slot = lvalue(dst);
        scopes.push(new HashMap<>());
        scalar(key, load(slot).value);
        promotedElement = key;
        Set<String> updated = new LinkedHashSet<>(written);
        updated.add(key);
        unrolled(c, updated, step, Map.of());
        loops.getLast().scalarTail = true;
        emitLoop(c, updated);
        store(slot, load(lookup(key)));
        promotedElement = null;
        popScope();
        String latch = jumpIfOpen(end);
        mark(end);
        merge(before, origin, latch);
        // 相交时从原计数器开始执行。成功路径的计数器已经到达终点。
        if (!access.checks.isEmpty()) emitLoop(c, written);
        return true;
    }

    // c[i][j] 在整段循环中地址固定，且输入与它不重叠，才可合并对该元素的读写。
    private ArrayReduction planArrayReduction(Splc.WhileStatementContext c, String index) {
        if (c.block().statement().size() != 2) return null;
        var stmt = c.block().statement(0).expressionStatement();
        if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext set)
                || !(set.expression(0) instanceof Splc.IndexExprContext dst)
                || !(set.expression(1) instanceof Splc.AdditiveExprContext sum)
                || !dst.getText().equals(sum.expression(0).getText())) return null;
        Splc.ExpressionContext root = dst;
        while (root instanceof Splc.IndexExprContext item) {
            if (!fixedIndex(item.expression(1), index, "")) return null;
            root = item.expression(0);
        }
        if (!(root instanceof Splc.IdentifierExprContext)) return null;
        Var base = lookup(root.getText());
        if (parts.containsKey(base.ptr)) return null;
        Strides inputs = strides(sum, index);
        if (inputs == null) return null;
        ArrayAccess access = new ArrayAccess(base);
        if (!access.accepts(arrayRoot(inputs.left), false)
                || inputs.right != null && !access.accepts(arrayRoot(inputs.right), false)) return null;
        return new ArrayReduction(access, dst, inputs);
    }

    private VectorDelta stridedReduction(Strides inputs, String id) {
        String a = lvalue(inputs.left).ptr;
        String b = inputs.right != null ? lvalue(inputs.right).ptr : null;
        String total = null;
        for (int j = 0; j < 8; j += 4) {
            String part = vectorLoad(a, inputs.stepA, j);
            if (b != null) part = pure("mul <4 x i32> " + part + ", " + vectorLoad(b, inputs.stepB, j));
            total = total == null ? part : pure("add <4 x i32> " + total + ", " + part);
        }
        return new VectorDelta(id, inputs.op, total);
    }

    // 四条通道在循环内独立累加，只在退出时做一次横向求和。未进入批量循环时贡献为零。
    private String horizontalSum(String total) {
        for (String mask : List.of("<i32 2, i32 3, i32 0, i32 1>", "<i32 1, i32 0, i32 3, i32 2>")) {
            String swapped = pure("shufflevector <4 x i32> " + total + ", <4 x i32> poison, <4 x i32> " + mask);
            total = pure("add <4 x i32> " + total + ", " + swapped);
        }
        return pure("extractelement <4 x i32> " + total + ", i32 0");
    }

    // 批次内的非负计数器。连续的取模只需在第一个下标计算一次商。
    private record Batch(String first, String current, int offset, Map<String, String> scaled) {}
    private Batch batch;

    // 只接受直线的取模递推，不含局部遮蔽、嵌套赋值、调用或条件更新。
    private record ModUpdate(Splc.MultiplicativeExprContext expr, int modulus) {}

    private Map<String, ModUpdate> moduloChain(Splc.WhileStatementContext c, Set<String> written) {
        var ss = c.block().statement();
        Map<String, ModUpdate> mods = new LinkedHashMap<>();
        for (int j = 0; j < ss.size() - 1; j++) {
            var stmt = ss.get(j).expressionStatement();
            if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                    || !(a.expression(0) instanceof Splc.IdentifierExprContext id) || !safeCandidate(id)
                    || !(unparen(a.expression(1)) instanceof Splc.MultiplicativeExprContext m)
                    || m.op.getType() != SplLexer.MOD || !invariantTerm(m, "", "")) return Map.of();
            var d = unparen(m.expression(1));
            // 特化函数中的常量除数也可用，但循环不能给这个参数重新赋值。
            if (d instanceof Splc.IdentifierExprContext && safeCandidate(d)) {
                if (written.contains(d.getText())) return Map.of();
            } else if (!(d instanceof Splc.NumberExprContext)) return Map.of();
            Integer modulus = integerConstant(value(d).value);
            if (modulus == null || modulus <= 0 || mods.put(id.getText(), new ModUpdate(m, modulus)) != null)
                return Map.of();
        }
        return mods;
    }

    private boolean needsPeel(Map<String, ModUpdate> mods) {
        for (var e : mods.entrySet())
            if (bound(locals.get(lookup(e.getKey()).ptr)) >= (1L << 31)
                    && reads(e.getValue().expr, e.getKey())) return true;
        return false;
    }

    private Range estimate(Splc.ExpressionContext expr, Map<String, Range> state) {
        var e = unparen(expr);
        if (e instanceof Splc.NumberExprContext n) return range(Integer.toString(Integer.parseUnsignedInt(n.getText())));
        if (e instanceof Splc.IdentifierExprContext id) {
            if (state.containsKey(id.getText())) return state.get(id.getText());
            return range(locals.get(lookup(id.getText()).ptr));
        }
        if (e instanceof Splc.AdditiveExprContext a)
            return estimate(a.expression(0), state).apply(ARITH_OPS.get(a.op.getType()), estimate(a.expression(1), state));
        if (e instanceof Splc.MultiplicativeExprContext m)
            return estimate(m.expression(0), state).apply(ARITH_OPS.get(m.op.getType()), estimate(m.expression(1), state));
        return Range.FULL;
    }

    private void loopRanges(Map<String, ModUpdate> mods, Map<String, String> before) {
        if (mods.isEmpty()) return;
        Map<String, Range> entry = new LinkedHashMap<>();
        for (var e : mods.entrySet()) {
            String id = lookup(e.getKey()).ptr;
            long max = e.getValue().modulus - 1L;
            entry.put(e.getKey(), range(before.get(id)).union(new Range(0, max)));
        }
        // 先尝试非负余数。按源程序顺序模拟一轮，放宽所有未被回边保持的界，直到闭合。
        boolean changed;
        do {
            var state = new HashMap<>(entry);
            changed = false;
            for (var e : mods.entrySet()) {
                String key = e.getKey();
                Range next = estimate(e.getValue().expr, state);
                state.put(key, next);
                Range old = entry.get(key);
                if (next.lo < old.lo) {
                    long max = e.getValue().modulus - 1L;
                    entry.put(key, old.union(next).union(new Range(-max, max)));
                    changed = true;
                }
            }
        } while (changed);
        entry.forEach((key, span) -> ranges.put(locals.get(lookup(key).ptr), span));
    }

    // 复用原来的展开循环作为回退路径；两条路径共用最后不足一个周期的标量循环。
    private void runBatches(Splc.WhileStatementContext c, Set<String> written, int step,
                            Map<String, ModUpdate> mods) {
        if (step != 1 || !(c.expression() instanceof Splc.RelationalExprContext test)
                || test.op.getType() != SplLexer.LT || !tryAffineBatch(c, test, mods, written))
            unrolled(c, written, step, mods);
    }

    private boolean tryAffineBatch(Splc.WhileStatementContext c, Splc.RelationalExprContext test,
                                   Map<String, ModUpdate> mods, Set<String> written) {
        String index = test.expression(0).getText(), counter = lookup(index).ptr;
        Integer start = integerConstant(locals.get(counter));
        if (start == null || start < 0 || start > Integer.MAX_VALUE - 1024) return false;
        var ss = c.block().statement();
        int n = ss.size() - 1;
        if (n < 1 || n > 4) return false;
        List<String> names = new ArrayList<>(), ids = new ArrayList<>();
        List<Splc.ExpressionContext> formulas = new ArrayList<>();
        int mod = mods.isEmpty() ? 0 : mods.values().iterator().next().modulus;
        // 最多四个状态量和一个下标，保证点积不会溢出有符号 i64。
        if (mod == 1 || mod > 1_000_000_000) return false;
        for (int j = 0; j < n; j++) {
            var stmt = ss.get(j).expressionStatement();
            if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                    || !(a.expression(0) instanceof Splc.IdentifierExprContext id) || !safeCandidate(id)
                    || names.contains(id.getText())) return false;
            names.add(id.getText());
            ids.add(lookup(id.getText()).ptr);
            if (mod != 0) {
                ModUpdate update = mods.get(id.getText());
                if (update.modulus != mod) return false;
                formulas.add(update.expr.expression(0));
            } else formulas.add(a.expression(1));
        }
        AffineBatch plan = new AffineBatch(names, index, mod);
        long[][] matrix = plan.compose(formulas, start);
        if (matrix == null) return false;
        int period = plan.period();
        String limit = value(test.expression(1)).value;
        long minimum = (long) start + Math.max(128, period);
        if (minimum > Integer.MAX_VALUE || constant(limit) && Integer.parseInt(limit) < minimum) return false;

        // 有符号 % 只有在被除数非负且没有 i32 回绕时才能当成数学取模。
        // 用区间证明每轮成立，入口再检查实际初值。普通 i32 运算直接在模 2^32 下合成。
        int cap = Integer.MAX_VALUE;
        if (mod != 0) {
            Map<String, Range> state = new HashMap<>();
            for (String name : names) state.put(name, new Range(0, mod - 1L));
            while (true) {
                state.put(index, new Range(start, cap - 1L));
                if (formulas.stream().allMatch(e -> estimate(e, state).lo >= 0)) break;
                cap /= 2;
                if (cap < minimum) return false;
            }
        }
        String ok = pure("icmp sge i32 " + limit + ", " + minimum);
        if (cap < Integer.MAX_VALUE)
            ok = pure("and i1 " + ok + ", " + pure("icmp sle i32 " + limit + ", " + cap));
        if (mod != 0) for (String id : ids)
            ok = pure("and i1 " + ok + ", " + pure("icmp ult i32 " + locals.get(id) + ", " + mod));

        String table = "@.spl.powers." + batchTables++;
        declarations.append(plan.table(matrix, table));
        String fast = lab("batch"), slow = lab("batch.fallback"), done = lab("batch.end");
        String origin = currentLabel;
        var before = new LinkedHashMap<>(locals);
        String count = pure("udiv i32 " + calc("sub", limit, start.toString()) + ", " + period);
        line("br i1 " + ok + ", label %" + fast + ", label %" + slow);
        mark(fast);
        int header = body.length();
        var phis = loopPhis(written);
        String bits = tmp(), offset = tmp(), span = tmp();
        String half = emitTemporary("lshr i32 " + bits + ", 1");
        String next = emitTemporary("add i32 " + offset + ", " + n * (n + 2));
        String twice = emitTemporary("shl i32 " + span + ", 1");
        String odd = emitTemporary("trunc i32 " + bits + " to i1");
        List<String> inputs = new ArrayList<>();
        for (String id : ids) inputs.add(locals.get(id));
        inputs.add(locals.get(counter));
        String ty = mod == 0 ? "i32 " : "i64 ";
        if (mod != 0) inputs.replaceAll(v -> emitTemporary("zext i32 " + v + " to i64"));
        for (int j = 0; j < n; j++) {
            String result = batchRow(table, offset, j, inputs, ty, mod);
            String id = ids.get(j);
            locals.put(id, emitTemporary("select i1 " + odd + ", i32 " + result + ", i32 " + locals.get(id)));
        }
        String delta = emitTemporary("select i1 " + odd + ", i32 " + span + ", i32 0");
        locals.put(counter, emitTemporary("add i32 " + locals.get(counter) + ", " + delta));
        String more = emitTemporary("icmp ne i32 " + half + ", 0");
        body.insert(header, batchPhi(bits, count, half, origin, fast)
                + batchPhi(offset, "0", next, origin, fast) + batchPhi(span, "" + period, twice, origin, fast));
        finishPhis(header, phis, before, origin);
        line("br i1 " + more + ", label %" + fast + ", label %" + done);
        var solved = locals;
        locals = before;
        mark(slow);
        unrolled(c, written, 1, mods);
        String latch = jumpIfOpen(done);
        mark(done);
        merge(solved, fast, latch);
        return true;
    }

    private String batchPhi(String name, String initial, String next, String origin, String loop) {
        return "  " + name + " = phi i32 [ " + initial + ", %" + origin + " ], [ " + next + ", %" + loop + " ]\n";
    }

    private String batchRow(String table, String offset, int row, List<String> inputs, String ty, int mod) {
        String sum = null;
        int width = inputs.size() + 1;
        for (int j = 0; j < width; j++) {
            String pos = emitTemporary("add i32 " + offset + ", " + (row * width + j));
            String ptr = emitTemporary("getelementptr i32, ptr " + table + ", i32 " + pos);
            String term = emitTemporary("load i32, ptr " + ptr);
            if (mod != 0) term = emitTemporary("zext i32 " + term + " to i64");
            if (j < inputs.size()) term = emitTemporary("mul " + ty + term + ", " + inputs.get(j));
            sum = sum == null ? term : emitTemporary("add " + ty + sum + ", " + term);
        }
        if (mod == 0) return sum;
        String r = emitTemporary("urem i64 " + sum + ", " + mod);
        return emitTemporary("trunc i64 " + r + " to i32");
    }


    // 批量循环先检查能否进入第一组，后续在循环尾判断，余数由原来的循环处理。
    private void unrolled(Splc.WhileStatementContext c, Set<String> written, int step,
                          Map<String, ModUpdate> mods) {
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        String id = lookup(args.get(0).getText()).ptr;
        String i = locals.get(id), limit = value(args.get(1)).value;
        boolean vector = step == 1 && c.expression() instanceof Splc.RelationalExprContext;
        int width = 8;
        // 保留靠近 INT_MAX 的尾部给普通循环，给下标乘加的溢出证明留出余量。
        // 上界是常量时直接采用它，动态上界只影响批量循环，不改变原循环的终点。
        int ceiling = Integer.MAX_VALUE - (1 << 20);
        boolean nonnegativeStart = step > 0 && constant(i) && Integer.parseInt(i) >= 0;
        if (constant(limit)) ceiling = Integer.parseInt(limit);
        else if (nonnegativeStart) {
            String large = pure("icmp sgt i32 " + limit + ", " + ceiling);
            limit = pure("select i1 " + large + ", i32 " + ceiling + ", i32 " + limit);
        }
        // 用有符号比较确定方向，再用无符号距离证明整批更新不会越界。
        // <= 和 >= 的边界项留给原循环，避免对 INT_MAX 加一或 INT_MIN 减一。
        String lo = step > 0 ? i : limit, hi = step > 0 ? limit : i;
        String less = pure("icmp slt i32 " + lo + ", " + hi);
        String distance = pure("sub i32 " + hi + ", " + lo);
        String enough = pure("icmp uge i32 " + distance + ", " + (Math.abs(step) * width));
        String enter = pure("and i1 " + less + ", " + enough);
        VectorMap map = vector ? planMap(c) : null;
        ArrayReduction array = vector && map == null ? planArrayReduction(c, args.get(0).getText()) : null;
        if (map != null) enter = guardArrays(enter, map.access);
        if (array != null) enter = guardArrays(enter, array.access);
        String loop = lab("unroll.body"), end = lab("unroll.end"), origin = currentLabel;
        var before = new LinkedHashMap<>(locals);
        line("br i1 " + enter + ", label %" + loop + ", label %" + end);
        mark(loop);
        int header = body.length();
        var phis = loopPhis(written);
        String first = locals.get(id);
        if (nonnegativeStart && ceiling > 0) ranges.put(first, new Range(0, (long) ceiling - 1));
        loopRanges(mods, before);
        List<VectorDelta> reductions = array != null ? List.of(stridedReduction(array.inputs, null))
                : vector && map == null ? vectorReductions(c) : List.of();
        List<String> totals = new ArrayList<>();
        for (var reduction : reductions) {
            String lanes = array == null ? phis.remove(reduction.id) : tmp();
            if (array == null) locals.put(reduction.id, before.get(reduction.id));
            String next = pure("add <4 x i32> " + lanes + ", " + reduction.amount);
            totals.add(next);
            body.insert(header, "  " + lanes + " = phi <4 x i32> [ zeroinitializer, %" + origin
                    + " ], [ " + next + ", %" + currentLabel + " ]\n");
        }
        if (map != null) vectorMap(map);
        if (!reductions.isEmpty() || map != null) {
            locals.put(id, pure("add i32 " + first + ", 8"));
        } else {
            // 多条取模递推的依赖链限制并行度，缩短基本块。仍保留分支累加的八轮展开。
            if (mods.size() > 1 || c.block().getStop().getTokenIndex() - c.block().getStart().getTokenIndex() > 55)
                width = 4;
            Map<String, String> scaled = new LinkedHashMap<>();
            for (int j = 0; j < width; j++) {
                if (nonnegativeStart && ceiling > 0) {
                    batch = new Batch(first, locals.get(id), j * step, scaled);
                    ranges.put(locals.get(id), new Range(0, (long) ceiling - 1));
                }
                block(c.block(), true);
                batch = null;
                locals.put(id, pure("add i32 " + first + ", " + ((j + 1) * step)));
            }
            // 跨批次维护 k*i。只引入 i32 整数递推，保留原下标回绕和 GEP 语义。
            for (var entry : scaled.entrySet()) {
                String k = entry.getKey(), phi = entry.getValue();
                String seed = calc("mul", k, i);
                String delta = calc("mul", k, Integer.toString(width * step));
                String next = pure("add i32 " + phi + ", " + delta);
                body.insert(header, "  " + phi + " = phi i32 [ " + seed + ", %" + origin
                        + " ], [ " + next + ", %" + currentLabel + " ]\n");
            }
        }
        String remaining = step > 0 ? pure("sub i32 " + limit + ", " + locals.get(id))
                : pure("sub i32 " + locals.get(id) + ", " + limit);
        String again = pure("icmp uge i32 " + remaining + ", " + (Math.abs(step) * width));
        line("br i1 " + again + ", label %" + loop + ", label %" + end);
        finishPhis(header, phis, before, origin);
        String latch = currentLabel;
        mark(end);
        merge(before, origin, latch);
        // 所有出口 phi 必须排在横向求和的普通指令之前。
        totals.replaceAll(next -> emitTemporary("phi <4 x i32> [ zeroinitializer, %" + origin
                + " ], [ " + next + ", %" + latch + " ]"));
        if (array != null) {
            // 若整批未执行（包括别名回退），不得提前读写目标，余项由原循环处理。
            String commit = lab("reduce.store"), done = lab("reduce.done");
            line("br i1 " + enter + ", label %" + commit + ", label %" + done);
            mark(commit);
            Var dst = lvalue(array.dst);
            store(dst, arithmetic(array.inputs.op, load(dst).value, horizontalSum(totals.get(0))));
            line("br label %" + done);
            mark(done);
        } else {
            for (int j = 0; j < totals.size(); j++) {
                VectorDelta r = reductions.get(j);
                locals.put(r.id, calc(r.op, locals.get(r.id), horizontalSum(totals.get(j))));
            }
        }
    }

    private Map<String, String> loopPhis(Set<String> written) {
        Map<String, String> phis = new LinkedHashMap<>();
        for (String name : written) {
            Var v = lookup(name);
            if (v != null) addPhis(v, phis);
        }
        return phis;
    }

    private void addPhis(Var v, Map<String, String> phis) {
        if (parts.containsKey(v.ptr)) {
            for (Var field : parts.get(v.ptr)) addPhis(field, phis);
        } else if (locals.containsKey(v.ptr)) {
            String r = tmp();
            phis.put(v.ptr, r);
            locals.put(v.ptr, r);
        }
    }

    private void emitLoop(Splc.WhileStatementContext c, Set<String> written) {
        String test = lab("while.test"), loop = lab("while.body"), end = lab("while.end");
        String origin = currentLabel;
        line("br label %" + test);
        mark(test);
        int header = body.length();
        var before = new LinkedHashMap<>(locals);
        var phis = loopPhis(written);
        String cond = truth(value(c.expression()));
        // 条件本身也可能赋值，退出时必须使用求值后的状态。
        var exit = new LinkedHashMap<>(locals);
        line("br i1 " + cond + ", label %" + loop + ", label %" + end);
        mark(loop);
        block(c.block(), true);
        jumpIfOpen(test);
        finishPhis(header, phis, before, origin);
        locals = exit;
        mark(end);
    }

    // 循环体生成完才知道回边的真实标签及各变量的最终值。
    private void finishPhis(int header, Map<String, String> phis, Map<String, String> before, String origin) {
        StringBuilder prefix = new StringBuilder();
        phis.forEach((id, r) -> {
            prefix.append("  ").append(r).append(" = phi i32 [ ").append(before.get(id))
                    .append(", %").append(origin).append(" ]");
            if (!terminated) prefix.append(", [ ").append(locals.get(id))
                    .append(", %").append(currentLabel).append(" ]");
            prefix.append('\n');
        });
        body.insert(header, prefix);
    }

    private Val load(Var v) {
        if (locals.containsKey(v.ptr)) return new Val(v.type, locals.get(v.ptr));
        if (parts.containsKey(v.ptr)) {
            String aggregate = "zeroinitializer";
            var fields = parts.get(v.ptr);
            for (int j = 0; j < fields.size(); j++) {
                Val field = load(fields.get(j));
                aggregate = pure("insertvalue " + v.type.ir() + " " + aggregate + ", "
                        + field.type.ir() + " " + field.value + ", " + j);
            }
            return new Val(v.type, aggregate);
        }
        if (v.type == INT && memory.containsKey(v.ptr)) return new Val(INT, memory.get(v.ptr));
        String r = emitTemporary("load " + v.type.ir() + ", ptr " + v.ptr);
        if (v.type == INT) memory.put(v.ptr, r);
        return new Val(v.type, r);
    }

    // 读取变量、字段和数组元素时先求地址，再用 load 取值。
    private Val value(Splc.ExpressionContext e) {
        if (e instanceof Splc.NumberExprContext x)
            return new Val(INT, Integer.toString(Integer.parseUnsignedInt(x.Number().getText())));
        if (e instanceof Splc.ParenExprContext x) return value(x.expression());
        if (e instanceof Splc.IdentifierExprContext || e instanceof Splc.IndexExprContext
                || e instanceof Splc.FieldExprContext) {
            Var v = address(e, true);
            return locals.containsKey(v.ptr) ? new Val(INT, locals.get(v.ptr)) : load(v);
        }
        if (e instanceof Splc.CallExprContext x) return call(x);
        if (e instanceof Splc.AssignmentExprContext x) {
            Var dst = lvalue(x.expression(0));
            Val v = value(x.expression(1));
            store(dst, v);
            // 返回右值本身以支持链式/嵌套赋值（如 a = b = 1）。
            return v;
        }
        if (e instanceof Splc.UnaryExprContext x) {
            Val a = value(x.expression());
            require(INT, a.type);
            int op = x.op.getType();
            if (op == SplLexer.PLUS) return a;
            if (op == SplLexer.MINUS) return arithmetic("sub", "0", a.value);
            return compare("eq", a.value, "0");
        }
        if (e instanceof Splc.AndExprContext x)
            return logical(x.expression(0), x.expression(1), true);
        if (e instanceof Splc.OrExprContext x)
            return logical(x.expression(0), x.expression(1), false);
        List<Splc.ExpressionContext> es = e.getRuleContexts(Splc.ExpressionContext.class);
        Val a = value(es.get(0)), b = value(es.get(1));
        require(INT, a.type);
        require(INT, b.type);
        if (e instanceof Splc.PowerExprContext) return power(a, b);
        int op;
        if (e instanceof Splc.MultiplicativeExprContext x) op = x.op.getType();
        else if (e instanceof Splc.AdditiveExprContext x) op = x.op.getType();
        else if (e instanceof Splc.RelationalExprContext x) op = x.op.getType();
        else if (e instanceof Splc.EqualityExprContext x) op = x.op.getType();
        else throw new IllegalStateException();
        String inst = ARITH_OPS.get(op);
        if (inst != null) return arithmetic(inst, a.value, b.value);
        return compare(ICMP_PREDS.get(op), a.value, b.value);
    }

    private Val power(Val base, Val exponent) {
        Integer n = integerConstant(exponent.value);
        if (n == null || (n > 16 && !constant(base.value))) {
            String call = "call i32 @__spl_pow(i32 " + base.value + ", i32 " + exponent.value + ")";
            return new Val(INT, emitTemporary(call));
        }
        if (n < 0) return new Val(INT, "0");
        Val result = new Val(INT, "1");
        while (n > 0) {
            if ((n & 1) != 0) result = arithmetic("mul", result.value, base.value);
            n >>= 1;
            if (n > 0) base = arithmetic("mul", base.value, base.value);
        }
        return result;
    }

    // 仅接收无副作用指令。除法和取模可能除零，不能提前到循环入口。
    private String pure(String instruction) {
        if (!instruction.startsWith("sdiv ") && !instruction.startsWith("srem ")) {
            for (var loop : loops) {
                if (!loop.available(instruction)) continue;
                return loop.values.computeIfAbsent(instruction, key -> {
                    String r = tmp();
                    loop.moved.add(r);
                    loop.code.append("  ").append(r).append(" = ").append(key).append('\n');
                    return r;
                });
            }
        }
        return expressions.computeIfAbsent(instruction, this::emitTemporary);
    }

    private boolean constant(String s) {
        return !s.startsWith("%");
    }

    private Integer integerConstant(String operand) {
        return constant(operand) ? Integer.valueOf(operand) : null;
    }

    private Val compare(String op, String a, String b) {
        if (constant(a) && constant(b)) {
            int x = Integer.parseInt(a), y = Integer.parseInt(b);
            boolean result = switch (op) {
                case "slt" -> x < y;
                case "sle" -> x <= y;
                case "sgt" -> x > y;
                case "sge" -> x >= y;
                case "eq" -> x == y;
                case "ne" -> x != y;
                default -> throw new IllegalArgumentException(op);
            };
            return new Val(INT, result ? "1" : "0");
        }
        Range x = range(a), y = range(b);
        if (x.hi < y.lo || x.lo > y.hi || x.lo == x.hi && y.lo == y.hi)
            return compare(op, Long.toString(x.lo), Long.toString(y.lo));
        return asInt(pure("icmp " + op + " i32 " + a + ", " + b));
    }

    private Val asInt(String flag) {
        String r = pure("zext i1 " + flag + " to i32");
        predicates.put(r, flag);
        ranges.put(r, Range.BOOL);
        return new Val(INT, r);
    }

    private Range range(String v) {
        if (v == null) return Range.FULL;
        if (!constant(v)) return ranges.getOrDefault(v, Range.FULL);
        int c = Integer.parseInt(v);
        return new Range(c, c);
    }

    private long bound(String v) { return range(v).magnitude(); }

    private String mergedInt(String a, String b, String instruction) {
        String r = emitTemporary(instruction);
        Range span = range(a).union(range(b));
        if (!span.equals(Range.FULL)) ranges.put(r, span);
        return r;
    }

    private Val arithmetic(String op, String a, String b) {
        // 交换律运算统一把常量放右侧，范围分析和指令选择共用这一约定。
        if ((op.equals("add") || op.equals("mul")) && constant(a) && !constant(b))
            return arithmetic(op, b, a);
        // 相邻整数常量在模 2^32 下合并，不能将这条等式当作不会溢出的证明。
        boolean mul = op.equals("mul");
        boolean combine = !constant(a) && constant(b) && (mul || op.equals("add") || op.equals("sub"));
        if (combine) {
            ConstantOp prev = constantOps.get(a);
            if (prev != null && prev.multiply == mul) {
                int c = Integer.parseInt(b);
                int merged = mul ? prev.literal * c : prev.literal + (op.equals("sub") ? -c : c);
                return arithmetic(mul ? "mul" : "add", prev.input, Integer.toString(merged));
            }
        }
        Val result = simplify(op, a, b);
        String r = result.value;
        if (constant(r) || r.equals(a) || r.equals(b)) return result;
        if (combine) {
            int c = Integer.parseInt(b);
            constantOps.put(r, new ConstantOp(a, op.equals("sub") ? -c : c, mul));
        }
        Range span = range(a).apply(op, range(b));
        if (!span.equals(Range.FULL)) {
            ranges.put(r, span);
            // 宽乘法分配要求中间的 i32 加乘本身不回绕。
            if (op.equals("mul") && constant(b)) products.put(r, new Product(a, Integer.parseInt(b)));
            if (op.equals("add")) sums.put(r, new Sum(a, b));
        }
        return result;
    }

    // 到这里两个操作数的副作用已经执行，化简不会丢失 read、函数调用或赋值。
    private Val simplify(String op, String a, String b) {
        boolean division = op.equals("sdiv") || op.equals("srem");
        Integer x = integerConstant(a), y = integerConstant(b);
        if (x != null && y != null && !(division && y == 0)) {
            int r = switch (op) {
                case "add" -> x + y;
                case "sub" -> x - y;
                case "mul" -> x * y;
                case "sdiv" -> x / y;
                case "srem" -> x % y;
                default -> throw new IllegalArgumentException(op);
            };
            return new Val(INT, Integer.toString(r));
        }
        if (op.equals("sub")) {
            if (a.equals(b)) return new Val(INT, "0");
            // (v + c) - v 在 i32 回绕时仍等于 c。
            ConstantOp prev = constantOps.get(a);
            if (prev != null && !prev.multiply && prev.input.equals(b))
                return new Val(INT, Integer.toString(prev.literal));
        }
        if (batch != null && op.equals("mul") && x == null && y == null) {
            String factor = a.equals(batch.current) ? b : b.equals(batch.current) ? a : null;
            if (factor != null && loops.getLast().available(factor)) {
                String phi = batch.scaled.computeIfAbsent(factor, key -> tmp());
                if (batch.offset == 0) return new Val(INT, phi);
                return new Val(INT, pure("add i32 " + phi + ", " + multiplyConstant(factor, batch.offset)));
            }
        }
        if (y != null) {
            if (y == 0 && !division) return new Val(INT, op.equals("mul") ? "0" : a);
            if (op.equals("mul")) return new Val(INT, multiplyConstant(a, y));
            if (division && y != 0) return divide(a, y, op.equals("srem"));
        }
        if (division && y == null && !loops.isEmpty()
                && !loops.getLast().scalarTail
                && loops.getLast().available(b) && !loops.getLast().available(a))
            return runtimeDivide(a, b, op.equals("srem"));
        return new Val(INT, pure(op + " i32 " + a + ", " + b));
    }

    // 循环不变除数：k = 31 + ceil(log2 d)，m = floor(2^k/d) + 1。
    // m < 2^32，乘积适合有符号 i64。非整除时缩放误差小于 1/d；
    // d 是 2 的幂时仅 a = INT_MIN 可达 1/d，此时必整除，负数加一仍正确。
    private Val runtimeDivide(String a, String b, boolean remainder) {
        String sign = pure("ashr i32 " + b + ", 31");
        String d = pure("sub i32 " + pure("xor i32 " + b + ", " + sign) + ", " + sign);
        // 预计算可能在零次循环前执行，不能在此引入除零。
        String zero = pure("icmp eq i32 " + d + ", 0");
        String safe = pure("select i1 " + zero + ", i32 1, i32 " + d);
        String divisor = pure("zext i32 " + safe + " to i64");
        usesCtlz = true;
        String prev = pure("sub i32 " + safe + ", 1");
        String zeros = pure("call i32 @llvm.ctlz.i32(i32 " + prev + ", i1 false)");
        String k = pure("zext i32 " + pure("sub i32 63, " + zeros) + " to i64");
        String scale = pure("shl i64 1, " + k);
        String m = pure("add i64 " + pure("udiv i64 " + scale + ", " + divisor) + ", 1");
        String x = pure("sext i32 " + a + " to i64");
        String product = pure("mul i64 " + x + ", " + m);
        String high = pure("ashr i64 " + product + ", " + k);
        String q = pure("trunc i64 " + high + " to i32");
        if (remainder) {
            String bias = pure("and i32 " + pure("ashr i32 " + a + ", 31") + ", " + d);
            String adjusted = pure("sub i32 " + a + ", " + bias);
            return arithmetic("sub", adjusted, pure("mul i32 " + q + ", " + d));
        }
        q = pure("add i32 " + q + ", " + pure("lshr i32 " + a + ", 31"));
        return arithmetic("sub", pure("xor i32 " + q + ", " + sign), sign);
    }

    // 2^k 及其相邻因子可用移位和一次加减表示。
    private String multiplyConstant(String a, int factor) {
        if (factor == 1) return a;
        if (factor == -1) return pure("sub i32 0, " + a);
        if (Integer.bitCount(factor) == 1)
            return pure("shl i32 " + a + ", " + Integer.numberOfTrailingZeros(factor));
        if (factor > 2) {
            int power = Integer.highestOneBit(factor + 1);
            if (factor == power - 1 || factor == power + 1) {
                String shifted = pure("shl i32 " + a + ", " + Integer.numberOfTrailingZeros(power));
                return pure((factor == power - 1 ? "sub" : "add") + " i32 " + shifted + ", " + a);
            }
        }
        return pure("mul i32 " + a + ", " + factor);
    }

    // (x*k + y)*m = x*(k*m) + y*m。两条乘法链可并行，最终缩放结果仍精确。
    private String scaled(String a, long m) {
        Sum sum = sums.get(a);
        if (sum != null && (products.containsKey(sum.left) || products.containsKey(sum.right))) {
            String left = multiplyWide(sum.left, m);
            String right = multiplyWide(sum.right, m);
            return pure("add i64 " + left + ", " + right);
        }
        return multiplyWide(a, m);
    }

    private String multiplyWide(String a, long m) {
        Product p = products.get(a);
        if (p != null) {
            m *= p.factor;
            a = p.input;
        }
        if (constant(a)) return Long.toString(Long.parseLong(a) * m);
        String wide = pure("sext i32 " + a + " to i64");
        return pure("mul i64 " + wide + ", " + m);
    }

    // 对非 2 的幂，用向上取整的倒数做宽乘法。缩放误差小于 1/d，负数需另做向零修正。
    private String reciprocalQuotient(String a, long d) {
        int bits = Long.SIZE - Long.numberOfLeadingZeros(bound(a) - 1);
        int k = bits + Long.SIZE - Long.numberOfLeadingZeros(d - 1);
        long m = ((1L << k) + d - 1) / d;
        int zeros = Long.numberOfTrailingZeros(m);
        String product = scaled(a, m >> zeros);
        String high = pure("ashr i64 " + product + ", " + (k - zeros));
        return pure("trunc i64 " + high + " to i32");
    }

    private Val divide(String a, int divisor, boolean remainder) {
        long d = Math.abs((long) divisor);
        if (d == 1 && remainder) return new Val(INT, "0");
        if (bound(a) < d) return new Val(INT, remainder ? a : "0");
        boolean unsigned = range(a).lo >= 0;
        String q = a;
        if (d > 1 && Long.bitCount(d) == 1) {
            if (unsigned && remainder) return new Val(INT, pure("and i32 " + a + ", " + (d - 1)));
            // 有符号右移向下取整，负数先加 d-1。
            String adjusted = unsigned ? a : pure("add i32 " + a + ", " + signMask(a, d - 1));
            q = pure((unsigned ? "lshr" : "ashr") + " i32 " + adjusted + ", " + Long.numberOfTrailingZeros(d));
        } else if (d > 1) {
            if (remainder && batch != null && batch.offset > 0 && batch.current.equals(a)
                    && d > batch.offset && d + batch.offset <= Integer.MAX_VALUE) {
                String base = divide(batch.first, divisor, true).value;
                String r = pure("add i32 " + base + ", " + batch.offset);
                String wrapped = pure("sub i32 " + r + ", " + d);
                String over = pure("icmp sge i32 " + r + ", " + d);
                return new Val(INT, pure("select i1 " + over + ", i32 " + wrapped + ", i32 " + r));
            }
            if (remainder && bound(a) < 2 * d) return smallRemainder(a, d);
            q = reciprocalQuotient(a, d);
            if (!unsigned) {
                // 取余时把修正移到被除数一侧，让符号处理与 q*d 并行。
                if (remainder) a = pure("sub i32 " + a + ", " + signMask(a, d));
                else q = pure("add i32 " + q + ", " + pure("lshr i32 " + a + ", 31"));
            }
        }
        if (remainder) return arithmetic("sub", a, pure("mul i32 " + q + ", " + d));
        return divisor < 0 ? arithmetic("sub", "0", q) : new Val(INT, q);
    }

    private String signMask(String a, long mask) {
        String sign = pure("ashr i32 " + a + ", 31");
        return pure("and i32 " + sign + ", " + mask);
    }

    // |a| < 2d，商只能是 -1、0、1。
    private Val smallRemainder(String a, long d) {
        Range span = range(a);
        if (span.lo >= d) return new Val(INT, calc("sub", a, "" + d));
        if (span.hi <= -d) return new Val(INT, calc("add", a, "" + d));
        if (span.lo > -d) {
            String over = pure("icmp sge i32 " + a + ", " + d);
            String smaller = pure("sub i32 " + a + ", " + d);
            return new Val(INT, pure("select i1 " + over + ", i32 " + smaller + ", i32 " + a));
        }
        if (span.hi < d) {
            String under = pure("icmp sle i32 " + a + ", " + (-d));
            String larger = pure("add i32 " + a + ", " + d);
            return new Val(INT, pure("select i1 " + under + ", i32 " + larger + ", i32 " + a));
        }
        String pos = pure("icmp sge i32 " + a + ", " + d);
        String neg = pure("icmp sle i32 " + a + ", " + (-d));
        String low = pure("sub i32 " + a + ", " + d);
        String high = pure("add i32 " + a + ", " + d);
        String partial = pure("select i1 " + pos + ", i32 " + low + ", i32 " + a);
        return new Val(INT, pure("select i1 " + neg + ", i32 " + high + ", i32 " + partial));
    }

    // 只引用已检查过的更早函数，按展开后的总成本限制代码增长，不展开递归环。
    private void registerInline(String name, Splc.FunctionDefContext f) {
        var ss = f.block().statement();
        if (ss.isEmpty()) return;
        int cost = inlineCost(f.block());
        if (cost > 80) return;
        List<String> params = new ArrayList<>();
        if (f.parameterList() != null)
            for (var p : f.parameterList().parameter()) params.add(p.variableDecl().Identifier().getText());
        Set<String> names = new HashSet<>(params);
        List<InlineStep> defs = new ArrayList<>();
        List<Guard> guards = new ArrayList<>();
        int end = ss.size() - 1;
        var last = ss.get(end);
        // 同时支持 if (...) { return a; } return b; 和显式的 else。
        if (end > 0 && last.returnStatement() != null && ss.get(end - 1).ifStatement() != null) end--;
        for (int i = 0; i < end; i++) {
            // 连续的提前返回，例如区间裁剪。拒绝在两个判断间穿插赋值。
            var early = ss.get(i).ifStatement();
            if (early != null) {
                if (early.ELSE() != null || early.block(0).statement().size() != 1
                        || early.block(0).statement(0).returnStatement() == null || !localNames(early, names)) return;
                guards.add(new Guard(early.expression(), early.block(0).statement(0).returnStatement().expression()));
                continue;
            }
            if (!guards.isEmpty()) return;
            var d = ss.get(i).localVarDef();
            if (d != null) {
                if (typeOf(d.variableDecl()) != INT || d.expression() == null
                        || !localNames(d.expression(), names)) return;
                String local = d.variableDecl().Identifier().getText();
                names.add(local);
                defs.add(new InlineStep(local, d.expression(), true));
            } else {
                var stmt = ss.get(i).expressionStatement();
                if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                        || !(a.expression(0) instanceof Splc.IdentifierExprContext id)
                        || !localNames(a, names)) return;
                defs.add(new InlineStep(id.getText(), a.expression(1), false));
            }
        }
        if (!localNames(last, names)) return;
        if (end == ss.size() - 1 && last.returnStatement() != null) {
            inlineable.put(name, new Inline(params, defs, guards, last.returnStatement().expression(), -1, null, null, null, cost));
            return;
        }
        var branch = ss.get(end).ifStatement();
        if (branch == null || !localNames(branch, names)) return;
        for (var b : branch.block())
            if (b.statement().size() != 1 || b.statement(0).returnStatement() == null) return;
        if ((branch.ELSE() == null) != (end < ss.size() - 1)) return;
        var alternative = branch.ELSE() == null ? last.returnStatement() : branch.block(1).statement(0).returnStatement();
        int selector = -1;
        String literal = null;
        if (branch.expression() instanceof Splc.EqualityExprContext cond
                && cond.op.getType() == SplLexer.EQ && cond.expression(1) instanceof Splc.NumberExprContext) {
            String arg = cond.expression(0).getText();
            if (defs.stream().noneMatch(d -> d.name.equals(arg))) selector = params.indexOf(arg);
            literal = cond.expression(1).getText();
        }
        inlineable.put(name, new Inline(params, defs, guards, branch.block(0).statement(0).returnStatement().expression(),
                selector, literal, alternative.expression(), branch.expression(), cost));
    }

    private boolean safeTest(Splc.ExpressionContext e) {
        if (e instanceof Splc.RelationalExprContext || e instanceof Splc.EqualityExprContext)
            return e.getRuleContexts(Splc.ExpressionContext.class).stream().allMatch(this::safeCandidate);
        return safeCandidate(e);
    }

    private Val inlineBranch(Inline f, int pos, boolean eager) {
        boolean last = pos == f.guards.size();
        var test = last ? f.condition : f.guards.get(pos).test;
        var result = last ? f.result : f.guards.get(pos).result;
        String cond = truth(value(test));
        if (cond.equals("true")) return value(result);
        if (cond.equals("false")) return last ? value(f.alternative) : inlineBranch(f, pos + 1, eager);
        if (eager) {
            String a = value(result).value;
            String b = (last ? value(f.alternative) : inlineBranch(f, pos + 1, true)).value;
            return new Val(INT, pure("select i1 " + cond + ", i32 " + a + ", i32 " + b));
        }
        // 除法、数组读取等不能提前执行。真实出口可能来自下一层的汇合块。
        String yes = lab("inline.yes"), no = lab("inline.no"), end = lab("inline.end");
        line("br i1 " + cond + ", label %" + yes + ", label %" + no);
        mark(yes);
        String a = value(result).value, left = jumpIfOpen(end);
        mark(no);
        String b = (last ? value(f.alternative) : inlineBranch(f, pos + 1, false)).value;
        String right = jumpIfOpen(end);
        mark(end);
        return new Val(INT, emitTemporary("phi i32 [ " + a + ", %" + left + " ], [ " + b + ", %" + right + " ]"));
    }

    private Val inlineBranch(Inline f) {
        boolean eager = safeCandidate(f.result) && safeCandidate(f.alternative)
                && (f.guards.isEmpty() ? f.result instanceof Splc.IdentifierExprContext
                        || f.alternative instanceof Splc.IdentifierExprContext
                        : safeTest(f.condition) && f.guards.stream().allMatch(g -> safeTest(g.test) && safeCandidate(g.result)));
        return inlineBranch(f, 0, eager);
    }

    private int inlineCost(ParseTree node) {
        if (node instanceof Splc.AssignmentExprContext
                && !(node.getParent() instanceof Splc.ExpressionStatementContext)) return 81;
        int cost = node.getChildCount() == 0 ? 1 : 0;
        if (node instanceof Splc.CallExprContext call) {
            Inline callee = inlineable.get(call.Identifier().getText());
            if (callee == null) return 81;
            cost = callee.cost;
        }
        for (int i = 0; i < node.getChildCount() && cost <= 80; i++) cost += inlineCost(node.getChild(i));
        return cost;
    }

    private boolean localNames(ParseTree node, Set<String> names) {
        if (node instanceof Splc.IdentifierExprContext id) return names.contains(id.getText());
        for (int i = 0; i < node.getChildCount(); i++)
            if (!localNames(node.getChild(i), names)) return false;
        return true;
    }

    private List<Splc.ExpressionContext> arguments(Splc.CallExprContext x) {
        return x.argumentList() == null ? List.of() : x.argumentList().expression();
    }

    private Val call(Splc.CallExprContext x) {
        String n = x.Identifier().getText();
        Fun f = functions.get(n);
        if (f == null) fail("unknown function " + n);
        var as = arguments(x);
        if (as.size() != f.parameters.size()) fail("wrong argument count for " + n);
        Inline leaf = inlineable.get(n);
        if (leaf != null) {
            var resultExpr = leaf.choose(as);
            // 所有实参按原顺序且仅计算一次，随后在独立词法作用域中生成新的 SSA 定义。
            List<String> args = new ArrayList<>();
            for (int i = 0; i < as.size(); i++)
                args.add(f.parameters.get(i) instanceof ArrayTy ? address(as.get(i), true).ptr : value(as.get(i)).value);
            scopes.push(new HashMap<>());
            for (int i = 0; i < args.size(); i++) {
                Ty t = f.parameters.get(i);
                if (t == INT) scalar(leaf.params.get(i), args.get(i));
                else define(leaf.params.get(i), new Var(t, args.get(i)));
            }
            for (var def : leaf.defs) {
                Val v = value(def.expression);
                if (def.declaration) scalar(def.name, v.value);
                else store(lookup(def.name), v);
            }
            Val result = resultExpr == null ? inlineBranch(leaf) : value(resultExpr);
            popScope();
            return result;
        }
        String callee = f.llvmName;
        var param = divisors.get(n);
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
                if (param != null && param.index == i && constant(v.value) && !v.value.equals("0")) {
                    if (specialized.size() < 6) specialized.putIfAbsent(n, v.value);
                    if (v.value.equals(specialized.get(n))) callee += ".const";
                }
            }
        }
        String call = "call %s %s(%s)".formatted(f.result.ir(), callee, String.join(", ", actuals));
        return new Val(f.result, emitTemporary(call));
    }

    // 短路求值：左操作数决定是否跳转至 rhs。用 currentLabel 记录实际前驱块，以兼容嵌套 &&/|| 后 phi 的来源块匹配。
    private Val logical(Splc.ExpressionContext left, Splc.ExpressionContext right, boolean and) {
        String a = truth(value(left));
        if (constant(a)) {
            if (a.equals("true") != and) return new Val(INT, and ? "0" : "1");
            Val b = value(right);
            return compare("ne", b.value, "0");
        }
        String origin = currentLabel, rhs = lab("logic.rhs"), end = lab("logic.end");
        line("br i1 %s, label %%%s, label %%%s".formatted(a, and ? rhs : end, and ? end : rhs));
        var skipped = new LinkedHashMap<>(locals);
        mark(rhs);
        String b = truth(value(right));
        String rhsBlock = currentLabel;
        line("br label %" + end);
        mark(end);
        merge(skipped, origin, rhsBlock);
        String phi = "phi i1 [ %s, %%%s ], [ %s, %%%s ]".formatted(!and, origin, b, rhsBlock);
        return asInt(emitTemporary(phi));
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
            if (promotedElement != null && promotedElement.equals(x.getText())) return lookup(promotedElement);
            Var base = address(x.expression(0), allowTemporary);
            if (!(base.type instanceof ArrayTy)) fail("indexing non-array");
            ArrayTy a = (ArrayTy) base.type;
            if (parts.containsKey(base.ptr))
                return parts.get(base.ptr).get(Integer.parseInt(unparen(x.expression(1)).getText()));
            Val i = value(x.expression(1));
            require(INT, i.type);
            // 非负递增批次共用首个元素（或矩阵行）的地址，其余地址只需常量偏移。
            boolean relative = batch != null && batch.offset > 0 && batch.current.equals(i.value);
            String index = relative ? batch.first : i.value;
            String p = pure("getelementptr inbounds %s, ptr %s, i32 0, i32 %s".formatted(a.ir(), base.ptr, index));
            if (relative) p = pure("getelementptr " + a.element.ir() + ", ptr " + p + ", i64 " + batch.offset);
            return new Var(a.element, p);
        }
        if (e instanceof Splc.FieldExprContext x) {
            Var base = address(x.expression(), allowTemporary);
            if (!(base.type instanceof StructTy)) fail("field access on non-struct");
            StructTy s = (StructTy) base.type;
            int i = s.field(x.Identifier().getText());
            if (parts.containsKey(base.ptr)) return parts.get(base.ptr).get(i);
            String p = pure("getelementptr inbounds %s, ptr %s, i32 0, i32 %d".formatted(s.ir(), base.ptr, i));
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

    private String truth(Val v) {
        require(INT, v.type);
        if (constant(v.value)) return v.value.equals("0") ? "false" : "true";
        String flag = predicates.get(v.value);
        return flag != null ? flag : pure("icmp ne i32 " + v.value + ", 0");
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

    // 调用、加载和 phi 必须在当前位置生成，不能用纯指令缓存代替。
    private String emitTemporary(String instruction) {
        String r = tmp();
        line(r + " = " + instruction);
        return r;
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
        if (s.startsWith("store ") || s.contains(" = call ")) memory.clear();
        body.append("  ").append(s).append('\n');
    }

    private String jumpIfOpen(String target) {
        if (terminated) return null;
        line("br label %" + target);
        return currentLabel;
    }

    private void mark(String s) {
        body.append(s).append(":\n");
        memory.clear();
        expressions.clear();
        currentLabel = s;
        terminated = false;
    }

    private static void fail(String s) {
        throw new IllegalArgumentException(s);
    }
}
