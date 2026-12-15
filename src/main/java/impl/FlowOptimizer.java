package impl;

import java.util.*;
import java.util.regex.Pattern;

/** 函数级优化。输入仅为 IRGenerator 的单行 SSA 指令，不解析任意外部 LLVM IR。 */
final class FlowOptimizer {
    private static final Pattern TEMP = Pattern.compile("%t[0-9]+");
    private static final Pattern EDGE = Pattern.compile("label %([a-zA-Z0-9_.]+)");
    private static final Pattern COMMUTE = Pattern.compile(
            "((?:add|mul|and|or|xor|icmp eq|icmp ne) i(?:1|32|64) )([%a-z0-9-]+), ([%a-z0-9-]+)");
    private static final Pattern PHI = Pattern.compile("\\[ ([^,]+), %([a-zA-Z0-9_.]+) ]");
    private static final Pattern CONST = Pattern.compile("(icmp [a-z]+|add|mul|sub) i32 (-?\\d+), (-?\\d+)");

    private static final class Block {
        final String name;
        final List<String> lines = new ArrayList<>();
        final List<Block> pred = new ArrayList<>(), succ = new ArrayList<>(), children = new ArrayList<>();
        Block idom;
        int order = -1, begin, end;

        Block(String name) { this.name = name; }
        String terminator() { return lines.get(lines.size() - 1); }
        boolean dominates(Block other) { return begin <= other.begin && other.begin < end; }
    }

    private final Map<String, Block> blocks = new LinkedHashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final List<Block> ordered = new ArrayList<>();

    private final Map<String, String> bases = new HashMap<>();
    private final Set<String> pureFunctions;

    private FlowOptimizer(Set<String> pureFunctions) {
        this.pureFunctions = pureFunctions;
    }

    static void optimize(StringBuilder body, int start, Set<String> pureFunctions) {
        FlowOptimizer cfg = new FlowOptimizer(pureFunctions);
        Block b = new Block("entry");
        cfg.blocks.put(b.name, b);
        for (String line : body.substring(start).split("\n")) {
            if (line.endsWith(":")) {
                b = new Block(line.substring(0, line.length() - 1));
                cfg.blocks.put(b.name, b);
            } else b.lines.add(line.stripLeading());
        }
        // 每轮先确定可达边，再沿支配树消除冗余。新折叠的分支在下一轮清除。
        for (int round = 0; round < 4; round++) {
            cfg.analyze();
            if (!cfg.numberValues(round < 3)) break;
        }
        boolean moved = cfg.hoist();
        // 外提可能拆边，先更新支配树和前驱，再消除新产生的重复计算/读取。
        cfg.analyze();
        if (moved) cfg.numberValues(false);
        cfg.bypassEmpty();
        body.setLength(start);
        for (Block block : cfg.blocks.values()) {
            if (block.order < 0) continue;
            if (!block.name.equals("entry")) body.append(block.name).append(":\n");
            for (String line : block.lines) body.append("  ").append(line).append('\n');
        }
    }

    private static Block intersect(Block a, Block b) {
        while (a != b) {
            while (a.order > b.order) a = a.idom;
            while (b.order > a.order) b = b.idom;
        }
        return a;
    }

    // 逆后序求直接支配者。显式栈避免大函数在 Java 小栈环境下递归溢出。
    private void analyze() {
        ordered.clear();
        for (Block b : blocks.values()) {
            b.pred.clear();
            b.succ.clear();
            b.children.clear();
            b.begin = b.order = -1;
            b.idom = null;
            var edges = EDGE.matcher(b.terminator());
            while (edges.find()) b.succ.add(blocks.get(edges.group(1)));
        }
        Block entry = blocks.get("entry");
        Deque<Block> stack = new ArrayDeque<>();
        stack.push(entry);
        while (!stack.isEmpty()) {
            Block b = stack.peek();
            if (b.order == -1) {
                b.order = -2;
                for (Block next : b.succ) {
                    next.pred.add(b);
                    if (next.order == -1) stack.push(next);
                }
            } else {
                stack.pop();
                if (b.order == -2) {
                    b.order = -3;
                    ordered.add(b);
                }
            }
        }
        Collections.reverse(ordered);
        for (int i = 0; i < ordered.size(); i++) ordered.get(i).order = i;
        entry.idom = entry;
        boolean changed;
        do {
            changed = false;
            for (Block b : ordered) {
                if (b == entry) continue;
                Block parent = null;
                for (Block p : b.pred)
                    if (p.idom != null) parent = parent == null ? p : intersect(parent, p);
                if (parent != b.idom) {
                    b.idom = parent;
                    changed = true;
                }
            }
        } while (changed);
        for (Block b : ordered) if (b != entry) b.idom.children.add(b);
        int clock = 0;
        stack.push(entry);
        while (!stack.isEmpty()) {
            Block b = stack.peek();
            if (b.begin < 0) {
                b.begin = clock++;
                for (Block child : b.children) stack.push(child);
            } else {
                b.end = clock;
                stack.pop();
            }
        }
    }

