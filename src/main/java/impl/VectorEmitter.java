package impl;

import static impl.IRGenerator.*;

import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 数组访问分析与向量代码生成，包括连续读写、条件过滤、跨步归约和别名检查。 */
final class VectorEmitter {
    // 先分析读写集合，成功后才生成代码。形参和全局数组可能指向同一片存储。
    record ArrayAccess(Var dst, Set<Var> checks) {
        ArrayAccess(Var dst) { this(dst, new LinkedHashSet<>()); }

        boolean accepts(Var src, boolean sameIndex) {
            if (src.ptr().equals(dst.ptr())) return sameIndex;
            if (src.ptr().startsWith("%arg") || dst.ptr().startsWith("%arg")) checks.add(src);
            return true;
        }
    }

    record VectorMap(ArrayAccess access, String index, Map<String, Splc.ExpressionContext> defs,
                             Splc.AssignmentExprContext assign, String pred,
                             List<Splc.ExpressionContext> args, Splc.ExpressionContext other) {}

    record VectorDelta(String id, String op, String amount) {}
    record Filter(String target, Splc.IndexExprContext element, Splc.ExpressionContext limit,
                          String predicate, int lowBits,
                          Splc.AdditiveExprContext yes, Splc.AdditiveExprContext no) {}

    record Strides(Splc.ExpressionContext left, int stepA, Splc.ExpressionContext right, int stepB,
                           String op) {}

    record ArrayReduction(ArrayAccess access, Splc.IndexExprContext dst, Strides inputs) {}

    private final IRGenerator gen;

    VectorEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    // 向量化时行号不能依赖计数器或累加器，且不可包含调用、赋值和内存读。
    private boolean fixedIndex(Splc.ExpressionContext e, String counter, String acc) {
        return e instanceof Splc.NumberExprContext || (e instanceof Splc.IdentifierExprContext
                && !e.getText().equals(counter) && !e.getText().equals(acc) && gen.stmtGen.safeCandidate(e));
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
        Ty type = gen.lookup(base.getText()).type();
        while (depth-- > 0 && type instanceof ArrayTy a) type = a.element();
        return type == gen.INT;
    }
    // stride 表示相邻两项相隔多少个 i32。列访问仅允许二维整数数组和固定列号。
    private int stride(Splc.ExpressionContext e, String counter, String acc) {
        if (contiguous(e, counter, acc)) return 1;
        if (e instanceof Splc.IndexExprContext item && item.expression(0) instanceof Splc.IdentifierExprContext id
                && gen.lookup(id.getText()).type() instanceof ArrayTy a && a.element() == gen.INT) {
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
                && gen.lookup(base.getText()).type() instanceof ArrayTy matrix
                && matrix.element() instanceof ArrayTy line && line.element() == gen.INT) return line.count();
        return 0;
    }

    private String offset(String ptr, long distance) {
        return distance == 0 ? ptr : gen.pure("getelementptr i32, ptr " + ptr + ", i64 " + distance);
    }

