package com.example.codereviewagent.service;

import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 行号定位器（OCR 的 Line Resolution 本地化）。
 * <p>
 * OCR 的分工原则：模型判断"哪个方法有问题"，行号由程序算——模型报行号经常偏移
 * （官方数据：复述代码 ≈30% 偏差），而 AST 的 getRange() 是语法确定的。
 * <p>
 * 定位用的"方法名"按可信度分三级取，前一级拿不到才降级到下一级：
 * <ol>
 *   <li>显式 {@code 方法:divide} 字段——模型按格式给的，最可信；</li>
 *   <li>第二个竖线段是裸标识符（实测格式漂移：模型省掉"方法:"标签，直接写类名/方法名）；</li>
 *   <li>正文里提到的方法名（"在 findByUser 方法中"这种自然表述）。</li>
 * </ol>
 * 三级都拿不到时，最后按<b>规则形态</b>兜底：R3 找唯一含除法的方法、R7 找唯一含 SQL 拼接的方法……
 * 只有"该文件里恰好只有一个方法符合这个形态"才定位（多个匹配一律不猜），并在报告里标注为
 * {@code （AST 按规则形态定位）}与显式方法名定位区分开——推断就是推断，不能伪装成事实。
 * <p>
 * 失败策略是"原样返回"：文件定位不到、方法不在（类级问题写了类名）、解析失败——都不重写，也不报错。
 * 定位是增强，不是门槛；门槛在 {@link CommentVerifier}。
 */
@Service
public class AstLineResolver {

    /** 意见里的文件定位：Foo.java 或 Foo.java:5（模型仍报行号时一并吃掉）。 */
    private static final Pattern FILE =
            Pattern.compile("([A-Za-z_$][\\w$]*\\.java)(?:[:：]\\s*\\d+)?");
    /**
     * 意见里显式的方法字段：{@code 方法:divide}，也认模型偶尔写的英文标签 {@code method:divide}。
     * 实测 7B 会在同一轮里混着写两种标签，只认中文会白白丢掉定位能力。
     */
    private static final Pattern METHOD =
            Pattern.compile("(?:方法|method)\\s*[:：]\\s*([A-Za-z_$][\\w$]*)", Pattern.CASE_INSENSITIVE);
    /** 竖线段里的「标识符:标识符」写法：实测 7B 会把 findBySku 写成 findBySku:findBySku。 */
    private static final Pattern METHOD_PAIR =
            Pattern.compile("([A-Za-z_$][\\w$]*)\\s*[:：]\\s*([A-Za-z_$][\\w$]*)");
    /** 竖线段里「方法名(」的调用写法。 */
    private static final Pattern METHOD_CALL_HEAD = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*\\(");
    /** 正文里提到的方法名：中文两种语序都认（"方法divide" / "divide方法"）。 */
    private static final Pattern METHOD_HINT = Pattern.compile(
            "方法\\s*[:：]?\\s*([A-Za-z_$][\\w$]*)|([A-Za-z_$][\\w$]*)\\s*方法");
    /** 裸标识符（不含空格、点、冒号），用于判断竖线段里那一格是不是方法名/类名。 */
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z_$][\\w$]*$");

    /**
     * 规则形态：每条规则在代码里必然留下的语法痕迹，用于"模型没给方法名"时反向定位。
     * 只收痕迹唯一性强的规则——R2/R8 这类"任何代码都可能沾边"的规则故意不配，
     * 配了只会把定位变成瞎猜。
     */
    private static final Map<String, Pattern> RULE_SHAPES = Map.of(
            "R3", Pattern.compile("[\\w)\\]]\\s*[/%]\\s*[\\w(]"),
            "R5", Pattern.compile("\\bcatch\\s*\\(|\\bfinally\\b"),
            "R6", Pattern.compile("createStatement|prepareStatement"
                    + "|new\\s+\\w*(Stream|Reader|Writer|Connection|Socket|Scanner)\\s*\\("),
            "R7", Pattern.compile("(?i)\\bselect\\b|\\binsert\\b|\\bdelete\\b"
                    + "|execute(Query|Update)?\\s*\\(|createStatement|password|secret"),
            "R9", Pattern.compile("Pattern\\.compile"));

    private static final Pattern EXPLICIT_SIGNATURE = Pattern.compile(
            "(?i)(?:方法|method)\\s*[:：]\\s*([A-Za-z_$][\\w$]*\\s*\\([^()|]*\\))\\s*(?:\\||$)");

    private final JavaStructureParser parser;

    public AstLineResolver(JavaStructureParser parser) {
        this.parser = parser;
    }

