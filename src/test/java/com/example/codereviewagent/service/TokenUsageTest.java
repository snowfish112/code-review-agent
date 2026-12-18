package com.example.codereviewagent.service;

import com.example.codereviewagent.model.ReviewReport;
import com.example.codereviewagent.model.UsageTrace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型调用账本（token 计量）的离线锁定：不调模型，喂带 Usage 的假 ChatResponse。
 * <p>
 * 为什么这些断言重要：token 是本地 7B 唯一真实的"成本"货币（钱是 0，算力不是）。
 * 一旦抽取口径错位（把 completion 当 prompt、把 best-of-2 的第二次漏记），
 * 报告里的数字就会骗人——而一个骗人的仪表盘比没有仪表盘更危险。
 */
class TokenUsageTest {

    private static ChatResponse responseWith(int prompt, int completion) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage("{}"))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(prompt, completion)).build());
    }

    @Test
    @DisplayName("从 ChatResponse 抽取 prompt/completion，不串位")
    void 抽取token不串位() {
        assertArrayEquals(new long[]{1200L, 230L}, CodeReviewService.tokenCountsOf(responseWith(1200, 230)));
        assertArrayEquals(new long[]{0L, 0L}, CodeReviewService.tokenCountsOf(responseWith(0, 0)));
    }

    @Test
    @DisplayName("缺 metadata / 缺 usage / null 响应都记 0，不抛异常、不猜数")
    void 缺usage记零() {
        assertArrayEquals(new long[]{0L, 0L}, CodeReviewService.tokenCountsOf(null));
        assertArrayEquals(new long[]{0L, 0L},
                CodeReviewService.tokenCountsOf(new ChatResponse(List.of(new Generation(new AssistantMessage("x"))))));
    }

    @Test
    @DisplayName("逐次累加：主调用 + 补问 + 定向补问，total = prompt + completion")
    void 逐次累加() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 1200, 240, 30000);
        c.record("补问", "computeFee", 410, 90, 12000);
        c.record("定向补问", "findByPatient·R6", 380, 85, 11000);

        UsageTrace t = c.snapshot();
        assertEquals(3, t.calls());
        assertEquals(1990L, t.promptTokens());
        assertEquals(415L, t.completionTokens());
        assertEquals(2405L, t.totalTokens());
        assertEquals(t.promptTokens() + t.completionTokens(), t.totalTokens());
        assertEquals(3, t.details().size());
        assertEquals("补问", t.details().get(1).kind());
        assertEquals(500L, t.details().get(1).totalTokens());
    }

    @Test
    @DisplayName("空账本：无调用时 EMPTY，报告行明说未调用，toMap 仍是可用结构")
    void 空账本() {
        UsageTrace t = new UsageTrace.Collector().snapshot();
        assertSame(UsageTrace.EMPTY, t);
        assertEquals(0, t.calls());
        assertTrue(t.summaryLine().contains("未调用模型"));
        assertTrue(t.details().isEmpty());
        assertEquals(0, (int) (Integer) t.toMap().get("calls"));
    }

    @Test
    @DisplayName("报告行以 ▸ 开头，不被评分器当成意见；含次数与 token 数")
    void 报告行不污染评分() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 1200, 240, 30000);
        c.record("补问", "computeFee", 410, 90, 12000);
        String line = c.snapshot().summaryLine();

        assertTrue(line.startsWith("▸"), "统计行必须是 ▸，不能是 √/△/× 或 [Rn] 意见头");
        assertFalse(line.startsWith("["));
        assertTrue(line.contains("主调用 1 次"));
        assertTrue(line.contains("补问 1 次"));
        assertTrue(line.contains("1610"));   // 汇总：1200+410
        assertTrue(line.contains("330"));    // 汇总：240+90
        assertTrue(line.contains("1940"));   // total = 1610+330
    }

    @Test
    @DisplayName("模型不返回 token 时报告里写清缺口，绝不拿字符数估算")
    void 零token声明缺口() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 0, 0, 30000);
        String line = c.snapshot().summaryLine();
        assertTrue(line.contains("模型未返回 token 计数"));
        assertTrue(line.contains("不以字符数估算"));
    }

    @Test
    @DisplayName("toMap 字段口径稳定：评审接口与 eval report 共用")
    void toMap口径() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 100, 20, 500);
        Map<String, Object> m = c.snapshot().toMap();
        assertEquals(1, m.get("calls"));
        assertEquals(100L, m.get("promptTokens"));
        assertEquals(20L, m.get("completionTokens"));
        assertEquals(120L, m.get("totalTokens"));
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) ((List<?>) m.get("details")).get(0);
        assertEquals("主调用", d.get("kind"));
        assertEquals(500L, d.get("elapsedMs"));
    }

    @Test
    @DisplayName("ReviewReport 单参构造器（早退路径）账本为空，双参保留真账本")
    void report账本() {
        ReviewReport early = new ReviewReport("diff 为空");
        assertEquals("diff 为空", early.reviewComments());
        assertSame(UsageTrace.EMPTY, early.usage());

        UsageTrace t = new UsageTrace.Collector().snapshot();
        ReviewReport full = new ReviewReport("√ ...", t);
        assertSame(t, full.usage());
    }

    @Test
    @DisplayName("评测聚合：五个 case 的 token 累加进 Tally，口径与评审报告一致")
    void eval聚合() {
        EvalService.Tally t = new EvalService.Tally();
        EvalService.CaseScore zero = new EvalService.CaseScore(1, 0, 0, 0, List.of());
        for (int i = 0; i < 5; i++) {
            UsageTrace.Collector c = new UsageTrace.Collector();
            c.record("主调用", "", 1000, 200, 100);
            c.record("补问", "m", 300, 50, 100);
            EvalService.accumulate(t, 1, zero, 500, 0, c.snapshot());
        }
        Map<String, Object> m = t.toMap();
        assertEquals(10, m.get("modelCalls"));          // 每 case 主调用 + 补问各一次
        assertEquals(6500L, m.get("promptTokens"));     // 5 × (1000+300)
        assertEquals(1250L, m.get("completionTokens")); // 5 × (200+50)
        assertEquals(7750L, m.get("totalTokens"));
        assertEquals(t.promptTokens + t.completionTokens, m.get("totalTokens"));
    }

    @Test
    @DisplayName("recordTokenUsage 把响应里的 token 真记进账本")
    void 采集落账() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        CodeReviewService.recordTokenUsage(c, "主调用", "", responseWith(900, 150), 7777);
        UsageTrace t = c.snapshot();
        assertEquals(1, t.calls());
        assertEquals(900L, t.promptTokens());
        assertEquals(150L, t.completionTokens());
        assertEquals(7777L, t.details().get(0).elapsedMs());
    }

    @Test
    @DisplayName("预算偏差：估算高于实际为负、低于实际为正；缺估算或缺 usage 时为 null，不猜数")
    void 预算偏差口径() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 1783, 52, 25090, 2035, 4096);   // 高估 252
        c.record("补问", "quote", 1000, 100, 1000, 900, 4096);   // 低估 100（-100 表示高估，正表示低估）
        c.record("旧格式", "", 500, 50, 1000);                   // 无估算字段
        UsageTrace t = c.snapshot();

        UsageTrace.Call high = t.details().get(0);
        assertEquals(-252L, high.promptEstimateError());
        assertEquals(Boolean.FALSE, high.contextLimitSuspected());

        UsageTrace.Call low = t.details().get(1);
        assertEquals(100L, low.promptEstimateError());
        assertEquals(Boolean.FALSE, low.contextLimitSuspected());

        UsageTrace.Call legacy = t.details().get(2);
        assertNull(legacy.estimatedPromptTokens());
        assertNull(legacy.promptEstimateError());
        assertNull(legacy.contextLimitSuspected());

        // 模型不返回 usage 时即便有估算也无法判断实际是否触顶
        c.record("无usage", "", 0, 0, 10, 1000, 4096);
        assertNull(c.snapshot().details().get(3).promptEstimateError());
        assertNull(c.snapshot().details().get(3).contextLimitSuspected());
    }

    @Test
    @DisplayName("上下文触顶标志：估算已达窗口，或实际 prompt+completion 达到窗口，都判为疑似触顶")
    void 上下文触顶标志() {
        UsageTrace.Call overEstimate = new UsageTrace.Call("主调用", "",
                100, 10, 1, 4096, 4096);
        assertEquals(Boolean.TRUE, overEstimate.contextLimitSuspected());
        assertEquals(-3996L, overEstimate.promptEstimateError());

        UsageTrace.Call actualOverflow = new UsageTrace.Call("主调用", "",
                4000, 200, 1, 3500, 4200);
        assertEquals(Boolean.TRUE, actualOverflow.contextLimitSuspected(),
                "估算没超但实际 prompt+completion 达到窗口，也必须标出来");

        UsageTrace.Call noWindow = new UsageTrace.Call("主调用", "", 4000, 200, 1, 3500, null);
        assertNull(noWindow.contextLimitSuspected());

        UsageTrace.Call missingUsage = new UsageTrace.Call("主调用", "", 0, 0, 1, 1000, 4096);
        assertNull(missingUsage.contextLimitSuspected());
    }

    @Test
    @DisplayName("预算字段进入 toMap；触顶时报告行追加警示且不污染意见解析")
    void 预算字段与报告行() {
        UsageTrace.Collector c = new UsageTrace.Collector();
        c.record("主调用", "", 1783, 52, 25090, 2035, 4096);
        c.record("补问", "quote", 4000, 200, 1000, 3000, 4096);
        UsageTrace t = c.snapshot();

        Map<String, Object> m = t.toMap();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ds = (List<Map<String, Object>>) m.get("details");
        assertEquals(2035, ds.get(0).get("estimatedPromptTokens"));
        assertEquals(-252L, ds.get(0).get("promptEstimateError"));
        assertEquals(4096, ds.get(0).get("contextWindow"));
        assertEquals(Boolean.FALSE, ds.get(0).get("contextLimitSuspected"));
        assertEquals(Boolean.TRUE, ds.get(1).get("contextLimitSuspected"));

        String line = t.summaryLine();
        assertTrue(line.startsWith("▸"));
        assertTrue(line.contains("有 1 次调用可能触及上下文窗口"));
        assertTrue(EvalService.parseReport(line).isEmpty(), "统计行不得被评分器当成意见");
    }
}
