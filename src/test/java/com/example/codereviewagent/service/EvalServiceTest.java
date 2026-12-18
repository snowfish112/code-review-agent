package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评测闭环的打分逻辑锁定（不含 LLM——那是端到端跑 /eval 的事）。
 * 核心契约：只认最终报告文本；命中 = 规则 ID + 文件 + 方法三要素；
 * √ 区命中算召回，△ 区命中算软召回，√ 区多余意见算误报。
 */
class EvalServiceTest {

    private final EvalService evalService = new EvalService(null);   // 打分逻辑不依赖 LLM 服务

    private static final String REPORT = """
            √ 已核实 2 条（引用的文件与方法均在 diff 中找到，严重度 P0×1、P1×1）
            [R3][P0] 文件:Calculator.java:2-4（AST 定位） | 方法:divide | 除零 | 除数未检查 | 加判空
            [R9][P1] 文件:LogScanner.java | 方法:scan | 性能 | 循环内编译正则 | 提到循环外

            × 已拒绝 1 条（引用的实体在 diff 中找不到，疑似编造，请勿采信，严重度 P0×1）
            [R7][P0] 文件:Ghost.java | 方法:haunt | 安全 | SQL 拼接 | 改参数化
            """;

    @Test
    @DisplayName("报告解析：分区归属正确，规则 ID 拆得出来")
    void 解析分区与规则ID() {
        List<EvalService.ParsedItem> items = EvalService.parseReport(REPORT);
        assertEquals(3, items.size());
        assertEquals("√", items.get(0).section());
        assertEquals("R3", items.get(0).ruleId());
        assertEquals("×", items.get(2).section());
    }

    @Test
    @DisplayName("打分：√ 命中算召回，未被埋雷解释的 √ 算误报，× 不影响召回")
    void 打分召回与误报() {
        List<EvalService.ParsedItem> items = EvalService.parseReport(REPORT);
        List<EvalService.Expectation> expected = List.of(
                new EvalService.Expectation("R3", "Calculator.java", "divide"));
        EvalService.CaseScore s = EvalService.score(items, expected);
        assertEquals(1, s.hits());
        assertEquals(0, s.softHits());
        assertEquals(1, s.falsePositives());   // LogScanner 那条不是埋雷
        assertEquals(List.of(), s.missed());
    }

    @Test
    @DisplayName("软召回：埋雷只出现在 △ 区时记 softHit，不记漏报")
    void 软召回不记漏报() {
        String report = """
                △ 未核实 1 条（未提及具体代码实体，程序无法核验，请自行判断，严重度 P0×1）
                [R5][P0] 文件:UserService.java | 方法:save | 异常 | 空 catch | 记录日志
                """;
        List<EvalService.Expectation> expected = List.of(
                new EvalService.Expectation("R5", "UserService.java", "save"));
        EvalService.CaseScore s = EvalService.score(EvalService.parseReport(report), expected);
        assertEquals(0, s.hits());
        assertEquals(1, s.softHits());
        assertEquals(List.of(), s.missed());
    }

    @Test
    @DisplayName("漏报：埋雷完全没报出时进入 missed 清单")
    void 漏报进missed() {
        EvalService.CaseScore s = EvalService.score(
                EvalService.parseReport("未发现明显问题"),
                List.of(new EvalService.Expectation("R3", "Calculator.java", "divide")));
        assertEquals(0, s.hits());
        assertEquals(List.of("R3 Calculator.java divide"), s.missed());
    }

    @Test
    @DisplayName("部分命中：规则+文件对、方法字段被写成类名 → partialHit，不记漏报、不算误报")
    void 部分命中不记漏报() {
        String report = """
                √ 已核实 1 条（引用的文件与方法均在 diff 中找到，严重度 P0×1）
                R5 [P0]src/main/java/UserService.java | UserService | 异常处理 | 空catch吞异常 | 记录日志
                """;
        EvalService.CaseScore s = EvalService.score(EvalService.parseReport(report),
                List.of(new EvalService.Expectation("R5", "UserService.java", "save")));
        assertEquals(0, s.hits());
        assertEquals(1, s.partialHits(), "方法字段写成类名 → 部分命中");
        assertEquals(0, s.falsePositives(), "被部分命中的意见不能同时算误报");
        assertEquals(List.of(), s.missed());
    }

