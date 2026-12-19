package impl;

import static impl.IRGenerator.*;

import generated.Splc;
import generated.SplLexer;
import java.util.*;

/** 从 value 进入。区分左值地址和右值，处理字段、下标、幂和短路求值。 */
final class ExpressionEmitter {
    private final IRGenerator gen;

    ExpressionEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    Splc.ExpressionContext unparen(Splc.ExpressionContext e) {
        while (e instanceof Splc.ParenExprContext p) e = p.expression();
        return e;
    }

    Val load(Var v) {
        if (gen.locals.containsKey(v.ptr())) return new Val(v.type(), gen.locals.get(v.ptr()));
        if (gen.parts.containsKey(v.ptr())) {
            String aggregate = "zeroinitializer";
            var fields = gen.parts.get(v.ptr());
            for (int j = 0; j < fields.size(); j++) {
                Val field = load(fields.get(j));
                aggregate = gen.pure("insertvalue " + v.type().ir() + " " + aggregate + ", "
                        + field.type().ir() + " " + field.value() + ", " + j);
            }
            return new Val(v.type(), aggregate);
        }
        if (v.type() == gen.INT && gen.memory.containsKey(v.ptr())) return new Val(gen.INT, gen.memory.get(v.ptr()));
        String r = gen.emitTemporary("load " + v.type().ir() + ", ptr " + v.ptr());
        if (v.type() == gen.INT) gen.memory.put(v.ptr(), r);
        return new Val(v.type(), r);
    }
    // 读取变量、字段和数组元素时先求地址，再用 load 取值。
    Val value(Splc.ExpressionContext e) {
        if (e instanceof Splc.NumberExprContext x)
            return new Val(gen.INT, Integer.toString(Integer.parseUnsignedInt(x.Number().getText())));
        if (e instanceof Splc.ParenExprContext x) return value(x.expression());
        if (e instanceof Splc.IdentifierExprContext || e instanceof Splc.IndexExprContext
                || e instanceof Splc.FieldExprContext) {
            Var v = address(e, true);
            return gen.locals.containsKey(v.ptr()) ? new Val(gen.INT, gen.locals.get(v.ptr())) : load(v);
        }
        if (e instanceof Splc.CallExprContext x) return gen.callGen.call(x);
        if (e instanceof Splc.AssignmentExprContext x) {
            Var dst = lvalue(x.expression(0));
            Val v = value(x.expression(1));
            gen.stmtGen.store(dst, v);
            // 返回右值本身以支持链式/嵌套赋值（如 a = b = 1）。
            return v;
        }
        if (e instanceof Splc.UnaryExprContext x) {
            Val a = value(x.expression());
            gen.require(gen.INT, a.type());
            int op = x.op.getType();
            if (op == SplLexer.PLUS) return a;
            if (op == SplLexer.MINUS) return gen.intGen.arithmetic("sub", "0", a.value());
            return gen.intGen.compare("eq", a.value(), "0");
        }
        if (e instanceof Splc.AndExprContext x)
            return logical(x.expression(0), x.expression(1), true);
        if (e instanceof Splc.OrExprContext x)
            return logical(x.expression(0), x.expression(1), false);
        List<Splc.ExpressionContext> es = e.getRuleContexts(Splc.ExpressionContext.class);
        Val a = value(es.get(0)), b = value(es.get(1));
        gen.require(gen.INT, a.type());
        gen.require(gen.INT, b.type());
        if (e instanceof Splc.PowerExprContext) return power(a, b);
        int op;
        if (e instanceof Splc.MultiplicativeExprContext x) op = x.op.getType();
        else if (e instanceof Splc.AdditiveExprContext x) op = x.op.getType();
        else if (e instanceof Splc.RelationalExprContext x) op = x.op.getType();
        else if (e instanceof Splc.EqualityExprContext x) op = x.op.getType();
        else throw new IllegalStateException();
        String inst = ARITH_OPS.get(op);
        if (inst != null) return gen.intGen.arithmetic(inst, a.value(), b.value());
        return gen.intGen.compare(ICMP_PREDS.get(op), a.value(), b.value());
    }

