package com.example.codereviewagent.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 diff 文本里切出「方法名 → 方法体代码」。
 * <p>
 * 为什么需要：规则校验必须落在"这条意见指认的那个方法"上。实测 c06 一次评审输出 8 条，
 * 其中 5 条是「规则对、方法错」——把 SQL 注入安到 {@code printTop}（只有一句 println）和
 * {@code canShip}（只有 {@code return status == 3}）上，把资源未释放安到 {@code findByUser}。
 * 这些名字全是真的，实体校验一路放行；规则适用性门用的是整段 diff，只要 diff 里任意位置
 * 出现过 SQL，R7 就成立——门开在文件级，就拦不住方法级的张冠李戴。
 * <p>
 * 第二个用途：补问时只把目标方法喂给模型。原先补问用的是整份 diff 作上下文，7B 会把
 * 别的方法里的片段搬到当前方法上凑答案（实测 c07 把 {@code Pattern.compile(tag)} 贴到
 * 只有 {@code ids.get(0)} 的 firstOrder 上，{@code tag} 根本不属于那个方法）。
 * <p>
 * 切片原则：只做括号配平这类可判定的机械工作，不解析语法、不依赖仓库。
 * 切不出来（多行签名、lambda 体、匿名类）时返回缺失，调用方回退到整段判断——
 * 宁可退回宽松，也不因为切片失败把正确意见误杀。
 */
final class MethodBodies {

    private MethodBodies() {
    }

    /** 一个方法的切片：所属文件 + 方法体代码。补问上下文靠它俩拼装。 */
    // 文件补全的切片没有逐行差异信息，保留原有方法级判断。
    record Slice(String file, String body, List<String> removedChecks, String additions, String deletions) {
        Slice(String file, String body, List<String> removedChecks) {
            this(file, body, removedChecks, null, null);
        }

        Slice(String file, String body) {
            this(file, body, List.of());
        }

        boolean removedNullCheck() {
            return removedChecks.stream().anyMatch(check -> BoundaryRegression.nullSubject(check) != null);
        }
    }

    /**
     * "方法声明"形态：修饰符 + 返回类型 + 名字 + 参数表 + 可选左花括号。
     * 参数表里不允许出现 {@code ;} 和 <code>{</code>——那说明这是语句而不是声明。
     */
    private static final Pattern DECL = Pattern.compile(
            "^(?:(?:public|protected|private|static|final|synchronized|abstract|default|native)\\s+)*"
                    + "(?:<[^;{}()]+>\\s+)?"
                    + "[A-Za-z_$][\\w$<>\\[\\],.?\\s]*?\\s+([A-Za-z_$][\\w$]*)\\s*\\([^;{]*\\)"
                    + "(?:\\s+throws\\s+[A-Za-z_$][\\w$,.\\s]*?)?\\s*\\{?\\s*$");

    /** hunk 头里的「新文件」起始行号：{@code @@ -a,b +c,d @@} → c。 */
    private static final Pattern HUNK = Pattern.compile("@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@");

    /** 这些"名字 + 括号"是控制结构，不是方法声明。 */
    private static final Set<String> CONTROL =
            Set.of("if", "for", "while", "switch", "catch", "else", "do", "try", "synchronized");

    /** 签名跨行的容忍上限：超过还没见到左花括号就放弃这个方法，避免把后续无关代码吞进方法体。 */
    private static final int MAX_SIGNATURE_LINES = 6;


    /** 兼容只关心方法体的调用方（CommentVerifier 的规则签名门）。 */
    static Map<String, String> of(String diffText) {
        Map<String, String> out = new LinkedHashMap<>();
        ofWithFile(diffText, null).forEach((name, slice) -> out.put(name, slice.body()));
        return out;
    }

    /** 方法名 →（文件名, 方法体）。同名方法发生冲突时省略该名字，避免借用另一个方法体。 */
    static Map<String, Slice> ofWithFile(String diffText) {
        return ofWithFile(diffText, null);
    }

    /**
     * 带仓库根的重载：在 diff 文本切片基础上，额外把「方法体有改动、但方法声明行没进 diff 的 hunk」
     * 的方法从完整源文件里补回来（repo 模式专属）。只补与变更行相交的方法，不引入未改方法的噪音。
     */
    static Map<String, Slice> ofWithFile(String diffText, Path repoRoot) {
        Set<String> ambiguous = new LinkedHashSet<>();
        Map<String, Slice> bodies = parseFromDiff(diffText, ambiguous, null);
        if (repoRoot != null) {
            for (Map.Entry<String, Slice> e : enrichFromFiles(diffText, repoRoot, ambiguous).entrySet()) {
                Slice existing = bodies.putIfAbsent(e.getKey(), e.getValue());
                if (existing != null && !existing.file().equals(e.getValue().file())) ambiguous.add(e.getKey());
            }
        }
        ambiguous.forEach(bodies::remove);
        return bodies;
    }

