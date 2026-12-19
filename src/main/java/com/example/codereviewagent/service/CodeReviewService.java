package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.codereviewagent.model.ReviewReport;
import com.example.codereviewagent.model.UsageTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.ollama.api.OllamaOptions;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 代码评审核心服务：把 diff 组装成 Prompt，调用 Spring AI（Ollama 本地模型）得到评审意见。
 * <p>
 * 只做「评审」一件事，不生成测试代码。原因是测试代码属于"不执行就无法判断对错"的产物：
 * 没有编译 + 执行的回路，本地小模型产出的测试类大概率编译不过，对被评审者是负价值
 * （比没有更糟——人会默认它是能跑的）。要做这件事，得先有沙箱和 classpath，
 * 那属于 CI 的职责，不是本服务的。
 * <p>
 * 流水线（借鉴 BitsAI-CR 两阶段架构后的本地化取舍）：
 * ① 生成：单次 LLM 调用，检查清单来自 rules.yml（规则分类法），意见必须标注规则 ID；
 * ② 校验：{@link CommentVerifier} 逐条做存在性校验（grep 级），替代原来的同模型自查——
 *    同一个模型既生成又裁判不增加任何信息量，且整段判定会"一条假话连坐全部真话"；
 * ③ 沉淀：{@link ReviewHistoryService} 记录意见锚点，下次评审算 Outdated Rate + 规则命中。
 * <p>
 * 关于「未发现明显问题」出口的演进：早期提示词显式提供这个出口（怕逼模型编造），但
 * burden_experiment.py 证实它恰恰是 7B 的"沉默吸引子"——出口一出现，模型 2 秒交卷。
 * 现已从提示词移除；模型自然表述的"没发现"仍会透传，编造风险由校验链兜底。
 */
@Service
public class CodeReviewService {

    private static final Logger log = LoggerFactory.getLogger(CodeReviewService.class);
    private final ChatClient chatClient;
    private final GitDiffParser diffParser;
    private final RuleCatalog rules;
    private final CommentVerifier verifier;
    private final ReviewHistoryService history;
    private final ReviewReportAssembler reportAssembler;
    private final DiffIgnoreFilter ignoreFilter;
    /** 任务登记处：进度与取消按 job 隔离，不再用全局 static（并发请求会互相串台）。 */
    private final ReviewJobRegistry jobs;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    // 上下文预算与裁剪已外提到 {@link DiffBudget}；保留别名让调用点不必改名。
    private static final int NUM_CTX = DiffBudget.NUM_CTX;
    private static final int MAX_FILES = DiffBudget.MAX_FILES;

    /**
     * 逐方法补漏的调用上限。每个未覆盖方法要多一次 LLM 调用（本地 CPU 约 10-30s），
     * 不封顶的话一个大 PR 能被放大成几十次调用——召回要涨，代价必须有界。
     * <p>
     * 4 → 6 的依据：c07（18 个方法）实测稳定剩 6 个可疑方法，上限 4 时每轮固定只问前 4 个，
     * 被截断的两个里躺着埋的雷（headOf 的 R2、loadConfig 的 R5 / readTemplate 的 R6）。
     * 筛选已经把干净方法剔掉了，这里的 6 次全是"值得问"的，不是回到挨个问 18 次。
     * 仍是硬上限；真实大 PR 若可疑方法更多，报告里会明写跳过几个，不静默丢弃。
     */
    private static final int MAX_SUPPLEMENT_CALLS = 6;

    /**
     * 规则定向补问的席位。与方法级补问分开计数：方法席位 6 个在 c07/c08 这种规模下
     * 必然坐满，规则维度就被挤没了——但漏报恰恰常发生在"方法有人管、另一条规则没人管"。
     * 4 个席位 ≈ 每轮多付 4 次调用（本地 CPU 约 20~40s），换两类结构性漏报。
     */
    private static final int MAX_RULE_GAP_CALLS = 4;

    /** 意见头正则（实现与宽容度契约已外提到 {@link ItemParser}）。 */
    static final Pattern ITEM_HEAD = ItemParser.ITEM_HEAD;

    /** 意见里的 文件:行号，用于锚定代码片段做沉淀。 */
    private static final Pattern LOC = Pattern.compile("([\\w./\\\\$\\-\\[\\]]+\\.java)[:：](\\d+)");
    private static final String NO_ISSUE = "未发现明显问题";

    // Spring AI 的 Ollama starter 会自动提供 ChatClient.Builder
    public CodeReviewService(ChatClient.Builder builder, GitDiffParser diffParser,
                             RuleCatalog rules, CommentVerifier verifier, ReviewHistoryService history,
                             AstLineResolver lineResolver, DiffIgnoreFilter ignoreFilter,
                             ReviewJobRegistry jobs) {
        this.chatClient = builder.build();
        this.diffParser = diffParser;
        this.rules = rules;
        this.verifier = verifier;
        this.history = history;
        this.reportAssembler = new ReviewReportAssembler(rules, verifier, history, lineResolver);
        this.ignoreFilter = ignoreFilter;
        this.jobs = jobs;
    }

    /** 共享前缀（模板与取舍记录已外提到 {@link PromptFactory}）。 */
    private static final String COMMON = PromptFactory.COMMON;

    /**
     * 请求级选项：让模型常驻 + 显式声明上下文窗口。
     * keepAlive 避免冷加载（实测约 17s）并保住 KV cache；numCtx 必须与 {@link #NUM_CTX} 一致。
     * <p>
     * format="json" 是 Ollama 的解码期约束：生成阶段直接禁止产出非法 JSON 的 token，
     * 不是"请求模型写 JSON"，是"模型只能写 JSON"。自由文本时代的格式漂移
     * （findBySku:findBySku、漏写「文件:」前缀、字段粘连）从这里被机制性消灭；
     * 内容层错误（错贴编号、幻觉）与载体无关，仍由校验链处理。
     * <p>
     * 2026-11-14 晚 A/B 对照（c08，同提示词同温度）：去掉本约束只让补问多捞回 1 条（reserve），
     * latest / filterTag / stateLabel 照样答"未发现明显问题"——**载体不是沉默的原因，
     * 提示词里的字面逃生门才是**。拆掉那句出口后，载体保持 JSON，c08 从 3 条回到 7 条。
     * 所以本约束保留，别再把它当成召回下降的替罪羊。
     */
    private static final OllamaOptions REQUEST_OPTS = OllamaOptions.builder()
            .keepAlive("10m")
            .numCtx(NUM_CTX)
            .format("json")
            .build();

    static Map<String, Object> reviewRequestOptions() {
        return Map.of("numCtx", REQUEST_OPTS.getNumCtx(), "format", REQUEST_OPTS.getFormat(),
                "keepAlive", REQUEST_OPTS.getKeepAlive());
    }

    // ---------- 评审进度（前端等待期进度条轮询） ----------

    /**
     * 进度与取消挂在 {@link ReviewJobRegistry} 的当前任务上，不再是全局 static：
     * 两个请求并发时，一个的进度不会覆盖另一个、取消 A 不会停掉 B。
     * 没有活动任务（CLI 直接调 {@code review()}、单测离线跑）时进度/取消是 no-op——
     * 这些场景不关心进度条，也没人点取消。
     */
    private ReviewJobRegistry.Job currentJob() {
        return jobs == null ? null : jobs.active();
    }

    /** 用户主动取消：不是错误，调用方（Controller）应转成"已取消"而不是 500。 */
    public static class CancelledException extends RuntimeException {
        public CancelledException() {
            super("用户已取消本次评审");
        }
    }

    /** 检查点：放在每次"要花几秒到几十秒"的动作之前，取消才有意义。 */
    void checkCancelled() {
        checkCancelled(currentJob());
    }

    /** 包级静态：单测可以只拿一个 Job 验证取消语义，不必拉起整个服务。 */
    static void checkCancelled(ReviewJobRegistry.Job job) {
        if (job != null && job.isCancelled()) throw new CancelledException();
    }

    private void beginProgress(String stage) {
        ReviewJobRegistry.Job job = currentJob();
        if (job != null) job.begin(stage);
    }

    private void setProgress(String stage, int percent) {
        ReviewJobRegistry.Job job = currentJob();
        if (job != null) job.advance(stage, percent);
    }