    /** 不带规则 ID 的重载：拿不到方法名时不做形态兜底。 */
    public String annotate(String comment, Path repoRoot) {
        return annotate(comment, repoRoot, null);
    }

    /**
     * 把意见里的文件定位重写为 AST 计算出的行号。
     *
     * @param ruleId 规则 ID，用于"没给方法名"时按规则形态兜底定位；可为 null
     * @return 重写后的意见（带定位标记）；任何环节无法定位时原样返回
     */
    public String annotate(String comment, Path repoRoot, String ruleId) {
        if (repoRoot == null || comment == null) return comment;

        Matcher mf = FILE.matcher(comment);
        if (!mf.find()) return comment;
        String fileName = mf.group(1);

        Optional<Path> file = parser.locate(fileName, repoRoot);
        if (file.isEmpty()) return comment;

        Optional<Located> located = locate(file.get(), comment, ruleId);
        if (located.isEmpty()) return comment;

        String marker = located.get().byShape() ? "（AST 按规则形态定位）" : "（AST 定位）";
        String replacement = fileName + ":" + located.get().range() + marker;
        return mf.replaceFirst(Matcher.quoteReplacement(replacement));
    }

    /** 定位结果：行号范围 + 是否来自规则形态推断（推断要如实标注，不能冒充模型指认）。 */
    private record Located(String range, boolean byShape) {
    }

    private Optional<Located> locate(Path file, String comment, String ruleId) {
        Matcher signature = EXPLICIT_SIGNATURE.matcher(comment);
        if (signature.find()) {
            return parser.findMethodRange(file, signature.group(1).replaceAll("\\s+", ""))
                    .map(range -> new Located(range, false));
        }
        for (String candidate : namedCandidates(comment)) {
            Optional<String> range = parser.findMethodRange(file, candidate);
            if (range.isPresent()) return Optional.of(new Located(range.get(), false));
        }
        return locateByRuleShape(file, ruleId);
    }

    private Optional<Located> locateByRuleShape(Path file, String ruleId) {
        if (ruleId == null) return Optional.empty();
        Pattern shape = RULE_SHAPES.get(ruleId);
        if (shape == null) return Optional.empty();
        return parser.findUniqueMethodByShape(file, shape)
                .map(name -> new Located(parser.findMethodRange(file, name).orElse(""), true))
                .filter(l -> !l.range().isEmpty());
    }

    /** 候选方法名，按可信度排序（方法字段 > 竖线段 > 正文提及），去重保序。 */
    static List<String> namedCandidates(String comment) {
        Set<String> names = new LinkedHashSet<>();

        Matcher m = METHOD.matcher(comment);
        if (m.find()) names.add(m.group(1));

        // 逐段扫竖线，把方法名统一归一出来。这里被实测的格式漂移逼着改过两次：
        //   ① 旧版 BAR_FIELD 正则会消耗结尾的 "|"，隔一段才捞一次，stateLabel 正好被跳过；
        //   ② 旧版只认「整段恰好是纯标识符」，模型把方法名写成 findBySku:findBySku 时一个
        //      候选都抽不到 → 校验门退化成「查整段 diff」（整段里别的方法让规则形态成立，
        //      错贴意见全放行），去重键也拿不到方法名（同缺陷报两遍）。18:46 那轮 c08
        //      因此混进 3 条错贴 + 3 条重影，精度 1.000 → 0.700。
        // 校验门 / 去重 / AST 定位三处都调本方法，归一只做这一次，不再各打补丁。
        for (String seg : comment.split("\\|", -1)) {
            String v = seg.trim();
            if (v.isEmpty() || v.contains(".java")) continue;   // 文件名 / 行号段不是方法指认
            if (IDENTIFIER.matcher(v).matches()) {
                names.add(v);
                continue;
            }
            Matcher pair = METHOD_PAIR.matcher(v);
            if (pair.matches()) {
                // 两侧相同才认（findBySku:findBySku）；"Status:ACTIVE" 这类枚举描述不算
                if (pair.group(1).equals(pair.group(2))) names.add(pair.group(1));
                continue;
            }
            Matcher call = METHOD_CALL_HEAD.matcher(v);
            if (call.lookingAt()) names.add(call.group(1));
        }

        Matcher hint = METHOD_HINT.matcher(comment);
        while (hint.find()) {
            String v = hint.group(1) != null ? hint.group(1) : hint.group(2);
            if (v != null && !v.isBlank()) names.add(v);
        }
        return new ArrayList<>(names);
    }
}
