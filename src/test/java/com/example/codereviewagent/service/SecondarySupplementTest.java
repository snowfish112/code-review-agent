package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 次级补问池：方法已被 PASS 意见覆盖、但同方法下仍有被拒意见时，把它排进次级候选，
 * 只在主席位有空余时占用剩余席位。方法级覆盖判定（uncoveredMethods）会把这类方法挡在
 * 主候选外——被拒意见是"模型还想说第二件事"的信号，不该被覆盖判定吞掉。
 * <p>
 * 这里锁四件事：被拒信号可入池、排除集生效、非方法指认（类名/编造名）不入池、
 * 按可疑度降序（真缺陷多的方法先拿到席位）。
 */
class SecondarySupplementTest {

    /** 夹具 diff：Alpha.price 有 R8 魔法值形态（权重 1），Beta.find 有 R6+R7 双形态（权重 3×2）。 */
    private static final String DIFF = """
            diff --git a/src/main/java/com/demo/Alpha.java b/src/main/java/com/demo/Alpha.java
            --- a/src/main/java/com/demo/Alpha.java
            +++ b/src/main/java/com/demo/Alpha.java
            @@ -1,5 +1,6 @@
             package com.demo;
             public class Alpha {
            +    public int price(int code) {
            +        return code == 300;
            +    }
             }
            diff --git a/src/main/java/com/demo/Beta.java b/src/main/java/com/demo/Beta.java
            --- a/src/main/java/com/demo/Beta.java
            +++ b/src/main/java/com/demo/Beta.java
            @@ -1,6 +1,8 @@
             package com.demo;
             public class Beta {
            +    public User find(String id) throws Exception {
            +        Statement st = conn.createStatement();
            +        ResultSet rs = st.executeQuery("SELECT * FROM u WHERE id=" + id);
            +        return map(rs);
            +    }
             }
            """;

    private static CodeReviewService.Item item(String rule, String method) {
        return new CodeReviewService.Item(rule,
                "[" + rule + "][P0]Demo.java | 方法:" + method + " | 问题 | 建议");
    }

    @Test
    @DisplayName("被拒信号入池且按可疑度排序：find（R6+R7 双形态）排在 price（R8 单形态）前")
    void 被拒信号入池且按可疑度排序() {
        var slices = MethodBodies.ofWithFile(DIFF, null);
        CodeReviewService.Item passOnAlpha = item("R8", "price");
        CodeReviewService.Item rejectOnBeta = item("R7", "find");
        CodeReviewService.Item rejectOnAlpha = item("R3", "price");   // 对 price 的被拒意见（模型幻觉）
        List<String> secondary = CodeReviewService.secondaryCandidates(
                List.of(passOnAlpha, rejectOnBeta, rejectOnAlpha),
                Set.of(passOnAlpha), slices, Set.of(), id -> true);
        // find：R6+R7 双形态（60+2）；price：R8 单形态（10+1）——find 在前
        assertEquals(List.of("find", "price"), secondary);
    }

    @Test
    @DisplayName("排除集生效：已问过/已在主候选里的方法不再重复入池")
    void 排除集生效() {
        var slices = MethodBodies.ofWithFile(DIFF, null);
        CodeReviewService.Item passOnAlpha = item("R8", "price");
        CodeReviewService.Item rejectOnBeta = item("R7", "find");
        CodeReviewService.Item rejectOnAlpha = item("R3", "price");
        List<String> secondary = CodeReviewService.secondaryCandidates(
                List.of(passOnAlpha, rejectOnBeta, rejectOnAlpha),
                Set.of(passOnAlpha), slices, Set.of("find"), id -> true);
        assertEquals(List.of("price"), secondary);
    }

    @Test
    @DisplayName("PASS 意见点名的方法不算次级信号（它已被覆盖，无需重问）")
    void 纯Pass覆盖不入池() {
        var slices = MethodBodies.ofWithFile(DIFF, null);
        CodeReviewService.Item passOnAlpha = item("R8", "price");
        List<String> secondary = CodeReviewService.secondaryCandidates(
                List.of(passOnAlpha), Set.of(passOnAlpha), slices, Set.of(), id -> true);
        assertEquals(List.of(), secondary);
    }

    @Test
    @DisplayName("被拒意见指认的是类名/切片里没有的名字 → 不入池（无从谈起）")
    void 非方法指认不入池() {
        var slices = MethodBodies.ofWithFile(DIFF, null);
        CodeReviewService.Item passOnAlpha = item("R8", "price");
        // 意见里只有类名（没写方法），namedCandidates 抽不到切片表里的方法 → 排除
        CodeReviewService.Item rejectOnClass = new CodeReviewService.Item("R7",
                "[R7][P0]Gamma.java | 缓存工具类 | SQL拼接风险 | 改用PreparedStatement");
        List<String> secondary = CodeReviewService.secondaryCandidates(
                List.of(passOnAlpha, rejectOnClass),
                Set.of(passOnAlpha), slices, Set.of(), id -> true);
        assertEquals(List.of(), secondary);
    }

    @Test
    @DisplayName("端到端口径：次级池的方法确实带着真实的规则形态（可疑度>0 才有资格占席位）")
    void 候选方法确有可疑形态() {
        var slices = MethodBodies.ofWithFile(DIFF, null);
        // find 上面 R7 签名成立：字符串里有 SQL 关键字且参与拼接
        assertTrue(CommentVerifier.signatureApplies("R7", slices.get("find").body()));
        assertTrue(CommentVerifier.signatureApplies("R6", slices.get("find").body()));
        assertTrue(CommentVerifier.signatureApplies("R8", slices.get("price").body()));
    }
}
