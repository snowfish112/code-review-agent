package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 评审反馈沉淀（借鉴 BitsAI-CR 的两个机制，做轻量本地版）：
 * <ol>
 *   <li><b>Outdated Rate</b>：记录每条意见对应的文件/行号/代码片段，下次评审同一仓库时检查
 *       那段代码是否已被修改——改了就视作"被采纳"。准确率只说明"说得对不对"，
 *       不说明"有没有人照做"，这个指标补的就是后者。字节 18 周把精确率从 25% 提到 75%，
 *       靠的就是盯这类真实反馈而不是人工标注。</li>
 *   <li><b>规则命中统计</b>：把意见里的规则 ID 聚合计数，它是"动态规则黑名单"的数据基础——
 *       某条规则总误报就停用，某条从没触发过说明覆盖冗余。</li>
 * </ol>
 * 持久化是单个 JSON 文件（{@code review.history-file}），不引数据库。
 */
@Service
public class ReviewHistoryService {
    private static final Logger log = LoggerFactory.getLogger(ReviewHistoryService.class);

    /**
     * 一条被评审意见的沉淀记录。file 为仓库相对路径。
     * snippet = 被评论方法在沉淀时的<b>方法体原文</b>（多行、保留缩进与文件原有换行符），
     * 采纳判定就是「这段原文在当前文件里还找不找得到」。旧记录里若只有一行（历史数据
     * 或锚定失败时的回退），判定口径相同，无需额外字段，JSON 结构保持兼容。
     */
    public record Entry(String repo, String file, int line, String ruleId, String snippet, String ts) {
    }

    /** Outdated Rate 汇总。total=0 时输出空串（首次评审没有历史可比）。 */
    public record Outdated(int total, int changed) {
        @Override
        public String toString() {
            if (total == 0) return "";
            int pct = changed * 100 / total;
            return "📉 上次评审沉淀 " + total + " 条意见，其中 " + changed
                    + " 条对应的代码行本次已修改（隐含采纳率 " + pct + "%）。";
        }
    }

    /**
     * 单条沉淀意见的前端视图（去掉 repo 字段，避免在前端暴露绝对路径）。
     * adopted=对应代码已被修改（隐含采纳）；currentRound=属于最近一轮评审，前端据此把本轮全部列出。
     */
    public record EntryView(String file, int line, String ruleId, String snippet, String ts,
                            boolean adopted, boolean currentRound) {}

    /** 前端「采纳反馈」卡片用的结构化视图：Outdated Rate + 规则命中 TOP + 近期沉淀。 */
    public record HistoryView(int total, int changed, int pct,
                              List<String> ruleTop, List<EntryView> recent) {}

    private static final long MAX_AGE_DAYS = 90;
    private static final int MAX_ENTRIES = 500;

    /** 同一轮评审的沉淀写入集中在报告生成那一两秒；离最新条超过这个窗口就算更早轮次。 */
    private static final long ROUND_WINDOW_SECONDS = 15;
    /** 本轮全部展示（给个硬上限防异常数据撑爆页面）；更早轮次只带最近若干条。 */
    private static final int CURRENT_ROUND_MAX = 200;
    private static final int OLDER_ROUND_MAX = 10;

    /** JSON 存储结构。 */
    public static class Store {
        public List<Entry> entries = new ArrayList<>();
        public Map<String, Integer> ruleHits = new LinkedHashMap<>();
    }

    private static final Pattern HUNK = Pattern.compile("\\+(\\d+)");

    private final Path storeFile;
    private final ObjectMapper om = new ObjectMapper();
    private final Object lock = new Object();
    private Store store;

    public ReviewHistoryService(@Value("${review.history-file:review-history.json}") String storePath) {
        this.storeFile = Path.of(storePath);
    }

    // ---------- 供流水线调用 ----------

    /**
     * 单条采纳判定（与 {@link #computeFor} 同一口径）：被评论方法的改前方法体原文
     * 在当前文件里找不到了 = 被改过 = 隐含采纳。供 computeFor 与 historyView 共用，口径不分裂。
     * <p>
     * 判定逻辑本身一直没错，错的是沉淀里存了什么：AST 把行号重写成方法范围后，
     * 锚定正则只取首数字 → 存进方法声明行 → 「改了方法体、签名没动」永远判不采纳，
     * 「只改签名、bug 没修」反而判采纳。改由 {@link MethodBodySnippet} 存方法体原文后，
     * 两种情况都自然判对，且本方法无需改动、旧实例读同一份 JSON 也立刻生效。
     */
    private boolean isAdopted(Entry e) {
        if (e.snippet() == null || e.snippet().isBlank()) return false;   // 没锚定到片段，无从判定
        try {
            return !Files.readString(Path.of(e.repo(), e.file())).contains(e.snippet());
        } catch (IOException readFailed) {
            return true;   // 文件都没了，当然算改过
        }
    }

