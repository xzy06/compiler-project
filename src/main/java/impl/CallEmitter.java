package impl;

import static impl.IRGenerator.*;

import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 收集可内联函数，生成内联表达式或普通调用，并处理调用后的状态。 */
final class CallEmitter {
    record InlineStep(String name, Splc.ExpressionContext expression, boolean declaration) {}
    record Guard(Splc.ExpressionContext test, Splc.ExpressionContext result) {}
    record Inline(List<String> params, List<InlineStep> defs, List<Guard> guards,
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

    private final IRGenerator gen;

    CallEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    // 只引用已检查过的更早函数，按展开后的总成本限制代码增长，不展开递归环。
    void registerInline(String name, Splc.FunctionDefContext f) {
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
                if (gen.typeOf(d.variableDecl()) != gen.INT || d.expression() == null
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
            gen.inlineable.put(name, new Inline(params, defs, guards, last.returnStatement().expression(), -1, null, null, null, cost));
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
            if (defs.stream().noneMatch(d -> d.name().equals(arg))) selector = params.indexOf(arg);
            literal = cond.expression(1).getText();
        }
        gen.inlineable.put(name, new Inline(params, defs, guards, branch.block(0).statement(0).returnStatement().expression(),
                selector, literal, alternative.expression(), branch.expression(), cost));
    }

    private boolean safeTest(Splc.ExpressionContext e) {
        if (e instanceof Splc.RelationalExprContext || e instanceof Splc.EqualityExprContext)
            return e.getRuleContexts(Splc.ExpressionContext.class).stream().allMatch(gen.stmtGen::safeCandidate);
        return gen.stmtGen.safeCandidate(e);
    }

    private Val inlineBranch(Inline f, int pos, boolean eager) {
        boolean last = pos == f.guards().size();
        var test = last ? f.condition() : f.guards().get(pos).test();
        var result = last ? f.result() : f.guards().get(pos).result();
        String cond = gen.exprGen.truth(gen.exprGen.value(test));
        if (cond.equals("true")) return gen.exprGen.value(result);
        if (cond.equals("false")) return last ? gen.exprGen.value(f.alternative()) : inlineBranch(f, pos + 1, eager);
        if (eager) {
            String a = gen.exprGen.value(result).value();
            String b = (last ? gen.exprGen.value(f.alternative()) : inlineBranch(f, pos + 1, true)).value();
            return new Val(gen.INT, gen.pure("select i1 " + cond + ", i32 " + a + ", i32 " + b));
        }
        // 除法、数组读取等不能提前执行。真实出口可能来自下一层的汇合块。
        String yes = gen.lab("inline.yes"), no = gen.lab("inline.no"), end = gen.lab("inline.end");
        gen.line("br i1 " + cond + ", label %" + yes + ", label %" + no);
        gen.mark(yes);
        String a = gen.exprGen.value(result).value(), left = gen.jumpIfOpen(end);
        gen.mark(no);
        String b = (last ? gen.exprGen.value(f.alternative()) : inlineBranch(f, pos + 1, false)).value();
        String right = gen.jumpIfOpen(end);
        gen.mark(end);
        return new Val(gen.INT, gen.emitTemporary("phi i32 [ " + a + ", %" + left + " ], [ " + b + ", %" + right + " ]"));
    }

    private Val inlineBranch(Inline f) {
        boolean eager = gen.stmtGen.safeCandidate(f.result()) && gen.stmtGen.safeCandidate(f.alternative())
                && (f.guards().isEmpty() ? f.result() instanceof Splc.IdentifierExprContext
                        || f.alternative() instanceof Splc.IdentifierExprContext
                        : safeTest(f.condition()) && f.guards().stream().allMatch(g -> safeTest(g.test()) && gen.stmtGen.safeCandidate(g.result())));
        return inlineBranch(f, 0, eager);
    }

    private int inlineCost(ParseTree node) {
        if (node instanceof Splc.AssignmentExprContext
                && !(node.getParent() instanceof Splc.ExpressionStatementContext)) return 81;
        int cost = node.getChildCount() == 0 ? 1 : 0;
        if (node instanceof Splc.CallExprContext call) {
            Inline callee = gen.inlineable.get(call.Identifier().getText());
            if (callee == null) return 81;
            cost = callee.cost();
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

    List<Splc.ExpressionContext> arguments(Splc.CallExprContext x) {
        return x.argumentList() == null ? List.of() : x.argumentList().expression();
    }

    Val call(Splc.CallExprContext x) {
        String n = x.Identifier().getText();
        Fun f = gen.functions.get(n);
        if (f == null) fail("unknown function " + n);
        var as = arguments(x);
        if (as.size() != f.parameters().size()) fail("wrong argument count for " + n);
        Inline leaf = gen.inlineable.get(n);
        if (leaf != null) {
            var resultExpr = leaf.choose(as);
            // 所有实参按原顺序且仅计算一次，随后在独立词法作用域中生成新的 SSA 定义。
            List<String> args = new ArrayList<>();
            for (int i = 0; i < as.size(); i++)
                args.add(f.parameters().get(i) instanceof ArrayTy ? gen.exprGen.address(as.get(i), true).ptr() : gen.exprGen.value(as.get(i)).value());
            gen.scopes.push(new HashMap<>());
            for (int i = 0; i < args.size(); i++) {
                Ty t = f.parameters().get(i);
                if (t == gen.INT) gen.stmtGen.scalar(leaf.params().get(i), args.get(i));
                else gen.define(leaf.params().get(i), new Var(t, args.get(i)));
            }
            for (var def : leaf.defs()) {
                Val v = gen.exprGen.value(def.expression());
                if (def.declaration()) gen.stmtGen.scalar(def.name(), v.value());
                else gen.stmtGen.store(gen.lookup(def.name()), v);
            }
            Val result = resultExpr == null ? inlineBranch(leaf) : gen.exprGen.value(resultExpr);
            gen.stmtGen.popScope();
            return result;
        }
        String callee = f.llvmName();
        var param = gen.divisors.get(n);
        List<String> actuals = new ArrayList<>();
        for (int i = 0; i < as.size(); i++) {
            Ty expected = f.parameters().get(i);
            if (expected instanceof ArrayTy) {
                Var v = gen.exprGen.address(as.get(i), true);
                gen.require(expected, v.type());
                actuals.add("ptr " + v.ptr());
            } else {
                Val v = gen.exprGen.value(as.get(i));
                gen.require(expected, v.type());
                actuals.add(v.type().ir() + " " + v.value());
                if (param != null && param.index() == i && gen.intGen.constant(v.value()) && !v.value().equals("0")) {
                    if (gen.specialized.size() < 6) gen.specialized.putIfAbsent(n, v.value());
                    if (v.value().equals(gen.specialized.get(n))) callee += ".const";
                }
            }
        }
        String call = "call %s %s(%s)".formatted(f.result().ir(), callee, String.join(", ", actuals));
        return new Val(f.result(), gen.emitTemporary(call));
    }
}