    public ReviewReport review(String diffText) {
        return review(diffText, null);
    }

    public ReviewReport review(String diffText, BusinessEvidence evidence) {
        if (diffText == null || diffText.isBlank()) {
            return new ReviewReport("diff 为空，无可评审内容。");
        }
        beginProgress("解析 diff");
        DiffIgnoreFilter.Result filtered = ignoreFilter.filter(diffText);
        if (filtered.allIgnored()) {
            return new ReviewReport(allIgnoredReport(filtered.ignoredFiles()));
        }
        setProgress("解析 diff", 5);
        return runPipeline(fitDiff(filtered.text(), MAX_FILES), null, filtered, evidence);
    }

    public ReviewReport reviewFromRepo(String repoPath) throws IOException {
        return reviewFromRepo(repoPath, null);
    }

    public ReviewReport reviewFromRepo(String repoPath, BusinessEvidence evidence) throws IOException {
        beginProgress("解析 diff");
        String diff = diffParser.getUncommittedDiff(repoPath);
        if (diff == null || diff.isBlank()) {
            return new ReviewReport("无未提交变更");
        }
        setProgress("解析 diff", 5);
        DiffIgnoreFilter.Result filtered = ignoreFilter.filter(diff);
        if (filtered.allIgnored()) {
            return new ReviewReport(allIgnoredReport(filtered.ignoredFiles()));
        }
        setProgress("解析 diff", 8);
        return runPipeline(fitDiff(filtered.text(), MAX_FILES), repoPath, filtered, evidence);
    }

    /** 全部文件命中忽略规则：与"无变更"区分开，必须让用户知道忽略了什么。 */
    private String allIgnoredReport(List<String> files) {
        return "▸ 所有变更文件均命中忽略规则（构建产物/生成代码等非人工编辑），本轮无可评审内容。\n"
                + "已忽略：" + String.join(", ", files);
    }

