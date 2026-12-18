package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归：切片器必须能找回「方法体改了、但方法声明行没进 diff 的 hunk」的方法（repo 模式专属）。
 * 之前 BatchProcessor.process（空 catch）和 UserService.query（SQL 拼接）因此被整个漏掉，
 * 确定性直报和补问名单都看不到它们。这里用最小可复现样例锁死：
 *   ① 声明在 diff 外、但方法体被改动的方法 -> 必须补回；
 *   ② 未改动的方法 -> 绝不能被误加（保精度）；
 *   ③ diff 模式（repoRoot=null）-> 增强不生效，行为与旧版一致。
 */
class MethodBodiesEnrichTest {

    // b 的方法体足够长，使「声明行」落在 diff 的 3 行上下文之外——模拟 process/query 在真实
    // 仓库里被漏掉的情形（声明不在 diff 的 hunk 内，但方法体深处有改动）。
    private static final String DEMO = "class Demo {\n"
            + "  void a() {\n"
            + "    int x = 1;\n"
            + "  }\n"
            + "  void b() {\n"
            + "    int y = 2;\n"
            + "    int z = 3;\n"
            + "    int w = 4;\n"
            + "    int p = 5;\n"
            + "    int q = 6;\n"
            + "    int r = 7;\n"
            + "    int v = 8;\n"
            + "    int u = 9;\n"
            + "    int t = 10;\n"
            + "  }\n"
            + "}\n";

    /** 只改 b 体内深处的一行（int v = 8 -> 88），声明行不在 hunk 内。 */
    private static final String DIFF = "diff --git a/Demo.java b/Demo.java\n"
            + "index 111..222 100644\n--- a/Demo.java\n+++ b/Demo.java\n"
            + "@@ -9,7 +9,7 @@\n"
            + "     int p = 5;\n"
            + "     int q = 6;\n"
            + "     int r = 7;\n"
            + "-    int v = 8;\n"
            + "+    int v = 88;\n"
            + "     int u = 9;\n"
            + "     int t = 10;\n"
            + "   }\n";

    @Test
    @DisplayName("repo 模式：声明在 diff 外的方法体改动被补回，未改方法不进切片")
    void 补片只加被改动的方法() throws IOException {
        Path dir = Files.createTempDirectory("cra-enrich");
        Path java = dir.resolve("Demo.java");
        Files.writeString(java, DEMO);

        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(DIFF, dir);
        assertTrue(slices.containsKey("b"), "b 的方法体被改动，必须补回");
        assertFalse(slices.containsKey("a"), "a 未改动，绝不能误加");

        // touchedMethodNames 与切片补片同源
        Set<String> touched = MethodBodies.touchedMethodNames(DIFF, dir);
        assertTrue(touched.contains("b"));
        assertFalse(touched.contains("a"));
    }

    @Test
    @DisplayName("重写方法：- 删除行是旧状态，不得混进方法体（R6 误判资源已关闭的根因）")
    void 删除行不进方法体() {
        // 基线的干净实现（try-with-resources）被改写成 Statement 裸奔：diff 同时含 - 旧行与 + 新行
        String rewrite = "diff --git a/src/Svc.java b/src/Svc.java\n"
                + "index 111..222 100644\n--- a/src/Svc.java\n+++ b/src/Svc.java\n"
                + "@@ -1,8 +1,9 @@\n"
                + "     public User query(Connection conn, String name) throws Exception {\n"
                + "-        String sql = \"SELECT * FROM users WHERE name = ?\";\n"
                + "-        try (PreparedStatement ps = conn.prepareStatement(sql)) {\n"
                + "-            ps.setString(1, name);\n"
                + "-            return ps.executeQuery().next() ? User.of(ps) : null;\n"
                + "-        }\n"
                + "+        String sql = \"SELECT * FROM users WHERE name = '\" + name + \"'\";\n"
                + "+        Statement st = conn.createStatement();\n"
                + "+        ResultSet rs = st.executeQuery(sql);\n"
                + "+        return rs.next() ? new User(rs.getString(\"name\")) : null;\n"
                + "+    }\n"
                + "     }\n";

        String body = MethodBodies.of(rewrite).get("query");
        assertTrue(body != null && !body.isBlank(), "query 必须被切出");
        assertTrue(body.contains("createStatement"), "现行代码（+ 行）必须在方法体里");
        assertFalse(body.contains("prepareStatement"), "被删除的旧实现（- 行）不得混进方法体");
        assertFalse(body.contains("try (PreparedStatement"), "旧实现的 try-with-resources 是 R6 误判的根因");
    }

    @Test
    @DisplayName("diff 模式：repoRoot 为 null 时增强完全不生效")
    void diff模式无仓库不增强() {
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(DIFF, null);
        assertFalse(slices.containsKey("b"), "无仓库信息时，声明不在 diff 内的方法仍应缺失");
        assertEquals(Set.of(), MethodBodies.touchedMethodNames(DIFF, null));
    }

