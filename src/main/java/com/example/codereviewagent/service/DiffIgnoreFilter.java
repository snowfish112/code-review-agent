package com.example.codereviewagent.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * diff 忽略路径白名单（借鉴 open-code-review 的 ignore 思路）。
 * <p>
 * 为什么要有它：diff 是提交的影子，提交里本来就有非人工编辑内容——依赖锁文件
 * （{@code npm install} 自动更新后必须随依赖一起提交）、重新生成的代码（改 .proto 后
 * *Grpc.java 一起进 diff）、构建产物、压缩文件。审它们有两个代价：
 * <ul>
 *   <li>产出噪音意见甚至伪证（7B 看不懂哈希表，会硬凑）；</li>
 *   <li>挤占宝贵的 diff token 预算（NUM_CTX=4096，预算只有 2628），
 *       一个 lock 文件混进来，真正要审的业务代码可能被截掉。</li>
 * </ul>
 * <p>
 * 设计原则与校验链一脉相承——<b>它不做"值不值得审"的语义判断，也不知道</b>：
 * 默认所有文件都审，只有命中人工配置的、符合工程惯例的路径模式
 * （target/ 必然是编译产物、*.lock 必然是包管理器写的）才整块忽略。
 * 误伤的代价是显性的（报告里列出被忽略的文件，能一眼发现并改配置），
 * 而漏放的代价只是白花一点 token——宁可漏放，不可误杀。
 * <p>
 * 可见性：被忽略的文件绝不静默消失，{@link Result} 会带上完整清单，由
 * {@link CodeReviewService#buildReport} 写进报告。
 */
@Service
public class DiffIgnoreFilter {
    private static final Logger log = LoggerFactory.getLogger(DiffIgnoreFilter.class);

    /** 从文件区块头提取新路径：diff --git a/&lt;旧路径&gt; b/&lt;新路径&gt;，匹配时看 b/ 侧。 */
    private static final Pattern GIT_HEADER = Pattern.compile("^diff --git a/(.+?) b/(.+)$");

    private final List<Pattern> patterns;

    /**
     * 类里有多个构造器（另一个是给单元测试的包私有构造器）时，Spring 不会自动挑选，
     * 而是去找无参构造器并直接报 "No default constructor found"——必须用 @Autowired 显式指定。
     */
    @Autowired
    public DiffIgnoreFilter(RuleCatalog rules) {
        this(rules.ignorePaths());
    }

    /** 测试用：直接给定 glob 模式列表。 */
    DiffIgnoreFilter(List<String> globs) {
        this.patterns = globs.stream().map(DiffIgnoreFilter::toRegex).toList();
    }

    /**
     * glob → 正则。不用 {@code PathMatcher} 的原因是它的语义与直觉不符：
     * 双星后跟斜杠的模式会被它编译成"要求路径里必须出现至少一个斜杠"，
     * 结果仓库根目录的 package-lock.json 反而匹配不上双星加斜杠加 lock 文件名的模式。
     * 这里的翻译规则：双星后跟斜杠 = 零层或多层目录（根目录文件也命中）；
     * 双星 = 跨目录匹配任意内容；单星、问号不跨目录。
     */
    private static Pattern toRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        sb.append("(?:[^/]*/)*");   // **/ ：零层或多层目录
                    } else {
                        sb.append(".*");            // ** ：跨目录任意内容
                    }
                } else {
                    sb.append("[^/]*");             // * ：单层目录内的任意内容
                }
            } else if (c == '?') {
                sb.append("[^/]");
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.toString());
    }

    /** 过滤结果：保留的 diff 文本 + 被忽略的文件路径（顺序与 diff 一致）。 */
    record Result(String text, List<String> ignoredFiles) {
        /** 所有文件都被忽略：diff 变空，必须显性告知，不能当作"无变更"。 */
        boolean allIgnored() {
            return text.isBlank() && !ignoredFiles.isEmpty();
        }
    }

    /**
     * 按忽略规则过滤 diff：命中的文件区块整块丢弃。
     * 无 diff --git 头的裸 diff 无法识别路径 → 默认保留（宁可漏放）。
     */
    public Result filter(String diffText) {
        if (diffText == null || diffText.isBlank() || patterns.isEmpty()) {
            return new Result(diffText == null ? "" : diffText, List.of());
        }
        List<String> blocks = CodeReviewService.splitByFile(diffText);
        StringBuilder kept = new StringBuilder();
        List<String> ignored = new ArrayList<>();
        for (String block : blocks) {
            String path = extractPath(block);
            if (path != null && matches(path)) {
                ignored.add(path);
            } else {
                kept.append(block);
            }
        }
        if (!ignored.isEmpty()) {
            log.info("[ignore] 已忽略 " + ignored.size() + " 个文件: " + ignored);
        }
        return new Result(kept.toString(), List.copyOf(ignored));
    }

    private boolean matches(String path) {
        return patterns.stream().anyMatch(p -> p.matcher(path).matches());
    }

    /** 提取区块的新路径（b/ 侧）；无头或取不到返回 null（null = 保留）。 */
    static String extractPath(String block) {
        for (String line : block.split("\n")) {
            Matcher m = GIT_HEADER.matcher(line);
            if (m.matches()) return m.group(2);
        }
        return null;
    }
}
