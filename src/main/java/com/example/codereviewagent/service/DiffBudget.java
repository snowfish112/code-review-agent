package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 上下文预算与 diff 裁剪（从 {@link CodeReviewService} 外提，行为不变）。
 * <p>
 * 单一真相源是 {@link #NUM_CTX}：diff 上限由它推导，避免「字符数」与「token 数」各说各话。
 * 为什么独立成类：预算规则（窗口/输出预留/提示词开销/文件数上限）与裁剪算法内聚在一起，
 * 调窗口或换模型时只改这一个文件；编排类不再背着这 150 行常数与边界条件。
 */
final class DiffBudget {

    private static final Logger log = LoggerFactory.getLogger(DiffBudget.class);

    private DiffBudget() {
    }

    /**
     * 显式声明的上下文窗口。不设时 Ollama 用默认值（实测 4096），大 diff 会被静默截断。
     * <p>
     * 为什么不设 8192：实测生效（`/api/ps` 的 context_length 确实变成 8192），但代价是
     * 首次加载从约 17s 涨到 193s（换窗口会强制重载模型 + 重新分配 KV cache），
     * 且 55K 字符的 diff 单请求 7 分钟未返回。本机是纯 CPU 推理（size_vram=0），
     * 不值得为多 4K 窗口付这个代价。要调大就改这里，预算会自动跟着变。
     */
    static final int NUM_CTX = 4096;
    /** 预留给模型输出的 token（评审意见实测 150–300 token，留足余量防截断） */
    static final int OUTPUT_RESERVE = 768;
    /**
     * 固定提示词开销：COMMON（约 110）+ 任务说明与 legend（约 280）+ 围栏（约 40）。
     * 规则清单压缩成 legend 后此值下降，diff 预算相应变大；此值必须与实际提示词同步，
     * 漏算会挤占 diff（宁可略高估，不能低估）。
     */
    static final int PROMPT_OVERHEAD = 620;
    /** diff 可用的 token 预算 = 窗口 - 输出预留 - 提示词开销 */
    static final int DIFF_TOKEN_BUDGET = NUM_CTX - OUTPUT_RESERVE - PROMPT_OVERHEAD;
    /*
     * 安全余量是否足够，用实测而不是拍脑袋：2026-12-17 整改验证轮（三组 hold-out、18 次真实调用）
     * 显示字符比例估算比 Ollama 实际 prompt_eval_count 高 130–272 token（偏高＝保守方向），
     * 实际 prompt 最高 1783 + 输出 52 = 1835 token，远低于 4096，未出现静默截断。
     * 因此不收紧 PROMPT_OVERHEAD 与 OUTPUT_RESERVE：宁可略付预算余量，也不让低估导致截断。
     * 逐次调用的估算值、偏差与上下文触顶标志记录在 UsageTrace，口径见 toMap()。
     */
    /** 单次最多评审的变更文件数（防止几百个小文件稀释注意力，与 token 预算互为兜底） */
    static final int MAX_FILES = 15;

    /** 裁剪结果：正文 + 给模型的说明 + 给用户的警示，三者一起返回，杜绝"截断后装作没截断"。 */
    record FittedDiff(String text, String modelNote, String userWarning) {
    }

    /**
     * 把 diff 裁到 token 预算内：优先按文件区块取舍，单个区块超预算时按行截断。
     * 与旧实现的区别：旧版按"字符数"上限切（24000 字符），而模型窗口按"token"算，
     * 两者没有换算关系，结果是大 diff 被 Ollama 静默截掉一半，调用方毫不知情。
     */
    static FittedDiff fitDiff(String diff, int maxFiles) {
        List<String> blocks = splitByFile(diff);

        StringBuilder out = new StringBuilder();
        int kept = 0;
        boolean truncated = false;
        boolean partial = false;   // 第一个文件就被切成两半（此时"丢弃文件数"为 0，但仍然是截断）

        for (String block : blocks) {
            if (kept >= maxFiles) {
                truncated = true;
                break;
            }
            int remaining = DIFF_TOKEN_BUDGET - estimateTokens(out);
            if (estimateTokens(block) <= remaining) {
                out.append(block);
                kept++;
            } else {
                // 放不下这个文件：若还没放入任何文件，尽量塞入它的前半部分，保证不至于一条意见都没有
                if (kept == 0) {
                    String head = headWithinBudget(block, remaining);
                    if (!head.isBlank()) {
                        out.append(head);
                        kept++;
                        partial = true;
                    }
                }
                truncated = true;
                break;
            }
        }

        FittedDiff result;
        if (!truncated) {
            result = new FittedDiff(out.toString(), "", "");
        } else {
            String scope = partial
                    ? "只包含第 1 个文件的前半部分"
                    : "只包含前 " + kept + "/" + blocks.size() + " 个文件";
            String note = "\n[diff 已按模型上下文窗口截断，" + scope + "，其余变更未纳入]\n";
            String warning = "△ 变更过大：按模型上下文窗口（" + NUM_CTX + " token，diff 预算 "
                    + DIFF_TOKEN_BUDGET + " token）" + scope + "，其余变更未包含在内，以下意见不覆盖它们。\n\n";
            result = new FittedDiff(out.toString(), note, warning);
        }
        log.info("[budget] 输入 " + estimateTokens(diff) + " token / " + blocks.size()
                + " 个文件 -> 保留 " + kept + " 个 / " + estimateTokens(result.text())
                + " token（预算 " + DIFF_TOKEN_BUDGET + "）" + (truncated ? " [已截断]" : ""));
        return result;
    }

    /** 以 "diff --git " 为界切分文件区块；裸 diff（无该头）整体作为一个区块。 */
    static List<String> splitByFile(String diff) {
        List<String> blocks = new ArrayList<>();
        if (!diff.contains("diff --git ")) {
            blocks.add(diff.endsWith("\n") ? diff : diff + "\n");
            return blocks;
        }
        StringBuilder cur = null;
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                if (cur != null) blocks.add(cur.toString());
                cur = new StringBuilder();
            }
            if (cur != null) cur.append(line).append('\n');
        }
        if (cur != null) blocks.add(cur.toString());
        return blocks;
    }

    /** 按行填充，直到用完预算。 */
    static String headWithinBudget(String block, int budget) {
        if (budget <= 0) return "";
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (String line : block.split("\n", -1)) {
            int cost = estimateTokens(line) + 1;   // +1 为换行
            if (used + cost > budget) break;
            sb.append(line).append('\n');
            used += cost;
        }
        return sb.toString();
    }

    /**
     * 保守估算 token 数，不引入分词器依赖：
     * CJK 字符约 1 token/字，其余（英文、符号、缩进）约 0.3 token/字符。
     * 用于"宁少勿多"的预算判断，不做精确计量。
     */
    static int estimateTokens(CharSequence s) {
        if (s == null || s.length() == 0) return 0;
        int cjk = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            }
        }
        int other = s.length() - cjk;
        return cjk + (int) Math.ceil(other * 0.3);
    }
}
