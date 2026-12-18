package com.example.codereviewagent.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端离线复现（自带夹具）：重现「R1 幻觉意见」当年在真实仓库上的完整链路——
 * 校验门 + 确定性直报，验证三件事：
 *  1) R1 幻觉（把已删除的 HTTP_OK 当现行代码）被校验门 REJECT；
 *  2) isOk 的 R8 魔法值由 deterministicFindings 直报产出；
 *  3) process 的 R5 空 catch 由 deterministicFindings 直报产出。
 * 原先依赖 cra-test-repo 活仓库，2026-11-13 仓库 bug 已修复，改为 @TempDir 内置同构夹具。
 */
class E2ERepoDiffReproTest {

    @TempDir
    static Path repo;

    /** 夹具 diff：与当年真实仓库 bug 版同构（+ 行 = bug 代码，上下文 = 包壳）。 */
    private static final String DIFF = """
            diff --git a/src/main/java/com/demo/StatusChecker.java b/src/main/java/com/demo/StatusChecker.java
            index 111..222 100644
            --- a/src/main/java/com/demo/StatusChecker.java
            +++ b/src/main/java/com/demo/StatusChecker.java
            @@ -1,5 +1,5 @@
             package com.demo;
            
             public class StatusChecker {
                 public boolean isOk(int code) {
            +        return code == 200; // 裸魔法值，无常量、无解释
                 }
             }
            diff --git a/src/main/java/com/demo/BatchProcessor.java b/src/main/java/com/demo/BatchProcessor.java
            index 333..444 100644
            --- a/src/main/java/com/demo/BatchProcessor.java
            +++ b/src/main/java/com/demo/BatchProcessor.java
            @@ -1,5 +1,5 @@
             package com.demo;
            
             public class BatchProcessor {
                 public void process(String input) {
            +        try {
            +            Integer.parseInt(input);
            +        } catch (NumberFormatException e) {
            +            // 空 catch，吞掉异常且无日志
            +        }
                 }
             }
            """;

    /** 截图里那条幻觉意见的原文（R1 + isOk + 幻觉出的 HTTP_OK 常量）。 */
    private static final String HALLUCINATED =
            "[R1] 文件:StatusChecker.java | 方法:isOk | 运算符语义：把 code == HTTP_OK 误写为 code == 200"
                    + " | 建议：恢复为 code == HTTP_OK";

    private static void writeFile(String rel, String content) throws Exception {
        Path p = repo.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    @Test
    void 复现截图链路() throws Exception {
        writeFile("src/main/java/com/demo/StatusChecker.java", """
                package com.demo;

                public class StatusChecker {
                    public boolean isOk(int code) {
                        return code == 200; // 裸魔法值，无常量、无解释
                    }
                }
                """);
        writeFile("src/main/java/com/demo/BatchProcessor.java", """
                package com.demo;

                public class BatchProcessor {
                    public void process(String input) {
                        try {
                            Integer.parseInt(input);
                        } catch (NumberFormatException e) {
                            // 空 catch，吞掉异常且无日志
                        }
                    }
                }
                """);

        Path repoRoot = repo;
        CommentVerifier verifier = new CommentVerifier(new RuleCatalog(),
                new JavaStructureParser());
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(DIFF, repoRoot);

        // 1) 幻觉 R1 必须被完整校验门拒掉
        CommentVerifier.Result r1 = verifier.verify("R1", HALLUCINATED, DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.REJECT, r1.verdict(),
                "R1 幻觉应被拒，实际: " + r1.reason());

        // 2) 把幻觉意见当作模型输出喂给确定性直报：R8 应为 isOk 产出（幻觉已不算 covered）
        List<CodeReviewService.Item> found = CodeReviewService.deterministicFindings(
                DIFF, List.of(new CodeReviewService.Item("R1", HALLUCINATED)),
                slices, repoRoot, verifier, id -> true);
        Set<String> rules = new HashSet<>();
        found.forEach(f -> rules.add(f.ruleId() + "->" + f.text()));
        assertTrue(rules.stream().anyMatch(s -> s.startsWith("R8->") && s.contains("isOk")),
                "R8 应直报 isOk，实际产出: " + rules);

        // 3) R5 应为 process（空 catch）产出
        assertTrue(rules.stream().anyMatch(s -> s.startsWith("R5->") && s.contains("process")),
                "R5 应直报 process，实际产出: " + rules);
    }
}