    private String rewrite(String text) {
        if (aliases.isEmpty()) return text;
        var m = TEMP.matcher(text);
        StringBuilder result = new StringBuilder();
        while (m.find()) {
            String value = m.group();
            while (aliases.containsKey(value)) value = aliases.get(value);
            m.appendReplacement(result, value);
        }
        return m.appendTail(result).toString();
    }

    private static String fold(String rhs) {
        if (rhs.equals("zext i1 true to i32")) return "1";
        if (rhs.equals("zext i1 false to i32")) return "0";
        var m = CONST.matcher(rhs);
        if (!m.matches()) return null;
        int x = (int) Long.parseLong(m.group(2)), y = (int) Long.parseLong(m.group(3));
        return switch (m.group(1)) {
            case "add" -> Integer.toString(x + y);
            case "sub" -> Integer.toString(x - y);
            case "mul" -> Integer.toString(x * y);
            case "icmp sgt" -> Boolean.toString(x > y);
            case "icmp sge" -> Boolean.toString(x >= y);
            case "icmp slt" -> Boolean.toString(x < y);
            case "icmp sle" -> Boolean.toString(x <= y);
            case "icmp eq" -> Boolean.toString(x == y);
            case "icmp ne" -> Boolean.toString(x != y);
            default -> null;
        };
    }

    private static String key(String rhs) {
        var op = COMMUTE.matcher(rhs);
        if (op.matches() && op.group(2).compareTo(op.group(3)) > 0)
            return op.group(1) + op.group(3) + ", " + op.group(2);
        return rhs;
    }

    private static boolean pure(String rhs) {
        return !rhs.startsWith("load ") && !rhs.startsWith("call ")
                && !rhs.startsWith("alloca ") && !rhs.startsWith("phi ");
    }

    private static String callee(String rhs) {
        int at = rhs.indexOf('@');
        return rhs.substring(at + 1, rhs.indexOf('(', at));
    }

    // 本生成器只从全局、形参、alloca 或其 GEP 派生指针。数组形参可能与全局和其他形参重叠。
    private static String pointer(String line) {
        int start = line.indexOf(", ptr ") + 6;
        int end = line.indexOf(',', start);
        return line.substring(start, end < 0 ? line.length() : end);
    }

    private String base(String ptr) {
        return bases.getOrDefault(ptr, ptr);
    }

    private static boolean overlaps(String a, String b) {
        if (a.equals(b)) return true;
        if (a.startsWith("%t") || b.startsWith("%t")) return false;
        return a.startsWith("%arg") || b.startsWith("%arg");
    }

    private boolean clobbers(String rhs) {
        if (!rhs.startsWith("call ")) return false;
        String name = callee(rhs);
        return !pureFunctions.contains(name) && !name.equals("read") && !name.equals("write")
                && !name.startsWith("llvm.") && !name.equals("__spl_pow") && !name.equals(".spl.affine");
    }

    private record Binding(Block owner, String value) {}

