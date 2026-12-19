package impl;

import static impl.IRGenerator.*;

import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 语句入口为 statement。处理作用域、局部变量和 if 分支的值合并。 */
final class StatementEmitter {
    private final IRGenerator gen;

    StatementEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    // 函数体最外层与形参共享作用域。进入嵌套块时才压入新作用域。
    void block(Splc.BlockContext c, boolean nested) {
        if (nested) gen.scopes.push(new HashMap<>());
        for (var s : c.statement()) {
            if (gen.terminated) break;
            statement(s);
        }
        if (nested) popScope();
    }

    void popScope() {
        for (Var v : gen.scopes.pop().values()) release(v);
    }

    private void release(Var v) {
        gen.locals.remove(v.ptr());
        var fields = gen.parts.remove(v.ptr());
        if (fields != null) fields.forEach(this::release);
    }
    // 只有全部使用都是直接常量下标时才能拆分数组。传址、动态下标、同名遮蔽都保守处理。
    void checkArrayUses(ParseTree node) {
        if (node instanceof Splc.IdentifierExprContext id) {
            int index = Integer.MAX_VALUE;
            if (id.getParent() instanceof Splc.IndexExprContext item && item.expression(0) == id
                    && gen.exprGen.unparen(item.expression(1)) instanceof Splc.NumberExprContext n) {
                int value = Integer.parseUnsignedInt(n.getText());
                if (value >= 0) index = value;
            }
            gen.maxIndex.merge(id.getText(), index, Math::max);
        }
        for (int j = 0; j < node.getChildCount(); j++) checkArrayUses(node.getChild(j));
    }
    // 仅拆分由整数构成的小结构体。含数组的对象可能传址，保留连续的内存布局。
    int scalarSize(Ty type) {
        if (type == gen.INT) return 1;
        if (!(type instanceof StructTy s)) return 17;
        int size = 0;
        for (Ty field : s.fields) {
            size += scalarSize(field);
            if (size > 16) break;
        }
        return Math.max(1, size);
    }

    Var split(Ty type) {
        Var v = new Var(type, gen.tmp());
        if (type == gen.INT) gen.locals.put(v.ptr(), "0");
        else gen.parts.put(v.ptr(), ((StructTy) type).fields.stream().map(this::split).toList());
        return v;
    }

    void scalar(String name, String initial) {
        String id = gen.tmp();
        gen.define(name, new Var(gen.INT, id));
        gen.locals.put(id, initial);
    }

    private void statement(Splc.StatementContext s) {
        if (s.block() != null) block(s.block(), true);
        else if (s.localVarDef() != null) local(s.localVarDef());
        else if (s.ifStatement() != null) ifStmt(s.ifStatement());
        else if (s.whileStatement() != null) gen.loopGen.whileStmt(s.whileStatement());
        else if (s.returnStatement() != null) gen.fnGen.emitReturn(s.returnStatement().expression());
        else if (s.expressionStatement() != null) gen.exprGen.value(s.expressionStatement().expression());
    }

    private void local(Splc.LocalVarDefContext def) {
        var d = def.variableDecl();
        String name = d.Identifier().getText();
        Ty type = gen.typeOf(d);
        if (type == gen.INT) scalar(name, "0");
        else if (type instanceof ArrayTy a && a.element() == gen.INT && a.count() > 0 && a.count() <= 16
                && def.expression() == null && gen.maxIndex.getOrDefault(name, -1) < a.count()) {
            Var array = new Var(type, gen.tmp());
            List<Var> items = new ArrayList<>();
            for (int j = 0; j < a.count(); j++) items.add(split(gen.INT));
            gen.parts.put(array.ptr(), items);
            gen.define(name, array);
            return;
        } else gen.define(name, scalarSize(type) <= 16 ? split(type) : new Var(type, gen.allocate(type)));
        Var dst = gen.lookup(name);
        if (def.expression() != null) store(dst, gen.exprGen.value(def.expression()));
        else if (type != gen.INT) store(dst, new Val(type, "zeroinitializer"));
    }

