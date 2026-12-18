package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 提示词里的规则描述必须与校验门认的形态对齐。
 * <p>
 * 为什么单独立一个测试：R1 的签名认两类形态（条件里赋值误用 + 同行多算术/整数截断），
 * 但 rules.yml 的 hint 只写了第一类。legendText() 和 describe() 都只取 hint，
 * 于是主提示词与「规则定向补问」都在教模型往 ==/= 上找；真实仓库 computeFee 的雷
 * 是 base / 1000 * rate 先整除后乘，模型按 hint 写出的「== 误写为 =」结论全错，
 * 但形态门因为多算术成立而放行——这就是「位置命中、内容全错」的来源。
 * 这类错位是纯配置问题，靠改提示词能消掉一半，所以必须用测试锁住不回退。
 * <p>
 * 注意它治不了语义幻觉：hint 对齐只保证模型知道该找哪类形态，不保证结论说对。
 */
class RuleHintAlignmentTest {

    @Test
    @DisplayName("R1 的 hint 同时点名两类形态，且与 SIGNATURES 的判据一致")
    void R1提示词覆盖两类签名形态() throws Exception {
        RuleCatalog catalog = new RuleCatalog();
        String hint = catalog.describe("R1");
        assertTrue(hint.contains("==误写为="), "第一类：条件里赋值误用不能被删掉：" + hint);
        assertTrue(hint.contains("同行多算术") && hint.contains("截断"),
                "第二类：同行多算术 / 整数截断必须点名，否则模型只会猜第一类：" + hint);

        // 两句话必须真的进到主提示词和定向补问用的规则表里
        assertTrue(catalog.legendText().contains("截断"), "legendText 没带上第二类形态");
        assertTrue(CodeReviewService.reviewTaskText(catalog.legendText()).contains("截断"),
                "主提示词没带上第二类形态");
    }

    @Test
    @DisplayName("R1 签名对两类形态都成立（提示词说了，门也得认）")
    void R1签名确实认这两类() {
        assertTrue(CommentVerifier.signatureApplies("R1",
                "if (flag = true) { return 1; }"));
        assertTrue(CommentVerifier.signatureApplies("R1",
                "long computeFee(long base, int rate) { return base / 1000 * rate; }"));
        assertFalse(CommentVerifier.signatureApplies("R1",
                "int add(int a, int b) { return a + b; }"));
    }

    @Test
    @DisplayName("规则表 9 条、签名表 9 条、描述逐条齐全：不能出现「有规则没形态」的漏网之鱼")
    void 规则与签名一一对应() throws Exception {
        RuleCatalog catalog = new RuleCatalog();
        assertEquals(9, catalog.enabledCount());
        assertEquals(9, CommentVerifier.signatureRuleIds().size());
        for (String id : CommentVerifier.signatureRuleIds()) {
            assertTrue(catalog.isEnabled(id), id + " 在签名表里却没在规则表里");
            assertFalse(catalog.describe(id).isBlank(), id + " 没有一句话描述，定向补问会点名一个空规则");
        }
    }
}
