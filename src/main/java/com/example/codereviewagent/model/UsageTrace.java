package com.example.codereviewagent.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次评审的模型调用账本：每次真实的 LLM 调用记一条，含类型、目标、prompt/completion token 与耗时。
 * <p>
 * 为什么要它：报告里的「召回 / 位置精确率 / 幻觉拦截率」评的都是<b>结果</b>，
 * 但本地 7B 的成本是<b>过程</b>——一次评审会打几次模型、每次喂多少 token，
 * 原先只能靠控制台日志和秒表猜。这里的数字来自 Ollama 实际返回的 usage
 * ({@code prompt_eval_count} / {@code eval_count})，不是按字符数估的。
 * <p>
 * 两点口径必须说清：
 * <ol>
 *   <li>best-of-2 的两次采样算两次调用。沉默时第一次就返回、第二次补抽也照样记账——
 *       「实际付了多少钱」才是这本账要回答的问题。</li>
 *   <li>模型不返回 usage 时记 0，并在报告里明写「模型未返回 token 计数」。
 *       宁可显示缺口，也不拿字符数冒充 token。</li>
 * </ol>
 * 本类纯可观测性：只记录，不参与任何评审判定，也不改变报告正文的意见区。
 */
public record UsageTrace(int calls, long promptTokens, long completionTokens,
                         long totalTokens, List<Call> details) {

    /** 单次调用。kind 为调用类型（主调用 / 补问 / 定向补问），target 为目标方法或「方法·规则」。 */
    public record Call(String kind, String target, long promptTokens,
                       long completionTokens, long elapsedMs, Integer estimatedPromptTokens,
                       Integer contextWindow) {
        public Call(String kind, String target, long promptTokens, long completionTokens, long elapsedMs) {
            this(kind, target, promptTokens, completionTokens, elapsedMs, null, null);
        }

        public Long promptEstimateError() {
            return estimatedPromptTokens == null || promptTokens == 0 ? null : promptTokens - estimatedPromptTokens;
        }

        public Boolean contextLimitSuspected() {
            if (contextWindow == null) return null;
            if (estimatedPromptTokens >= contextWindow) return true;
            return promptTokens == 0 ? null : totalTokens() >= contextWindow;
        }

        public long totalTokens() {
            return promptTokens + completionTokens;
        }
    }

    /** 空账本：早退路径（空 diff / 全忽略）与模型未接线时使用。 */
    public static final UsageTrace EMPTY = new UsageTrace(0, 0L, 0L, 0L, List.of());

    public UsageTrace {
        details = details == null ? List.of() : List.copyOf(details);
    }

    /** 结构化输出，供评审接口与 eval report 复用同一套字段口径。 */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("calls", calls);
        m.put("promptTokens", promptTokens);
        m.put("completionTokens", completionTokens);
        m.put("totalTokens", totalTokens);
        List<Map<String, Object>> ds = new ArrayList<>();
        for (Call c : details) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("kind", c.kind());
            d.put("target", c.target());
            d.put("promptTokens", c.promptTokens());
            d.put("completionTokens", c.completionTokens());
            d.put("totalTokens", c.totalTokens());
            d.put("elapsedMs", c.elapsedMs());
            d.put("estimatedPromptTokens", c.estimatedPromptTokens());
            d.put("promptEstimateError", c.promptEstimateError());
            d.put("contextWindow", c.contextWindow());
            d.put("contextLimitSuspected", c.contextLimitSuspected());
            ds.add(d);
        }
        m.put("details", ds);
        return m;
    }

    /**
     * 报告里的一行汇总。以 {@code ▸} 开头，与现有统计行风格一致；
     * 评测打分只认 √/△/× 区与 `[Rn]` 意见头，这行不会被当成意见或分区。
     */
    public String summaryLine() {
        if (calls == 0) return "▸ 模型调用：本轮未调用模型（空 diff / 全部命中忽略规则 / 已取消）。";
        Map<String, Integer> byKind = new LinkedHashMap<>();
        for (Call c : details) byKind.merge(c.kind(), 1, Integer::sum);
        StringBuilder parts = new StringBuilder();
        byKind.forEach((k, n) -> {
            if (parts.length() > 0) parts.append(" / ");
            parts.append(k).append(' ').append(n).append(" 次");
        });
        String miss = totalTokens == 0 ? "（模型未返回 token 计数，不以字符数估算）" : "";
        long contextWarnings = details.stream().filter(call -> Boolean.TRUE.equals(call.contextLimitSuspected())).count();
        String budgetWarning = contextWarnings == 0 ? "" : "\n▸ 有 " + contextWarnings
                + " 次调用可能触及上下文窗口，请查看逐次 token 统计。";
        return "▸ 模型调用与 token：共 " + calls + " 次（" + parts + "）；prompt "
                + promptTokens + " + completion " + completionTokens + " = "
                + totalTokens + " token" + miss + "。" + budgetWarning;
    }

    /**
     * 可变采集器。作用域严格限定在单次评审的一个线程内（{@link #snapshot()} 后即封存），
     * 不跨请求共享——本地工具不做 job 隔离，但账本不能互相串。
     */
    public static final class Collector {
        private final List<Call> calls = new ArrayList<>();

        public void record(String kind, String target, long promptTokens,
                           long completionTokens, long elapsedMs) {
            calls.add(new Call(kind, target, promptTokens, completionTokens, elapsedMs));
        }

        public void record(String kind, String target, long promptTokens, long completionTokens,
                           long elapsedMs, int estimatedPromptTokens, int contextWindow) {
            calls.add(new Call(kind, target, promptTokens, completionTokens, elapsedMs,
                    estimatedPromptTokens, contextWindow));
        }

        /** 是否已记到任何一次带 token 的调用（模型可能不返回 usage）。 */
        public boolean anyCall() {
            return !calls.isEmpty();
        }

        public UsageTrace snapshot() {
            if (calls.isEmpty()) return EMPTY;
            long p = 0, c = 0;
            for (Call call : calls) {
                p += call.promptTokens();
                c += call.completionTokens();
            }
            return new UsageTrace(calls.size(), p, c, p + c, List.copyOf(calls));
        }
    }
}