    private Val power(Val base, Val exponent) {
        Integer n = gen.intGen.integerConstant(exponent.value());
        if (n == null || (n > 16 && !gen.intGen.constant(base.value()))) {
            String call = "call i32 @__spl_pow(i32 " + base.value() + ", i32 " + exponent.value() + ")";
            return new Val(gen.INT, gen.emitTemporary(call));
        }
        if (n < 0) return new Val(gen.INT, "0");
        Val result = new Val(gen.INT, "1");
        while (n > 0) {
            if ((n & 1) != 0) result = gen.intGen.arithmetic("mul", result.value(), base.value());
            n >>= 1;
            if (n > 0) base = gen.intGen.arithmetic("mul", base.value(), base.value());
        }
        return result;
    }
    // 短路求值：左操作数决定是否跳转至 rhs。用 currentLabel 记录实际前驱块，以兼容嵌套 &&/|| 后 phi 的来源块匹配。
    private Val logical(Splc.ExpressionContext left, Splc.ExpressionContext right, boolean and) {
        String a = truth(value(left));
        if (gen.intGen.constant(a)) {
            if (a.equals("true") != and) return new Val(gen.INT, and ? "0" : "1");
            Val b = value(right);
            return gen.intGen.compare("ne", b.value(), "0");
        }
        String origin = gen.currentLabel, rhs = gen.lab("logic.rhs"), end = gen.lab("logic.end");
        gen.line("br i1 %s, label %%%s, label %%%s".formatted(a, and ? rhs : end, and ? end : rhs));
        var skipped = new LinkedHashMap<>(gen.locals);
        gen.mark(rhs);
        String b = truth(value(right));
        String rhsBlock = gen.currentLabel;
        gen.line("br label %" + end);
        gen.mark(end);
        gen.stmtGen.merge(skipped, origin, rhsBlock);
        String phi = "phi i1 [ %s, %%%s ], [ %s, %%%s ]".formatted(!and, origin, b, rhsBlock);
        return gen.intGen.asInt(gen.emitTemporary(phi));
    }
    // 赋值目标必须从变量出发，不能把物化后的临时对象当成左值。
    Var lvalue(Splc.ExpressionContext e) {
        return address(e, false);
    }
    // 读取和数组传参可使用临时聚合对象的地址；普通变量仍使用原地址。
    Var address(Splc.ExpressionContext e, boolean allowTemporary) {
        if (e instanceof Splc.IdentifierExprContext x) {
            Var v = gen.lookup(x.Identifier().getText());
            if (v == null) fail("unknown variable " + x.Identifier().getText());
            return v;
        }
        if (e instanceof Splc.ParenExprContext x) return address(x.expression(), allowTemporary);
        if (e instanceof Splc.IndexExprContext x) {
            if (gen.promotedElement != null && gen.promotedElement.equals(x.getText())) return gen.lookup(gen.promotedElement);
            Var base = address(x.expression(0), allowTemporary);
            if (!(base.type() instanceof ArrayTy)) fail("indexing non-array");
            ArrayTy a = (ArrayTy) base.type();
            if (gen.parts.containsKey(base.ptr()))
                return gen.parts.get(base.ptr()).get(Integer.parseInt(unparen(x.expression(1)).getText()));
            Val i = value(x.expression(1));
            gen.require(gen.INT, i.type());
            // 非负递增批次共用首个元素（或矩阵行）的地址，其余地址只需常量偏移。
            boolean relative = gen.batch != null && gen.batch.offset() > 0 && gen.batch.current().equals(i.value());
            String index = relative ? gen.batch.first() : i.value();
            String p = gen.pure("getelementptr inbounds %s, ptr %s, i32 0, i32 %s".formatted(a.ir(), base.ptr(), index));
            if (relative) p = gen.pure("getelementptr " + a.element().ir() + ", ptr " + p + ", i64 " + gen.batch.offset());
            return new Var(a.element(), p);
        }
        if (e instanceof Splc.FieldExprContext x) {
            Var base = address(x.expression(), allowTemporary);
            if (!(base.type() instanceof StructTy)) fail("field access on non-struct");
            StructTy s = (StructTy) base.type();
            int i = s.field(x.Identifier().getText());
            if (gen.parts.containsKey(base.ptr())) return gen.parts.get(base.ptr()).get(i);
            String p = gen.pure("getelementptr inbounds %s, ptr %s, i32 0, i32 %d".formatted(s.ir(), base.ptr(), i));
            return new Var(s.fields.get(i), p);
        }
        // 读取成员或数组传参时，若基表达式是函数调用/赋值产生的临时结构体，先物化到临时栈槽再取址。
        if (allowTemporary && (e instanceof Splc.CallExprContext
                || e instanceof Splc.AssignmentExprContext)) {
            Val aggregate = value(e);
            if (!(aggregate.type() instanceof StructTy)) fail("expected struct temporary");
            String p = gen.allocate(aggregate.type());
            gen.line("store " + aggregate.type().ir() + " " + aggregate.value() + ", ptr " + p);
            return new Var(aggregate.type(), p);
        }
        fail("expression is not assignable");
        return null;
    }

    String truth(Val v) {
        gen.require(gen.INT, v.type());
        if (gen.intGen.constant(v.value())) return v.value().equals("0") ? "false" : "true";
        String flag = gen.predicates.get(v.value());
        return flag != null ? flag : gen.pure("icmp ne i32 " + v.value() + ", 0");
    }
}