    void store(Var dst, Val v) {
        gen.require(dst.type(), v.type());
        if (gen.locals.containsKey(dst.ptr())) gen.locals.put(dst.ptr(), v.value());
        else if (gen.parts.containsKey(dst.ptr())) {
            var fields = gen.parts.get(dst.ptr());
            for (int j = 0; j < fields.size(); j++) {
                Var field = fields.get(j);
                String item = v.value().equals("zeroinitializer") ? (field.type() == gen.INT ? "0" : "zeroinitializer")
                        : gen.pure("extractvalue " + v.type().ir() + " " + v.value() + ", " + j);
                store(field, new Val(field.type(), item));
            }
        } else {
            gen.line("store " + dst.type().ir() + " " + v.value() + ", ptr " + dst.ptr());
            if (dst.type() == gen.INT) gen.memory.put(dst.ptr(), v.value());
        }
    }
    // 只合并真正到达汇合点的路径，未改变的值直接复用。
    void merge(Map<String, String> other, String from, String here) {
        gen.locals.replaceAll((id, b) -> {
            String a = other.get(id);
            if (a.equals(b)) return b;
            return gen.intGen.mergedInt(a, b, "phi i32 [ " + a + ", %" + from + " ], [ " + b + ", %" + here + " ]");
        });
    }
    // select 会同时求出两个候选值，仅对无副作用、不会触发异常的局部整数表达式使用。
    boolean safeCandidate(Splc.ExpressionContext e) {
        if (e instanceof Splc.NumberExprContext) return true;
        if (e instanceof Splc.IdentifierExprContext id) {
            Var v = gen.lookup(id.getText());
            return v != null && gen.locals.containsKey(v.ptr());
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
        if (!(gen.exprGen.unparen(condition) instanceof Splc.RelationalExprContext test)
                || !(test.expression(0) instanceof Splc.IdentifierExprContext id) || !safeCandidate(id)) return;
        Integer limit = gen.reductionGen.literal(test.expression(1));
        if (limit == null) return;
        String slot = gen.lookup(id.getText()).ptr(), value = gen.locals.get(slot);
        if (gen.intGen.constant(value)) return;
        Range old = gen.intGen.range(value);
        boolean less = test.op.getType() == SplLexer.LT || test.op.getType() == SplLexer.LE;
        // 把关系转成 < cut 或 >= cut。使用 long 存储 INT_MAX + 1。
        long cut = (long) limit + (test.op.getType() == SplLexer.LE || test.op.getType() == SplLexer.GT ? 1 : 0);
        Range next = less == yes ? new Range(old.lo(), Math.min(old.hi(), cut - 1))
                : new Range(Math.max(old.lo(), cut), old.hi());
        if (next.lo() > next.hi() || next.equals(old)) return;
        String local = gen.emitTemporary("phi i32 [ " + value + ", %" + from + " ]");
        gen.ranges.put(local, next);
        gen.locals.put(slot, local);
    }

    private void ifStmt(Splc.IfStatementContext c) {
        String cond = gen.exprGen.truth(gen.exprGen.value(c.expression()));
        if (gen.intGen.constant(cond)) {
            if (cond.equals("true")) block(c.block(0), true);
            else if (c.ELSE() != null) block(c.block(1), true);
            return;
        }
        if (canSelect(c)) {
            var yesAssign = assignment(c.block(0));
            String id = gen.lookup(yesAssign.expression(0).getText()).ptr();
            String yesValue = gen.exprGen.value(yesAssign.expression(1)).value();
            String noValue = c.ELSE() == null ? gen.locals.get(id) : gen.exprGen.value(assignment(c.block(1)).expression(1)).value();
            String selected = gen.pure("select i1 " + cond + ", i32 " + yesValue + ", i32 " + noValue);
            gen.ranges.put(selected, gen.intGen.range(yesValue).union(gen.intGen.range(noValue)));
            gen.locals.put(id, selected);
            return;
        }
        String yes = gen.lab("if.then"), no = gen.lab("if.else"), end = gen.lab("if.end");
        String origin = gen.currentLabel;
        var before = new LinkedHashMap<>(gen.locals);
        gen.line("br i1 " + cond + ", label %" + yes + ", label %" + (c.ELSE() == null ? end : no));
        gen.mark(yes);
        refineEdge(c.expression(), true, origin);
        block(c.block(0), true);
        String left = gen.jumpIfOpen(end);
        var afterYes = gen.locals;
        gen.locals = before;
        String right = origin;
        if (c.ELSE() != null) {
            gen.mark(no);
            refineEdge(c.expression(), false, origin);
            block(c.block(1), true);
            right = gen.jumpIfOpen(end);
        }
        if (left == null && right == null) return;
        gen.mark(end);
        if (right == null) gen.locals = afterYes;
        else if (left != null) merge(afterYes, left, right);
    }
}
