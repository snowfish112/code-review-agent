package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补漏采样的两段纯逻辑锁定：方法数估算、两次采样并集去重。
 * <p>
 * 背景：c06 一个 diff 里 5 个方法，7B 只报了 3 个——"找到一个就收工"。
 * 触发补采样的条件是确定性的（新增方法数 > 已报条目数），合并方式也是确定性的（规则+文件去重），
 * 这两段不依赖模型，必须能用单测锁死。
 */
class CodeReviewSamplingTest {

    /** c06 已从评测集退役；这份 diff 只作方法切片 / 确定性直报等单测的夹具，不参与 /eval。 */
    private static String c06Diff() throws Exception {
        try (var in = CodeReviewSamplingTest.class
                .getResourceAsStream("/fixtures/c06-diff.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String c07Diff() throws Exception {
        try (var in = CodeReviewSamplingTest.class
                .getResourceAsStream("/eval/cases/c07-large-pr/diff.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String c08Diff() throws Exception {
        try (var in = CodeReviewSamplingTest.class
                .getResourceAsStream("/eval/cases/c08-inventory-pr/diff.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("c06 的 diff 被算作 5 个方法——只有算对了，补漏采样的触发条件才成立")
    void c06方法数为5() throws Exception {
        assertEquals(5, CodeReviewService.countAddedMethods(c06Diff()));
    }

    @Test
    @DisplayName("语句行不算方法：赋值、return、带分号的行一律排除")
    void 语句行不计数() {
        String diff = """
                diff --git a/A.java b/A.java
                +++ b/A.java
                +    int x = 1;
                +    return a / b;
                +    if (a > 0) {
                +    void realMethod(int a) {
                """;
        assertEquals(1, CodeReviewService.countAddedMethods(diff));
    }

    @Test
    @DisplayName("同名方法重复出现只算一个")
    void 同名方法去重() {
        String diff = """
                +    void a() {
                +    void a() {
                """;
        assertEquals(1, CodeReviewService.countAddedMethods(diff));
    }

    @Test
    @DisplayName("并集去重：同规则同文件同方法只留第一次的，不同方法/不同规则照收")
    void 并集按规则文件方法去重() {
        List<CodeReviewService.Item> first = List.of(
                new CodeReviewService.Item("R7", "[R7] 文件:OrderService.java | 方法:findByUser | SQL注入 | 拼接 | 参数化"));
        List<CodeReviewService.Item> second = List.of(
                // 同规则 + 同文件 + 同方法，只是换了措辞 → 丢弃，否则报告变重影
                new CodeReviewService.Item("R7", "[R7] 文件:OrderService.java | 方法:findByUser | SQL注入 | 换种说法 | 参数化"),
                // 同规则同文件但方法不同 → 是两个方法各自的缺陷，必须保留
                new CodeReviewService.Item("R7", "[R7] 文件:OrderService.java | 方法:printTop | SQL注入 | 另一个方法 | 参数化"),
                // 新规则 → 保留
                new CodeReviewService.Item("R3", "[R3] 文件:OrderService.java | 方法:average | 除零 | 未判零"));
        List<CodeReviewService.Item> merged = CodeReviewService.mergeByRuleAndFile(first, second);
        assertEquals(3, merged.size());
        assertEquals("R7", merged.get(1).ruleId());
        assertEquals("R3", merged.get(2).ruleId());
    }

    @Test
    @DisplayName("两个采样完全重叠：不产生重复条目")
    void 完全重叠不重复() {
        CodeReviewService.Item a = new CodeReviewService.Item(
                "R3", "[R3] 文件:A.java | divide | 除零 | x | y");
        assertEquals(1, CodeReviewService.mergeByRuleAndFile(List.of(a), List.of(a)).size());
    }

    @Test
    @DisplayName("补漏点名的依据：c06 只报了 findByUser 一条 → 其余 4 个方法被列出来")
    void 未覆盖方法被算出() throws Exception {
        List<CodeReviewService.Item> items = List.of(new CodeReviewService.Item(
                "R7", "[R7] 文件:OrderService.java | 方法:findByUser | SQL注入 | 拼接 | 参数化"));
        assertEquals(List.of("printTop", "average", "matchTags", "canShip"),
                CodeReviewService.uncoveredMethods(c06Diff(), items, null));
    }

    @Test
    @DisplayName("单方法 diff 不触发补漏：没有\"漏了哪个方法\"这回事")
    void 单方法不触发补漏() {
        String diff = """
                +    int divide(int a, int b) {
                +        return a / b;
                """;
        assertEquals(List.of(), CodeReviewService.uncoveredMethods(diff, List.of(), null));
    }

    @Test
    @DisplayName("方法切片带文件名：补问上下文才能告诉模型该写哪个 .java")
    void 切片带文件名() throws Exception {
        var slices = MethodBodies.ofWithFile(c07Diff());
        assertEquals("src/main/java/com/example/order/OrderReportService.java",
                slices.get("firstOrder").file());
        assertEquals("src/main/java/com/example/order/OrderExportDao.java",
                slices.get("headOf").file());
        assertTrue(slices.get("ratio").body().contains("total / count"));
    }

    @Test
    @DisplayName("补问筛选：c07 的 8 个埋雷方法全留下，10 个干净方法全剔除")
    void 只补问可疑方法() throws Exception {
        String diff = c07Diff();
        List<String> all = CodeReviewService.addedMethodNames(diff);
        List<String> picked = CodeReviewService.suspiciousMethods(
                all, MethodBodies.ofWithFile(diff), id -> true);
        assertTrue(picked.containsAll(List.of(
                        "firstOrder", "ratio", "matchesTag", "statusLabel", "readTemplate",
                        "lookupByUser", "loadConfig", "headOf")),
                "埋雷方法一个都不能被剔除，实际=" + picked);
        for (String clean : List.of("getReportTitle", "setPeriod", "formatAmount", "labelOf",
                "countOf", "tableName", "columns", "describe", "isEnabled", "buildKey")) {
            assertFalse(picked.contains(clean), clean + " 是干净方法，不该占一次补问");
        }
    }

    @Test
    @DisplayName("禁用规则不触发补问：R9 停用后 matchesTag 不再被问")
    void 禁用规则不触发补问() throws Exception {
        String diff = c07Diff();
        List<String> all = CodeReviewService.addedMethodNames(diff);
        var slices = MethodBodies.ofWithFile(diff);
        assertTrue(CodeReviewService.suspiciousMethods(all, slices, id -> true)
                .contains("matchesTag"));
        assertFalse(CodeReviewService.suspiciousMethods(all, slices, id -> !id.equals("R9"))
                .contains("matchesTag"));
    }

    @Test
    @DisplayName("c08 筛选压力：7 个雷全留下、16 个干净方法全剔除，可疑数要超过补问上限")
    void 第二份压力用例的筛选压力() throws Exception {
        String diff = c08Diff();
        List<String> all = CodeReviewService.addedMethodNames(diff);
        List<String> picked = CodeReviewService.suspiciousMethods(
                all, MethodBodies.ofWithFile(diff), id -> true);

        assertTrue(picked.containsAll(List.of(
                        "reserve", "computeFee", "findBySku", "loadRule",
                        "latest", "filterTag", "stateLabel")),
                "埋雷方法一个都不能被剔除，实际=" + picked);
        for (String clean : List.of("warehouseCode", "setThreshold", "formatSku", "sumOf",
                "labelOf", "hasStock", "tableName", "columnNames", "keyOf", "isReady",
                "describe", "reportName", "setCurrency", "normalize", "countOf", "joinIds")) {
            assertFalse(picked.contains(clean), clean + " 是干净方法，不该占一次补问");
        }
        // MAX_SUPPLEMENT_CALLS = 6：可疑方法必须多于 6，这份题才测得到「上限截断」
        assertTrue(picked.size() > 6,
                "c08 要制造超过补问上限的可疑方法，实际=" + picked.size());
    }

    @Test
    @DisplayName("被校验拒绝的意见不占「已覆盖」名额：所指方法必须重新进入补问名单")
    void 被拒方法重新进入补问名单() throws Exception {
        // 真实回归（c08 第二轮）：computeFee / loadRule / filterTag 被主调用报出来但规则编号贴错，
        // 三条全进 × 区，却仍按"提到过方法名"算已覆盖，日志变成"18 个未覆盖、只补问 2 个"，
        // 三个埋雷方法永远没被重问。
        String diff = """
                diff --git a/OrderService.java b/OrderService.java
                --- a/OrderService.java
                +++ b/OrderService.java
                @@ -1,4 +1,10 @@
                 public class OrderService {
                +    int average(int sum, int count) {
                +        return sum / count;
                +    }
                +    void printTop(List<String> lines) {
                +        System.out.println(lines.get(0));
                +    }
                 }
                """;
        CommentVerifier verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        var wrong = new CodeReviewService.Item("R5",
                "R5 [P0]文件:OrderService.java | 方法:average | 空catch吞异常 | 记录日志");
        var right = new CodeReviewService.Item("R3",
                "R3 [P0]文件:OrderService.java | 方法:average | 除零 | 检查除数是否为0");

        var rejectedOnly = CodeReviewService.acceptedForCoverage(List.of(wrong), diff, null, verifier);
        assertTrue(rejectedOnly.isEmpty(), "贴错规则的意见不能算有效覆盖");
        assertTrue(CodeReviewService.uncoveredMethods(diff, rejectedOnly, null).contains("average"),
                "被拒意见所指的 average 必须重新纳入补问名单");

        var accepted = CodeReviewService.acceptedForCoverage(List.of(right), diff, null, verifier);
        assertEquals(1, accepted.size(), "正确的意见仍要算覆盖，不能因加严而误伤");
        assertFalse(CodeReviewService.uncoveredMethods(diff, accepted, null).contains("average"));
    }

    @Test
    @DisplayName("规则维度缺口：c08 的 findBySku 还欠 R6、computeFee 还欠 R1")
    void 规则定向补问缺口() throws Exception {
        String diff = c08Diff();
        var slices = MethodBodies.ofWithFile(diff);
        List<CodeReviewService.RuleGap> gaps = CodeReviewService.ruleGaps(
                slices, List.of(), id -> true);
        assertTrue(gaps.contains(new CodeReviewService.RuleGap("findBySku", "R6")),
                "createStatement 未关闭的形态没人问过: " + gaps);
        assertTrue(gaps.contains(new CodeReviewService.RuleGap("computeFee", "R1")),
                "同行多运算符的形态没人问过: " + gaps);
        // R5/R8 由程序直报接管，不该再让模型答一遍（重影源头）
        assertTrue(gaps.stream().noneMatch(g -> g.ruleId().equals("R5") || g.ruleId().equals("R8")),
                "确定性直报的规则不进定向补问: " + gaps);
        // 已被 R7 认领的规则不再追问；同方法下另一条规则仍要问
        var accepted = List.of(new CodeReviewService.Item("R7",
                "[R7] 文件:StockDao.java | 方法:findBySku | SQL拼接 | 参数化"));
        List<CodeReviewService.RuleGap> after = CodeReviewService.ruleGaps(
                slices, accepted, id -> true);
        assertFalse(after.contains(new CodeReviewService.RuleGap("findBySku", "R7")), "" + after);
        assertTrue(after.contains(new CodeReviewService.RuleGap("findBySku", "R6")), "" + after);
        // 权重在先：R6（3 分强形态）排在 R1（2 分）之前
        assertTrue(gaps.indexOf(new CodeReviewService.RuleGap("findBySku", "R6"))
                < gaps.indexOf(new CodeReviewService.RuleGap("computeFee", "R1")), "" + gaps);
        // 禁用规则不生成缺口
        assertTrue(CodeReviewService.ruleGaps(slices, List.of(), id -> !id.equals("R6"))
                .stream().noneMatch(g -> g.ruleId().equals("R6")));
    }

    @Test
    @DisplayName("错位救回：R1 指到 stateLabel，但该形态只在 computeFee 成立 → 改靶并改名，仍要过完整校验门")
    void 错位救回改靶() throws Exception {
        String diff = c08Diff();
        var slices = MethodBodies.ofWithFile(diff);
        var item = new CodeReviewService.Item("R1",
                "[R1] 文件:src/main/java/com/example/billing/settle/SettlementService.java"
                        + " | 方法:stateLabel | 使用了不正确的运算符 | 将 == 改为 =");
        List<CodeReviewService.Item> rescued = CodeReviewService.rescueMisTagged(
                List.of(item), slices, diff, null, verifier(), id -> true);
        assertEquals("R1", rescued.get(0).ruleId(), "规则没错，错的是位置——不该换编号");
        assertTrue(rescued.get(0).text().contains("方法:computeFee"), rescued.get(0).text());
        assertTrue(rescued.get(0).text().contains("StockService.java"), "文件名跟着方法一起改");
        assertEquals(CommentVerifier.Verdict.PASS,
                verifier().verify("R1", rescued.get(0).text(), diff, null).verdict());
        // 形态在两处以上成立时不猜：改成"除零"指向 average（c08 里除法不唯一）应放弃改靶
        var ambiguous = new CodeReviewService.Item("R3",
                "[R3] 文件:SettlementService.java | 方法:stateLabel | 除零 | 检查除数");
        assertTrue(CodeReviewService.rescueMisTagged(
                        List.of(ambiguous), slices, diff, null, verifier(), id -> true)
                        .get(0).text().contains("stateLabel"), "多处成立就保持原样，交给门去拒");
    }

    @Test
    @DisplayName("规则定向补问的提示只许点名目标规则，不许出现字面逃生门")
    void 定向补问提示只点名目标规则() {
        String hint = CodeReviewService.ruleGapHint("findBySku", "R6", "资源释放（流/连接未关闭）");
        assertTrue(hint.contains("findBySku") && hint.contains("R6"), hint);
        assertTrue(hint.contains("资源释放"), hint);
        assertTrue(!hint.contains("{\"items\":[]}") && !hint.contains("确实没有问题"), hint);
    }

    @Test
    @DisplayName("切不出方法体时保守保留，不替模型做删除决定")
    void 切片缺失保守保留() throws Exception {
        assertTrue(CodeReviewService.suspiciousMethods(
                List.of("ghostMethod"), MethodBodies.ofWithFile(c07Diff()), id -> true)
                .contains("ghostMethod"));
    }

    // ---------- 补问名单可疑度排序：只改顺序，不改候选集合 / 上限 6 / 校验门 ----------

    @Test
    @DisplayName("可疑度分级：裸索引等强信号 > 除法/catch > 纯魔法值；禁用规则会降分")
    void 可疑度权重分级() {
        String strong = "void f(List<String> x) { System.out.println(x.get(0)); }";  // R2
        String medium = "int f(int a, int b) { return a / b; }";                    // R3
        String weak = "boolean f(int status) { return status == 3; }";              // R8
        assertTrue(CommentVerifier.suspicionScore(strong, id -> true)
                > CommentVerifier.suspicionScore(medium, id -> true));
        assertTrue(CommentVerifier.suspicionScore(medium, id -> true)
                > CommentVerifier.suspicionScore(weak, id -> true));
        assertTrue(CommentVerifier.suspicionScore(medium, id -> !id.equals("R3"))
                < CommentVerifier.suspicionScore(medium, id -> true),
                "规则被禁用后不该再贡献分数");
    }

    @Test
    @DisplayName("补问名单按可疑度降序：强信号排在纯魔法值之前，集合与稳定性不变")
    void 补问名单按可疑度降序() throws Exception {
        String diff = c07Diff();
        var slices = MethodBodies.ofWithFile(diff);
        List<String> all = CodeReviewService.addedMethodNames(diff);
        List<String> ranked = CodeReviewService.suspiciousMethods(all, slices, id -> true);

        assertEquals(8, ranked.size(), "排序不能改变候选集合，8 个埋雷方法仍全在");
        assertTrue(ranked.indexOf("headOf") < ranked.indexOf("statusLabel"));
        assertTrue(ranked.indexOf("readTemplate") < ranked.indexOf("statusLabel"));
        assertTrue(ranked.indexOf("lookupByUser") < ranked.indexOf("statusLabel"));
        assertEquals(ranked, CodeReviewService.suspiciousMethods(all, slices, id -> true),
                "同分必须稳定：两次调用结果不能不同");
    }

    @Test
    @DisplayName("排序的价值：同样只问 6 个，强信号埋雷不再被截断，纯 R8 让给程序直报")
    void 排序让强信号不再被截断() throws Exception {
        String diff = c07Diff();
        var slices = MethodBodies.ofWithFile(diff);
        List<String> ranked = CodeReviewService.suspiciousMethods(
                CodeReviewService.addedMethodNames(diff), slices, id -> true);
        List<String> asked = ranked.stream().limit(6).toList();
        assertTrue(asked.containsAll(List.of("headOf", "readTemplate", "lookupByUser",
                        "firstOrder", "matchesTag")),
                "五个一眼可判的强信号方法都该进前 6，实际=" + asked);
        assertFalse(asked.contains("statusLabel"),
                "纯魔法值方法由 R8 确定性直报接管，不该再占模型补问名额");
    }

    // ---------- R8 确定性直报：纯语法形态由程序判定，不经过模型 ----------

    private static CommentVerifier verifier() throws Exception {
        return new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
    }

    @Test
    @DisplayName("c07 的 ratio (R3 除零) 在可疑度排序里应进补问前 6，不该被上限挤掉")
    void 除零方法不该被挤出补问() throws Exception {
        String diff = c07Diff();
        var slices = MethodBodies.ofWithFile(diff);
        List<String> ranked = CodeReviewService.suspiciousMethods(
                CodeReviewService.addedMethodNames(diff), slices, id -> true);
        String detail = ranked.stream()
                .map(m -> m + ":" + CodeReviewService.suspicionScoreOf(m, slices, id -> true))
                .toList().toString();
        assertTrue(ranked.indexOf("ratio") >= 0, "ratio 应是可疑方法，实际=" + detail);
        assertTrue(ranked.indexOf("ratio") < 6, "ratio 应进补问前 6，实际=" + detail);
    }

    @Test
    @DisplayName("补问零产出要在报告里留痕，且明确写成「非截断」")
    void 补问沉默可见() {
        assertEquals("", CodeReviewService.silentAskNote(List.of()));
        String note = CodeReviewService.silentAskNote(List.of("ratio", "computeFee"));
        assertTrue(note.contains("2 个方法"));
        assertTrue(note.contains("ratio") && note.contains("computeFee"));
        assertTrue(note.contains("非截断"), "必须和「被上限跳过」区分开");
    }

    @Test
    @DisplayName("R8 直报：两份压力用例 + 一份退役夹具各命中 1 处魔法值埋雷")
    void 确定性直报只命中魔法值方法() throws Exception {
        assertDirectFinding(c06Diff(), "R8", "P2", "OrderService.java", "canShip");
        assertDirectFinding(c07Diff(), "R8", "P2", "OrderReportService.java", "statusLabel");
        assertDirectFinding(c08Diff(), "R8", "P2", "SettlementService.java", "stateLabel");
    }

    @Test
    @DisplayName("R5 直报：19:09 那轮两条漏报（c07 loadConfig / c08 loadRule）由程序兜住")
    void 确定性直报命中空catch方法() throws Exception {
        assertDirectFinding(c07Diff(), "R5", "P0", "OrderExportDao.java", "loadConfig");
        assertDirectFinding(c08Diff(), "R5", "P0", "StockDao.java", "loadRule");
        String c06 = c06Diff();
        assertTrue(CodeReviewService.deterministicFindings(
                c06, List.of(), MethodBodies.ofWithFile(c06), null, verifier(), id -> true)
                .stream().noneMatch(i -> i.ruleId().equals("R5")), "c06 没有 catch，不该直报 R5");
    }

    /** 某规则恰好直报 1 条、指向目标方法，且过校验门 + 被评分器判为完整命中零误报。 */
    private static void assertDirectFinding(String diff, String rule, String severity,
                                            String file, String method) throws Exception {
        var found = CodeReviewService.deterministicFindings(
                diff, List.of(), MethodBodies.ofWithFile(diff), null, verifier(), id -> true);
        var mine = found.stream().filter(i -> i.ruleId().equals(rule)).toList();
        assertEquals(1, mine.size(), rule + " 只该直报 1 条，实际=" + found);
        CodeReviewService.Item item = mine.get(0);
        assertTrue(item.text().contains("方法:" + method));
        assertTrue(item.text().contains(file));
        // 程序生成的意见同样要过确定性校验门，不允许绕过
        assertEquals(CommentVerifier.Verdict.PASS,
                verifier().verify(rule, item.text(), diff, null).verdict());
        // 且能被埋雷评分器判为完整命中、零误报
        String line = CodeReviewService.tagSeverity(item.text(), severity);
        EvalService.CaseScore score = EvalService.score(
                List.of(new EvalService.ParsedItem("√", rule, line)),
                List.of(new EvalService.Expectation(rule, file, method)));
        assertEquals(1, score.hits());
        assertEquals(0, score.falsePositives());
        assertTrue(score.missed().isEmpty());
    }

    @Test
    @DisplayName("空 catch 判定只认纯空块：有日志 / 重抛 / 只有 finally 都不算")
    void 空catch判定边界() {
        assertTrue(CommentVerifier.hasEmptyCatch("void f(){ try{ g(); } catch(Exception e){ } }"));
        assertTrue(CommentVerifier.hasEmptyCatch(
                "void f(){ try{ g(); } catch(Exception e){ // ignore\n } }"));
        assertFalse(CommentVerifier.hasEmptyCatch(
                "void f(){ try{ g(); } catch(Exception e){ log(e); } }"));
        assertFalse(CommentVerifier.hasEmptyCatch(
                "void f(){ try{ g(); } catch(Exception e){ throw e; } }"));
        assertFalse(CommentVerifier.hasEmptyCatch(
                "void f(){ try{ g(); } finally{ close(); } }"));
    }

    @Test
    @DisplayName("R5 准入门：空 catch 方法即使带魔法值，也不能被 R8 这个 P2 规则挡住")
    void 空catch准入不被R8挡住() {
        String body = "int weird(int status) {\n"
                + "    try { return status == 3; } catch (Exception e) {\n    }\n}";
        assertTrue(CommentVerifier.hasEmptyCatch(body));
        assertTrue(CommentVerifier.signatureApplies("R8", body), "确实同时有魔法值形态");
        assertFalse(CommentVerifier.onlySignatureApplies("R5", body, id -> true),
                "不排除 R8 时两条分支会互相挡死");
        assertTrue(CommentVerifier.onlySignatureApplies("R5", body, id -> !id.equals("R8")),
                "排除 R8 后 R5 可直报");
    }

    @Test
    @DisplayName("覆盖判定只认通过校验的意见：被拒的 R8 不占位，已 PASS 的才不重复直报")
    void 直报不与已有意见重影() throws Exception {
        String diff = c06Diff();
        var slices = MethodBodies.ofWithFile(diff);
        // canShip 里没有索引访问，这条 R2 会被签名门拒 → 不算覆盖，仍应直报
        var rejected = List.of(new CodeReviewService.Item("R2",
                "R2 [P0]文件:OrderService.java | 方法:canShip | 空集合 | 检查空集合"));
        assertTrue(CodeReviewService.deterministicFindings(
                diff, rejected, slices, null, verifier(), id -> true)
                .stream().anyMatch(i -> i.text().contains("方法:canShip")));
        // 模型已正确报出同一方法的 R8 → 不再生成第二份
        var accepted = List.of(new CodeReviewService.Item("R8",
                "[R8][P2] OrderService.java | 方法:canShip | 魔法值 | 定义为常量"));
        assertTrue(CodeReviewService.deterministicFindings(
                diff, accepted, slices, null, verifier(), id -> true)
                .stream().noneMatch(i -> i.text().contains("方法:canShip")));
    }

    @Test
    @DisplayName("直报边界：有更实质缺陷形态的方法不报 R8；两条确定性规则各自可停用")
    void 直报边界() throws Exception {
        String diff = c07Diff();
        var slices = MethodBodies.ofWithFile(diff);
        assertFalse(CommentVerifier.onlySignatureApplies(
                "R8", slices.get("lookupByUser").body(), id -> true), "有 SQL 拼接，归 R7 管");
        assertFalse(CommentVerifier.onlySignatureApplies(
                "R8", slices.get("ratio").body(), id -> true), "有除法，归 R3 管");
        assertTrue(CommentVerifier.onlySignatureApplies(
                "R8", slices.get("statusLabel").body(), id -> true), "纯魔法值方法才可直报");
        // 全部禁用 → 零直报
        assertTrue(CodeReviewService.deterministicFindings(
                diff, List.of(), slices, null, verifier(), id -> false).isEmpty(),
                "disabled 黑名单对确定性规则一样生效");
        // 只禁 R5 → 仍报 R8；只禁 R8 → 仍报 R5；互不牵连
        assertEquals(1, CodeReviewService.deterministicFindings(
                diff, List.of(), slices, null, verifier(), id -> !id.equals("R5"))
                .stream().filter(i -> i.ruleId().equals("R8")).count());
        assertEquals(1, CodeReviewService.deterministicFindings(
                diff, List.of(), slices, null, verifier(), id -> !id.equals("R8"))
                .stream().filter(i -> i.ruleId().equals("R5")).count());
    }

    @Test
    @DisplayName("直报不重影：一个方法最多一条；两份压力用例各产出 R5 + R8 共 2 条")
    void 直报每方法最多一条() throws Exception {
        for (String diff : List.of(c07Diff(), c08Diff())) {
            var found = CodeReviewService.deterministicFindings(
                    diff, List.of(), MethodBodies.ofWithFile(diff), null, verifier(), id -> true);
            assertEquals(2, found.size(), "R5 + R8 各一条，实际=" + found);
            assertEquals(1, found.stream().filter(i -> i.ruleId().equals("R5")).count());
            assertEquals(1, found.stream().filter(i -> i.ruleId().equals("R8")).count());
            long distinctMethods = found.stream()
                    .map(i -> i.text().replaceFirst("(?s).*方法:", "").replaceFirst("\\|.*", "").trim())
                    .distinct().count();
            assertEquals(2, distinctMethods, "两个方法各一条，不该同方法出两份意见");
        }
    }

    // ---------- 18:46 精度回归：裸方法名对写法同时绕过校验门与去重键 ----------

    /** 18:46 那轮 c08 √ 区 12 条原文：6 个真命中 + 3 条错贴规则 + 3 条同缺陷重影。 */
    private static final String[][] C08_1846 = {
            {"R7", "R7 [P0]StockDao.java | findBySku:findBySku | SQL注入风险 | 使用 PreparedStatement 替代 Statement"},
            {"R5", "R5 [P0]SettlementService.java | filterTag:filterTag | 空catch吞异常 | 抛出或记录异常"},
            {"R2", "R2 [P0]SettlementService.java | filterTag:filterTag | 空集合/null | 检查 lines 是否为空"},
            {"R4", "R4 [P0]StockService.java | reserve:reserve | 共享状态无同步 | 使用原子操作或并发集合类"},
            {"R1", "R1 [P0]SettlementService.java | normalize:normalize | 误写为= | 修正为 =="},
            {"R7", "[规则R7][P0] src/main/java/com/example/inventory/StockDao.java | 方法:findBySku | SQL注入 | 使用字符串拼接构建SQL语句"},
            {"R2", "R2 [P0]文件:src/main/java/com/example/billing/settle/SettlementService.java | 方法:latest | 空集合 | 请添加检查集合是否为空的逻辑"},
            {"R4", "[规则R4][P0] src/main/java/com/example/inventory/StockService.java | 方法:reserve | 共享状态无同步 | 使用 synchronized 代码块"},
            {"R5", "[R5][P0] 文件:src/main/java/com/example/inventory/StockDao.java | 方法:loadRule | 问题: 空catch吞异常 | 建议: 添加日志或重新抛出异常"},
            {"R9", "R9 [P1]SettlementService.java | filterTag:filterTag | 正则重复编译 | 将正则表达式定义为类级常量"},
            {"R9", "[R9][P1] SettlementService.java | 方法:filterTag | 循环内重复编译正则 | 请将正则表达式编译一次"},
            {"R8", "[R8][P2] 文件:SettlementService.java | 方法:stateLabel | 魔法值：数字字面量直接参与比较且方法内无常量声明 | 提取为具名常量并说明含义"},
    };

    @Test
    @DisplayName("格式漂移归一：findBySku:findBySku 抽得出方法名，文件行号/枚举冒号不误吞")
    void 裸方法名对可归一() {
        assertEquals(List.of("findBySku"), AstLineResolver.namedCandidates(C08_1846[0][1]));
        assertEquals(List.of("filterTag"), AstLineResolver.namedCandidates(C08_1846[1][1]));
        assertEquals(List.of("stateLabel"), AstLineResolver.namedCandidates(
                "[R1][P0] 文件:SettlementService.java | stateLabel：stateLabel | 误写为= | 修正"));
        assertFalse(AstLineResolver.namedCandidates(
                "R7 [P0]StockDao.java | Status:ACTIVE | SQL注入 | 使用PreparedStatement替代Statement")
                .contains("Status"), "两侧不同的枚举式冒号不是方法指认");
        assertTrue(AstLineResolver.namedCandidates(
                "[R3] 文件:Calculator.java:12 | 方法:divide | 除零 | 检查除数").contains("divide"));
    }

    @Test
    @DisplayName("18:46 回归：3 条错贴规则的意见被方法级签名门拦下，不再退化成查整段 diff")
    void 裸方法名对不再绕过校验门() throws Exception {
        String diff = c08Diff();
        CommentVerifier v = verifier();
        for (int i : new int[]{1, 2, 4}) {
            assertEquals(CommentVerifier.Verdict.REJECT,
                    v.verify(C08_1846[i][0], C08_1846[i][1], diff, null).verdict(),
                    "格式漂移不该改变门的严格程度：" + C08_1846[i][1]);
        }
    }

    @Test
    @DisplayName("18:46 回归：裸写法与标准写法指向同一缺陷时，去重键必须一致")
    void 裸方法名对不再产生重影() {
        List<CodeReviewService.Item> first = List.of(new CodeReviewService.Item("R7", C08_1846[0][1]));
        List<CodeReviewService.Item> second = List.of(new CodeReviewService.Item("R7", C08_1846[5][1]));
        assertEquals(1, CodeReviewService.mergeByRuleAndFile(first, second).size(),
                "同规则+同文件+同方法只该留一条，否则评分器把第二条算误报");
    }

    @Test
    @DisplayName("18:46 重算：3 条错贴被拦、3 条重影被去重，c08 精度回到 1.000")
    void 重算那轮精度() throws Exception {
        String diff = c08Diff();
        CommentVerifier v = verifier();
        List<CodeReviewService.Item> pass = new java.util.ArrayList<>();
        int rejected = 0;
        for (String[] c : C08_1846) {
            if (v.verify(c[0], c[1], diff, null).verdict() == CommentVerifier.Verdict.PASS) {
                pass.add(new CodeReviewService.Item(c[0], c[1]));
            } else {
                rejected++;
            }
        }
        assertEquals(3, rejected, "三条错贴到 filterTag / normalize 的意见该被拦");
        List<CodeReviewService.Item> merged = CodeReviewService.mergeByRuleAndFile(List.of(), pass);
        assertEquals(6, merged.size(), "6 个真命中 + 3 条重影，去重后应只剩 6 条");

        List<EvalService.ParsedItem> parsed = merged.stream()
                .map(i -> new EvalService.ParsedItem("√", i.ruleId(), i.text())).toList();
        EvalService.Case c08 = new EvalService(null).loadCases().stream()
                .filter(c -> c.name().equals("c08-inventory-pr")).findFirst().orElseThrow();
        EvalService.CaseScore s = EvalService.score(parsed, c08.expectations());
        assertEquals(6, s.hits(), "真命中不能误伤，实际=" + s.missed());
        assertEquals(0, s.falsePositives(), "误报必须归零");
    }
}
