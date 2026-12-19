package impl;

import static impl.IRGenerator.*;

import impl.CallEmitter.Inline;
import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 分析累加式、周期项与仿射递推。无法证明适用时交还循环生成器。 */
final class ReductionOptimizer {
    private final IRGenerator gen;

    ReductionOptimizer(IRGenerator gen) {
        this.gen = gen;
    }

    // 计数器只在末句改变；向量化另行检查步长为一。
    // 只接受一个局部整数的加减归约，拒绝任何额外语句和对累加器的二次读取。
    Splc.AdditiveExprContext reduction(Splc.WhileStatementContext c) {
        if (c.block().statement().size() != 2) return null;
        return reduction(c.block().statement(0));
    }

    Splc.AdditiveExprContext reduction(Splc.StatementContext stmt) {
        var statement = stmt.expressionStatement();
        if (statement == null || !(statement.expression() instanceof Splc.AssignmentExprContext a)
                || !(a.expression(0) instanceof Splc.IdentifierExprContext target)
                || !gen.stmtGen.safeCandidate(target) || !(a.expression(1) instanceof Splc.AdditiveExprContext sum)
                || !sum.expression(0).getText().equals(target.getText())) return null;
        return sum;
    }
    // 求多项式次数上界。3 表示不支持。加法归约禁止增量读取累加器，仿射递推则允许。
    private int degree(Splc.ExpressionContext e, String index, String target, boolean affine) {
        return degree(e, id -> {
            if (!gen.stmtGen.safeCandidate(id)) return 3;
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
            Inline f = gen.inlineable.get(call.Identifier().getText());
            var args = gen.callGen.arguments(call);
            if (f == null || f.choose(args) == null) return 3;
            Map<String, Integer> slots = new HashMap<>();
            java.util.function.ToIntFunction<Splc.IdentifierExprContext> inner = id -> slots.getOrDefault(id.getText(), 3);
            for (int i = 0; i < args.size(); i++) {
                int d = degree(args.get(i), env);
                if (d == 3) return 3;
                slots.put(f.params().get(i), d);
            }
            for (var def : f.defs()) {
                int d = degree(def.expression(), inner);
                if (d == 3) return 3;
                slots.put(def.name(), d);
            }
            return degree(f.choose(args), inner);
        }
        return 3;
    }

    String calc(String op, String a, String b) {
        return gen.intGen.arithmetic(op, a, b).value();
    }
    // 仅对无调用、无副作用、无异常的整数多项式代入 SSA 操作数。
    private String sample(Splc.ExpressionContext e, String i, String x, String index, String acc) {
        String oldI = gen.locals.put(i, index), oldX = gen.locals.put(x, acc);
        String result = gen.exprGen.value(e).value();
        gen.locals.put(i, oldI);
        gen.locals.put(x, oldX);
        return result;
    }
    // 前 n 项和 = n*t0 + C(n,2)*一阶差分 + C(n,3)*二阶差分。
    private String series(String count, String initial, String diff, String second) {
        String total = calc("mul", count, initial);
        if (diff.equals("0") && second.equals("0")) return total;
        String n = gen.pure("zext i32 " + count + " to i64");
        String half = triangle(n);
        String pairs = gen.pure("trunc i64 " + half + " to i32");
        total = calc("add", total, calc("mul", pairs, diff));
        if (second.equals("0")) return total;
        // C(n,3) = C(n,2)*(n-2)/3。模 2^32 下，3 的乘法逆元为 0xAAAAAAAB。
        String triples = calc("mul", calc("mul", pairs, calc("sub", count, "2")), "-1431655765");
        return calc("add", total, calc("mul", triples, second));
    }

    private String triangle(String n) {
        String prev = gen.pure("sub i64 " + n + ", 1");
        return gen.pure("lshr i64 " + gen.pure("mul i64 " + n + ", " + prev) + ", 1");
    }
    // 前 n 个非负下标分成 q 个完整周期和 r 个尾项。所有前缀和均小于 2^62。
    private String prefix(String n, int period, boolean quotient) {
        String wide = gen.pure("zext i32 " + n + " to i64");
        if (period == 0) return triangle(wide);
        String q = gen.pure("udiv i64 " + wide + ", " + period);
        String r = gen.pure("sub i64 " + wide + ", " + gen.pure("mul i64 " + q + ", " + period));
        String full = quotient ? gen.pure("mul i64 " + triangle(q) + ", " + period)
                : gen.pure("mul i64 " + q + ", " + (period * (period - 1L) / 2));
        String tail = quotient ? gen.pure("mul i64 " + q + ", " + r) : triangle(r);
        return gen.pure("add i64 " + full + ", " + tail);
    }
    // s += i%d、s += i/d 和带外层取模的非负累加。若加法可能回绕则保留逐轮语义。
    private boolean foldPeriodic(Splc.WhileStatementContext c, Splc.ExpressionContext rhs,
                                 String i, String x, String index,
                                 String target, Splc.ExpressionContext end) {
        String first = gen.locals.get(i), seed = gen.locals.get(x);
        if (!gen.intGen.constant(first) || Integer.parseInt(first) < 0) return false;
        int mod = 0, period = 0;
        boolean quotient = false;
        rhs = gen.exprGen.unparen(rhs);
        if (rhs instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MOD
                && m.expression(1) instanceof Splc.NumberExprContext n) {
            mod = Integer.parseUnsignedInt(n.getText());
            if (mod <= 0 || !gen.intGen.constant(seed) || Integer.parseInt(seed) < 0 || Integer.parseInt(seed) >= mod)
                return false;
            rhs = gen.exprGen.unparen(m.expression(0));
        }
        if (!(rhs instanceof Splc.AdditiveExprContext sum) || !sum.expression(0).getText().equals(target)
                || (mod > 0 && sum.op.getType() != SplLexer.PLUS)) return false;
        var term = gen.exprGen.unparen(sum.expression(1));
        if (term instanceof Splc.MultiplicativeExprContext m && m.op.getType() != SplLexer.MUL
                && m.expression(1) instanceof Splc.NumberExprContext n) {
            period = Integer.parseUnsignedInt(n.getText());
            if (period <= 0) return false;
            quotient = m.op.getType() == SplLexer.DIV;
            term = gen.exprGen.unparen(m.expression(0));
        }
        if (!term.getText().equals(index) || (mod == 0 && period == 0)) return false;
        String limit = gen.exprGen.value(end).value();
        boolean needsTail = false;
        if (mod > 0) {
            int maxIndex = gen.intGen.constant(limit) ? Math.max(1, Integer.parseInt(limit)) - 1 : Integer.MAX_VALUE - 1;
            int maxTerm = period == 0 ? maxIndex : quotient ? maxIndex / period : period - 1;
            if ((long) maxTerm + mod - 1 > Integer.MAX_VALUE) {
                if (period != 0) return false;
                // 接近 INT_MAX 的下标可能让 s+i 回绕，超出证明范围的部分仍用原循环。
                int cap = Integer.MAX_VALUE - mod + 2;
                String high = gen.pure("icmp sgt i32 " + limit + ", " + cap);
                limit = gen.pure("select i1 " + high + ", i32 " + cap + ", i32 " + limit);
                needsTail = true;
            }
        }
        String active = gen.pure("icmp slt i32 " + first + ", " + limit);
        String last = gen.pure("select i1 " + active + ", i32 " + limit + ", i32 " + first);
        String delta = gen.pure("sub i64 " + prefix(last, period, quotient) + ", " + prefix(first, period, quotient));
        if (mod != 0) {
            String total = gen.pure("add i64 " + delta + ", " + seed);
            String rem = gen.pure("urem i64 " + total + ", " + mod);
            gen.locals.put(x, gen.pure("trunc i64 " + rem + " to i32"));
        } else {
            String amount = gen.pure("trunc i64 " + delta + " to i32");
            gen.locals.put(x, calc(ARITH_OPS.get(sum.op.getType()), seed, amount));
        }
        gen.locals.put(i, last);
        if (needsTail) gen.loopGen.emitLoop(c, new LinkedHashSet<>(List.of(target, index)));
        return true;
    }
    // 已确认循环中只更新两个整数。对固定数组元素的纯读也可以归约，不能有赋值或调用。
    boolean invariantTerm(ParseTree node, String index, String target) {
        if (node instanceof Splc.AssignmentExprContext || node instanceof Splc.CallExprContext) return false;
        if (node instanceof Splc.IdentifierExprContext id)
            return !id.getText().equals(index) && !id.getText().equals(target);
        for (int i = 0; i < node.getChildCount(); i++)
            if (!invariantTerm(node.getChild(i), index, target)) return false;
        return true;
    }
    // 只折叠不含变量和调用的整数运算。这里沿用源程序的 i32 回绕语义。
    Integer literal(Splc.ExpressionContext expr) {
        var e = gen.exprGen.unparen(expr);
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
        var e = gen.exprGen.unparen(expr);
        if (!gen.vectorGen.reads(e, target)) return 0;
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
        String first = gen.locals.get(i);
        String d = sample(rhs, i, x, first, "0");
        String result = calc("add", calc("mul", "" + m, gen.locals.get(x)), calc("mul", "" + u, d));
        if (v == 0) return result;
        String b = calc("sub", sample(rhs, i, x, calc("add", first, "1"), "0"), d);
        return calc("add", result, calc("mul", "" + v, b));
    }
    // x' = (a*x+b*i+c) % m。只有整段递推都在非负 i32 范围内时才可在模 m 下合成。
    private boolean foldModAffine(Splc.WhileStatementContext loop, Splc.ExpressionContext expr,
                                  String index, String target, Splc.ExpressionContext end) {
        if (!(gen.exprGen.unparen(expr) instanceof Splc.MultiplicativeExprContext rem) || rem.op.getType() != SplLexer.MOD)
            return false;
        var divisor = gen.exprGen.unparen(rem.expression(1));
        if (!(divisor instanceof Splc.NumberExprContext || divisor instanceof Splc.IdentifierExprContext
                && gen.stmtGen.safeCandidate(divisor) && !divisor.getText().equals(target) && !divisor.getText().equals(index)))
            return false;
        Integer mod = gen.intGen.integerConstant(gen.exprGen.value(divisor).value());
        var formula = rem.expression(0);
        if (mod == null || mod <= 1 || degree(formula, index, target, true) > 1) return false;
        String i = gen.lookup(index).ptr(), x = gen.lookup(target).ptr();
        Integer first = gen.intGen.integerConstant(gen.locals.get(i));
        if (first == null || first < 0) return false;
        String seed = gen.locals.get(x), limit = gen.exprGen.value(end).value();
        Integer bias = gen.intGen.integerConstant(sample(formula, i, x, "0", "0"));
        if (bias == null || bias < 0) return false;
        Integer atX = gen.intGen.integerConstant(sample(formula, i, x, "0", "1"));
        Integer atI = gen.intGen.integerConstant(sample(formula, i, x, "1", "0"));
        if (atX == null || atI == null || atX < bias || atI < bias) return false;
        int a = atX - bias, b = atI - bias;
        long room = Integer.MAX_VALUE - bias - (long) a * (mod - 1);
        if (room < 0) return false;
        long cap = b == 0 ? Integer.MAX_VALUE : Math.min(Integer.MAX_VALUE, room / b + 1);
        // 短循环不值得做宽除法；初值、界限或溢出条件不满足时走原有展开和尾循环。
        long threshold = first + 128L;
        if (threshold > cap || gen.intGen.constant(limit) && (Integer.parseInt(limit) < threshold || Integer.parseInt(limit) > cap)
                || gen.intGen.constant(seed) && Integer.compareUnsigned(Integer.parseInt(seed), mod) >= 0) return false;
        String ok = gen.pure("icmp sge i32 " + limit + ", " + threshold);
        if (cap < Integer.MAX_VALUE)
            ok = gen.pure("and i1 " + ok + ", " + gen.pure("icmp sle i32 " + limit + ", " + cap));
        if (!gen.intGen.constant(seed))
            ok = gen.pure("and i1 " + ok + ", " + gen.pure("icmp ult i32 " + seed + ", " + mod));
        String fast = gen.lab("mod.fast"), slow = gen.lab("mod.slow"), done = gen.lab("mod.end");
        gen.line("br i1 " + ok + ", label %" + fast + ", label %" + slow);
        gen.mark(fast);
        gen.usesModAffine = true;
        String n = calc("sub", limit, first.toString());
        String result = gen.emitTemporary("call i32 @.spl.mod.affine(i32 " + n + ", i32 " + seed
                + ", i64 " + first + ", i64 " + a + ", i64 " + b + ", i64 " + bias + ", i64 " + mod + ")");
        var solved = new LinkedHashMap<>(gen.locals);
        solved.put(x, result);
        solved.put(i, limit);
        gen.line("br label %" + done);
        gen.mark(slow);
        Set<String> written = new LinkedHashSet<>(List.of(target, index));
        gen.loopGen.unrolled(loop, written, 1, gen.loopGen.moduloChain(loop, written));
        gen.loops.getLast().scalarTail = true;
        gen.loopGen.emitLoop(loop, written);
        String latch = gen.jumpIfOpen(done);
        gen.mark(done);
        gen.stmtGen.merge(solved, fast, latch);
        return true;
    }

    boolean foldReduction(Splc.WhileStatementContext c, int step) {
        var ss = c.block().statement();
        if (ss.size() != 2 || ss.get(0).expressionStatement() == null
                || !(ss.get(0).expressionStatement().expression() instanceof Splc.AssignmentExprContext set)
                || !(set.expression(0) instanceof Splc.IdentifierExprContext dst) || !gen.stmtGen.safeCandidate(dst)) return false;
        var args = c.expression().getRuleContexts(Splc.ExpressionContext.class);
        int op = c.expression() instanceof Splc.RelationalExprContext r ? r.op.getType() : SplLexer.NEQ;
        boolean simple = step == 1 && op == SplLexer.LT;
        String index = args.get(0).getText(), target = dst.getText();
        String i = gen.lookup(index).ptr(), x = gen.lookup(target).ptr();
        var rhs = set.expression(1);
        if (simple && foldPeriodic(c, rhs, i, x, index, target, args.get(1))) return true;
        if (simple && foldModAffine(c, rhs, index, target, args.get(1))) return true;
        var sum = reduction(c);
        int order = sum == null ? 3 : degree(sum.expression(1), index, target, false);
        if (!simple && order > 2) return false;
        boolean guarded = order > 2 && sum != null && invariantTerm(sum.expression(1), index, target);
        if (order > 2 && !guarded && degree(rhs, index, target, true) > 1) return false;
        String first = gen.locals.get(i), seed = gen.locals.get(x), limit = gen.exprGen.value(args.get(1)).value();
        if (simple && order > 2 && !guarded && gen.intGen.constant(first) && gen.intGen.constant(limit)) {
            long n = (long) Integer.parseInt(limit) - Integer.parseInt(first);
            if (n <= 0) return true;
            Integer a = coefficient(rhs, target);
            if (a != null) {
                gen.locals.put(x, fixedAffine(rhs, i, x, a, n));
                gen.locals.put(i, limit);
                return true;
            }
            if (n <= 8) return false; // 系数未知时，短循环直接展开更便宜。
        }
        String lo = step > 0 ? first : limit, hi = step > 0 ? limit : first;
        String active = gen.pure("icmp slt i32 " + lo + ", " + hi);
        String distance = gen.pure("sub i32 " + hi + ", " + lo);
        String count = gen.pure("select i1 " + active + ", i32 " + distance + ", i32 0");
        // 只合并不会越过界限的完整步数。下标差可能超过 INT_MAX，按无符号数相除。
        if (Math.abs(step) > 1) count = gen.pure("udiv i32 " + count + ", " + Math.abs(step));
        String result;
        if (guarded) {
            // 零次循环不得访问数组或执行除法。先判定进入，再把相同增量只计算一次。
            String origin = gen.currentLabel, run = gen.lab("sum.run"), end = gen.lab("sum.end");
            gen.line("br i1 " + active + ", label %" + run + ", label %" + end);
            gen.mark(run);
            String delta = calc("mul", count, gen.exprGen.value(sum.expression(1)).value());
            String changed = calc(ARITH_OPS.get(sum.op.getType()), seed, delta);
            String from = gen.jumpIfOpen(end);
            gen.mark(end);
            result = gen.emitTemporary("phi i32 [ " + seed + ", %" + origin + " ], [ " + changed + ", %" + from + " ]");
        } else if (order <= 2) {
            var term = sum.expression(1);
            String t0 = gen.exprGen.value(term).value(), d1 = "0", d2 = "0";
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
            gen.usesAffine = true;
            result = gen.emitTemporary("call i32 @.spl.affine(i32 " +
                    String.join(", i32 ", count, seed, first, a, b, bias) + ")");
        }
        gen.locals.put(x, result);
        gen.locals.put(i, calc("add", first, calc("mul", count, Integer.toString(step))));
        if (!simple && !(step == -1 && op == SplLexer.GT))
            gen.loopGen.emitLoop(c, new LinkedHashSet<>(List.of(target, index)));
        return true;
    }
}