    private boolean numberValues(boolean cutEdges) {
        aliases.clear();
        boolean changed = false;
        Map<String, Binding> table = new HashMap<>();
        bases.clear();
        Map<Block, Map<String, String>> outgoing = new HashMap<>();
        List<Block> preorder = new ArrayList<>(ordered);
        preorder.sort(Comparator.comparingInt(b -> b.begin));
        for (Block b : preorder) {
            // 只有唯一前驱时才继承内存状态。汇合点和循环入口均重新开始。
            Map<String, String> memory = new HashMap<>();
            if (b.pred.size() == 1) memory.putAll(outgoing.getOrDefault(b.pred.get(0), Map.of()));
            outgoing.put(b, memory);
            var iter = b.lines.listIterator();
            while (iter.hasNext()) {
                String line = iter.next();
                if (line.startsWith("store ")) {
                    String store = rewrite(line);
                    String ptr = pointer(store), root = base(ptr);
                    memory.keySet().removeIf(p -> overlaps(root, base(p)));
                    if (store.startsWith("store i32 ")) memory.put(ptr, store.substring(10, store.indexOf(',')));
                }
                if (!line.startsWith("%t")) continue;
                int eq = line.indexOf(" = ");
                String id = line.substring(0, eq), rhs = rewrite(line.substring(eq + 3));
                if (rhs.startsWith("getelementptr ")) bases.put(id, base(pointer(rhs)));
                if (clobbers(rhs)) memory.clear();
                String replacement = null;
                if (rhs.startsWith("load i32, ptr ")) {
                    replacement = memory.putIfAbsent(pointer(rhs), id);
                } else if (rhs.startsWith("phi ")) {
                    var incoming = PHI.matcher(rhs);
                    List<String> kept = new ArrayList<>();
                    Set<String> values = new HashSet<>();
                    while (incoming.find()) {
                        if (!b.pred.contains(blocks.get(incoming.group(2)))) continue;
                        kept.add(incoming.group());
                        if (!id.equals(incoming.group(1))) values.add(incoming.group(1));
                    }
                    if (!kept.isEmpty()) rhs = rhs.substring(0, rhs.indexOf('[')) + String.join(", ", kept);
                    if (values.size() == 1) replacement = values.iterator().next();
                } else if (pure(rhs) || (rhs.startsWith("call ") && pureFunctions.contains(callee(rhs)))) {
                    replacement = fold(rhs);
                    if (replacement == null) {
                        // 支配树前序保证子树连续。遇到兄弟子树时，旧绑定已不可能再使用。
                        String key = key(rhs);
                        Binding old = table.get(key);
                        if (old != null && old.owner.dominates(b)) replacement = old.value;
                        else table.put(key, new Binding(b, id));
                    }
                }
                if (replacement != null) {
                    aliases.put(id, replacement);
                    iter.remove();
                } else iter.set(id + " = " + rhs);
            }
        }
        // 先收集完所有替换，再改写后向边上的引用。切边后下一轮必须重建 phi。
        for (Block b : ordered) {
            b.lines.replaceAll(this::rewrite);
            String term = b.terminator();
            if (cutEdges && (term.startsWith("br i1 true,") || term.startsWith("br i1 false,"))) {
                Block target = b.succ.get(term.startsWith("br i1 true,") ? 0 : 1);
                b.lines.set(b.lines.size() - 1, "br label %" + target.name);
                changed = true;
            }
        }
        return changed || !aliases.isEmpty();
    }

