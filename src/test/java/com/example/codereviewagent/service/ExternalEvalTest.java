package com.example.codereviewagent.service;

import com.example.codereviewagent.model.ReviewReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.model.ollama.autoconfigure.OllamaChatProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExternalEvalTest {
    @TempDir Path directory;

    @Test
    void externalGroupPreservesProvenanceAndSharesLocationScorer() throws Exception {
        Path manifest = directory.resolve("manifest.json");
        String diff = "diff --git a/Example.java b/Example.java";
        var c = new EvalService.ExternalCase("change", "reviewer-repo", "a".repeat(40),
                "b".repeat(40), diff, List.of(new EvalService.Expectation("R2", "Example.java", "load")));
        new ObjectMapper().writeValue(manifest.toFile(), List.of(c));
        var reviewer = mock(CodeReviewService.class);
        when(reviewer.review(diff)).thenReturn(new ReviewReport(
                "√ 已核实 1 条\n[R2] 文件:Example.java | 方法:load | potential null dereference"));
        var eval = new EvalService(reviewer, directory.toString(), new OllamaChatProperties(), manifest.toString());

        Map<String, Object> result = eval.runAll("external");
        assertEquals(1, result.get("totalHits"));
        assertTrue(((Map<?, ?>) result.get("repositories")).containsKey("reviewer-repo"));
        var reportCase = (Map<?, ?>) ((List<?>) result.get("cases")).get(0);
        assertEquals(diff, reportCase.get("diff"));
        assertEquals(c.headCommit(), ((Map<?, ?>) reportCase.get("source")).get("headCommit"));
        assertTrue(eval.loadCases().stream().noneMatch(testCase -> testCase.group().equals("external")));
        try (var files = Files.list(directory)) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString().startsWith("eval-group-external-")));
        }
    }

    @Test
    void invalidProvenanceFailsBeforeReview() throws Exception {
        Path manifest = directory.resolve("manifest.json");
        new ObjectMapper().writeValue(manifest.toFile(), List.of(new EvalService.ExternalCase(
                "change", "repo", "HEAD~1", "HEAD", "diff", List.of())));
        assertThrows(IllegalArgumentException.class, () -> EvalService.readExternalCases(manifest));
    }
}
