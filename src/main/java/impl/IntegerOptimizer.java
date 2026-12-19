package impl;

import static impl.IRGenerator.*;

import java.util.*;

/** 整数运算与比较。维护数值范围，处理常量折叠、乘除和取余。 */
final class IntegerOptimizer {
    private final IRGenerator gen;

    IntegerOptimizer(IRGenerator gen) {
        this.gen = gen;
    }

    boolean constant(String s) {
        return !s.startsWith("%");
    }

    Integer integerConstant(String operand) {
        return constant(operand) ? Integer.valueOf(operand) : null;
    }

    Val compare(String op, String a, String b) {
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
            return new Val(gen.INT, result ? "1" : "0");
        }
        Range x = range(a), y = range(b);
        if (x.hi() < y.lo() || x.lo() > y.hi() || x.lo() == x.hi() && y.lo() == y.hi())
            return compare(op, Long.toString(x.lo()), Long.toString(y.lo()));
        return asInt(gen.pure("icmp " + op + " i32 " + a + ", " + b));
    }

    Val asInt(String flag) {
        String r = gen.pure("zext i1 " + flag + " to i32");
        gen.predicates.put(r, flag);
        gen.ranges.put(r, Range.BOOL);
        return new Val(gen.INT, r);
    }

    Range range(String v) {
        if (v == null) return Range.FULL;
        if (!constant(v)) return gen.ranges.getOrDefault(v, Range.FULL);
        int c = Integer.parseInt(v);
        return new Range(c, c);
    }

    long bound(String v) { return range(v).magnitude(); }

    String mergedInt(String a, String b, String instruction) {
        String r = gen.emitTemporary(instruction);
        Range span = range(a).union(range(b));
        if (!span.equals(Range.FULL)) gen.ranges.put(r, span);
        return r;
    }

    Val arithmetic(String op, String a, String b) {
        // 交换律运算统一把常量放右侧，范围分析和指令选择共用这一约定。
        if ((op.equals("add") || op.equals("mul")) && constant(a) && !constant(b))
            return arithmetic(op, b, a);
        // 相邻整数常量在模 2^32 下合并，不能将这条等式当作不会溢出的证明。
        boolean mul = op.equals("mul");
        boolean combine = !constant(a) && constant(b) && (mul || op.equals("add") || op.equals("sub"));
        if (combine) {
            ConstantOp prev = gen.constantOps.get(a);
            if (prev != null && prev.multiply() == mul) {
                int c = Integer.parseInt(b);
                int merged = mul ? prev.literal() * c : prev.literal() + (op.equals("sub") ? -c : c);
                return arithmetic(mul ? "mul" : "add", prev.input(), Integer.toString(merged));
            }
        }
        Val result = simplify(op, a, b);
        String r = result.value();
        if (constant(r) || r.equals(a) || r.equals(b)) return result;
        if (combine) {
            int c = Integer.parseInt(b);
            gen.constantOps.put(r, new ConstantOp(a, op.equals("sub") ? -c : c, mul));
        }
        Range span = range(a).apply(op, range(b));
        if (!span.equals(Range.FULL)) {
            gen.ranges.put(r, span);
            // 宽乘法分配要求中间的 i32 加乘本身不回绕。
            if (op.equals("mul") && constant(b)) gen.products.put(r, new Product(a, Integer.parseInt(b)));
            if (op.equals("add")) gen.sums.put(r, new Sum(a, b));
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
            return new Val(gen.INT, Integer.toString(r));
        }
        if (op.equals("sub") && a.equals(b)) return new Val(gen.INT, "0");
        if (gen.batch != null && op.equals("mul") && x == null && y == null) {
            String factor = a.equals(gen.batch.current()) ? b : b.equals(gen.batch.current()) ? a : null;
            if (factor != null && gen.loops.getLast().available(factor)) {
                String phi = gen.batch.scaled().computeIfAbsent(factor, key -> gen.tmp());
                if (gen.batch.offset() == 0) return new Val(gen.INT, phi);
                return new Val(gen.INT, gen.pure("add i32 " + phi + ", " + multiplyConstant(factor, gen.batch.offset())));
            }
        }
        if (y != null) {
            if (y == 0 && !division) return new Val(gen.INT, op.equals("mul") ? "0" : a);
            if (op.equals("mul")) return new Val(gen.INT, multiplyConstant(a, y));
            if (division && y != 0) return divide(a, y, op.equals("srem"));
        }
        if (division && y == null && !gen.loops.isEmpty()
                && !gen.loops.getLast().scalarTail
                && gen.loops.getLast().available(b) && !gen.loops.getLast().available(a))
            return runtimeDivide(a, b, op.equals("srem"));
        return new Val(gen.INT, gen.pure(op + " i32 " + a + ", " + b));
    }
    // 循环不变除数：k = 31 + ceil(log2 d)，m = floor(2^k/d) + 1。
    // m < 2^32，乘积适合有符号 i64。非整除时缩放误差小于 1/d；
    // d 是 2 的幂时仅 a = INT_MIN 可达 1/d，此时必整除，负数加一仍正确。
    private Val runtimeDivide(String a, String b, boolean remainder) {
        String sign = gen.pure("ashr i32 " + b + ", 31");
        String d = gen.pure("sub i32 " + gen.pure("xor i32 " + b + ", " + sign) + ", " + sign);
        // 预计算可能在零次循环前执行，不能在此引入除零。
        String zero = gen.pure("icmp eq i32 " + d + ", 0");
        String safe = gen.pure("select i1 " + zero + ", i32 1, i32 " + d);
        String divisor = gen.pure("zext i32 " + safe + " to i64");
        gen.usesCtlz = true;
        String prev = gen.pure("sub i32 " + safe + ", 1");
        String zeros = gen.pure("call i32 @llvm.ctlz.i32(i32 " + prev + ", i1 false)");
        String k = gen.pure("zext i32 " + gen.pure("sub i32 63, " + zeros) + " to i64");
        String scale = gen.pure("shl i64 1, " + k);
        String m = gen.pure("add i64 " + gen.pure("udiv i64 " + scale + ", " + divisor) + ", 1");
        String x = gen.pure("sext i32 " + a + " to i64");
        String product = gen.pure("mul i64 " + x + ", " + m);
        String high = gen.pure("ashr i64 " + product + ", " + k);
        String q = gen.pure("trunc i64 " + high + " to i32");
        if (remainder) {
            String bias = gen.pure("and i32 " + gen.pure("ashr i32 " + a + ", 31") + ", " + d);
            String adjusted = gen.pure("sub i32 " + a + ", " + bias);
            return arithmetic("sub", adjusted, gen.pure("mul i32 " + q + ", " + d));
        }
        q = gen.pure("add i32 " + q + ", " + gen.pure("lshr i32 " + a + ", 31"));
        return arithmetic("sub", gen.pure("xor i32 " + q + ", " + sign), sign);
    }
    // 2^k 及其相邻因子可用移位和一次加减表示。
    private String multiplyConstant(String a, int factor) {
        if (factor == 1) return a;
        if (factor == -1) return gen.pure("sub i32 0, " + a);
        if (Integer.bitCount(factor) == 1)
            return gen.pure("shl i32 " + a + ", " + Integer.numberOfTrailingZeros(factor));
        if (factor > 2) {
            int power = Integer.highestOneBit(factor + 1);
            if (factor == power - 1 || factor == power + 1) {
                String shifted = gen.pure("shl i32 " + a + ", " + Integer.numberOfTrailingZeros(power));
                return gen.pure((factor == power - 1 ? "sub" : "add") + " i32 " + shifted + ", " + a);
            }
        }
        return gen.pure("mul i32 " + a + ", " + factor);
    }
    // (x*k + y)*m = x*(k*m) + y*m。两条乘法链可并行，最终缩放结果仍精确。
    private String scaled(String a, long m) {
        Sum sum = gen.sums.get(a);
        if (sum != null && (gen.products.containsKey(sum.left()) || gen.products.containsKey(sum.right()))) {
            String left = multiplyWide(sum.left(), m);
            String right = multiplyWide(sum.right(), m);
            return gen.pure("add i64 " + left + ", " + right);
        }
        return multiplyWide(a, m);
    }

    private String multiplyWide(String a, long m) {
        Product p = gen.products.get(a);
        if (p != null) {
            m *= p.factor();
            a = p.input();
        }
        if (constant(a)) return Long.toString(Long.parseLong(a) * m);
        String wide = gen.pure("sext i32 " + a + " to i64");
        return gen.pure("mul i64 " + wide + ", " + m);
    }
    // 对非 2 的幂，用向上取整的倒数做宽乘法。缩放误差小于 1/d，负数需另做向零修正。
    private String reciprocalQuotient(String a, long d) {
        int bits = Long.SIZE - Long.numberOfLeadingZeros(bound(a) - 1);
        int k = bits + Long.SIZE - Long.numberOfLeadingZeros(d - 1);
        long m = ((1L << k) + d - 1) / d;
        int zeros = Long.numberOfTrailingZeros(m);
        String product = scaled(a, m >> zeros);
        String high = gen.pure("ashr i64 " + product + ", " + (k - zeros));
        return gen.pure("trunc i64 " + high + " to i32");
    }

    private Val divide(String a, int divisor, boolean remainder) {
        long d = Math.abs((long) divisor);
        if (d == 1 && remainder) return new Val(gen.INT, "0");
        if (bound(a) < d) return new Val(gen.INT, remainder ? a : "0");
        boolean unsigned = range(a).lo() >= 0;
        String q = a;
        if (d > 1 && Long.bitCount(d) == 1) {
            if (unsigned && remainder) return new Val(gen.INT, gen.pure("and i32 " + a + ", " + (d - 1)));
            // 有符号右移向下取整，负数先加 d-1。
            String adjusted = unsigned ? a : gen.pure("add i32 " + a + ", " + signMask(a, d - 1));
            q = gen.pure((unsigned ? "lshr" : "ashr") + " i32 " + adjusted + ", " + Long.numberOfTrailingZeros(d));
        } else if (d > 1) {
            if (remainder && gen.batch != null && gen.batch.offset() > 0 && gen.batch.current().equals(a)
                    && d > gen.batch.offset() && d + gen.batch.offset() <= Integer.MAX_VALUE) {
                String base = divide(gen.batch.first(), divisor, true).value();
                String r = gen.pure("add i32 " + base + ", " + gen.batch.offset());
                String wrapped = gen.pure("sub i32 " + r + ", " + d);
                String over = gen.pure("icmp sge i32 " + r + ", " + d);
                return new Val(gen.INT, gen.pure("select i1 " + over + ", i32 " + wrapped + ", i32 " + r));
            }
            if (remainder && bound(a) < 2 * d) return smallRemainder(a, d);
            q = reciprocalQuotient(a, d);
            if (!unsigned) {
                // 取余时把修正移到被除数一侧，让符号处理与 q*d 并行。
                if (remainder) a = gen.pure("sub i32 " + a + ", " + signMask(a, d));
                else q = gen.pure("add i32 " + q + ", " + gen.pure("lshr i32 " + a + ", 31"));
            }
        }
        if (remainder) return arithmetic("sub", a, gen.pure("mul i32 " + q + ", " + d));
        return divisor < 0 ? arithmetic("sub", "0", q) : new Val(gen.INT, q);
    }

    private String signMask(String a, long mask) {
        String sign = gen.pure("ashr i32 " + a + ", 31");
        return gen.pure("and i32 " + sign + ", " + mask);
    }
    // |a| < 2d，商只能是 -1、0、1。
    private Val smallRemainder(String a, long d) {
        Range span = range(a);
        if (span.lo() >= d) return new Val(gen.INT, gen.reductionGen.calc("sub", a, "" + d));
        if (span.hi() <= -d) return new Val(gen.INT, gen.reductionGen.calc("add", a, "" + d));
        if (span.lo() > -d) {
            String over = gen.pure("icmp sge i32 " + a + ", " + d);
            String smaller = gen.pure("sub i32 " + a + ", " + d);
            return new Val(gen.INT, gen.pure("select i1 " + over + ", i32 " + smaller + ", i32 " + a));
        }
        if (span.hi() < d) {
            String under = gen.pure("icmp sle i32 " + a + ", " + (-d));
            String larger = gen.pure("add i32 " + a + ", " + d);
            return new Val(gen.INT, gen.pure("select i1 " + under + ", i32 " + larger + ", i32 " + a));
        }
        String pos = gen.pure("icmp sge i32 " + a + ", " + d);
        String neg = gen.pure("icmp sle i32 " + a + ", " + (-d));
        String low = gen.pure("sub i32 " + a + ", " + d);
        String high = gen.pure("add i32 " + a + ", " + d);
        String partial = gen.pure("select i1 " + pos + ", i32 " + low + ", i32 " + a);
        return new Val(gen.INT, gen.pure("select i1 " + neg + ", i32 " + high + ", i32 " + partial));
    }
}
