package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评测集自身的完整性门禁（不出网、不调模型）。
 * <p>
 * 为什么需要：分数低有两种可能——模型不行，或者题出错了（埋的雷连校验门自己都过不去）。
 * 不锁住后者，就会对着一个被门拒掉的真雷反复调提示词，越调越歪。c07/c08 早期就踩过
 * 「规则签名收严后压力用例的雷被引擎自己拒掉」这个坑。
 * <p>
 * 第二层是泛化效度：c09 是真实仓库，必须真的带干净对照（形似但无病的方法），
 * 否则 precision 1.000 又会变成「误报连触发条件都没有」的必然结果。
 */
class EvalCaseIntegrityTest {
    // The frozen fingerprint detects changes to case content. It measures version integrity.


    private final EvalService svc = new EvalService(null);   // loadCases 只读 classpath，不需要 LLM

    @Test
    @DisplayName("评测集共 8 个用例；压力 / 真实仓库 / hold-out 各自成组，不污染彼此基线")
    void 用例清单与分组() {
        List<EvalService.Case> cases = svc.loadCases();
        assertEquals(8, cases.size(), "index.txt 应登记 8 个用例");
        Map<String, Long> byGroup = cases.stream()
                .collect(Collectors.groupingBy(EvalService.Case::group, Collectors.counting()));
        assertEquals(2L, byGroup.get("stress"), "stress 组仍是两份竞争基线");
        assertEquals(3L, byGroup.get("real-repo"), "c09 + c10/c11 两份真实仓库独立成组");
        assertEquals(3L, byGroup.get("hold-out"), "h01~h03 留出集独立成组");

        EvalService.Case c09 = cases.stream().filter(c -> c.name().equals("c09-orderhub-repo"))
                .findFirst().orElseThrow();
        assertEquals("real-repo", c09.group());
        assertTrue(c09.diff().contains("diff --git"), "c09 应是标准 unified diff");
        assertTrue(c09.diff().split("\\R").length > 150, "c09 应保持真实仓库规模，不能被压成小样例");
    }

    @Test
    @DisplayName("c09 标准答案 11 条落在 10 个方法上，干净对照一个都不在答案里")
    void c09标准答案与干净对照() {
        EvalService.Case c09 = svc.loadCases().stream()
                .filter(c -> c.name().equals("c09-orderhub-repo")).findFirst().orElseThrow();
        assertEquals(11, c09.expectations().size(), "人工逐条核过的埋雷共 11 个");
        Set<String> methods = c09.expectations().stream()
                .map(EvalService.Expectation::method).collect(Collectors.toSet());
        assertEquals(10, methods.size(), "searchByCustomer 一个方法里 R7+R6 两个独立缺陷");
        assertEquals(2, c09.expectations().stream()
                .filter(e -> e.method().equals("searchByCustomer")).count());

        Set<String> clean = Set.of("reserveSafely", "writeReceipt", "safeFirstTier",
                "filterTagFast", "loadRuleSafely", "totalOf", "recent", "health");
        for (String m : clean) {
            assertFalse(methods.contains(m), "干净/中性方法不能被写成埋雷: " + m);
            assertTrue(c09.diff().contains(m), "干净对照必须真的出现在 diff 里: " + m);
        }
        // 规则覆盖面：9 条规则里至少 8 条要在这一份真实仓库里有对应雷
        Set<String> rules = c09.expectations().stream()
                .map(EvalService.Expectation::ruleId).collect(Collectors.toSet());
        assertTrue(rules.size() >= 8, "真实仓库应覆盖大多数规则，实际只有 " + rules);
    }

