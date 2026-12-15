package impl;

import java.util.StringJoiner;

/** 只为命中优化的模块生成内部函数。带点的名字不能与 SPL 标识符冲突。 */
final class OptimizationIR {
    private OptimizationIR() {}

    // 每步 x' = a*x + b*i + c，i' = i + step。把两步合成一步，再按次数的二进制位选用。
    // 不加 nsw/nuw，所有运算与 SPL 的 i32 低位语义一致，次数按无符号数右移。
    static final String AFFINE = """
            define internal i32 @.spl.affine(i32 %count, i32 %init, i32 %start, i32 %mul, i32 %slope, i32 %bias) {
            entry:
              br label %loop
            loop:
              %n = phi i32 [ %count, %entry ], [ %half, %loop ]
              %x = phi i32 [ %init, %entry ], [ %nextX, %loop ]
              %i = phi i32 [ %start, %entry ], [ %nextI, %loop ]
              %a = phi i32 [ %mul, %entry ], [ %aa, %loop ]
              %b = phi i32 [ %slope, %entry ], [ %bb, %loop ]
              %c = phi i32 [ %bias, %entry ], [ %cc, %loop ]
              %step = phi i32 [ 1, %entry ], [ %twice, %loop ]
              %odd = trunc i32 %n to i1
              %ax = mul i32 %a, %x
              %bi = mul i32 %b, %i
              %sum = add i32 %ax, %bi
              %y = add i32 %sum, %c
              %j = add i32 %i, %step
              %nextX = select i1 %odd, i32 %y, i32 %x
              %nextI = select i1 %odd, i32 %j, i32 %i
              %aa = mul i32 %a, %a
              %factor = add i32 %a, 1
              %bb = mul i32 %factor, %b
              %bc = mul i32 %factor, %c
              %shift = mul i32 %b, %step
              %cc = add i32 %bc, %shift
              %twice = add i32 %step, %step
              %half = lshr i32 %n, 1
              %done = icmp eq i32 %half, 0
              br i1 %done, label %exit, label %loop
            exit:
              ret i32 %nextX
            }

            """;

    // 入口已证明初值、下标及逐轮乘加都非负且可用 i32 表示。
    // 组合两段长度 step 的变换，第二段从 i+step 开始，因此常数项额外增加 b*step。
    // 乘积和加法用 i64，每次组合后再取模，最多执行 31 轮。
    static final String MOD_AFFINE = """
            define internal i32 @.spl.mod.affine(i32 %count, i32 %init, i64 %start, i64 %mul, i64 %slope, i64 %bias, i64 %mod) {
            entry:
              %seed = zext i32 %init to i64
              br label %loop
            loop:
              %n = phi i32 [ %count, %entry ], [ %half, %loop ]
              %x = phi i64 [ %seed, %entry ], [ %nextX, %loop ]
              %i = phi i64 [ %start, %entry ], [ %nextI, %loop ]
              %a = phi i64 [ %mul, %entry ], [ %aa, %loop ]
              %b = phi i64 [ %slope, %entry ], [ %bb, %loop ]
              %c = phi i64 [ %bias, %entry ], [ %cc, %loop ]
              %step = phi i64 [ 1, %entry ], [ %twice, %loop ]
              %odd = trunc i32 %n to i1
              %ax = mul i64 %a, %x
              %bi = mul i64 %b, %i
              %sum = add i64 %ax, %bi
              %y = add i64 %sum, %c
              %reduced = urem i64 %y, %mod
              %j = add i64 %i, %step
              %nextX = select i1 %odd, i64 %reduced, i64 %x
              %nextI = select i1 %odd, i64 %j, i64 %i
              %square = mul i64 %a, %a
              %aa = urem i64 %square, %mod
              %factor = add i64 %a, 1
              %linear = mul i64 %factor, %b
              %bb = urem i64 %linear, %mod
              %bc = mul i64 %factor, %c
              %shift = mul i64 %b, %step
              %offset = add i64 %bc, %shift
              %cc = urem i64 %offset, %mod
              %twice = add i64 %step, %step
              %half = lshr i32 %n, 1
              %done = icmp eq i32 %half, 0
              br i1 %done, label %exit, label %loop
            exit:
              %result = trunc i64 %nextX to i32
              ret i32 %result
            }

            """;

    // 直接映射缓存。每次命中都核对完整参数；冲突只导致重新计算。
    static String memoized(String name, int arity) {
        StringJoiner args = new StringJoiner(", ");
        StringJoiner keys = new StringJoiner("\n");
        StringJoiner writes = new StringJoiner("\n");
        String hash = "%p0", hit = "%valid";
        StringBuilder mix = new StringBuilder();
        for (int j = 0; j < arity; j++) {
            args.add("i32 %p" + j);
            // 先折叠每个参数的高位。保留小坐标原有分布，同时区分相差 4096 的状态。
            if (arity > 1) {
                String part = "%fold" + j;
                mix.append("  %hi").append(j).append(" = lshr i32 %p").append(j).append(", 12\n")
                        .append("  ").append(part).append(" = xor i32 %p").append(j).append(", %hi").append(j).append('\n');
                if (j == 0) hash = part;
                else {
                    mix.append("  %m").append(j).append(" = mul i32 ").append(hash).append(", 65599\n");
                    hash = "%h" + j;
                    mix.append("  ").append(hash).append(" = xor i32 %m").append(j).append(", ").append(part).append('\n');
                }
            }
            String ptr = "%key" + j;
            keys.add("  " + ptr + " = getelementptr i32, ptr %slot, i32 " + (j + 1));
            keys.add("  %old" + j + " = load i32, ptr " + ptr);
            keys.add("  %eq" + j + " = icmp eq i32 %old" + j + ", %p" + j);
            keys.add("  %ok" + j + " = and i1 " + hit + ", %eq" + j);
            hit = "%ok" + j;
            writes.add("  store i32 %p" + j + ", ptr " + ptr);
        }
        String table = "[4096 x [" + (arity + 2) + " x i32]]";
        return """
                @.memo.$name = internal global $table zeroinitializer
                define i32 @$name($args) {
                entry:
                $mix  %index = and i32 $hash, 4095
                  %slot = getelementptr $table, ptr @.memo.$name, i32 0, i32 %index
                  %tag = load i32, ptr %slot
                  %valid = icmp ne i32 %tag, 0
                $keys
                  %result = getelementptr i32, ptr %slot, i32 $last
                  br i1 $hit, label %reuse, label %compute
                reuse:
                  %saved = load i32, ptr %result
                  ret i32 %saved
                compute:
                  %value = call i32 @$name.impl($args)
                $writes
                  store i32 %value, ptr %result
                  store i32 1, ptr %slot
                  ret i32 %value
                }

                """.replace("$name", name).replace("$args", args.toString()).replace("$table", table)
                .replace("$mix", mix).replace("$hash", hash).replace("$keys", keys.toString())
                .replace("$last", Integer.toString(arity + 1)).replace("$hit", hit).replace("$writes", writes.toString());
    }
}
