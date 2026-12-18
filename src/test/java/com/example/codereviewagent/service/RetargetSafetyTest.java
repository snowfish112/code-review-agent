package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-11-14 真实仓库实弹暴露的结构性缺陷：改靶机制自己造了一条假阳性。
 * <p>
 * 一条 R2 意见本是针对 reserve 的「未检查 stock 是否为 null」，因 R2 形态全 diff
 * 唯一成立在 firstTier 而被改靶搬了过去；定位字段改了、正文一字不动，于是变成
 * 「PricingService.firstTier 未检查 stock」这种荒谬意见，还与已有的 R2@firstTier
 * 重复，两条都进了「已核实」并各沉淀一次。报告甚至把它写成「救回 1 条」。
 * <p>
 * 这里锁住两道确定性防线：改靶前确认正文归属；改靶后按同一去重键再收一次。
 */
class RetargetSafetyTest {

    private static final String DIFF = """
            diff --git a/src/InventoryService.java b/src/InventoryService.java
            index 111..222 100644
            --- a/src/InventoryService.java
            +++ b/src/InventoryService.java
            @@ -1,2 +1,9 @@
            +    private Map<String, Integer> stock = new HashMap<>();
            +    public boolean reserve(String sku, int qty) {
            +        Integer left = stock.get(sku);
            +        if (left == null) return false;
            +        return left >= qty;
            +    }
            diff --git a/src/PricingService.java b/src/PricingService.java
            index 333..444 100644
            --- a/src/PricingService.java
            +++ b/src/PricingService.java
            @@ -1,2 +1,5 @@
            +    public BigDecimal firstTier(List<BigDecimal> tiers) {
            +        return tiers.get(0);
            +    }
            """;

    private static final MethodBodies.Slice RESERVE = new MethodBodies.Slice(
            "src/InventoryService.java",
            "public boolean reserve(String sku, int qty) {\n"
                    + "    Integer left = stock.get(sku);\n"
                    + "    if (left == null) return false;\n"
                    + "    return left >= qty;\n}");

    private static final MethodBodies.Slice FIRST_TIER = new MethodBodies.Slice(
            "src/PricingService.java",
            "public BigDecimal firstTier(List<BigDecimal> tiers) {\n    return tiers.get(0);\n}");

    private static CommentVerifier verifier() {
        try {
            return new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String STOCK_COMMENT =
            "[R2][P0] 文件:src/InventoryService.java | 方法:reserve"
                    + " | 空值检查不全面，未检查 stock 是否为 null | 添加对 stock 的 null 检查";

    @Test
    @DisplayName("断言段引用了原方法专有的 stock：改靶必须放弃，不能把正文搬去别的方法")
    void 正文归属不符放弃改靶() {
        assertFalse(CodeReviewService.retargetBodyConsistent(STOCK_COMMENT, RESERVE, FIRST_TIER),
                "stock 属于 reserve 而不属于 firstTier，正文不能只改定位字段跟着搬");
    }

    @Test
    @DisplayName("断言段只有通用描述时仍允许改靶，不能把正例一起误杀")
    void 正常正文仍允许改靶() {
        assertTrue(CodeReviewService.retargetBodyConsistent(
                "[R1] 文件:Calc.java | 方法:stateLabel | 使用了不正确的运算符 | 修正运算符",
                RESERVE, FIRST_TIER));
        assertTrue(CodeReviewService.retargetBodyConsistent(
                "[R2] 文件:Calc.java | 方法:stateLabel | List 集合未判空，可能越界 | 先判空",
                RESERVE, FIRST_TIER), "List 是通用词，不构成「正文在讲别处」的证据");
        assertTrue(CodeReviewService.retargetBodyConsistent(STOCK_COMMENT, null, FIRST_TIER),
                "切不出原方法体时保守放行，交给校验门");
    }

    @Test
    @DisplayName("端到端：R2 形态唯一成立在 firstTier，但串台意见不得被改靶过去")
    void 串台意见端到端不改靶() {
        var slices = MethodBodies.ofWithFile(DIFF);
        var item = new CodeReviewService.Item("R2", STOCK_COMMENT);
        List<CodeReviewService.Item> out = CodeReviewService.rescueMisTagged(
                List.of(item), slices, DIFF, null, verifier(), id -> true);
        assertEquals("R2", out.get(0).ruleId(), "也不该被顺手改判成别的规则");
        assertTrue(out.get(0).text().contains("方法:reserve"),
                "改靶被拦，定位字段保持原样: " + out.get(0).text());
    }

    @Test
    @DisplayName("改靶后同键重影必须去掉：同规则+文件+方法只留一条")
    void 改靶后去重() {
        String good = "[R2] 文件:src/PricingService.java | 方法:firstTier | 未判空导致越界 | 先判空";
        String moved = "[R2] 文件:src/PricingService.java | 方法:firstTier"
                + " | 空值检查不全面，未检查 stock 是否为 null | 添加对 stock 的 null 检查";
        List<CodeReviewService.Item> out = CodeReviewService.dedupAfterRescue(
                List.of(new CodeReviewService.Item("R2", good),
                        new CodeReviewService.Item("R2", moved)),
                DIFF, null, verifier());
        assertEquals(1, out.size(), "两条同键意见不能并存进报告和沉淀");
    }

    @Test
    @DisplayName("同键时优先留过完整校验门的那条，不能让被拒意见挤掉真发现")
    void 去重优先留过门意见() throws Exception {
        // 形态门只认代码形态、不认措辞，靠「换个说法」造不出稳定的 REJECT 夹具；
        // 这里用一个只按措辞判决的替身，专门验证去重模块的「PASS 优先」分支。
        CommentVerifier verdicts = new CommentVerifier(new RuleCatalog(), new JavaStructureParser()) {
            @Override
            public Result verify(String ruleId, String text, String diff, java.nio.file.Path root) {
                return new CommentVerifier.Result(text.contains("越界")
                        ? CommentVerifier.Verdict.PASS : CommentVerifier.Verdict.REJECT, "stub");
            }
        };
        String rejected = "[R2] 文件:src/PricingService.java | 方法:firstTier"
                + " | user 可能为 null，未判空 | 先判空";
        String pass = "[R2] 文件:src/PricingService.java | 方法:firstTier | 未判空导致越界 | 先判空";
        List<CodeReviewService.Item> out = CodeReviewService.dedupAfterRescue(
                List.of(new CodeReviewService.Item("R2", rejected),
                        new CodeReviewService.Item("R2", pass)),
                DIFF, null, verdicts);
        assertEquals(1, out.size());
        assertTrue(out.get(0).text().contains("越界"), "应当留下过门的那条: " + out.get(0).text());
    }
}