    @Test
    @DisplayName("文件匹配宽容：模型丢了 .java 后缀也认（LogScanner 对上 LogScanner.java）")
    void 裸类名文件匹配() {
        String report = """
                △ 未核实 1 条（未提及具体代码实体，程序无法核验）
                R9[P1]性能 | LogScanner | 重复编译正则表达式 | 编译到循环外
                """;
        EvalService.CaseScore s = EvalService.score(EvalService.parseReport(report),
                List.of(new EvalService.Expectation("R9", "LogScanner.java", "scan")));
        assertEquals(1, s.partialHits());
        assertEquals(List.of(), s.missed());
    }

    @Test
    @DisplayName("拆条兜底：模型把 [R3] 写成 [3] 时规范化回 R3，整条意见不丢")
    void 缺R的规则ID规范化() {
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(
                "[3] Calculator.java:Calculator | divide:divide | 除零 | 检查除数是否为0");
        assertEquals(1, items.size());
        assertEquals("R3", items.get(0).ruleId());
        assertTrue(items.get(0).text().startsWith("[R3]"));
    }

    @Test
    @DisplayName("拆条兜底：模型把规则 ID 写成 [规则ID R7] / [规则ID 9] 时也能解析")
    void 规则ID标签形态可解析() {
        List<CodeReviewService.Item> items = CodeReviewService.parseItems("""
                [规则ID R7] UserDao.java:queryUser | 问题: SQL注入 | 建议: 参数化
                [规则ID 9] LogScanner.java | 方法:scan | 循环内编译正则
                """);
        assertEquals(2, items.size());
        assertEquals("R7", items.get(0).ruleId());
        assertEquals("R9", items.get(1).ruleId());
    }

    @Test
    @DisplayName("拆条兜底：模型写 [规则R3]（没写 ID、R 在括号内）时也能解析")
    void 规则短标签可解析() {
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(
                "[规则R3] 文件:OrderService.java | 方法:average | 除零与数值 | 检查除数是否为零");
        assertEquals(1, items.size());
        assertEquals("R3", items.get(0).ruleId());
    }

    @Test
    @DisplayName("拆条兜底：模型写 [Rule9]（英文标签）时，正确意见不再被整体透传算成漏报")
    void 英文Rule标签可解析() {
        // 真实回归：c05 某轮报出 "[Rule9] src/main/java/LogScanner.java | 方法:scan | ..."，
        // 内容完全正确，却因为拆不出条目被 buildReport 原样透传，评分器在 √ 区找不到规则 ID。
        List<CodeReviewService.Item> items = CodeReviewService.parseItems(
                "[Rule9] src/main/java/LogScanner.java | 方法:scan | 正则表达式在循环内重复编译 | 移到循环外");
        assertEquals(1, items.size());
        assertEquals("R9", items.get(0).ruleId());
        assertTrue(items.get(0).text().startsWith("[R9]"));
        // 同一份题另一轮写成全小写 [rule9]，两种都得认
        assertEquals("R9", CodeReviewService.parseItems(
                "[rule9] LogScanner.java | 方法:scan | 循环内编译正则").get(0).ruleId());

        List<EvalService.ParsedItem> parsed = EvalService.parseReport(
                "√ 已核实 1 条（严重度 P1×1）\n"
                        + "[R9][P1] LogScanner.java | 方法:scan | 循环内编译正则 | 移到循环外\n");
        assertEquals(1, parsed.size());
        assertEquals("√", parsed.get(0).section());
        assertEquals("R9", parsed.get(0).ruleId());
    }

    @Test
    @DisplayName("拆条兜底不误吞：普通编号列表（1. xxx）不是规则意见")
    void 编号列表不误吞() {
        assertTrue(CodeReviewService.parseItems("1. 缺少异常处理\n2. 存在SQL注入").isEmpty());
    }

