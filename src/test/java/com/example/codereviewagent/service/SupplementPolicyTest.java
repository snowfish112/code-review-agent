package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补问策略（从 CodeReviewService 外提后的独立锁定，B10 验收）：
 * 谁值得补问、按什么顺序、哪些规则缺口要定向追问，全部不依赖模型与 Spring 容器。
 */
class SupplementPolicyTest {

    private static Map<String, MethodBodies.Slice> slices() {
        Map<String, MethodBodies.Slice> m = new LinkedHashMap<>();
        m.put("find", new MethodBodies.Slice("Beta.java",
                "public User find(String id) throws Exception {\n"
                        + "    Statement st = conn.createStatement();\n"
                        + "    ResultSet rs = st.executeQuery(\"SELECT * FROM u WHERE id=\" + id);\n"
                        + "    return map(rs);\n}"));
        m.put("price", new MethodBodies.Slice("Alpha.java",
                "public int price(int code) {\n    return code == 300;\n}"));
        m.put("handle", new MethodBodies.Slice("Gamma.java",
                "public void handle() {\n    try { work(); } catch (Exception e) {\n    }\n}"));
        m.put("clean", new MethodBodies.Slice("Clean.java",
                "public int add(int a, int b) {\n    return a + b;\n}"));
        return m;
    }

    private static CodeReviewService.Item item(String rule, String method) {
        return new CodeReviewService.Item(rule,
                "[" + rule + "][P0]Demo.java | 方法:" + method + " | 问题 | 建议");
    }

    @Test
    @DisplayName("可疑方法筛选：有形态的按可疑度降序，干净方法剔除，切片缺失的排最后保留")
    void 可疑方法排序() {
        Map<String, MethodBodies.Slice> s = slices();
        List<String> out = SupplementPolicy.suspiciousMethods(
                List.of("clean", "price", "find", "missing"), s, id -> true);
        assertEquals(List.of("find", "price", "missing"), out);
        assertEquals(62, SupplementPolicy.suspicionScoreOf("find", s, id -> true));
        assertEquals(11, SupplementPolicy.suspicionScoreOf("price", s, id -> true));
        assertEquals(0, SupplementPolicy.suspicionScoreOf("clean", s, id -> true));
        assertEquals(0, SupplementPolicy.suspicionScoreOf("missing", s, id -> true));
    }

    @Test
    @DisplayName("已禁用规则不参与形态筛选与打分")
    void 禁用规则不参与() {
        Map<String, MethodBodies.Slice> s = slices();
        List<String> onlyR8 = SupplementPolicy.suspiciousMethods(
                List.of("clean", "price", "find", "missing"), s, id -> id.equals("R8"));
        assertEquals(List.of("price", "missing"), onlyR8, "find 只有 R6/R7 形态，被禁用后应剔除");
        assertTrue(SupplementPolicy.ruleGaps(s, List.of(), id -> id.equals("R5") || id.equals("R8")).isEmpty(),
                "R5/R8 永不进入定向补问");
    }

    @Test
    @DisplayName("规则缺口：R5/R8 由确定性直报接管，已核实认领的规则不再追问")
    void 规则缺口边界() {
        Map<String, MethodBodies.Slice> s = slices();
        List<CodeReviewService.RuleGap> gaps = SupplementPolicy.ruleGaps(s, List.of(), id -> true);
        assertEquals(2, gaps.size(), "只应留下 find 的 R6/R7 缺口");
        assertTrue(gaps.containsAll(List.of(
                new CodeReviewService.RuleGap("find", "R6"),
                new CodeReviewService.RuleGap("find", "R7"))));
        assertFalse(gaps.stream().anyMatch(g -> g.ruleId().equals("R5") || g.ruleId().equals("R8")));

        List<CodeReviewService.RuleGap> covered = SupplementPolicy.ruleGaps(
                s, List.of(item("R7", "find")), id -> true);
        assertEquals(List.of(new CodeReviewService.RuleGap("find", "R6")), covered,
                "R7 已被已核实意见认领，只剩 R6");
    }

    @Test
    @DisplayName("定向补问提示点名方法与规则，并限制只能输出该规则")
    void 定向补问提示() {
        String hint = SupplementPolicy.ruleGapHint("findBySku", "R6", "资源未关闭");
        assertTrue(hint.contains("findBySku"));
        assertTrue(hint.contains("R6"));
        assertTrue(hint.contains("资源未关闭"));
        assertTrue(hint.contains("method 字段必须写 \"findBySku\""));
    }

    @Test
    @DisplayName("次级候选：只收被拒意见点名、有形态且不在排除集的方法")
    void 次级候选边界() {
        Map<String, MethodBodies.Slice> s = slices();
        CodeReviewService.Item passOnFind = item("R6", "find");
        CodeReviewService.Item rejectOnPrice = item("R3", "price");
        CodeReviewService.Item rejectOnClean = item("R3", "clean");
        List<String> out = SupplementPolicy.secondaryCandidates(
                List.of(passOnFind, rejectOnPrice, rejectOnClean),
                Set.of(passOnFind), s, Set.of(), id -> true);
        assertEquals(List.of("price"), out, "PASS 点名的方法不算信号，干净方法无可疑形态不入池");
        assertTrue(SupplementPolicy.secondaryCandidates(
                List.of(passOnFind, rejectOnPrice), Set.of(passOnFind), s, Set.of("price"), id -> true).isEmpty());
    }
}
