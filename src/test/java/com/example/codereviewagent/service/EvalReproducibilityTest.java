package com.example.codereviewagent.service;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评测报告的可复现字段：分数必须能回答「哪版代码、哪版提示词、什么模型/温度、哪套题」。
 * <p>
 * 这些用例全部离线：只算哈希/读配置，不调模型。
 */
class EvalReproducibilityTest {

    private final EvalService svc = new EvalService(null);

    @Test
    @DisplayName("可复现字段齐全：模型/参数/指纹/提交/工作区/题集/评分版本")
    void 五字段齐全() {
        Map<String, Object> m = svc.reproFields(svc.loadCases());
        for (String key : List.of("model", "temperature", "promptHash", "corePromptTemplateHash",
                "requestOptions", "workingTreeStatus", "gitCommit", "caseSetVersion", "scoringVersion")) {
            assertTrue(m.containsKey(key), "缺字段：" + key);
            assertNotNull(m.get(key), "字段为 null：" + key);
        }
        assertTrue(String.valueOf(m.get("promptHash")).matches("[0-9a-f]{16}"), "promptHash 应为 16 位 hex");
        assertEquals(m.get("promptHash"), m.get("corePromptTemplateHash"), "兼容键与核心模板指纹必须同值");
        assertTrue(String.valueOf(m.get("caseSetVersion")).matches("[0-9a-f]{16}"), "caseSetVersion 应为 16 位 hex");
        String commit = String.valueOf(m.get("gitCommit"));
        assertTrue(commit.equals("unknown") || commit.matches("[0-9a-f]{7,40}"), "gitCommit 要么 unknown 要么合法哈希");
        String worktree = String.valueOf(m.get("workingTreeStatus"));
        assertTrue(List.of("clean", "dirty", "unknown").contains(worktree), "workingTreeStatus 只能是三态之一");
        assertEquals("location-fields-v2", m.get("scoringVersion"));
        @SuppressWarnings("unchecked")
        Map<String, Object> opts = (Map<String, Object>) m.get("requestOptions");
        assertEquals(4096, opts.get("numCtx"));
    }

    @Test
    @DisplayName("题集版本随内容变化：改一条期望就必须得到不同版本号")
    void 题集版本随内容变化() {
        List<EvalService.Case> base = List.of(
                new EvalService.Case("c1", "stress", "diff-a",
                        List.of(new EvalService.Expectation("R1", "A.java", "a"))));
        String v1 = EvalService.caseSetVersion(base);
        String v2 = EvalService.caseSetVersion(base);
        assertEquals(v1, v2, "同一题集必须稳定");

        List<EvalService.Case> changed = List.of(
                new EvalService.Case("c1", "stress", "diff-a",
                        List.of(new EvalService.Expectation("R2", "A.java", "a"))));
        assertNotEquals(v1, EvalService.caseSetVersion(changed), "期望变了版本号必须变");

        List<EvalService.Case> diffChanged = List.of(
                new EvalService.Case("c1", "stress", "diff-b",
                        List.of(new EvalService.Expectation("R1", "A.java", "a"))));
        assertNotEquals(v1, EvalService.caseSetVersion(diffChanged), "diff 变了版本号必须变");
    }

    @Test
    @DisplayName("提示词指纹随模板/规则变化：legend 不同指纹必须不同")
    void 提示词指纹随规则变化() {
        String a = CodeReviewService.promptFingerprint("R1空指针(R1)");
        String b = CodeReviewService.promptFingerprint("R1空指针(R1) R2越界(R2)");
        assertTrue(a.matches("[0-9a-f]{16}"));
        assertNotEquals(a, b, "规则 legend 变了，提示词指纹必须变");
    }

    @Test
    @DisplayName("题集真值版本稳定：当前 5 个 case 的版本号两次计算一致")
    void 真实题集版本稳定() {
        List<EvalService.Case> cases = new ArrayList<>(svc.loadCases());
        assertTrue(cases.size() >= 5, "题集至少 5 个 case");
        assertEquals(EvalService.caseSetVersion(cases), EvalService.caseSetVersion(cases));
    }

    private static boolean run(Path dir, String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("git");
            cmd.addAll(List.of(args));
            Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean gitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    @DisplayName("同一提交下工作区 clean/dirty 可区分，非仓库目录写 unknown（B4 验收）")
    void 工作区状态可区分(@TempDir Path repo, @TempDir Path outside) throws Exception {
        Assumptions.assumeTrue(gitAvailable(), "本机无 git，跳过工作区状态实跑");

        assertTrue(run(repo, "init", "-q"));
        assertTrue(run(repo, "config", "user.email", "test@example.com"));
        assertTrue(run(repo, "config", "user.name", "test"));
        Path tracked = repo.resolve("A.java");
        Files.writeString(tracked, "class A {}\n");
        assertTrue(run(repo, "add", "A.java"));
        assertTrue(run(repo, "commit", "-q", "-m", "init"));

        String commitClean = EvalService.gitCommit(repo);
        assertTrue(commitClean.matches("[0-9a-f]{7,40}"), "提交号应可读：" + commitClean);
        assertEquals("clean", EvalService.workingTreeStatus(repo));

        // 未提交修改：提交号不变，但工作区状态必须变成 dirty —— 实验记录据此区分同提交两版代码
        Files.writeString(tracked, "class A { int x; }\n");
        assertEquals(commitClean, EvalService.gitCommit(repo), "改文件不产生新提交，提交号不变");
        assertEquals("dirty", EvalService.workingTreeStatus(repo));

        // 未跟踪文件同样算 dirty（新文件也是未录入提交的代码）
        assertTrue(run(repo, "checkout", "--", "A.java"));
        assertEquals("clean", EvalService.workingTreeStatus(repo));
        Files.writeString(repo.resolve("B.java"), "class B {}\n");
        assertEquals("dirty", EvalService.workingTreeStatus(repo));

        // 非 git 目录：不抛异常、不编造状态，写 unknown
        assertEquals("unknown", EvalService.workingTreeStatus(outside));
        assertEquals("unknown", EvalService.gitCommit(outside));
    }
}