    @Test
    @DisplayName("每个埋雷都能通过自己那条规则的形态签名：题不能先被门拒掉")
    void 所有埋雷的签名都成立() {
        for (EvalService.Case c : svc.loadCases()) {
            Map<String, String> bodies = MethodBodies.of(c.diff());
            for (EvalService.Expectation e : c.expectations()) {
                String body = bodies.get(e.method());
                assertNotNull(body, c.name() + " 切不到方法体：" + e.method());
                assertTrue(CommentVerifier.signatureApplies(e.ruleId(), body),
                        c.name() + " 的 " + e.ruleId() + "@" + e.method()
                                + " 不满足自己那条规则的签名门——低召回不能怪模型");
            }
        }
    }

    @Test
    @DisplayName("c09 的 diff 与标准答案逐条对得上：每条期望的文件名都在 diff 里")
    void 标准答案的文件名可在diff中找到() {
        EvalService.Case c09 = svc.loadCases().stream()
                .filter(c -> c.name().equals("c09-orderhub-repo")).findFirst().orElseThrow();
        for (EvalService.Expectation e : c09.expectations()) {
            assertTrue(c09.diff().contains(e.file()),
                    "expected.txt 里的文件 " + e.file() + " 不在 diff 中，打分永远命中不了");
        }
    }

    @Test
    @DisplayName("c10/c11 第二份真实仓库：合计 11 条期望落在 10 个方法，方法体在纯 diff 下完整可切")
    void c10与c11标准答案与干净对照() {
        List<EvalService.Case> clinic = svc.loadCases().stream()
                .filter(c -> c.name().startsWith("c1")).toList();
        assertEquals(2, clinic.size(), "clinic 仓库拆成 c10 / c11 两卷");
        assertEquals(11, clinic.stream().mapToInt(c -> c.expectations().size()).sum(),
                "两卷合计仍是人工核过的 11 个雷");
        Set<String> methods = clinic.stream()
                .flatMap(c -> c.expectations().stream()).map(EvalService.Expectation::method)
                .collect(Collectors.toSet());
        assertEquals(10, methods.size(), "findByPatient 一个方法里 R7+R6 两个独立缺陷");

        for (EvalService.Case c : clinic) {
            assertEquals("real-repo", c.group(), c.name() + " 必须独立成组");
            // 纯 diff 评测没有 repoRoot 兜底：任何方法声明进了 hunk，完整方法体就必须在，
            // 否则切片器会一直等闭合括号，把后面所有方法的切片都吞掉。
            Map<String, String> bodies = MethodBodies.of(c.diff());
            for (EvalService.Expectation e : c.expectations()) {
                assertNotNull(bodies.get(e.method()), c.name() + " 切不到方法体：" + e.method());
                assertTrue(CommentVerifier.signatureApplies(e.ruleId(), bodies.get(e.method())),
                        c.name() + " 的 " + e.ruleId() + "@" + e.method() + " 不满足形态门");
                assertTrue(c.diff().contains(e.file()), c.name() + " 缺文件 " + e.file());
            }
        }

        Set<String> clean = Set.of("bookSlotSynchronized", "firstOnListSafe", "dumpCsvSafe",
                "findByPatientSafe", "readSecretSafe", "signRequestEnv");
        String allDiff = clinic.stream().map(EvalService.Case::diff).collect(Collectors.joining());
        for (String m : clean) {
            assertFalse(methods.contains(m), "干净对照不能被写成埋雷: " + m);
            assertTrue(allDiff.contains(m), "干净对照必须真的出现在 diff 里: " + m);
        }
    }

