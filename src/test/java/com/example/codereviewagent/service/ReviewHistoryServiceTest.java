package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ReviewHistoryService 的回归测试——"Outdated Rate 数据闭环"的可见化部分。
 * 纯本地文件操作，不需要 Spring 容器、不需要模型：记录 → 查询这一小段链路必须可被断言，
 * 免得以后哪次改动悄悄把闭环弄断（之前这条链路完全没有自动化保护）。
 */
class ReviewHistoryServiceTest {

    @TempDir Path tmp;

    private ReviewHistoryService service() {
        return new ReviewHistoryService(tmp.resolve("review-history.json").toString());
    }

    private Path repoWith(String fileName, String content) throws Exception {
        Path repo = Files.createTempDirectory(tmp, "repo-");
        Files.writeString(repo.resolve(fileName), content);
        return repo;
    }

    private static String ts() { return java.time.Instant.now().toString(); }

    @Test
    @DisplayName("空仓库的 historyView 返回全零、不报错")
    void emptyRepo_returnsZero() throws Exception {
        ReviewHistoryService s = service();
        ReviewHistoryService.HistoryView v = s.historyView(repoWith("A.java", "int x=1;").toString());
        assertEquals(0, v.total());
        assertEquals(0, v.changed());
        assertEquals(0, v.pct());
        assertTrue(v.recent().isEmpty());
        assertTrue(v.ruleTop().isEmpty());
    }

    @Test
    @DisplayName("沉淀后代码片段仍在 = 未采纳；改掉后 = 已采纳，采纳率正确")
    void record_then_adoptionReflected() throws Exception {
        ReviewHistoryService s = service();
        Path repo = repoWith("A.java", "public void foo(){ int x = 1; }\n");
        String rp = repo.toString();
        s.record(List.of(
                new ReviewHistoryService.Entry(rp, "A.java", 1, "R3", "int x = 1;", ts()),
                new ReviewHistoryService.Entry(rp, "A.java", 1, "R2", "public void foo", ts())
        ), Map.of("R3", 1, "R2", 1));

        ReviewHistoryService.HistoryView v1 = s.historyView(rp);
        assertEquals(2, v1.total());
        assertEquals(0, v1.changed());
        assertEquals(0, v1.pct());
        assertTrue(v1.recent().stream().allMatch(e -> !e.adopted()), "代码没改，两条都应是未采纳");

        // 把 R3 那条对应的代码改掉，record 里的 snippet 就找不到了 = 被采纳
        Files.writeString(repo.resolve("A.java"), "public void foo(){ int y = 2; }\n");
        ReviewHistoryService.HistoryView v2 = s.historyView(rp);
        assertEquals(2, v2.total());
        assertEquals(1, v2.changed());
        assertEquals(50, v2.pct());
        // 逐条核对 adopted 标记：R3 的片段(int x = 1)已消失 = 已采纳；R2 的片段(public void foo)仍在 = 未采纳
        assertTrue(v2.recent().stream().anyMatch(e -> "R3".equals(e.ruleId()) && e.adopted()),
                "片段已消失的那条应标记为已采纳");
        assertTrue(v2.recent().stream().anyMatch(e -> "R2".equals(e.ruleId()) && !e.adopted()),
                "片段仍在的那条应标记为未采纳");
    }

    @Test
    @DisplayName("ruleTop 按命中次数降序")
    void ruleTop_orderedByCountDesc() throws Exception {
        ReviewHistoryService s = service();
        Path repo = repoWith("A.java", "int x = 1;\n");
        s.record(List.of(new ReviewHistoryService.Entry(repo.toString(), "A.java", 1, "R1", "int x = 1;", ts())),
                Map.of("R1", 3, "R2", 5, "R9", 1));
        assertEquals(List.of("R2×5", "R1×3", "R9×1"), s.historyView(repo.toString()).ruleTop());
    }

