package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * format=json 时代的意见解析：模型只产出结构化 JSON（解码期约束），解析层负责把字段
 * 渲染成规范行文本——下游校验门/LOC 定位/去重键全部长在行文本上，一行不动。
 * <p>
 * 这里锁四件事：
 * <ol>
 *   <li>合法 JSON → 规范行（规则/严重度/文件/方法四段齐全，与旧文本格式兼容）；</li>
 *   <li>字段缺失/脏值（rule 写 "7"、method 带 "()"、severity 乱写）→ 归一或安全降级；</li>
 *   <li>空 items 是合法输入（= "未发现明显问题"），返回空表而不是回退；</li>
 *   <li>不是 JSON 时回退旧的逐行文本解析——异常路径兜底，旧评测夹具不受影响。</li>
 * </ol>
 */
class JsonOutputParseTest {

    @Test
    @DisplayName("合法 JSON → 规范行：不含严重度（由规则表统一推导，tagSeverity 负责插入），ruleId 归一为 R7")
    void 合法Json渲染成规范行() {
        String body = "{\"items\":[{\"rule\":\"R7\",\"severity\":\"P0\",\"file\":\"StockDao.java\","
                + "\"method\":\"findBySku\",\"problem\":\"SQL拼接\",\"advice\":\"改用PreparedStatement\"}]}";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertEquals("R7", items.get(0).ruleId());
        String text = items.get(0).text();
        // 严重度不进文本：buildReport 的 tagSeverity 会按规则表插入 [Pn]，
        // 渲染器再写一份就是 [P0][P0] 重影（实测抓过）。
        assertTrue(text.startsWith("[R7] "), "规则头: " + text);
        assertTrue(!text.contains("[P0]"), "严重度不能出现在渲染文本里: " + text);
        assertTrue(text.contains("文件:StockDao.java"), text);
        assertTrue(text.contains("方法:findBySku"), text);
        assertTrue(text.contains("SQL拼接"), text);
        assertTrue(text.contains("改用PreparedStatement"), text);
        // tagSeverity 插入后正好是规范格式，不重影
        assertEquals("[R7][P0] 文件:StockDao.java | 方法:findBySku | SQL拼接 | 改用PreparedStatement",
                CodeReviewService.tagSeverity(text, "P0"));
    }

    @Test
    @DisplayName("字段脏值归一：rule=\"7\" → R7，method=\"find()\" → find，severity 乱写不渲染")
    void 字段脏值归一() {
        String body = "{\"items\":[{\"rule\":\"7\",\"severity\":\"highest\",\"file\":\"Dao.java\","
                + "\"method\":\"Order.find()\",\"problem\":\"问题\",\"advice\":\"建议\"}]}";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertEquals("R7", items.get(0).ruleId());
        String text = items.get(0).text();
        assertTrue(text.contains("[R7]"), text);
        assertTrue(!text.contains("HIGHEST") && !text.contains("highest"), "非法严重度不能进文本: " + text);
        assertTrue(text.contains("方法:find"), "method 去掉括号与类名前缀: " + text);
    }

    @Test
    @DisplayName("rule 抽不出数字 → ruleId 为 null，正文不带规则头但其余字段保留")
    void 规则缺失时降级() {
        String body = "{\"items\":[{\"rule\":\"\",\"file\":\"A.java\",\"method\":\"m\","
                + "\"problem\":\"问题\",\"advice\":\"建议\"}]}";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertNull(items.get(0).ruleId());
        assertTrue(items.get(0).text().contains("文件:A.java"));
    }

    @Test
    @DisplayName("method 缺失（类级问题）→ 不渲染方法段，门的作用域档位自行处理")
    void 方法缺失不渲染方法段() {
        String body = "{\"items\":[{\"rule\":\"R4\",\"severity\":\"P1\",\"file\":\"Cache.java\","
                + "\"problem\":\"缓存未加锁\",\"advice\":\"加同步\"}]}";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertTrue(!items.get(0).text().contains("方法:"), items.get(0).text());
    }

