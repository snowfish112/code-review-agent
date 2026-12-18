package com.example.codereviewagent.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 采纳判定用的「方法体原文指纹」。
 * <p>
 * 旧口径把沉淀时锚到的那一行源码当指纹，判断「这段文本还在不在文件里」。
 * 旧仓库（cra-test-repo）模型给精确缺陷行号，锚到 {@code String sql = ... + name} 这类
 * 真正的缺陷代码，判定有效。但 AST 定位会把 {@code 文件:X.java:12} 重写成方法范围
 * {@code 文件:X.java:36-46}，锚定正则只取首数字 → 锚到方法声明行。于是「改了方法体、
 * 签名没动」永远判未采纳，而「只改签名、bug 没修」反而判已采纳（实测 orderhub 44 条
 * 沉淀 100% 是方法签名，隐含采纳率恒为 0%）。
 * <p>
 * 修法：沉淀改存<b>方法签名行之后、下一个方法声明之前的整段方法体原文</b>。
 * 判定逻辑 {@code !Files.readString(file).contains(snippet)} 一行都不用改：
 * <ul>
 *   <li>修方法体（加日志、加判空、换 PreparedStatement）→ 原文消失 → 判采纳；</li>
 *   <li>只改签名、方法体没动 → 原文仍在 → 判未采纳；</li>
 *   <li>文件上方插入代码导致行号漂移 → 全文 contains，不受影响。</li>
 * </ul>
 * 原文必须保留缩进、空行与文件原有换行符（CRLF / LF），否则 contains 会假性失配。
 * <p>
 * 已知边界：同一方法上的多条意见共用同一段方法体，任一改动会让它们一起变。
 * 这比「全部永远判不采纳」可接受，但要如实说明，不冒充逐条独立判定。
 */
final class MethodBodySnippet {

    private static final Pattern DECL_PREFIX =
            Pattern.compile("^(?:public|protected|private|static|final|abstract)\\b");
    private static final int MAX_LOOKBACK = 25;
    private static final int MAX_BODY_LINES = 40;

    private MethodBodySnippet() {
    }

    /** 读磁盘文件抽取方法体原文；读不到或定位失败返回 null，调用方回退单行锚点。 */
    static String of(Path file, int line, String anchorLine) {
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            return null;
        }
        String newline = text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = Arrays.asList(text.split("\r?\n", -1));
        return of(lines, line, anchorLine, newline);
    }

    /** 纯文本版本（LF）：单测直接喂代码，也便于迁移工具按同一算法复现。 */
    static String of(List<String> lines, int line, String anchorLine) {
        return of(lines, line, anchorLine, "\n");
    }

    static String of(List<String> lines, int line, String anchorLine, String newline) {
        if (lines == null || lines.isEmpty()) return null;

        // ① 优先按沉淀时的锚点文本定位（抗行号漂移），找不到才退回行号。
        int idx = -1;
        if (anchorLine != null && !anchorLine.isBlank()) {
            String needle = anchorLine.strip();
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).strip().equals(needle)) {
                    idx = i;
                    break;
                }
            }
        }
        if (idx < 0) idx = Math.max(0, Math.min(line - 1, lines.size() - 1));

        // ② 从锚点向上找最近的方法声明行；签名文本变了也能靠行号兜住。
        int start = -1;
        for (int i = idx; i >= 0 && i > idx - MAX_LOOKBACK; i--) {
            if (isMethodDecl(lines.get(i))) {
                start = i;
                break;
            }
        }
        if (start < 0) start = idx;

        // ③ 原样收集方法体：不含签名行、遇到下一个方法声明即停、保留缩进与空行。
        List<String> body = new ArrayList<>();
        for (int i = start + 1; i < lines.size() && body.size() < MAX_BODY_LINES; i++) {
            if (isMethodDecl(lines.get(i))) break;
            body.add(lines.get(i));
        }
        while (!body.isEmpty() && body.get(0).isBlank()) body.remove(0);
        while (!body.isEmpty() && body.get(body.size() - 1).isBlank()) body.remove(body.size() - 1);
        if (body.isEmpty()) return null;
        return String.join(newline, body);
    }

    /** 方法声明的机械特征：以修饰符开头、含参数括号、不是以分号结尾的语句/字段。 */
    private static boolean isMethodDecl(String raw) {
        String t = raw.strip();
        return t.contains("(") && !t.endsWith(";") && DECL_PREFIX.matcher(t).find();
    }
}
