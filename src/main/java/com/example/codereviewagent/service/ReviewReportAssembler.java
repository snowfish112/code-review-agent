package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.example.codereviewagent.service.CodeReviewService.Item;

import static com.example.codereviewagent.service.CodeReviewService.anchorAndRecord;
import static com.example.codereviewagent.service.CodeReviewService.severityOrder;
import static com.example.codereviewagent.service.CodeReviewService.tagSeverity;

final class ReviewReportAssembler {
    static final String DETERMINISTIC_MARKER = " | 来源:确定性直报";
    private static final Logger log = LoggerFactory.getLogger(ReviewReportAssembler.class);
    private final RuleCatalog rules;
    private final CommentVerifier verifier;
    private final ReviewHistoryService history;
    private final AstLineResolver lineResolver;

    ReviewReportAssembler(RuleCatalog rules, CommentVerifier verifier, ReviewHistoryService history,
                          AstLineResolver lineResolver) {
        this.rules = rules;
        this.verifier = verifier;
        this.history = history;
        this.lineResolver = lineResolver;
    }

    String buildReport(String body, List<Item> items, String diffText, String userWarning,
                               String historySummary, String repoPath,
                               Map<String, Map<Integer, String>> addedLines,
                               DiffIgnoreFilter.Result filtered, String supplementNote) {
        StringBuilder sb = new StringBuilder();
        // 被忽略的文件绝不静默消失：写进报告，误伤时用户能一眼发现并调整 rules.yml
        if (!filtered.ignoredFiles().isEmpty()) {
            sb.append("▸ 已忽略 ").append(filtered.ignoredFiles().size())
                    .append(" 个文件（命中忽略规则，未纳入评审）：")
                    .append(String.join(", ", filtered.ignoredFiles())).append('\n');
        }
        if (userWarning != null && !userWarning.isBlank()) sb.append(userWarning);
        // 补问筛选跳过了哪些方法必须写进报告：静默少问会让"没报出来"和"根本没问"混为一谈
        if (supplementNote != null && !supplementNote.isBlank()) sb.append(supplementNote).append('\n');
        if (historySummary != null && !historySummary.isBlank()) sb.append(historySummary).append('\n');

        var changes = rules.isEnabled("R2") ? GuardChanges.scan(diffText) : List.<GuardChanges.Finding>of();
        items = new ArrayList<>(items);
        for (var change : changes) {
            String file = change.file().substring(change.file().lastIndexOf('/') + 1);
            String array = change.subject().split("\\[", 2)[0];
            boolean unique = diffText.lines().filter(l -> l.startsWith("diff --git ") && l.endsWith("/" + file)).count() == 1;
            items.removeIf(i -> !i.deterministic() && i.ruleId().equals("R2")
                    && (i.text().contains(change.file() + " |") || (unique && (i.text().contains("文件:" + file + " |")
                    || i.text().contains("/" + file + " |"))))
                    && (i.text().contains(change.subject()) || (change.subject().startsWith("this.")
                    && i.text().contains(change.subject().substring(5)))
                    || (change.subject().contains("[") && !change.method().isEmpty()
                    && (i.text().contains("越界") || Pattern.compile("(?<![\\w$])" + Pattern.quote(array)
                            + "(?![\\w$])").matcher(i.text()).find())))
                    && (change.method().isEmpty() || AstLineResolver.namedCandidates(i.text()).contains(change.method())));
            items.add(new Item("R2", change.text(), true));
        }
        if (items.isEmpty()) {
            // 整体结论（未发现明显问题）或模型没按格式输出：原样透传，不硬拆
            sb.append(body);
            return sb.toString();
        }
        // 严重度排序（确定性推导自规则类别，不让 7B 自评）：P0 在前
        items.sort(Comparator.comparingInt(i -> severityOrder(rules.severityOf(i.ruleId()))));

        List<String> pass = new ArrayList<>();
        List<String> unverified = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        Map<String, Integer> hits = new LinkedHashMap<>();
        List<ReviewHistoryService.Entry> records = new ArrayList<>();

        Path repoRoot = repoPath == null ? null : Path.of(repoPath);
        var advice = new EvidenceAdvice(MethodBodies.ofWithFile(diffText, repoRoot));
        for (Item item : items) {
            hits.merge(item.ruleId(), 1, Integer::sum);
            // 规则 ID 由 parseItems 解析后直接传入，避免校验器二次解析导致两边宽容度不一致；
            // 仓库模式额外传 repoRoot，校验器可用 AST 核对标识符是否以代码身份存在于源文件
            // Only internally generated, exact evidence can use the paired-hunk check.
            var paired = changes.stream().filter(c -> item.deterministic() && c.text().equals(item.text())).findFirst();
            CommentVerifier.Result r = paired.map(c -> c.certain()
                    ? new CommentVerifier.Result(CommentVerifier.Verdict.PASS, "")
                    : new CommentVerifier.Result(CommentVerifier.Verdict.UNVERIFIED, "片段不足以核实完整方法或调用契约"))
                    .orElseGet(() -> verifier.verify(item.ruleId(), item.text(), diffText, repoRoot));
            String sev = rules.severityOf(item.ruleId());
            switch (r.verdict()) {
                case PASS -> {
                    // OCR 式分工：行号不由模型定——通过校验后用 AST 把"文件"重写为"文件:真实行号"；
                    // 传 ruleId 是为了模型没给方法名时能按规则形态兜底定位
                    String display = tagSeverity(lineResolver.annotate(advice.refine(item), repoRoot, item.ruleId()), sev);
                    pass.add(item.deterministic() ? display + DETERMINISTIC_MARKER : display);
                    anchorAndRecord(item.ruleId(), display, repoPath, addedLines, records);
                }
                case UNVERIFIED -> unverified.add(tagSeverity(item.text(), sev) + "   -- " + r.reason()
                        + (item.deterministic() ? DETERMINISTIC_MARKER : ""));
                case REJECT -> rejected.add(tagSeverity(item.text(), sev) + "   -- " + r.reason());
            }
        }
        log.info("[verify] pass=" + pass.size() + " unverified=" + unverified.size()
                + " reject=" + rejected.size());

        history.record(records, hits);

        if (!pass.isEmpty()) {
            // 措辞必须写清「核实了什么」：只核实体存在性与规则形态，核不了结论真伪。
            // 真实仓库实弹里 R1@computeFee 位置对、结论写成「== 误写为 =」（真雷是整数截断），
            // 照样进了这个区；写「可采信」就是把能力边界之外的东西承诺给用户。
            // 行首「√ 已核实 N 条」是前端解析与评测打分共同依赖的格式，不能改。
            sb.append("√ 已核实 ").append(pass.size())
                    .append(" 条（已核实引用的代码实体存在、且规则形态与所指方法匹配；"
                            + "不核实意见结论是否说对，仍需人工判断")
                    .append(sevBreakdown(pass)).append("）\n");
            pass.forEach(s -> sb.append(s).append('\n'));
            sb.append('\n');
        }
        if (!unverified.isEmpty()) {
            sb.append("△ 未核实 ").append(unverified.size())
                    .append(" 条（代码或上下文证据不足，请自行判断")
                    .append(sevBreakdown(unverified)).append("）\n");
            unverified.forEach(s -> sb.append(s).append('\n'));
            sb.append('\n');
        }
        if (!rejected.isEmpty()) {
            sb.append("× 已拒绝 ").append(rejected.size())
                    .append(" 条（未通过确定性校验：引用实体不存在，或规则与所指方法的代码形态不匹配；"
                            + "逐条理由见下行，请勿采信")
                    .append(sevBreakdown(rejected)).append("）\n");
            rejected.forEach(s -> sb.append(s).append('\n'));
            sb.append('\n');
        }
        if (pass.isEmpty() && unverified.isEmpty() && !rejected.isEmpty()) {
            sb.append("（全部意见未通过核验，本轮评审结果不可信，建议重试或人工评审）\n");
        }
        // 报告是可导出的审计原文，能力边界必须写进文件本身，不能只靠前端提示。
        sb.append("▸ 能力边界：确定性校验只核实代码实体存在性与规则形态，不核实意见结论的真伪；"
                + "「位置命中」不等于「问题被说对」，已核实意见仍需逐条人工判断。\n");
        sb.append(history.ruleStatsLine());
        return sb.toString().trim();
    }

    private static String sevBreakdown(List<String> tagged) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String t : tagged) {
            Matcher m = Pattern.compile("\\[(P[012])\\]").matcher(t);
            if (m.find()) counts.merge(m.group(1), 1, Integer::sum);
        }
        if (counts.isEmpty()) return "";
        StringBuilder b = new StringBuilder("，严重度 ");
        counts.forEach((k, v) -> b.append(k).append("×").append(v).append("、"));
        return b.substring(0, b.length() - 1);
    }
}