    @Test
    @DisplayName("空 items 是合法输入：返回空表（=未发现明显问题），绝不回退文本解析")
    void 空Items返回空表() {
        List<CodeReviewService.Item> items = CodeReviewService.parseItems("{\"items\":[]}");
        assertEquals(0, items.size());
        assertTrue(CodeReviewService.isEmptyJsonItems("{\"items\":[]}"));
    }

    @Test
    @DisplayName("markdown 代码块包裹的 JSON 也能解析")
    void 代码块包裹的Json可解析() {
        String body = "```json\n{\"items\":[{\"rule\":\"R5\",\"file\":\"A.java\",\"method\":\"m\","
                + "\"problem\":\"空catch\",\"advice\":\"记日志\"}]}\n```";
        assertEquals(1, CodeReviewService.parseItems(body).size());
    }

    @Test
    @DisplayName("不是 JSON → 回退旧文本解析，旧格式能力不丢")
    void 非Json回退文本解析() {
        String body = "[R7][P0]StockDao.java | 方法:findBySku | SQL注入 | 改用PreparedStatement";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertEquals("R7", items.get(0).ruleId());
        // 含大括号但不是意见 JSON 的文本同样回退（对象里没有 items 数组）
        String braces = "看看 {status: 3} 这种魔法值 → 归入 R8";
        assertTrue(CodeReviewService.parseJsonItems(braces) == null);
    }

    @Test
    @DisplayName("提示词不许再有字面逃生门：这是 c08 从 7 条掉到 3 条的真正原因，不是 JSON 载体")
    void 提示词没有字面逃生门() {
        String task = CodeReviewService.reviewTaskText("R7=SQL注入");
        // schema 里当然有 items 数组，但"没有问题时输出 {"items":[]}" 这句是给模型的出口暗号，
        // D 组实验证明它会让 7B 直接沉默；JSON 迁移时那句曾被顺手写回来，必须永久锁死
        assertTrue(!task.contains("没有问题时输出"), task);
        assertTrue(!task.contains("{\"items\":[]}"), task);
        String hint = CodeReviewService.supplementHint("findBySku");
        assertTrue(!hint.contains("确实没有问题"), hint);
        assertTrue(!hint.contains("{\"items\":[]}"), hint);
        // 范围约束本身要保留：补问只许评这一个方法，否则 7B 会把别的方法搬过来凑答案
        assertTrue(hint.contains("findBySku"), hint);
    }

    @Test
    @DisplayName("空壳条目（problem/advice 全空）丢弃，不渲染成 (未描述问题) 的噪音")
    void 空壳条目丢弃() {
        String body = "{\"items\":[{\"rule\":\"R8\",\"file\":\"A.java\",\"method\":\"m\"},"
                + "{\"rule\":\"R3\",\"file\":\"B.java\",\"method\":\"d\",\"problem\":\"除零\",\"advice\":\"判零\"}]}";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(body);
        assertEquals(1, items.size());
        assertEquals("R3", items.get(0).ruleId());
    }

    @Test
    @DisplayName("裸数组也能解析：[] 视作空表，[{...}] 正常渲染，不再静默回退成零条")
    void 裸数组兜底() {
        // 11-14 晚 c08 补问 computeFee 直接吐了 []（没写 items 包装），
        // 旧逻辑判"这不是 JSON"→ 回退文本解析 → 零条，一条意见静默消失
        assertTrue(CodeReviewService.isEmptyJsonItems("[]"));
        String arr = "[{\"rule\":\"R4\",\"file\":\"StockService.java\",\"method\":\"reserve\","
                + "\"problem\":\"共享状态无同步\",\"advice\":\"加锁\"}]";
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(arr);
        assertEquals(1, items.size());
        assertEquals("R4", items.get(0).ruleId());
        assertTrue(items.get(0).text().contains("方法:reserve"), items.get(0).text());
        // 非 JSON 的方括号文本仍走文本回退（不能把任意 [..] 当数组）
        assertNull(CodeReviewService.parseJsonItems("[R7][P0]StockDao.java | 方法:findBySku"));
    }
}