    /** 只读地算出某仓库的 Outdated：被评论的代码片段在当前文件里找不到了 = 被改过 = 隐含采纳。不改变存储，供 summarize 与 historyView 共用。 */
    private Outdated computeFor(String repoPath) {
        String norm = norm(repoPath);
        List<Entry> mine = store.entries.stream()
                .filter(e -> e.repo() != null && !e.repo().isBlank() && norm.equals(norm(e.repo())))
                .toList();
        int changed = 0;
        for (Entry e : mine) {
            if (isAdopted(e)) changed++;
        }
        return new Outdated(mine.size(), changed);
    }

    /**
     * 汇总该仓库上次沉淀意见的采纳情况，并顺手做记录保鲜（90 天过期、总量封顶）。
     * 判定标准：被评论的代码片段在当前文件里还找得到吗？找不到 = 被改过 = 隐含采纳。
     */
    public Outdated summarize(String repoPath) {
        synchronized (lock) {
            ensureLoaded();
            Outdated o = computeFor(repoPath);
            Instant cutoff = Instant.now().minus(Duration.ofDays(MAX_AGE_DAYS));
            store.entries.removeIf(e -> e.ts() == null || e.ts().isBlank()
                    || Instant.parse(e.ts()).isBefore(cutoff));
            save();
            return o;
        }
    }

    /** 沉淀本轮意见 + 合并规则命中计数。 */
    public void record(List<Entry> newEntries, Map<String, Integer> hits) {
        synchronized (lock) {
            ensureLoaded();
            store.entries.addAll(newEntries.stream()
                    .map(e -> new Entry(
                            e.repo() == null || e.repo().isBlank() ? "" : norm(e.repo()),
                            e.file().replace('\\', '/'),
                            e.line(), e.ruleId(), e.snippet(), e.ts()))
                    .toList());
            if (store.entries.size() > MAX_ENTRIES) {
                store.entries = new ArrayList<>(store.entries.subList(store.entries.size() - MAX_ENTRIES, store.entries.size()));
            }
            hits.forEach((k, v) -> store.ruleHits.merge(k, v, Integer::sum));
            save();
        }
    }

    /** 控制台/报告里的一行规则命中摘要。 */
    public String ruleStatsLine() {
        synchronized (lock) {
            ensureLoaded();
            String top = store.ruleHits.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(6)
                    .map(e -> e.getKey() + "×" + e.getValue())
                    .collect(Collectors.joining(" "));
            return "■ 规则命中累计: " + (top.isBlank() ? "暂无" : top);
        }
    }

    /**
     * 前端「采纳反馈」卡片的结构化视图：只读计算 Outdated Rate、规则命中 TOP、近期沉淀意见。
     * 与 summarize 的区别：不触发过期清理、不写盘，纯查询。
     */
    public HistoryView historyView(String repoPath) {
        synchronized (lock) {
            ensureLoaded();
            Outdated o = computeFor(repoPath);
            int pct = o.total() == 0 ? 0 : o.changed() * 100 / o.total();
            List<String> ruleTop = store.ruleHits.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(6)
                    .map(e -> e.getKey() + "×" + e.getValue())
                    .collect(Collectors.toList());
            String norm = norm(repoPath);
            List<Entry> mine = store.entries.stream()
                    .filter(e -> e.repo() != null && !e.repo().isBlank() && norm.equals(norm(e.repo())))
                    .collect(Collectors.toList());
            Collections.reverse(mine);   // 最近沉淀的排前面（Java 17 无 List.reversed）
            // 旧实现写死 limit(10)：2026-11-14 实弹一轮沉淀 12 条，最先写入的 2 条
            //（R7@searchByCustomer、R6@exportSnapshot）刚沉淀就从这个视图里消失，
            // 而且跨轮次混在一起，历史越攒越挤。改为「本轮全部 + 更早最近 10 条」，
            // 并给每条打 currentRound 标记，前端按轮次分组展示。
            Instant anchor = mine.isEmpty() ? null : parseTs(mine.get(0).ts());
            List<EntryView> recent = new ArrayList<>();
            int currentTaken = 0, olderTaken = 0;
            for (Entry e : mine) {
                boolean current = anchor != null && sameRound(e.ts(), anchor);
                if (current) {
                    if (currentTaken++ >= CURRENT_ROUND_MAX) continue;
                } else {
                    if (olderTaken++ >= OLDER_ROUND_MAX) continue;
                }
                recent.add(new EntryView(e.file(), e.line(), e.ruleId(), e.snippet(), e.ts(),
                        isAdopted(e), current));
            }
            return new HistoryView(o.total(), o.changed(), pct, ruleTop, recent);
        }
    }

