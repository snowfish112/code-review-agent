package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型输出 → 意见条目（从 {@link CodeReviewService} 外提，行为不变）。
 * <p>
 * 独立的理由：解析层是「模型输出契约」的唯一落点——规则头正则、JSON 渲染规范、
 * 旧文本回退都在这；编排类不该同时背负这几百行容错细节。
 * 任何正则宽容度调整都必须与 {@link CommentVerifier} 同步，改这里后跑全量测试。
 */
final class ItemParser {

    private static final Logger log = LoggerFactory.getLogger(ItemParser.class);

    private ItemParser() {
    }

    private static final ObjectMapper OM = new ObjectMapper();

    /**
     * 意见头：[R2] 开头。规则 ID 在前 = 结论在前（BitsAI-CR 实测 77% 准确率的输出形态）。
     * 实测 7B 会把 ID 写成 [**R2**]（Markdown 加粗）甚至加反引号，所以允许 *、_、`、[] 装饰。
     * <p>
     * 包级可见是给单元测试用的：这个正则与 {@link CommentVerifier} 之间曾因宽容度不同步
     * 出现过静默失效（[**R99**] 拆得出、校验认不出 → 编造被放行），需要测试锁住"能拆出装饰形态"这条契约。
     */
    static final Pattern ITEM_HEAD = Pattern.compile(
            "^[*_`\\s]*\\[?[*_`\\s]*(?:规则\\s*(?:ID)?\\s*[:：]?\\s*)?(R\\d+)[*_`\\s]*\\]?");
    /**
     * 兜底头：丢了 R 的规则 ID（eval 实测形态很多：[3]、[规则ID 9]）。
     * 括号必须保留——裸 "1." 编号列表不能误吞成规则，否则普通列表会被当成评审意见。
     * 命中后整条规范化为 [Rn]，否则内容全对的意见会被静默丢弃。
     */
    static final Pattern BARE_DIGIT_HEAD =
            Pattern.compile("^\\[\\s*(?:规则\\s*(?:ID)?\\s*[:：]?\\s*)?(\\d+)\\s*\\]");
    /**
     * 兜底头：英文 Rule 标签（c05 实测 {@code [Rule9] ...} 整条正确意见没被拆出来，
     * buildReport 走"整体透传"，评分器在 √ 区找不到规则 ID，报对了却算成漏报）。
     * 与 BARE_DIGIT_HEAD 一样保留方括号要求，避免把普通英文句子误吞成意见。
     */
    static final Pattern RULE_WORD_HEAD =
            Pattern.compile("^\\[\\s*rule\\s*(?:id)?\\s*[:：\\-]?\\s*r?\\s*(\\d+)\\s*\\]",
                    Pattern.CASE_INSENSITIVE);

    /** 模型的"这里没问题"表述。补漏阶段每个方法都会问一次，这是最常见的回答，不能当意见渲染。 */
    static boolean isNoIssue(String line) {
        String t = line.replaceAll("[\\[\\]【】()（）]", "").replaceAll("\\s+", "");
        return t.contains("无问题") || t.contains("未发现问题") || t.contains("没有问题")
                || t.contains("未发现明显问题") || t.contains("noissue");
    }

    /**
     * 意见解析入口：优先按结构化 JSON 解析（format=json 时代的正规形态），
     * 解析不了再回退旧的逐行文本解析——模型侧约束是解码期的、近乎必然成立，
     * 回退只为异常路径（冷启动怪输出、历史评测夹具仍是文本）兜底，不让旧能力丢失。
     */
    static List<CodeReviewService.Item> parseItems(String body) {
        List<CodeReviewService.Item> json = parseJsonItems(body);
        if (json != null) return json;
        return parseLineItems(body);
    }

    /** 规则 ID 归一："R7"/"7"/"r7"/"规则R7" → "R7"；抽不出数字返回 ""（该条意见不带规则头）。 */
    static String normalizeRuleId(String raw) {
        if (raw == null) return "";
        Matcher m = Pattern.compile("(?i)R\\s*(\\d{1,2})").matcher(raw.trim());
        if (m.find()) return "R" + m.group(1);
        Matcher d = Pattern.compile("(\\d{1,2})").matcher(raw.trim());
        return d.find() ? "R" + d.group(1) : "";
    }