    /** 流水线：忽略过滤 → 生成 → 逐条校验 → 分区呈现 → 沉淀。 */
    private ReviewReport runPipeline(DiffBudget.FittedDiff fitted, String repoPath, DiffIgnoreFilter.Result filtered,
                                     BusinessEvidence evidence) {
        // 本轮模型调用账本：只在当前评审线程内累加，报告生成时封存。
        // 纯可观测性，generateComments 之外的判定路径一行都不读它。
        UsageTrace.Collector usage = new UsageTrace.Collector();
        String base = "以下是待评审的代码变更 diff：\n```diff\n" + fitted.text() + "\n```\n"
                + fitted.modelNote();
        Path coverageRoot = repoPath == null ? null : Path.of(repoPath);
        Map<String, MethodBodies.Slice> slices = MethodBodies.ofWithFile(fitted.text(), coverageRoot);
        String calls = CallContext.describe(coverageRoot, slices);
        String shared = COMMON + "\n" + base + calls;

        setProgress("准备评审上下文", 10);

        // 上次的意见被采纳了几条（Outdated Rate），先生成摘要再记录本轮
        Map<String, Map<Integer, String>> addedLines = Map.of();
        String historySummary = "";
        if (repoPath != null) {
            addedLines = ReviewHistoryService.extractAddedLines(fitted.text());
            historySummary = history.summarize(repoPath).toString();
        }

        setProgress("模型评审中（主调用）", 15);
        checkCancelled();   // 取消只在检查点生效：这里挡的是"还没开始的那次调用"
        String comments = generateComments(shared, null, usage, "主调用", "");
        // 主调用一返回就检查：取消发生在调用期间的话，到这里立刻停——
        // 后面的覆盖判定/补问筛选都是亚秒级快步骤，但不检查的话控制台还会刷 [recall] 日志，
        // 用户会误以为"取消没生效"。停在这里 = 取消后一条日志都不再多打。
        checkCancelled();
        List<Item> items = parseItems(comments);
        setProgress("解析评审意见", 35);

        // 补漏采样：一个 diff 里有多个方法时，7B 常"找到几个就收工"（c06 实测 5 个方法只报 3 个）。
        // 漏了哪些方法是确定性的（diff 里的方法名 - 意见里提到的方法名）。实测"笼统提醒再检查一遍"
        // 与"点名列出未覆盖的方法"都无效——模型照样只报它先前看见的那几个，注意力被多个方法摊薄了。
        // 所以按方法逐个发问。针对真实大 diff 又收紧两处（c07 实测 18 个方法、14 个未覆盖）：
        //   ① 只问「方法体里至少有一条规则形态成立」的可疑方法，干净方法直接跳过——原先 4 次补问
        //      有 2 次花在 getReportTitle / setPeriod 这种一行代码上，模型被逼着交卷就硬编一条；
        //   ② 补问只把该方法切片喂给模型，不再喂整份 diff——否则 7B 会把别的方法的片段搬到
        //      当前方法上凑答案（firstOrder 被贴上本属于 matchesTag 的 Pattern.compile(tag)）。
        // 切不出方法体时保守保留（宁可多问，不误剔除）；每轮补问受 MAX_SUPPLEMENT_CALLS 封顶。
        // 错标改判（第一遍：主调用产出）。必须赶在覆盖判定之前——改判通过的意见才算「已覆盖」，
        // 否则错标方法会被误当成漏报重新占一个补问名额。
        List<Item> afterMain = rescueMisTagged(
                items, slices, fitted.text(), coverageRoot, verifier, rules::isEnabled);
        int misTagRescued = countRetagged(items, afterMain);
        int misTargetRescued = countRetargeted(items, afterMain);
        // 计数必须在去重前算（按下标对齐）；改靶可能把意见挪到已有意见的位置，不去重就出重影
        items = dedupAfterRescue(afterMain, fitted.text(), coverageRoot, verifier);
        // 覆盖判定只认「已通过校验」的意见。c08 实测：主调用把 findBySku / loadRule / filterTag
        // 的规则编号贴错（R5↔R7 互换、R9 报成 R8），三条全被门拒，却仍按"提到过方法名"
        // 占着已覆盖名额，这三个埋雷方法因此永远进不了补问名单——日志里"18 个未覆盖、
        // 只有 2 个可疑、跳过 16 个"就是这么来的。被拒 = 模型看过这个方法但没说对，
        // 恰恰最该聚焦重问一次（补问只喂单个方法，编号贴错的概率明显更低）。
        List<Item> accepted = acceptedForCoverage(items, fitted.text(), coverageRoot, verifier);
        if (accepted.size() != items.size()) {
            log.info("[recall] 主调用 " + items.size() + " 条中 " + accepted.size()
                    + " 条通过校验；其余所指方法重新纳入补问候选");
        }
        List<String> uncovered = uncoveredMethods(fitted.text(), accepted, coverageRoot);
        List<String> candidates = suspiciousMethods(uncovered, slices, rules::isEnabled);
        setProgress("分析未覆盖方法", 40);
        // 主候选：完全没被覆盖的可疑方法，可疑度降序，占前 MAX_SUPPLEMENT_CALLS 个席位。
        List<String> asked = new ArrayList<>(candidates.stream().limit(MAX_SUPPLEMENT_CALLS).toList());
        List<String> skipped = uncovered.stream().filter(m -> !asked.contains(m)).toList();
        // 次级候选：已被 PASS 覆盖、但同方法下仍有被拒意见——"模型还想说第二件事"的现成信号。
        // 方法级覆盖判定把它们挡在主候选外（否则所有多形态方法都要重问，席位不够），
        // 这里只在主席位有空余时占用剩余席位：主候选 ≥ 上限时完全不改变现有行为，eval 可比。
        List<String> secondary = List.of();
        int spareSeats = MAX_SUPPLEMENT_CALLS - asked.size();
        if (spareSeats > 0) {
            java.util.Set<String> excluded = new java.util.HashSet<>(asked);
            excluded.addAll(candidates);
            secondary = secondaryCandidates(items, new java.util.HashSet<>(accepted),
                    slices, excluded, rules::isEnabled).stream().limit(spareSeats).toList();
            asked.addAll(secondary);
        }
        String supplementNote = "";
        if (!asked.isEmpty()) {
            int before = items.size();
            java.util.Set<String> secondarySet = new java.util.HashSet<>(secondary);
            List<String> silent = new java.util.ArrayList<>();
            supplementNote = "▸ 补问筛选（可疑度降序）：" + uncovered.size() + " 个方法未被覆盖，"
                    + candidates.size() + " 个有可疑痕迹；实际补问 " + asked.size()
                    + " 个（上限 " + MAX_SUPPLEMENT_CALLS + "），跳过 " + skipped.size() + " 个。";
            if (!secondary.isEmpty()) {
                supplementNote += "\n▸ 次级补问 " + secondary.size() + " 个（已有通过意见覆盖、"
                        + "但同方法仍有被拒意见，占用剩余席位）：" + String.join("、", secondary) + "。";
            }
            // 跳过谁必须可见：静默少问会让"没报出来"和"根本没问"混为一谈；
            // 分数也打出来，端到端能核对「谁先被问」确实是算出来的，不是碰巧的顺序。
            log.info("[recall] " + supplementNote.replace("\n", " ")
                    + " 补问=" + asked + " 跳过=" + skipped);
            log.info("[recall] 可疑度=" + asked.stream()
                    .map(m -> m + ":" + suspicionScoreOf(m, slices, rules::isEnabled)
                            + (secondarySet.contains(m) ? "(次级)" : ""))
                    .toList());
            int supIdx = 0;
            for (String method : asked) {
                supIdx++;
                String tag = secondarySet.contains(method) ? "（次级）" : "";
                setProgress("补问可疑方法 " + supIdx + "/" + asked.size() + "：" + method + tag,
                        42 + supIdx * 48 / asked.size());
                // 补问提示同样不许出现"确实没有问题就输出 {"items":[]}"：那是字面逃生门，
                // 模型看见它就会先用它（c08 晚场 latest / filterTag / stateLabel 的两次采样
                // 全从这扇门出去）。只保留"只看这一个方法"的范围约束。
                String hint = supplementHint(method);
                String context = methodContext(method, slices.get(method));
                checkCancelled();   // 每一次补问前都看一眼：取消后最多还剩当前这一次调用
                String extra = generateComments(context == null ? shared : context + calls, hint, usage, "补问", method);
                checkCancelled();   // 调用一返回再看一眼：取消后连解析/合并日志都不再多打
                List<Item> extraItems = parseItems(extra);
                // 补采样的原文必须可查：解析失败（格式再漂移一次）时，谁能一眼看出是"没报"
                // 还是"报了但解析不出来"——这两种情况的修法完全不同。
                log.info("[recall] " + method + " -> " + extraItems.size()
                        + " 条 | " + oneLine(extra));
                if (extraItems.isEmpty()) silent.add(method);
                items = mergeByRuleAndFile(items, extraItems);
            }
            // 错标改判（第二遍：补问产出同样可能贴错编号）
            List<Item> afterExtra = rescueMisTagged(
                    items, slices, fitted.text(), coverageRoot, verifier, rules::isEnabled);
            misTagRescued += countRetagged(items, afterExtra);
            misTargetRescued += countRetargeted(items, afterExtra);
            items = dedupAfterRescue(afterExtra, fitted.text(), coverageRoot, verifier);
            // 「问过却零产出」必须写进报告，而不只留在控制台：截断要改排序，沉默是模型发挥，
            // 两者修法完全不同。用户看的是报告 JSON，控制台日志他未必贴得出来。
            String silentNote = silentAskNote(silent);
            if (!silentNote.isEmpty()) supplementNote += "\n" + silentNote;
            log.info("[recall] 逐方法补漏：条目 " + before + " -> " + items.size()
                    + "；补问零产出=" + silent);
        } else if (!uncovered.isEmpty()) {
            supplementNote = "▸ 补问筛选：" + uncovered.size()
                    + " 个方法未被覆盖，但都没有可疑代码形态，本轮不补问。";
            log.info("[recall] " + supplementNote);
        }

        if (misTagRescued > 0 || misTargetRescued > 0) {
            StringBuilder rn = new StringBuilder("▸ 被拒意见救回 ").append(misTagRescued + misTargetRescued)
                    .append(" 条（都过同一套门，正文一字未改）：");
            if (misTagRescued > 0) {
                rn.append("换用语义与签名都匹配的规则 ").append(misTagRescued).append(" 条");
            }
            if (misTagRescued > 0 && misTargetRescued > 0) rn.append("、");
            if (misTargetRescued > 0) {
                rn.append("改到该规则形态唯一成立的方法 ").append(misTargetRescued).append(" 条");
            }
            rn.append("。");
            supplementNote = supplementNote.isEmpty() ? rn.toString()
                    : rn + "\n" + supplementNote;
            log.info("[recall] 救回 " + (misTagRescued + misTargetRescued)
                    + " 条（错标 " + misTagRescued + " / 错位 " + misTargetRescued + "）");
        }

        // ---------- 规则定向补问：方法已被覆盖，但方法体里还有别的规则形态没被报到 ----------
        // c08 实测的两条漏报都是这个形状：
        //   · findBySku 被 R7（SQL 拼接）覆盖 → 没人再问 R6（createStatement 未关闭）；
        //   · computeFee 的 R7 被门拒（硬编码不是 SQL 拼接）→ 方法重新进补问，但模型又报了别的，
        //     R1（base * rate + extra 同行多运算符）始终没人点名。
        // 方法级覆盖判定只回答"这个方法有没有人说对过"，回答不了"这个方法里每条成立的规则
        // 是不是都被说过"——上限 6 个席位全给了方法，规则维度就空着。这里只补这一维：
        // 形态成立 + 没有任何已核实意见报过 = 值得点名问一次，且只认目标规则（别的规则
        // 在方法级补问里已经问过，收进来只会制造重影与误报）。
        List<Item> acceptedNow = acceptedForCoverage(items, fitted.text(), coverageRoot, verifier);
        List<RuleGap> gaps = ruleGaps(slices, acceptedNow, rules::isEnabled)
                .stream().limit(MAX_RULE_GAP_CALLS).toList();
        if (!gaps.isEmpty()) {
            StringBuilder gapNote = new StringBuilder("▸ 规则定向补问 " + gaps.size()
                    + " 个（有待核对的规则形态或保护逻辑变更）："
                    + gaps.stream().map(g -> g.method() + "·" + g.ruleId()).toList() + "。");
            log.info("[recall] " + gapNote);
            int gapIdx = 0;
            for (RuleGap g : gaps) {
                gapIdx++;
                setProgress("定向追问 " + gapIdx + "/" + gaps.size() + "："
                        + g.method() + "·" + g.ruleId(), 88 + gapIdx * 6 / gaps.size());
                String hint = ruleGapHint(g.method(), g.ruleId(), rules.describe(g.ruleId()));
                MethodBodies.Slice slice = slices.get(g.method());
                boolean removedProtection = g.ruleId().equals("R2")
                        && (slice.removedNullCheck() || BoundaryRegression.lostArrayGuard(slice));
                if (removedProtection) {
                    hint += "对照前后保护逻辑。指出现在访问的对象或索引，给出触发条件；保留与现有接口一致的修复。";
                }
                String context = removedProtection ? shared : methodContext(g.method(), slice);
                checkCancelled();
                String extra = generateComments(context == null ? shared : context + calls, hint, usage,
                        "定向补问", g.method() + "·" + g.ruleId());
                checkCancelled();
                // 只收目标规则：这一问就是为了补那条规则，其他规则已在方法级补问里问过
                List<Item> extraItems = parseItems(extra).stream()
                        .filter(it -> g.ruleId().equals(it.ruleId())).toList();
                log.info("[recall] 定向 " + g.method() + "·" + g.ruleId() + " -> "
                        + extraItems.size() + " 条 | " + oneLine(extra));
                if (extraItems.isEmpty()) {
                    gapNote.append("\n▸ 定向追问无有效意见：").append(g.method())
                            .append("·").append(g.ruleId()).append("。");
                }
                items = mergeByRuleAndFile(items, extraItems);
            }
            List<Item> afterGap = rescueMisTagged(
                    items, slices, fitted.text(), coverageRoot, verifier, rules::isEnabled);
            misTagRescued += countRetagged(items, afterGap);
            misTargetRescued += countRetargeted(items, afterGap);
            items = dedupAfterRescue(afterGap, fitted.text(), coverageRoot, verifier);
            supplementNote = supplementNote.isEmpty() ? gapNote.toString()
                    : supplementNote + "\n" + gapNote;
        }

        // 确定性规则直报：R5 空 catch、R8 魔法值都是纯语法形态，程序一眼可判，不必让 7B 猜。
        // 校验门只查「报出来的对不对」，不会自己去 diff 里找，所以门认得规则也救不了「模型压根没报」。
        // 历史：R8 让模型自由报 → 凑数刷屏（精度 0.46）；用提示词压住 → 三个真雷每轮稳定漏报。
        // R5 同理：c07 loadConfig / c08 loadRule 是同一份空 catch，模型这轮一个贴错成 R6、一个沉默。
        // 把这类规则从「模型发现」改成「程序判定」，模型侧抑制句保留防凑数，精度不受影响。
        setProgress("校验与规则直报合并", 94);
        List<Item> deterministic = deterministicFindings(
                fitted.text(), items, slices, coverageRoot, verifier, rules::isEnabled);
        if (!deterministic.isEmpty()) {
            items = mergeDeterministic(items, deterministic, fitted.text(), coverageRoot, verifier);
            long r5 = deterministic.stream().filter(i -> i.ruleId().equals("R5")).count();
            long r8 = deterministic.stream().filter(i -> i.ruleId().equals("R8")).count();
            StringBuilder note = new StringBuilder("▸ 确定性规则直报：");
            if (r5 > 0) note.append("R5 空 catch ").append(r5).append(" 条");
            if (r5 > 0 && r8 > 0) note.append("、");
            if (r8 > 0) note.append("R8 魔法值 ").append(r8).append(" 条");
            note.append("（程序按方法体签名判定，非模型输出）。");
            if (!supplementNote.isEmpty()) supplementNote += "\n";
            supplementNote += note.toString();
            log.info("[deterministic] 直报 " + deterministic.size()
                    + " 条 -> " + deterministic);
        }

        checkCancelled();   // 取消后不落沉淀、不产出报告——半份报告比没有报告更容易误导
        if (evidence != null) {
            setProgress("核对业务实测", 96);
            String decision;
            try {
                decision = evidence.evaluate(chatClient, usage);
            } catch (RuntimeException failure) {
                log.warn("业务实测对照失败: {}", failure.getClass().getSimpleName());
                decision = "INVALID";
            }
            checkCancelled();
            supplementNote += (supplementNote.isEmpty() ? "" : "\n") + BusinessEvidence.note(decision);
        }
        setProgress("生成报告", 97);
        UsageTrace trace = usage.snapshot();
        String reportText = reportAssembler.buildReport(comments, items, fitted.text(), fitted.userWarning(),
                historySummary, repoPath, addedLines, filtered, supplementNote)
                + "\n" + trace.summaryLine();
        ReviewReport report = new ReviewReport(reportText, trace);
        setProgress("评审完成", 100);
        return report;
    }

