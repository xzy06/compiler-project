package impl;

import generated.Splc;
import generated.SplLexer;
import java.util.*;

/**
 * 将同一整数环上的多条赋值合成一个线性变换。最后两列分别是下标和常数项。
 * 只生成变换系数，初值和执行次数仍由运行时提供。
 */
final class AffineBatch {
    private final List<String> names;
    private final String index;
    private final int size;
    private final long modulus;
    private int period = 1;
    private static final int MAX_PERIOD = 1024;

    AffineBatch(List<String> names, String index, int mod) {
        this.names = names;
        this.index = index;
        size = names.size() + 2;
        modulus = mod == 0 ? 1L << 32 : mod;
    }

    int period() { return period; }

    private long reduce(long x) {
        // i32 回绕只需要乘积的低 32 位，Java long 溢出不改变这些位。
        return modulus == (1L << 32) ? x & 0xffffffffL : Math.floorMod(x, modulus);
    }

    private long[] unit(int col, long value) {
        long[] v = new long[size];
        v[col] = reduce(value);
        return v;
    }

    private static Splc.ExpressionContext strip(Splc.ExpressionContext e) {
        while (e instanceof Splc.ParenExprContext p) e = p.expression();
        return e;
    }

    // 只接受线性组合。i % k 的值在每个周期的相同位置相同。
    private long[] linear(Splc.ExpressionContext expr, int phase) {
        var e = strip(expr);
        if (e instanceof Splc.NumberExprContext n)
            return unit(size - 1, Integer.parseUnsignedInt(n.getText()));
        if (e instanceof Splc.IdentifierExprContext id) {
            int col = index.equals(id.getText()) ? size - 2 : names.indexOf(id.getText());
            return col < 0 ? null : unit(col, 1);
        }
        if (e instanceof Splc.AdditiveExprContext a) {
            long[] x = linear(a.expression(0), phase), y = linear(a.expression(1), phase);
            if (x == null || y == null) return null;
            int sign = a.op.getType() == SplLexer.PLUS ? 1 : -1;
            for (int j = 0; j < size; j++) x[j] = reduce(x[j] + sign * y[j]);
            return x;
        }
        if (!(e instanceof Splc.MultiplicativeExprContext m)) return null;
        var a = strip(m.expression(0));
        var b = strip(m.expression(1));
        if (m.op.getType() == SplLexer.MOD && a instanceof Splc.IdentifierExprContext
                && a.getText().equals(index) && b instanceof Splc.NumberExprContext n) {
            int k = Integer.parseUnsignedInt(n.getText());
            if (k <= 0 || k > MAX_PERIOD) return null;
            int p = period;
            while (p <= MAX_PERIOD && p % k != 0) p += period;
            if (p > MAX_PERIOD) return null;
            period = p;
            return unit(size - 1, phase % k);
        }
        if (m.op.getType() != SplLexer.MUL) return null;
        boolean left = a instanceof Splc.NumberExprContext;
        if (!((left ? a : b) instanceof Splc.NumberExprContext n)) return null;
        long[] x = linear(left ? b : a, phase);
        if (x == null) return null;
        int factor = Integer.parseUnsignedInt(n.getText());
        for (int j = 0; j < size; j++) x[j] = reduce(x[j] * factor);
        return x;
    }

    private long[] apply(long[] row, long[][] state) {
        long[] result = new long[size];
        for (int j = 0; j < size; j++)
            for (int k = 0; k < size; k++)
                result[j] = reduce(result[j] + row[k] * state[k][j]);
        return result;
    }

    // 每条赋值立即替换对应行，下一条读到的就是更新后的变量。
    long[][] compose(List<Splc.ExpressionContext> formulas, int start) {
        long[][] state = new long[size][];
        for (int j = 0; j < size; j++) state[j] = unit(j, 1);
        for (int t = 0; t < period; t++) {
            for (int j = 0; j < formulas.size(); j++) {
                long[] row = linear(formulas.get(j), start + t);
                if (row == null) return null;
                state[j] = apply(row, state);
            }
            state[size - 2][size - 1] = reduce(t + 1);
        }
        return state;
    }

    // 第 b 组系数表示连续执行 2^b 个周期。下标的更新在 IR 中直接做加法。
    String table(long[][] power, String name) {
        StringJoiner data = new StringJoiner(", ");
        int count = 0;
        for (long span = period; span <= Integer.MAX_VALUE; span *= 2) {
            long[][] next = new long[size][];
            for (int j = 0; j < size; j++) {
                if (j < names.size()) for (long x : power[j]) {
                    data.add("i32 " + (int) x);
                    count++;
                }
                next[j] = apply(power[j], power);
            }
            power = next;
        }
        return name + " = private constant [" + count + " x i32] [" + data + "]\n";
    }
}
