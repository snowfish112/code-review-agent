package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 人工误报清单的持久化与幂等行为（纯本地，不出网）。 */
class FalsePositiveStoreTest {

    @TempDir
    Path dir;

    private FalsePositiveStore store(String name) {
        return new FalsePositiveStore(dir.resolve(name).toString());
    }

    @Test
    @DisplayName("标记幂等、key 是 16 位十六进制、撤销后不残留")
    void 标记与撤销() {
        FalsePositiveStore s = store("fp.json");
        assertEquals(0, s.list().size());
        FalsePositiveStore.Entry e = s.mark("R4", "InventoryService.java",
                "reserveSafely", "共享状态无同步 | 建议加锁");
        assertNotNull(e);
        assertTrue(e.key().matches("[a-f0-9]{16}"), "key 要能安全地放进 URL: " + e.key());
        assertEquals("R4", e.ruleId());

        FalsePositiveStore.Entry again = s.mark("R4", "InventoryService.java",
                "reserveSafely", "共享状态无同步 | 建议加锁");
        assertEquals(e.key(), again.key(), "重复点同一条不能写两条");
        assertEquals(1, s.list().size());
        assertEquals(1, s.stats().get("total"));

        assertTrue(s.unmark(e.key()));
        assertEquals(0, s.list().size());
        assertFalse(s.unmark(e.key()), "撤销不存在的 key 应返回 false 而不是抛异常");
    }

    @Test
    @DisplayName("落盘后新实例能读回；正文不同就是不同条目")
    void 持久化与不同正文() {
        Path f = dir.resolve("fp.json");
        new FalsePositiveStore(f.toString())
                .mark("R2", "A.java", "firstTier", "未检查 stock 是否为 null");
        FalsePositiveStore s = new FalsePositiveStore(f.toString());
        assertEquals(1, s.list().size());
        s.mark("R2", "A.java", "firstTier", "另一条措辞");
        assertEquals(2, s.list().size(), "措辞漂移按新键记，不做自动过滤所需的前提");
        assertTrue(Files.exists(f));
    }

    @Test
    @DisplayName("按规则汇总，供趋势页判断哪些规则最常被标误报")
    void 按规则统计() {
        FalsePositiveStore s = store("fp.json");
        s.mark("R4", "A.java", "m1", "意见一");
        s.mark("R4", "A.java", "m2", "意见二");
        s.mark("R1", "B.java", "m3", "意见三");
        @SuppressWarnings("unchecked")
        Map<String, Integer> byRule = (Map<String, Integer>) s.stats().get("byRule");
        assertEquals(3, s.stats().get("total"));
        assertEquals(2, byRule.get("R4"));
        assertEquals(1, byRule.get("R1"));
    }

    @Test
    @DisplayName("空正文拒绝写入；存储文件损坏时从空清单启动而不是崩掉")
    void 容错() throws Exception {
        Path f = dir.resolve("broken.json");
        Files.writeString(f, "{ 这不是 JSON");
        FalsePositiveStore s = new FalsePositiveStore(f.toString());
        assertEquals(0, s.list().size());
        assertNull(s.mark("R4", "A.java", "m", "   "), "空白正文不该污染清单");
        assertEquals(0, s.list().size());
    }

    @Test
    @DisplayName("双向标注：误报与确认属实构成内容准确率的分母，改判不新增条目")
    void 内容准确率分母() {
        FalsePositiveStore s = store("fp.json");
        assertNull(s.stats().get("contentAccuracy"), "一条都没核过时不能编出数字");

        FalsePositiveStore.Entry a = s.mark("R2", "A.java", "m1", "意见一", "fp");
        assertEquals("fp", a.verdict());
        assertEquals(0.0, s.stats().get("contentAccuracy"));
        assertEquals(1, s.stats().get("labeled"));

        FalsePositiveStore.Entry b = s.mark("R6", "B.java", "m2", "意见二", "ok");
        assertEquals("ok", b.verdict());
        assertEquals(0.5, s.stats().get("contentAccuracy"));
        assertEquals(1, s.stats().get("confirmed"));
        assertEquals(1, s.stats().get("falsePositives"));

        // 同一条改判：key 不变、条数不增、时间戳保留首次标注
        FalsePositiveStore.Entry flipped = s.mark("R2", "A.java", "m1", "意见一", "ok");
        assertEquals(a.key(), flipped.key());
        assertEquals(a.ts(), flipped.ts());
        assertEquals(2, s.list().size(), "改判覆盖原记录，不产生第二条");
        assertEquals(1.0, s.stats().get("contentAccuracy"));

        // 落盘后新实例读回仍是改判后的值
        assertEquals(1.0, new FalsePositiveStore(dir.resolve("fp.json").toString())
                .stats().get("contentAccuracy"));
    }

    @Test
    @DisplayName("旧格式清单（没有 verdict 列）按误报读回，不因加字段而失效")
    void 旧清单兼容() throws Exception {
        Path f = dir.resolve("legacy.json");
        Files.writeString(f, """
                {
                  "entries" : [ {
                    "key" : "0123456789abcdef",
                    "ruleId" : "R1",
                    "file" : "PricingService.java",
                    "method" : "computeFee",
                    "text" : "旧的误报原文",
                    "ts" : "2026-11-14T12:00:00Z"
                  } ]
                }
                """);
        FalsePositiveStore s = new FalsePositiveStore(f.toString());
        assertEquals(1, s.list().size());
        assertEquals("fp", s.list().get(0).verdict(), "旧记录一律按误报解释");
        assertEquals(0.0, s.stats().get("contentAccuracy"));
    }
}
