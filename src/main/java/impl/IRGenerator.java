package impl;

import impl.CallEmitter.Inline;
import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 入口与共享状态。每次生成使用同一组符号表、临时变量编号和输出缓冲区。 */
public final class IRGenerator {
    sealed interface Ty permits IntTy, ArrayTy, StructTy {
        String ir();
    }

    record IntTy() implements Ty {
        public String ir() {
            return "i32";
        }
    }

    record ArrayTy(Ty element, int count) implements Ty {
        public String ir() {
            return "[" + count + " x " + element.ir() + "]";
        }
    }

    static final class StructTy implements Ty {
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
    record Var(Ty type, String ptr) {}

    record Fun(Ty result, List<Ty> parameters, String llvmName) {}
    record DivisorParam(Splc.FunctionDefContext function, int index) {}
    final Map<String, DivisorParam> divisors = new HashMap<>();
    final Map<String, String> specialized = new LinkedHashMap<>();

    record Val(Ty type, String value) {}

    static final Map<Integer, String> ARITH_OPS = Map.of(
            SplLexer.PLUS, "add", SplLexer.MINUS, "sub", SplLexer.MUL, "mul",
            SplLexer.DIV, "sdiv", SplLexer.MOD, "srem");
    static final Map<Integer, String> ICMP_PREDS = Map.of(
            SplLexer.LT, "slt", SplLexer.LE, "sle", SplLexer.GT, "sgt",
            SplLexer.GE, "sge", SplLexer.EQ, "eq", SplLexer.NEQ, "ne");
    final IntTy INT = new IntTy();
    // declarations 放结构体/全局变量/外部函数声明；body 放函数定义；allocations 暂存当前函数所有 alloca。
    final StringBuilder declarations = new StringBuilder(), body = new StringBuilder();
    final StringBuilder allocations = new StringBuilder();
    final Map<String, StructTy> structs = new LinkedHashMap<>();
    final Map<String, Var> globals = new LinkedHashMap<>();
    final List<String> writeBack = new ArrayList<>();
    final Map<String, Inline> inlineable = new HashMap<>();
    final Map<String, Fun> functions = new LinkedHashMap<>();
    // 词法作用域栈：栈顶为最内层局部作用域，查找时由内向外再查 globals。
    final Deque<Map<String, Var>> scopes = new ArrayDeque<>();
    int temporary, label;
    // terminated 标记当前基本块是否已出现 ret/br 等终结指令，避免生成死代码或无效 CFG。
    boolean terminated;
    Ty returnType;
    String tailFunction;
    record Recurrence(Splc.ExpressionContext result, Splc.CallExprContext call,
                              Splc.ExpressionContext term, String op, boolean callFirst) {}
    Recurrence recurrence;
    String accumulator;
    final List<List<String>> tailEdges = new ArrayList<>();
    // 局部 int 不可取址。用唯一的声明编号区分同名变量，记录当前路径上的 SSA 值。
    Map<String, String> locals = new LinkedHashMap<>();
    // 只在同一基本块内按相同指针转发整数。任何写操作和调用都可能经别名改变内存。
    final Map<String, String> memory = new HashMap<>();
    final Map<String, List<Var>> parts = new HashMap<>();
    final Map<String, Integer> maxIndex = new HashMap<>();
    final Map<String, Set<String>> effects = new HashMap<>();
    final Set<String> pureFunctions = new HashSet<>();
    final Map<String, String> expressions = new HashMap<>();
    // 上界记录数学绝对值，只有不会发生 i32 回绕的乘加才能分配到宽乘法上。
    record Product(String input, int factor) {}
    record Sum(String left, String right) {}
    // 闭区间表示有符号 i32。可能回绕时放弃推断，不能把数学整数的上下界套到回绕结果。
    record Range(long lo, long hi) {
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

    final Map<String, Range> ranges = new HashMap<>();
    final Map<String, Product> products = new HashMap<>();
    record ConstantOp(String input, int literal, boolean multiply) {}
    final Map<String, ConstantOp> constantOps = new HashMap<>();
    final Map<String, Sum> sums = new HashMap<>();
    final Map<String, String> predicates = new HashMap<>();

    boolean usesAffine, usesModAffine, usesCtlz;
    int memoTables;

