package com.example.codereviewagent.controller;

import com.example.codereviewagent.service.BusinessEvidence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.codereviewagent.model.ReviewReport;
import com.example.codereviewagent.model.UsageTrace;
import com.example.codereviewagent.service.CodeReviewService;
import com.example.codereviewagent.service.EvalService;
import com.example.codereviewagent.service.FalsePositiveStore;
import com.example.codereviewagent.service.GitDiffParser;
import com.example.codereviewagent.service.PathGuard;
import com.example.codereviewagent.service.ReviewHistoryService;
import com.example.codereviewagent.service.ReviewJobRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/review")
@Tag(name = "代码评审", description = "评审、评测、报告、人工标注与任务进度（全部只监听本机，无鉴权）")
public class ReviewController {

    private static final Logger log = LoggerFactory.getLogger(ReviewController.class);

    private final CodeReviewService reviewService;
    private final GitDiffParser diffParser;
    private final EvalService evalService;
    private final ReviewHistoryService historyService;
    private final FalsePositiveStore falsePositiveStore;
    /** 评审任务登记处：并发请求互斥、取消/进度按 job 隔离。 */
    private final ReviewJobRegistry jobRegistry;
    /** /repo 白名单根目录：为空表示不额外限制（本地单人默认）。 */
    private final java.util.List<Path> allowedRoots;
    /** 报告存档目录；/reports 只从这里读，不再相对 CWD 解析。 */
    private final Path reportDir;

    /** diff 文本上限：本地工具没必要接受超大贴入，超限直接拒绝，避免打满内存。 */
    static final int MAX_DIFF_CHARS = 2_000_000;

    public ReviewController(CodeReviewService reviewService, GitDiffParser diffParser,
                            EvalService evalService, ReviewHistoryService historyService,
                            FalsePositiveStore falsePositiveStore,
                            ReviewJobRegistry jobRegistry,
                            @Value("${review.allowed-roots:}") String allowedRoots,
                            @Value("${review.report-dir:.}") String reportDir) {
        this.reviewService = reviewService;
        this.diffParser = diffParser;
        this.evalService = evalService;
        this.historyService = historyService;
        this.falsePositiveStore = falsePositiveStore;
        this.jobRegistry = jobRegistry;
        this.allowedRoots = PathGuard.parseRoots(allowedRoots);
        this.reportDir = Path.of(reportDir).toAbsolutePath().normalize();
    }