    /**
     * 把「问过但零产出」的方法写进报告。
     * <p>
     * 漏报有两种，修法完全相反：被上限截断 → 改排序/预算；问过了模型却没吐出可解析意见 →
     * 是采样波动或格式漂移，改排序没用。前者报告里已有「跳过 N 个」，后者此前只留在控制台
     * 日志里，用户看报告 JSON 根本分不清，每次都要靠猜。纯可观测性，不参与任何判定。
     */
    static String silentAskNote(List<String> silent) {
        return silent.isEmpty() ? "" : "▸ 补问无有效意见：" + silent.size()
                + " 个方法（" + String.join("、", silent)
                + "）——已问过，但模型未产出可解析的意见，非截断。";
    }

    /**
     * 补问名单筛选 + 可疑度排序：只留下方法体里至少有一条（已启用的）规则形态成立的方法，
     * 再按可疑度降序排列——上限只有 6 次，先问「一眼可判」的强信号方法。
     * <p>
     * 只改顺序，不改集合：切不出方法体时仍保守保留（宁可多问，不误剔除），只是排到最后
     * （没有可判形态，不该挤掉确定有形态的方法）。同分用稳定排序保持原出现顺序，结果可复现。
     * 注意签名只回答「值不值得再问一次」，不回答「这里有没有问题」；判定的仍是校验链。
     */
    static List<String> suspiciousMethods(List<String> uncovered, Map<String, MethodBodies.Slice> slices,
                                          java.util.function.Predicate<String> enabled) {
        return SupplementPolicy.suspiciousMethods(uncovered, slices, enabled);
    }

    static int suspicionScoreOf(String method, Map<String, MethodBodies.Slice> slices,
                                java.util.function.Predicate<String> enabled) {
        return SupplementPolicy.suspicionScoreOf(method, slices, enabled);
    }

    record RuleGap(String method, String ruleId) {}

    static List<RuleGap> ruleGaps(Map<String, MethodBodies.Slice> slices, List<Item> accepted,
                                  java.util.function.Predicate<String> enabled) {
        return SupplementPolicy.ruleGaps(slices, accepted, enabled);
    }

    static String ruleGapHint(String method, String ruleId, String ruleText) {
        return SupplementPolicy.ruleGapHint(method, ruleId, ruleText);
    }

    static List<String> secondaryCandidates(List<Item> items, java.util.Set<Item> accepted,
                                            Map<String, MethodBodies.Slice> slices,
                                            java.util.Set<String> exclude,
                                            java.util.function.Predicate<String> enabled) {
        return SupplementPolicy.secondaryCandidates(items, accepted, slices, exclude, enabled);
    }

    /**
     * 确定性规则直报：哪些方法该由程序自己给出意见（不经过模型）。
     * <p>
     * 准入门槛——规则必须能【完全形式化】，且形态窄到不会伤害精度。目前只有两条够格：
     * R5 空 catch（catch 块内一句语句都没有）、R8 魔法值（数字字面量直接参与比较且无常量声明）。
     * 这跟「行号由 AST 算」「严重度由规则表定」是同一类分工：能确定性判定的，别交给 7B 猜。
     * 其余规则（R2 有没有空值守卫之类）需要语义判断，程序直报会变成误报制造机，一律不进这里。
     * <p>
     * 三道收敛条件，缺一不可：① 该方法没有任何【通过校验】的意见覆盖（贴错编号被拒不算有人管了）；
     * ② 形态签名成立；③ 除本规则外没有其他【实质】规则形态成立（有更实质缺陷的方法归对应规则管）。
     * 一个方法最多直报一条，R5（P0 实质缺陷）优先于 R8（P2 可维护性）；R8 本身也是程序直报的
     * P2 规则，不算「更实质」，所以判 R5 时把它排除在外，避免两个分支互相挡住导致双双不报。
     * 生成的意见仍逐条走 {@link CommentVerifier#verify} 门，不允许绕过确定性校验。
     */
    static List<Item> deterministicFindings(String diffText, List<Item> items,
                                            Map<String, MethodBodies.Slice> slices,
                                            Path repoRoot, CommentVerifier verifier,
                                            java.util.function.Predicate<String> enabled) {
        boolean r5On = enabled.test("R5");
        boolean r8On = enabled.test("R8");
        if (!r5On && !r8On) return List.of();   // disabled 黑名单对确定性规则一样生效
        java.util.Set<String> covered = new java.util.HashSet<>();
        for (Item i : acceptedForCoverage(items, diffText, repoRoot, verifier)) {
            covered.addAll(AstLineResolver.namedCandidates(i.text()));
        }
        List<Item> found = new ArrayList<>();
        for (Map.Entry<String, MethodBodies.Slice> e : slices.entrySet()) {
            String method = e.getKey();
            MethodBodies.Slice slice = e.getValue();
            if (covered.contains(method) || slice.file().isBlank() || slice.body().isBlank()) continue;
            String body = slice.body();
            String file = simpleFileName(slice.file());
            Item item = null;
            if (r5On && CommentVerifier.hasEmptyCatch(body)
                    && CommentVerifier.onlySignatureApplies("R5", body,
                            id -> !id.equals("R8") && enabled.test(id))) {
                item = new Item("R5", "[R5] 文件:" + file + " | 方法:" + method
                        + " | 异常处理：空 catch 吞掉异常 | 记录日志或重新抛出，不要静默忽略", true);
            } else if (r8On && CommentVerifier.signatureApplies("R8", body)
                    && CommentVerifier.onlySignatureApplies("R8", body, enabled)) {
                item = new Item("R8", "[R8] 文件:" + file + " | 方法:" + method
                        + " | 魔法值：数字字面量直接参与比较且方法内无常量声明 | 提取为具名常量并说明含义", true);
            }
            if (item == null) continue;
            // 程序生成的意见同样过门：门若挡住，说明签名与切片不一致，宁可不报也不绕过校验
            if (verifier.verify(item.ruleId(), item.text(), diffText, repoRoot).verdict()
                    == CommentVerifier.Verdict.PASS) found.add(item);
        }
        return found;
    }

