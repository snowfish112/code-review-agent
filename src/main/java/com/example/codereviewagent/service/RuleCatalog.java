package com.example.codereviewagent.service;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 评审规则目录（借鉴 BitsAI-CR 的规则分类法）。
 * <p>
 * 规则不再硬编码在提示词里，而是放在 rules.yml：
 * <ul>
 *   <li>按 4 个大类组织（缺陷/安全/可维护性/性能），与字节 219 条规则的四维分类同构；</li>
 *   <li>{@code disabled} 列表就是"动态规则黑名单"——某条规则总误报，加进去即全局停用；</li>
 *   <li>每条意见要求标注规则 ID，配合 {@link ReviewHistoryService} 的命中计数，
 *       哪条规则总在响、哪条从没触发过，可以量化。</li>
 * </ul>
 */
@Service
public class RuleCatalog {

    /**
     * 一条评审规则。severity 由规则类别确定性映射（P0 缺陷/安全、P1 性能、P2 可维护性）；
     * hint 是进提示词 legend 的触发关键词——实验（exp_variant_e.py）证明触发词能救回
     * "空 catch""循环编译正则"这类具体形态的召回，而整段 check 反而是沉默元凶。
     */
    public record Rule(String id, String category, String name, String check, String severity, String hint) {
    }

    private final List<Rule> all;
    private final Set<String> disabled;
    private final List<String> ignorePaths;
    private final Map<String, String> severityById;

    @SuppressWarnings("unchecked")
    public RuleCatalog() throws IOException {
        try (var in = getClass().getResourceAsStream("/rules.yml")) {
            if (in == null) throw new IllegalStateException("classpath 缺少 rules.yml");
            Map<String, Object> root = new Yaml().load(new InputStreamReader(in, StandardCharsets.UTF_8));
            Map<String, Object> cfg = (Map<String, Object>) root.get("review-rules");
            List<Map<String, Object>> list = (List<Map<String, Object>>) cfg.get("rules");
            List<Rule> tmp = new ArrayList<>();
            for (Map<String, Object> r : list) {
                tmp.add(new Rule(
                        String.valueOf(r.get("id")),
                        String.valueOf(r.get("category")),
                        String.valueOf(r.get("name")),
                        String.valueOf(r.get("check")),
                        String.valueOf(r.getOrDefault("severity", "P2")),
                        String.valueOf(r.getOrDefault("hint", ""))));
            }
            this.all = List.copyOf(tmp);
            this.severityById = tmp.stream().collect(Collectors.toUnmodifiableMap(
                    Rule::id, Rule::severity));
            Object d = cfg.get("disabled");
            this.disabled = d instanceof List<?> l
                    ? l.stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet())
                    : Set.of();
            Object ig = cfg.get("ignore-paths");
            this.ignorePaths = ig instanceof List<?> l
                    ? l.stream().map(String::valueOf).toList()
                    : List.of();
        }
    }

    /** 规则的严重度（P0/P1/P2）；未知规则返回 P2（宁低勿高，不因未知 ID 夸大问题）。 */
    public String severityOf(String id) {
        return severityById.getOrDefault(id, "P2");
    }

    /** 忽略路径 glob 列表（供 {@link DiffIgnoreFilter} 构建匹配器）；未配置则为空 = 不过滤。 */
    public List<String> ignorePaths() {
        return ignorePaths;
    }

    /** 输出进提示词的检查清单，按 category 分组；停用的规则不出现。 */
    public String checklistText() {
        StringBuilder sb = new StringBuilder();
        String lastCat = null;
        for (Rule r : all) {
            if (disabled.contains(r.id())) continue;
            if (!r.category().equals(lastCat)) {
                sb.append("◆ ").append(r.category()).append("类：\n");
                lastCat = r.category();
            }
            sb.append(r.id()).append(' ').append(r.name()).append('：').append(r.check()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 规则对照表（压缩为单行 legend，供提示词引用）。
     * <p>
     * 形态依据两组对照实验：
     * <ul>
     *   <li>burden_experiment.py：整段 check 清单 + "未发现明显问题"出口是沉默吸引子
     *       （B 组 3/3 秒回沉默），必须砍；</li>
     *   <li>exp_variant_e.py：legend 里的触发关键词（"空catch""循环编译正则"）能把
     *       c03/c05 这类具体形态的召回拉回来——4 轮 eval 显示模型漏报的往往不是
     *       "没看见"，是没人提醒它这个模式算违规；</li>
     * </ul>
     * 所以 hint 字段只放最有唤醒力的关键词，不放完整 check。
     * 停用的规则不出现——黑名单依然全局生效。
     */
    public String legendText() {
        return all.stream()
                .filter(r -> !disabled.contains(r.id()))
                .map(r -> r.id() + r.name() + (r.hint().isEmpty() ? "" : "(" + r.hint() + ")"))
                .collect(Collectors.joining(" "));
    }

    /** 规则 ID 是否存在且未停用。 */
    public boolean isEnabled(String id) {
        return id != null && all.stream().anyMatch(r -> r.id().equals(id)) && !disabled.contains(id);
    }

    /**
     * 规则的一句话说明（名称 + 触发词），供「规则定向补问」在提示词里点名。
     * 只给 ID 模型不认识，给整段 check 又会回到"清单+出口=沉默吸引子"的老路，
     * 所以取中间态：名称 + hint，与 legend 里出现的信息量一致。
     */
    public String describe(String id) {
        return all.stream().filter(r -> r.id().equals(id))
                .map(r -> r.name() + (r.hint().isEmpty() ? "" : "（" + r.hint() + "）"))
                .findFirst().orElse(id);
    }

    /** 展示用：停用的规则列表（没有则空串）。 */
    public String disabledNote() {
        return disabled.isEmpty() ? "无" : String.join(", ", disabled);
    }

    public int enabledCount() {
        return (int) all.stream().filter(r -> !disabled.contains(r.id())).count();
    }
}
