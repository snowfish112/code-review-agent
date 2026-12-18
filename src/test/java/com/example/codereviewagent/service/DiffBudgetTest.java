package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 上下文预算与裁剪的离线锁定（B8：预算数字与截断告知必须一致）。 */
class DiffBudgetTest {

    @Test
    @DisplayName("预算单一真相源：diff 预算 = 窗口 - 输出预留 - 提示词开销")
    void 预算算术() {
        assertEquals(4096, DiffBudget.NUM_CTX);
        assertEquals(768, DiffBudget.OUTPUT_RESERVE);
        assertEquals(620, DiffBudget.PROMPT_OVERHEAD);
        assertEquals(2708, DiffBudget.DIFF_TOKEN_BUDGET);
        assertEquals(DiffBudget.NUM_CTX - DiffBudget.OUTPUT_RESERVE - DiffBudget.PROMPT_OVERHEAD,
                DiffBudget.DIFF_TOKEN_BUDGET);
    }

    @Test
    @DisplayName("token 估算：CJK 按 1/字，ASCII 按 0.3/字符向上取整，空值与 null 为 0")
    void token估算() {
        assertEquals(0, DiffBudget.estimateTokens(null));
        assertEquals(0, DiffBudget.estimateTokens(""));
        assertEquals(2, DiffBudget.estimateTokens("中文"));
        assertEquals(2, DiffBudget.estimateTokens("abcd"));   // ceil(4 * 0.3) = 2
        assertTrue(DiffBudget.estimateTokens("中文abc") > DiffBudget.estimateTokens("abc"));
    }

    @Test
    @DisplayName("小 diff 完整保留，不产生截断说明或警告")
    void 小diff不截断() {
        String diff = "diff --git a/A.java b/A.java\n+class A {}\n";
        DiffBudget.FittedDiff fitted = DiffBudget.fitDiff(diff, DiffBudget.MAX_FILES);
        assertTrue(fitted.text().startsWith(diff));
        assertEquals("", fitted.modelNote());
        assertEquals("", fitted.userWarning());
    }

    @Test
    @DisplayName("文件数超限：保留前 N 个文件，说明与用户警告都写清不覆盖其余变更")
    void 文件数超限() {
        String diff = "diff --git a/A.java b/A.java\n+class A {}\n"
                + "diff --git a/B.java b/B.java\n+class B {}\n";
        DiffBudget.FittedDiff fitted = DiffBudget.fitDiff(diff, 1);
        assertTrue(fitted.text().contains("A.java"));
        assertFalse(fitted.text().contains("B.java"));
        assertTrue(fitted.modelNote().contains("只包含前 1/2 个文件"));
        assertTrue(fitted.userWarning().contains("4096 token"));
        assertTrue(fitted.userWarning().contains(DiffBudget.DIFF_TOKEN_BUDGET + " token"));
        assertTrue(fitted.userWarning().contains("只包含前 1/2 个文件"));
    }

    @Test
    @DisplayName("单文件超预算：只保留前半部分并明说截断，不假装完整")
    void 单文件截断() {
        StringBuilder sb = new StringBuilder("diff --git a/Big.java b/Big.java\n");
        for (int i = 0; i < 3000; i++) sb.append("+line ").append(i).append(" xxxxxxxxxxxxxxxxxxxx\n");
        DiffBudget.FittedDiff fitted = DiffBudget.fitDiff(sb.toString(), DiffBudget.MAX_FILES);
        assertFalse(fitted.text().isBlank());
        assertTrue(DiffBudget.estimateTokens(fitted.text()) <= DiffBudget.DIFF_TOKEN_BUDGET);
        assertTrue(fitted.modelNote().contains("第 1 个文件的前半部分"));
        assertTrue(fitted.userWarning().contains("只包含第 1 个文件的前半部分"));
    }
}
