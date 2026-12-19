package com.example.codereviewagent.service;

import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 逐条确定性校验（替代原「同模型自查」，即看板里的 W4-c）。
 * <p>
 * 原理：7B 编造意见时，编造的【名字】通常不真实。不需要智能，只要查"这个名字存在吗"。
 * 只做存在性校验，不做语义校验——"divide 缺除零检查"这种用真实名字说错话的高级编造，
 * 它拦不住（这是原理性边界，不是实现缺陷），所以输出分「已核实/未核实」两档，绝不静默丢弃。
 * <p>
 * 三层，成本从低到高：
 * ① 规则 ID 合法性（规则是否存在且未停用）；
 * ② 字符串包含做"廉价的否定"（名字不在 diff 里 → 立即否）；
 * ③ AST 核对（仅仓库模式）：名字在 diff 里但只是注释/字符串提及——grep 被骗，
 *    用 {@link JavaStructureParser#occursInCode} 确认它以代码身份出现在提到的文件里。
 *    AST 层只加严不放宽：文件定位不到或解析失败时保持 grep 结论，绝不因 AST 不可用而放行或误杀。
 * <p>
 * 规则 ID 由调用方传入，不在这里二次解析：拆条（CodeReviewService.parseItems）已经解析过一次，
 * 再解析一遍就是两个真相源，正则宽容度一旦不同步就会静默失效。实测过的真实 bug：
 * 模型输出 {@code [**R99**]}（Markdown 加粗）时，拆条正则认得出来，而这里旧的严格正则
 * {@code \[(R\d+)]} 认不出 → 规则校验被整个跳过 → 编造的 R99 被判 PASS 混进"已核实"区。
 * 现在只保留一个解析点，无论模型怎么加装饰，两边看到的是同一个 ID。
 */
@Service
public class CommentVerifier {

    public enum Verdict {PASS, REJECT, UNVERIFIED}

    public record Result(Verdict verdict, String reason) {
    }

    /** 意见里提到的 .java 文件名。 */
    private static final Pattern JAVA_FILE = Pattern.compile("([A-Za-z_$][\\w$]*\\.java)");
    /** 意见里显式的方法字段（OCR 分工：方法名由模型给，行号由 AST 算）；中文标签和英文标签都认。 */    private static final Pattern METHOD_FIELD =
            Pattern.compile("(?:方法|method)\\s*[:：]\\s*([A-Za-z_$][\\w$]*)", Pattern.CASE_INSENSITIVE);
    /** 意见里"方法名(" 形态的调用写法。 */
    private static final Pattern CALL = Pattern.compile("([a-zA-Z_$][\\w$]*)\\s*\\(");
    /** 竖线段里的裸标识符（纯 ASCII 标识符；含点、空格、中文的一律不是方法名）。 */
    private static final Pattern BARE_IDENT = Pattern.compile("[A-Za-z_$][\\w$]*");
    /** 意见里的大写开头标识符（候选类名），用于"裸类名指认文件"的格式漂移兜底。 */
    private static final Pattern CLASS_TOKEN = Pattern.compile("\\b([A-Z][A-Za-z0-9_$]{2,})\\b");

    /** diff 中每个文件区块的类名基名（去路径、去 .java），供裸类名兜底比对。 */
    static Set<String> diffBaseNames(String diffText) {
        Set<String> names = new java.util.HashSet<>();
        for (String line : diffText.split("\n", -1)) {
            if (!line.startsWith("diff --git ")) continue;
            String path = line.substring("diff --git ".length());
            String[] halves = path.split(" b/");
            String f = halves.length > 1 ? halves[1] : path;
            int slash = f.lastIndexOf('/');
            f = slash >= 0 ? f.substring(slash + 1) : f;
            if (f.endsWith(".java")) names.add(f.substring(0, f.length() - 5));
        }
        return names;
    }

    /** 去掉路径与 .java 后缀，用于「意见里写的文件」和「方法实际所属文件」的比对。 */
    private static String simpleName(String file) {
        int slash = Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\'));
        String f = slash >= 0 ? file.substring(slash + 1) : file;
        return f.endsWith(".java") ? f.substring(0, f.length() - 5) : f;
    }

    /**
     * diff 的"代码行事实源"：剔除注释行后保留。
     * <p>
     * 为什么需要：diff 里的 {@code -} 删除行是真实历史（意见引用被删除的代码是合法的，
     * 实测场景：模型指出"删掉了除零检查"，建议代码里会出现被删行的 IllegalArgumentException——
     * 磁盘工作区已经是删除后的状态，AST 查不到，只看工作区会误杀）；
     * 而 {@code +// TODO: xxx} 这种注释行是 grep 被骗的来源，必须剔除。
     */

    static String codeLinesOf(String diffText) {
        StringBuilder sb = new StringBuilder();
        for (String line : diffText.split("\n", -1)) {
            String s = line.replaceFirst("^[+\\- ]", "").trim();
            if (s.isEmpty() || s.startsWith("//") || s.startsWith("/*") || s.startsWith("*")) {
                continue;
            }
            sb.append(s).append('\n');
        }
        return sb.toString();
    }

    /**
     * 仅"代码正文"（剔除 diff 元数据行），供规则适用性判断使用。
     * 与 {@link #codeLinesOf} 的区别：元数据行里带着文件路径（{@code a/src/main/X.java}），
     * 路径里的斜杠会让"代码中存在除法"这类判断误成立——实测就是这么把"无除法代码报除零"放过去的。
     */
    static String codeBodyOf(String diffText) {
        StringBuilder sb = new StringBuilder();
        for (String line : diffText.split("\n", -1)) {
            if (isMetaLine(line)) continue;
            // 删除行（- 开头）是「旧状态」：旧实现里的守卫（如基线的 if (b == 0)）不得让
            // 现行无守卫的除法骗过 R3 守卫检查——签名只看现行代码（+ 行与上下文行）。
            if (line.startsWith("-")) continue;
            sb.append(line).append('\n');
        }
        return codeLinesOf(sb.toString());
    }

    private static boolean isMetaLine(String line) {
        return line.startsWith("diff ") || line.startsWith("index ") || line.startsWith("--- ")
                || line.startsWith("+++ ") || line.startsWith("@@")
                || line.startsWith("new file mode") || line.startsWith("deleted file mode")
                || line.startsWith("similarity index") || line.startsWith("rename ");
    }

    static boolean containsWord(String text, String word) {
        return Pattern.compile("\\b" + Pattern.quote(word) + "\\b").matcher(text).find();
    }

    /** 这些词后面跟括号是语法不是业务方法，不参与校验。 */
    private static final Set<String> KEYWORDS = Set.of(
            "if", "for", "while", "switch", "catch", "return", "new", "else", "try", "do",
            "synchronized", "throw", "assert", "case", "super", "this", "println", "printf");


    /** 一行里的算术运算符组合：{@code [/%*]} 之后再出现任一运算符，或 {@code +/-} 之后出现 {@code /%}。 */
    private static final Pattern MULTI_OP = Pattern.compile("[/%*].*[/%*+\\-]|[+\\-].*[/%]");
    /**
     * 条件/循环里的赋值误用：{@code if (x = y)} 把 == 写成 =。
     * 只看 if/while 的括号内容（不含嵌套括号），且 {@code =} 后不能是 {@code =<>}
     * （那是比较/不等/大小比较，不是赋值）。for 的初始化/更新赋值不算，避免误伤。
     */
    private static final Pattern COND_ASSIGN =
            Pattern.compile("\\b(?:if|while)\\s*\\([^()]*\\b\\w+\\s*=(?![=<>])[^()]*\\)");
    /** 裸索引访问：{@code list.get(0)} / {@code s.charAt(0)} / {@code remove(0)}。 */
    private static final Pattern INDEX_ACCESS = Pattern.compile(
            "\\.\\s*(?:get|getFirst|getLast|remove|charAt|elementAt)\\s*\\(\\s*\\d");
    /** 守卫形态：有任意一种，说明作者已经处理过空/越界。 */
    private static final Pattern GUARD = Pattern.compile(
            "isEmpty\\s*\\(\\)|size\\s*\\(\\)\\s*[<>=!]|!=\\s*null|==\\s*null|requireNonNull"
                    + "|\\.length\\s*[<>=!]");
    private static final Pattern CATCH = Pattern.compile("\\b(catch|finally)\\b");   // 保留：诊断/注释说明用
    /**
     * 并发/事务形态。注意它同时包含「引入并发的入口」和「作者已经加的防护」
     * （synchronized / volatile / Atomic* / 各种锁）——所以命中只说明这个方法碰了并发，
     * 不能说明它没有防护。R4 签名要再套一层 {@link #wholeMethodSynchronized} 排除整体同步。
     */
    private static final Pattern CONCURRENCY = Pattern.compile(
            "\\b(?:Thread|Runnable|ExecutorService|Executor|CompletableFuture|parallelStream"
                    + "|synchronized|volatile|Atomic\\w+|ReentrantLock|CountDownLatch|Semaphore"
                    + "|ForkJoinPool)\\b|@(?:Async|Transactional)");

    /** 方法声明行里的 synchronized 修饰符；synchronized (lock) 块不算（负向前瞻排除）。 */
    private static final Pattern SYNC_METHOD_DECL = Pattern.compile("\\bsynchronized\\b(?!\\s*\\()");

    /**
     * 方法整体已被 synchronized 保护吗？只认「方法声明行带 synchronized 修饰符」这一种
     * 可以完全形式化判定的形态——方法体内所有语句天然都在同一把锁下，不存在逃逸的
     * check-then-act，此时再报「共享状态无同步」就是假阳性。
     * <p>
     * 为什么不能把 synchronized 一律当防护：c08 的 R4 真雷恰恰是
     * {@code if (available > n) { synchronized (lock) { available -= n; } }} —— 判断在锁外，
     * 锁只护住了写入，仍是 check-then-act 非原子。块级 synchronized 必须继续放行 R4。
     * 更细的「显式 Lock 是否包住整个方法」需要跨语句的控制流推断，超出确定性门的能力，
     * 按「宁可漏拦、不可误杀」的原则不判。
     * <p>
     * 只看首行：MethodBodies 的切片从方法声明行开始收集；整段 diff 正文回退时首行通常是
     * package / class 声明（不含参数表），不会被误判成同步方法。
     */
    static boolean wholeMethodSynchronized(String methodBody) {
        if (methodBody == null || methodBody.isBlank()) return false;
        String first = methodBody.lines().findFirst().orElse("");
        if (!first.contains("(") || first.indexOf('{') < 0) return false;
        return SYNC_METHOD_DECL.matcher(first).find();
    }
    private static final Pattern RESOURCE_CREATE = Pattern.compile(
            "new\\s+(?:File(?:Input|Output)Stream|Buffered(?:Input|Output)Stream|FileReader|FileWriter"
                    + "|InputStreamReader|OutputStreamWriter|RandomAccessFile|Socket|ServerSocket|Scanner)\\s*\\("
                    + "|DriverManager\\s*\\.\\s*getConnection\\s*\\("
                    + "|\\.(?:createStatement|prepareStatement|prepareCall)\\s*\\(");
    private static final Pattern CLOSED = Pattern.compile("\\.\\s*close\\s*\\(|try\\s*\\(");
    /** SQL 字符串参与拼接（{@code "SELECT ... " + user}）或走 String.format 的 %s。 */
    private static final Pattern SQL_CONCAT = Pattern.compile(
            "(?i)\"[^\"]*\\b(?:select|insert|update|delete)\\b[^\"]*\"\\s*\\+"
                    + "|\\b(?:select|insert|update|delete)\\b[^\"]{0,120}%s");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(?:password|passwd|secret|token|api_?key)\\b\\s*=\\s*\"");
    /** 魔法值：{@code == 3} / {@code != 2} / {@code > 99} / {@code * 1000}；{@code == 0}、{@code == 1} 哨兵值不算。 */
    private static final Pattern MAGIC = Pattern.compile(
            "[=!<>]=\\s*[2-9]\\d*|[<>]\\s*\\d{2,}|\\*\\s*\\d{2,}");
    private static final Pattern CONST_DECL = Pattern.compile("\\bstatic\\s+final\\b|\\bfinal\\s+static\\b");
    private static final Pattern LOOP_HEAD = Pattern.compile(
            "\\b(?:for|while|do)\\s*\\(|\\.forEach\\s*\\(|\\.stream\\s*\\(\\)");
    private static final Pattern LOOP_BODY_OP = Pattern.compile(
            "Pattern\\s*\\.\\s*(?:compile|matches)\\s*\\(|new\\s+Scanner\\s*\\("
                    + "|Files\\s*\\.\\s*(?:readAllLines|readAllBytes|newInputStream|lines)\\s*\\(");

    private record Signature(String what, java.util.function.Predicate<String> test) {
        boolean applicable(String body) {
            return test.test(body);
        }
    }

    /**
     * 规则签名：一条规则成立所需的代码形态（必要条件），作用在【该意见指认的方法体】上。
     * <p>
     * 为什么必须是方法体、而不是整段 diff：实体校验只验"名字在不在"，验不了"这条规则
     * 该不该出现在这个方法上"。实测 c06 一次评审 8 条里 5 条误报，全是「规则对、方法错」——
     * SQL 注入安到 {@code printTop}（一句 println）、{@code canShip}（{@code return status == 3}）上。
     * 旧门开在文件级：只要 diff 里任意位置有 SQL，R7 就一路放行，方法名随便填都能过。
     * 门下沉到方法级后，这类张冠李戴在报告里降到 0。
     * <p>
     * 尺度把握：只断言"必要条件"，不断言"这意见对不对"。宁可漏拦（放过去让用户看），
     * 不可误杀（正确意见被标 × 会让人不再信任整个报告）。所以每条判据都取最保守形态：
     * 例如 R8 只认 {@code == 3} 这类小整数比较，{@code == 0}／{@code get(0)} 一律不算魔法值；
     * R6 认明确要 close 的流/Socket/JDBC Statement——createStatement/prepareStatement 的产物
     * 按 JDBC 语义必须由调用方 close，未关即泄漏（2026-11-13 起纳入）。
     */
    private static final Map<String, Signature> SIGNATURES = Map.ofEntries(
            // 两类运算符语义错误：① if/while 条件里把 == 写成 =（赋值误用）；
            // ② 同一行多个算术运算符（优先级/截断，如 a / 1000 * 1000）。
            // 两者都基于「去注释」代码：否则形如 `// 裸魔法值` 的注释会被 MULTI_OP 当成
            // 两个运算符组合、被 R3 当成除法，进而误判一个纯魔法值方法「也有 R1/R3 形态」——
            // 既让 R8 确定性直报被 onlySignatureApplies 压制，又让编造的 R1 误报通过校验门。
            Map.entry("R1", new Signature("条件里误用赋值(=当==)或同行多算术运算符(优先级/截断)",
                    b -> {
                        String c = stripComments(b);
                        return COND_ASSIGN.matcher(c).find()
                                || c.lines().anyMatch(l -> MULTI_OP.matcher(l).find());
                    })),
            // 除数没有判零守卫的除法/取模：修复后的代码（除前已判零）不再误报
            Map.entry("R3", new Signature("除数为变量且其前方无判零守卫的除法/取模",
                    b -> unguardedDivision(stripComments(b)))),
            // 有裸索引访问、且没有任何空/长度守卫
            Map.entry("R2", new Signature("缺少空/长度保护的索引访问", b -> {
                String code = stripStrings(b);
                return INDEX_ACCESS.matcher(code).find() && !GUARD.matcher(code).find();
            })),
            // 并发/事务：必须真有多线程或事务 API 形态。实测 c06 补漏调用在 canShip
            // （只有 return status == 3）上编出"无同步，建议 synchronized"，当时 R4 恰好是
            // 唯一没设签名的规则，成了漏网之鱼——规则表 9 条，签名表必须 9 条全覆盖。
            // 只认方法体里看得见的并发 API；"操作了类里某个 static 可变字段"这类需要跨方法
            // 推断的形态一律不判（宁可漏拦，不能误杀）。
            // 2026-11-14 真实仓库实弹补的排除：CONCURRENCY 里含 synchronized 本身，
            // 于是「已经 synchronized 的方法」反而成立，规则定向补问把它逼成一条
            // 「共享状态无同步」的假阳性（orderhub 的 reserveSafely）。方法级 synchronized
            // 是整体同步，形态上不可能有逃逸的 check-then-act，直接排除；块级同步不排除。
            Map.entry("R4", new Signature("多线程/事务 API 形态且方法整体未被 synchronized 保护",
                    b -> CONCURRENCY.matcher(b).find() && !wholeMethodSynchronized(b))),
            // R5 规则的实体就是「空 catch 吞异常」（与确定性直报同一把尺子 hasEmptyCatch）。
            // 2026-11-13 实测：旧签名只验「有 catch」，模型对 catch 里已有日志的 process
            // 换个措辞（"请捕获异常并进行适当的处理"，不出现"空catch"字样）就绕过了
            // ASSERTS_EMPTY_CATCH 专检——签名收严到规则的真实形态，幻觉无处可站。
            Map.entry("R5", new Signature("空 catch 吞异常（catch 块为空）",
                    CommentVerifier::hasEmptyCatch)),
            // 明确要 close 的资源（流/Socket/Scanner/JDBC Statement）没关；
            // JDBC 语义上 createStatement/prepareStatement 的产物必须由调用方 close，泄漏同样算 R6
            Map.entry("R6", new Signature("需要 close 的资源创建且未关闭",
                    b -> RESOURCE_CREATE.matcher(b).find() && !CLOSED.matcher(b).find())),
            // SQL/密钥的字符串拼接：SQL 关键字必须出现在字符串里、且该字符串参与拼接或格式化
            Map.entry("R7", new Signature("SQL/密钥的字符串拼接",
                    b -> SQL_CONCAT.matcher(b).find() || SECRET.matcher(b).find())),
            // 魔法值：小整数直接参与比较/运算，且方法内没有常量声明
            Map.entry("R8", new Signature("数字字面量直接参与比较（魔法值）",
                    b -> MAGIC.matcher(stripStrings(b)).find() && !CONST_DECL.matcher(b).find())),
            // 循环体内的正则编译/IO
            Map.entry("R9", new Signature("循环体内的正则编译或 IO",
                    b -> insideLoop(b, LOOP_BODY_OP))));

    /** 空 catch 块：{@code catch (...) { 只有空白/注释 }} —— 完全形式化的「吞异常」形态。 */
    private static final Pattern EMPTY_CATCH_BLOCK = Pattern.compile(
            "(?s)\\bcatch\\s*\\([^)]*\\)\\s*\\{([^{}]*)\\}");

    /**
     * 意见正文里断言「空 catch / 吞异常 / 不做任何处理」这类可完全形式化的形态。
     * 命中即触发 hasEmptyCatch 确定性复核：R5 的宽松签名（有 catch 即成立）挡不住
     * 「catch 里明明记了日志，却被模型报成空 catch」的幻觉——实测 cra-test-repo 修复后的
     * BatchProcessor.process（catch 内 LOG.warning）就是这样混进 √ 区的。
     */
    private static final Pattern ASSERTS_EMPTY_CATCH = Pattern.compile(
            "(?i)空\\s*catch|吞(?:掉)?异常|不做任何处理|未做任何处理|没有做任何处理"
                    + "|静默(?:忽略|吞)|empty\\s+catch|swallow");

    /**
     * 方法体里是否存在空 catch。与 R5 的宽松签名（有 catch/finally 即成立）不同，这里只认
     * 「块内一句语句都没有」——能完全形式化，才配由程序直接产出意见。有 log / rethrow /
     * return 的 catch 一律不算，那需要语义判断，交给模型发现、由门复核。
     */
    static boolean hasEmptyCatch(String methodBody) {
        Matcher m = EMPTY_CATCH_BLOCK.matcher(methodBody);
        while (m.find()) {
            String inner = m.group(1)
                    .replaceAll("(?s)//[^\\r\\n]*|/\\*.*?\\*/", "")
                    .trim();
            if (inner.isEmpty()) return true;
        }
        return false;
    }

    /**
     * 包级可见，专供评测用例的回归测试：断言每个「埋的雷」都能通过自己那条规则的签名门。
     * 没有这层保护，压力用例的雷可能被引擎自己拒掉，召回低就分不清是模型不行还是题出错了。
     * 没为该规则设签名时返回 true（宽松门，与 verify 的行为一致）。
     */
    static boolean signatureApplies(String ruleId, String methodBody) {
        Signature sig = SIGNATURES.get(ruleId);
        return sig == null || sig.applicable(methodBody);
    }

    /** 有形态签名的规则 ID 集合（供「规则定向补问」枚举：只有能被形态核对的规则才值得点名追问）。 */
    static java.util.Set<String> signatureRuleIds() {
        return SIGNATURES.keySet();
    }

    /**
     * 包级可见，供「补问名单筛选」使用：这个方法体里是否至少有一条（已启用的）规则形态成立。
     * 没有痕迹的方法不值得再问模型一次——实测 c07 的补问有 2/4 花在干净方法上，
     * 模型被逼着交卷就硬编一条，既浪费调用又制造待拦截的噪音。
     * 注意这只是「有没有必要问」，不是「有没有问题」：签名是必要条件，不是判断结论。
     */
    static boolean anySignatureApplies(String methodBody, java.util.function.Predicate<String> enabled) {
        for (Map.Entry<String, Signature> e : SIGNATURES.entrySet()) {
            if (enabled.test(e.getKey()) && e.getValue().applicable(methodBody)) return true;
        }
        return false;
    }

    /**
     * 补问可疑度权重：同样叫「有形态」，离真缺陷的距离差很多。
     * <p>
     * 3 分＝一眼可判的实质缺陷形态（裸索引无守卫、SQL 拼接、要 close 的流没关、
     * 循环内编译正则）；2 分＝还得再看一眼（多运算符、除法、并发 API、catch）；
     * 1 分＝R8 纯魔法值：它是 P2，而且已经由程序确定性直报接管，不该再占模型调用。
     * <b>只用于排「先问谁」，不参与任何通过/拒绝判定</b>——门的标准一个字都没动。
     */
    private static final Map<String, Integer> SIGNAL_WEIGHT = Map.of(
            "R2", 3, "R6", 3, "R7", 3, "R9", 3,
            "R1", 2, "R3", 2, "R4", 2, "R5", 2,
            "R8", 1);

    /**
     * 可疑度分数：命中签名的权重和为主键，命中条数为次级键（多形态叠加更该先问）。
     * 只改补问顺序，不改候选集合、不改上限、不改校验门；同分靠稳定排序保持原顺序，
     * 不引入任何随机性。
     */
    static int suspicionScore(String methodBody, java.util.function.Predicate<String> enabled) {
        int weight = 0;
        int hits = 0;
        for (Map.Entry<String, Signature> e : SIGNATURES.entrySet()) {
            if (!enabled.test(e.getKey()) || !e.getValue().applicable(methodBody)) continue;
            weight += SIGNAL_WEIGHT.getOrDefault(e.getKey(), 1);
            hits++;
        }
        return weight * 10 + hits;
    }

    /** 单条规则的形态权重（规则定向补问按它排先后：3 分强形态先问）。 */
    static int ruleWeight(String ruleId) {
        return SIGNAL_WEIGHT.getOrDefault(ruleId, 1);
    }

    /**
     * 除 ruleId 外，没有任何其他（已启用的）规则形态成立。
     * <p>
     * 专供「确定性规则直报」划边界：R8 是 P2 可维护性规则，只该在「这个方法里唯一看得见的
     * 形态就是魔法值」时由程序直接报出。方法体若同时有 SQL 拼接、除法、循环内正则编译等
     * 更实质的痕迹，那个方法归对应规则管，P2 不抢戏——否则真实 PR 上会满屏低优先级噪音。
     */
    static boolean onlySignatureApplies(String ruleId, String methodBody,
                                        java.util.function.Predicate<String> enabled) {
        for (Map.Entry<String, Signature> e : SIGNATURES.entrySet()) {
            if (e.getKey().equals(ruleId) || !enabled.test(e.getKey())) continue;
            if (e.getValue().applicable(methodBody)) return false;
        }
        return true;
    }

    /**
     * 去掉字符串字面量的内容（保留空引号）：判断"代码里有没有除法/索引访问"时，
     * 字符串里的路径斜杠和 SQL 里的数字都不该参与——这正是早期"无除法代码报除零"的成因。
     */
    static String stripStrings(String code) {
        return code.replaceAll("\"(?:\\\\.|[^\"\\\\])*\"", "\"\"");
    }

    /**
     * 去「字符串 → 块注释 → 行注释」后的纯代码：签名判定只在真实代码形态上做，
     * 注释与字符串里的 {@code //}、{@code /} 绝不能当成运算符（否则纯魔法值方法会被误判
     * 含 R1 多运算符 / R3 除法形态，既压制 R8 直报，又放行编造的 R1 误报）。
     * 先去字符串，避免 {@code "http://..."} 里的 {@code //} 被当成行注释删掉。
     */
    static String stripComments(String code) {
        String s = stripStrings(code);
        s = s.replaceAll("/\\*[\\s\\S]*?\\*/", " ");   // /* ... */ 块注释
        s = s.replaceAll("//[^\\n]*", "");              // // 行注释
        return s;
    }

    /** 除法/取模运算符后跟的标识符除数（字面量除数不可能是 0，不需要守卫，匹配不到）。 */
    private static final Pattern DIVISOR = Pattern.compile("[/%]\\s*([A-Za-z_$][\\w$]*)");

    /**
     * 意见里「点名变量 + 断言其为空风险」的形态：{@code user 可能为 null}、
     * {@code user 未判空}、{@code user 为 null 时} 等。R2 专检的触发条件——
     * 模型把变量名都写出来了，才值得（也才有证据）去方法体里核对那个变量。
     */
    private static final Pattern NAMED_NULL_RISK = Pattern.compile(
            "(?<![\\w$])([A-Za-z_$][\\w$]*)\\s*(?:可能(?:会)?为\\s*(?:null|空)|(?:未|没有|没)\\s*判空"
                    + "|(?:是否)?为\\s*null(?![\\w$])|可为\\s*null(?![\\w$])|为空\\s*[时;；,，])"
                    + "|(?:判空|空指针|空值检查|空值校验)\\s*[:：]?\\s*\\b([A-Za-z_$][\\w$]*)");

    /**
     * 意见断言空指针风险的泛化措辞：只查【断言段】（claim，不含建议段）。
     * 2026-11-13 实测模型对同一个 findName 雷换过三种说法：「空指针异常 | 判空」、
     * 「空值 | 判空后返回默认值」——断言段最短只有「空值」两个字，关键词必须覆盖
     * 空值/为 null 这一层。c06 编造意见的「空值」在建议段（断言段是「越界访问」），
     * 查 claim 天然把它挡在外面。
     */
    private static final Pattern ASSERTS_NPE = Pattern.compile(
            "空指针|空引用|空对象|NullPointerException|\\bNPE\\b|判空|空值|为\\s*null|空值风险");

    /** 方法声明的参数表：body 里第一对括号的内容（切片 body 以声明行开头）。 */
    private static final Pattern PARAM_LIST = Pattern.compile("\\(([^(){}]*)\\)");

    /**
     * 方法体内存在「参数在某次访问前没有可确认的空值守卫」：R2 二级放宽通道的形态条件。
     * 只对【指认到的单个方法体】使用（切片 body 以声明行开头，PARAM_LIST 抓的是它的参数表），
     * 不用于整段 diff 正文——多方法正文抓第一对括号会张冠李戴。
     */
    static boolean unguardedParamDeref(String body) {
        Matcher m = PARAM_LIST.matcher(body);
        if (!m.find()) return false;
        for (String p : m.group(1).split(",")) {
            String[] t = p.trim().split("\\s+");
            if (t.length == 0) continue;
            String name = t[t.length - 1].replace("[]", "").replace("...", "");
            if (!name.matches("[A-Za-z_$][\\w$]*")) continue;
            if (unguardedDerefOf(body, name)) return true;
        }
        return false;
    }

    /**
     * 意见点名的变量在方法体里被解引用（{@code x.} / {@code x[}），
     * 且在访问前没有【针对该变量】且仍有效的简单空值守卫。
     * 只作放宽通道：命中说明「这条 R2 意见在方法体里有真实形态」，
     * 不命中不用于拒绝（拒绝仍由原签名门负责，宁漏拦不误杀）。
     */
    static boolean unguardedDerefOf(String body, String var) {
        String quoted = Pattern.quote(var);
        String code = stripStrings(stripComments(body));
        Matcher dereference = Pattern.compile("(?<![\\w$.])" + quoted + "\\s*(?:\\.|\\[)").matcher(code);
        String isNull = "(?:" + quoted + "\\s*==\\s*null|null\\s*==\\s*" + quoted + ")";
        String nonNull = "(?:" + quoted + "\\s*!=\\s*null|null\\s*!=\\s*" + quoted + ")";
        while (dereference.find()) {
            String prefix = afterLastWrite(code.substring(0, dereference.start()), quoted);
            boolean checked = guardedUse(prefix, isNull, nonNull)
                    || hasScopeGuard(prefix, "\\b(?:Objects\\.)?requireNonNull\\s*\\(\\s*"
                    + quoted + "\\s*\\)\\s*;");
            if (!checked) return true;
        }
        return false;
    }

    private static final Pattern LOCAL_CALL_DEREFERENCE = Pattern.compile(
            "(?<![\\w$.])(?:this\\s*\\.\\s*)?([A-Za-z_$][\\w$]*)\\s*\\(\\s*\\)\\s*(?:\\.|\\[)");
    private static final Pattern EXPLICIT_NULL_RETURN = Pattern.compile("\\breturn\\s+null\\s*;");

    private static boolean hasNullableCallee(String caller, Map<String, MethodBodies.Slice> slices) {
        MethodBodies.Slice source = slices.get(caller);
        if (source == null || source.file().isBlank()) return false;
        Matcher calls = LOCAL_CALL_DEREFERENCE.matcher(stripStrings(stripComments(source.body())));
        while (calls.find()) {
            MethodBodies.Slice callee = slices.get(calls.group(1));
            if (callee == null || !source.file().equals(callee.file())) continue;
            String code = stripStrings(stripComments(callee.body()));
            int declarationEnd = code.indexOf('{');
            if (declarationEnd < 0) continue;
            // An explicit contract is usable across methods. A literal return only supplies
            // evidence for simple methods, excluding nested callbacks and anonymous classes.
            String declaration = code.substring(0, declarationEnd);
            if (!Pattern.compile("\\b" + Pattern.quote(calls.group(1)) + "\\s*\\(\\s*\\)")
                    .matcher(declaration).find()) continue;
            String body = code.substring(declarationEnd + 1);
            if (Pattern.compile("@(?:[\\w.]+\\.)?Nullable\\b").matcher(declaration).find()
                    || !body.contains("->") && !body.contains("{") && EXPLICIT_NULL_RETURN.matcher(body).find()) {
                return true;
            }
        }
        return false;
    }

    // 对缺失的声明、被删重载和已有解引用，不能仅凭同名符号认定引入了 NPE。
    private static String unsupportedBoundary(String diff, String method, MethodBodies.Slice slice, String assertion) {
        String visible = stripStrings(stripComments(slice == null ? codeBodyOf(diff) : slice.body()));
        if (assertion.matches(".*(?:未初始化|没有初始化|未赋值|未声明).*")) {
            Matcher initialized = Pattern.compile("\\b(?:final\\s+)?[\\w$]+\\s+([\\w$]+)\\s*=(?!=)[^;]+;").matcher(visible);
            while (initialized.find()) {
                if (containsWord(assertion, initialized.group(1))) return "所指变量已有带初值的声明";
            }
        }
        if (assertion.matches(".*(?:拆箱|重载|越界|移除|删除).*")
                || !(ASSERTS_NPE.matcher(assertion).find() || assertion.contains("null"))) return null;

        String removed = diff.lines().filter(l -> l.startsWith("-") && !l.startsWith("---"))
                .map(l -> l.substring(1)).collect(java.util.stream.Collectors.joining("\n"));
        String added = diff.lines().filter(l -> l.startsWith("+") && !l.startsWith("+++"))
                .map(l -> l.substring(1)).collect(java.util.stream.Collectors.joining("\n"));
        if (slice == null) {
            var declaration = Pattern.compile("\\b" + Pattern.quote(method) + "\\s*\\(\\s*([\\w$]+)\\s+[\\w$]+\\s*\\)");
            var old = declaration.matcher(removed);
            while (old.find()) {
                if (containsWord(assertion, old.group(1)) && !visible.contains(old.group()))
                    return "所指参数类型的重载已移除，应核实实际调用方和剩余签名";
            }
            if (!removed.contains("null") && !removed.contains("requireNonNull")
                    && !added.matches("(?s).*(?:\\bnull\\b|\\[|\\.\\s*\\w+\\s*\\().*"))
                return "不完整片段缺少与该空值断言相符的变更证据";
        }

        // 在原有数组访问外补上界判断，没有引入新的数组非空前提。
        Matcher bounds = Pattern.compile("\\b([\\w$]+)\\s*<\\s*([\\w$]+)\\.length\\b").matcher(added);
        while (bounds.find()) {
            String index = bounds.group(1), array = bounds.group(2);
            if (containsWord(assertion, array) && !removed.contains("null")
                    && diff.lines().anyMatch(l -> l.startsWith(" ") && l.contains(array + "[" + index + "]"))
                    && added.lines().filter(l -> containsWord(l, array)).count() == 1)
                return "新增上界守卫，原访问已依赖该数组，未见新增空值来源";
        }
        return null;
    }

    /** 不把方法旧有的运算当成新引入的缺陷。缺少逐行信息时回到原签名校验。 */
    static boolean changedArithmetic(MethodBodies.Slice slice, String rule) {
        if (slice.additions() == null || !("R1".equals(rule) || "R3".equals(rule) || "R8".equals(rule)))
            return true;
        String added = stripStrings(stripComments(slice.additions()));
        String removed = stripStrings(stripComments(slice.deletions()));
        if (added.isBlank() && removed.isBlank()) return true;
        if ("R8".equals(rule)) return MAGIC.matcher(added).find();
        if ("R1".equals(rule)) {
            if (COND_ASSIGN.matcher(added).find() || added.lines().anyMatch(l -> MULTI_OP.matcher(l).find()))
                return true;
            // 操作数赋值或前置守卫发生改变时，保留涉及这些操作数的运算。
            for (String line : stripStrings(stripComments(slice.body())).lines().toList()) {
                if (!MULTI_OP.matcher(line).find()) continue;
                Matcher identifiers = Pattern.compile("\\b[A-Za-z_$][\\w$]*\\b").matcher(line);
                while (identifiers.find()) {
                    String name = Pattern.quote(identifiers.group());
                    if (Pattern.compile("\\b" + name + "\\s*=(?!=)").matcher(added).find()
                            || Pattern.compile("\\bif\\s*\\([^)]*\\b" + name + "\\b").matcher(removed).find()
                            && Pattern.compile("\\bthrow\\b").matcher(removed).find()) return true;
                }
            }
            return false;
        }
        Matcher divisors = DIVISOR.matcher(stripStrings(stripComments(slice.body())));
        while (divisors.find()) {
            String name = divisors.group(1);
            String variable = "\\b" + Pattern.quote(name) + "\\b";
            if (Pattern.compile(variable + "\\s*(?:[+*/%\\-]?=(?!=)|\\+\\+|--)").matcher(added).find())
                return true;
            if (Pattern.compile(variable).matcher(removed).find()
                    && Pattern.compile("==|!=|<=|>=|\\b(?:throw|return)\\b").matcher(removed).find()
                    && !DIVISOR.matcher(removed).find()) return true;
            // 改取模结果的比较条件并不改变除数。
            Pattern operation = Pattern.compile("[/%]\\s*" + variable);
            if (operation.matcher(added).results().count() > operation.matcher(removed).results().count())
                return true;
        }
        return false;
    }

    private static boolean hasZeroGuard(String code, String name, int before) {
        String quoted = Pattern.quote(name);
        String prefix = afterLastWrite(code.substring(0, before), quoted);
        String literal = "(?<![\\w.])0[lL]?(?![\\w.])";
        String zero = "(?:" + literal + "\\s*(?:==|<=|>=)\\s*" + quoted
                + "|" + quoted + "\\s*(?:==|<=|>=)\\s*" + literal + ")";
        String nonZero = "(?:" + literal + "\\s*(?:!=|<|>)\\s*" + quoted
                + "|" + quoted + "\\s*(?:!=|<|>)\\s*" + literal + ")";
        return guardedUse(prefix, zero, nonZero);
    }

    private static String afterLastWrite(String prefix, String quoted) {
        Matcher writes = Pattern.compile("(?<![\\w$.])" + quoted
                + "\\s*(?:[+*/%&|^\\-]?=(?!=)|\\+\\+|--)|(?:\\+\\+|--)\\s*"
                + quoted + "(?![\\w$])").matcher(prefix);
        int end = 0;
        while (writes.find()) {
            // In x = x.call(), the RHS reads the previous value before the assignment takes effect.
            if (writes.group().endsWith("=") && prefix.substring(writes.end()).isBlank()) continue;
            end = writes.end();
        }
        return prefix.substring(end);
    }

    private static boolean guardedUse(String prefix, String absent, String present) {
        return hasScopeGuard(prefix, "\\bif\\s*\\(\\s*" + absent
                + "\\s*\\)\\s*(?:\\{\\s*(?:return|throw)\\b[^;]*;\\s*\\}|(?:return|throw)\\b[^;]*;)")
                || Pattern.compile("\\bif\\s*\\(\\s*" + present
                + "\\s*\\)\\s*(?:\\{[^{}]*|[^;{}]*)$").matcher(prefix).find();
    }

    private static boolean hasScopeGuard(String prefix, String guard) {
        Matcher checks = Pattern.compile(guard).matcher(prefix);
        while (checks.find()) {
            // Ignore a guard in a completed branch and unbraced nested control statements.
            String before = prefix.substring(0, checks.start()).stripTrailing();
            if (before.endsWith(")") || before.endsWith("else")) continue;
            int depth = 0;
            boolean exited = false;
            for (int i = checks.end(); i < prefix.length(); i++) {
                char ch = prefix.charAt(i);
                if (ch == '{') depth++;
                if (ch == '}' && --depth < 0) {
                    exited = true;
                    break;
                }
            }
            if (!exited) return true;
        }
        return false;
    }

    /**
     * 存在「除数为变量、且该变量在除法之前没有任何判零守卫」的除法/取模 → R3 形态成立。
     * 修复后的代码（除前已判 {@code count == 0}）全部除法都有守卫 → 不成立，不再误报。
     */
    static boolean unguardedDivision(String code) {
        return divisionShape(code) == DivisionShape.CANDIDATE;
    }

    private enum DivisionShape { ABSENT, UNRESOLVED_SYMBOL, CANDIDATE }

    private static DivisionShape divisionShape(String code) {
        code = stripStrings(code);
        java.util.regex.Matcher m = DIVISOR.matcher(code);
        DivisionShape shape = DivisionShape.ABSENT;
        while (m.find()) {
            String name = m.group(1);
            String prefix = code.substring(0, m.start());
            String quoted = Pattern.quote(name);
            var literal = Pattern.compile("\\bfinal\\s+(?:byte|short|int|long|var)\\s+" + quoted
                    + "\\s*=\\s*[+-]?([0-9][0-9_]*)(?:[lL])?\\s*;").matcher(prefix);
            if (literal.find() && literal.group(1).matches("[0-9_]*[1-9][0-9_]*")
                    && !Pattern.compile("\\b" + quoted + "\\s*=(?!=)").matcher(prefix.substring(literal.end())).find()) {
                continue;
            }
            if (hasZeroGuard(code, name, m.start())) continue;
            // A constant-like name alone gives no evidence of the divisor value or declaration.
            boolean declared = Pattern.compile("\\b(?:byte|short|int|long|float|double|var)\\s+"
                    + quoted + "\\b").matcher(prefix).find();
            if (name.matches("[A-Z][A-Z0-9_]*") && !declared) {
                shape = DivisionShape.UNRESOLVED_SYMBOL;
            } else {
                return DivisionShape.CANDIDATE;
            }
        }
        return shape;
    }

    /** 循环头之后是否出现过 {@code op}（即该操作确实在循环体内）。 */
    private static boolean insideLoop(String body, Pattern op) {
        boolean inLoop = false;
        for (String line : body.split("\\R")) {
            if (LOOP_HEAD.matcher(line).find()) inLoop = true;
            if (inLoop && op.matcher(line).find()) return true;
        }
        return false;
    }

    private final RuleCatalog rules;
    private final JavaStructureParser ast;

    public CommentVerifier(RuleCatalog rules, JavaStructureParser ast) {
        this.rules = rules;
        this.ast = ast;
    }

    /**
     * 校验一条意见（diff 模式：没有仓库路径，只有 ①② 层，AST 层自动跳过）。
     */
    public Result verify(String ruleId, String comment, String diffText) {
        return verify(ruleId, comment, diffText, null);
    }

    /**
     * 校验一条意见。
     *
     * @param ruleId 由拆条阶段解析出的规则 ID（如 "R3"），可能为 null（模型没标）
     * @param comment 意见原文
     * @param diffText 当前（可能已裁剪的）diff
     * @param repoRoot 仓库根路径；null 表示纯 diff 模式（没有源文件可查，跳过 AST 层）
     * @return PASS=引用都能核实；REJECT=有引用找不到或规则非法，疑似编造；
     *         UNVERIFIED=没提任何具体实体，程序无从核验（宁可放行，不误杀定性意见）。
     */
    public Result verify(String ruleId, String comment, String diffText, Path repoRoot) {
        // 规则校验是一道"否决门"：非法 ID 直接判死，但它本身不构成"已核实"——
        // 否则只要模型标了 ID（几乎总会标），纯定性意见也会被算作已核实。
        if (ruleId != null && !ruleId.isBlank() && !rules.isEnabled(ruleId)) {
            return new Result(Verdict.REJECT, "规则 " + ruleId + " 不存在或已停用");
        }

        // 实体校验决定"到底验到了什么"：一个实体都没提到，就只能算未核实。
        boolean entityChecked = false;

        // diff 的代码行事实源（剔除注释行，保留 +/- 删除行）：
        // grep 与 AST 回退都基于它，注释提及不再能骗过校验，被删除代码的合法引用不被误杀。
        String codeDiff = codeLinesOf(diffText);

        // 建议（应当改成什么）里豁免实体校验：建议天然要引用 diff 里不存在的新代码
        // （新异常类型、新 API），拿它当证据必然误杀。实测案例：模型正确报出
        // [R3] Calculator.java | 方法:divide | 除零，却因建议里写了
        // "throw new ArithmeticException(...)" 而被整条拒绝——断言是对的，建议是新的。
        // 豁免条件：意见至少有 3 个字段分隔符（即存在独立的建议字段）才豁免最后一段，
        // 防止模型把断言塞进最后一段时绕过校验。
        int lastSep = comment.lastIndexOf('|');
        int firstSep = comment.indexOf('|');
        boolean hasAdviceField = lastSep > 0 && firstSep != lastSep;
        String claim = hasAdviceField ? comment.substring(0, lastSep) : comment;

        // 第 ② 层：grep。对文件名是"廉价的否定"，对标识符先记下来留给 AST 层复核。
        List<String> mentionedFiles = new ArrayList<>();
        List<String> passedIds = new ArrayList<>();

        Matcher         m = JAVA_FILE.matcher(claim);
        while (m.find()) {
            entityChecked = true;
            if (!codeDiff.contains(m.group(1))) {
                return new Result(Verdict.REJECT, "文件 " + m.group(1) + " 不在 diff 中");
            }
            mentionedFiles.add(m.group(1));
        }

        // 格式漂移兜底：模型偶发不写"文件:"前缀（eval 实测形态："R9性能 | LogScanner | 重复编译正则"）。
        // 意见里的大写标识符若与 diff 中某文件的类名基名相同，视为已指认文件——否则内容全对的
        // 正确意见会被打成 UNVERIFIED，用户看着 △ 不敢用，评测也把命中记成漏报。
        if (mentionedFiles.isEmpty()) {
            Set<String> baseNames = diffBaseNames(diffText);
            if (!baseNames.isEmpty()) {
                for (Matcher cm = CLASS_TOKEN.matcher(comment); cm.find(); ) {
                    if (baseNames.contains(cm.group(1))) {
                        entityChecked = true;
                        mentionedFiles.add(cm.group(1) + ".java");
                        break;
                    }
                }
            }
        }

        // 显式"方法:X"字段：模型对方法名做出了明确断言，就必须真实声明在文件里。
        // 这比 occursInCode 更强——occursInCode 查"以代码形式出现"，这里查"方法声明本身"。
        String methodName = null;
        Matcher mf = METHOD_FIELD.matcher(comment);
        if (mf.find()) {
            entityChecked = true;
            methodName = mf.group(1);
            if (repoRoot != null && !mentionedFiles.isEmpty()) {
                Optional<Path> f = mentionedFiles.stream()
                        .map(name -> ast.locate(name, repoRoot))
                        .flatMap(Optional::stream)
                        .findFirst();
                if (f.isPresent()) {
                    Optional<Boolean> inCode = ast.occursInCode(f.get(), methodName);
                    // 名字在该文件中连代码形式都不存在 → 编造；
                    // 是类名/字段名（在代码里但不是方法声明）→ 放行，行号定位交给 AstLineResolver
                    if (inCode.isPresent() && !inCode.get()) {
                        return new Result(Verdict.REJECT,
                                "方法 " + methodName + " 未在 " + mentionedFiles.get(0) + " 中以代码形式存在");
                    }
                }
            } else if (repoRoot == null && !containsWord(codeDiff, methodName)) {
                return new Result(Verdict.REJECT, "方法 " + methodName + " 未在 diff 代码中出现");
            }
        }

        // 第 ② 层补充：「文件 × 方法」归属校验。名字都真实存在，不代表配对成立——
        // 实测 c07 把 matchesTag（实际属于 OrderReportService.java）写成
        // "OrderExportDao.java | 方法:matchesTag"，两个名字都在 diff 里，实体校验一路放行，
        // 结果一条位置完全错的意见混进 √ 区。方法所属文件是确定性信息，能判死就别放过。
        // 保守触发：只写了一个文件、且该方法在切片表里找得到时才判；其余情况放行，避免误杀。
        if (methodName != null && !mentionedFiles.isEmpty()) {
            Set<String> claimed = new java.util.HashSet<>();
            for (String f : mentionedFiles) claimed.add(simpleName(f));
            if (claimed.size() == 1) {
                MethodBodies.Slice owner = slicesOf(diffText, repoRoot).get(methodName);
                String actual = owner == null || owner.file().isBlank() ? "" : simpleName(owner.file());
                if (!actual.isEmpty() && !claimed.contains(actual)) {
                    return new Result(Verdict.REJECT, "方法 " + methodName + " 属于 "
                            + actual + ".java，不是 " + claimed.iterator().next() + ".java");
                }
            }
        }

        // A file header, package path or a neighboring file is not a method declaration.
        String localDiff = diffText;
        if (repoRoot == null && methodName != null && ("R2".equals(ruleId) || "R8".equals(ruleId)
                || "R6".equals(ruleId) || "R3".equals(ruleId))
                && mentionedFiles.stream().distinct().count() == 1) {
            String file = mentionedFiles.get(0);
            var parts = java.util.Arrays.stream(diffText.split("(?m)(?=^diff --git )"))
                    .filter(part -> part.lines().findFirst().orElse("").endsWith("/" + file)).toList();
            if (parts.size() == 1) {
                localDiff = parts.get(0);
                String active = stripComments(codeBodyOf(localDiff));
                String assertion = claim.substring(claim.lastIndexOf('|') + 1);
                if (!containsWord(active, methodName) && !methodName.equals(simpleName(file))
                        && !assertion.matches(".*(?:删除|移除|拆箱|重载).*")) {
                    return new Result(Verdict.REJECT, "当前文件的代码正文未出现所指方法 " + methodName);
                }
                Matcher qualified = Pattern.compile("([\\w$]+)\\s*\\.\\s*([\\w$]+)\\s*\\(").matcher(assertion);
                while (qualified.find()) {
                    Pattern call = Pattern.compile("(?<![\\w$])" + Pattern.quote(qualified.group(1))
                            + "\\s*\\.\\s*" + Pattern.quote(qualified.group(2)) + "\\s*\\(");
                    if (!call.matcher(active).find() && call.matcher(codeBodyOf(diffText)).find()) {
                        return new Result(Verdict.REJECT, "该调用只在其他文件出现，无法支持当前文件的断言");
                    }
                }
            }
        }

        m = CALL.matcher(claim);
        while (m.find()) {
            String name = m.group(1);
            if (KEYWORDS.contains(name) || name.length() < 3) continue;
            entityChecked = true;
            if (!containsWord(codeDiff, name)) {
                return new Result(Verdict.REJECT, "标识符 " + name + " 未在 diff 代码中出现");
            }
            passedIds.add(name);
        }

        // 第 ③ 层：AST。仅仓库模式且 grep 全过后才做——它只拦"grep 被注释/字符串骗"的情况。
        // 标识符若不在磁盘文件代码中，仍可在 diff 的删除行里（引用被删代码是合法意见），再放它一马。
        if (repoRoot != null && !mentionedFiles.isEmpty() && !passedIds.isEmpty()) {
            List<Path> mentionedPaths = mentionedFiles.stream()
                    .map(f -> ast.locate(f, repoRoot))
                    .flatMap(Optional::stream)
                    .toList();
            for (String id : passedIds) {
                // 只对能解析的文件做判断；全都不能解析 → 回退 grep 结论
                List<Path> parseable = mentionedPaths.stream()
                        .filter(p -> ast.occursInCode(p, id).isPresent())
                        .toList();
                if (parseable.isEmpty()) continue;
                boolean inCode = parseable.stream()
                        .anyMatch(p -> ast.occursInCode(p, id).orElse(false));
                if (!inCode && !containsWord(codeDiff, id)) {
                    return new Result(Verdict.REJECT, "标识符 " + id
                            + " 在 " + mentionedFiles + " 中仅出现于注释或字符串，未以代码形式存在");
                }
            }
        }

        // 第 ④ 层：规则签名。实体都存在，但这条规则与【它指认的那个方法体】里的代码形态不匹配——
        // 例如 OrderService.canShip 里只有 "return status == 3"，却被报成"硬编码 SQL 注入"。
        // 门必须落在方法级：整段 diff 里有 SQL 不代表这个方法里有（c06 的 5 条误报全部源于此）。
        // 放在最后：前面几层能给出更具体的拒绝理由时优先用它们。
        //
        // 作用域四档，取"能被证明的最小范围"，证明不了就往回退：
        // ① 写了「方法:x」且切片成功 → 只查该方法体（最严，c06 那类张冠李戴在这里被拦）；
        // ② 写了方法名但切片不到（写的是类名、"类级问题"）→ 不做签名门：
        //    类级意见本来就不该由某个方法体的形态来判，宁可漏拦也不误杀；
        // ③ 没写「方法:」标签，但竖线段里点了一个 diff 中真实存在的方法名 → 查这些方法体，
        //    任一满足签名即放行（比 ① 宽松，避免误杀）；
        // ④ 连方法名都没有 → 查整段代码正文（旧的宽松行为，保证"无除法报除零"仍被拦）。
        //
        // 第 ③ 档是 2026-11-12 端到端实测补的：c08 一条 R1 贴到 stateLabel（只有 code == 7）上，
        // 因为漏写「方法:」前缀，methodName 为 null，门退化成「查整段 diff」——整段里 computeFee
        // 的 base * rate + extra 让 R1 签名成立，这条错意见混进 √ 区，精度从 1.000 掉到 0.952。
        // 格式漂移不该改变门的严格程度：模型少写两个字，不等于获得豁免权。
        Signature sig = ruleId == null ? null : SIGNATURES.get(ruleId);
        // 一个实体都没提到的纯定性意见（"可能有并发问题"）走 UNVERIFIED 档：
        // 程序没有指认范围，就没有资格用代码形态去否定它——那会变成超出证据范围的判断。
        if (sig != null && entityChecked) {
            Map<String, MethodBodies.Slice> slices = slicesOf(diffText, repoRoot);
            boolean applies;
            String where;
            // 签名作用域内能拿到的方法体；R5 空 catch 断言复核也用同一份范围，口径不分裂。
            List<String> scopedBodies = new ArrayList<>();
            if (methodName != null) {
                MethodBodies.Slice slice = slices.get(methodName);
                if (slice != null) scopedBodies.add(slice.body());
                if (repoRoot == null && "R2".equals(ruleId)) {
                    String assertion = claim.substring(claim.lastIndexOf('|') + 1).replace("`", "");
                    String reason = unsupportedBoundary(localDiff, methodName, slice, assertion);
                    if (reason != null) return new Result(Verdict.REJECT, reason);
                }
                if (slice == null && "R2".equals(ruleId) && !mentionedFiles.isEmpty()) {
                    var prefix = MethodBodies.visiblePrefix(diffText, methodName)
                            .filter(candidate -> mentionedFiles.stream()
                                    .anyMatch(file -> candidate.file().equals(file) || candidate.file().endsWith("/" + file)));
                    if (prefix.isPresent()) {
                        String visibleCode = stripStrings(stripComments(prefix.get().body()));
                        Matcher named = NAMED_NULL_RISK.matcher(claim.replace("`", "").replace(" 为 ", "为 "));
                        if (named.find()) {
                            String variable = named.group(1) == null ? named.group(2) : named.group(1);
                            if (Pattern.compile("(?<![\\w$.])" + Pattern.quote(variable) + "\\s*(?:\\.|\\[)")
                                    .matcher(visibleCode).find() && !unguardedDerefOf(visibleCode, variable)) {
                                return new Result(Verdict.REJECT, "可见的 " + variable + " 解引用之前已有空值守卫");
                            }
                        }
                        return new Result(Verdict.UNVERIFIED, "Diff 仅包含该方法的前半段，无法核实后续分支的空值或边界约束");
                    }
                }
                if (slice == null && "R2".equals(ruleId)) {
                    if (mf.end() < comment.length() && comment.charAt(mf.end()) == ':'
                            && comment.substring(mf.end()).matches(":\\d+.*")) {
                        return new Result(Verdict.REJECT, "方法字段包含文件行号，无法定位声明");
                    }
                    String visible = stripComments(codeBodyOf(localDiff));
                    String assertion = claim.substring(claim.lastIndexOf('|') + 1).replace("`", "");
                    // 返回 null 不是对任意局部变量可空的证明；删除的重载也不能充当现行调用。
                    if (repoRoot == null && (ASSERTS_NPE.matcher(assertion).find() || assertion.contains("null"))
                            && !assertion.matches(".*(?:删除|移除|重载|拆箱).*")) {
                        if (methodName.equals(simpleName(mentionedFiles.isEmpty() ? "" : mentionedFiles.get(0)))
                                && !Pattern.compile("\\b" + Pattern.quote(methodName) + "\\s*\\(").matcher(visible).find())
                            return new Result(Verdict.REJECT, "缺少构造器代码，文件名不能作为空指针风险的定位依据");
                        var removedCall = Pattern.compile("\\b([\\w$]+)\\s*\\(").matcher(assertion);
                        while (removedCall.find()) {
                            String call = "\\b" + Pattern.quote(removedCall.group(1)) + "\\s*\\(";
                            if (!Pattern.compile(call).matcher(visible).find()
                                    && Pattern.compile("(?m)^-(?!-).*" + call).matcher(localDiff).find())
                                return new Result(Verdict.REJECT, "断言依赖的调用仅出现在已删除的代码中");
                        }
                        if (!sig.applicable(visible) && !visible.contains("== null") && !visible.contains("!= null")
                                && !Pattern.compile("(?m)^-(?!-).*\\bnull\\b").matcher(localDiff).find()
                                && !Pattern.compile("\\b[\\w$]+\\s*=\\s*null\\b").matcher(visible).find())
                            return new Result(Verdict.REJECT, "缺少方法声明和与该解引用相关的空值来源");
                    }
                    var guards = Pattern.compile("\\bif\\s*\\(\\s*([\\w$]+)\\s*!=\\s*null\\s*\\)\\s*\\{\\s*"
                            + "(?:\\1\\s*=\\s*)?\\1\\s*\\.").matcher(visible);
                    while (guards.find()) {
                        String receiver = guards.group(1);
                        if (assertion.contains(receiver) && (ASSERTS_NPE.matcher(assertion).find() || assertion.contains("null"))
                                && !unguardedDerefOf(visible, receiver)) {
                            return new Result(Verdict.REJECT, "当前代码已在 " + receiver + " 非空分支内调用");
                        }
                    }
                    if (ASSERTS_NPE.matcher(assertion).find() && !localDiff.contains("null")
                            && !localDiff.contains("requireNonNull")) {
                        return new Result(Verdict.REJECT, "无法定位方法，且变更没有可空来源或被删除的空值保护");
                    }
                    if (repoRoot == null && !sig.applicable(visible) && !ASSERTS_NPE.matcher(assertion).find()
                            && !assertion.contains("null") && !assertion.contains("拆箱")
                            && !assertion.contains("越界") && !assertion.contains("空集合")
                            && !assertion.contains("空数组")) {
                        return new Result(Verdict.REJECT, "无法定位方法，且未说明具体空值或边界错误");
                    }
                }
                boolean requireVisibleShape = "R6".equals(ruleId) || "R3".equals(ruleId) || "R1".equals(ruleId) || "R7".equals(ruleId) || "R8".equals(ruleId);
                applies = slice == null
                        ? !requireVisibleShape || sig.applicable(codeBodyOf(localDiff))
                        : sig.applicable(slice.body());
                where = slice == null ? "可见变更中" : "方法 " + methodName + " 内";
            } else {
                // 竖线段必须逐段扫：AstLineResolver 的 BAR_FIELD 正则会消耗结尾的竖线，
                // 导致隔一段才捞一次——实测 R1 | 文件 | stateLabel | 问题 | 建议 里
                // stateLabel 正好落在被跳过的段上。再并上正文「方法xxx」形态的候选。
                List<String> raw = new ArrayList<>(AstLineResolver.namedCandidates(comment));
                for (String seg : comment.split("\\|", -1)) {
                    String v = seg.trim();
                    if (BARE_IDENT.matcher(v).matches()) raw.add(v);
                }
                // 只认「切片表里真有这个方法」的候选：类名、规则名、编造名一律不算，
                // 否则会把纯定性意见也拖进方法级门里误杀。
                List<String> named = raw.stream().filter(slices::containsKey).distinct().toList();
                if (named.isEmpty()) {
                    applies = sig.applicable(codeBodyOf(diffText));
                    where = "本段代码中";
                } else {
                    applies = named.stream().anyMatch(name -> sig.applicable(slices.get(name).body()));
                    where = "所指方法（" + String.join("、", named) + "）内";
                    named.forEach(name -> scopedBodies.add(slices.get(name).body()));
                }
            }
            if (applies && methodName != null && slices.containsKey(methodName)
                    && !changedArithmetic(slices.get(methodName), ruleId))
                return new Result(Verdict.REJECT, "未找到与所报运算或常量相关的变更证据");
            if ("R1".equals(ruleId) && applies && claim.contains("截断")
                    && !scopedBodies.isEmpty() && scopedBodies.stream().map(CommentVerifier::stripComments)
                    .noneMatch(b -> b.contains("/") || b.contains("*") || b.matches("(?s).*\\((?:byte|short|int|long)\\).*")))
                return new Result(Verdict.REJECT, "缺少支持截断断言的除法或窄化转换");
            if ("R3".equals(ruleId) && !applies) {
                List<String> candidates = scopedBodies.isEmpty() ? List.of(codeBodyOf(diffText)) : scopedBodies;
                if (candidates.stream().map(CommentVerifier::stripComments)
                        .anyMatch(body -> divisionShape(body) == DivisionShape.UNRESOLVED_SYMBOL)) {
                    return new Result(Verdict.UNVERIFIED, "除数声明未出现在当前代码上下文，无法核实其值");
                }
            }
            // R2 放宽通道：意见【点名了具体变量】并断言其为空风险（"user 可能为 null"）时，
            // 核对该变量在指认方法体里确有「解引用且无针对它的判空」→ 视为形态成立。
            // 背景：签名只认裸索引访问，参数空引用解引用（findName 的 user.getName()）这类
            // 真 R2 形态会被误拒成"没有对应形态"——cra-test-repo 实测真阳性被误杀。
            // 只在模型写出变量名时触发；泛化断言（"未做空值检查"不点名）仍走原签名门，
            // c06 那类编造意见不会被这条通道放过去。
            if (!applies && "R2".equals(ruleId)) {
                Matcher nv = NAMED_NULL_RISK.matcher(claim);
                boolean namedAttempt = false;
                if (nv.find()) {
                    String var = nv.group(1) != null ? nv.group(1) : nv.group(2);
                    if (var != null) {
                        namedAttempt = true;
                        List<String> bodies = new ArrayList<>(scopedBodies);
                        if (bodies.isEmpty()) bodies.add(codeBodyOf(diffText));
                        if (bodies.stream().anyMatch(b -> unguardedDerefOf(b, var))) {
                            applies = true;
                        }
                    }
                }
                // 二级放宽：泛化 NPE 断言（断言段含 空指针/空值/判空/为 null 等，未点名变量）。
                // 实测模型对 findName 真雷连续三轮措辞漂移：「user 可能为 null」→「空指针异常 | 判空」
                // →「空值 | 判空后返回默认值」，断言段最短只剩「空值」。条件收紧到：意见指认了
                // 具体方法（scopedBodies 可得，每个 body 是单方法切片，PARAM_LIST 抓到的确实是
                // 它的参数表），且该体内存在「参数被解引用且整体无空值守卫」。
                // 点名了变量就只按点名核对（namedAttempt），点名落空不得蹭泛化通道。
                if (!applies && !namedAttempt && !scopedBodies.isEmpty()
                        && ASSERTS_NPE.matcher(claim).find()
                        && scopedBodies.stream().anyMatch(CommentVerifier::unguardedParamDeref)) {
                    applies = true;
                }
            }
            if (!applies && "R2".equals(ruleId) && methodName != null) {
                MethodBodies.Slice slice = slices.get(methodName);
                if (slice != null) {
                    boolean boundsClaim = claim.contains("越界") || claim.contains("IndexOutOfBounds");
                    boolean nullClaim = ASSERTS_NPE.matcher(claim).find() || claim.contains("null");
                    applies = (boundsClaim && BoundaryRegression.lostArrayGuard(slice))
                            || (nullClaim && BoundaryRegression.remainingNullUse(slice, claim, false));
                    if (!applies && nullClaim && BoundaryRegression.remainingNullUse(slice, claim, true)) {
                        return new Result(Verdict.UNVERIFIED, "已移除对构造参数的空值检查，当前 Diff 缺少被调构造器的空值契约");
                    }
                }
            }
            if (!applies && "R2".equals(ruleId) && methodName != null && ASSERTS_NPE.matcher(claim).find()
                    && scopedBodies.stream().map(CommentVerifier::stripComments).map(CommentVerifier::stripStrings)
                    .anyMatch(body -> LOCAL_CALL_DEREFERENCE.matcher(body).find())) {
                if (!hasNullableCallee(methodName, slices)) {
                    return new Result(Verdict.UNVERIFIED, "调用结果被直接解引用，当前上下文无法核实被调方法是否可返回 null");
                }
                applies = true;
            }
            if (!applies) {
                return new Result(Verdict.REJECT,
                        "规则 " + ruleId + "（" + sig.what() + "）在" + where + "没有对应形态");
            }
            // R5 专检：意见断言「空 catch / 吞异常 / 不做任何处理」时，用 hasEmptyCatch
            // 对签名同款作用域做确定性复核——catch 里有日志/处理的不构成该形态。
            // 作用域拿不到方法体时退回整段代码正文：整段连一个空 catch 都没有，
            // "空 catch 吞异常"也必然是编造；有则无法证伪，放行（宁可漏拦）。
            if ("R5".equals(ruleId) && ASSERTS_EMPTY_CATCH.matcher(claim).find()) {
                boolean emptyCatchExists = !scopedBodies.isEmpty()
                        ? scopedBodies.stream().anyMatch(CommentVerifier::hasEmptyCatch)
                        : hasEmptyCatch(codeBodyOf(diffText));
                if (!emptyCatchExists) {
                    return new Result(Verdict.REJECT,
                            "意见断言「空 catch 吞异常」，但" + where + "的 catch 块并非空块"
                                    + "（已有日志或其他处理），该断言不成立");
                }
            }
        }

        return entityChecked
                ? new Result(Verdict.PASS, "引用的实体均已核实"
                        + (repoRoot != null && !mentionedFiles.isEmpty() ? "（含 AST 结构核对）" : ""))
                : new Result(Verdict.UNVERIFIED, "未提及具体代码实体，程序无法核验");
    }

    /**
     * 方法体切片的单条 memo：一次评审的 N 条意见共用同一份 diff 字符串（同一个对象），
     * 重复切片是纯浪费。用引用比较而非 equals——校验链里 diffText 从不重建，
     * 引用相同就意味着内容相同；引用不同就重算，语义上永远安全。
     */
    private String memoDiff;
    private Path memoRepo;
    private Map<String, MethodBodies.Slice> memoSlices = Map.of();

    private synchronized Map<String, MethodBodies.Slice> slicesOf(String diffText, Path repoRoot) {
        if (diffText != memoDiff || !java.util.Objects.equals(repoRoot, memoRepo)) {
            memoSlices = MethodBodies.ofWithFile(diffText, repoRoot);
            memoDiff = diffText;
            memoRepo = repoRoot;
        }
        return memoSlices;
    }
}