    /** 已有任务在跑：返回 409，body 里带活动 jobId，前端能提示「等它跑完或先取消」。 */
    private org.springframework.http.ResponseEntity<Map<String, Object>> busy() {
        ReviewJobRegistry.Job running = jobRegistry.active();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "已有评审正在进行" + (running == null ? "" : "（jobId=" + running.id() + "）")
                + "，请等待完成或先取消再试");
        if (running != null) body.put("activeJobId", running.id());
        return org.springframework.http.ResponseEntity.status(409).body(body);
    }

    /** 直接提交 diff 文本进行评审 */
    @Operation(summary = "评审 diff 文本", description = "提交 unified diff 文本，走完整流水线并自动存档；已有任务运行时返回 409")
    @PostMapping("/diff")
    public org.springframework.http.ResponseEntity<?> reviewByDiff(@RequestBody Map<String, String> body) {
        BusinessEvidence evidence;
        try {
            evidence = BusinessEvidence.from(body);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
        String diff = body.get("diff");
        if (diff == null || diff.isBlank()) {
            return badRequest("缺少 diff 内容");
        }
        if (diff.length() > MAX_DIFF_CHARS) {
            return badRequest("diff 过大（上限 " + MAX_DIFF_CHARS + " 字符）");
        }
        ReviewJobRegistry.Job job = jobRegistry.tryStart();
        if (job == null) return busy();
        long t0 = System.nanoTime();
        String outcome = ReviewJobRegistry.DONE;
        try {
            ReviewReport r = evidence == null ? reviewService.review(diff) : reviewService.review(diff, evidence);
            Map<String, Object> out = archive(r, diff, "diff", (System.nanoTime() - t0) / 1_000_000);
            out.put("jobId", job.id());
            return org.springframework.http.ResponseEntity.ok(out);
        } catch (CodeReviewService.CancelledException cancelled) {
            outcome = ReviewJobRegistry.CANCELLED;
            return org.springframework.http.ResponseEntity.ok(
                    Map.of("reviewComments", "评审已取消（在检查点停止，未生成报告）。", "jobId", job.id()));
        } catch (RuntimeException failed) {
            outcome = ReviewJobRegistry.FAILED;
            throw failed;
        } finally {
            jobRegistry.finish(job, outcome);
        }
    }

    /** 传入本地仓库路径，解析已跟踪文件的未暂存变更后再评审 */
    @Operation(summary = "评审本地仓库已跟踪文件的未暂存变更", description = "repoPath 必须位于 review.allowed-roots 白名单内；非法路径统一 400")
    @PostMapping("/repo")
    public org.springframework.http.ResponseEntity<?> reviewByRepo(@RequestBody Map<String, String> body) throws IOException {
        BusinessEvidence evidence;
        try {
            evidence = BusinessEvidence.from(body);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
        String repo = body.get("repoPath");
        if (repo == null || repo.isBlank()) {
            return badRequest("缺少 repoPath");
        }
        Path repoPath;
        try {
            repoPath = Path.of(repo);
        } catch (Exception bad) {
            return badRequest("路径格式不合法：" + repo);
        }
        if (!Files.isDirectory(repoPath)) {
            return badRequest("不是有效目录：" + repo);
        }
        // 白名单校验：未配置时放行（本地单人默认），配置后只允许根目录内的根目录。
        if (!PathGuard.within(repoPath, allowedRoots)) {
            return badRequest("仓库路径不在允许范围（review.allowed-roots）：" + repo);
        }
        String repoNorm = repoPath.toAbsolutePath().normalize().toString();
        ReviewJobRegistry.Job job = jobRegistry.tryStart();
        if (job == null) return busy();
        long t0 = System.nanoTime();
        String outcome = ReviewJobRegistry.DONE;
        try {
            // 存档要记「实际改了多少行 / 多少个方法」。仓库模式的 diff 由后端解析，
            // 控制器拿不到，所以这里用 JGit 再读一次原始工作区 diff（纯本地、可忽略开销）。
            // 口径与送模型的 diff 不同：那份做过忽略过滤与窗口裁剪，这里记的是真实改动规模。
            String diff = null;
            try {
                diff = diffParser.getUncommittedDiff(repoNorm);
            } catch (Exception readFailed) {
                // 读不到就退回只记耗时，不让存档失败阻塞评审结果；但要留痕
                log.warn("[archive] 读取仓库 diff 失败，存档只记耗时: {}", readFailed.toString());
            }
            ReviewReport r = evidence == null ? reviewService.reviewFromRepo(repoNorm) : reviewService.reviewFromRepo(repoNorm, evidence);
            Map<String, Object> out = archive(r, diff, "repo", (System.nanoTime() - t0) / 1_000_000);
            out.put("jobId", job.id());
            return org.springframework.http.ResponseEntity.ok(out);
        } catch (CodeReviewService.CancelledException cancelled) {
            outcome = ReviewJobRegistry.CANCELLED;
            return org.springframework.http.ResponseEntity.ok(
                    Map.of("reviewComments", "评审已取消（在检查点停止，未生成报告）。", "jobId", job.id()));
        } catch (RuntimeException failed) {
            outcome = ReviewJobRegistry.FAILED;
            throw failed;
        } finally {
            jobRegistry.finish(job, outcome);
        }
    }

    /** 安全拒绝统一走 400：前端 callApi 遇非 2xx 会抛出并展示 body，用户能看到真实原因。 */
    private static org.springframework.http.ResponseEntity<Map<String, Object>> badRequest(String msg) {
        return org.springframework.http.ResponseEntity.badRequest().body(Map.<String, Object>of("error", msg));
    }

    /**
     * 评审完就把报告存档，并把存档信息一并返回。
     * <p>
     * 前端评审原先只有一段文本：刷新页面就没了，趋势页也只有 /eval 的点位。
     * 这里让「每次评审」都产出一份 {@code review-report-*.json}——报告本身、规模、耗时，
     * 若 diff 与评测用例一致再附上严格口径的命中/误报，趋势页就能把它画成点。
     * 存档失败只回一个 archiveError，评审结果照常返回（用户要的是意见，不是统计）。
     */
    private Map<String, Object> archive(ReviewReport report, String diff, String mode, long elapsedMs) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("reviewComments", report.reviewComments());
        UsageTrace usage = report.usage();
        out.put("tokenUsage", usage.toMap());
        try {
            Map<String, Object> rec = evalService.recordManual(diff, report.reviewComments(), mode, elapsedMs, usage);
            out.put("reportFile", rec.get("reportFile"));
            out.put("record", rec);
        } catch (Exception e) {
            out.put("archiveError", String.valueOf(e.getMessage()));
        }
        return out;
    }

    /**
     * 手动评审的存档列表（时间倒序）：趋势页加载时拉取，把前端评审也算进趋势。
     * 只回统计字段与文件名，报告正文留在文件里按需下载——列表接口不该背着几十 KB 正文。
     */
    @Operation(summary = "手动评审存档列表", description = "时间倒序，只返回统计字段与文件名，不含报告正文")
    @GetMapping("/reports")
    public Map<String, Object> reports(@RequestParam(defaultValue = "50") int limit) {
        List<Map<String, Object>> all = evalService.recentManual(Math.max(1, Math.min(200, limit)));
        List<Map<String, Object>> slim = all.stream().map(m -> {
            Map<String, Object> s = new java.util.LinkedHashMap<>(m);
            s.remove("report");
            return s;
        }).toList();
        return Map.of("reports", slim);
    }

    /**
     * 整轮评测存档列表（时间倒序）。趋势页启动时拉一遍，历史轮次从文件来而不是写死在前端——
     * 否则今天跑出来的 17/17 永远不会进图，图上最新永远是代码里那份样例数据。
     * 逐 case 的报告正文在这里剔掉：看图只要分数，正文点击下载。
     */
    @Operation(summary = "整轮评测存档列表", description = "时间倒序，逐 case 的报告正文已剔除，点击文件名可下载全文")
    @GetMapping("/evals")
    public Map<String, Object> evals(@RequestParam(defaultValue = "40") int limit) {
        List<Map<String, Object>> all = evalService.recentEval(Math.max(1, Math.min(200, limit)));
        List<Map<String, Object>> slim = all.stream().map(m -> {
            Map<String, Object> s = new java.util.LinkedHashMap<>(m);
            Object cases = s.get("cases");
            if (cases instanceof List<?> list) {
                s.put("cases", list.stream().map(o -> {
                    if (!(o instanceof Map<?, ?> c)) return o;
                    Map<String, Object> cm = new java.util.LinkedHashMap<>();
                    c.forEach((k, v) -> cm.put(String.valueOf(k), v));
                    cm.remove("report");
                    return cm;
                }).toList());
            }
            return s;
        }).toList();
        return Map.of("reports", slim);
    }

    /** 下载某份手动评审存档（只放行本工具自己写的文件名，防路径穿越；从 report-dir 读，不再相对 CWD）。 */
    @Operation(summary = "下载单份报告", description = "只放行 review-report-*.json / eval-report-*.json，路径穿越与非法名返回 400/404")
    @GetMapping("/reports/{name}")
    public org.springframework.http.ResponseEntity<String> reportFile(@PathVariable String name)
            throws IOException {
        Path p = PathGuard.resolveReport(reportDir, name);
        if (p == null) {
            return org.springframework.http.ResponseEntity.badRequest().body("非法的报告文件名");
        }
        if (!Files.isRegularFile(p)) {
            return org.springframework.http.ResponseEntity.notFound().build();
        }
        return org.springframework.http.ResponseEntity.ok()
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("Content-Disposition", "inline; filename=\"" + name + "\"")
                .body(Files.readString(p, java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 目录浏览（供前端"选文件夹"）。浏览器出于安全永远不给真实绝对路径，
     * 所以由本机服务把目录列出来，前端只负责展示与选择。
     * <p>
     * 边界写死在这里：只接受 loopback 访问；只回目录名与"是不是 git 仓库"，
     * 不读任何文件内容；path 为空时回盘符（Windows）或根目录。
     */
    @Operation(summary = "浏览本机目录", description = "仅 loopback 可访问；只回目录名与是否 git 仓库，不读文件内容")
    @GetMapping("/browse")
    public Map<String, Object> browse(@RequestParam(required = false) String path,
                                      jakarta.servlet.http.HttpServletRequest request) {
        String addr = request.getRemoteAddr();
        boolean local = "127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr) || "::1".equals(addr);
        if (!local) {
            return Map.of("error", "目录浏览只允许在本机访问（当前来源 " + addr + "）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (path == null || path.isBlank()) {
            List<Map<String, Object>> drives = new ArrayList<>();
            for (java.io.File root : java.io.File.listRoots()) {
                String p = root.getAbsolutePath().replace('\\', '/');
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("name", p);
                d.put("path", p);
                d.put("git", false);
                drives.add(d);
            }
            out.put("path", "");
            out.put("parent", null);
            out.put("dirs", drives);
            return out;
        }
        Path dir;
        try {
            dir = Paths.get(path).toAbsolutePath().normalize();
        } catch (Exception bad) {
            return Map.of("error", "路径格式不合法：" + path);
        }
        if (!Files.isDirectory(dir)) {
            return Map.of("error", "不是有效目录：" + dir);
        }
        List<Map<String, Object>> dirs = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory).forEach(p -> {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("name", p.getFileName().toString());
                d.put("path", p.toAbsolutePath().toString().replace('\\', '/'));
                d.put("git", Files.isDirectory(p.resolve(".git")));
                dirs.add(d);
            });
        } catch (Exception e) {
            return Map.of("error", "读不了这个目录：" + e.getMessage());
        }
        dirs.sort(Comparator.comparing(d -> String.valueOf(d.get("name")).toLowerCase()));
        Path parent = dir.getParent();
        out.put("path", dir.toString().replace('\\', '/'));
        out.put("git", Files.isDirectory(dir.resolve(".git")));
        out.put("parent", parent == null ? "" : parent.toString().replace('\\', '/'));
        out.put("dirs", dirs);
        return out;
    }

    /**
     * 反查真实路径：原生「选择文件夹」对话框只给文件夹名和相对结构（浏览器不给绝对路径），
     * 这里拿「名字 + 顶层内容」在本机常见目录里比对，把绝对路径找回来。
     * <p>
     * 只认 loopback；只列目录、不读文件；找不到就返回空候选，由前端回退到手选。
     * 判据是"顶层子项的名字集合"，重复度高才返回，多个候选一并交回让人自己挑。
     */
    @Operation(summary = "反查文件夹绝对路径", description = "按文件夹名 + 顶层子项名字重合度在本机常见目录里找绝对路径，仅 loopback")
    @PostMapping("/locate")
    public Map<String, Object> locate(@RequestBody Map<String, Object> body,
                                      jakarta.servlet.http.HttpServletRequest request) {
        String addr = request.getRemoteAddr();
        boolean local = "127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr) || "::1".equals(addr);
        if (!local) return Map.of("error", "只允许在本机反查；", "candidates", List.of());

        String name = String.valueOf(body.getOrDefault("name", "")).trim();
        if (name.isEmpty() || name.contains("/") || name.contains("\\")) {
            return Map.of("candidates", List.of());
        }
        java.util.Set<String> entries = new java.util.LinkedHashSet<>();
        Object raw = body.get("entries");
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                String s = String.valueOf(o).trim();
                if (!s.isEmpty() && s.length() < 120) entries.add(s.toLowerCase());
            }
        }

        List<Path> roots = searchRoots();
        List<Map<String, Object>> found = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 3000;   // 反查是辅助功能，宁可放弃也不让页面卡住
        int[] visited = {0};
        for (Path root : roots) {
            if (System.currentTimeMillis() > deadline || found.size() >= 12) break;
            if (!Files.isDirectory(root)) continue;
            searchTree(root, 4, name, entries, found, deadline, visited);
        }
        // 搜索根之间有包含关系（home 里就有 Desktop），同一目录会被命中两次：按路径去重。
        Map<String, Map<String, Object>> uniq = new LinkedHashMap<>();
        for (Map<String, Object> m : found) {
            String p = String.valueOf(m.get("path"));
            Map<String, Object> old = uniq.get(p);
            if (old == null || (double) m.get("score") > (double) old.get("score")) uniq.put(p, m);
        }
        List<Map<String, Object>> top = new ArrayList<>(uniq.values());
        // 结构重合度优先；同分时 git 仓库排前面——反查的目的是"找到能评审的那个目录"
        top.sort((a, b) -> {
            int byScore = Double.compare((double) b.get("score"), (double) a.get("score"));
            if (byScore != 0) return byScore;
            return Boolean.compare(Boolean.TRUE.equals(b.get("git")), Boolean.TRUE.equals(a.get("git")));
        });
        if (top.size() > 8) top = top.subList(0, 8);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("candidates", top);
        if (top.size() == 1) out.put("path", top.get(0).get("path"));
        return out;
    }

    /**
     * 单个根目录下的扫描：用 walkFileTree 而不是 Files.walk——
     * 前者能对垃圾目录 SKIP_SUBTREE（不进去），也能在 visitFileFailed 里吞掉
     * Windows 的「Application Data」联接点/无权限目录继续走；后者的流一旦抛异常就整条断掉。
     */
    private static void searchTree(Path root, int maxDepth, String name, java.util.Set<String> entries,
                                   List<Map<String, Object>> found, long deadline, int[] visited) {
        try {
            Files.walkFileTree(root, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class), maxDepth,
                    new java.nio.file.SimpleFileVisitor<>() {
                        @Override
                        public java.nio.file.FileVisitResult preVisitDirectory(Path dir,
                                java.nio.file.attribute.BasicFileAttributes attrs) {
                            if (System.currentTimeMillis() > deadline || found.size() >= 12
                                    || visited[0] > 80_000) {
                                return java.nio.file.FileVisitResult.TERMINATE;
                            }
                            if (!dir.equals(root) && skipDir(dir)) {
                                return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                            }
                            visited[0]++;
                            Path fn = dir.getFileName();
                            if (fn != null && fn.toString().equalsIgnoreCase(name)) {
                                Map<String, Object> hit = scoreDir(dir, entries);
                                if (hit != null) found.add(hit);
                            }
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }

                        @Override
                        public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }
                    });
        } catch (Exception rootFailed) {
            // 单个根目录失败不影响其它根；扫描是辅助功能，debug 级留痕即可
            log.debug("[locate] 扫描根目录失败 {}: {}", root, rootFailed.toString());
        }
    }

    /** 反查只在"人放代码的地方"扫，别去啃 AppData / node_modules 这种无底洞。 */
    private static List<Path> searchRoots() {
        List<Path> roots = new ArrayList<>();
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            Path h = Paths.get(home);
            roots.add(h);
            for (String sub : new String[]{"Desktop", "Documents", "Downloads", "OneDrive", "source", "repos", "IdeaProjects"}) {
                roots.add(h.resolve(sub));
            }
        }
        for (java.io.File r : java.io.File.listRoots()) {
            roots.add(r.toPath());
        }
        return roots;
    }

    private static boolean skipDir(Path p) {
        String n = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase();
        return n.equals("node_modules") || n.equals("appdata") || n.equals("$recycle.bin")
                || n.equals("windows") || n.equals("program files") || n.equals("program files (x86)")
                || n.equals("programdata") || n.equals("target") || n.equals("build") || n.equals(".gradle");
    }

    /** 顶层子项名字重合度：反查的唯一证据，重合低于 0.6 不算候选。 */
    private static Map<String, Object> scoreDir(Path dir, java.util.Set<String> entries) {
        List<String> children = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.limit(400).forEach(p -> children.add(p.getFileName().toString().toLowerCase()));
        } catch (Exception e) {
            return null;
        }
        int matched = 0;
        for (String e : entries) if (children.contains(e)) matched++;
        double score = entries.isEmpty() ? 0 : (double) matched / entries.size();
        if (score < 0.6) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", dir.toAbsolutePath().toString().replace('\\', '/'));
        m.put("name", dir.getFileName().toString());
        m.put("score", Math.round(score * 100) / 100.0);
        m.put("matched", matched);
        m.put("total", entries.size());
        m.put("git", Files.isDirectory(dir.resolve(".git")));
        return m;
    }

    /**
     * 取消当前评审：只置该任务的取消标记，由流水线在下一个检查点停止。
     * 正在返回的模型调用无法中途打断——能保证的是"不再发起下一次调用"，
     * 所以点取消后最多还会等当前这一次调用超时/返回，不会把 6 次补问跑完。
     * {@code jobId} 可选：指定时只取消那一个任务；不带时取消当前活动任务（兼容旧前端）。
     */
    @Operation(summary = "取消评审", description = "只置目标任务的取消标记，流水线在下一个检查点停止；jobId 不传时取消当前活动任务")
    @PostMapping("/cancel")
    public Map<String, Object> cancel(@RequestParam(required = false) String jobId) {
        ReviewJobRegistry.Job cancelled = jobRegistry.cancel(jobId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cancelRequested", cancelled != null);
        if (cancelled != null) out.put("jobId", cancelled.id());
        return out;
    }

    /**
     * 跑埋雷评测集（逐 case 走完整流水线，需本地模型在线，耗时受用例数量与本地算力影响）。
     * 与手动评审共用任务槽：评测在跑时再来评审/评测请求返回 409，避免并发抢算力。
     * 按 index.txt 的分组统计，产出召回、精度、漏报、误报、耗时、token，落盘 eval-report-*.json。
     */
    @Operation(summary = "跑埋雷评测集", description = "逐 case 走完整流水线并落盘 eval-report-*.json；传 group=hold-out 只跑该分组（落 eval-group-*，不污染整轮趋势）；需 Ollama 在线")
    @PostMapping("/eval")
    public org.springframework.http.ResponseEntity<?> runEval(@RequestParam(required = false) String group) {
        ReviewJobRegistry.Job job = jobRegistry.tryStart();
        if (job == null) return busy();
        String outcome = ReviewJobRegistry.DONE;
        try {
            Map<String, Object> r = evalService.runAll(group);
            r.put("jobId", job.id());
            return org.springframework.http.ResponseEntity.ok(r);
        } catch (CodeReviewService.CancelledException cancelled) {
            outcome = ReviewJobRegistry.CANCELLED;
            return org.springframework.http.ResponseEntity.ok(
                    Map.of("reviewComments", "评测已取消（在用例检查点停止，未落盘本轮报告）。", "jobId", job.id()));
        } catch (IllegalArgumentException noSuchGroup) {
            outcome = ReviewJobRegistry.FAILED;
            return badRequest(noSuchGroup.getMessage());
        } catch (RuntimeException failed) {
            outcome = ReviewJobRegistry.FAILED;
            throw failed;
        } finally {
            jobRegistry.finish(job, outcome);
        }
    }

    /**
     * 评审进度快照：前端等待期每秒轮询，展示「阶段 + 百分比」。
     * 不带 jobId 返回当前活动任务（没有则返回最近结束的任务，再没有返回「空闲」）；
     * 带 jobId 只查那一个任务——并发时不会看串。
     */
    @Operation(summary = "评审进度快照", description = "不带 jobId 返回当前活动任务/最近结束任务，带 jobId 只查该任务；无任务时返回空闲")
    @GetMapping("/progress")
    public ReviewJobRegistry.Progress progress(@RequestParam(required = false) String jobId) {
        return jobRegistry.snapshot(jobId);
    }

    /**
     * 暴露 Outdated Rate 闭环：记录每条意见的「文件:真实行号:代码片段」，下次评审同一仓库时
     * 检查那段代码是否已被改掉——改掉即视为采纳（准确率只说明"说得对不对"，不说明"有没有人照做"）。
     * 纯查询，不写盘、不触发过期清理。无记录时返回 total=0，前端展示空态。
     */
    @Operation(summary = "查询某仓库的采纳反馈", description = "记录每条意见的文件:行号:代码片段，下次评审同仓库时检查片段是否已被改掉")
    @PostMapping("/history")
    public ReviewHistoryService.HistoryView history(@RequestBody Map<String, String> body) {
        String repo = body.get("repoPath");
        if (repo == null || repo.isBlank()) {
            throw new IllegalArgumentException("请提供 repoPath（本地仓库绝对路径）");
        }
        return historyService.historyView(repo);
    }

    // ---------- 人工误报标注 ----------

    /**
     * 列出已人工判定的意见，并带总数/按规则分布/内容准确率分子分母。前端据此把按钮渲染成
     * 「撤销」或反向判定，趋势页据此显示内容准确率——一条都没核过时显示「未标注」，不编数字。
     */
    @Operation(summary = "人工判定清单与内容准确率", description = "返回已判定条目、总数、按规则分布与内容准确率；一条未核时准确率为空")
    @GetMapping("/false-positives")
    public Map<String, Object> falsePositives() {
        Map<String, Object> m = new LinkedHashMap<>(falsePositiveStore.stats());
        m.put("entries", falsePositiveStore.list());
        return m;
    }

    /** 标记一条意见的人工判定（fp=误报 / ok=确认属实）。幂等：重复点同一条不写两条，改判覆盖原记录。 */
    @Operation(summary = "标记意见属实或误报", description = "verdict 取 ok（属实）或 fp（误报）；同一意见重复标注幂等，改判覆盖原记录")
    @PostMapping("/false-positives")
    public Map<String, Object> markFalsePositive(@RequestBody Map<String, String> body) {
        FalsePositiveStore.Entry e = falsePositiveStore.mark(
                body.get("ruleId"), body.get("file"), body.get("method"),
                body.get("text"), body.getOrDefault("verdict", "fp"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", e != null);
        m.put("entry", e);
        m.put("total", falsePositiveStore.list().size());
        return m;
    }

    /** 撤销标记。key 是 16 位十六进制短哈希，白名单校验防路径穿越。 */
    @Operation(summary = "撤销人工判定", description = "key 为 16 位十六进制短哈希，格式不合法抛 400")
    @DeleteMapping("/false-positives/{key}")
    public Map<String, Object> unmarkFalsePositive(@PathVariable String key) {
        if (!key.matches("[a-f0-9]{16}")) {
            throw new IllegalArgumentException("误报标记 key 格式不合法");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", falsePositiveStore.unmark(key));
        m.put("total", falsePositiveStore.list().size());
        return m;
    }
}