    /** repo 模式专属：返回因「声明行不在 diff 内」而被基础切片漏掉、但确实被改动触及的方法名。 */
    static Set<String> touchedMethodNames(String diffText, Path repoRoot) {
        if (repoRoot == null) return Set.of();
        return enrichFromFiles(diffText, repoRoot, new LinkedHashSet<>()).keySet();
    }

    static java.util.Optional<Slice> visiblePrefix(String diffText, String method) {
        Set<String> ambiguous = new LinkedHashSet<>();
        Map<String, Slice> prefixes = new LinkedHashMap<>();
        Map<String, Slice> full = parseFromDiff(diffText, ambiguous, prefixes);
        if (ambiguous.contains(method) || full.containsKey(method)) return java.util.Optional.empty();
        return java.util.Optional.ofNullable(prefixes.get(method));
    }

    private static void rememberPrefix(Map<String, Slice> prefixes, Set<String> ambiguous,
                                       String method, String file, StringBuilder body) {
        if (prefixes != null && method != null && body != null
                && prefixes.putIfAbsent(method, new Slice(file, body.toString())) != null) ambiguous.add(method);
    }

    /** 仅从 diff 文本切方法声明（原 ofWithFile 逻辑，无仓库信息）。 */
    private static Map<String, Slice> parseFromDiff(String diffText, Set<String> ambiguous,
                                                   Map<String, Slice> prefixes) {
        Map<String, Slice> bodies = new LinkedHashMap<>();
        if (diffText == null || diffText.isBlank()) return bodies;

        String cur = null;          // 当前正在收集的方法名
        String currentFile = "";    // 最近的 diff --git 区块的新路径
        int depth = 0;              // 花括号深度
        int lines = 0;              // 已收集行数（用于签名跨行上限）
        boolean opened = false;     // 已见到方法体的左花括号
        StringBuilder buf = null;
        List<String> removedChecks = new ArrayList<>();
        StringBuilder added = new StringBuilder(), removed = new StringBuilder();

        for (String raw : diffText.split("\\R")) {
            if (raw.startsWith("diff --git ") || (prefixes != null && raw.startsWith("@@"))) {
                if (opened) rememberPrefix(prefixes, ambiguous, cur, currentFile, buf);
                if (raw.startsWith("diff --git ")) currentFile = newPath(raw);
                cur = null;
                buf = null;
                continue;
            }
            if (isMeta(raw)) continue;
            // 删除行（- 开头，文件头 --- 已被 isMeta 拦截）是「旧状态」：把它收进方法体，
            // 会把已被改掉的旧实现当成现行代码（如基线的 try-with-resources 让 R6 误判资源已关闭）。
            // c07/c08 这类纯新增 diff 不受影响。
            if (raw.startsWith("-")) {
                String deleted = stripPrefix(raw);
                if (cur != null && !isComment(deleted)) {
                    removed.append(deleted).append('\n');
                    String check = CommentVerifier.stripStrings(deleted);
                    if (BoundaryRegression.nullSubject(check) != null || BoundaryRegression.boundsCheck(check).isPresent()
                            || check.matches("\\s*if\\s*\\(\\s*[\\w$]+\\.isEmpty\\(\\)\\s*\\).*")) {
                        removedChecks.add(check);
                    }
                }
                continue;
            }
            String code = stripPrefix(raw);
            if (code.isEmpty() || isComment(code)) continue;

            if (cur == null) {
                Matcher m = DECL.matcher(code);
                if (!m.matches() || CONTROL.contains(m.group(1))) continue;
                cur = m.group(1);
                removedChecks.clear();
                added.setLength(0);
                removed.setLength(0);
                depth = 0;
                lines = 0;
                opened = false;
                buf = new StringBuilder();
            }

            if (raw.startsWith("+")) added.append(code).append('\n');
            buf.append(code).append('\n');
            lines++;
            // 括号计数要去掉字符串内容：SQL 里的 '{' 会把深度算歪，方法就永远闭不上
            String bare = CommentVerifier.stripStrings(code);
            depth += count(bare, '{') - count(bare, '}');
            if (!opened && bare.indexOf('{') >= 0) opened = true;

            if (opened && depth <= 0) {
                if (bodies.putIfAbsent(cur, new Slice(currentFile, buf.toString(), List.copyOf(removedChecks),
                        added.toString(), removed.toString())) != null) ambiguous.add(cur);
                cur = null;
                buf = null;
            } else if (!opened && lines >= MAX_SIGNATURE_LINES) {
                // 迟迟没有方法体：放弃，别把后面的代码当成本方法的内容
                cur = null;
                buf = null;
            }
        }
        if (opened) rememberPrefix(prefixes, ambiguous, cur, currentFile, buf);
        return bodies;
    }