    @Test
    @DisplayName("repo 模式夹具：声明在 hunk 外但方法体被改的方法必须回到切片里")
    void 真实仓库补片(@org.junit.jupiter.api.io.TempDir Path repo) throws Exception {
        // 当年 cra-test-repo bug 版的同构夹具（仓库已修复，改为内置）。
        // 两个方法的声明行都不在 hunk 里（改动在方法体深处），query 还带 throws 子句。
        java.nio.file.Files.createDirectories(repo.resolve("src/main/java/com/demo"));
        java.nio.file.Files.writeString(repo.resolve("src/main/java/com/demo/BatchProcessor.java"),
                "package com.demo;\n\n"
                + "public class BatchProcessor {\n"
                + "    public void process(String input) {\n"
                + "        try {\n"
                + "            Integer.parseInt(input);\n"
                + "        } catch (NumberFormatException e) {\n"
                + "            // 空 catch，吞掉异常且无日志\n"
                + "        }\n"
                + "    }\n"
                + "}\n");
        java.nio.file.Files.writeString(repo.resolve("src/main/java/com/demo/UserService.java"),
                "package com.demo;\n\n"
                + "public class UserService {\n"
                + "    public String findName(User user) {\n"
                + "        return user.getName();\n"
                + "    }\n\n"
                + "    public User query(Connection conn, String name) throws Exception {\n"
                + "        String sql = \"SELECT * FROM users WHERE name = '\" + name + \"'\";\n"
                + "        Statement st = conn.createStatement();\n"
                + "        ResultSet rs = st.executeQuery(sql);\n"
                + "        return rs.next() ? new User(rs.getString(\"name\")) : null;\n"
                + "    }\n"
                + "}\n");
        String diff = """
                diff --git a/src/main/java/com/demo/BatchProcessor.java b/src/main/java/com/demo/BatchProcessor.java
                index 111..222 100644
                --- a/src/main/java/com/demo/BatchProcessor.java
                +++ b/src/main/java/com/demo/BatchProcessor.java
                @@ -1,5 +1,5 @@
                 package com.demo;

                 public class BatchProcessor {
                     public void process(String input) {
                +        try {
                +            Integer.parseInt(input);
                +        } catch (NumberFormatException e) {
                +            // 空 catch，吞掉异常且无日志
                +        }
                     }
                 }
                diff --git a/src/main/java/com/demo/UserService.java b/src/main/java/com/demo/UserService.java
                index 333..444 100644
                --- a/src/main/java/com/demo/UserService.java
                +++ b/src/main/java/com/demo/UserService.java
                @@ -1,5 +1,5 @@
                 package com.demo;

                 public class UserService {
                     public String findName(User user) {
                -        return user.getName();
                +        return user.getName(); // 未判空
                     }

                     public User query(Connection conn, String name) throws Exception {
                +        String sql = "SELECT * FROM users WHERE name = '" + name + "'";
                +        Statement st = conn.createStatement();
                +        ResultSet rs = st.executeQuery(sql);
                +        return rs.next() ? new User(rs.getString("name")) : null;
                     }
                 }
                """;

        Map<String, MethodBodies.Slice> withRepo = MethodBodies.ofWithFile(diff, repo);
        assertTrue(withRepo.containsKey("process"), "BatchProcessor.process 的空 catch 必须被找回");
        assertTrue(withRepo.containsKey("query"), "UserService.query（throws 子句）必须被找回");

        // 补片不得破坏 diff 模式：无仓库时切片是 repo 模式的子集（只少、不增、不错）
        Map<String, MethodBodies.Slice> noRepo = MethodBodies.ofWithFile(diff, null);
        for (String key : noRepo.keySet()) {
            assertTrue(withRepo.containsKey(key), "repo 模式不应丢失 diff 模式已有的方法: " + key);
        }
    }
    @Test
    void skipsAmbiguousMethodsAcrossFilesAndKeepsAddedLambda() {
        String diff = """
                diff --git a/A.java b/A.java
                @@ -1,3 +1,6 @@
                -void removed() {
                -    call();
                -}
                +void run(int x) {
                +    call();
                +}
                +void added() {
                +    Runnable task = () -> { call(); };
                +}
                diff --git a/B.java b/B.java
                @@ -1,0 +1,3 @@
                +void run(String s) {
                +    call();
                +}
                """;
        var slices = MethodBodies.ofWithFile(diff);
        assertFalse(slices.containsKey("run"));
        assertFalse(slices.containsKey("removed"));
        assertTrue(slices.get("added").body().contains("() ->"));
    }
    @Test
    void removedNullCheckInExistingMethodCanTriggerTargetedFollowUp() {
        String diff = """
                diff --git a/Lookup.java b/Lookup.java
                @@ -1,4 +1,3 @@
                 String read(String value) {
                -    if (value == null) return "";
                     return value.trim();
                 }
                """;
        var slices = MethodBodies.ofWithFile(diff);
        assertTrue(slices.get("read").removedNullCheck());
        assertEquals(java.util.List.of(new CodeReviewService.RuleGap("read", "R2")),
                SupplementPolicy.ruleGaps(slices, java.util.List.of(), rule -> rule.equals("R2")));
    }
}
