package impl;

import static impl.IRGenerator.*;

import impl.VectorEmitter.*;
import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 从 whileStmt 进入。generateLoop 按原有优先级尝试优化，emitLoop 生成普通循环或收尾。 */
final class LoopEmitter {
    // 只接受直线的取模递推，不含局部遮蔽、嵌套赋值、调用或条件更新。
    record ModUpdate(Splc.MultiplicativeExprContext expr, int modulus) {}

    private final IRGenerator gen;

    LoopEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    // 字段和下标写入也要为拆分后的对象生成循环 phi，未改变的分量由 GVN 清理。
    void assignments(ParseTree node, Set<String> names) {
        if (node instanceof Splc.AssignmentExprContext a) {
            var target = a.expression(0);
            target = gen.exprGen.unparen(target);
            while (target instanceof Splc.FieldExprContext || target instanceof Splc.IndexExprContext)
                target = gen.exprGen.unparen(target.getRuleContext(Splc.ExpressionContext.class, 0));
            if (target instanceof Splc.IdentifierExprContext id) names.add(id.getText());
        }
        for (int i = 0; i < node.getChildCount(); i++) assignments(node.getChild(i), names);
    }

    void whileStmt(Splc.WhileStatementContext c) {
        int start = gen.body.length();
        Preheader header = new Preheader(gen.temporary);
        gen.loops.addLast(header);
        generateLoop(c);
        gen.loops.removeLast();
        if (!header.code.isEmpty()) gen.body.insert(start, header.code);
    }

