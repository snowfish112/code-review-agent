package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 忽略路径白名单的行为锁定。
 * 核心契约：默认全审（拿不准的路径一律保留），只有显式命中 glob 才忽略；
 * 被忽略的文件必须出现在 ignoredFiles 清单里（绝不静默消失）。
 */
class DiffIgnoreFilterTest {

    private static final String JAVA_BLOCK = """
            diff --git a/src/main/java/OrderService.java b/src/main/java/OrderService.java
            index 111..222 100644
            --- a/src/main/java/OrderService.java
            +++ b/src/main/java/OrderService.java
            @@ -1,3 +1,4 @@
            +int total = price / count;
            """;

    private static final String LOCK_BLOCK = """
            diff --git a/package-lock.json b/package-lock.json
            index 333..444 100644
            --- a/package-lock.json
            +++ b/package-lock.json
            @@ -1,2 +1,3 @@
            +  "lockfileVersion": 3,
            """;

    @Test
    @DisplayName("混合 diff：命中忽略规则的文件被剔除，其余保留")
    void 混合diff只保留白名单外文件() {
        DiffIgnoreFilter filter = new DiffIgnoreFilter(List.of("**/*-lock.json"));
        DiffIgnoreFilter.Result r = filter.filter(JAVA_BLOCK + LOCK_BLOCK);
        assertTrue(r.text().contains("OrderService.java"));
        assertFalse(r.text().contains("package-lock.json"));
        assertEquals(List.of("package-lock.json"), r.ignoredFiles());
        assertFalse(r.allIgnored());
    }

    @Test
    @DisplayName("全部文件命中：text 变空且 allIgnored=true，供上层显性报告")
    void 全部忽略时显性标记() {
        DiffIgnoreFilter filter = new DiffIgnoreFilter(List.of("**/*-lock.json"));
        DiffIgnoreFilter.Result r = filter.filter(LOCK_BLOCK);
        assertTrue(r.text().isBlank());
        assertTrue(r.allIgnored());
    }

    @Test
    @DisplayName("深层路径也命中：**/target/** 拦截构建产物")
    void 深层target路径命中() {
        String block = """
                diff --git a/app/target/classes/App.class b/app/target/classes/App.class
                index 555..666 100644
                Binary files differ
                """;
        DiffIgnoreFilter filter = new DiffIgnoreFilter(List.of("**/target/**", "**/*.min.js"));
        DiffIgnoreFilter.Result r = filter.filter(JAVA_BLOCK + block);
        assertFalse(r.text().contains("App.class"));
        assertEquals(List.of("app/target/classes/App.class"), r.ignoredFiles());
    }

    @Test
    @DisplayName("裸 diff（无 diff --git 头）：无法识别路径，默认保留")
    void 裸diff默认保留() {
        String raw = """
                --- a/foo.java
                +++ b/foo.java
                @@ -1 +1 @@
                -int a = 1;
                +int a = 2;
                """;
        DiffIgnoreFilter filter = new DiffIgnoreFilter(List.of("**/*-lock.json"));
        DiffIgnoreFilter.Result r = filter.filter(raw);
        assertEquals(raw, r.text());
        assertTrue(r.ignoredFiles().isEmpty());
    }

    @Test
    @DisplayName("未配置任何忽略规则：原样返回，零过滤")
    void 无规则时原样返回() {
        DiffIgnoreFilter filter = new DiffIgnoreFilter(List.of());
        DiffIgnoreFilter.Result r = filter.filter(JAVA_BLOCK + LOCK_BLOCK);
        assertEquals(JAVA_BLOCK + LOCK_BLOCK, r.text());
        assertTrue(r.ignoredFiles().isEmpty());
    }

    @Test
    @DisplayName("真实规则文件加载：rules.yml 的 ignore-paths 能构建出过滤器")
    void 规则文件可加载() throws Exception {
        DiffIgnoreFilter filter = new DiffIgnoreFilter(new RuleCatalog());
        // rules.yml 默认配置里包含 target/ 与 *-lock.json
        assertFalse(filter.filter(LOCK_BLOCK).text().contains("package-lock.json"));
        assertFalse(filter.filter(JAVA_BLOCK).text().isBlank());
    }
}
