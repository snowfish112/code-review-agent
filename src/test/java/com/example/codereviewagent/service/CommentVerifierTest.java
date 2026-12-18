package com.example.codereviewagent.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验层的回归测试。
 * <p>
 * 全部是纯函数，不需要 Spring 容器、不需要模型——这正是当初把证伪从「同模型自查」
 * 换成确定性校验换来的能力：行为可以被断言，而不是只能靠肉眼观察。
 * <p>
 * 核心回归用例见 {@link #装饰后的非法规则仍被拒绝()}：这条曾经是真实 bug，
 * 模型输出 {@code [**R99**]} 时校验被静默跳过，编造混进了"已核实"区。
 */
class CommentVerifierTest {

    /** 与真实 diff 同构：含 add 方法、Calculator.java 文件名。 */
    private static final String DIFF = """
            diff --git a/Calculator.java b/Calculator.java
            --- a/Calculator.java
            +++ b/Calculator.java
            @@ -1,7 +1,6 @@
             public class Calculator {
                 int add(int a, int b) {
            -        return a + b;
            +        return a * b;
                 }
                 int divide(int a, int b) {
            -        if (b == 0) throw new IllegalArgumentException();
                     return a / b;
                 }
             }
            """;

    /**
     * grep 会被骗的 diff：divide 只出现在 diff 里的一行【注释】中。
     * 旧实现（纯 grep）对引用它的意见判 PASS；AST 层必须拦截。
     */
    private static final String DIFF_COMMENT_ONLY = """
            diff --git a/Calculator.java b/Calculator.java
            --- a/Calculator.java
            +++ b/Calculator.java
            @@ -1,5 +1,6 @@
             public class Calculator {
                 int add(int a, int b) {
            +        // TODO: divide 需要处理除零
                     return a + b;
                 }
             }
            """;

    private CommentVerifier verifier;

    @BeforeEach
    void setUp() throws Exception {
        verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
    }

    @Test
    @DisplayName("合法规则 + 真实文件：放行")
    void 合法意见通过() {
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | b 可能为 0 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("不存在的规则编号：拒绝")
    void 非法规则被拒绝() {
        CommentVerifier.Result r = verifier.verify(
                "R99", "[R99] 文件:Calculator.java:3 | 除零 | b 可能为 0 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
        assertTrue(r.reason().contains("R99"));
    }

    @Test
    @DisplayName("回归：规则 ID 被 Markdown 加粗后，非法规格仍必须被拒绝")
    void 装饰后的非法规则仍被拒绝() {
        // 旧实现里 CommentVerifier 用严格正则 \[(R\d+)] 二次解析，
        // 对 [**R99**] 匹配失败 → 规则校验被跳过 → 误判 PASS。
        // 现在 ruleId 由拆条阶段传入，装饰形态不再影响判定。
        CommentVerifier.Result r = verifier.verify(
                "R99", "[**R99**] 文件:Calculator.java:3 | 除零 | b 可能为 0 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "加粗装饰不得让非法规则绕过校验");
    }

    @Test
    @DisplayName("文件不在 diff 中：拒绝")
    void 不存在的文件被拒绝() {
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2] 文件:Utils.java:8 | 空值 | 未判空 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
        assertTrue(r.reason().contains("Utils.java"));
    }

    @Test
    @DisplayName("方法名不在 diff 中：拒绝")
    void 不存在的方法被拒绝() {
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2] 文件:Calculator.java:3 | 空值 | validateInput() 未判空 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
        assertTrue(r.reason().contains("validateInput"));
    }

    @Test
    @DisplayName("纯定性意见抽不出实体：标为未核实，不误杀也不放行")
    void 定性意见标为未核实() {
        CommentVerifier.Result r = verifier.verify(
                "R4", "这里可能存在并发问题，建议复查。", DIFF);
        assertEquals(CommentVerifier.Verdict.UNVERIFIED, r.verdict());
    }

    @Test
    @DisplayName("拆条正则能吃下各种 Markdown 装饰形态")
    void 拆条正则容忍装饰() {
        String[] lines = {
                "[R3] 文件:Calculator.java:3 | 除零",
                "[**R99**] 文件:Calculator.java:3 | 除零",
                "**[R99]** 文件:Calculator.java:3 | 除零",
                "[`R2`] 文件:Calculator.java:3 | 除零",
                "  [R5] 文件:Calculator.java:3 | 除零",
        };
        for (String line : lines) {
            Matcher m = CodeReviewService.ITEM_HEAD.matcher(line);
            assertTrue(m.find(), "应能拆出规则 ID：" + line);
        }
        Matcher m = CodeReviewService.ITEM_HEAD.matcher("[**R99**] 文件:Calculator.java:3");
        assertTrue(m.find());
        assertEquals("R99", m.group(1), "装饰不能影响规则 ID 的提取");
    }

    @Test
    @DisplayName("非意见行（结论/说明）不应被当成意见拆条")
    void 结论行不被拆条() {
        assertTrue(!CodeReviewService.ITEM_HEAD.matcher("未发现明显问题").find());
        assertTrue(!CodeReviewService.ITEM_HEAD.matcher("以下是我的评审：").find());
    }

    // ---- AST 层（仓库模式）----

    @TempDir
    Path repoRoot;

    private void writeSource(String content) throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), content);
    }

    @Test
    @DisplayName("AST：标识符只出现在注释中，grep 放行但 AST 拒绝")
    void AST拦截仅注释提及的标识符() throws Exception {
        // 文件里 divide 只在注释里；diff 里 divide 也只在注释行。grep 两关全过。
        writeSource("""
                public class Calculator {
                    int add(int a, int b) {
                        // TODO: divide 需要处理除零
                        return a + b;
                    }
                }
                """);
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 未做保护 | 加判空",
                DIFF_COMMENT_ONLY, repoRoot);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "grep 会被注释骗，AST 层必须拦住");
        assertTrue(r.reason().contains("divide"));
    }

    @Test
    @DisplayName("AST：真实声明的方法正常放行")
    void AST放行真实方法() throws Exception {
        writeSource("""
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                    int divide(int a, int b) { return a / b; }
                }
                """);
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 未做保护 | 加判空",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("AST：文件不在磁盘上（如 diff 模式回放）回退 grep 结论，不误杀")
    void 文件缺失回退grep() throws Exception {
        // repoRoot 是空目录：locate 找不到文件 → AST 层跳过 → 保持 grep 的 PASS
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 未做保护 | 加判空",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("AST：文件解析失败（非 Java 内容）回退 grep 结论，不误杀")
    void 解析失败回退grep() throws Exception {
        writeSource("this is not java at all @@ -1,4 +1,4 @@");
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 未做保护 | 加判空",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("AST：diff 模式（repoRoot=null）跳过 AST 层，行为与旧版一致")
    void diff模式跳过AST() {
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 未做保护 | 加判空", DIFF);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("回归：意见引用被删除行里的代码（建议写 IllegalArgumentException）不得被误杀")
    void 引用被删除代码放行() throws Exception {
        // 真实端到端场景：磁盘上除零检查已被删（AST 查不到 IllegalArgumentException），
        // 但它在 diff 的删除行里真实存在——"删掉了检查"正是要报的 bug。
        writeSource("""
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                    int divide(int a, int b) { return a / b; }
                }
                """);
        String diffDeleted = """
                diff --git a/Calculator.java b/Calculator.java
                --- a/Calculator.java
                +++ b/Calculator.java
                @@ -1,7 +1,6 @@
                 public class Calculator {
                     int add(int a, int b) { return a + b; }
                     int divide(int a, int b) {
                -        if (b == 0) { throw new IllegalArgumentException("divisor is zero"); }
                         return a / b;
                     }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | divide() 删了除零保护 | 补 throw new IllegalArgumentException()",
                diffDeleted, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                "删除行里的合法引用不得因工作区已变更而被误杀");
    }

    @Test
    @DisplayName("方法: 字段指向真实声明的方法：放行")
    void 方法字段真实声明放行() throws Exception {
        writeSource("""
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                    int divide(int a, int b) { return a / b; }
                }
                """);
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java | 方法:divide | 除零 | 除数未检查 | 加判空",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("回归：方法: 字段指向文件里根本不存在的名字：拒绝")
    void 方法字段编造被拒() throws Exception {
        writeSource("""
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                }
                """);
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java | 方法:validateDivide | 除零 | 除数未检查 | 加判空",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "显式断言的方法必须在文件里真实存在");
        assertTrue(r.reason().contains("validateDivide"));
    }

    @Test
    @DisplayName("方法: 字段写的是类名（类级问题）：不误杀，行号定位交给 resolver")
    void 方法字段写类名放行() throws Exception {
        writeSource("""
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                }
                """);
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2] 文件:Calculator.java | 方法:Calculator | 可维护性 | 类缺少说明 | 补注释",
                DIFF, repoRoot);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("回归：建议里引用 diff 中不存在的新代码（新异常/API）不得误杀断言正确的意见")
    void 建议字段豁免实体校验() {
        // 真实端到端场景（2026-11-10 评测实测）：模型正确报出 c01 除零，
        // 建议里写 "throw new ArithmeticException(...)" —— ArithmeticException 不在
        // diff 中，旧的整条扫描把这条正确意见判成了"疑似编造"。
        // 建议天然要引入新代码，实体校验只应作用于断言部分（文件/方法/错在哪）。
        CommentVerifier.Result r = verifier.verify(
                "R3", "[R3] 文件:Calculator.java:3 | 除零 | b 可能为 0 | if (b != 0) { return a / b; } else { throw new ArithmeticException(\"div\"); }",
                DIFF);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                "断言正确、建议引用新类型：不得整条误杀");
    }

    @Test
    @DisplayName("豁免不破坏断言校验：编造的方法名在断言段（非建议段）仍被拒绝")
    void 豁免不影响断言段校验() {
        // validateInput() 在"错在哪"段，不属于建议豁免范围，编造仍须被拒
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2] 文件:Calculator.java:3 | 空值 | validateInput() 未判空 | 补判空方法",
                DIFF);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
    }

    // ---- 第 ④ 层：规则适用性 ----

    /** 真实误判场景：c02 的 diff 里只有 get(0)，模型却报了一条"除零"。 */
    private static final String DIFF_NO_DIVISION = """
            diff --git a/src/main/java/ReportPrinter.java b/src/main/java/ReportPrinter.java
            --- a/src/main/java/ReportPrinter.java
            +++ b/src/main/java/ReportPrinter.java
            @@ -1,4 +1,7 @@
             public class ReportPrinter {
            +    void printFirst(java.util.List<String> lines) {
            +        System.out.println(lines.get(0));
            +    }
             }
            """;

    @Test
    @DisplayName("规则适用性：代码里没有除法/取模却报 R3 除零 → 拒绝（实测误判回归）")
    void 无除法的代码报除零被拒绝() {
        CommentVerifier.Result r = verifier.verify(
                "R3", "R3 [P0]ReportPrinter.java | printFirst | 除零 | 检查 lines 是否为空或 size 是否为0",
                DIFF_NO_DIVISION);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "没有 / 或 % 的代码不可能有除零，必须判死");
        assertTrue(r.reason().contains("R3"));
    }

    @Test
    @DisplayName("规则适用性不误杀：同样的代码报 R2 空集合仍然放行")
    void 空集合规则仍适用() {
        CommentVerifier.Result r = verifier.verify(
                "R2", "R2 [P0]ReportPrinter.java | printFirst | 边界空值 | 检查 lines 是否为空或 size 是否为0",
                DIFF_NO_DIVISION);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("规则适用性：路径里的斜杠不算除法（元数据行必须先被剔除）")
    void 路径斜杠不算除法() {
        // diff 头的 "a/src/main/java/" 含斜杠；若没剔除元数据行，R3 会被误放行
        assertTrue(!CommentVerifier.codeBodyOf(DIFF_NO_DIVISION).contains("/"),
                "代码正文里不该残留路径斜杠");
    }

    @Test
    @DisplayName("规则适用性：真有空 catch 的代码报 R5 正常放行")
    void 有catch时报R5放行() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,4 +1,9 @@
                 public class UserService {
                +    void save() {
                +        try { doSave(); } catch (Exception e) { }
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R5", "R5 [P0]UserService.java | save | 空catch吞异常 | 记录日志", diff);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("R5 签名收严：catch 里有日志的方法，用泛化措辞「请捕获异常并适当处理」也必须拒绝（2026-11-13 实测）")
    void r5泛化措辞对非空catch仍拒() {
        String diff = """
                diff --git a/BatchProcessor.java b/BatchProcessor.java
                --- a/BatchProcessor.java
                +++ b/BatchProcessor.java
                @@ -1,3 +1,10 @@
                 public class BatchProcessor {
                +    void process(String input) {
                +        try {
                +            Integer.parseInt(input);
                +        } catch (NumberFormatException e) {
                +            LOG.warning("bad input");
                +        }
                +    }
                 }
                """;
        // 本轮模型原话：不出现「空 catch」字样，绕过了断言专检——签名必须自己挡住
        CommentVerifier.Result r = verifier.verify(
                "R5", "[R5][P0]文件:BatchProcessor.java:18-24（AST 定位） | 方法:process | 异常处理"
                        + " | 请捕获异常并进行适当的处理，而不是忽略它。", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "catch 已有日志，R5 形态不存在，泛化措辞也放不进来 → " + r.reason());
    }

    // ---- 方法级规则签名：c06「规则对、方法错」的端到端回归 ----
    // 2026-11-10 实测：同一个 diff 报 8 条，5 条是把规则安到了不相关的方法上
    // （SQL 注入安到只有一句 println 的 printTop、只有 return status == 3 的 canShip）。
    // 旧门按整段 diff 判：只要文件里某处有 SQL，R7 就一律放行，方法名随便填都能过。
    // 现在门下沉到方法体，下面是当时那 8 条原样回放。

    private static final String C06 = """
            diff --git a/src/main/java/OrderService.java b/src/main/java/OrderService.java
            index bbbbbbb..ccccccc 100644
            --- a/src/main/java/OrderService.java
            +++ b/src/main/java/OrderService.java
            @@ -1,4 +1,30 @@
             import java.sql.Connection;
             import java.sql.ResultSet;
             import java.sql.Statement;
             import java.util.ArrayList;
             import java.util.List;
             import java.util.regex.Pattern;
            +
            +    void printTop(List<String> orders) {
            +        System.out.println(orders.get(0));
            +    }
            +
            +    double average(int total, int count) {
            +        return total / count;
            +    }
            +
            +    ResultSet findByUser(Connection conn, String user) {
            +        Statement st = conn.createStatement();
            +        return st.executeQuery("SELECT * FROM t_order WHERE user = '" + user + "'");
            +    }
            +
            +    List<String> matchTags(List<String> logs, String tag) {
            +        List<String> hits = new ArrayList<>();
            +        for (String line : logs) {
            +            if (Pattern.compile(tag).matcher(line).find()) hits.add(line);
            +        }
            +        return hits;
            +    }
            +
            +    boolean canShip(int status) {
            +        return status == 3;
            +    }
            """;

    @Test
    @DisplayName("c06 回归：真实存在的问题全部通过（R2/R3/R6/R7/R9/R8 各一条）")
    void c06真实问题通过() {
        String[][] good = {
                {"R2", "[R2][P0] OrderService.java | 方法:printTop | 越界访问 | 检查 orders 是否为空"},
                {"R3", "[R3][P0] OrderService.java | 方法:average | 除零 | 检查 count 是否为 0"},
                {"R7", "[R7][P0] OrderService.java | 方法:findByUser | SQL注入 | 使用 PreparedStatement"},
                // JDBC 语义上 createStatement 的产物必须由调用方 close：未关即泄漏，R6 成立（2026-11-13 放开）
                {"R6", "[R6][P0] OrderService.java | 方法:findByUser | 资源未释放 | 使用 try-with-resources 关闭 Statement"},
                {"R9", "[R9][P1] OrderService.java | 方法:matchTags | 重复编译正则 | 循环外编译一次"},
                {"R8", "[R8][P2] OrderService.java | 方法:canShip | 魔法值 | 定义为常量"},
        };
        for (String[] c : good) {
            CommentVerifier.Result r = verifier.verify(c[0], c[1], C06);
            assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                    "真实问题不得被误杀：" + c[1] + " → " + r.reason());
        }
    }

    @Test
    @DisplayName("R6 重写方法：旧实现的 try-with-resources 混进切片会误判资源已关闭（已修复）")
    void r6重写方法看现行代码() {
        // 与真实测试仓库同构：干净基线（try-with-resources）被改写成 Statement 裸奔
        String rewrite = """
                diff --git a/src/main/java/com/demo/UserService.java b/src/main/java/com/demo/UserService.java
                index 111..222 100644
                --- a/src/main/java/com/demo/UserService.java
                +++ b/src/main/java/com/demo/UserService.java
                @@ -1,8 +1,9 @@
                     public User query(Connection conn, String name) throws Exception {
                -        String sql = "SELECT * FROM users WHERE name = ?";
                -        try (PreparedStatement ps = conn.prepareStatement(sql)) {
                -            ps.setString(1, name);
                -            return ps.executeQuery().next() ? User.of(ps) : null;
                -        }
                +        String sql = "SELECT * FROM users WHERE name = '" + name + "'";
                +        Statement st = conn.createStatement();
                +        ResultSet rs = st.executeQuery(sql);
                +        return rs.next() ? new User(rs.getString("name")) : null;
                +    }
                     }
                """;
        CommentVerifier.Result r = verifier.verify("R6",
                "[R6][P0] src/main/java/com/demo/UserService.java | 方法:query"
                        + " | 未用 try-with-resources. 异常时泄漏 | 使用 try-with-resources 管理资源",
                rewrite);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                "现行代码 Statement 未关，R6 必须放行（- 行的旧 try 不得干扰）→ " + r.reason());
    }

    @Test
    @DisplayName("R6 JDBC 语义：Statement 已 try-with-resources / 已 close 时，报泄漏必须被拒")
    void r6已关闭资源报泄漏被拒() {
        String closed = """
                diff --git a/src/main/java/com/example/order/OrderService.java b/src/main/java/com/example/order/OrderService.java
                index 111..222 100644
                --- a/src/main/java/com/example/order/OrderService.java
                +++ b/src/main/java/com/example/order/OrderService.java
                @@ -1,3 +1,10 @@
                +    ResultSet findByUser(Connection conn, String user) throws Exception {
                +        try (Statement st = conn.createStatement()) {
                +            return st.executeQuery("SELECT * FROM t_order WHERE user = '" + user + "'");
                +        }
                +    }
                +
                +    ResultSet findByName(Connection conn, String name) throws Exception {
                +        Statement st = conn.createStatement();
                +        ResultSet rs = st.executeQuery("SELECT * FROM t_order WHERE name = '" + name + "'");
                +        rs.close();
                +        st.close();
                +        return rs;
                +    }
                """;
        String[][] bad = {
                {"R6", "[R6][P0] OrderService.java | 方法:findByUser | 资源未释放 | 使用 try-with-resources 关闭 Statement"},
                {"R6", "[R6][P0] OrderService.java | 方法:findByName | 资源未释放 | 显式调用 close 释放资源"},
        };
        for (String[] c : bad) {
            CommentVerifier.Result r = verifier.verify(c[0], c[1], closed);
            assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                    "资源已正确关闭，报泄漏必须被拒：" + c[1] + " → " + r.reason());
        }
    }

    @Test
    @DisplayName("c06 回归：规则被安到不相关的方法上（张冠李戴）必须拒绝")
    void c06张冠李戴被拒() {
        String[][] bad = {
                // printTop 只有一句 println，canShip 只有 status == 3：都没有 SQL
                {"R7", "[R7][P0] OrderService.java | 方法:printTop | SQL注入风险 | 使用硬编码的SQL语句"},
                {"R7", "[R7][P0] OrderService.java | 方法:canShip | SQL注入 | 使用硬编码的SQL语句"},
                // 这两个方法里没有任何下标访问
                {"R2", "[R2][P0] OrderService.java | 方法:findByUser | 越界访问 | 未检查空值或越界"},
                {"R2", "[R2][P0] OrderService.java | 方法:matchTags | 越界访问 | 未检查空值或越界"},
                // canShip 只有一句 return status == 3，没有任何并发/事务形态
                {"R4", "R4[P0]并发事务: OrderService.java | 方法:canShip | 无同步 | 增加同步机制"},
                // printTop 里没有循环，更没有正则编译
                {"R9", "[R9][P1] OrderService.java | 方法:printTop | 循环内IO或重复编译正则 | 避免循环内创建正则"},
        };
        for (String[] c : bad) {
            CommentVerifier.Result r = verifier.verify(c[0], c[1], C06);
            assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                    "规则与方法不匹配必须拒绝：" + c[1]);
        }
    }

    @Test
    @DisplayName("R2 放宽通道：点名变量的空值断言在参数解引用方法上放行（cra-test-repo findName 实测）")
    void r2点名词空真阳性放行() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,6 @@
                 public class UserService {
                +    public String findName(User user) {
                +        return user.getName();
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]UserService.java | 方法:findName | 边界空值: user 可能为 null | 增加空值检查", diff);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("R2 反向：点名的变量在方法体里没有被解引用，放宽通道不生效（仍拒绝）")
    void r2点名变量无解引用仍拒() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,6 @@
                 public class UserService {
                +    public String findName(User user) {
                +        return user.getName();
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]UserService.java | 方法:findName | 边界空值: widget 可能为 null | 增加空值检查", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
    }

    @Test
    @DisplayName("R2 二级放宽：泛化 NPE 断言（不点名变量）在有参数解引用的方法上放行（2026-11-13 实测）")
    void r2泛化npe断言真阳性放行() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,6 @@
                 public class UserService {
                +    public String findName(User user) {
                +        return user.getName();
                +    }
                 }
                """;
        // 真实输出原样：模型只写「空指针异常 | 判空」，没点名 user
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]src/main/java/com/demo/UserService.java | 方法:findName | 空指针异常 | 判空", diff);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                "参数解引用无判空的真 R2 不得因未点名变量被误杀 → " + r.reason());
    }

    @Test
    @DisplayName("R2 二级放宽反向：方法已有空值守卫时，泛化 NPE 断言仍被拒绝")
    void r2有判空守卫泛化断言仍拒() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,8 @@
                 public class UserService {
                +    public String findName(User user) {
                +        if (user == null) return "";
                +        return user.getName();
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]UserService.java | 方法:findName | 空指针异常 | 判空", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "已有判空守卫的方法不存在 R2 形态，泛化断言也放不进来 → " + r.reason());
    }

    @Test
    @DisplayName("R2 二级放宽反向：无参数解引用的编造 NPE 断言仍被拒绝")
    void r2无解引用编造npe仍拒() {
        String diff = """
                diff --git a/OrderService.java b/OrderService.java
                --- a/OrderService.java
                +++ b/OrderService.java
                @@ -1,3 +1,6 @@
                 public class OrderService {
                +    public int add(int a, int b) {
                +        return a + b;
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]OrderService.java | 方法:add | 空指针异常 | 判空", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
    }

    @Test
    @DisplayName("R2 二级放宽：断言段只剩「空值」两个字也放行（2026-11-13 第三轮措辞漂移实测）")
    void r2空值断言真阳性放行() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,6 @@
                 public class UserService {
                +    public String findName(User user) {
                +        return user.getName();
                +    }
                 }
                """;
        // 本轮模型原话：断言段只有「空值」，建议段才是「判空后返回默认值」
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]UserService.java | findName | 空值 | 判空后返回默认值", diff);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict(),
                "断言段「空值」+ 参数解引用无判空，真 R2 不得再被措辞漂移误杀 → " + r.reason());
    }

    @Test
    @DisplayName("R2 二级放宽：点名了变量就只按点名核对，点名落空不得蹭泛化通道（仍拒绝）")
    void r2点名落空不蹭泛化通道() {
        String diff = """
                diff --git a/UserService.java b/UserService.java
                --- a/UserService.java
                +++ b/UserService.java
                @@ -1,3 +1,6 @@
                 public class UserService {
                +    public String findName(User user) {
                +        return user.getName();
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R2", "[R2][P0]UserService.java | 方法:findName | 边界空值: widget 可能为 null | 增加空值检查", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict(),
                "点名的 widget 不存在，泛化通道不得兜底放行 → " + r.reason());
    }

    @Test
    @DisplayName("R5 专检：catch 里已有日志却被报成「空 catch 吞异常」必须拒绝（cra-test-repo process 实测）")
    void r5有日志catch被报空catch拒绝() {
        String diff = """
                diff --git a/BatchProcessor.java b/BatchProcessor.java
                --- a/BatchProcessor.java
                +++ b/BatchProcessor.java
                @@ -1,3 +1,9 @@
                 public class BatchProcessor {
                +    void process(String input) {
                +        try {
                +            Integer.parseInt(input);
                +        } catch (NumberFormatException e) {
                +            LOG.warning("bad: " + input);
                +        }
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R5", "[R5][P0]文件:BatchProcessor.java | 方法:process | 异常处理(空catch吞异常) | 捕获异常但不做任何处理", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
    }

    @Test
    @DisplayName("规则门不误杀：真正有多线程形态的方法报 R4 放行")
    void 真实并发问题通过() {
        String diff = """
                diff --git a/JobRunner.java b/JobRunner.java
                --- a/JobRunner.java
                +++ b/JobRunner.java
                @@ -1,4 +1,9 @@
                 public class JobRunner {
                +    void run() {
                +        new Thread(() -> doWork()).start();
                +    }
                 }
                """;
        CommentVerifier.Result r = verifier.verify(
                "R4", "R4 [P0] JobRunner.java | 方法:run | 共享状态无同步 | 增加同步机制", diff);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("方法切片：能按名字取出方法体，且不会把后面方法的代码吞进来")
    void 方法切片边界() {
        var bodies = MethodBodies.of(C06);
        assertEquals(java.util.Set.of("printTop", "average", "findByUser", "matchTags", "canShip"),
                bodies.keySet());
        assertTrue(bodies.get("canShip").contains("status == 3"));
        assertTrue(!bodies.get("canShip").contains("executeQuery"), "方法体不得越界包含其他方法");
        assertTrue(!bodies.get("printTop").contains("average"), "方法体不得越界包含其他方法");
    }

    /** 两个文件各有一个 .get(0) 方法：名字都真实存在，但「文件 × 方法」必须配对。 */
    private static final String TWO_FILES = """
            diff --git a/A.java b/A.java
            --- a/A.java
            +++ b/A.java
            @@ -1,2 +1,6 @@
             public class A {
            +    String firstOrder(java.util.List<String> ids) {
            +        return ids.get(0);
            +    }
             }
            diff --git a/B.java b/B.java
            --- a/B.java
            +++ b/B.java
            @@ -1,2 +1,6 @@
             public class B {
            +    String headOf(java.util.List<String> lines) {
            +        return lines.get(0);
            +    }
             }
            """;

    @Test
    @DisplayName("文件与方法配对正确：firstOrder 属于 A.java，正常放行")
    void 文件方法配对正确放行() {
        CommentVerifier.Result r = verifier.verify(
                "R2", "R2 [P0] A.java | 方法:firstOrder | 空集合 | 检查入参", TWO_FILES);
        assertEquals(CommentVerifier.Verdict.PASS, r.verdict());
    }

    @Test
    @DisplayName("文件与方法张冠李戴：firstOrder 写成 B.java 必须拒绝（两个名字都真实存在）")
    void 文件方法错配必须拒绝() {
        CommentVerifier.Result r = verifier.verify(
                "R2", "R2 [P0] B.java | 方法:firstOrder | 空集合 | 检查入参", TWO_FILES);
        assertEquals(CommentVerifier.Verdict.REJECT, r.verdict());
        assertTrue(r.reason().contains("属于 A.java"), "拒绝理由要能指出真正的文件：" + r.reason());
    }

    // ---------- 格式漂移不得绕过方法级签名门（2026-11-12 c08 端到端实测回归） ----------

    private static String c08Diff() throws Exception {
        try (var in = CommentVerifierTest.class
                .getResourceAsStream("/eval/cases/c08-inventory-pr/diff.txt")) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("漏写「方法:」前缀不能获得豁免：R1 贴到只有 == 7 的 stateLabel 上仍要拒绝")
    void 裸方法名不能绕过签名门() throws Exception {
        String diff = c08Diff();
        // 真实误报：整段 diff 里 computeFee 的 base * rate + extra 让 R1 签名成立，
        // 旧实现因 methodName=null 退化成「查整段」→ PASS 混进 √ 区，精度 1.000 → 0.952
        CommentVerifier.Result bare = verifier.verify("R1",
                "R1 [P0]| SettlementService.java | stateLabel | ==误写为= | 将 == 改为 !=", diff);
        assertEquals(CommentVerifier.Verdict.REJECT, bare.verdict(),
                "少写「方法:」两个字不该改变门的严格程度：" + bare.reason());
        // 带前缀的同一条本来就会被拒，两档结论必须一致
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R1",
                "R1 [P0]| 文件:SettlementService.java | 方法:stateLabel | ==误写为= | 改为常量", diff)
                .verdict());
    }

    @Test
    @DisplayName("不误杀：裸方法名指向真正满足签名的方法、或只写了类名，都照常放行")
    void 裸方法名不误杀正确意见() throws Exception {
        String diff = c08Diff();
        // computeFee 里真有 base * rate + extra → R1 形态成立
        assertEquals(CommentVerifier.Verdict.PASS, verifier.verify("R1",
                "R1 [P0]| StockService.java | computeFee | 运算符优先级 | 加括号", diff).verdict());
        // 只点了类名（切片表里没有这个 key），不该被当成方法名收紧
        assertEquals(CommentVerifier.Verdict.PASS, verifier.verify("R1",
                "R1 [P0]| StockService | 运算符优先级 | 加括号", diff).verdict());
    }

    // ---------- 签名判定必须排除注释（2026-11-12 测试仓库端到端回归） ----------

    @Test
    @DisplayName("注释里的 // 不能当成运算符：纯魔法值方法不再被误判含 R1/R3 形态")
    void 注释斜杠不误触发R1R3() {
        // StatusChecker.isOk 的真实方法体：仅一行魔法值比较 + 一行含 // 的注释。
        // 修复前 MULTI_OP 把注释里的 // 当成「两个运算符组合」、R3 把 // 里的 / 当成除法，
        // 导致 R8 确定性直报被 onlySignatureApplies 压制、编造的 R1 误报通过校验门。
        String isOk = "public boolean isOk(int code) {\n"
                + "    return code == 200; // 裸魔法值，无常量、无解释\n"
                + "}\n";
        assertFalse(CommentVerifier.signatureApplies("R1", isOk), "注释 // 不应触发 R1 多运算符");
        assertFalse(CommentVerifier.signatureApplies("R3", isOk), "注释里的 / 不应触发 R3 除法");
        assertTrue(CommentVerifier.signatureApplies("R8", isOk), "魔法值比较仍应命中 R8");
        assertTrue(CommentVerifier.onlySignatureApplies("R8", isOk, id -> true),
                "R1/R3 不再因注释误成立，R8 应成为唯一形态（确定性直报恢复）");
    }

    @Test
    @DisplayName("不误杀正例：if 条件里的赋值误用(if(on=true))仍被 R1 识别")
    void 条件赋值误用仍命中R1() {
        // Calculator.isEnabled 的真实 bug：if (on = true) 把 == 写成 =。
        String isEnabled = "public boolean isEnabled(int flag) {\n"
                + "    boolean on = false;\n"
                + "    if (on = true) { // 误把 == 写成 =\n"
                + "        on = flag == 1;\n"
                + "    }\n"
                + "    return on;\n"
                + "}\n";
        assertTrue(CommentVerifier.signatureApplies("R1", isEnabled),
                "if 条件里的赋值误用必须仍被 R1 识别，不能因去注释而丢失正例");
    }

    @Test
    @DisplayName("R3 守卫感知：除前已判零的除法不再命中（修复后代码零误报），无守卫的雷仍命中")
    void 除法守卫感知() {
        // 修复后的 Calculator.divide：count == 0 守卫在前 → R3 形态不成立
        String fixed = "public int divide(int total, int count) {\n"
                + "    if (count == 0) {\n"
                + "        throw new IllegalArgumentException(\"count 不能为 0\");\n"
                + "    }\n"
                + "    return total / count;\n"
                + "}\n";
        assertFalse(CommentVerifier.signatureApplies("R3", fixed), "有判零守卫的除法不应命中 R3");
        // 字面量除数不可能是 0（x / 2），同样不应命中
        String literal = "public int half(int v) {\n    return v / 2;\n}\n";
        assertFalse(CommentVerifier.signatureApplies("R3", literal), "字面量除数不应命中 R3");
        // eval 雷（c07）：total / count 无任何守卫 → 必须仍命中
        String mine = "public int divide(int total, int count) {\n"
                + "    return total / count;\n}\n";
        assertTrue(CommentVerifier.signatureApplies("R3", mine), "无守卫的除法雷必须仍命中 R3");
    }

    @Test
    @DisplayName("R8 哨兵值：== 1 / == 0 不算魔法值，== 7 仍命中（eval 雷不受影响）")
    void 哨兵值不算魔法值() {
        String flag = "public boolean isEnabled(int flag) {\n    return flag == 1;\n}\n";
        assertFalse(CommentVerifier.signatureApplies("R8", flag), "== 1 是布尔哨兵值，不应命中 R8");
        String mine = "public String label(int code) {\n    return code == 7 ? \"已结算\" : \"待结算\";\n}\n";
        assertTrue(CommentVerifier.signatureApplies("R8", mine), "== 7 的雷必须仍命中 R8");
    }
    @Test
    void r3SimpleDivisors() {
        assertFalse(CommentVerifier.unguardedDivision("static final int STEP = 500; int n = x / STEP;"));
        assertFalse(CommentVerifier.unguardedDivision("final int step = 500; return x / step;"));
        assertTrue(CommentVerifier.unguardedDivision("int step = getStep(); return x / step;"));
        assertTrue(CommentVerifier.unguardedDivision("if (d == 0) return 0; d = read(); return x / d;"));
        assertTrue(CommentVerifier.unguardedDivision("return x / d;"));
    }
    @Test
    void freightQuoteWithoutDivisorDeclarationIsUnverified() {
        EvalService.Case freight = new EvalService(null).loadCases().stream()
                .filter(c -> c.name().equals("h01-freight-quote")).findFirst().orElseThrow();
        String comment = "[R3][P0] 文件:src/main/java/com/waybill/freight/service/FreightCalculator.java"
                + " | 方法:quote | 除数为0 | 在计算 extra 时增加判零";
        assertEquals(CommentVerifier.Verdict.UNVERIFIED,
                verifier.verify("R3", comment, freight.diff()).verdict());
    }
    @Test
    void guardsApplyOnlyToTheRelevantVariableAndExecutionScope() {
        assertTrue(CommentVerifier.unguardedParamDeref(
                "void accept(String first, String second) { if (first == null) return; second.trim(); }"));
        assertTrue(CommentVerifier.unguardedDerefOf(
                "void accept(String x) { x.trim(); if (x == null) return; }", "x"));
        assertTrue(CommentVerifier.unguardedDerefOf(
                "void accept(String x) { if (x == null) return; x = read(); x.trim(); }", "x"));
        assertFalse(CommentVerifier.unguardedDerefOf(
                "void accept(String x) { if (x == null) { return; } x.trim(); }", "x"));
        assertTrue(CommentVerifier.unguardedDivision(
                "int divide(int x) { if (ready) { if (x == 0) return 0; } return 1 / x; }"));
        assertFalse(CommentVerifier.unguardedDivision(
                "int divide(int x) { if (x == 0) { return 0; } return 1 / x; }"));
    }
    @Test
    void verifiesLocalNullableReturnAndDefersWhenCalleeContractIsMissing() {
        String code = """
                diff --git a/Lookup.java b/Lookup.java
                --- a/Lookup.java
                +++ b/Lookup.java
                @@ -1,0 +1,8 @@
                +class Lookup {
                +    String read() {
                +        return lookup().trim();
                +    }
                +    String lookup() {
                +        return null;
                +    }
                +}
                """;
        String issue = "[R2] 文件:Lookup.java | 方法:read | 可能解引用空对象 lookup() | 检查 lookup() 的返回值";
        assertEquals(CommentVerifier.Verdict.PASS, verifier.verify("R2", issue, code).verdict());
        assertEquals(CommentVerifier.Verdict.UNVERIFIED, verifier.verify("R2", issue,
                code.replace("return null;", "return value;")).verdict());
    }
}