    @Test
    @DisplayName("recent 最近沉淀的排在最前")
    void recent_newestFirst() throws Exception {
        ReviewHistoryService s = service();
        Path repo = repoWith("A.java", "int x = 1;\n");
        String rp = repo.toString();
        s.record(List.of(new ReviewHistoryService.Entry(rp, "A.java", 1, "R1", "int x = 1;", ts())), Map.of("R1", 1));
        s.record(List.of(new ReviewHistoryService.Entry(rp, "A.java", 1, "R2", "int x = 1;", ts())), Map.of("R2", 1));
        ReviewHistoryService.HistoryView v = s.historyView(rp);
        assertEquals(2, v.recent().size());
        assertEquals("R2", v.recent().get(0).ruleId());
        assertEquals("R1", v.recent().get(1).ruleId());
    }

    @Test
    @DisplayName("本轮 12 条沉淀必须全部可见；更早轮次只带最近 10 条并标记为非本轮")
    void historyView_currentRoundFullyVisible() throws Exception {
        ReviewHistoryService s = service();
        String rp = repoWith("A.java", "int x = 1;\n").toString();
        java.time.Instant lastRound = java.time.Instant.now().minusSeconds(3600);
        java.util.List<ReviewHistoryService.Entry> older = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            older.add(new ReviewHistoryService.Entry(rp, "A.java", 1, "OLD-" + i,
                    "int x = 1;", lastRound.plusMillis(i).toString()));
        }
        s.record(older, Map.of());

        java.time.Instant now = java.time.Instant.now();
        java.util.List<ReviewHistoryService.Entry> current = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            current.add(new ReviewHistoryService.Entry(rp, "A.java", 1, "NEW-" + i,
                    "int x = 1;", now.plusMillis(i).toString()));
        }
        s.record(current, Map.of());

        ReviewHistoryService.HistoryView v = s.historyView(rp);
        assertEquals(24, v.total());
        var cur = v.recent().stream().filter(ReviewHistoryService.EntryView::currentRound).toList();
        var old = v.recent().stream().filter(e -> !e.currentRound()).toList();
        assertEquals(12, cur.size(), "旧版写死 limit(10) 时本轮最先写入的 2 条会凭空消失");
        assertEquals(10, old.size(), "更早轮次限量，避免视图无限变长");
        for (int i = 0; i < 12; i++) {
            final String id = "NEW-" + i;
            assertTrue(cur.stream().anyMatch(e -> id.equals(e.ruleId())), "本轮缺了 " + id);
        }
        assertTrue(old.stream().allMatch(e -> e.ruleId().startsWith("OLD-")),
                "本轮标记不能错贴到更早轮次上");
    }

    @Test
    @DisplayName("时间戳缺失或非法时归入更早轮次，historyView 不抛异常")
    void historyView_badTimestampsFallBack() throws Exception {
        ReviewHistoryService s = service();
        String rp = repoWith("A.java", "int x = 1;\n").toString();
        s.record(List.of(
                new ReviewHistoryService.Entry(rp, "A.java", 1, "R1", "int x = 1;", "not-a-timestamp"),
                new ReviewHistoryService.Entry(rp, "A.java", 1, "R2", "int x = 1;", ts())
        ), Map.of());
        ReviewHistoryService.HistoryView v = s.historyView(rp);
        assertEquals(2, v.total());
        assertEquals(2, v.recent().size());
    }

    @Test
    @DisplayName("historyView 是只读的：不应触发过期清理导致条目变少")
    void historyView_isReadOnly() throws Exception {
        ReviewHistoryService s = service();
        Path repo = repoWith("A.java", "int x = 1;\n");
        s.record(List.of(new ReviewHistoryService.Entry(repo.toString(), "A.java", 1, "R1", "int x = 1;", ts())),
                Map.of("R1", 1));
        assertEquals(1, s.historyView(repo.toString()).total());
        assertEquals(1, s.historyView(repo.toString()).total());   // 第二次查询仍是 1，说明没被清掉
    }
}
