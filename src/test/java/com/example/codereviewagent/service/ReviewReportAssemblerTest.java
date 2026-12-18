package com.example.codereviewagent.service;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReviewReportAssemblerTest {
    private final RuleCatalog rules;
    private final CommentVerifier verifier = mock(CommentVerifier.class);
    private final AstLineResolver resolver = mock(AstLineResolver.class);
    private final ReviewHistoryService history = mock(ReviewHistoryService.class);
    private final ReviewReportAssembler assembler;

    ReviewReportAssemblerTest() throws java.io.IOException {
        rules = new RuleCatalog();
        assembler = new ReviewReportAssembler(rules, verifier, history, resolver);
    }

    private static CommentVerifier.Result pass() {
        return new CommentVerifier.Result(CommentVerifier.Verdict.PASS, "");
    }

    @Test
    void rendersVerificationSectionsAndSource() throws java.io.IOException {
        String pass = "[R5] 文件:Sample.java | 方法:load | empty catch";
        String soft = "[R2] 文件:Sample.java | 方法:find | null";
        String rejected = "[R3] 文件:Sample.java | 方法:divide | zero";
        String diff = "diff";
        when(verifier.verify("R5", pass, diff, null)).thenReturn(pass());
        when(verifier.verify("R2", soft, diff, null))
                .thenReturn(new CommentVerifier.Result(CommentVerifier.Verdict.UNVERIFIED, "unclear"));
        when(verifier.verify("R3", rejected, diff, null))
                .thenReturn(new CommentVerifier.Result(CommentVerifier.Verdict.REJECT, "missing"));
        when(resolver.annotate(pass, null, "R5")).thenReturn(pass);
        when(history.ruleStatsLine()).thenReturn("");
        String report = assembler.buildReport("", new ArrayList<>(List.of(
                        new CodeReviewService.Item("R3", rejected),
                        new CodeReviewService.Item("R2", soft),
                        new CodeReviewService.Item("R5", pass, true))),
                diff, "", "", null, Map.of(), new DiffIgnoreFilter.Result(diff, List.of()), "");
        var items = EvalService.parseReport(report);
        assertEquals(List.of("√", "△", "×"), items.stream().map(EvalService.ParsedItem::section).toList());
        assertEquals(List.of("deterministic", "model", "model"),
                items.stream().map(EvalService.ParsedItem::source).toList());
    }

    @Test
    void keepsWarningsAndIgnoredFilesEvenWhenNoItems() {
        String report = assembler.buildReport("未发现明显问题", List.of(), "diff",
                "△ 变更过大：只包含前 1/2 个文件", "▸ 历史采纳率 47%", null, Map.of(),
                new DiffIgnoreFilter.Result("diff", List.of("secret.env", "build/out.log")),
                "▸ 补问跳过 2 个干净方法");
        assertTrue(report.contains("▸ 已忽略 2 个文件"));
        assertTrue(report.contains("secret.env, build/out.log"));
        assertTrue(report.contains("△ 变更过大"));
        assertTrue(report.contains("▸ 补问跳过 2 个干净方法"));
        assertTrue(report.contains("▸ 历史采纳率 47%"));
        assertTrue(report.endsWith("未发现明显问题"), "无意见时正文原样透传");
        assertFalse(report.contains("▸ 能力边界"), "无意见分区时不追加分区尾注");
    }

    @Test
    void deterministicItemCarriesMarker() {
        String diff = "diff";
        String det = "[R8] 文件:Sample.java | 方法:price | magic number";
        when(verifier.verify("R8", det, diff, null)).thenReturn(pass());
        when(resolver.annotate(det, null, "R8")).thenReturn(det);
        when(history.ruleStatsLine()).thenReturn("");
        String report = assembler.buildReport("", new ArrayList<>(List.of(new CodeReviewService.Item("R8", det, true))),
                diff, "", "", null, Map.of(), new DiffIgnoreFilter.Result(diff, List.of()), "");
        assertTrue(report.contains(ReviewReportAssembler.DETERMINISTIC_MARKER));
        assertTrue(report.contains("√ 已核实 1 条"));
        assertTrue(report.contains("严重度 P2×1"), "R8 应为 P2");
        assertTrue(report.contains("▸ 能力边界"));
        var items = EvalService.parseReport(report);
        assertEquals(1, items.size());
        assertEquals("deterministic", items.get(0).source());
    }

    @Test
    void allRejectedAddsUntrustworthyNotice() {
        String diff = "diff";
        String rejected = "[R3] 文件:Sample.java | 方法:divide | zero";
        when(verifier.verify("R3", rejected, diff, null))
                .thenReturn(new CommentVerifier.Result(CommentVerifier.Verdict.REJECT, "方法归属不符"));
        when(history.ruleStatsLine()).thenReturn("");
        String report = assembler.buildReport("", new ArrayList<>(List.of(new CodeReviewService.Item("R3", rejected))),
                diff, "", "", null, Map.of(), new DiffIgnoreFilter.Result(diff, List.of()), "");
        assertTrue(report.contains("× 已拒绝 1 条"));
        assertTrue(report.contains("方法归属不符"), "拒绝理由必须逐条可见");
        assertTrue(report.contains("全部意见未通过核验"));
        assertFalse(report.contains("√ 已核实"));
        assertFalse(report.contains("△ 未核实"));
        assertEquals("×", EvalService.parseReport(report).get(0).section());
    }

    @Test
    void sortsPassItemsBySeverityP0BeforeP2() {
        String diff = "diff";
        String p2 = "[R8] 文件:Sample.java | 方法:price | magic";
        String p0 = "[R3] 文件:Sample.java | 方法:divide | zero";
        when(verifier.verify("R8", p2, diff, null)).thenReturn(pass());
        when(verifier.verify("R3", p0, diff, null)).thenReturn(pass());
        when(resolver.annotate(p2, null, "R8")).thenReturn(p2);
        when(resolver.annotate(p0, null, "R3")).thenReturn(p0);
        when(history.ruleStatsLine()).thenReturn("");
        List<CodeReviewService.Item> items = new ArrayList<>(List.of(
                new CodeReviewService.Item("R8", p2), new CodeReviewService.Item("R3", p0)));
        String report = assembler.buildReport("", items, diff, "", "", null, Map.of(),
                new DiffIgnoreFilter.Result(diff, List.of()), "");
        assertEquals(List.of("R3", "R8"),
                EvalService.parseReport(report).stream().map(EvalService.ParsedItem::ruleId).toList());
        assertTrue(report.contains("[P0]"));
        assertTrue(report.contains("[P2]"));
    }
}