    /** 去掉路径只留文件名：报告里的「文件:」字段用短名，归属校验仍按基名比对，不受影响。 */
    private static String simpleFileName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** 各规则的语义关键词：意见文本必须真的在说这个规则关心的问题，才允许错标改判——
     *  防止「空 catch 吞异常」这类描述被救到签名恰好也成立的别的规则头上（张冠李戴的改判）。 */
    private static final Map<String, Pattern> RESCUE_KEYWORDS = Map.ofEntries(
            Map.entry("R1", Pattern.compile("(?i)==|赋值|运算符|条件")),
            Map.entry("R2", Pattern.compile("(?i)越界|null|判空|空指针|索引|长度|边界")),
            Map.entry("R3", Pattern.compile("(?i)除|取模|溢出")),
            Map.entry("R4", Pattern.compile("(?i)并发|同步|事务|锁")),
            Map.entry("R5", Pattern.compile("(?i)catch|异常|finally")),
            Map.entry("R6", Pattern.compile("(?i)资源|close|关闭|释放|泄漏|try-with")),
            Map.entry("R7", Pattern.compile("(?i)sql|注入|拼接|密钥|password")),
            Map.entry("R8", Pattern.compile("(?i)魔法|字面量|常量")),
            Map.entry("R9", Pattern.compile("(?i)正则|编译|pattern|性能")));

    private static final List<String> RULE_ORDER =
            List.of("R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9");

    /** 标识符词法，用于「改靶前确认正文讲的是不是目标方法」。 */
    private static final Pattern IDENT_TOKEN = Pattern.compile("[A-Za-z_$][\\w$]*");

    /**
     * 通用词：Java 关键字、常见类型、建议段里才会出现的新类名，都不是某个方法特有的实体。
     * 它们出现在断言段里不能作为「正文在讲别处」的证据，否则会误杀正常改靶。
     */
    private static final java.util.Set<String> GENERIC_TOKENS = java.util.Set.of(
            "null", "true", "false", "if", "else", "return", "new", "this", "void",
            "int", "long", "double", "boolean", "String", "List", "Map", "Set", "Object",
            "Integer", "BigDecimal", "public", "private", "static", "final", "class",
            "try", "catch", "finally", "throw", "throws", "for", "while", "switch",
            "synchronized", "volatile", "extends", "implements", "import", "package",
            "NPE", "SQL", "HTTP", "OK", "get", "set", "value", "result", "data",
            "Statement", "PreparedStatement", "Connection", "ResultSet", "Exception",
            "IOException", "SQLException", "AtomicInteger", "Thread", "ExecutorService");

    /**
     * 错标改判：7B 常把找到的问题贴错规则编号（实测 isEnabled 的 {@code ==} 误用被连标两次 R5、
     * findBySku 的 R5↔R7 互换），门按原编号查签名当然查不到 → 好发现被整条拒掉。
     * 改判要连过三关，任何一关不过都维持原判：
     * ① 语义关——意见文本确实在说目标规则关心的问题（关键词匹配，防张冠李戴式改判）；
     * ② 形态关——目标规则签名在所指方法的方法体上成立；
     * ③ 校验关——换编号后的意见通过与正常意见完全相同的校验门（文件/方法定位、标识符溯源）。
     * 定位不到方法、关键词不沾边、签名不成立、校验不过 → 一律不动。
     */
    static List<Item> rescueMisTagged(List<Item> items, Map<String, MethodBodies.Slice> slices,
                                      String diffText, Path repoRoot, CommentVerifier verifier,
                                      java.util.function.Predicate<String> enabled) {
        List<Item> out = new ArrayList<>(items.size());
        for (Item item : items) {
            if (verifier.verify(item.ruleId(), item.text(), diffText, repoRoot).verdict()
                    == CommentVerifier.Verdict.PASS) {
                out.add(item);
                continue;
            }
            Item rescued = attemptRescue(item, slices, diffText, repoRoot, verifier, enabled);
            out.add(rescued != null ? rescued : item);
        }
        return out;
    }

    private static Item attemptRescue(Item item, Map<String, MethodBodies.Slice> slices,
                                      String diffText, Path repoRoot, CommentVerifier verifier,
                                      java.util.function.Predicate<String> enabled) {
        MethodBodies.Slice slice = AstLineResolver.namedCandidates(item.text()).stream()
                .map(slices::get).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (slice == null) return null;   // 定位不到方法，无从谈起
        for (String rule : RULE_ORDER) {
            if (rule.equals(item.ruleId()) || !enabled.test(rule)) continue;
            Pattern keywords = RESCUE_KEYWORDS.get(rule);
            if (keywords == null || !keywords.matcher(item.text()).find()) continue;
            if (!CommentVerifier.signatureApplies(rule, slice.body())) continue;
            String retagged = retagRule(item.text(), rule);
            if (verifier.verify(rule, retagged, diffText, repoRoot).verdict()
                    == CommentVerifier.Verdict.PASS) {
                return new Item(rule, retagged);
            }
        }
        return attemptRetarget(item, slices, diffText, repoRoot, verifier, enabled);
    }

    /**
     * 改靶：规则编号贴对了，但方法（连同文件名）指错了。
     * <p>
     * c08 实测：R1 的形态（同行多算术运算符）只在 computeFee 的 {@code base * rate + extra} 成立，
     * 模型却把它指到 stateLabel 的 {@code code == 7} 上——门按形态拒得没错，可这条意见的
     * 实体确实存在，只是位置错了。指错位置和贴错编号是同一类失误，修法也该对称：
     * <b>规则的形态在 diff 里唯一成立的那一处，就是它真正指的代码</b>。
     * <p>
     * 三道约束，缺一不可：① 所指方法里该规则形态【不】成立（成立还过不了门是别的原因，
     * 改靶只会添乱）；② 全 diff 内该形态唯一成立（两处以上就无法判断它指哪个，宁可放弃）；
     * ③ 改靶后的意见必须过完整校验门（标识符溯源、文件×方法归属、注释陷阱全查一遍）。
     * 正文一字不改，只动「文件:」与「方法:」两个定位字段。
     */
    private static Item attemptRetarget(Item item, Map<String, MethodBodies.Slice> slices,
                                        String diffText, Path repoRoot, CommentVerifier verifier,
                                        java.util.function.Predicate<String> enabled) {
        if (item.ruleId() == null || !enabled.test(item.ruleId())) return null;
        MethodBodies.Slice pointed = AstLineResolver.namedCandidates(item.text()).stream()
                .map(slices::get).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (pointed == null) return null;
        if (CommentVerifier.signatureApplies(item.ruleId(), pointed.body())) return null;
        List<Map.Entry<String, MethodBodies.Slice>> hits = slices.entrySet().stream()
                .filter(e -> CommentVerifier.signatureApplies(item.ruleId(), e.getValue().body()))
                .toList();
        if (hits.size() != 1) return null;
        MethodBodies.Slice target = hits.get(0).getValue();
        if (!retargetBodyConsistent(item.text(), pointed, target)) {
            log.info("[recall] 放弃改靶：断言段引用了原方法专有的标识符，"
                    + "搬过去会张冠李戴（宁可拒绝，不可造谣）");
            return null;
        }
        String moved = retargetLocation(item.text(), hits.get(0).getKey(), target.file());
        if (moved == null) return null;
        if (verifier.verify(item.ruleId(), moved, diffText, repoRoot).verdict()
                == CommentVerifier.Verdict.PASS) {
            return new Item(item.ruleId(), moved);
        }
        return null;
    }