    // 支配回边的终点是自然循环头。零次执行时不能提前读取数组或做除法。
    private boolean hoist() {
        boolean changed = false;
        Map<Block, Block> split = new HashMap<>();
        for (Block h : ordered) {
            List<Block> back = h.pred.stream().filter(h::dominates).toList();
            if (back.isEmpty() || h.pred.size() != back.size() + 1) continue;
            Block pre = h.pred.stream().filter(p -> !h.dominates(p)).findFirst().orElseThrow();
            Set<Block> loop = new HashSet<>();
            loop.add(h);
            Deque<Block> stack = new ArrayDeque<>(back);
            while (!stack.isEmpty()) {
                Block b = stack.pop();
                if (loop.add(b)) stack.addAll(b.pred);
            }
            Set<String> writes = new HashSet<>(), inside = new HashSet<>();
            boolean unknownWrite = false;
            List<Block> mustDominate = new ArrayList<>(back);
            for (Block b : loop) {
                if (b.succ.stream().anyMatch(next -> !loop.contains(next))) mustDominate.add(b);
                for (String line : b.lines) {
                    if (line.startsWith("store ")) writes.add(base(pointer(line)));
                    if (!line.startsWith("%t")) continue;
                    inside.add(line.substring(0, line.indexOf(' ')));
                    if (line.contains(" = call ")) {
                        mustDominate.add(b);
                        if (clobbers(line.substring(line.indexOf(" = ") + 3))) unknownWrite = true;
                    }
                }
            }
            // 逆后序中定义先于使用。无异常计算可以投机执行，读内存、除法与调用必须保证执行。
            List<String> moved = new ArrayList<>();
            for (Block b : loop.stream().sorted(Comparator.comparingInt(x -> x.order)).toList()) {
                boolean required = mustDominate.stream().allMatch(b::dominates);
                var it = b.lines.iterator();
                while (it.hasNext()) {
                    String line = it.next();
                    if (!line.startsWith("%t")) continue;
                    int eq = line.indexOf(" = ");
                    String rhs = line.substring(eq + 3);
                    if (rhs.startsWith("call ")) {
                        boolean safe = required && pureFunctions.contains(callee(rhs));
                        required = false;
                        if (!safe) continue;
                    } else if (rhs.startsWith("load ")) {
                        if (!required || unknownWrite) continue;
                        String root = base(pointer(rhs));
                        if (writes.stream().anyMatch(w -> overlaps(root, w))) continue;
                    } else if (!pure(rhs) || (!required && (rhs.startsWith("sdiv ") || rhs.startsWith("srem "))))
                        continue;
                    var uses = TEMP.matcher(rhs);
                    boolean invariant = true;
                    while (uses.find()) if (inside.contains(uses.group())) {
                        invariant = false;
                        break;
                    }
                    if (!invariant) continue;
                    moved.add(line);
                    inside.remove(line.substring(0, eq));
                    it.remove();
                }
            }
            if (moved.isEmpty()) continue;
            changed = true;
            if (pre.succ.size() == 1) {
                pre.lines.addAll(pre.lines.size() - 1, moved);
            } else {
                // 入口还有跳过本循环的边，必须拆边，不能在未进入循环时提前访问内存或做除法。
                Block guard = new Block("pre." + h.name);
                guard.lines.addAll(moved);
                guard.lines.add("br label %" + h.name);
                String target = "label %" + h.name;
                String term = pre.terminator().replace(target + ",", "label %" + guard.name + ",");
                if (term.endsWith(target)) term = term.substring(0, term.length() - target.length()) + "label %" + guard.name;
                pre.lines.set(pre.lines.size() - 1, term);
                h.lines.replaceAll(line -> line.contains(" = phi ")
                        ? line.replace(", %" + pre.name + " ]", ", %" + guard.name + " ]") : line);
                split.put(h, guard);
            }
        }
        if (!split.isEmpty()) {
            List<Block> original = new ArrayList<>(blocks.values());
            blocks.clear();
            for (Block b : original) {
                Block guard = split.get(b);
                if (guard != null) {
                    guard.order = 0;
                    blocks.put(guard.name, guard);
                }
                blocks.put(b.name, b);
            }
        }
        return changed;
    }

    // 仅旁路单前驱空块。若前驱已直达目标，两条边的 phi 值可能不同，保留原块。
    private void bypassEmpty() {
        for (Block b : ordered) {
            if (b.lines.size() != 1 || b.pred.size() != 1 || b.succ.size() != 1) continue;
            Block p = b.pred.get(0), next = b.succ.get(0);
            if (p == b || p == next || p.succ.contains(next)) continue;
            String term = EDGE.matcher(p.terminator()).replaceAll(m -> "label %"
                    + (m.group(1).equals(b.name) ? next.name : m.group(1)));
            p.lines.set(p.lines.size() - 1, term);
            next.lines.replaceAll(line -> line.contains(" = phi ")
                    ? line.replace(", %" + b.name + " ]", ", %" + p.name + " ]") : line);
            p.succ.set(p.succ.indexOf(b), next);
            next.pred.set(next.pred.indexOf(b), p);
            blocks.remove(b.name);
        }
    }
}