    private String vectorLoad(String ptr, int stride, int start) {
        if (stride == 1) {
            return gen.emitTemporary("load <4 x i32>, ptr " + offset(ptr, start) + ", align 4");
        }
        // 跨行元素不连续，四个标量分别读取，不能直接加载相邻的四个数。
        String packed = "poison";
        for (int j = 0; j < 4; j++) {
            String p = offset(ptr, (long) (start + j) * stride);
            String v = gen.exprGen.load(new Var(gen.INT, p)).value();
            packed = gen.pure("insertelement <4 x i32> " + packed + ", i32 " + v + ", i32 " + j);
        }
        return packed;
    }
    // 用整个数组的半开区间做保守检查。只计算地址，零次循环不解引用指针。
    String guardArrays(String enter, ArrayAccess access) {
        if (access.checks().isEmpty()) return enter;
        Var dst = access.dst();
        String end = gen.pure("getelementptr " + dst.type().ir() + ", ptr " + dst.ptr() + ", i64 1");
        for (Var src : access.checks()) {
            String other = gen.pure("getelementptr " + src.type().ir() + ", ptr " + src.ptr() + ", i64 1");
            String before = gen.pure("icmp ule ptr " + end + ", " + src.ptr());
            String after = gen.pure("icmp ule ptr " + other + ", " + dst.ptr());
            String disjoint = gen.pure("or i1 " + before + ", " + after);
            enter = gen.pure("and i1 " + enter + ", " + disjoint);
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
            Var src = gen.lookup(id.getText());
            if (!(src.type() instanceof ArrayTy a) || a.element() != gen.INT) return false;
            var subscript = gen.exprGen.unparen(x.expression(1));
            boolean same = subscript.getText().equals(index);
            if (!same && !(subscript instanceof Splc.AdditiveExprContext shift
                    && gen.exprGen.unparen(shift.expression(0)).getText().equals(index)
                    && gen.exprGen.unparen(shift.expression(1)) instanceof Splc.NumberExprContext)) return false;
            // 原地更新只有同下标读写才独立。数组形参可能别名到全局数组或另一个形参。
            return dst == null || dst.accepts(src, same);
        }
        if (e instanceof Splc.AdditiveExprContext a)
            return mapOperand(a.expression(0), index, dst, temps) && mapOperand(a.expression(1), index, dst, temps);
        if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL)
            return mapOperand(m.expression(0), index, dst, temps) && mapOperand(m.expression(1), index, dst, temps);
        return e instanceof Splc.NumberExprContext || (e instanceof Splc.IdentifierExprContext && gen.stmtGen.safeCandidate(e));
    }

    private String broadcast(String scalar) {
        if (gen.intGen.constant(scalar)) return "<" + String.join(", ", Collections.nCopies(4, "i32 " + scalar)) + ">";
        String first = gen.pure("insertelement <4 x i32> poison, i32 " + scalar + ", i32 0");
        return gen.pure("shufflevector <4 x i32> " + first + ", <4 x i32> poison, <4 x i32> zeroinitializer");
    }

    private String vectorValue(Splc.ExpressionContext e, String index, int start, Map<String, String> temps) {
        if (e instanceof Splc.ParenExprContext p) return vectorValue(p.expression(), index, start, temps);
        if (e instanceof Splc.IdentifierExprContext && temps.containsKey(e.getText())) return temps.get(e.getText());
        if (e instanceof Splc.IndexExprContext)
            return temps.computeIfAbsent(e.getText(), key -> vectorLoad(gen.exprGen.lvalue(e).ptr(), 1, start));
        if (e instanceof Splc.NumberExprContext || e instanceof Splc.IdentifierExprContext) {
            String base = broadcast(gen.exprGen.value(e).value());
            if (!e.getText().equals(index)) return base;
            String offsets = start == 0 ? "<i32 0, i32 1, i32 2, i32 3>" : "<i32 4, i32 5, i32 6, i32 7>";
            return gen.pure("add <4 x i32> " + base + ", " + offsets);
        }
        var args = e.getRuleContexts(Splc.ExpressionContext.class);
        String op = e instanceof Splc.AdditiveExprContext a ? ARITH_OPS.get(a.op.getType()) : "mul";
        return gen.pure(op + " <4 x i32> " + vectorValue(args.get(0), index, start, temps)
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
            if (gen.lookup(name) != null || defs.containsKey(name)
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

    VectorMap planMap(Splc.WhileStatementContext c) {
        var stmts = c.block().statement();
        if (stmts.size() < 2) return null;
        String index = ((Splc.RelationalExprContext) c.expression()).expression(0).getText();
        var stmt = stmts.get(stmts.size() - 2);
        var branch = stmt.ifStatement();
        if (branch != null && !arrayChoice(branch, index)) return null;
        var assign = arrayStore(branch == null ? stmt : branch.block(0).statement(0), index);
        if (assign == null) return null;
        var dst = (Splc.IndexExprContext) assign.expression(0);
        Var base = gen.lookup(dst.expression(0).getText());
        if (!(base.type() instanceof ArrayTy a) || a.element() != gen.INT) return null;
        var access = new ArrayAccess(base);
        var defs = vectorDefs(stmts.subList(0, stmts.size() - 2), index, access, Set.of());
        if (defs == null || !mapOperand(assign.expression(1), index, access, defs.keySet())) return null;
        List<Splc.ExpressionContext> args = null;
        Splc.ExpressionContext other = null;
        String pred = null;
        if (branch != null) {
            var test = gen.exprGen.unparen(branch.expression());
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

    void vectorMap(VectorMap plan) {
        String index = plan.index();
        String ptr = gen.exprGen.lvalue(plan.assign().expression(0)).ptr();
        for (int start = 0; start < 8; start += 4) {
            var temps = vectorTemps(plan.defs(), index, start);
            String v = vectorValue(plan.assign().expression(1), index, start, temps);
            if (plan.other() != null) {
                String cond = gen.pure("icmp " + plan.pred() + " <4 x i32> " + vectorValue(plan.args().get(0), index, start, temps)
                        + ", " + vectorValue(plan.args().get(1), index, start, temps));
                v = gen.pure("select <4 x i1> " + cond + ", <4 x i32> " + v + ", <4 x i32> "
                        + vectorValue(plan.other(), index, start, temps));
            }
            gen.line("store <4 x i32> " + v + ", ptr " + offset(ptr, start) + ", align 4");
        }
    }

    private boolean hasIndex(ParseTree node) {
        if (node instanceof Splc.IndexExprContext) return true;
        for (int i = 0; i < node.getChildCount(); i++) if (hasIndex(node.getChild(i))) return true;
        return false;
    }
    // 分支只能加减常量、固定标量或条件已经读取的同一个元素，绝不投机读取另一个数组。
    private Splc.AdditiveExprContext contribution(Splc.BlockContext block, String element, String index) {
        if (block.statement().size() != 1) return null;
        var stmt = block.statement(0).expressionStatement();
        if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                || !(a.expression(0) instanceof Splc.IdentifierExprContext id) || !gen.stmtGen.safeCandidate(id)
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
        String v = term instanceof Splc.IndexExprContext ? elements : broadcast(gen.exprGen.value(term).value());
        return sum.op.getType() == SplLexer.PLUS ? v : gen.pure("sub <4 x i32> zeroinitializer, " + v);
    }

    private VectorDelta filterDelta(Filter f) {
        String ptr = gen.exprGen.lvalue(f.element()).ptr();
        String limit = broadcast(gen.exprGen.value(f.limit()).value());
        String total = null;
        for (int start = 0; start < 8; start += 4) {
            String v = vectorLoad(ptr, 1, start);
            String input = f.lowBits() < 0 ? v : gen.pure("and <4 x i32> " + v + ", " + broadcast("" + f.lowBits()));
            String mask = gen.pure("icmp " + f.predicate() + " <4 x i32> " + input + ", " + limit);
            String part = gen.pure("select <4 x i1> " + mask + ", <4 x i32> " + signedPart(f.yes(), v)
                    + ", <4 x i32> " + signedPart(f.no(), v));
            total = total == null ? part : gen.pure("add <4 x i32> " + total + ", " + part);
        }
        return new VectorDelta(gen.lookup(f.target()).ptr(), "add", total);
    }

    boolean reads(ParseTree node, String name) {
        if (node instanceof Splc.IdentifierExprContext id) return id.getText().equals(name);
        for (int j = 0; j < node.getChildCount(); j++)
            if (reads(node.getChild(j), name)) return true;
        return false;
    }

    List<VectorDelta> vectorReductions(Splc.WhileStatementContext c) {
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
            var sum = gen.reductionGen.reduction(stmts.get(j));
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
            if (direct != null) return List.of(stridedReduction(direct, gen.lookup(sum.expression(0).getText()).ptr()));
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
            result.add(new VectorDelta(gen.lookup(sum.expression(0).getText()).ptr(), ARITH_OPS.get(sum.op.getType()),
                    gen.pure("add <4 x i32> " + a + ", " + b)));
        }
        return result;
    }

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
        return gen.lookup(e.getText());
    }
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
            Var src = gen.lookup(base.getText());
            // 拆成标量的局部数组没有实际指针，也不可能与形参共享存储。
            return gen.parts.containsKey(src.ptr()) || access.accepts(src, false);
        }
        if (node instanceof Splc.FieldExprContext) return false;
        for (int j = 0; j < node.getChildCount(); j++)
            if (!elementUses(node.getChild(j), target, access)) return false;
        return true;
    }
    // 对无法向量化的单元素更新保留逐轮求值顺序。两个分支都必须写同一个地址。
    boolean promoteElement(Splc.WhileStatementContext c, Set<String> written, int step) {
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
        Var base = gen.lookup(root.getText());
        Ty type = base.type();
        for (var e = (Splc.ExpressionContext) dst; e instanceof Splc.IndexExprContext item; e = item.expression(0))
            type = ((ArrayTy) type).element();
        if (type != gen.INT || gen.parts.containsKey(base.ptr())) return false;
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
        String active = guardArrays(gen.exprGen.truth(gen.exprGen.value(test)), access);
        String origin = gen.currentLabel, run = gen.lab("element.run"), end = gen.lab("element.end");
        var before = new LinkedHashMap<>(gen.locals);
        gen.line("br i1 " + active + ", label %" + run + ", label %" + end);
        gen.mark(run);
        Var slot = gen.exprGen.lvalue(dst);
        gen.scopes.push(new HashMap<>());
        gen.stmtGen.scalar(key, gen.exprGen.load(slot).value());
        gen.promotedElement = key;
        Set<String> updated = new LinkedHashSet<>(written);
        updated.add(key);
        gen.loopGen.unrolled(c, updated, step, Map.of());
        gen.loops.getLast().scalarTail = true;
        gen.loopGen.emitLoop(c, updated);
        gen.stmtGen.store(slot, gen.exprGen.load(gen.lookup(key)));
        gen.promotedElement = null;
        gen.stmtGen.popScope();
        String latch = gen.jumpIfOpen(end);
        gen.mark(end);
        gen.stmtGen.merge(before, origin, latch);
        // 相交时从原计数器开始执行。成功路径的计数器已经到达终点。
        if (!access.checks().isEmpty()) gen.loopGen.emitLoop(c, written);
        return true;
    }
    // c[i][j] 在整段循环中地址固定，且输入与它不重叠，才可合并对该元素的读写。
    ArrayReduction planArrayReduction(Splc.WhileStatementContext c, String index) {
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
        Var base = gen.lookup(root.getText());
        if (gen.parts.containsKey(base.ptr())) return null;
        Strides inputs = strides(sum, index);
        if (inputs == null) return null;
        ArrayAccess access = new ArrayAccess(base);
        if (!access.accepts(arrayRoot(inputs.left()), false)
                || inputs.right() != null && !access.accepts(arrayRoot(inputs.right()), false)) return null;
        return new ArrayReduction(access, dst, inputs);
    }

    VectorDelta stridedReduction(Strides inputs, String id) {
        String a = gen.exprGen.lvalue(inputs.left()).ptr();
        String b = inputs.right() != null ? gen.exprGen.lvalue(inputs.right()).ptr() : null;
        String total = null;
        for (int j = 0; j < 8; j += 4) {
            String part = vectorLoad(a, inputs.stepA(), j);
            if (b != null) part = gen.pure("mul <4 x i32> " + part + ", " + vectorLoad(b, inputs.stepB(), j));
            total = total == null ? part : gen.pure("add <4 x i32> " + total + ", " + part);
        }
        return new VectorDelta(id, inputs.op(), total);
    }
    // 四条通道在循环内独立累加，只在退出时做一次横向求和。未进入批量循环时贡献为零。
    String horizontalSum(String total) {
        for (String mask : List.of("<i32 2, i32 3, i32 0, i32 1>", "<i32 1, i32 0, i32 3, i32 2>")) {
            String swapped = gen.pure("shufflevector <4 x i32> " + total + ", <4 x i32> poison, <4 x i32> " + mask);
            total = gen.pure("add <4 x i32> " + total + ", " + swapped);
        }
        return gen.pure("extractelement <4 x i32> " + total + ", i32 0");
    }
}
