package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 把 2026-11-14 真实仓库实弹的两条假阳性固化成 bad case（确定性、不出网）。
 * <p>
 * 原文取自 review-report-2026-11-14T14-44-02-228259100Z.json 与 15-24 那份：
 * ① 改靶把 reserve 的「未检查 stock」搬到 firstTier，正文一字不动，造出
 *    「PricingService.firstTier 未检查 stock」，还和真 R2@firstTier 并列进 √ 区；
 * ② reserveSafely 明明是 synchronized 方法，仍被规则定向补问逼出「共享状态无同步」。
 * <p>
 * 三条断言构成闭环：先证明这两条在评测口径下确实算误报（不是我们主观觉得它错），
 * 再证明修复后 ① 不再被改靶制造、② 被确定性门拒掉。以后任何一次放宽判定门的改动，
 * 想让这两条重新过门都得先显式改这个测试。
 */
class FalsePositiveRegressionTest {

    private static final String FILE_INVENTORY =
            "src/main/java/com/orderhub/service/InventoryService.java";
    private static final String FILE_PRICING =
            "src/main/java/com/orderhub/service/PricingService.java";

    /** 改靶之后的真实误报原文（已在报告里指向 firstTier）。 */
    private static final String FP_R2_AFTER_RETARGET =
            "[R2][P0] 文件:" + FILE_PRICING + ":23-25（AST 定位） | 方法:firstTier"
                    + " | 空值检查不全面，未检查 stock 是否为 null | 添加对 stock 的 null 检查";

    /** 同一条意见在改靶之前的形态：本来指向 reserve，正文讲的是 reserve 的 stock。 */
    private static final String FP_R2_BEFORE_RETARGET =
            "[R2][P0] 文件:" + FILE_INVENTORY + " | 方法:reserve"
                    + " | 空值检查不全面，未检查 stock 是否为 null | 添加对 stock 的 null 检查";

    private static final String FP_R4 =
            "[R4][P0] 文件:" + FILE_INVENTORY + ":26-31（AST 定位） | 方法:reserveSafely"
                    + " | 共享状态无同步/事务失效 | 使用并发安全的数据结构或同步机制";

    private static final String REAL_R2_FIRST_TIER =
            "[R2][P0] 文件:" + FILE_PRICING + " | 方法:firstTier"
                    + " | 集合未判空直接取下标，可能越界 | 先判断非空";