    private static boolean sameRound(String ts, Instant anchor) {
        Instant t = parseTs(ts);
        return t != null && !t.isBefore(anchor.minusSeconds(ROUND_WINDOW_SECONDS))
                && !t.isAfter(anchor.plusSeconds(ROUND_WINDOW_SECONDS));
    }

    /** 老数据可能没时间戳或格式不合法：不抛异常，判不了就归到「更早轮次」。 */
    private static Instant parseTs(String ts) {
        if (ts == null || ts.isBlank()) return null;
        try {
            return Instant.parse(ts);
        } catch (java.time.format.DateTimeParseException bad) {
            return null;
        }
    }

    // ---------- diff 解析 ----------

    /**
     * 从 diff 中抽出"新增行"的行号 → 内容映射，按文件分组。
     * 用于给意见锚定代码片段（记录的是被评论那行的新代码）。
     */
    public static Map<String, Map<Integer, String>> extractAddedLines(String diff) {
        Map<String, Map<Integer, String>> result = new LinkedHashMap<>();
        String curFile = null;
        int newLine = -1;
        for (String line : diff.split("\\R", -1)) {
            if (line.startsWith("diff --git ")) {
                int idx = line.indexOf(" b/");
                curFile = idx >= 0 ? line.substring(idx + 3).trim() : null;
                continue;
            }
            if (line.startsWith("@@")) {
                Matcher m = HUNK.matcher(line);
                newLine = m.find() ? Integer.parseInt(m.group(1)) : -1;
                continue;
            }
            if (curFile == null || newLine < 0) continue;
            if (line.startsWith("+++") || line.startsWith("---") || line.startsWith("\\ ")) continue;
            if (line.startsWith("+")) {
                result.computeIfAbsent(curFile, k -> new LinkedHashMap<>()).put(newLine, line.substring(1));
                newLine++;
            } else if (line.startsWith("-")) {
                // 旧行不占新文件行号
            } else {
                newLine++;   // 上下文行
            }
        }
        return result;
    }

    /** 在新增行里找意见指向的那行（行号允许 ±2 的偏差，模型给行号常偏一点）。 */
    public static String snippetFor(Map<Integer, String> lines, int line) {
        for (int d : new int[]{0, -1, 1, -2, 2}) {
            String s = lines.get(line + d);
            if (s != null && !s.isBlank()) return s.trim();
        }
        return null;
    }

    /**
     * 从磁盘现行文件取第 line 行（1 起，±2 兜底），供锚点回退。
     * 场景：被评论的行不在 diff 新增行里——catch 内部只改一行时方法声明行是上下文
     * （cra-test-repo 的 R5·process 实测漏记），此时锚在现行代码上同样成立：
     * 沉淀要回答的是「这段代码后来有没有被改」，现行代码行就是那个锚。
     */
    public static String lineAt(java.nio.file.Path file, int line) {
        try {
            java.util.List<String> ls = Files.readAllLines(file);
            for (int d : new int[]{0, -1, 1, -2, 2}) {
                int idx = line - 1 + d;
                if (idx >= 0 && idx < ls.size() && !ls.get(idx).isBlank()) {
                    return ls.get(idx).trim();
                }
            }
        } catch (java.io.IOException readFailed) {
            // 读不到就放弃，宁缺毋错
        }
        return null;
    }

    // ---------- 存储 ----------

    private void ensureLoaded() {
        if (store != null) return;
        try {
            if (Files.exists(storeFile)) {
                store = om.readValue(storeFile.toFile(), Store.class);
            } else {
                store = new Store();
            }
        } catch (IOException e) {
            // 存储文件坏了不能拖垮评审主流程：从空开始，下次覆盖
            store = new Store();
        }
    }

    private void save() {
        try {
            // 原子写：进程中断也不会留下半截 JSON（否则下次启动读它会抛解析异常）
            AtomicJsonWriter.write(om, storeFile, store);
        } catch (IOException e) {
            log.warn("[history] 写入失败（评审不受影响）: " + e.getMessage());
        }
    }

    private static String norm(String p) {
        return Path.of(p).toAbsolutePath().normalize().toString();
    }
}