    /**
     * 改靶前的「正文归属」检查：正文一字不改，就必须确认它讲的确实是目标方法。
     * <p>
     * 2026-11-14 真实仓库实弹：一条 R2 意见本是针对 {@code InventoryService.reserve}
     * 的「未检查 stock 是否为 null」，因 R2 形态全 diff 唯一成立在 {@code firstTier}
     * 而被改靶搬了过去——定位字段改了，正文里的 {@code stock} 却不属于 PricingService，
     * 于是系统自己造出「firstTier 未检查 stock」的假阳性，还写进「救回 1 条」注记。
     * <p>
     * 规则：断言段里凡属于【原指方法体】的专有标识符，在【目标方法体】找不到就放弃改靶。
     * 只查断言段（建议段写的是尚不存在的改法，本来就不该在代码里）；纯字符串比对，0 次模型调用。
     */
    static boolean retargetBodyConsistent(String text, MethodBodies.Slice pointed,
                                          MethodBodies.Slice target) {
        if (pointed == null || target == null) return true;   // 切不出方法体时保守放行，交给校验门
        java.util.Set<String> from = identifiers(pointed.body());
        java.util.Set<String> to = identifiers(target.body());
        for (String id : identifiers(problemSegment(text))) {
            if (GENERIC_TOKENS.contains(id)) continue;
            if (from.contains(id) && !to.contains(id)) return false;
        }
        return true;
    }

    /** 只取「断言段」：{@code [R2][P0] 文件:X | 方法:m | 断言 | 建议} 的第 3 段；格式不完整时退回全文。 */
    private static String problemSegment(String text) {
        String[] parts = (text == null ? "" : text).split("\\|", -1);
        return parts.length >= 3 ? parts[2] : (text == null ? "" : text);
    }

    private static java.util.Set<String> identifiers(String s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        Matcher m = IDENT_TOKEN.matcher(s == null ? "" : s);
        while (m.find()) out.add(m.group());
        return out;
    }

    /** 只改「文件:」与「方法:」两个定位字段；任一段都没匹配上就返回 null（不猜格式）。 */
    static String retargetLocation(String text, String method, String file) {
        String out = text.replaceFirst("(?<![\\w$])方法:\\s*[\\w$]+", "方法:" + method);
        if (file != null && !file.isBlank()) {
            out = out.replaceFirst("(?<![\\w$])文件:\\s*[^\\s|]+", "文件:" + file);
        }
        return out.equals(text) ? null : out;
    }

    /** 把意见开头的规则编号换成改判后的编号，正文（定位、描述、建议）一字不改。 */
    static String retagRule(String text, String newRule) {
        return text.replaceFirst("(?i)^\\s*\\[?\\s*R\\d+\\s*\\]?", "[" + newRule + "]");
    }

    /** 改靶条数：规则没变、文本变了（定位字段被改到形态唯一成立的方法）。 */
    private static int countRetargeted(List<Item> before, List<Item> after) {
        int n = 0;
        for (int k = 0; k < before.size() && k < after.size(); k++) {
            if (before.get(k).ruleId().equals(after.get(k).ruleId())
                    && !before.get(k).text().equals(after.get(k).text())) n++;
        }
        return n;
    }

    private static int countRetagged(List<Item> before, List<Item> after) {
        int n = 0;
        for (int k = 0; k < before.size() && k < after.size(); k++) {
            if (!before.get(k).ruleId().equals(after.get(k).ruleId())) n++;
        }
        return n;
    }

    /**
     * 并入确定性意见：同方法同规则已有 PASS 意见就不重复；曾是 × 的凑数 R8 由它取代，
     * 避免报告里 √/× 各出现一条同方法同规则的重影。
     */
    private static List<Item> mergeDeterministic(List<Item> items, List<Item> found,
                                                 String diffText, Path repoRoot,
                                                 CommentVerifier verifier) {
        List<Item> out = new ArrayList<>(items);
        for (Item d : found) {
            String key = keyOf(d);
            boolean alreadyPass = out.stream().anyMatch(i -> keyOf(i).equals(key)
                    && verifier.verify(i.ruleId(), i.text(), diffText, repoRoot).verdict()
                    == CommentVerifier.Verdict.PASS);
            if (alreadyPass) continue;
            out.removeIf(i -> keyOf(i).equals(key));
            out.add(d);
        }
        return out;
    }

    /** 补问专用上下文：只有目标方法 + 它的文件名；切不出来返回 null，调用方回退整份 diff。 */
    private static String methodContext(String method, MethodBodies.Slice slice) {
        if (slice == null || slice.body().isBlank()) return null;
        String file = slice.file().isBlank() ? "" : "文件: " + slice.file() + "\n";
        return COMMON + "\n"
                + "以下是待评审的代码变更，只包含 " + method + " 这一个方法；其余代码一律不评论。\n"
                + file + "```java\n" + slice.body() + "```\n";
    }

    /**
     * 覆盖判定用的「有效意见」：只保留通过确定性校验的那些。
     * 这里只做无副作用的判定（不写 history、不算行号），真正的分区呈现仍在 buildReport 里。
     * 抽成包级静态方法是为了能被离线断言锁住，不依赖 Spring 容器和模型。
     */
    static List<Item> acceptedForCoverage(List<Item> items, String diffText, Path repoRoot,
                                          CommentVerifier verifier) {
        return items.stream()
                .filter(i -> verifier.verify(i.ruleId(), i.text(), diffText, repoRoot).verdict()
                        == CommentVerifier.Verdict.PASS)
                .toList();
    }

    /** diff 里新增/修改、但没有任何一条【通过校验的】意见提到的写法名——为空表示覆盖齐了。 */
    static List<String> uncoveredMethods(String diff, List<Item> items, Path repoRoot) {
        java.util.Set<String> methods = new java.util.LinkedHashSet<>(addedMethodNames(diff));
        // repo 模式：把「声明不在 diff 内、但方法体被改动触及」的方法也纳入补问候选
        // （与 MethodBodies 的补片用同一套判定；diff 模式下 repoRoot 为 null、不增加任何方法）。
        methods.addAll(MethodBodies.touchedMethodNames(diff, repoRoot));
        if (methods.size() < 2) return List.of();   // 单方法 diff 不存在"漏了哪个方法"的问题
        java.util.Set<String> covered = new java.util.HashSet<>();
        for (Item i : items) covered.addAll(AstLineResolver.namedCandidates(i.text()));
        return methods.stream().filter(m -> !covered.contains(m)).toList();
    }

    /** 两参数重载：无账本场景（离线探针）保持原行为，账本只在流水线里启用。 */
    private String generateComments(String shared, String retryHint) {
        return generateComments(shared, retryHint, null, "未分类", "");
    }

