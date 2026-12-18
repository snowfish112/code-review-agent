package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 严重度分级（确定性推导自规则类别，不让模型自评）的行为锁定。
 * 核心契约：P0 缺陷/安全 < P1 性能 < P2 可维护性；标签插在规则 ID 之后，
 * 打标后的行必须还能被 ITEM_HEAD 解析——否则评测打分和校验链会静默失效。
 */
class RuleSeverityTest {

    @Test
    @DisplayName("rules.yml 的 severity 正确加载：缺陷/安全 P0、性能 P1、可维护性 P2")
    void 规则文件严重度映射() throws IOException {
        RuleCatalog rules = new RuleCatalog();
        assertEquals("P0", rules.severityOf("R3"));   // 除零 → 缺陷
        assertEquals("P0", rules.severityOf("R7"));   // 注入 → 安全
        assertEquals("P1", rules.severityOf("R9"));   // 性能
        assertEquals("P2", rules.severityOf("R8"));   // 可维护性
    }

    @Test
    @DisplayName("未知规则 ID：宁可低报为 P2，不夸大")
    void 未知规则降级P2() throws IOException {
        assertEquals("P2", new RuleCatalog().severityOf("R99"));
    }

    @Test
    @DisplayName("排序权重：P0 < P1 < P2 < 未知")
    void 排序权重() {
        assertTrue(CodeReviewService.severityOrder("P0") < CodeReviewService.severityOrder("P1"));
        assertTrue(CodeReviewService.severityOrder("P1") < CodeReviewService.severityOrder("P2"));
        assertTrue(CodeReviewService.severityOrder("P2") < CodeReviewService.severityOrder("P9"));
    }

    @Test
    @DisplayName("打标位置：插在规则 ID 之后，且打标后的行仍可被 ITEM_HEAD 解析")
    void 打标不破坏解析契约() {
        String tagged = CodeReviewService.tagSeverity(
                "[R3] 文件:Calculator.java | 方法:divide | 除零 | 除数未检查 | 加判空", "P0");
        assertEquals("[R3][P0] 文件:Calculator.java | 方法:divide | 除零 | 除数未检查 | 加判空", tagged);
        // 打标后的行必须还能拆出规则 ID——这是校验链与评测打分的共同前提
        assertTrue(CodeReviewService.ITEM_HEAD.matcher(tagged).find());
        // 模型的加粗形态同样不破坏
        String bold = CodeReviewService.tagSeverity(
                "[**R3**] 文件:Calculator.java | 方法:divide | 除零 | 错 | 改", "P0");
        assertTrue(CodeReviewService.ITEM_HEAD.matcher(bold).find());
    }
}