    /**
     * 结构化 JSON 意见解析：把 {"items":[{rule,severity,file,method,problem,advice}]}
     * 渲染成规范行文本（[R7][P0] 文件:X.java | 方法:m | 问题 | 建议）。
     * <p>
     * 为什么不把 Item 改成结构化 record：下游（校验门八层、LOC 定位、去重键、AST 解析）
     * 全部长在行文本上，那是几天来被 eval 和真实仓库反复锤过的稳定接口；JSON 只需要
     * 负责"模型不再产出漂移形态"，由我们渲染出永远规范的行——裁判层一行不动。
     * 返回 null 表示"这不是 JSON"（调用方回退文本解析）；items 为空的合法 JSON 返回空表。
     */
    static List<CodeReviewService.Item> parseJsonItems(String body) {
        if (body == null) return null;
        String s = body.trim();
        // 候选容器两路：先试对象（{"items":[...]} 正规载体），再试裸数组（[] / [ {...} ]）。
        // 必须"试到能用为止"而不是"第一个能 parse 的就算"：[{...}] 的 '{' 切片本身也是合法对象，
        // 只是没有 items 数组，若就此返回会把裸数组整条丢给文本解析（实测 computeFee 的 [] 就是这么丢的）。
        com.fasterxml.jackson.databind.JsonNode root = null;
        for (int[] span : new int[][]{{s.indexOf('{'), s.lastIndexOf('}')},
                {s.indexOf('['), s.lastIndexOf(']')}}) {
            if (span[0] < 0 || span[1] <= span[0]) continue;
            com.fasterxml.jackson.databind.JsonNode n;
            try {
                n = OM.readTree(s.substring(span[0], span[1] + 1));
            } catch (Exception notJson) {
                continue;
            }
            if (n == null) continue;
            if (n.path("items").isArray() || usableBareArray(n, s)) {
                root = n;
                break;
            }
        }
        if (root == null) return null;
        com.fasterxml.jackson.databind.JsonNode arr = root.isArray() ? root : root.path("items");
        if (!arr.isArray()) return null;
        List<CodeReviewService.Item> items = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode n : arr) {
            if (!n.isObject()) continue;
            String rule = normalizeRuleId(n.path("rule").asText(""));
            // severity 故意不渲染：本项目严重度一律由规则表推导（rules.severityOf），
            // buildReport 的 tagSeverity 会按同一张表插入 [Pn]——模型自评的两套口径不接受，
            // 否则先出 [P0][P0] 重影，再出"模型说 P2、表说 P0"的打架。
            String file = n.path("file").asText("").trim();
            // method 可能被模型写成 "find()" 或 "Class.find"——只留标识符部分
            String method = n.path("method").asText("").trim().replaceAll("\\(.*$", "")
                    .replaceAll(".*\\.", "").trim();
            String problem = n.path("problem").asText("").trim();
            String advice = n.path("advice").asText("").trim();
            if (problem.isEmpty() && advice.isEmpty()) continue;   // 空壳条目：丢弃
            StringBuilder sb = new StringBuilder();
            if (!rule.isEmpty()) sb.append('[').append(rule).append(']');
            if (!file.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append("文件:").append(file);
            }
            if (!method.isEmpty()) sb.append(" | 方法:").append(method);
            sb.append(" | ").append(problem.isEmpty() ? "(未描述问题)" : problem);
            if (!advice.isEmpty()) sb.append(" | ").append(advice);
            items.add(new CodeReviewService.Item(rule.isEmpty() ? null : rule, sb.toString().trim()));
        }
        return items;
    }

    /**
     * 裸数组是否可当意见载体：元素全是对象，或整体就是一个空数组。
     * 不能放宽到"只要是数组"——"[3] Calculator.java:divide | 除零" 这种文本头
     * 也能被 JSON 解析成合法数组 [3]，一放行就把文本回退路径整个截走了（旧的
     * 「缺 R 的规则 ID 规范化」用例当场变零条）。
     */
    private static boolean usableBareArray(com.fasterxml.jackson.databind.JsonNode n, String s) {
        if (!n.isArray()) return false;
        for (com.fasterxml.jackson.databind.JsonNode e : n) {
            if (!e.isObject()) return false;
        }
        if (n.size() > 0) return true;
        String core = s.replace("```json", "").replace("```", "").trim();
        return core.equals("[]");
    }

    /** 旧文本解析（format=json 之前的正规形态），现作回退路径保留。 */
    static List<CodeReviewService.Item> parseLineItems(String body) {
        List<CodeReviewService.Item> items = new ArrayList<>();
        StringBuilder cur = null;
        String curId = null;
        for (String raw : body.split("\\R")) {
            String line = raw;
            Matcher m = ITEM_HEAD.matcher(line);
            if (!m.find()) {
                Matcher d = BARE_DIGIT_HEAD.matcher(line);
                boolean found = d.find();
                if (!found) {
                    d = RULE_WORD_HEAD.matcher(line);
                    found = d.find();
                }
                if (found) {
                    line = "[R" + d.group(1) + "]" + line.substring(d.end());
                    m = ITEM_HEAD.matcher(line);
                    m.find();
                } else {
                    m = null;
                }
            }
            if (m != null) {
                if (cur != null) items.add(new CodeReviewService.Item(curId, cur.toString().trim()));
                curId = m.group(1);
                cur = new StringBuilder(line);
            } else if (cur != null && !raw.isBlank()) {
                // "无问题 / 未发现问题"是模型的否定回答，不是续行内容。
                // 实测 c06 补漏调用答"方法:canShip | 无问题"时，这行没有 [Rn] 头，被当成续行
                // 拼进了上一条 SQL 注入意见里，报告里出现 "...硬编码SQL语句 方法:canShip | 无问题"
                // 这种自相矛盾的句子。否定回答直接丢掉，也不该凭空生成一条意见。
                if (isNoIssue(raw)) continue;
                cur.append(' ').append(raw.trim());
            }
        }
        if (cur != null) items.add(new CodeReviewService.Item(curId, cur.toString().trim()));
        return items;
    }

    /** 模型输出了合法 JSON 且 items 为空 = 结构化的"未发现明显问题"。 */
    static boolean isEmptyJsonItems(String text) {
        List<CodeReviewService.Item> parsed = parseJsonItems(text);
        return parsed != null && parsed.isEmpty();
    }

    /** 去掉代码块围栏；若模型仍旧吐了 {"reviewComments":"..."} 外壳，兼容提取。 */
    static String cleanText(String raw) {
        String s = stripFence(raw);
        String t = s.trim();
        if (t.startsWith("{") && t.contains("\"reviewComments\"")) {
            try {
                String v = OM.readTree(t).path("reviewComments").asText(null);
                if (v != null && !v.isBlank()) return v.trim();
            } catch (Exception notEnvelope) {
                // 当作纯文本处理；debug 级留痕，不污染常规日志
                log.debug("[parse] reviewComments 外壳提取失败，按纯文本处理: {}", notEnvelope.toString());
            }
        }
        return s;
    }

    private static String stripFence(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("\\s*```$", "").trim();
        }
        return s;
    }
}