    private String generateComments(String shared, String retryHint,
                                    UsageTrace.Collector usage, String kind, String target) {
        for (int i = 1; i <= 2; i++) {
            // 第二次采样的提示分两档：主调用泛泛地要求"直接写意见"；补问则点名
            // "程序已检测到可疑形态"——进补问名单的方法全部经过 suspiciousMethods
            // 的形态筛选，这句话是真的，不是施压话术；它的作用是把模型从
            // {"items":[]} 的沉默吸引子里拽出来，多出来的幻觉仍由校验链兜底。
            String regen = i == 1 ? "" : retryHint == null
                    ? "\n[重新生成] 上一次没有给出有效意见，请直接写出针对该 diff 的评审意见。"
                    : "\n[重新生成] 程序检测到该方法体里存在可疑代码形态，请逐行仔细检查后"
                            + "只输出该方法的意见。";
            try {
                long callStart = System.nanoTime();
                String task = reviewTask() + regen + (retryHint == null ? "" : retryHint);
                int estimatedPrompt = estimateTokens(shared) + estimateTokens(task);
                ChatResponse response = chatClient.prompt()
                        .system(shared)
                        .user(task)
                        .options(REQUEST_OPTS)
                        .call()
                        .chatResponse();
                if (usage != null && response != null) {
                    long[] counts = tokenCountsOf(response);
                    usage.record(kind, target, counts[0], counts[1], (System.nanoTime() - callStart) / 1_000_000,
                            estimatedPrompt, NUM_CTX);
                    if (estimatedPrompt >= NUM_CTX || counts[0] + counts[1] >= NUM_CTX) {
                        log.warn("[budget] 可能触及上下文上限：{} {} estimated={} prompt={} completion={}",
                                kind, target, estimatedPrompt, counts[0], counts[1]);
                    }
                }
                String out = response == null || response.getResult() == null
                        ? "" : response.getResult().getOutput().getText();
                String text = cleanText(out);
                if (text.isBlank()) continue;
                // best-of-2 采样：temperature=0.8 下两次采样相互独立，第一次就给
                // "未发现明显问题"多半是掉进了字面逃生门的低概率路径，再抽一次，
                // 逃出沉默吸引子的机会接近翻倍；高温多出来的幻觉由校验链兜底。
                // 代价：真干净的 diff 会多付一次调用（本地 CPU 约 30s），可接受。
                // JSON 时代：{"items":[]} 与字面 NO_ISSUE 等价，同样走重采样/可读化——
                // 裸 JSON 进报告用户看不懂，两次都空就给一句可读的"未发现明显问题"。
                // 2026-11-14 晚 c08 实测（103 秒 ≈ 主调用 2 次 + 补问 6 次）：format=json
                // 之后 {"items":[]} 出现得更勤，6 次补问 5 次空手——原先 retryHint != null
                // 时豁免重采样，是文本时代"补问常问干净方法、空答是真答案"的遗产；
                // 现在补问名单里全是可疑度>0 的方法，空答是小概率事件，单样本判沉默
                // 等于把主调用刚治好的沉默吸引子又让补问单独暴露一遍。补问同样吃 best-of-2。
                boolean emptyJson = isEmptyJsonItems(text);
                if (i == 1 && (text.equals(NO_ISSUE) || emptyJson)) continue;
                if (emptyJson) return NO_ISSUE;
                return text;
            } catch (Exception callFailed) {
                // 单次调用失败不阻塞，交给下一次/降级；但必须留痕：
                // 否则模型超时/挂起时，用户只看到「无有效输出」，排查无门
                log.warn("[llm] 第 {} 次调用失败（{} {}）: {}", i, kind, target, callFailed.toString());
            }
        }
        return "未能生成评审意见（模型无有效输出）。";
    }

    /**
     * 采集一次模型调用的 usage（纯记账，不读不写任何意见内容）。
     * Spring AI 的 Ollama 适配把 {@code prompt_eval_count} / {@code eval_count} 映射成 Usage；
     * 拿不到（代理透传丢字段等）就记 0 并在报告里声明缺口——绝不用字符数估 token，
     * 中文 1 字≈1 token、ASCII≈0.3，估算值会把预算讨论带偏。
     */
    static void recordTokenUsage(UsageTrace.Collector usage, String kind, String target,
                                 ChatResponse response, long elapsedMs) {
        if (usage == null || response == null) return;
        long[] counts = tokenCountsOf(response);
        usage.record(kind, target, counts[0], counts[1], elapsedMs);
    }

    /**
     * 从一次响应里取 (prompt, completion) token。包级静态是为了能离线喂一个带 Usage 的
     * 假 ChatResponse 锁住口径——真实调用要 2~4 分钟、且拿不到确定的 token 数，没法进单测。
     * 拿不到就是 0，不猜。
     */
    static long[] tokenCountsOf(ChatResponse response) {
        Usage u = response == null || response.getMetadata() == null
                ? null : response.getMetadata().getUsage();
        Integer pt = u == null ? null : u.getPromptTokens();
        Integer ct = u == null ? null : u.getCompletionTokens();
        return new long[]{pt == null ? 0 : pt, ct == null ? 0 : ct};
    }

    /**
     * 任务说明。设计依据 burden_experiment.py 的对照实验（同 diff、同温度 0.8）：
     * <ul>
     *   <li>A 组（9 条 check 清单 + 五段式 + "未发现明显问题"出口）：3 采样 2 次沉默；</li>
     *   <li>B 组（保留清单、只减格式）：3/3 沉默，且 2-4s 秒回——清单+出口组合是沉默吸引子；</li>
     *   <li>C 组（零约束）：3/3 找到问题，但 c04 输出 20 条复读垃圾——没有约束就没有精确率；</li>
     *   <li>D 组（一行 legend + 轻格式 + 无出口）：6/6 命中，c06 五雷一次全收。</li>
     * </ul>
     * 关键结论：模型报不报，取决于提示词里有没有"字面逃生门"；报得准不准，才需要规则约束。
     * 2026-11-14 起输出载体从竖线文本改为 JSON（Ollama format=json 解码期约束，见 REQUEST_OPTS）：
     * 自由文本时代的格式漂移（findBySku:findBySku、漏「文件:」前缀、字段粘连、续行拼接）
     * 全部由载体层消灭，解析层只需渲染字段。行为约束（每个方法都查、不凑数、方法名要具体）
     * 与沉默出口的处理保持 D 组口径不变。JSON 治不了内容错误（错贴编号、幻觉），仍归校验链。
     */
    private String reviewTask() {
        return PromptFactory.reviewTaskText(rules.legendText());
    }

    /** 以下包级静态入口委托给 {@link PromptFactory}，保留给单测与外部调用方。 */
    static String reviewTaskText(String legend) {
        return PromptFactory.reviewTaskText(legend);
    }

    static String supplementHint(String method) {
        return PromptFactory.supplementHint(method);
    }

    /** 提示词模板指纹（实现见 {@link PromptFactory#promptFingerprint(String)}）。 */
    public String promptFingerprint() {
        return PromptFactory.promptFingerprint(rules.legendText());
    }

    static String promptFingerprint(String legend) {
        return PromptFactory.promptFingerprint(legend);
    }

    static String sha256Hex(String s) {
        return PromptFactory.sha256Hex(s);
    }

    // ---------- 报告组装：逐条校验 + 分区呈现（绝不静默丢弃） ----------

    record Item(String ruleId, String text, boolean deterministic) {
        Item(String ruleId, String text) {
            this(ruleId, text, false);
        }
    }

    // ---------- 严重度（确定性推导，不让模型自评） ----------

    /** 严重度排序权重：P0（缺陷/安全）< P1（性能）< P2（可维护性）< 未知。 */
    static int severityOrder(String sev) {
        return switch (sev == null ? "" : sev) {
            case "P0" -> 0;
            case "P1" -> 1;
            case "P2" -> 2;
            default -> 3;
        };
    }

    /**
     * 严重度标签插在规则 ID 之后（[R3] → [R3][P0]）。
     * 不能放最前（[P0][R3] 会让 ITEM_HEAD 的 find 解析不到规则 ID），
     * 也不能只放行尾——人扫报告时第一眼要看到级别。
     */
    static String tagSeverity(String text, String sev) {
        Matcher m = ITEM_HEAD.matcher(text);
        if (!m.find()) return "[" + sev + "] " + text;
        return text.substring(0, m.end()) + "[" + sev + "]" + text.substring(m.end());
    }

    /** 分区头部的严重度构成（P0×1、P2×2），让人一眼看到有没有必须处理的。 */


