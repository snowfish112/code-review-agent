package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.codereviewagent.model.ReviewReport;
import com.example.codereviewagent.model.UsageTrace;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.ai.model.ollama.autoconfigure.OllamaChatProperties;
import org.springframework.stereotype.Service;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * 埋雷评测闭环（借鉴 BitsAI-CR 用历史真实意见量化准确率 77.09% 的思路）。
 * <p>
 * 为什么要它：单元测试只能锁"校验层不退化"（确定性部分），锁不住
 * "整条流水线的实际效果"——7B 的召回率有波动（同一 diff 一轮报、一轮不报），
 * 没有量化指标就无法回答"这轮 prompt 改完到底变好还是变坏"。
 * <p>
 * 评测集：{@code eval/cases/} 下若干埋雷 case（按 index.txt 分三组：[stress] 两份真实规模压力用例、
 * [real-repo] 真实 git 仓库泛化用例 c09~c11、[hold-out] 留出集 h01~h03——只冻结、不针对其分数调参；
 * 早期小用例满召回后已退役，c06 的 diff 留在 src/test/resources/fixtures/ 作单测夹具），
 * 每个 case = 一份带已知缺陷的 diff + expected.txt（期望命中的 规则ID | 文件 | 方法）。
 * 由 index.txt 的 [组名] 分段，同组单独统计一笔账。
 * <p>
 * 为什么要 real-repo 这一组：c07/c08 的形态签名当初是照这两份埋雷调出来的，
 * 出题人与阅卷人同源；且它们没有「形似但无病」的干净对照，误报连触发条件都没有。
 * 两件事叠起来，precision 1.000 是设计上的必然，测不出泛化能力。c09 有 11 个真雷 +
 * 5 个干净对照 + 3 个中性方法，第一次让真实精度显影（旧代码人工抽查 11/13 = 0.846）。
 * 单独成组是为了不把新题目的分数混进 stress 的历史基线。
 * 跑评测 = 逐 case 走完整流水线（生成→校验→分区），再对最终报告打分：
 * <ul>
 *   <li><b>召回</b>：埋雷被报出且通过校验（已核实区）；</li>
 *   <li><b>软召回</b>：报出但未通过校验（未核实区）——模型看见了，校验链没敢确认；</li>
 *   <li><b>部分命中</b>：规则+文件对、方法字段漂移；单列，不混进严格召回；</li>
 *   <li><b>误报</b>：已核实区里不属于任何埋雷的意见（模型自己找出来的"问题"）。</li>
 * </ul>
 * 另记每个 case 的耗时 / 行数 / 方法数——没有规模，分数无法解释。
 * 7B 采样抖动大（同一份压力用例三轮命中可差 0.5），判断改动好坏必须多轮取均值，
 * 见项目根目录 eval_trend.py。
 * 与测试基线的分工：测试基线是回归门禁（每次 mvn test 必跑、不出网），
 * 评测闭环是效果度量（要调 LLM，手动触发，POST /api/review/eval）。
 * <p>
 * 打分只认最终报告文本——报告是用户看到的唯一契约，评它才不会出现
 * "内部数据和报告不一致"的两本账。
 */