    /**
     * repo 模式补片：读每个变更文件的完整内容，用「方法体是否与 diff 里变更的精确行号相交」
     * 来判定是否属于本次改动——只补被触及的方法，未改方法一律不进切片（保精度，不制造误报）。
     */
    private static Map<String, Slice> enrichFromFiles(String diffText, Path repoRoot, Set<String> ambiguous) {
        Map<String, Slice> extra = new LinkedHashMap<>();
        Map<String, Set<Integer>> changed = changedNewLines(diffText);
        for (Map.Entry<String, Set<Integer>> en : changed.entrySet()) {
            String rel = en.getKey();
            Set<Integer> lines = en.getValue();
            if (lines.isEmpty()) continue;
            Path file = repoRoot.resolve(rel);
            if (!Files.isRegularFile(file)) continue;
            String content;
            try {
                content = Files.readString(file);
            } catch (IOException e) {
                continue;
            }
            for (FullMethod m : parseFileMethods(content)) {
                boolean touched = false;
                for (int ln : lines) {
                    if (ln >= m.start && ln <= m.end) { touched = true; break; }
                }
                if (touched && extra.putIfAbsent(m.name, new Slice(rel, m.body)) != null) ambiguous.add(m.name);
            }
        }
        ambiguous.forEach(extra::remove);
        return extra;
    }

    /** diff 里每个文件区块对应的「新文件变更行号」集合（用于判定方法是否被本次改动触及）。 */
    private static Map<String, Set<Integer>> changedNewLines(String diffText) {
        Map<String, Set<Integer>> map = new LinkedHashMap<>();
        String cur = "";
        int newLine = 0;
        for (String raw : diffText.split("\\R")) {
            if (raw.startsWith("diff --git ")) {
                cur = newPath(raw);
                map.putIfAbsent(cur, new LinkedHashSet<>());
                continue;
            }
            if (raw.startsWith("@@")) {
                Matcher h = HUNK.matcher(raw);
                if (h.find()) newLine = Integer.parseInt(h.group(1));
                continue;
            }
            if (raw.isEmpty() || raw.startsWith("--- ") || raw.startsWith("+++ ")) continue;
            if (cur.isEmpty()) continue;
            Set<Integer> set = map.get(cur);
            if (set == null) continue;
            char c = raw.charAt(0);
            if (c == '+') {
                set.add(newLine);
                newLine++;
            } else if (c == ' ') {
                newLine++;
            }
        }
        return map;
    }

    /** 从完整文件内容里切出所有方法的声明行区间与正文（与 diff 无关，供补片用）。 */
    private record FullMethod(String name, int start, int end, String body) {
    }

    private static List<FullMethod> parseFileMethods(String content) {
        List<FullMethod> out = new ArrayList<>();
        String[] lines = content.split("\\R");
        int n = lines.length;
        int i = 0;
        while (i < n) {
            String code = lines[i].trim();
            Matcher m = DECL.matcher(code);
            if (!m.matches() || CONTROL.contains(m.group(1))) { i++; continue; }
            String name = m.group(1);
            int start = i + 1;            // 1-based
            int depth = 0;
            boolean opened = false;
            int j = i;
            StringBuilder buf = new StringBuilder();
            for (; j < n; j++) {
                buf.append(lines[j]).append('\n');
                String bare = CommentVerifier.stripStrings(lines[j]);
                depth += count(bare, '{') - count(bare, '}');
                if (!opened && bare.indexOf('{') >= 0) opened = true;
                if (opened && depth <= 0) break;
            }
            int end = j + 1;              // 1-based 闭区间
            out.add(new FullMethod(name, start, end, buf.toString()));
            i = j + 1;
        }
        return out;
    }

    /** 从 {@code diff --git a/X b/X} 取出新路径。取不到就留空，调用方仍有兜底。 */
    private static String newPath(String line) {
        int i = line.lastIndexOf(" b/");
        return i >= 0 ? line.substring(i + 3).trim() : "";
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    /** 去掉 diff 行首的 {@code +/-/空格} 标记，得到代码本身。 */
    private static String stripPrefix(String line) {
        if (line.isEmpty()) return "";
        char c = line.charAt(0);
        if (c == '+' || c == '-' || c == ' ' || c == '\t') return line.substring(1).trim();
        return line.trim();
    }

    private static boolean isComment(String code) {
        return code.startsWith("//") || code.startsWith("/*") || code.startsWith("*");
    }

    private static boolean isMeta(String line) {
        return line.startsWith("diff ") || line.startsWith("index ") || line.startsWith("--- ")
                || line.startsWith("+++ ") || line.startsWith("@@")
                || line.startsWith("new file mode") || line.startsWith("deleted file mode")
                || line.startsWith("similarity index") || line.startsWith("rename ");
    }
}