    private void generateLoop(Splc.WhileStatementContext c) {
        Set<String> written = new LinkedHashSet<>();
        assignments(c, written);
        // 顺序影响最终 IR。只有某条规则完整接管循环后，才能在这里提前返回。
        if (unswitch(c, written)) return;
        int step = unrollStep(c, written);
        if (step != 0) {
            if (gen.reductionGen.foldReduction(c, step)) return;
            if (fullyUnroll(c, step)) return;
            if (gen.vectorGen.promoteElement(c, written, step)) return;
            var mods = moduloChain(c, written);
            if (step == 1 && c.expression() instanceof Splc.RelationalExprContext test
                    && test.op.getType() == SplLexer.LT && needsPeel(mods)) {
                // 首轮输入无界，执行一次后回边上的值均为余数。零次循环直接跳过。
                String active = gen.exprGen.truth(gen.exprGen.value(test));
                if (active.equals("false")) return;
                String origin = gen.currentLabel, run = gen.lab("peel.first"), end = gen.lab("peel.end");
                var before = new LinkedHashMap<>(gen.locals);
                gen.line("br i1 " + active + ", label %" + run + ", label %" + end);
                gen.mark(run);
                gen.stmtGen.block(c.block(), true);
                unrolled(c, written, step, mods);
                gen.loops.getLast().scalarTail = true;
                emitLoop(c, written);
                String latch = gen.jumpIfOpen(end);
                gen.mark(end);
                gen.stmtGen.merge(before, origin, latch);
                return;
            }
            unrolled(c, written, step, mods);
            gen.loops.getLast().scalarTail = true;
        }
        // 未展开时生成整个循环，已展开时只处理剩余迭代。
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
        var test = gen.exprGen.unparen(branch.expression());
        if (test instanceof Splc.RelationalExprContext || test instanceof Splc.EqualityExprContext) {
            for (var arg : test.getRuleContexts(Splc.ExpressionContext.class))
                if (!gen.stmtGen.safeCandidate(arg)) return false;
        } else if (!gen.stmtGen.safeCandidate(test)) return false;
        if (written.stream().anyMatch(id -> gen.vectorGen.reads(test, id))) return false;
        String cond = gen.exprGen.truth(gen.exprGen.value(test));
        if (gen.intGen.constant(cond)) {
            whileStmt(specialize(c, branch.block(cond.equals("true") ? 0 : 1)));
            return true;
        }
        String yes = gen.lab("mode.yes"), no = gen.lab("mode.no"), end = gen.lab("mode.end");
        var before = new LinkedHashMap<>(gen.locals);
        gen.line("br i1 " + cond + ", label %" + yes + ", label %" + no);
        gen.mark(yes);
        whileStmt(specialize(c, branch.block(0)));
        String left = gen.jumpIfOpen(end);
        var after = gen.locals;
        gen.locals = before;
        gen.mark(no);
        whileStmt(specialize(c, branch.block(1)));
        String right = gen.jumpIfOpen(end);
        gen.mark(end);
        gen.stmtGen.merge(after, left, right);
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
        Integer i = gen.intGen.integerConstant(gen.exprGen.value(args.get(0)).value()), n = gen.intGen.integerConstant(gen.exprGen.value(args.get(1)).value());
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
        for (int j = 0; j < count; j++) gen.stmtGen.block(c.block(), true);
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
        if (!(args.get(0) instanceof Splc.IdentifierExprContext counter) || !gen.stmtGen.safeCandidate(counter)) return 0;
        String i = counter.getText();
        if (args.get(1) instanceof Splc.IdentifierExprContext limit) {
            if (!gen.stmtGen.safeCandidate(limit) || written.contains(limit.getText())) return 0;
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
                if (decl.Identifier().getText().equals(i) || gen.typeOf(decl) != gen.INT) return 0;
            } else if (s.ifStatement() != null) {
                // 仅复制单一表达式分支，不能跨过 return 或内层循环。计数器的写入在下方统一检查。
                for (var arm : s.ifStatement().block())
                    if (arm.statement().size() != 1 || arm.statement(0).expressionStatement() == null) return 0;
            } else if (s.expressionStatement() == null) return 0;
            assignments(s, changes);
        }
        return changes.contains(i) ? 0 : stride;
    }

    Map<String, ModUpdate> moduloChain(Splc.WhileStatementContext c, Set<String> written) {
        var ss = c.block().statement();
        Map<String, ModUpdate> mods = new LinkedHashMap<>();
        for (int j = 0; j < ss.size() - 1; j++) {
            var stmt = ss.get(j).expressionStatement();
            if (stmt == null || !(stmt.expression() instanceof Splc.AssignmentExprContext a)
                    || !(a.expression(0) instanceof Splc.IdentifierExprContext id) || !gen.stmtGen.safeCandidate(id)
                    || !(gen.exprGen.unparen(a.expression(1)) instanceof Splc.MultiplicativeExprContext m)
                    || m.op.getType() != SplLexer.MOD || !gen.reductionGen.invariantTerm(m, "", "")) return Map.of();
            var d = gen.exprGen.unparen(m.expression(1));
            // 特化函数中的常量除数也可用，但循环不能给这个参数重新赋值。
            if (d instanceof Splc.IdentifierExprContext && gen.stmtGen.safeCandidate(d)) {
                if (written.contains(d.getText())) return Map.of();
            } else if (!(d instanceof Splc.NumberExprContext)) return Map.of();
            Integer modulus = gen.intGen.integerConstant(gen.exprGen.value(d).value());
            if (modulus == null || modulus <= 0 || mods.put(id.getText(), new ModUpdate(m, modulus)) != null)
                return Map.of();
        }
        return mods;
    }

    private boolean needsPeel(Map<String, ModUpdate> mods) {
        for (var e : mods.entrySet())
            if (gen.intGen.bound(gen.locals.get(gen.lookup(e.getKey()).ptr())) >= (1L << 31)
                    && gen.vectorGen.reads(e.getValue().expr(), e.getKey())) return true;
        return false;
    }

    private Range estimate(Splc.ExpressionContext expr, Map<String, Range> state) {
        var e = gen.exprGen.unparen(expr);
        if (e instanceof Splc.NumberExprContext n) return gen.intGen.range(Integer.toString(Integer.parseUnsignedInt(n.getText())));
        if (e instanceof Splc.IdentifierExprContext id) {
            if (state.containsKey(id.getText())) return state.get(id.getText());
            return gen.intGen.range(gen.locals.get(gen.lookup(id.getText()).ptr()));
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
            String id = gen.lookup(e.getKey()).ptr();
            long max = e.getValue().modulus() - 1L;
            entry.put(e.getKey(), gen.intGen.range(before.get(id)).union(new Range(0, max)));
        }
        // 先尝试非负余数。按源程序顺序模拟一轮，放宽所有未被回边保持的界，直到闭合。
        boolean changed;
        do {
            var state = new HashMap<>(entry);
            changed = false;
            for (var e : mods.entrySet()) {
                String key = e.getKey();
                Range next = estimate(e.getValue().expr(), state);
                state.put(key, next);
                Range old = entry.get(key);
                if (next.lo() < old.lo()) {
                    long max = e.getValue().modulus() - 1L;
                    entry.put(key, old.union(next).union(new Range(-max, max)));
                    changed = true;
                }
            }
        } while (changed);
        entry.forEach((key, span) -> gen.ranges.put(gen.locals.get(gen.lookup(key).ptr()), span));
    }
    // 批量循环先检查能否进入第一组，后续在循环尾判断，余数由原来的循环处理。
    void unrolled(Splc.WhileStatementContext c, Set<String> written, int step,
                          Map<String, ModUpdate> mods) {
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        String id = gen.lookup(args.get(0).getText()).ptr();
        String i = gen.locals.get(id), limit = gen.exprGen.value(args.get(1)).value();
        boolean vector = step == 1 && c.expression() instanceof Splc.RelationalExprContext;
        int width = 8;
        // 保留靠近 INT_MAX 的尾部给普通循环，给下标乘加的溢出证明留出余量。
        // 上界是常量时直接采用它，动态上界只影响批量循环，不改变原循环的终点。
        int ceiling = Integer.MAX_VALUE - (1 << 20);
        boolean nonnegativeStart = step > 0 && gen.intGen.constant(i) && Integer.parseInt(i) >= 0;
        if (gen.intGen.constant(limit)) ceiling = Integer.parseInt(limit);
        else if (nonnegativeStart) {
            String large = gen.pure("icmp sgt i32 " + limit + ", " + ceiling);
            limit = gen.pure("select i1 " + large + ", i32 " + ceiling + ", i32 " + limit);
        }
        // 用有符号比较确定方向，再用无符号距离证明整批更新不会越界。
        // <= 和 >= 的边界项留给原循环，避免对 INT_MAX 加一或 INT_MIN 减一。
        String lo = step > 0 ? i : limit, hi = step > 0 ? limit : i;
        String less = gen.pure("icmp slt i32 " + lo + ", " + hi);
        String distance = gen.pure("sub i32 " + hi + ", " + lo);
        String enough = gen.pure("icmp uge i32 " + distance + ", " + (Math.abs(step) * width));
        String enter = gen.pure("and i1 " + less + ", " + enough);
        VectorMap map = vector ? gen.vectorGen.planMap(c) : null;
        ArrayReduction array = vector && map == null ? gen.vectorGen.planArrayReduction(c, args.get(0).getText()) : null;
        if (map != null) enter = gen.vectorGen.guardArrays(enter, map.access());
        if (array != null) enter = gen.vectorGen.guardArrays(enter, array.access());
        String loop = gen.lab("unroll.body"), end = gen.lab("unroll.end"), origin = gen.currentLabel;
        var before = new LinkedHashMap<>(gen.locals);
        gen.line("br i1 " + enter + ", label %" + loop + ", label %" + end);
        gen.mark(loop);
        int header = gen.body.length();
        var phis = loopPhis(written);
        String first = gen.locals.get(id);
        if (nonnegativeStart && ceiling > 0) gen.ranges.put(first, new Range(0, (long) ceiling - 1));
        loopRanges(mods, before);
        List<VectorDelta> reductions = array != null ? List.of(gen.vectorGen.stridedReduction(array.inputs(), null))
                : vector && map == null ? gen.vectorGen.vectorReductions(c) : List.of();
        List<String> totals = new ArrayList<>();
        for (var reduction : reductions) {
            String lanes = array == null ? phis.remove(reduction.id()) : gen.tmp();
            if (array == null) gen.locals.put(reduction.id(), before.get(reduction.id()));
            String next = gen.pure("add <4 x i32> " + lanes + ", " + reduction.amount());
            totals.add(next);
            gen.body.insert(header, "  " + lanes + " = phi <4 x i32> [ zeroinitializer, %" + origin
                    + " ], [ " + next + ", %" + gen.currentLabel + " ]\n");
        }
        if (map != null) gen.vectorGen.vectorMap(map);
        if (!reductions.isEmpty() || map != null) {
            gen.locals.put(id, gen.pure("add i32 " + first + ", 8"));
        } else {
            // 多条取模递推的依赖链限制并行度，缩短基本块。仍保留分支累加的八轮展开。
            if (mods.size() > 1 || c.block().getStop().getTokenIndex() - c.block().getStart().getTokenIndex() > 55)
                width = 4;
            Map<String, String> scaled = new LinkedHashMap<>();
            for (int j = 0; j < width; j++) {
                if (nonnegativeStart && ceiling > 0) {
                    gen.batch = new Batch(first, gen.locals.get(id), j * step, scaled);
                    gen.ranges.put(gen.locals.get(id), new Range(0, (long) ceiling - 1));
                }
                gen.stmtGen.block(c.block(), true);
                gen.batch = null;
                gen.locals.put(id, gen.pure("add i32 " + first + ", " + ((j + 1) * step)));
            }
            // 跨批次维护 k*i。只引入 i32 整数递推，保留原下标回绕和 GEP 语义。
            for (var entry : scaled.entrySet()) {
                String k = entry.getKey(), phi = entry.getValue();
                String seed = gen.reductionGen.calc("mul", k, i);
                String delta = gen.reductionGen.calc("mul", k, Integer.toString(width * step));
                String next = gen.pure("add i32 " + phi + ", " + delta);
                gen.body.insert(header, "  " + phi + " = phi i32 [ " + seed + ", %" + origin
                        + " ], [ " + next + ", %" + gen.currentLabel + " ]\n");
            }
        }
        String remaining = step > 0 ? gen.pure("sub i32 " + limit + ", " + gen.locals.get(id))
                : gen.pure("sub i32 " + gen.locals.get(id) + ", " + limit);
        String again = gen.pure("icmp uge i32 " + remaining + ", " + (Math.abs(step) * width));
        gen.line("br i1 " + again + ", label %" + loop + ", label %" + end);
        finishPhis(header, phis, before, origin);
        String latch = gen.currentLabel;
        gen.mark(end);
        gen.stmtGen.merge(before, origin, latch);
        // 所有出口 phi 必须排在横向求和的普通指令之前。
        totals.replaceAll(next -> gen.emitTemporary("phi <4 x i32> [ zeroinitializer, %" + origin
                + " ], [ " + next + ", %" + latch + " ]"));
        if (array != null) {
            // 若整批未执行（包括别名回退），不得提前读写目标，余项由原循环处理。
            String commit = gen.lab("reduce.store"), done = gen.lab("reduce.done");
            gen.line("br i1 " + enter + ", label %" + commit + ", label %" + done);
            gen.mark(commit);
            Var dst = gen.exprGen.lvalue(array.dst());
            gen.stmtGen.store(dst, gen.intGen.arithmetic(array.inputs().op(), gen.exprGen.load(dst).value(), gen.vectorGen.horizontalSum(totals.get(0))));
            gen.line("br label %" + done);
            gen.mark(done);
        } else {
            for (int j = 0; j < totals.size(); j++) {
                VectorDelta r = reductions.get(j);
                gen.locals.put(r.id(), gen.reductionGen.calc(r.op(), gen.locals.get(r.id()), gen.vectorGen.horizontalSum(totals.get(j))));
            }
        }
    }

    private Map<String, String> loopPhis(Set<String> written) {
        Map<String, String> phis = new LinkedHashMap<>();
        for (String name : written) {
            Var v = gen.lookup(name);
            if (v != null) addPhis(v, phis);
        }
        return phis;
    }

    private void addPhis(Var v, Map<String, String> phis) {
        if (gen.parts.containsKey(v.ptr())) {
            for (Var field : gen.parts.get(v.ptr())) addPhis(field, phis);
        } else if (gen.locals.containsKey(v.ptr())) {
            String r = gen.tmp();
            phis.put(v.ptr(), r);
            gen.locals.put(v.ptr(), r);
        }
    }

    void emitLoop(Splc.WhileStatementContext c, Set<String> written) {
        String test = gen.lab("while.test"), loop = gen.lab("while.body"), end = gen.lab("while.end");
        String origin = gen.currentLabel;
        gen.line("br label %" + test);
        gen.mark(test);
        int header = gen.body.length();
        var before = new LinkedHashMap<>(gen.locals);
        var phis = loopPhis(written);
        String cond = gen.exprGen.truth(gen.exprGen.value(c.expression()));
        // 条件本身也可能赋值，退出时必须使用求值后的状态。
        var exit = new LinkedHashMap<>(gen.locals);
        gen.line("br i1 " + cond + ", label %" + loop + ", label %" + end);
        gen.mark(loop);
        gen.stmtGen.block(c.block(), true);
        gen.jumpIfOpen(test);
        finishPhis(header, phis, before, origin);
        gen.locals = exit;
        gen.mark(end);
    }
    // 循环体生成完才知道回边的真实标签及各变量的最终值。
    private void finishPhis(int header, Map<String, String> phis, Map<String, String> before, String origin) {
        StringBuilder prefix = new StringBuilder();
        phis.forEach((id, r) -> {
            prefix.append("  ").append(r).append(" = phi i32 [ ").append(before.get(id))
                    .append(", %").append(origin).append(" ]");
            if (!gen.terminated) prefix.append(", [ ").append(gen.locals.get(id))
                    .append(", %").append(gen.currentLabel).append(" ]");
            prefix.append('\n');
        });
        gen.body.insert(header, prefix);
    }
}