    /** 给通过校验的意见锚定代码片段并生成沉淀记录（仅仓库模式）。 */
    static void anchorAndRecord(String ruleId, String displayText, String repoPath,
                                 Map<String, Map<Integer, String>> addedLines,
                                 List<ReviewHistoryService.Entry> records) {
        if (repoPath == null) return;
        Matcher m = LOC.matcher(displayText);
        if (!m.find()) {
            log.info("[anchor] " + ruleId + " 未沉淀：意见无 文件:行号 形态");
            return;
        }
        // LOC 的字符类含 []（为数组式路径留的），意见带 [R2][P0] 前缀且路径紧跟其后时，
        // 贪婪匹配会把严重度标签一起吞进文件名——实测 cra-test-repo 的 R2·findName
        // 整轮未沉淀就是这么来的（endsWith 落空，静默跳过）。剥掉前导 [xxx] 标签再比对。
        String fileName = m.group(1).replaceFirst("^(?:\\[[^\\]]*\\])+", "");
        int line = Integer.parseInt(m.group(2));
        if (fileName.isBlank()) {
            log.info("[anchor] " + ruleId + " 未沉淀：剥掉标签后文件名为空");
            return;
        }
        String diffPath = addedLines.keySet().stream()
                .filter(k -> k.endsWith(fileName))
                .findFirst().orElse(null);
        if (diffPath == null) {
            log.info("[anchor] " + ruleId + " 未沉淀：" + fileName
                    + " 不在 diff 文件清单 " + addedLines.keySet() + " 中");
            return;
        }
        String snippet = ReviewHistoryService.snippetFor(addedLines.get(diffPath), line);
        if (snippet == null) {
            // 锚定行不在 diff 新增行里（catch 内部只改一行、声明行是上下文等场景）：
            // 回退读磁盘现行文件取该行。沉淀要回答的是「这段代码后来有没有被改」，
            // 锚在现行代码上同样成立——cra-test-repo 的 R5·process 就是这么漏记的。
            snippet = ReviewHistoryService.lineAt(Path.of(repoPath, diffPath), line);
        }
        if (snippet == null) {
            log.info("[anchor] " + ruleId + " 未沉淀：" + fileName + ":" + line
                    + " 在新增行与磁盘现行文件里都锚不到片段");
            return;
        }
        // 采纳判定的指纹 = 被评论方法的「方法体原文」，不是锚到的那一行。
        // AST 定位写的是 36-46 这种范围，LOC 只取首数字 36 → 那行是方法声明行；
        // 存它会导致「改了方法体永远判未采纳」。定位不到方法体时退回单行，保持旧行为。
        String body = MethodBodySnippet.of(Path.of(repoPath, diffPath), line, snippet);
        String stored = body == null ? snippet : body;
        records.add(new ReviewHistoryService.Entry(
                repoPath, diffPath, line, ruleId, stored, Instant.now().toString()));
        log.info("[anchor] " + ruleId + " " + fileName + ":" + line + " 已沉淀"
                + (body == null ? "（单行回退）" : " 方法体 " + body.split("\\R").length + " 行"));
    }

    // 模型输出解析已外提到 {@link ItemParser}；保留下面的包级静态入口给调用方与单测。
    static boolean isNoIssue(String line) {
        return ItemParser.isNoIssue(line);
    }

    static List<Item> parseItems(String body) {
        return ItemParser.parseItems(body);
    }

    static String normalizeRuleId(String raw) {
        return ItemParser.normalizeRuleId(raw);
    }

    static List<Item> parseJsonItems(String body) {
        return ItemParser.parseJsonItems(body);
    }

    static List<Item> parseLineItems(String body) {
        return ItemParser.parseLineItems(body);
    }

    static boolean isEmptyJsonItems(String text) {
        return ItemParser.isEmptyJsonItems(text);
    }

    /**
     * 新增行里"方法声明"的形态：可带修饰符与返回类型，参数表非空或空都行。
     * 只用来估算"这个 diff 有几个方法"，判错（多算/少算）只影响要不要补采样，不影响报告。
     */
    private static final Pattern ADDED_METHOD = Pattern.compile(
            "^(?:(?:public|protected|private|static|final|synchronized|abstract|default|native)\\s+)*"
                    + "[A-Za-z_$][\\w$<>\\[\\],.?\\s]*?\\s+([A-Za-z_$][\\w$]*)\\s*\\([^;]*\\)\\s*"
                    // throws 子句可选：实测 2026-11-14，"public Order find(String id) throws SQLException {"
                    // 因 throws 不识别被当成非方法行，带 throws 的方法整体漏出补问候选
                    // （该 diff 只剩一个方法 → 触发"单方法 diff"短路 → 谁都不补问）。
                    + "(?:throws\\s+[\\w$]+(?:\\s*,\\s*[\\w$]+)*\\s*)?\\{?\\s*$");
    private static final java.util.Set<String> CONTROL_WORDS =
            java.util.Set.of("if", "for", "while", "switch", "catch", "else", "do", "try", "synchronized");
    /** 意见里出现的 .java 文件名，用于补漏合并时判重。 */
    private static final Pattern FILE_TOKEN = Pattern.compile("([A-Za-z_$][\\w$]*\\.java)");

    /** diff 新增/修改的方法名（按出现顺序去重）。 */
    static List<String> addedMethodNames(String diff) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (diff == null) return List.of();
        for (String raw : diff.split("\\R")) {
            if (!raw.startsWith("+") || raw.startsWith("+++")) continue;
            String s = raw.substring(1).trim();
            if (s.isEmpty() || s.contains(";") || s.contains("=") || s.startsWith("@")) continue;
            Matcher m = ADDED_METHOD.matcher(s);
            if (m.matches() && !CONTROL_WORDS.contains(m.group(1))) names.add(m.group(1));
        }
        return new ArrayList<>(names);
    }

    /** 统计 diff 新增/修改了几个方法（按方法名去重）。 */
    static int countAddedMethods(String diff) {
        return addedMethodNames(diff).size();
    }

    /**
     * 两次采样的并集：以"规则 ID + 文件名 + 方法名"为键去重。
     * 方法名拿不到时退回"规则 + 文件"——宁可少收一条重复意见，也不让报告变成重影。
     */
    static List<Item> mergeByRuleAndFile(List<Item> first, List<Item> second) {
        List<Item> merged = new ArrayList<>(first);
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Item i : first) seen.add(keyOf(i));
        for (Item i : second) {
            if (seen.add(keyOf(i))) merged.add(i);
        }
        return merged;
    }

    /**
     * 改判/改靶之后必须再收一次去重：改靶会把意见挪到【已经有意见】的位置（同规则+文件+方法），
     * 而所有合并都发生在改靶之前，于是两条并存。2026-11-14 实弹报告里 R2@firstTier 出现两条，
     * 其中一条还是改靶搬过来的串台意见，两条都进了「已核实」并各沉淀一次。
     * <p>
     * 同键时优先留能过完整校验门的那条，避免「被拒意见在前、改靶 PASS 在后」时反而丢真发现。
     * 调用点：三处 rescueMisTagged 之后各一次（主调用 / 方法补问 / 规则定向补问）。
     */
    static List<Item> dedupAfterRescue(List<Item> items, String diffText, Path repoRoot,
                                       CommentVerifier verifier) {
        List<Item> out = new ArrayList<>(items.size());
        Map<String, Integer> at = new LinkedHashMap<>();
        for (Item i : items) {
            String key = keyOf(i);
            Integer idx = at.get(key);
            if (idx == null) {
                at.put(key, out.size());
                out.add(i);
                continue;
            }
            boolean oldPass = verifier.verify(out.get(idx).ruleId(), out.get(idx).text(), diffText, repoRoot)
                    .verdict() == CommentVerifier.Verdict.PASS;
            boolean newPass = verifier.verify(i.ruleId(), i.text(), diffText, repoRoot)
                    .verdict() == CommentVerifier.Verdict.PASS;
            if (newPass && !oldPass) out.set(idx, i);
        }
        return out;
    }

    private static String keyOf(Item item) {
        Matcher m = FILE_TOKEN.matcher(item.text());
        String file = m.find() ? m.group(1) : item.text().substring(0, Math.min(20, item.text().length()));
        List<String> named = AstLineResolver.namedCandidates(item.text());
        String method = named.isEmpty() ? "" : named.get(0);
        return item.ruleId() + "|" + file + "|" + method;
    }

    /** 一行化 + 截断：日志里看原文用，太长会把控制台刷没。 */
    private static String oneLine(String s) {
        String t = s == null ? "" : s.replaceAll("\\R", " ⏎ ").trim();
        return t.length() <= 200 ? t : t.substring(0, 200) + "…";
    }

    // ---------- 上下文预算控制（实现已外提到 {@link DiffBudget}；保留旧入口） ----------

    static DiffBudget.FittedDiff fitDiff(String diff, int maxFiles) {
        return DiffBudget.fitDiff(diff, maxFiles);
    }

    static List<String> splitByFile(String diff) {
        return DiffBudget.splitByFile(diff);
    }

    static String headWithinBudget(String block, int budget) {
        return DiffBudget.headWithinBudget(block, budget);
    }

    static int estimateTokens(CharSequence s) {
        return DiffBudget.estimateTokens(s);
    }

    private String cleanText(String raw) {
        return ItemParser.cleanText(raw);
    }
}
