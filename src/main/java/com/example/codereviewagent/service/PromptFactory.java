package com.example.codereviewagent.service;

/**
 * 提示词模板与指纹（从 {@link CodeReviewService} 外提，行为不变）。
 * <p>
 * 独立的理由：提示词是本项目最敏感的资产——改一个词就能让 7B 从报 6 条变 2 条。
 * 模板、补问约束与指纹算法放在一处，评审报告里的 {@code promptHash} 也由此统一计算；
 * 编排类只负责「取模板 + 填空」，不再混着几十行提示词字面量。
 */
final class PromptFactory {

    private PromptFactory() {
    }

    /**
     * 共享前缀（system 开头）：COMMON + 完整 diff。
     * Ollama 按【最长公共前缀】复用 KV cache。现在只剩一次调用，此结构保留了
     * 将来加第二个独立环节（比如换模型交叉核验）时直接命中缓存的能力。
     * <p>
     * 实测教训（保留记录）：任务说明里一旦出现"至少给出 1 条意见"，7B 会硬凑；
     * 一旦出现"未发现明显问题"并配上可验证的检查清单，短 diff 的输出才可信。
     */
    static final String COMMON =
            "你是一名资深 Java 工程师，服务于自动代码评审流水线。\n"
                    + "通用约束：只依据 diff 和随附的调用线索作答，对其中未出现的文件、方法、运算或场景不作评论；\n"
                    + "只输出要求的结果，不要解释过程、不要客套话、不要代码块围栏。\n";

    /**
     * 任务说明。设计依据 burden_experiment.py 的对照实验（同 diff、同温度 0.8）：
     * <ul>
     *   <li>A 组（9 条 check 清单 + 五段式 + "未发现明显问题"出口）：3 采样 2 次沉默；</li>
     *   <li>B 组（保留清单、只减格式）：3/3 沉默，且 2-4s 秒回——清单+出口组合是沉默吸引子；</li>
     *   <li>C 组（零约束）：3/3 找到问题，但 c04 输出 20 条复读垃圾——没有约束就没有精确率；</li>
     *   <li>D 组（一行 legend + 轻格式 + 无出口）：6/6 命中，c06 五雷一次全收。</li>
     * </ul>
     * 关键结论：模型报不报，取决于提示词里有没有"字面逃生门"；报得准不准，才需要规则约束。
     * 2026-11-14 起输出载体从竖线文本改为 JSON（Ollama format=json 解码期约束）：
     * 自由文本时代的格式漂移（findBySku:findBySku、漏「文件:」前缀、字段粘连、续行拼接）
     * 全部由载体层消灭，解析层只需渲染字段。行为约束（每个方法都查、不凑数、方法名要具体）
     * 与沉默出口的处理保持 D 组口径不变。JSON 治不了内容错误（错贴编号、幻觉），仍归校验链。
     */
    static String reviewTaskText(String legend) {
        return "请审查上面的 diff，找出其中真实存在的缺陷、安全和性能问题。\n"
                + "一次只报告一个有证据的触发条件。引用具体表达式，说明输入如何触发错误。不要仅凭调用推断接收者为 null。已有保护时不要重复建议。\n"
                + "规则ID对照：" + legend + "\n"
                // 这一句是给 c06 那类多方法 diff 用的：7B 找到一个就收工，5 个方法只报 3 个。
                + "diff 里每一个新增或修改的方法都要单独检查一遍，不要只看开头几个方法就停。\n"
                // 曾经的写法是"问题不在具体方法里时写类名"——7B 把它当成通用逃生门，
                // 一律写类名（类名永不被校验链拒），结果 AST 行号定位彻底失效。
                + "method 字段必须写问题所在的具体方法名，不要写类名——"
                + "程序要靠它算出真实行号；只有问题确实在方法之外（类级字段、import）时才写类名。\n"
                + "优先报告缺陷和安全问题（P0）；可维护性建议（R8）仅在命名或结构严重误导时才报，"
                + "不要给每个方法都提命名或注释建议。\n"
                + "只报变更后仍存在的问题。- 行是旧代码，+ 行是新代码；删除的旧实现只用来对照。\n"
                + "说明触发条件、实际错误和可修复原因。只报能指出具体位置的真实问题，不要虚构，不要凑数。\n"
                // JSON schema 放最后：7B 对最后一句最敏感。
                // 2026-11-14 晚的重要回归：JSON 迁移时曾在末尾补了一句"没有问题时输出
                // {"items":[]}"，正好把 D 组实验证明的"字面逃生门"请了回来——c08 主调用
                // 从 6 条掉到 2 条、6 次补问 5 次答"未发现明显问题"。schema 里本来就有
                // items 数组，空表的结构性出口不可能被拿掉，但**提示词不再替模型说出这句话**：
                // 报不报取决于有没有字面逃生门，报得准不准才归校验链管。
                + "输出 JSON：{\"items\":[{\"rule\":\"R7\",\"severity\":\"P0\",\"file\":\"文件名.java\","
                + "\"method\":\"方法名\",\"problem\":\"问题描述\",\"advice\":\"修改建议\"}]}。"
                + "每条意见一个对象，不要合并。\n";
    }

    /** 补问的范围约束（包级静态：同样要能被单测断言"没有逃生门"）。 */
    static String supplementHint(String method) {
        return "\n这次只评审 " + method + " 方法：其他方法一律不评论，"
                + "只输出 " + method + " 方法里的问题；method 字段必须写 \"" + method
                + "\"。\n";
    }

    /**
     * 核心提示词模板指纹（16 位 hex）：COMMON + 任务说明（含当前规则 legend）+ 补问范围模板。
     * <p>
     * 覆盖核心模板，动态补问上下文与实际 diff 属于运行时输入；改提示词或改 rules.yml 的规则/停用项
     * 指纹都会变。评测报告里的 {@code promptHash} 靠它回答「这个分数是哪版提示词跑出来的」——
     * 没有它，1.000 只能口头归因。
     */
    static String promptFingerprint(String legend) {
        return sha256Hex(COMMON + "\n" + reviewTaskText(legend) + "\n" + supplementHint("M")).substring(0, 16);
    }

    /** SHA-256 十六进制摘要；评测版本号与提示词指纹共用。 */
    static String sha256Hex(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
