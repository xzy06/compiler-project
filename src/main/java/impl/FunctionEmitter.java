package impl;

import static impl.IRGenerator.*;

import generated.Splc;
import generated.SplLexer;
import java.util.*;
import org.antlr.v4.runtime.tree.ParseTree;

/** 函数定义、参数绑定、全局副作用分析、尾递归与返回值处理。 */
final class FunctionEmitter {
    private final IRGenerator gen;

    FunctionEmitter(IRGenerator gen) {
        this.gen = gen;
    }

    // 只缓存分支递归。排除全局访问、聚合对象、其他调用和 I/O。
    private int selfCalls(ParseTree node, String name) {
        if (node instanceof Splc.IdentifierExprContext id && gen.globals.containsKey(id.getText())) return -1;
        if (node instanceof Splc.LocalVarDefContext local && gen.typeOf(local.variableDecl()) != gen.INT) return -1;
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
    Recurrence recurrence(ParseTree node, String name) {
        if (node instanceof Splc.ReturnStatementContext r) {
            var e = gen.exprGen.unparen(r.expression());
            String op;
            if (e instanceof Splc.AdditiveExprContext a && a.op.getType() == SplLexer.PLUS) op = "add";
            else if (e instanceof Splc.MultiplicativeExprContext m && m.op.getType() == SplLexer.MUL) op = "mul";
            else return null;
            var args = e.getRuleContexts(Splc.ExpressionContext.class);
            for (int j = 0; j < 2; j++)
                if (gen.exprGen.unparen(args.get(j)) instanceof Splc.CallExprContext call && name.equals(call.Identifier().getText()))
                    return new Recurrence(r.expression(), call, args.get(1 - j), op, j == 0);
        }
        for (int j = 0; j < node.getChildCount(); j++) {
            Recurrence found = recurrence(node.getChild(j), name);
            if (found != null) return found;
        }
        return null;
    }

    void function(Splc.FunctionDefContext c, String divisor) {
        String name = c.Identifier().getText();
        Fun fun = gen.functions.get(name);
        gen.returnType = fun.result();
        gen.temporary = gen.label = 0;
        gen.loops.clear();
        gen.scopes.clear();
        gen.scopes.push(new HashMap<>());
        gen.terminated = false;
        gen.locals.clear();
        gen.parts.clear();
        gen.maxIndex.clear();
        gen.stmtGen.checkArrayUses(c.block());
        gen.memory.clear();
        gen.expressions.clear();
        gen.predicates.clear();
        gen.ranges.clear();
        gen.products.clear();
        gen.constantOps.clear();
        gen.sums.clear();
        gen.currentLabel = "entry";
        gen.allocations.setLength(0);
        boolean intOnly = gen.returnType == gen.INT && fun.parameters().stream().allMatch(t -> t == gen.INT);
        int calls = intOnly ? selfCalls(c.block(), name) : -1;
        gen.recurrence = calls == 1 ? recurrence(c.block(), name) : null;
        gen.tailFunction = intOnly && (gen.recurrence != null || hasTailCall(c.block(), name)) ? name : null;
        int arity = fun.parameters().size();
        boolean memo = intOnly && gen.tailFunction == null && arity > 0 && arity <= 3 && gen.memoTables < 8
                && calls >= 2;
        if (memo) {
            gen.memoTables++;
            gen.declarations.append(OptimizationIR.memoized(name, arity));
        }
        gen.body.append(memo || divisor != null ? "define internal " : "define ").append(fun.result().ir()).append(' ')
                .append(fun.llvmName()).append(divisor != null ? ".const(" : memo ? ".impl(" : "(");
        List<Splc.ParameterContext> params =
                c.parameterList() == null ? List.of() : c.parameterList().parameter();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) gen.body.append(", ");
            Ty t = fun.parameters().get(i);
            gen.body.append(gen.parameterIr(t)).append(" %arg").append(i);
        }
        gen.body.append(") {\nentry:\n");
        // 记录 entry 块起始位置，函数体生成完后将所有 alloca 统一插到此处，避免循环内重复分配栈空间。
        int entryStart = gen.body.length();
        for (int i = 0; i < params.size(); i++) {
            String n = params.get(i).variableDecl().Identifier().getText();
            Ty t = fun.parameters().get(i);
            // 数组形参按地址传递直接复用 %arg；int 直接绑定参数值，struct 复制到局部槽位。
            if (t instanceof ArrayTy) gen.define(n, new Var(t, "%arg" + i));
            else if (t == gen.INT) gen.stmtGen.scalar(n, divisor != null && gen.divisors.get(name).index() == i ? divisor : "%arg" + i);
            else if (gen.stmtGen.scalarSize(t) <= 16) {
                Var v = gen.stmtGen.split(t);
                gen.define(n, v);
                gen.stmtGen.store(v, new Val(t, "%arg" + i));
            } else {
                String p = gen.allocate(t);
                gen.line("store " + t.ir() + " %arg" + i + ", ptr " + p);
                gen.define(n, new Var(t, p));
            }
        }
        promoteGlobals(c.block());
        List<String> tailArgs = new ArrayList<>();
        gen.tailEdges.clear();
        int tailHeader = 0;
        if (gen.tailFunction != null) {
            gen.line("br label %recur");
            gen.mark("recur");
            tailHeader = gen.body.length();
            for (var param : params) {
                Var v = gen.lookup(param.variableDecl().Identifier().getText());
                String arg = gen.tmp();
                tailArgs.add(arg);
                gen.locals.put(v.ptr(), arg);
            }
            if (gen.recurrence != null) {
                gen.accumulator = gen.tmp();
                tailArgs.add(gen.accumulator);
            }
        }
        gen.stmtGen.block(c.block(), false);
        if (gen.tailFunction != null) {
            StringBuilder prefix = new StringBuilder();
            for (int j = 0; j < tailArgs.size(); j++) {
                String seed = j < arity ? "%arg" + j : (gen.recurrence.op().equals("add") ? "0" : "1");
                prefix.append("  ").append(tailArgs.get(j)).append(" = phi i32 [ ")
                        .append(seed).append(", %entry ]");
                for (var edge : gen.tailEdges) prefix.append(", ").append(edge.get(j));
                prefix.append('\n');
            }
            gen.body.insert(tailHeader, prefix);
        }
        // 若函数控制流未在所有路径显式 return，补一条默认 ret 保证每个基本块都有终结指令。
        if (!gen.terminated) finishReturn("zeroinitializer");
        gen.body.insert(entryStart, gen.allocations);
        FlowOptimizer.optimize(gen.body, entryStart, gen.pureFunctions);
        removeUnused(entryStart);
        gen.body.append("}\n\n");
        gen.scopes.clear();
    }

    // 从终结指令、写内存和调用出发逆向标记，保留跨块 phi 依赖。
    private void removeUnused(int start) {
        String[] lines = gen.body.substring(start).split("\n");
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
        gen.body.setLength(start);
        for (String line : lines) {
            if (line.startsWith("  %t") && definitions.containsKey(line.substring(2, line.indexOf(" = ")))) continue;
            gen.body.append(line).append('\n');
        }
    }

    boolean hasTailCall(ParseTree node, String name) {
        if (node instanceof Splc.ReturnStatementContext r)
            return r.expression() instanceof Splc.CallExprContext call && name.equals(call.Identifier().getText());
        for (int i = 0; i < node.getChildCount(); i++)
            if (gen.fnGen.hasTailCall(node.getChild(i), name)) return true;
        return false;
    }
    // 调用图上迭代传播引用的全局名。局部同名遮蔽只会使分析更保守。
    private void collectEffects(ParseTree node, Set<String> used, Set<String> calls) {
        if (node instanceof Splc.CallExprContext call) calls.add(call.Identifier().getText());
        if (node instanceof Splc.IdentifierExprContext id && gen.globals.containsKey(id.getText()))
            used.add(id.getText());
        for (int j = 0; j < node.getChildCount(); j++) collectEffects(node.getChild(j), used, calls);
    }
    // 一个短函数至多特化一个循环除数。其他调用仍然进入通用版本。
    private int loopDivisor(ParseTree node, List<Splc.ParameterContext> params, boolean inLoop) {
        if (inLoop && node instanceof Splc.MultiplicativeExprContext m && m.op.getType() != SplLexer.MUL
                && gen.exprGen.unparen(m.expression(1)) instanceof Splc.IdentifierExprContext id) {
            for (int i = 0; i < params.size(); i++)
                if (params.get(i).variableDecl().Identifier().getText().equals(id.getText())) return i;
        }
        for (int j = 0; j < node.getChildCount(); j++) {
            int found = loopDivisor(node.getChild(j), params, inLoop || node instanceof Splc.WhileStatementContext);
            if (found >= 0) return found;
        }
        return -1;
    }

    void summarize(Splc.ProgramContext tree) {
        gen.effects.clear();
        gen.pureFunctions.clear();
        Map<String, Set<String>> calls = new HashMap<>();
        for (var g : tree.globalDef()) {
            var f = g.functionDef();
            if (f == null) continue;
            String name = f.Identifier().getText();
            Set<String> used = new HashSet<>(), callees = new HashSet<>();
            collectEffects(f.block(), used, callees);
            var sig = gen.functions.get(name);
            if (sig.result() != gen.INT || sig.parameters().stream().anyMatch(t -> t != gen.INT)) used.add("*");
            if (callees.isEmpty() && f.parameterList() != null && sig.result() == gen.INT
                    && f.getStop().getTokenIndex() - f.getStart().getTokenIndex() <= 160) {
                int pos = loopDivisor(f.block(), f.parameterList().parameter(), false);
                if (pos >= 0 && sig.parameters().get(pos) == gen.INT) gen.divisors.put(name, new DivisorParam(f, pos));
            }
            calls.put(name, callees);
            gen.effects.put(name, used);
        }
        boolean changed;
        do {
            changed = false;
            for (String name : calls.keySet())
                for (String callee : calls.get(name))
                    changed |= gen.effects.get(name).addAll(gen.effects.getOrDefault(callee, Set.of("*")));
        } while (changed);
        gen.effects.forEach((name, used) -> { if (used.isEmpty()) gen.pureFunctions.add(name); });
    }
    // 只阻止被调函数可能观察到的全局整数提升，其他变量仍然可以进入 SSA。
    private void promoteGlobals(Splc.BlockContext block) {
        gen.writeBack.clear();
        if (gen.globals.isEmpty()) return;
        Set<String> used = new LinkedHashSet<>(), written = new HashSet<>(), calls = new HashSet<>();
        collectEffects(block, used, calls);
        for (String name : calls) used.removeAll(gen.effects.getOrDefault(name, Set.of()));
        gen.loopGen.assignments(block, written);
        for (String name : used) {
            Var g = gen.globals.get(name);
            if (g.type() != gen.INT || gen.lookup(name) != g) continue;
            gen.locals.put(g.ptr(), gen.exprGen.load(g).value());
            if (written.contains(name)) gen.writeBack.add(g.ptr());
        }
    }

    private void finishReturn(String result) {
        if (gen.recurrence != null)
            result = gen.reductionGen.calc(gen.recurrence.op(), gen.accumulator, result.equals("zeroinitializer") ? "0" : result);
        for (String ptr : gen.writeBack) gen.line("store i32 " + gen.locals.get(ptr) + ", ptr " + ptr);
        gen.line("ret " + gen.returnType.ir() + " " + result);
    }

    void emitReturn(Splc.ExpressionContext result) {
        boolean combine = gen.recurrence != null && result == gen.recurrence.result();
        var expr = combine ? gen.recurrence.call() : result;
        if (expr instanceof Splc.CallExprContext call && call.Identifier().getText().equals(gen.tailFunction)) {
            // 实参和本层的项按原顺序求值。短路表达式可能改变回边的前驱标签。
            List<String> args = new ArrayList<>();
            String term = combine && !gen.recurrence.callFirst() ? gen.exprGen.value(gen.recurrence.term()).value() : null;
            for (var arg : gen.callGen.arguments(call)) args.add(gen.exprGen.value(arg).value());
            if (combine) {
                if (gen.recurrence.callFirst()) term = gen.exprGen.value(gen.recurrence.term()).value();
                args.add(gen.reductionGen.calc(gen.recurrence.op(), gen.accumulator, term));
            }
            gen.tailEdges.add(args.stream().map(v -> "[ " + v + ", %" + gen.currentLabel + " ]").toList());
            gen.line("br label %recur");
        } else {
            Val v = gen.exprGen.value(result);
            gen.require(gen.returnType, v.type());
            finishReturn(v.value());
        }
        gen.terminated = true;
    }
}