    private static String resource(String path) throws Exception {
        try (InputStream in = FalsePositiveRegressionTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "classpath 缺少 " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String c09Diff() throws Exception {
        return resource("/eval/cases/c09-orderhub-repo/diff.txt");
    }

    private static List<EvalService.Expectation> c09Expected() throws Exception {
        List<EvalService.Expectation> out = new ArrayList<>();
        for (String line : resource("/eval/cases/c09-orderhub-repo/expected.txt").split("\\R")) {
            if (line.isBlank()) continue;
            String[] p = line.split("\\|");
            out.add(new EvalService.Expectation(p[0].trim(), p[1].trim(), p[2].trim()));
        }
        return out;
    }

    private static CommentVerifier verifier() {
        try {
            return new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("bad case 定义：复现实弹的 13 条 = 11 真命中 + 2 假阳性")
    void 两条原文确实算误报() throws Exception {
        List<EvalService.Expectation> exp = c09Expected();
        StringBuilder report = new StringBuilder("√ 已核实 13 条（旧代码实弹复现）\n");
        for (EvalService.Expectation e : exp) {
            report.append('[').append(e.ruleId()).append("][P0] 文件:").append(e.file())
                    .append(" | 方法:").append(e.method()).append(" | 真发现 | 修复\n");
        }
        report.append(FP_R2_AFTER_RETARGET).append('\n').append(FP_R4).append('\n');
        EvalService.CaseScore s = EvalService.score(
                EvalService.parseReport(report.toString()), exp);
        assertEquals(11, s.hits(), "11 个埋雷应全部命中");
        assertEquals(2, s.falsePositives(), "两条真实误报应被算成误报，位置精确率 11/13 = 0.846");
        assertEquals(0, s.missed().size(), "它们不该顶替任何一条真发现");
    }

    @Test
    @DisplayName("bad case ①：改靶前的串台意见不再被搬到 firstTier，也不会再把真发现挤成重影")
    void 改靶不再制造串台意见() throws Exception {
        String diff = c09Diff();
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(diff);
        List<CodeReviewService.Item> input = List.of(
                new CodeReviewService.Item("R2", FP_R2_BEFORE_RETARGET),
                new CodeReviewService.Item("R2", REAL_R2_FIRST_TIER));
        List<CodeReviewService.Item> rescued = CodeReviewService.rescueMisTagged(
                input, slices, diff, null, verifier(), id -> true);
        assertTrue(rescued.stream().noneMatch(i -> i.text().contains("方法:firstTier")
                        && i.text().contains("stock")),
                "「firstTier 未检查 stock」这种意见不该再被系统自己造出来");
        assertTrue(rescued.stream().anyMatch(i -> i.text().contains("方法:reserve")
                        && i.text().contains("stock")),
                "原意见应保留原定位，交给校验门处理");

        List<CodeReviewService.Item> dedup = CodeReviewService.dedupAfterRescue(
                rescued, diff, null, verifier());
        // 改靶被拦后，两条本来就指向不同文件、不同方法，去重键不同，不该凭空合成一条。
        // 旧代码里之所以出现「同键重影」，恰恰是因为改靶把它们都改成了 firstTier。
        assertEquals(2, dedup.size(), "改靶被拦 = 重影根本不会产生");
        assertTrue(dedup.stream().noneMatch(i -> i.text().contains("方法:firstTier")
                        && i.text().contains("stock")), "去重后也不该冒出串台意见");
        assertTrue(dedup.stream().anyMatch(i -> i.text().contains("方法:firstTier")
                        && !i.text().contains("stock")), "真发现 R2@firstTier 仍在");
    }

    @Test
    @DisplayName("bad case ②：已同步方法上的 R4 真实误报被确定性门拒掉")
    void 已同步方法的R4误报被拒() throws Exception {
        CommentVerifier.Result r = verifier().verify("R4", FP_R4, c09Diff(), null);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "这条曾被规则定向补问逼出并进了 √ 区，现在必须拦住；实际理由：" + r.reason());
        assertTrue(r.reason().contains("形态") || r.reason().contains("synchronized"),
                "拒绝理由应指向 R4 的形态门，而不是碰巧被别的层拦下: " + r.reason());
    }

    @Test
    @DisplayName("修复不能扩大化：真 R4@reserve 与真 R2@firstTier 依然过门")
    void 真发现不被误杀() throws Exception {
        String diff = c09Diff();
        CommentVerifier v = verifier();
        assertEquals(CommentVerifier.Verdict.PASS, v.verify("R4",
                "[R4] 文件:" + FILE_INVENTORY + " | 方法:reserve"
                        + " | 异步任务与共享状态无同步 | 改为同步写入", diff, null).verdict());
        assertFalse(FP_R4.contains("方法:reserve |"), "夹具本身别把 reserveSafely 和 reserve 写混");
        assertEquals(CommentVerifier.Verdict.PASS, v.verify("R2",
                REAL_R2_FIRST_TIER, diff, null).verdict());
    }

    // ---------- bad case ③：R2 泛化 NPE 通道的两条真实误报 ----------
    // 数据文件是可审计的入库记录；测试只锁「已知误报确实算误报」和「门的边界」，
    // 不拿它过滤后续评审。详细取舍见 src/test/resources/bad-cases/r2-generalized-npe.txt。

    private record BadCase(String ruleId, String file, String method, String text) {
    }

    private static List<BadCase> r2NpeCases() throws Exception {
        List<BadCase> out = new ArrayList<>();
        for (String line : resource("/bad-cases/r2-generalized-npe.txt").split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] p = line.split("\\|", 4);
            assertEquals(4, p.length, "bad case 行格式：规则|文件|方法|原文");
            out.add(new BadCase(p[0].trim(), p[1].trim(), p[2].trim(), p[3].trim()));
        }
        return out;
    }

    private static String baseName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    @Test
    @DisplayName("bad case ③：N=3 第 2 轮的两条 R2 泛化 NPE 在评测口径下确实算误报")
    void 泛化NPE两条算误报() throws Exception {
        List<BadCase> cases = r2NpeCases();
        assertEquals(2, cases.size(), "入库的两条误报都应能读回");
        List<EvalService.Expectation> exp = c09Expected();
        for (BadCase c : cases) {
            assertTrue(exp.stream().noneMatch(e -> e.ruleId().equals(c.ruleId())
                            && baseName(e.file()).equals(baseName(c.file()))
                            && e.method().equals(c.method())),
                    "这两条不是埋雷：R6@exportSnapshot 才是真雷，writeReceipt 是干净对照: " + c.text());
        }

        // 复现第 2 轮的 13 条 √ 区：11 真 + 2 假 → 位置精确率 11/13 = 0.846
        StringBuilder report = new StringBuilder("√ 已核实 13 条（N=3 第 2 轮复现）\n");
        for (EvalService.Expectation e : exp) {
            report.append('[').append(e.ruleId()).append("][P0] 文件:").append(e.file())
                    .append(" | 方法:").append(e.method()).append(" | 真发现 | 修复\n");
        }
        for (BadCase c : cases) report.append(c.text()).append('\n');
        EvalService.CaseScore s = EvalService.score(
                EvalService.parseReport(report.toString()), exp);
        assertEquals(11, s.hits(), "11 个真雷仍全部命中");
        assertEquals(2, s.falsePositives(), "泛化 NPE 两条应被计为误报，位置精确率 0.846");
        assertEquals(0, s.missed().size(), "误报不该顶替任何一条真发现");
    }

    @Test
    @DisplayName("bad case ③ 成因：泛化门只验形态、判不了参数契约；真 R2 不得被误杀")
    void 泛化门放行原因与边界() throws Exception {
        String diff = c09Diff();
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(diff);
        for (BadCase c : r2NpeCases()) {
            MethodBodies.Slice sl = slices.get(c.method());
            assertNotNull(sl, "c09 diff 应包含 " + c.method() + " 的方法体");
            assertTrue(CommentVerifier.unguardedParamDeref(sl.body()),
                    "门看到的是「参数 target 被解引用且无判空守卫」，形态确实成立: " + c.method());
            CommentVerifier.Result r = verifier().verify(c.ruleId(), c.text(), diff, null);
            assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                    "这两条目前会过门，是已知边界；要收紧必须先证明不误杀真阳性: " + r.reason());
        }
        // 干净对照的本来面目：writeReceipt 用 try-with-resources，根本没有资源未关问题
        assertTrue(slices.get("writeReceipt").body().contains("try (BufferedWriter"),
                "writeReceipt 是干净对照，R2@writeReceipt 纯属泛化 NPE 通道的误报");
        // 禁止「为了修这两条直接砍掉泛化通道」：findName 那类真阳性靠它救回
        assertEquals(CommentVerifier.Verdict.PASS, verifier().verify("R2",
                REAL_R2_FIRST_TIER, diff, null).verdict());
    }
}