@Service
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);

    private final CodeReviewService reviewService;
    private final ObjectMapper om = new ObjectMapper();
    /** 报告存档目录。默认 "." 保持旧行为：报告与既有趋势数据留在工作目录。 */
    private final Path reportDir;
    /** 可复现字段：模型名 / 温度来自配置，随报告落盘——分数必须能对上「用哪版模型、什么温度」。 */
    private final String model;
    private final Object temperature;
    private final Path externalManifest;

    /** 兼容既有单测：{@code new EvalService(null)} 只用于 loadCases / 打分，不写盘。 */
    public EvalService(CodeReviewService reviewService) {
        this.reviewService = reviewService;
        this.reportDir = Path.of(".").toAbsolutePath().normalize();
        this.model = "unknown";
        this.temperature = "unknown";
        this.externalManifest = null;
    }

    @Autowired
    public EvalService(CodeReviewService reviewService,
                       @Value("${review.report-dir:.}") String reportDir,
                       OllamaChatProperties properties,
                       @Value("${review.external-eval-manifest:}") String externalManifest) {
        this.reviewService = reviewService;
        this.reportDir = Path.of(reportDir).toAbsolutePath().normalize();
        this.externalManifest = externalManifest.isBlank() ? null : Path.of(externalManifest);
        var options = properties.getOptions();
        this.model = options.getModel() == null || options.getModel().isBlank() ? "unknown" : options.getModel();
        this.temperature = options.getTemperature() == null ? "unknown" : options.getTemperature();
    }

    /** 一个埋雷的期望：这条缺陷应该被 [ruleId] 意见命中，且指向 file 的 method。 */
    record Expectation(String ruleId, String file, String method) {
    }

    /**
     * group 来自 index.txt 的 [组名] 段头（当前只有 [stress]）。
     * 为什么要分组：真实规模压力用例必然把整体召回拉低，混在一起算就分不清
     * 「这轮改动让回归退步了」还是「压力用例本来就难」——每组的账要能单独看。
     */
    record Case(String name, String group, String diff, List<Expectation> expectations) {
    }

    record CaseResult(String name, int expectedCount, int hits, int softHits, int falsePositives,
                      int unverifiedCount, int rejectedCount, List<String> missed) {
    }

    /** 评测 case 清单（classpath: eval/cases/index.txt，[组名] 分段，其余每行一个 case 目录名）。 */
    List<Case> loadCases() {
        List<Case> cases = new ArrayList<>();
        String group = "stress";   // 与当前点名册一致；即使漏写段头也不会被算进已退役的 baseline
        String index = readClasspath("/eval/cases/index.txt");
        for (String line : index.split("\\R")) {
            String name = line.trim();
            if (name.isEmpty() || name.startsWith("#")) continue;
            if (name.startsWith("[") && name.endsWith("]")) {
                group = name.substring(1, name.length() - 1).trim();
                continue;
            }
            String diff;
            String expected;
            try {
                diff = readClasspath("/eval/cases/" + name + "/diff.txt");
                expected = readClasspath("/eval/cases/" + name + "/expected.txt");
            } catch (RuntimeException e) {
                // 快速失败，不做静默跳过：少跑一个用例却给出漂亮分数，比报错危险得多。
                // 但报错必须能直接指导修复——实测踩过「删了用例目录、index.txt 没同步」这个坑。
                throw new IllegalStateException(
                        "评测清单 index.txt 仍登记着用例 '" + name
                                + "'，但 classpath 下读不到它的 diff.txt / expected.txt。"
                                + "删掉用例目录后请同步删除 index.txt 里的名字，或恢复该目录。原始错误："
                                + e.getMessage(), e);
            }
            List<Expectation> exp = new ArrayList<>();
            for (String e : expected.split("\\R")) {
                if (e.isBlank()) continue;
                String[] parts = e.split("\\|");
                exp.add(new Expectation(parts[0].trim(), parts[1].trim(),
                        parts.length > 2 ? parts[2].trim() : ""));
            }
            cases.add(new Case(name, group, diff, List.copyOf(exp)));
        }
        return cases;
    }

    record ExternalCase(String name, String repository, String baseCommit, String headCommit,
                        String diff, List<Expectation> expectations) {
    }

    static List<ExternalCase> readExternalCases(Path manifest) {
        if (manifest == null) throw new IllegalArgumentException("未配置 review.external-eval-manifest");
        try {
            List<ExternalCase> cases = new ObjectMapper().readerForListOf(ExternalCase.class)
                    .readValue(manifest.toFile());
            Set<String> names = new java.util.HashSet<>();
            if (cases == null || cases.isEmpty()) throw new IllegalArgumentException("外部评测清单为空");
            for (ExternalCase c : cases) {
                if (c == null || c.name() == null || !c.name().matches("[a-zA-Z0-9_-]+") || !names.add(c.name())
                        || c.repository() == null || c.repository().isBlank()
                        || !commitId(c.baseCommit()) || !commitId(c.headCommit())
                        || c.baseCommit().equals(c.headCommit()) || c.diff() == null || c.diff().isBlank()
                        || c.expectations() == null || c.expectations().stream().anyMatch(e -> e == null
                        || e.ruleId() == null || !e.ruleId().matches("R[1-9]")
                        || e.file() == null || e.file().isBlank() || e.method() == null)
                        || new java.util.HashSet<>(c.expectations()).size() != c.expectations().size()) {
                    throw new IllegalArgumentException("外部清单用例缺少来源、diff、唯一名称或有效期望");
                }
            }
            return List.copyOf(cases);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("无法读取外部评测清单", e);
        }
    }

    private static boolean commitId(String value) {
        return value != null && value.matches("[0-9a-f]{40}|[0-9a-f]{64}");
    }

    private String readClasspath(String path) {
        try (var in = getClass().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("classpath 缺少 " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException("读取评测资源失败: " + path, e);
        }
    }

    // ---------- 可复现字段（纯本地、不新增依赖；失败写 unknown，不编造） ----------

    /** 评测可复现字段，包级可见供离线验证。 */
    Map<String, Object> reproFields(List<Case> cases) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model", model);
        m.put("temperature", temperature);
        m.put("requestOptions", CodeReviewService.reviewRequestOptions());
        String corePromptTemplateHash = promptHash();
        m.put("promptHash", corePromptTemplateHash);
        m.put("corePromptTemplateHash", corePromptTemplateHash);
        m.put("workingTreeStatus", workingTreeStatus());
        m.put("gitCommit", gitCommit());
        m.put("caseSetVersion", caseSetVersion(cases));
        m.put("scoringVersion", "location-fields-v2");
        return m;
    }

    /** 有服务实例就用它的规则目录；离线构造（单测/工具）直接读 classpath 的 rules.yml 算。 */
    private String promptHash() {
        if (reviewService != null) return reviewService.promptFingerprint();
        try {
            return CodeReviewService.promptFingerprint(new RuleCatalog().legendText());
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * 当前提交号（12 位短哈希）。读不到（非 git 仓库 / 未装 git）写 {@code unknown}——
     * 复现字段的价值在于诚实，宁可显示缺口也不写一个看起来像真的假哈希。
     */
    static String gitCommit() {
        return gitCommit(Path.of(System.getProperty("user.dir", ".")));
    }

    /** 指定仓库目录的版本，供测试用临时 git 仓库验证 clean/dirty 可区分。 */
    static String gitCommit(Path dir) {
        try {
            Process p = new ProcessBuilder("git", "rev-parse", "--short=12", "HEAD")
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .start();
            String out = new String(p.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "unknown";
            }
            return p.exitValue() == 0 && out.matches("[0-9a-f]{7,40}") ? out : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    static String workingTreeStatus() {
        return workingTreeStatus(Path.of(System.getProperty("user.dir", ".")));
    }

    static String workingTreeStatus(Path dir) {
        try {
            Process process = new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=normal")
                    .directory(dir.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var output = process.getInputStream()) {
                boolean dirty = output.read() != -1;
                if (dirty) output.transferTo(java.io.OutputStream.nullOutputStream());
                if (process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return dirty ? "dirty" : "clean";
                }
            } finally {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException ignored) {
            // Git metadata is optional in packaged distributions.
        }
        return "unknown";
    }

    /**
     * 题集版本 = 用例名 + 分组 + diff + 期望清单的内容哈希（16 位 hex）。
     * 不用手写版本号：手写的一定会忘记 bump；内容变了哈希必变，才能判断两轮分数是否可比。
     */
    static String caseSetVersion(List<Case> cases) {
        StringBuilder sb = new StringBuilder();
        for (Case c : cases) {
            sb.append(c.name()).append('|').append(c.group()).append('\n').append(c.diff()).append('\n');
            for (Expectation e : c.expectations()) {
                sb.append(e.ruleId()).append('|').append(e.file()).append('|').append(e.method()).append('\n');
            }
        }
        return CodeReviewService.sha256Hex(sb.toString()).substring(0, 16);
    }

    // ---------- 报告解析与打分（纯逻辑，可单测） ----------

    /** 报告里的一条意见：所在分区（√/△/×）+ 规则 ID + 原文。 */
    record ParsedItem(String section, String ruleId, String text, String source) {
        ParsedItem(String section, String ruleId, String text) {
            this(section, ruleId, text, text.endsWith(ReviewReportAssembler.DETERMINISTIC_MARKER)
                    ? "deterministic" : "model");
        }
    }

    static List<ParsedItem> parseReport(String report) {
        List<ParsedItem> items = new ArrayList<>();
        String section = "";
        for (String line : report.split("\\R")) {
            if (line.startsWith("√")) section = "√";
            else if (line.startsWith("△")) section = "△";
            else if (line.startsWith("×")) section = "×";
            Matcher m = CodeReviewService.ITEM_HEAD.matcher(line);
            if (m.find() && !section.isEmpty()) {
                items.add(new ParsedItem(section, m.group(1), line));
            }
        }
        return items;
    }

    record CaseScore(int hits, int softHits, int partialHits, int falsePositives, List<String> missed, List<ItemScore> itemScores) {
        CaseScore(int hits, int softHits, int partialHits, int falsePositives, List<String> missed) {
            this(hits, softHits, partialHits, falsePositives, missed, List.of());
        }
    }

    record ItemScore(ParsedItem item, Expectation expectation, String outcome, String matchMode) {
    }

    /**
     * 对一个 case 打分。命中分三档（都认内容不认措辞）：
     * <ol>
     *   <li><b>完整命中</b>：规则 ID + 文件 + 方法三要素都对（√ 区）；</li>
     *   <li><b>软命中</b>：三要素都对但落在 △ 区——模型看见了，校验链没敢确认；</li>
     *   <li><b>部分命中</b>：规则 ID + 文件对，方法字段漂移或缺失（模型写成类名、漏写方法）。</li>
     * </ol>
     * 为什么要部分命中这一档：eval 实测多次出现"内容全对、方法字段写成类名"的意见，
     * 按三要素严格判定会记漏报——指标失真比指标好看更危险，所以单列一档，不混进 recall。
     * 每个期望只消费一条意见（防同一意见重复计分），没被消费的期望记为漏报。
     */
    static CaseScore score(List<ParsedItem> items, List<Expectation> expectations) {
        List<ParsedItem> pass = items.stream().filter(i -> i.section().equals("√")).toList();
        List<ParsedItem> soft = items.stream().filter(i -> i.section().equals("△")).toList();

        boolean[] passUsed = new boolean[pass.size()];
        boolean[] softUsed = new boolean[soft.size()];
        int hits = 0;
        int softHits = 0;
        int partial = 0;
        List<String> missed = new ArrayList<>();

        List<ItemScore> itemScores = new ArrayList<>();
        List<Expectation> unmatched = new ArrayList<>();
        for (Expectation exp : expectations) {
            int hit = indexOfMatch(pass, exp, passUsed, true);
            if (hit >= 0) {
                passUsed[hit] = true;
                ParsedItem item = pass.get(hit);
                itemScores.add(new ItemScore(item, exp, "hit", matchMode(item.text(), exp)));
                hits++;
                continue;
            }
            hit = indexOfMatch(soft, exp, softUsed, true);
            if (hit >= 0) {
                softUsed[hit] = true;
                ParsedItem item = soft.get(hit);
                itemScores.add(new ItemScore(item, exp, "softHit", matchMode(item.text(), exp)));
                softHits++;
                continue;
            }
            unmatched.add(exp);
        }
        for (Expectation exp : unmatched) {
            int hit = indexOfMatch(pass, exp, passUsed, false);
            if (hit >= 0) {
                passUsed[hit] = true;
                itemScores.add(new ItemScore(pass.get(hit), exp, "partialHit", "fileOnly"));
                partial++;
                continue;
            }
            hit = indexOfMatch(soft, exp, softUsed, false);
            if (hit >= 0) {
                softUsed[hit] = true;
                itemScores.add(new ItemScore(soft.get(hit), exp, "partialHit", "fileOnly"));
                partial++;
                continue;
            }
            missed.add(exp.ruleId() + " " + exp.file() + " " + exp.method());
        }

        int falsePositives = 0;
        for (int i = 0; i < pass.size(); i++) {
            if (!passUsed[i]) {
                falsePositives++;
                itemScores.add(new ItemScore(pass.get(i), null, "falsePositive", "none"));
            }
        }
        for (int i = 0; i < soft.size(); i++) {
            if (!softUsed[i]) itemScores.add(new ItemScore(soft.get(i), null, "unmatchedSoft", "none"));
        }
        for (ParsedItem item : items) {
            if (item.section().equals("×")) itemScores.add(new ItemScore(item, null, "rejected", "none"));
        }
        return new CaseScore(hits, softHits, partial, falsePositives, missed, List.copyOf(itemScores));
    }

    private static int indexOfMatch(List<ParsedItem> items, Expectation exp, boolean[] used,
                                    boolean requireMethod) {
        int fallback = -1;
        for (int i = 0; i < items.size(); i++) {
            if (used[i]) continue;
            ParsedItem it = items.get(i);
            if (!it.ruleId().equals(exp.ruleId())) continue;
            if (!fileMentioned(it.text(), exp.file())) continue;
            if (requireMethod && !methodMentioned(it.text(), exp.method())) continue;
            if (!requireMethod || matchMode(it.text(), exp).equals("strictFields")) return i;
            if (fallback == -1) fallback = i;
        }
        return fallback;
    }

    /**
     * 方法命中必须带标识符边界：旧实现是 {@code contains("方法:" + method) || contains(method)}，
     * 于是 {@code 方法:reserveSafely} 会蹭中期望里的 {@code reserve}——真实仓库里
     * 「已同步方法上的 R4 误报」竟被算成真雷命中，位置精确率凭虚高。
     * 这里既保留「方法:xxx」与「竖线段里裸点名」两种宽容格式，又不让更长标识符沾光。
     * 部分命中档（requireMethod=false）不走这里，方法字段漂移仍单列，不受影响。
     */
    private static String matchMode(String text, Expectation expectation) {
        String[] fields = locationFields(text);
        return fields[0].strip().matches("(?i)^(?:文件|file)\\s*[:：].*")
                && (expectation.method().isEmpty() || fields.length > 1
                && fields[1].strip().matches("(?i)^(?:方法|method)\\s*[:：].*"))
                ? "strictFields" : "compatibilityFallback";
    }

    static boolean methodMentioned(String text, String method) {
        if (method == null || method.isEmpty()) return true;
        String[] fields = locationFields(text);
        String field = fields[0].strip().startsWith("方法") ? fields[0]
                : fields.length > 1 ? fields[1] : "";
        String value = field.strip().replaceFirst("(?i)^(?:方法|method)\\s*[:：]\\s*", "");
        String quoted = java.util.regex.Pattern.quote(method);
        return value.matches(quoted + "(?:\\s*[:：]\\s*" + quoted + "|\\([^()]*\\))?");
    }

    static boolean fileMentioned(String text, String file) {
        String actual = locationFields(text)[0].strip()
                .replaceFirst("(?i)^(?:文件|file)\\s*[:：]\\s*", "")
                .replaceFirst(":\\d+(?:-\\d+)?(?:\\s*（[^）]*）)?$", "")
                .replace('\\', '/').replaceFirst("^(?:\\./|[ab]/)", "");
        String expected = file.replace('\\', '/').replaceFirst("^(?:\\./|[ab]/)", "");
        if (actual.equals(expected)) return true;
        if (actual.matches("[^\\p{ASCII}]+")) {
            String[] fields = locationFields(text);
            if (fields.length > 1 && fields[1].strip().matches("[A-Za-z_$][\\w$]*")) {
                actual = fields[1].strip();
            }
        }
        if (actual.contains("/") && expected.contains("/")) return false;
        return actual.substring(actual.lastIndexOf('/') + 1).replaceFirst("\\.java$", "")
                .equals(expected.substring(expected.lastIndexOf('/') + 1).replaceFirst("\\.java$", ""));
    }

    private static String[] locationFields(String text) {
        return text.strip().replaceFirst("(?i)^(?:R[0-9]+\\s*)?(?:\\[[^\\]]+\\]\\s*)+", "").split("\\|", 3);
    }

    // ---------- 端到端评测（需本地模型在线） ----------

    /** 一组 case 的累加指标。分组统计是为了让压力用例不污染回归基线的分数。 */
    static final class Tally {
        int cases;
        int expected;
        int hits;
        int softHits;
        int partialHits;
        int falsePositives;
        int rejected;
        int verified;
        long elapsedMs;
        long promptTokens;
        long completionTokens;
        int modelCalls;

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cases", cases);
            m.put("expectedCount", expected);
            m.put("hits", hits);
            m.put("falsePositives", falsePositives);
            m.put("rejected", rejected);
            m.put("recall", expected == 0 ? 0 : (double) hits / expected);
            // 注意口径：这里叫 precision，但它只比对「规则 + 文件 + 方法」三要素，
            // 不校验意见结论是否说对。前端一律显示为「位置精确率」，别让位置命中冒充内容正确。
            m.put("precision", verified == 0 ? 0 : (double) hits / verified);
            m.put("suspectedHallucinationRate", suspectedHallucinationRate(
                    verified, rejected));
            m.put("elapsedMs", elapsedMs);
            m.put("elapsedSec", Math.round(elapsedMs / 100.0) / 10.0);
            m.put("modelCalls", modelCalls);
            m.put("promptTokens", promptTokens);
            m.put("completionTokens", completionTokens);
            m.put("totalTokens", promptTokens + completionTokens);
            return m;
        }
    }

    /**
     * 疑似幻觉拦截率 = 被确定性门拒掉的意见 / （√ 区意见 + × 区意见）。
     * 它只是下界：门拦不住「位置对、结论错」这类语义幻觉（真实仓库 R1@computeFee），
     * △ 区（没提实体、程序无从核验）也不计入分母。三者口径互相独立，不可混算。
     */
    static double suspectedHallucinationRate(int acceptedArea, int rejected) {
        int raw = acceptedArea + rejected;
        return raw == 0 ? 0 : (double) rejected / raw;
    }

    static void accumulate(Tally t, int expected, CaseScore s, long elapsedMs, long rejected,
                           UsageTrace usage) {
        t.cases++;
        t.expected += expected;
        t.hits += s.hits();
        t.softHits += s.softHits();
        t.partialHits += s.partialHits();
        t.falsePositives += s.falsePositives();
        t.rejected += (int) rejected;
        t.verified += (int) s.itemScores().stream().filter(item -> item.item().section().equals("√")).count();
        t.elapsedMs += elapsedMs;
        t.promptTokens += usage.promptTokens();
        t.completionTokens += usage.completionTokens();
        t.modelCalls += usage.calls();
    }

    /**
     * 跑全部 case，写 eval-report-*.json，返回汇总。每个 case 是一次真实 LLM 调用，整体较慢。
     * <p>
     * 仪表盘的三个数：每个 case 的 elapsedMs（耗时）、hits/missed（漏报）、falsePositives（误报），
     * 外加 diffLines / methodCount 标注这个 case 有多大——没有规模，分数无法解释。
     */
    public Map<String, Object> runAll() {
        return runAll(null);
    }

    /**
     * 按分组跑评测：{@code groupFilter} 为空 = 全量；非空只跑该组（如 {@code hold-out}）。
     * <p>
     * 分组跑落盘为 {@code eval-group-<组名>-*.json}，不写 {@code eval-report-*}：
     * 趋势页把 eval-report-* 当「整轮成绩」取均值，只跑半套题的轮次混进去会把均值带偏。
     */
    public Map<String, Object> runAll(String groupFilter) {
        String group = groupFilter == null ? "" : groupFilter.trim();
        Map<String, ExternalCase> external = new LinkedHashMap<>();
        if (group.equals("external")) {
            for (ExternalCase c : readExternalCases(externalManifest)) external.put(c.name(), c);
        }
        List<Case> cases = external.isEmpty() ? loadCases() : external.values().stream()
                .map(c -> new Case(c.name(), group, c.diff(), c.expectations())).toList();
        if (!group.isEmpty()) {
            cases = cases.stream().filter(c -> c.group().equals(group)).toList();
            if (cases.isEmpty()) {
                throw new IllegalArgumentException("没有该分组的评测用例: " + group);
            }
        }
        List<Map<String, Object>> caseMaps = new ArrayList<>();
        Map<String, Tally> tallies = new LinkedHashMap<>();
        Tally all = new Tally();
        Map<String, Tally> repositories = new LinkedHashMap<>();
        Map<String, Object> experiment = reproFields(cases);
        long wallStart = System.nanoTime();

        for (Case c : cases) {
            long t0 = System.nanoTime();
            ReviewReport review = reviewService.review(c.diff());
            String report = review.reviewComments();
            UsageTrace usage = review.usage();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            List<ParsedItem> parsed = parseReport(report);
            CaseScore s = score(parsed, c.expectations());
            long unverified = parsed.stream().filter(i -> i.section().equals("△")).count();
            long rejected = parsed.stream().filter(i -> i.section().equals("×")).count();

            accumulate(all, c.expectations().size(), s, elapsedMs, rejected, usage);
            accumulate(tallies.computeIfAbsent(c.group(), k -> new Tally()),
                    c.expectations().size(), s, elapsedMs, rejected, usage);

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("case", c.name());
            m.put("group", c.group());
            ExternalCase source = external.get(c.name());
            if (source != null) {
                accumulate(repositories.computeIfAbsent(source.repository(), key -> new Tally()),
                        c.expectations().size(), s, elapsedMs, rejected, usage);
                m.put("source", Map.of("repository", source.repository(), "baseCommit", source.baseCommit(),
                        "headCommit", source.headCommit()));
                m.put("diff", c.diff());
            }
            m.put("diffLines", c.diff().split("\\R").length);
            m.put("methodCount", CodeReviewService.countAddedMethods(c.diff()));
            m.put("elapsedMs", elapsedMs);
            m.put("tokenUsage", usage.toMap());
            m.put("expectedCount", c.expectations().size());
            m.put("hits", s.hits());
            m.put("softHits", s.softHits());
            m.put("partialHits", s.partialHits());
            m.put("falsePositives", s.falsePositives());
            m.put("missed", s.missed());
            m.put("unverifiedCount", unverified);
            m.put("rejectedCount", rejected);
            m.put("expectations", c.expectations());
            m.put("itemScores", s.itemScores());
            long deterministicHits = s.itemScores().stream()
                    .filter(item -> item.outcome().equals("hit") && item.item().source().equals("deterministic"))
                    .count();
            m.put("deterministicHits", deterministicHits);
            m.put("modelHits", s.hits() - deterministicHits);
            m.put("report", report);
            caseMaps.add(m);
        }

        long totalElapsedMs = (System.nanoTime() - wallStart) / 1_000_000;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("timestamp", Instant.now().toString());
        if (!group.isEmpty()) result.put("groupFilter", group);
        // 可复现字段：没有它们，分数无法回答「哪版代码/工作区、哪版提示词、什么模型参数、哪套题」。
        result.putAll(experiment);
        result.put("cases", caseMaps);
        if (!repositories.isEmpty()) {
            Map<String, Object> repositoryScores = new LinkedHashMap<>();
            repositories.forEach((name, tally) -> repositoryScores.put(name, tally.toMap()));
            result.put("repositories", repositoryScores);
        }
        result.put("totalExpected", all.expected);
        result.put("totalHits", all.hits);
        result.put("totalDeterministicHits", caseMaps.stream()
                .mapToLong(c -> ((Number) c.get("deterministicHits")).longValue()).sum());
        result.put("totalModelHits", caseMaps.stream()
                .mapToLong(c -> ((Number) c.get("modelHits")).longValue()).sum());
        result.put("totalSoftHits", all.softHits);
        result.put("totalPartialHits", all.partialHits);
        result.put("totalFalsePositives", all.falsePositives);
        result.put("recall", all.expected == 0 ? 0 : (double) all.hits / all.expected);
        result.put("softRecall", all.expected == 0 ? 0
                : (double) (all.hits + all.softHits) / all.expected);
        // 宽容召回：把"内容对、方法字段漂移"的部分命中也算上——它反映流水线的实际发现能力，
        // 与严格 recall 并列展示，不改写严格口径（指标失真比指标好看更危险）。
        result.put("lenientRecall", all.expected == 0 ? 0
                : (double) (all.hits + all.softHits + all.partialHits) / all.expected);
        // 位置精确率：只比对规则 + 文件 + 方法，不判断意见结论是否说对。
        result.put("precision", all.verified == 0 ? 0 : (double) all.hits / all.verified);
        result.put("totalRejected", all.rejected);
        result.put("totalVerified", all.verified);
        result.put("suspectedHallucinationRate", suspectedHallucinationRate(
                all.verified, all.rejected));
        // 内容准确率刻意不写进报告：程序没有人工标注就无从判断结论真伪，
        // 写一个默认 1.000 就是把能力边界之外的东西编成数字。前端显示「未标注」。
        result.put("totalElapsedMs", totalElapsedMs);
        result.put("totalElapsedSec", Math.round(totalElapsedMs / 100.0) / 10.0);
        // token 账本：来自模型实际返回的 usage，与耗时并列。省时间靠「少问 + 先问对的人」，
        // 这两个数就是那条策略的账单——哪一轮多打了几次模型、多喂了多少 token，一目了然。
        result.put("totalModelCalls", all.modelCalls);
        result.put("totalPromptTokens", all.promptTokens);
        result.put("totalCompletionTokens", all.completionTokens);
        result.put("totalTokens", all.promptTokens + all.completionTokens);

        Map<String, Object> groups = new LinkedHashMap<>();
        tallies.forEach((name, t) -> groups.put(name, t.toMap()));
        result.put("groups", groups);

        String filePrefix = group.isEmpty() ? EVAL_PREFIX
                : "eval-group-" + group.replaceAll("[^A-Za-z0-9_-]", "_") + "-";
        String fileName = filePrefix + Instant.now().toString().replaceAll("[:.]", "-") + ".json";
        try {
            AtomicJsonWriter.write(om, reportDir.resolve(fileName), result);
        } catch (Exception writeFailed) {
            // 报告写盘失败不阻塞汇总返回，但要留痕：否则「落盘成功」的返回与事实不符时无从追查
            log.warn("[eval] 评测报告写盘失败 {}: {}", fileName, writeFailed.toString());
        }
        result.put("reportFile", fileName);
        return result;
    }

    // ---------- 手动评审的存档与回放（前端评审也留报告、也进趋势） ----------

    /**
     * 手动评审存档的文件前缀。与 {@code eval-report-*} 分开命名不是为了好看：
     * 趋势页要靠它区分「跑了一轮评测（全量 2 个用例）」和「在前端审了一份 diff（单点）」，
     * 两种点位的口径不同，混在一起取均值会把单用例的点位当成整轮成绩。
     */
    public static final String MANUAL_PREFIX = "review-report-";

    /** 整轮评测存档的文件前缀：{@code eval-report-*.json}。 */
    public static final String EVAL_PREFIX = "eval-report-";

    /**
     * 把一次手动评审落盘成报告：{@code review-report-*.json}。
     * <p>
     * 关键设计——<b>只有 diff 与评测集里的用例完全一致时才打分</b>：手动评审绝大多数时候
     * 是用户自己贴的代码，没有期望清单，硬算 recall 就是编数字。命中用例则顺手复用
     * {@link #score} 的严格口径（规则 + 文件 + 方法三要素），让趋势页能把这份手动评审
     * 和整轮评测放在同一根坐标轴上比较。未命中就只记规模与耗时，不产生分数。
     * <p>
     * 存档失败不影响评审返回——报告本身已经生成，丢一份统计文件不值得让用户重跑。
     */
    public Map<String, Object> recordManual(String diff, String report, String mode, long elapsedMs) {
        return recordManual(diff, report, mode, elapsedMs, UsageTrace.EMPTY);
    }

    /**
     * 带 token 账本版本：手动评审也把「打几次模型 / 多少 token」一并存档，
     * 与整轮评测共用同一组字段名，趋势页才能把它们放在同一根坐标轴上。
     */
    public Map<String, Object> recordManual(String diff, String report, String mode, long elapsedMs,
                                            UsageTrace usage) {
        Map<String, Object> rec = new LinkedHashMap<>();
        String ts = Instant.now().toString();
        rec.put("timestamp", ts);
        rec.put("source", "manual");
        rec.put("mode", mode);
        rec.put("elapsedMs", elapsedMs);
        rec.put("tokenUsage", usage.toMap());
        rec.put("diffLines", diff == null ? 0 : diff.split("\\R").length);
        rec.put("methodCount", diff == null ? 0 : CodeReviewService.countAddedMethods(diff));
        rec.put("diffHash", hash(normalizeDiff(diff)));
        Case matched = matchCase(diff);
        if (matched != null) {
            CaseScore s = score(parseReport(report), matched.expectations());
            rec.put("case", matched.name());
            rec.put("group", matched.group());
            rec.put("expectedCount", matched.expectations().size());
            rec.put("hits", s.hits());
            rec.put("falsePositives", s.falsePositives());
            rec.put("missed", s.missed());
        } else {
            // 没匹配上不等于"不是这道题"：粘贴时行尾空格/空行被改掉就会字面不等。
            // 近似命中单独记一笔，报告里能直接说清"你贴的是 c07，但和标准 diff 不完全一致"，
            // 不给分数——近似不等于相等，凭相似度打分就是编数字。
            Case near = nearCase(diff);
            if (near != null) {
                rec.put("nearCase", near.name());
                rec.put("nearNote", "与标准 diff 近似但不等（行尾空白/空行差异），未按用例评分");
            }
        }
        rec.put("report", report);
        String fileName = MANUAL_PREFIX + ts.replaceAll("[:.]", "-") + ".json";
        try {
            AtomicJsonWriter.write(om, reportDir.resolve(fileName), rec);
        } catch (Exception writeFailed) {
            // 同 runAll：写盘失败不阻塞返回，但必须留痕
            log.warn("[eval] 手动评审存档写盘失败 {}: {}", fileName, writeFailed.toString());
        }
        rec.put("reportFile", fileName);
        return rec;
    }

    /** 归一化 diff 的短指纹：同一份 diff 换个编辑器粘贴也能对上，用于跨次比对。 */
    static String hash(String normalized) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(normalized.hashCode());
        }
    }

    /**
     * 最近的整轮评测存档（时间倒序）。趋势页加载它才能看到历史轮次——
     * 前端内置的 HISTORY 是写死的样例，不读文件的话今天跑出来的轮次永远不会进图。
     */
    public List<Map<String, Object>> recentEval(int limit) {
        java.io.File[] files = reportDir.toFile().listFiles(
                (dir, name) -> name.startsWith(EVAL_PREFIX) && name.endsWith(".json"));
        if (files == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (java.io.File f : files) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = om.readValue(f, Map.class);
                m.put("reportFile", f.getName());
                out.add(m);
            } catch (Exception badFile) {
                // 坏文件跳过，但不静默：打印文件名，便于定位被手改坏/半截的 JSON
                log.warn("[eval] 跳过损坏的评测报告 {}: {}", f.getName(), badFile.toString());
            }
        }
        out.sort((a, b) -> String.valueOf(b.get("timestamp")).compareTo(String.valueOf(a.get("timestamp"))));
        return limit > 0 && out.size() > limit ? out.subList(0, limit) : out;
    }

    /** diff 与某个评测用例一致时返回该用例；否则 null。换行/行尾空白差异不算不同。 */
    Case matchCase(String diff) {
        if (diff == null || diff.isBlank()) return null;
        String target = normalizeDiff(diff);
        for (Case c : loadCases()) {
            if (normalizeDiff(c.diff()).equals(target)) return c;
        }
        return null;
    }

    /**
     * 行数相同但内容不等时，返回最像的那个用例（仅用于诊断提示，不作为匹配结论）。
     * 手动粘贴最常见的失败不是"换了道题"，而是复制过程中行尾空格被吃掉、
     * 空行被压缩——这种"同一道题但字面不等"的情况必须能在报告里说清楚。
     */
    Case nearCase(String diff) {
        if (diff == null || diff.isBlank()) return null;
        int lines = countLines(normalizeDiff(diff));
        Case best = null;
        double bestSim = 0;
        for (Case c : loadCases()) {
            String norm = normalizeDiff(c.diff());
            if (Math.abs(countLines(norm) - lines) > 2) continue;
            double sim = similarity(norm.split("\n"), normalizeDiff(diff).split("\n"));
            if (sim > bestSim) { bestSim = sim; best = c; }
        }
        return bestSim >= 0.8 ? best : null;
    }

    private static int countLines(String s) {
        return s.isEmpty() ? 0 : s.split("\n", -1).length;
    }

    /** 逐行相同占比（按较短的一侧算），只服务 nearCase 的近似判断。 */
    private static double similarity(String[] a, String[] b) {
        int n = Math.min(a.length, b.length);
        if (n == 0) return 0;
        int same = 0;
        for (int i = 0; i < n; i++) if (a[i].equals(b[i])) same++;
        return (double) same / n;
    }

    /**
     * 归一化：换行统一 + 逐行去行尾空白 + 丢空行。
     * 复制粘贴会稳定地干这三件事（Windows 换行、编辑器保存时 trim trailing spaces、
     * Markdown/聊天窗口吃掉空行），而 diff 的语义完全不靠它们区分——
     * 行尾空格只出现在"空上下文行"（一个空格）上，空行本身也没信息量。
     * 注意不 trim 行首：行首的 +/−/空格 是 diff 的结构，不能动。
     */
    static String normalizeDiff(String d) {
        if (d == null) return "";
        String s = d.replace("\r\n", "\n").replace("\r", "\n").replace("\uFEFF", "");
        StringBuilder sb = new StringBuilder(s.length());
        boolean first = true;
        for (String line : s.split("\n", -1)) {
            String trimmed = stripTrailing(line);
            if (trimmed.isBlank()) continue;
            if (!first) sb.append('\n');
            sb.append(trimmed);
            first = false;
        }
        return sb.toString();
    }

    private static String stripTrailing(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    /**
     * 最近的手动评审存档（时间倒序）。只读工作目录下的 {@code review-report-*.json}，
     * 不缓存：文件是唯一事实来源，用户手动删文件就该从列表里消失。
     */
    public List<Map<String, Object>> recentManual(int limit) {
        java.io.File[] files = reportDir.toFile().listFiles(
                (dir, name) -> name.startsWith(MANUAL_PREFIX) && name.endsWith(".json"));
        if (files == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (java.io.File f : files) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = om.readValue(f, Map.class);
                m.put("reportFile", f.getName());
                out.add(m);
            } catch (Exception badFile) {
                // 半截文件/手改坏的 JSON：跳过，不让一条坏记录拖垮整个趋势页；但要留痕
                log.warn("[eval] 跳过损坏的手动评审存档 {}: {}", f.getName(), badFile.toString());
            }
        }
        out.sort((a, b) -> String.valueOf(b.get("timestamp")).compareTo(String.valueOf(a.get("timestamp"))));
        return limit > 0 && out.size() > limit ? out.subList(0, limit) : out;
    }
}