    @Test
    @DisplayName("评测集可从 classpath 加载：8 个 case（stress 2 + real-repo 3 + hold-out 3），清单与目录必须一一对应")
    void 评测集可加载() {
        List<EvalService.Case> cases = evalService.loadCases();
        assertEquals(8, cases.size());
        for (EvalService.Case c : cases) {
            assertTrue(c.diff().contains("diff --git "), c.name() + " 缺 diff");
            assertTrue(!c.expectations().isEmpty(), c.name() + " 缺期望");
        }
        assertEquals("R2", cases.get(0).expectations().get(0).ruleId());
        // c08 是跨包压力用例：8 个雷（2026-11-13 补入 R6 findBySku），且含 c07 完全没测过的 R1/R4
        EvalService.Case inv = caseByName("c08-inventory-pr");
        assertEquals(8, inv.expectations().size());
        assertTrue(inv.expectations().stream().anyMatch(e -> e.ruleId().equals("R1")));
        assertTrue(inv.expectations().stream().anyMatch(e -> e.ruleId().equals("R4")));
        assertTrue(inv.expectations().stream().anyMatch(e ->
                e.ruleId().equals("R6") && e.method().equals("findBySku")), "R6 JDBC 泄漏雷应在列");
        // c09 是真实仓库泛化用例：独立成组，11 个雷，避免新题分数混进 stress 历史基线
        EvalService.Case repo = caseByName("c09-orderhub-repo");
        assertEquals("real-repo", repo.group());
        assertEquals(11, repo.expectations().size());
    }

    @Test
    @DisplayName("分组：stress / real-repo / hold-out 各归各的，互不混账")
    void 分组解析() {
        List<EvalService.Case> cases = evalService.loadCases();
        assertEquals(0, cases.stream().filter(c -> c.group().equals("baseline")).count());
        assertEquals(2, cases.stream().filter(c -> c.group().equals("stress")).count());
        assertEquals(3, cases.stream().filter(c -> c.group().equals("real-repo")).count());
        assertEquals(3, cases.stream().filter(c -> c.group().equals("hold-out")).count());
        assertEquals("stress", stressCase().group());
        assertEquals("stress", caseByName("c08-inventory-pr").group());
    }

