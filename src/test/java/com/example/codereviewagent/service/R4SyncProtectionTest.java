package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2026-11-14 真实仓库实弹第二条假阳性：reserveSafely 明明是 synchronized 方法，
 * 仍被报「共享状态无同步」，还被规则定向补问逼着交卷。
 * <p>
 * 根因有点反直觉：CONCURRENCY 正则里包含 synchronized / volatile / 各种锁这些「防护设施」，
 * 于是「已经加了同步」反而让 R4 形态成立。但 c08 的 R4 真雷恰好是块级
 * {@code synchronized (lock)} 包不住锁外的 check-then-act，不能把 synchronized 一律排除。
 * <p>
 * 这里锁住的尺度：只排除方法声明行上的 synchronized（整体同步），
 * 块级同步与 CompletableFuture 等并发入口必须继续成立。
 */
class R4SyncProtectionTest {

    private static String caseDiff(String name) throws Exception {
        try (InputStream in = R4SyncProtectionTest.class
                .getResourceAsStream("/eval/cases/" + name + "/diff.txt")) {
            assertNotNull(in, "classpath 缺少用例 " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static CommentVerifier verifier() {
        try {
            return new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String SYNC_METHOD = """
            public synchronized boolean reserveSafely(String sku, int qty) {
                Integer left = stock.get(sku);
                if (left == null || left < qty) return false;
                stock.put(sku, left - qty);
                return true;
            }
            """;

    private static final String ASYNC_RISK = """
            public boolean reserve(String sku, int qty) {
                Integer left = stock.get(sku);
                if (left == null || left < qty) return false;
                CompletableFuture.runAsync(() -> stock.put(sku, left - qty));
                return true;
            }
            """;

    private static final String BLOCK_SYNC_RISK = """
            void reserve(int n) {
                if (available > n) {
                    synchronized (lock) {
                        available = available - n;
                    }
                }
            }
            """;

    @Test
    @DisplayName("整体同步的判定只认方法声明行的修饰符，块级 synchronized 不算")
    void 区分方法级与块级同步() {
        assertTrue(CommentVerifier.wholeMethodSynchronized(SYNC_METHOD));
        assertFalse(CommentVerifier.wholeMethodSynchronized(ASYNC_RISK));
        assertFalse(CommentVerifier.wholeMethodSynchronized(BLOCK_SYNC_RISK));
        assertFalse(CommentVerifier.wholeMethodSynchronized("public class InventoryService {\n"));
        assertFalse(CommentVerifier.wholeMethodSynchronized("synchronized (lock) {\n  put();\n}\n"));
    }

    @Test
    @DisplayName("R4 形态：已整体同步的方法不成立，异步真雷与块级同步真雷仍成立")
    void R4签名三份方法体() {
        assertFalse(CommentVerifier.signatureApplies("R4", SYNC_METHOD),
                "reserveSafely 是干净对照，不能再被 R4 拦不住地放行");
        assertTrue(CommentVerifier.signatureApplies("R4", ASYNC_RISK),
                "orderhub 的 CompletableFuture + HashMap 真雷必须保留");
        assertTrue(CommentVerifier.signatureApplies("R4", BLOCK_SYNC_RISK),
                "c08 的块级同步 check-then-act 真雷不能被误杀");
    }

    @Test
    @DisplayName("真实 diff 上：干净方法不再被 R4 定向补问点名，真雷仍在缺口名单里")
    void 规则定向补问跳过已防护方法() throws Exception {
        String diff = caseDiff("c09-orderhub-repo");
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(diff);
        List<CodeReviewService.RuleGap> gaps =
                CodeReviewService.ruleGaps(slices, List.of(), id -> true);
        assertFalse(gaps.contains(new CodeReviewService.RuleGap("reserveSafely", "R4")),
                "已同步的干净方法不该再被点名逼模型交卷");
        assertTrue(gaps.contains(new CodeReviewService.RuleGap("reserve", "R4")),
                "真雷仍应留在定向补问缺口里，排除不能扩大化");
    }

    @Test
    @DisplayName("端到端校验门：已同步方法上的 R4 意见被拒，异步真雷意见放行")
    void 校验门拒假放真() throws Exception {
        String diff = caseDiff("c09-orderhub-repo");
        String file = "src/main/java/com/orderhub/service/InventoryService.java";
        CommentVerifier v = verifier();
        CommentVerifier.Result fake = v.verify("R4",
                "[R4] 文件:" + file + " | 方法:reserveSafely | 共享状态无同步 | 加同步", diff, null);
        assertEquals(CommentVerifier.Verdict.REJECT, fake.verdict(),
                "干净对照上的意见必须被拦，实际理由：" + fake.reason());
        CommentVerifier.Result real = v.verify("R4",
                "[R4] 文件:" + file + " | 方法:reserve | 异步任务与共享状态无同步 | 改为同步写入", diff, null);
        assertEquals(CommentVerifier.Verdict.PASS, real.verdict(),
                "真雷不能被这次排除误杀，实际理由：" + real.reason());
    }

    @Test
    @DisplayName("c08 真雷在真实 diff 上依然过门：防回归")
    void c08块级同步真雷不回归() throws Exception {
        String diff = caseDiff("c08-inventory-pr");
        assertEquals(CommentVerifier.Verdict.PASS, verifier().verify("R4",
                "[R4] 文件:StockService.java | 方法:reserve | 判断在锁外导致非原子 | 把判断移入同步块",
                diff, null).verdict());
    }
}