    // 各模块只持有本生成器的引用，不复制编译状态。
    final FunctionEmitter fnGen = new FunctionEmitter(this);
    final StatementEmitter stmtGen = new StatementEmitter(this);
    final LoopEmitter loopGen = new LoopEmitter(this);
    final ReductionOptimizer reductionGen = new ReductionOptimizer(this);
    final VectorEmitter vectorGen = new VectorEmitter(this);
    final ExpressionEmitter exprGen = new ExpressionEmitter(this);
    final IntegerOptimizer intGen = new IntegerOptimizer(this);
    final CallEmitter callGen = new CallEmitter(this);

    /**
     * 阅读顺序：登记类型和函数 → FunctionEmitter.function → StatementEmitter.block。
     * 从 statement 跟进各类语句，表达式统一从 ExpressionEmitter.value 进入。
     * 循环优化的选择顺序在 LoopEmitter.generateLoop 中。
     */
    public String generate(Splc.ProgramContext tree) {
        usesAffine = usesModAffine = usesCtlz = false;
        memoTables = 0;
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
        fnGen.summarize(tree);
        for (Splc.GlobalDefContext g : tree.globalDef())
            if (g.functionDef() != null) fnGen.function(g.functionDef(), null);
        for (var entry : specialized.entrySet())
            fnGen.function(divisors.get(entry.getKey()).function, entry.getValue());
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
                    callGen.registerInline(n, f);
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

    // 循环外提和死代码清理共用生成器的临时变量命名规则。
    static final java.util.regex.Pattern TEMP = java.util.regex.Pattern.compile("%t[0-9]+");

    // 纯指令可提到所有操作数均已定义的最外层循环入口。编号小于边界的值在进入循环前已生成。
    static final class Preheader {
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

    final Deque<Preheader> loops = new ArrayDeque<>();

    String promotedElement;

    // 批次内的非负计数器。连续的取模只需在第一个下标计算一次商。
    record Batch(String first, String current, int offset, Map<String, String> scaled) {}
    Batch batch;

    // 仅接收无副作用指令。除法和取模可能除零，不能提前到循环入口。
    String pure(String instruction) {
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

    String currentLabel = "entry";

    // 从最后一维往前构造数组类型。int a[2][3] 对应 [2 x [3 x i32]]。
    Ty typeOf(Splc.VariableDeclContext d) {
        Ty t = typeOf(d.type());
        List<Splc.ArrayDimensionContext> ds = d.arrayDimension();
        for (int i = ds.size() - 1; i >= 0; i--)
            t = new ArrayTy(t, Integer.parseInt(ds.get(i).Number().getText()));
        return t;
    }

    String parameterIr(Ty t) {
        return t instanceof ArrayTy ? "ptr" : t.ir();
    }

    Ty typeOf(Splc.TypeContext t) {
        if (t.INT() != null) return INT;
        StructTy s = structs.get(t.Identifier().getText());
        if (s == null) fail("unknown struct " + t.Identifier().getText());
        return s;
    }

    void define(String n, Var v) {
        if (scopes.peek().putIfAbsent(n, v) != null) fail("duplicate local " + n);
    }

    // 从最内层向外查找变量，最后再查全局变量。
    Var lookup(String n) {
        for (var s : scopes) {
            Var v = s.get(n);
            if (v != null) return v;
        }
        return globals.get(n);
    }

    void require(Ty a, Ty b) {
        if (!a.ir().equals(b.ir())) fail("type mismatch: " + a.ir() + " and " + b.ir());
    }

    // 调用、加载和 phi 必须在当前位置生成，不能用纯指令缓存代替。
    String emitTemporary(String instruction) {
        String r = tmp();
        line(r + " = " + instruction);
        return r;
    }

    String tmp() {
        return "%t" + (temporary++);
    }

    // 固定大小的槽位只在函数入口分配；绑定和初始化仍在声明处执行。
    String allocate(Ty type) {
        String p = tmp();
        allocations.append("  ").append(p).append(" = alloca ").append(type.ir()).append('\n');
        return p;
    }

    String lab(String p) {
        return p + "." + (label++);
    }

    void line(String s) {
        if (s.startsWith("store ") || s.contains(" = call ")) memory.clear();
        body.append("  ").append(s).append('\n');
    }

    String jumpIfOpen(String target) {
        if (terminated) return null;
        line("br label %" + target);
        return currentLabel;
    }

    void mark(String s) {
        body.append(s).append(":\n");
        memory.clear();
        expressions.clear();
        currentLabel = s;
        terminated = false;
    }

    static void fail(String s) {
        throw new IllegalArgumentException(s);
    }
}
