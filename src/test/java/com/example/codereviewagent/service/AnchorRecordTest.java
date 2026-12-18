package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沉淀锚定（anchorAndRecord）的回归测试——「采纳反馈里为什么没有 R2」的根因修复。
 * <p>
 * 2026-11-13 实测两个漏记洞：
 * <ul>
 *   <li><b>标签吞噬</b>：LOC 字符类含 []，模型输出不带「文件:」前缀、路径紧跟
 *       [R2][P0] 严重度标签时，贪婪匹配把标签吞进文件名 → diffPath endsWith 落空 →
 *       整轮静默漏记（R2·findName 真阳性就是这样消失的）；</li>
 *   <li><b>锚点只在新增行</b>：catch 内部只改一行时方法声明行是上下文
 *       （R5·process 行 18±2 全不在新增行表），snippetFor 返回 null → 漏记。</li>
 * </ul>
 */
class AnchorRecordTest {

    @TempDir
    Path repo;

    private static final Map<String, Map<Integer, String>> ADDED = Map.of(
            "src/main/java/com/demo/UserService.java",
            Map.of(9, "        return user.getName(); // 未判空，user 为 null 时 NPE"),
            "src/main/java/com/demo/BatchProcessor.java",
            Map.of(22, "            LOG.warning(\"非法数字输入: \" + input);"));

    @Test
    @DisplayName("标签吞噬修复：[R2][P0] 前缀紧跟路径时剥掉标签，正常沉淀")
    void 标签前缀不吞噬文件名() {
        List<ReviewHistoryService.Entry> records = new ArrayList<>();
        CodeReviewService.anchorAndRecord("R2",
                "[R2][P0]src/main/java/com/demo/UserService.java:8-10（AST 定位）"
                        + " | 方法:findName | user 为 null 时 NPE | 增加空值检查",
                repo.toString(), ADDED, records);
        assertEquals(1, records.size(), "标签前缀不得吞掉文件名导致漏记");
        ReviewHistoryService.Entry e = records.get(0);
        assertEquals("src/main/java/com/demo/UserService.java", e.file());
        assertEquals(8, e.line());
        assertEquals("R2", e.ruleId());
        assertTrue(e.snippet().contains("user.getName"), "应锚到新增行 9 的 NPE 行: " + e.snippet());
    }

    @Test
    @DisplayName("锚点回退：意见行不在新增行表里时，读磁盘现行文件兜底（R5·process 实测）")
    void 锚不到新增行回退磁盘() throws Exception {
        Path f = repo.resolve("src/main/java/com/demo/BatchProcessor.java");
        Files.createDirectories(f.getParent());
        Files.writeString(f, """
                package com.demo;

                import java.util.logging.Logger;
                import java.util.regex.Pattern;

                public class BatchProcessor {
                    private static final Logger LOG = Logger.getLogger(BatchProcessor.class.getName());
                    private static final Pattern WORD = Pattern.compile("[a-z]+");

                    public int countWords(String[] lines) {
                        int total = 0;
                        for (String line : lines) {
                            total += WORD.split(line).length;
                        }
                        return total;
                    }

                    public void process(String input) {
                        try {
                            Integer.parseInt(input);
                        } catch (NumberFormatException e) {
                            LOG.warning("bad: " + input);
                        }
                    }
                }
                """);
        List<ReviewHistoryService.Entry> records = new ArrayList<>();
        // 行 18（process 声明）±2 全不在新增行表（新增行只有 22）
        CodeReviewService.anchorAndRecord("R5",
                "[R5][P0]文件:BatchProcessor.java:18-24（AST 定位） | 方法:process"
                        + " | 异常处理 | 记录日志或重新抛出",
                repo.toString(), ADDED, records);
        assertEquals(1, records.size(), "磁盘回退必须兜住，不得漏记");
        // 沉淀现在存「方法体原文」而不是方法声明行（采纳判定要能感知方法体被改）。
        // 这行 Integer.parseInt 不在新增行表里，只可能来自磁盘回退，仍能证明回退生效。
        assertTrue(records.get(0).snippet().contains("Integer.parseInt(input)"),
                "应锚到现行文件里 process 的方法体: " + records.get(0).snippet());
    }

    @Test
    @DisplayName("带「文件:」前缀的旧形态不受标签剥离影响，行为不变")
    void 文件前缀形态不受影响() {
        List<ReviewHistoryService.Entry> records = new ArrayList<>();
        CodeReviewService.anchorAndRecord("R7",
                "[R7][P0]文件:UserService.java:8-10（AST 定位） | 方法:findName | SQL 拼接 | 改 PreparedStatement",
                repo.toString(), ADDED, records);
        assertEquals(1, records.size());
        assertEquals("src/main/java/com/demo/UserService.java", records.get(0).file());
    }

    @Test
    @DisplayName("文件不在 diff 里：不硬记（宁缺毋错），只留诊断日志")
    void 文件不在diff不记录() {
        List<ReviewHistoryService.Entry> records = new ArrayList<>();
        CodeReviewService.anchorAndRecord("R2",
                "[R2][P0]NotInDiff.java:3 | 边界空值 | 增加判空",
                repo.toString(), ADDED, records);
        assertEquals(0, records.size());
    }
}
