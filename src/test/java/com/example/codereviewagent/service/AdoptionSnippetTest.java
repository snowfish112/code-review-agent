package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 采纳判定的回归测试。锁住 orderhub 实弹暴露的两类失真：
 * <ol>
 *   <li>锚到方法签名行后，「修了方法体」永远判未采纳；</li>
 *   <li>「只改签名、bug 没修」反而判已采纳。</li>
 * </ol>
 * 判定逻辑本身未改（仍是全文 contains），这里验证的是「沉淀该存什么」。
 */
class AdoptionSnippetTest {

    private static final String RATIO_SIG = "public int ratio(int a, int b) {";
    private static final String LOAD_SIG = "public String load(String id) {";

    private static List<String> original() {
        return new ArrayList<>(Arrays.asList(
                "class A {",
                "    public int ratio(int a, int b) {",
                "        return a / b;",
                "    }",
                "",
                "    public String load(String id) {",
                "        try {",
                "            return id.trim();",
                "        } catch (Exception e) {",
                "        }",
                "        return \"\";",
                "    }",
                "}"
        ));
    }

    private static List<String> replace(List<String> src, String from, String to) {
        List<String> out = new ArrayList<>();
        for (String l : src) out.add(l.equals(from) ? to : l);
        return out;
    }

    @Test
    @DisplayName("抽到的是方法体原文，能被文件全文 contains 命中")
    void 原文可包含() {
        String body = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        assertNotNull(body);
        assertTrue(body.contains("return a / b;"), "应包含方法体代码");
        assertFalse(body.contains("public int ratio"), "不应包含签名行");
        assertTrue(String.join("\n", original()).contains(body));
    }

    @Test
    @DisplayName("修方法体（替换原缺陷行）→ 改前原文消失 → 判采纳")
    void 修方法体采纳() {
        String before = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        List<String> fixed = new ArrayList<>(original());
        fixed.set(2, "        return b == 0 ? 0 : a / b;");
        assertFalse(String.join("\n", fixed).contains(before));
    }

    @Test
    @DisplayName("已知边界：在原行前加守卫且保留原行，连续原文没被打断，仍判不出采纳")
    void 加守卫保留原行的边界() {
        // 如实记录能力边界，不把它包装成「已支持」。真实修法若只在前面插一行、
        // 原缺陷行一字不动（如 if (qty == 0) return 0; 后仍留 return total / qty;），
        // 全文 contains 依然命中。要覆盖它需要改成方法体规范化比较（会动判定逻辑）。
        String before = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        List<String> guarded = new ArrayList<>(original());
        guarded.add(2, "        if (b == 0) return 0;");
        assertTrue(String.join("\n", guarded).contains(before));
    }

    @Test
    @DisplayName("R5 空 catch 只加一行日志也能判出（单行文本指纹会漏判的场景）")
    void 空catch加日志采纳() {
        String before = MethodBodySnippet.of(original(), 6, LOAD_SIG);
        List<String> fixed = new ArrayList<>(original());
        fixed.add(9, "            System.err.println(e.getMessage());");
        assertNotNull(before);
        assertFalse(String.join("\n", fixed).contains(before),
                "catch 行文本没变，但方法体原文已变，必须能判出");
    }

    @Test
    @DisplayName("只改签名、bug 没修 → 改前原文仍在 → 不判采纳")
    void 只改签名不采纳() {
        String before = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        List<String> renamed = replace(original(),
                "    public int ratio(int a, int b) {",
                "    public int ratio(int x, int b) {");
        assertTrue(String.join("\n", renamed).contains(before),
                "指纹不含签名行，改参数名不应冒充「采纳了意见」");
    }

    @Test
    @DisplayName("文件顶部插行导致行号漂移 → 全文 contains 不受影响")
    void 行号漂移不误判() {
        String before = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        List<String> shifted = new ArrayList<>();
        shifted.add("// newly added header");
        shifted.addAll(original());
        assertTrue(String.join("\n", shifted).contains(before));
    }

    @Test
    @DisplayName("CRLF 文件：抽取的原文换行符要与文件一致，否则 contains 会假性失配")
    void crlf兼容(@TempDir Path repo) throws Exception {
        Path java = repo.resolve("A.java");
        String text = String.join("\r\n", original());
        Files.writeString(java, text, StandardCharsets.UTF_8);
        String body = MethodBodySnippet.of(java, 2, RATIO_SIG);
        assertNotNull(body);
        assertTrue(body.contains("\r\n"), "应沿用文件的 CRLF");
        assertTrue(Files.readString(java, StandardCharsets.UTF_8).contains(body));
    }

    @Test
    @DisplayName("端到端：未改 → false，修方法体 → true，只改签名 → false")
    void 端到端判定(@TempDir Path repo) throws Exception {
        Path java = repo.resolve("A.java");
        Path store = repo.resolve("history.json");
        Files.write(java, original());
        String body = MethodBodySnippet.of(java, 2, RATIO_SIG);
        assertNotNull(body, "夹具前置条件：能从文件抽出方法体");

        ReviewHistoryService svc = new ReviewHistoryService(store.toString());
        svc.record(List.of(new ReviewHistoryService.Entry(
                        repo.toString(), "A.java", 2, "R3", body, Instant.now().toString())),
                Map.of("R3", 1));

        assertFalse(svc.historyView(repo.toString()).recent().get(0).adopted(),
                "刚沉淀完、代码没动，应判未采纳");

        List<String> fixed = new ArrayList<>(original());
        fixed.set(2, "        return b == 0 ? 0 : a / b;");
        Files.write(java, fixed);
        assertTrue(svc.historyView(repo.toString()).recent().get(0).adopted(),
                "方法体真改了，应判采纳");

        Files.write(java, replace(original(),
                "    public int ratio(int a, int b) {",
                "    public int ratio(int x, int b) {"));
        assertFalse(svc.historyView(repo.toString()).recent().get(0).adopted(),
                "只改签名、bug 没修，不能判采纳");
    }

    @Test
    @DisplayName("历史旧记录（单行缺陷行）行为不变")
    void 旧口径兼容(@TempDir Path repo) throws Exception {
        Path java = repo.resolve("A.java");
        Path store = repo.resolve("history.json");
        Files.write(java, original());
        ReviewHistoryService svc = new ReviewHistoryService(store.toString());
        svc.record(List.of(new ReviewHistoryService.Entry(
                        repo.toString(), "A.java", 3, "R3", "return a / b;",
                        Instant.now().toString())),
                Map.of("R3", 1));
        assertFalse(svc.historyView(repo.toString()).recent().get(0).adopted());

        List<String> fixed = new ArrayList<>(original());
        fixed.set(2, "        return b == 0 ? 0 : a / b;");
        Files.write(java, fixed);
        assertTrue(svc.historyView(repo.toString()).recent().get(0).adopted(),
                "缺陷行消失，旧口径仍应判采纳");
    }

    @Test
    @DisplayName("已知边界：同一方法两条意见共用方法体原文，会一起变（如实记录，不冒充独立判定）")
    void 同方法共用指纹的边界() {
        String a = MethodBodySnippet.of(original(), 2, RATIO_SIG);
        String b = MethodBodySnippet.of(original(), 3, "return a / b;");
        assertTrue(a.equals(b), "同一方法的两个锚点应抽到同一段方法体");
    }
}