    @Test
    @DisplayName("按分组跑：未知分组直接拒绝，不触发模型调用")
    void 未知分组被拒() {
        var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> evalService.runAll("no-such-group"));
        assertTrue(ex.getMessage().contains("no-such-group"));
    }

    @Test
    @DisplayName("压力用例规模：2 个文件、15+ 方法、9 个雷，明显大于已退役的小用例")
    void 压力用例规模() {
        EvalService.Case stress = stressCase();
        assertEquals(9, stress.expectations().size());
        assertEquals(2, stress.diff().split("diff --git ").length - 1, "两个文件");
        assertTrue(stress.diff().split("\\R").length > 90, "真实规模 diff");
        int methods = CodeReviewService.countAddedMethods(stress.diff());
        assertTrue(methods >= 15, "至少 15 个方法，实际 " + methods);
    }

    @Test
    @DisplayName("压力用例有效性：8 个雷的方法体都能切出来，且都能通过自己那条规则的签名门")
    void 压力用例的雷不会被自家引擎误杀() {
        EvalService.Case stress = stressCase();
        var bodies = MethodBodies.of(stress.diff());
        var names = CodeReviewService.addedMethodNames(stress.diff());
        for (EvalService.Expectation e : stress.expectations()) {
            assertTrue(names.contains(e.method()), "方法声明没被识别: " + e.method());
            String body = bodies.get(e.method());
            assertTrue(body != null && !body.isBlank(), "方法体没切出来: " + e.method());
            assertTrue(CommentVerifier.signatureApplies(e.ruleId(), body),
                    e.ruleId() + " 的签名门会误杀 " + e.method());
        }
    }

    @Test
    @DisplayName("第二份压力用例有效性：c08 的 8 个雷都能切出方法体并通过自己的签名门")
    void 第二份压力用例的雷不会被自家引擎误杀() {
        EvalService.Case stress = caseByName("c08-inventory-pr");
        var bodies = MethodBodies.of(stress.diff());
        var names = CodeReviewService.addedMethodNames(stress.diff());
        assertEquals(8, stress.expectations().size());
        for (EvalService.Expectation e : stress.expectations()) {
            assertTrue(names.contains(e.method()), "方法声明没被识别: " + e.method());
            String body = bodies.get(e.method());
            assertTrue(body != null && !body.isBlank(), "方法体没切出来: " + e.method());
            assertTrue(CommentVerifier.signatureApplies(e.ruleId(), body),
                    e.ruleId() + " 的签名门会误杀 " + e.method());
        }
    }

    @Test
    @DisplayName("两份压力用例形态必须不同：复制 c07 验证不了可迁移性")
    void 压力用例形态互异() {
        EvalService.Case c07 = caseByName("c07-large-pr");
        EvalService.Case c08 = caseByName("c08-inventory-pr");

        assertEquals(3, c08.diff().split("diff --git ").length - 1, "c08 是 3 个文件");
        assertTrue(CodeReviewService.countAddedMethods(c08.diff()) >= 20, "c08 至少 20 个方法");

        Set<String> c07Rules = c07.expectations().stream()
                .map(EvalService.Expectation::ruleId).collect(Collectors.toSet());
        Set<String> c08Rules = c08.expectations().stream()
                .map(EvalService.Expectation::ruleId).collect(Collectors.toSet());
        assertTrue(c08Rules.contains("R1") && c08Rules.contains("R4"),
                "c08 必须含 c07 完全没测过的 R1/R4");
        assertFalse(c07Rules.containsAll(c08Rules), "规则分布不能只是 c07 的子集");

        // 雷靠后才测得到「补问上限 6 + 可疑度排序」的截断效应
        List<String> methods = CodeReviewService.addedMethodNames(c08.diff());
        int half = methods.size() / 2;
        long lateMines = c08.expectations().stream()
                .filter(e -> methods.indexOf(e.method()) >= half).count();
        assertTrue(lateMines >= c08.expectations().size() / 2,
                "至少一半的雷应排在方法列表后半段，实际 " + lateMines);
    }

    private EvalService.Case caseByName(String name) {
        return evalService.loadCases().stream()
                .filter(c -> c.name().equals(name))
                .findFirst().orElseThrow();
    }

    @Test
    @DisplayName("手动评审存匹配评测用例：换行/行尾空白差异不算不同，随便贴的 diff 不硬算召回")
    void 手动评审匹配评测用例() {
        String c08 = caseByName("c08-inventory-pr").diff();
        assertEquals("c08-inventory-pr", evalService.matchCase(c08).name(), "原样提交必须匹配");
        // 前端 textarea 可能被浏览器把 \n 变成 \r\n、末尾多一个空行
        assertEquals("c08-inventory-pr",
                evalService.matchCase(c08.replace("\n", "\r\n") + "\n\n").name());
        // 手动 diff 绝大多数不等于任何用例——必须返回 null，而不是抓个最像的硬算分数
        assertNull(evalService.matchCase("diff --git a/A.java b/A.java\n+++ b/A.java\n+ void f() {}"));
        assertNull(evalService.matchCase(null));
    }

    @Test
    @DisplayName("复制粘贴损耗不影响匹配：行尾空格被 trim、空行被压缩，仍认得出是同一道题")
    void 复制粘贴后的diff仍匹配() {
        String c07 = caseByName("c07-large-pr").diff();
        // 编辑器保存时 trim trailing spaces：diff 里的空上下文行（一个空格）会变成空行，
        // 代码行的行尾空格也会消失——语义完全没变，匹配不能因此失败。
        String pasted = c07.replace("\r\n", "\n").lines()
                .map(String::stripTrailing)
                .reduce("", (a, b) -> a + b + "\n");
        assertEquals("c07-large-pr", evalService.matchCase(pasted).name());
        // 空行整片删掉也要认
        String noBlank = c07.replace("\r\n", "\n").lines()
                .filter(l -> !l.isBlank())
                .reduce("", (a, b) -> a + b + "\n");
        assertEquals("c07-large-pr", evalService.matchCase(noBlank).name());
    }

    @Test
    @DisplayName("近似命中只做提示不给分：改掉一行仍能认出最像的用例，但不等于相等")
    void 近似用例只提示不打分() {
        String c07 = caseByName("c07-large-pr").diff();
        String[] lines = c07.split("\n");
        lines[lines.length / 2] = "+    // 手动改掉一行";
        String edited = String.join("\n", lines);
        assertNull(evalService.matchCase(edited), "字面不等就不是匹配，不能凭相似度打分");
        assertEquals("c07-large-pr", evalService.nearCase(edited).name(), "但要说得出'你贴的是这道题'");
        assertNull(evalService.nearCase("diff --git a/A.java b/A.java\n+++ b/A.java\n+ void f() {}"));
    }

    @Test
    @DisplayName("归一化稳定：同一份 diff 的行尾空白差异必须收缩到同一个指纹")
    void 归一化指纹稳定() {
        String a = "a\nb  \n\nc";
        String b = "a\r\nb\r\nc\r\n";
        assertEquals(EvalService.normalizeDiff(a), EvalService.normalizeDiff(b));
        assertEquals(EvalService.hash(EvalService.normalizeDiff(a)),
                EvalService.hash(EvalService.normalizeDiff(b)));
    }

    @Test
    @DisplayName("方法名带标识符边界：reserveSafely 不能蹭中期望里的 reserve")
    void 方法名边界() {
        String report = "√ 已核实 1 条（严重度 P0×1）\n"
                + "[R4][P0] 文件:InventoryService.java | 方法:reserveSafely"
                + " | 共享状态无同步 | 使用同步机制\n";
        EvalService.CaseScore s = EvalService.score(EvalService.parseReport(report),
                List.of(new EvalService.Expectation("R4", "InventoryService.java", "reserve")));
        assertEquals(0, s.hits(), "更长的方法名不能被前缀包含当成命中");
        // 只有这一条意见时它落进「规则+文件对、方法字段漂移」的部分命中档（单列、不混进 recall）。
        // 完整评测里 11 个真雷都在时，这条会留在 √ 区被算成 falsePositive——
        // 见 FalsePositiveRegressionTest 的 13 条复现，那才是精度虚高的真实路径。
        assertEquals(1, s.partialHits(), "方法名边界生效后不能再算完整命中");
        assertTrue(EvalService.methodMentioned("方法:reserve | 问题 | 建议", "reserve"));
        assertFalse(EvalService.methodMentioned("方法:reserveSafely | 问题 | 建议", "reserve"));
    }

    @Test
    @DisplayName("疑似幻觉拦截率：只算被门拒的占比，零意见时为 0 而不是 NaN")
    void 疑似幻觉拦截率() {
        assertEquals(0.25, EvalService.suspectedHallucinationRate(3, 1), 1e-9);
        assertEquals(0.0, EvalService.suspectedHallucinationRate(0, 0), 1e-9);
        assertEquals(1.0, EvalService.suspectedHallucinationRate(0, 2), 1e-9);
    }

    @Test
    void locationFieldsDoNotSearchOpinionBody() {
        var expectation = new EvalService.Expectation("R4", "src/Inventory.java", "reserve");
        for (String row : List.of(
                "文件:Inventory.java | 方法:reserveSafely | reserve",
                "文件:Inventory.java | 分析 reserve",
                "文件:Other.java | 方法:reserve | Inventory.java",
                "文件:other/Inventory.java | 方法:reserve")) {
            assertEquals(0, EvalService.score(EvalService.parseReport("√ section\n[R4] " + row),
                    List.of(expectation)).hits());
        }
        for (String row : List.of("文件:b/src/Inventory.java:12 | 方法:reserve", "Inventory.java | reserve")) {
            var score = EvalService.score(EvalService.parseReport("√ section\n[R4] " + row),
                    List.of(expectation));
            assertEquals(1, score.hits());
            assertEquals(row.startsWith("文件") ? "strictFields" : "compatibilityFallback",
                    score.itemScores().get(0).matchMode());
        }
    }

    private EvalService.Case stressCase() {
        return caseByName("c07-large-pr");
    }
}
