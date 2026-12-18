package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 人工判定清单（本地 JSON，不引数据库）。verdict 只有两种：
 * <ul>
 *   <li>{@code fp}——人工确认这条意见是误报；</li>
 *   <li>{@code ok}——人工核对代码后确认这条意见说对了。</li>
 * </ul>
 * 为什么需要：确定性校验门只能核实「引用的实体存在」和「规则形态在方法里成立」，
 * 核实不了「意见结论是否说对」。真实仓库实弹里 R1@computeFee 位置对、结论写成
 * 「== 误写为 =」（真雷其实是整数除法截断），照样进了「已核实」区。这类语义幻觉
 * 程序层判不出来，唯一的可靠来源是人对着代码逐条确认。
 * <p>
 * 这份清单有三个用途：① 给用户一个「这条我看过了」的入口，别让报告看起来
 * 全是结论；② 累计哪些规则最常被标误报，作为动态黑名单的依据；
 * ③ 它是「内容准确率」唯一诚实的分母来源——只有 fp 没有 ok 时算不出准确率，
 * 必须等人对同一批意见给出双向判定。
 * <p>
 * 刻意不做的事：<b>不拿这份清单自动过滤后续评审意见</b>。按正文哈希过滤很容易因为
 * 措辞漂移失效，更危险的是一旦错标就把真问题永久静默——宁可每轮再显示一次。
 * 同一条意见改判（fp ↔ ok）只覆盖原记录，不新增条目。
 */
@Service
public class FalsePositiveStore {

    private static final Logger log = LoggerFactory.getLogger(FalsePositiveStore.class);

    /**
     * 一条人工判定的意见。key 是定位字段 + 正文的短哈希，用于幂等与改判。
     * verdict 缺省（旧格式文件没有这一列）时按 {@code fp} 读，保证旧清单不失效。
     */
    public record Entry(String key, String ruleId, String file, String method,
                        String text, String ts, String verdict) {
        public Entry {
            verdict = "ok".equals(verdict) ? "ok" : "fp";
        }
    }

    /** JSON 存储结构。 */
    public static class Store {
        public List<Entry> entries = new ArrayList<>();
    }

    private final ObjectMapper om = new ObjectMapper();
    private final Path storeFile;
    private Store store = new Store();

    public FalsePositiveStore(
            @Value("${review.false-positive-file:false-positives.json}") String storePath) {
        this.storeFile = Path.of(storePath);
        load();
    }

    /** 文件坏掉不能拖垮整个应用：从空开始，下次写入覆盖。与 review-history 同一容错口径。 */
    private void load() {
        try {
            if (java.nio.file.Files.exists(storeFile)) {
                store = om.readValue(storeFile.toFile(), Store.class);
            }
        } catch (IOException e) {
            log.warn("[false-positive] 存储读取失败，按空清单启动: " + e.getMessage());
            store = new Store();
        }
        if (store == null || store.entries == null) store = new Store();
    }

    private void save() {
        try {
            // 原子写：与 review-history 同一容错口径，进程中断不留半截 JSON
            AtomicJsonWriter.write(om, storeFile, store);
        } catch (IOException e) {
            log.warn("[false-positive] 写入失败（评审不受影响）: " + e.getMessage());
        }
    }

    public synchronized List<Entry> list() {
        return List.copyOf(store.entries);
    }

    /** 兼容旧调用：默认是「误报」。 */
    public synchronized Entry mark(String ruleId, String file, String method, String text) {
        return mark(ruleId, file, method, text, "fp");
    }

    /**
     * 幂等标记 / 改判：同一条意见重复点不产生两条；fp ↔ ok 翻转时覆盖原记录，
     * 时间戳保留首次标注时间（改判不是重新标注）。正文为空时拒绝写入。
     */
    public synchronized Entry mark(String ruleId, String file, String method, String text,
                                   String verdict) {
        if (text == null || text.isBlank()) return null;
        String v = "ok".equals(verdict) ? "ok" : "fp";
        String key = keyOf(ruleId, file, method, text);
        for (int i = 0; i < store.entries.size(); i++) {
            Entry old = store.entries.get(i);
            if (!key.equals(old.key())) continue;
            if (v.equals(old.verdict())) return old;
            Entry changed = new Entry(old.key(), old.ruleId(), old.file(), old.method(),
                    old.text(), old.ts(), v);
            store.entries.set(i, changed);
            save();
            return changed;
        }
        Entry e = new Entry(key, s(ruleId), s(file), s(method), text, Instant.now().toString(), v);
        store.entries.add(e);
        save();
        return e;
    }

    public synchronized boolean unmark(String key) {
        boolean removed = store.entries.removeIf(e -> key.equals(e.key()));
        if (removed) save();
        return removed;
    }

    /**
     * 汇总给趋势页：总数、按规则分布，以及内容准确率所需的分子分母。
     * <p>
     * 内容准确率 = 人工确认属实 / 已人工核过的意见（fp + ok）。分母只含人工核过的，
     * 没核的不算对也不算错，所以它是「已标注样本内的准确率」，不是全量准确率。
     * 一条都没核过时 contentAccuracy 为 null，前端据此显示「—」，绝不默认满分。
     */
    public synchronized Map<String, Object> stats() {
        Map<String, Integer> byRule = new LinkedHashMap<>();
        int fp = 0, ok = 0;
        for (Entry e : store.entries) {
            byRule.merge(e.ruleId() == null ? "-" : e.ruleId(), 1, Integer::sum);
            if ("ok".equals(e.verdict())) ok++; else fp++;
        }
        int labeled = fp + ok;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", store.entries.size());
        m.put("byRule", byRule);
        m.put("falsePositives", fp);
        m.put("confirmed", ok);
        m.put("labeled", labeled);
        m.put("contentAccuracy", labeled == 0 ? null : (double) ok / labeled);
        return m;
    }

    /** 短哈希：只用于幂等键与 URL，不承载语义；正文措辞一变就是新键，符合「不自动过滤」的取舍。 */
    public static String keyOf(String ruleId, String file, String method, String text) {
        String raw = s(ruleId) + "|" + s(file) + "|" + s(method) + "|" + s(text);
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static String s(String v) {
        return v == null ? "" : v;
    }
}
