package com.example.codereviewagent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.example.codereviewagent.service.CodeReviewService.Item;
import com.example.codereviewagent.service.CodeReviewService.RuleGap;

final class SupplementPolicy {
    private SupplementPolicy() {}

    static List<String> suspiciousMethods(List<String> uncovered,
                                          Map<String, MethodBodies.Slice> slices,
                                          java.util.function.Predicate<String> enabled) {
        return uncovered.stream().filter(method -> {
            MethodBodies.Slice slice = slices.get(method);
            return slice == null || CommentVerifier.anySignatureApplies(slice.body(), enabled);
        }).sorted(java.util.Comparator
                .comparingInt((String method) -> suspicionScoreOf(method, slices, enabled))
                .reversed())   // 稳定排序：同分保持 uncovered 里的原顺序
                .toList();
    }

    /** 单个方法的可疑度；切片缺失给 0，保留但排最后。日志与排序共用同一套分数。 */
    static int suspicionScoreOf(String method, Map<String, MethodBodies.Slice> slices,
                                java.util.function.Predicate<String> enabled) {
        MethodBodies.Slice slice = slices.get(method);
        return slice == null ? 0 : CommentVerifier.suspicionScore(slice.body(), enabled);
    }

    /**
     * 规则维度的一对补问目标：方法 + 该方法的「形态成立但没有已核实意见认领」的规则。
     * 方法级覆盖判定（uncoveredMethods）只看"有没有人提过这个方法"，看不到
     * "方法里每条成立的规则是否都被说过"——c08 的 findBySku（R7 有人报、R6 没人问）
     * 和 computeFee（R7 被拒、R1 没人问）都卡在这个维度上。
     */

    /**
     * 算出规则维度的缺口：对每个切得出方法体的方法，找出「签名成立 + 已启用」、
     * 但没有任何一条【通过校验】的意见以该规则点名过该方法的规则。
     * <p>
     * 三条边界，都是"少问一次"换"不问错"的取舍：
     * <ul>
     *   <li>跳过 R5 / R8：这两条已由程序确定性直报接管，再让模型答一遍只会制造重影；</li>
     *   <li>只认有形态签名的规则：没有签名就没有可核对的必要条件，点名声张等于逼模型编；</li>
     *   <li>方法体缺失（切不出来）直接跳过：没有代码可看，问了也是瞎猜。</li>
     * </ul>
     * 排序：形态权重降序 → 方法可疑度降序 → 方法名（保证可复现）。
     */
    static List<RuleGap> ruleGaps(Map<String, MethodBodies.Slice> slices, List<Item> accepted,
                                  java.util.function.Predicate<String> enabled) {
        java.util.Set<String> covered = new java.util.HashSet<>();
        for (Item i : accepted) {
            if (i.ruleId() == null) continue;
            for (String m : AstLineResolver.namedCandidates(i.text())) {
                covered.add(m + "#" + i.ruleId());
            }
        }
        List<RuleGap> gaps = new ArrayList<>();
        for (Map.Entry<String, MethodBodies.Slice> e : slices.entrySet()) {
            String method = e.getKey();
            String body = e.getValue().body();
            for (String ruleId : CommentVerifier.signatureRuleIds()) {
                if (ruleId.equals("R5") || ruleId.equals("R8")) continue;
                if (!enabled.test(ruleId)) continue;
                if (covered.contains(method + "#" + ruleId)) continue;
                boolean removedProtection = ruleId.equals("R2")
                        && (e.getValue().removedNullCheck() || BoundaryRegression.lostArrayGuard(e.getValue()));
                if (!removedProtection && !CommentVerifier.signatureApplies(ruleId, body)) continue;
                gaps.add(new RuleGap(method, ruleId));
            }
        }
        gaps.sort(java.util.Comparator
                .comparingInt((RuleGap g) -> CommentVerifier.ruleWeight(g.ruleId())).reversed()
                .thenComparing(java.util.Comparator.comparingInt(
                        (RuleGap g) -> suspicionScoreOf(g.method(), slices, enabled)).reversed())
                .thenComparing(RuleGap::method));
        return gaps;
    }

    /** 定向补问的提示：点名方法与规则，并明确"只收这条规则"，避免模型顺手报一堆别的。 */
    static String ruleGapHint(String method, String ruleId, String ruleText) {
        return "\n这次只评审 " + method + " 方法里与规则 " + ruleId + "（" + ruleText
                + "）相关的问题：其他规则与其他方法一律不评论；"
                + "只在这种问题确实存在时输出，method 字段必须写 \"" + method + "\"。\n";
    }

    /**
     * 次级补问候选：已被 PASS 意见覆盖、但同一方法下仍有【被拒】意见的方法。
     * <p>
     * 一条 PASS 只证明模型看过这里；被拒意见是"它还想说第二件事"的直接信号——
     * 方法级覆盖判定（uncoveredMethods）会把这些方法挡在主候选外，因为按"每个成立签名
     * 都要被认领"的严格口径，几乎所有多形态方法都得重问，6 个席位根本不够。
     * 这里用现成的被拒信号做零成本兜底：只抽被拒意见点名、切片可得、可疑度 &gt; 0 的方法，
     * 按可疑度降序，调用方保证只在主席位有空余时占用剩余席位。
     */
    static List<String> secondaryCandidates(List<Item> items, java.util.Set<Item> accepted,
                                            Map<String, MethodBodies.Slice> slices,
                                            java.util.Set<String> exclude,
                                            java.util.function.Predicate<String> enabled) {
        java.util.Set<String> mentioned = new java.util.LinkedHashSet<>();
        for (Item i : items) {
            if (accepted.contains(i)) continue;   // PASS 意见点名的方法不算次级信号
            mentioned.addAll(AstLineResolver.namedCandidates(i.text()));
        }
        return mentioned.stream()
                .filter(m -> !exclude.contains(m) && slices.containsKey(m))
                .filter(m -> suspicionScoreOf(m, slices, enabled) > 0)
                .sorted(java.util.Comparator.comparingInt(
                        (String m) -> suspicionScoreOf(m, slices, enabled)).reversed())
                .toList();
    }

}
