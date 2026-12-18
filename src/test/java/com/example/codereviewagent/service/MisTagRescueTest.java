package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 错标改判回归：7B 常把找对的问题贴错规则编号（实测 isEnabled 的 == 误用被连标两次 R5），
 * 门按原编号查签名必然查不到 → 好发现整条被拒。改判必须连过语义 / 形态 / 校验三关，
 * 任何一关不过都维持原判；「空 catch」这类描述绝不允许被救到签名恰好成立的别的规则头上。
 */
class MisTagRescueTest {

    private final CommentVerifier verifier = newVerifier();

    private static CommentVerifier newVerifier() {
        try {
            return new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final java.util.function.Predicate<String> ALL_ON = id -> true;

    /** 与真实测试仓库同构的最小 diff：isEnabled 的 if 条件赋值误用。 */
    private static final String DIFF = """
            diff --git a/src/Calc.java b/src/Calc.java
            index 111..222 100644
            --- a/src/Calc.java
            +++ b/src/Calc.java
            @@ -1,4 +1,10 @@
            +    boolean isEnabled(int flag) {
            +        boolean on = false;
            +        if (on = true) {
            +            on = flag == 1;
            +        }
            +        return on;
            +    }
            """;

    @Test
    @DisplayName("改判正例：== 误用被错标成 R5，换成语义与签名都匹配的 R1 后过完整校验门")
    void 错标R5改判为R1() {
        List<CodeReviewService.Item> items = List.of(new CodeReviewService.Item("R5",
                "[R5][P0] src/Calc.java | 方法:isEnabled | 把 == 写成 =，条件恒为真且语义错误"
                        + " | 使用正确的比较运算符"));
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(DIFF, null);
        List<CodeReviewService.Item> out = CodeReviewService.rescueMisTagged(
                items, slices, DIFF, null, verifier, ALL_ON);

        assertEquals(1, out.size());
        assertEquals("R1", out.get(0).ruleId(), "应改判为 R1");
        assertTrue(out.get(0).text().startsWith("[R1]"), "编号应重写，正文不动: " + out.get(0).text());
        assertTrue(out.get(0).text().contains("把 == 写成 ="), "正文一字不改");
        // 改判结果必须真的能独立通过校验门
        assertEquals(CommentVerifier.Verdict.PASS,
                verifier.verify(out.get(0).ruleId(), out.get(0).text(), DIFF, null).verdict());
    }

    @Test
    @DisplayName("改判负例：「空 catch 吞异常」文本不得被救到签名恰好也成立的 isEnabled（R1）头上")
    void 空catch文本不改判() {
        List<CodeReviewService.Item> items = List.of(new CodeReviewService.Item("R5",
                "[R5][P0] src/Calc.java | 方法:isEnabled | 空 catch 吞异常且无日志 | 捕获异常并记录日志"));
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(DIFF, null);
        List<CodeReviewService.Item> out = CodeReviewService.rescueMisTagged(
                items, slices, DIFF, null, verifier, ALL_ON);

        assertSame("R5", out.get(0).ruleId(), "语义不匹配不得改判，维持原判");
        assertEquals(CommentVerifier.Verdict.REJECT,
                verifier.verify(out.get(0).ruleId(), out.get(0).text(), DIFF, null).verdict(),
                "维持原判的意见仍应被门拒绝");
    }

    @Test
    @DisplayName("改判负例：签名不成立的规则即使关键词沾边也不改判（divide 没除法形态时救不成 R3）")
    void 签名不成立不改判() {
        // println 方法体没有除法，"除零"关键词沾边但 R3 签名不成立 → 维持原判
        String noDiv = """
                diff --git a/src/Log.java b/src/Log.java
                index 111..222 100644
                --- a/src/Log.java
                +++ b/src/Log.java
                @@ -1,3 +1,5 @@
                +    void report(int total, int count) {
                +        System.out.println("total=" + total + ", count=" + count);
                +    }
                """;
        List<CodeReviewService.Item> items = List.of(new CodeReviewService.Item("R6",
                "[R6][P0] src/Log.java | 方法:report | 未判除零，count 为 0 会抛异常 | 添加除零检查"));
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(noDiv, null);
        List<CodeReviewService.Item> out = CodeReviewService.rescueMisTagged(
                items, slices, noDiv, null, verifier, ALL_ON);
        assertEquals("R6", out.get(0).ruleId(), "签名不成立不得改判");
    }

    @Test
    @DisplayName("repo 模式夹具：截图原文（isEnabled 错标 R5 两次中的第一条）必须被改判为 R1")
    void 真实仓库截图原文(@org.junit.jupiter.api.io.TempDir Path repo) throws Exception {
        // 当年 cra-test-repo bug 版的同构夹具（仓库已修复，改为内置）
        String body = """
                package com.demo;

                public class Calculator {
                    public boolean isEnabled(int flag) {
                        boolean on = false;
                        if (on = true) { // 误把 == 写成 =
                            on = flag == 1;
                        }
                        return on;
                    }
                }
                """;
        Path f = repo.resolve("src/main/java/com/demo/Calculator.java");
        java.nio.file.Files.createDirectories(f.getParent());
        java.nio.file.Files.writeString(f, body);
        String diff = """
                diff --git a/src/main/java/com/demo/Calculator.java b/src/main/java/com/demo/Calculator.java
                index 555..666 100644
                --- a/src/main/java/com/demo/Calculator.java
                +++ b/src/main/java/com/demo/Calculator.java
                @@ -1,3 +1,3 @@
                 package com.demo;

                +public class Calculator {
                +    public boolean isEnabled(int flag) {
                +        boolean on = false;
                +        if (on = true) { // 误把 == 写成 =
                +            on = flag == 1;
                +        }
                +        return on;
                +    }
                +}
                """;
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(diff, repo);

        List<CodeReviewService.Item> items = List.of(new CodeReviewService.Item("R5",
                "[R5][P0] src/main/java/com/demo/Calculator.java | 方法:isEnabled"
                        + " | 把 == 写成 =，条件恒为真且语义错误 | 使用正确的比较运算符"));
        List<CodeReviewService.Item> out = CodeReviewService.rescueMisTagged(
                items, slices, diff, repo, verifier, ALL_ON);
        assertEquals("R1", out.get(0).ruleId(), "repo 模式错标应改判为 R1");
        assertEquals(CommentVerifier.Verdict.PASS,
                verifier.verify(out.get(0).ruleId(), out.get(0).text(), diff, repo).verdict());
    }

    @Test
    @DisplayName("retagRule：兼容 [R5]… 与 R5[P0]… 两种格式，正文原样保留")
    void retag格式兼容() {
        assertEquals("[R1] 文件:Calc.java | 方法:isEnabled | x",
                CodeReviewService.retagRule("[R5] 文件:Calc.java | 方法:isEnabled | x", "R1"));
        assertEquals("[R1][P0] src/Calc.java | 方法:isEnabled | x",
                CodeReviewService.retagRule("R5[P0] src/Calc.java | 方法:isEnabled | x", "R1"));
        assertFalse(CodeReviewService.retagRule("R5[P0] x", "R1").contains("R5"),
                "旧编号不得残留");
    }
}