    @Test
    @DisplayName("hold-out：3 卷 18 雷覆盖 R1~R9，每卷带干净对照，方法体与形态签名全部成立")
    void holdout用例完整性与干净对照() {
        List<EvalService.Case> holdout = svc.loadCases().stream()
                .filter(c -> c.group().equals("hold-out")).toList();
        assertEquals(3, holdout.size(), "hold-out 组 3 卷");
        assertEquals(18, holdout.stream().mapToInt(c -> c.expectations().size()).sum(),
                "h01 7 雷 + h02 5 雷 + h03 6 雷 = 18 雷");

        Set<String> clean = Set.of("quoteSafe", "describe", "findByTrackingSafe", "extractCodesFast",
                "dailyAllowanceSafe", "approveSafely", "loadPolicySafe", "signClaimFromEnv",
                "confirmedNights", "readRule", "gatewayVersion");
        for (EvalService.Case c : holdout) {
            Map<String, String> bodies = MethodBodies.of(c.diff());
            Set<String> methods = c.expectations().stream()
                    .map(EvalService.Expectation::method).collect(Collectors.toSet());
            for (EvalService.Expectation e : c.expectations()) {
                String body = bodies.get(e.method());
                assertNotNull(body, c.name() + " 切不到方法体：" + e.method());
                assertTrue(CommentVerifier.signatureApplies(e.ruleId(), body),
                        c.name() + " 的 " + e.ruleId() + "@" + e.method() + " 不满足自己那条规则的签名门");
                assertTrue(c.diff().contains(e.file()), c.name() + " 缺文件 " + e.file());
            }
            for (String m : methods) {
                assertFalse(clean.contains(m), c.name() + " 把干净对照写进了埋雷: " + m);
            }
        }
        String union = holdout.stream().map(EvalService.Case::diff).collect(Collectors.joining());
        for (String m : clean) {
            assertTrue(union.contains(m + "("), "干净对照必须真的出现在 diff 里: " + m);
        }
        Set<String> rules = holdout.stream().flatMap(c -> c.expectations().stream())
                .map(EvalService.Expectation::ruleId).collect(Collectors.toSet());
        assertEquals(Set.of("R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9"), rules,
                "hold-out 单独覆盖全部 9 条规则");
    }

    @Test
    @DisplayName("hold-out 非埋雷方法不会被确定性直报误伤：误报必须是模型真错，不是题面自带")
    void holdout非埋雷方法不被确定性直报() {
        for (EvalService.Case c : svc.loadCases()) {
            if (!c.group().equals("hold-out")) continue;
            Map<String, String> bodies = MethodBodies.of(c.diff());
            Set<String> mines = c.expectations().stream()
                    .map(EvalService.Expectation::method).collect(Collectors.toSet());
            for (Map.Entry<String, String> en : bodies.entrySet()) {
                if (mines.contains(en.getKey())) continue;
                String body = en.getValue();
                boolean autoR5 = CommentVerifier.hasEmptyCatch(body)
                        && CommentVerifier.onlySignatureApplies("R5", body, id -> !id.equals("R8"));
                boolean autoR8 = CommentVerifier.signatureApplies("R8", body)
                        && CommentVerifier.onlySignatureApplies("R8", body, id -> true);
                assertFalse(autoR5, c.name() + " 非埋雷方法被确定性 R5 直报: " + en.getKey());
                assertFalse(autoR8, c.name() + " 非埋雷方法被确定性 R8 直报: " + en.getKey());
            }
        }
    }

    @Test
    @DisplayName("hold-out 冻结指纹：改题即红，要改先承认它不再是 hold-out")
    void holdout冻结指纹() throws Exception {
        Map<String, String> frozen = Map.of(
                "h01-freight-quote", "82de462ec2c6667f",
                "h02-insurance-claim", "b40c1ed10fb89c54",
                "h03-hotel-booking", "69c6fe432685ac68");
        for (EvalService.Case c : svc.loadCases()) {
            if (!c.group().equals("hold-out")) continue;
            String exp = c.expectations().stream()
                    .map(e -> e.ruleId() + " | " + e.file() + " | " + e.method())
                    .collect(Collectors.joining("\n"));
            String fp = fingerprint(c.diff() + "\n--EXPECTED--\n" + exp);
            assertEquals(frozen.get(c.name()), fp,
                    c.name() + " 的 diff/expected 被改过：hold-out 一旦冻结，改题必须先更新指纹并写明原因");
        }
    }

    private static String fingerprint(String s) throws Exception {
        byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
        return sb.toString();
    }
}
