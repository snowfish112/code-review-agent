# Code Review Agent 使用与源码学习指南

> 读完这份指南，你可以独立启动服务、评审一次 Java 变更、判断意见是否可信，并沿着一次请求找到负责生成、核验和评分的代码。

| 你的目标 | 建议路线 | 完成标志 |
|---|---|---|
| 快速了解项目 | [定位](#overview) → [示例](#demo) → [报告](#report) | 能解释一条意见为什么出现 |
| 用它审查自己的代码 | [启动](#start) → [选输入](#input) → [接口](#api) → [排查](#trouble) | 能确认评审范围并找到存档 |
| 学习工程实现 | [技术地图](#architecture) → [跟踪请求](#trace) → [动手实验](#lab) | 能用测试验证一个判断 |
| 维护项目或复现实验 | [配置](#config) → [规则](#rules) → [评测](#eval) | 能区分命中位置、说对问题和给对建议 |

本文以仓库中的默认配置为准。所有终端命令从项目根目录执行。示例主要使用 PowerShell，Unix 用户也可以通过网页完成相同操作。

<a id="overview"></a>
## 1. 这个项目解决什么问题

假设你收到一份 Java 变更。改动只有两行，删除了数组访问前的判断。模型可能正确指出越界，也可能猜测数组为 null，或者把问题归到隔壁方法。作为评审者，你需要知道三件事。

1. **改动改变了什么行为？** 对比新旧代码，找出哪个输入会让结果发生变化。
2. **意见具体指向哪里？** 核对文件、方法、变量和调用，能定位时再补行号。
3. **建议真的管用吗？** 用触发输入测试修复，并检查正常路径有没有受影响。

项目把前两项拆成模型分析与程序检查。你可以提交 Git Diff，也可以指定本机仓库。后端用本地 Ollama 生成候选意见，用规则、Java 语法树和新旧代码对照检查证据，并把意见、理由和模型用量一起返回。最后一项仍由评审者结合业务契约与测试确认。

**适用场景**包括提交前自查、小型 Java PR 的第二遍检查、学习如何把语言模型接入静态分析工具。程序只读取目标代码，评审流程不会替你改文件、提交 Git 或运行目标项目的测试。涉及多模块调用、复杂业务不变量或发布决策时，请保留人工评审。

<a id="start"></a>
## 2. 从零启动

### 2.1 先选一种启动方式

| 方式 | 需要准备 | 什么时候选 |
|---|---|---|
| 仓库自带 Maven Wrapper | JDK 17、Ollama | 推荐初次使用，方便逐步排错，无需安装全局 Maven |
| [Windows 脚本](../start.bat) 或 [Unix 脚本](../start.sh) | JDK 17、全局 Maven 3.8+、Ollama | 希望脚本检查环境、启动模型、拉取权重并打开浏览器 |
| 只跑单元测试 | JDK 17、Wrapper | 没有模型或只想学习规则。首次下载 Maven 和依赖仍需要网络 |

使用完整 JDK。下载入口见 [Ollama](https://ollama.com/download)。项目以 [pom.xml](../pom.xml) 声明的 Java 17 为编译目标，[CI](../.github/workflows/ci.yml) 也使用 JDK 17。模型权重、依赖和运行时都占用本地资源，首次启动请留出下载时间。

### 2.2 推荐路径：手动启动，逐步验证

**第一步，确认实际使用的 Java。**

```powershell
java -version
javac -version
.\mvnw.cmd -v
ollama --version
```

以 Wrapper 输出中的 Java version 和 Java home 为准。如果系统里同时装了 JDK 8 和 17，可以只在当前终端把 `$env:JAVA_HOME` 设为 JDK 17 的安装目录，再运行 Wrapper。

**第二步，检查模型。**

```powershell
ollama list
ollama pull qwen2.5-coder:7b
Invoke-RestMethod http://127.0.0.1:11434/api/tags |
    Select-Object -ExpandProperty models | Select-Object name
```

若第一条命令提示无法连接，先启动 Ollama 桌面应用，或在另一个终端执行 `ollama serve` 并保持运行。列表已有同名模型时可以跳过拉取。看到 `qwen2.5-coder:7b` 后继续。

**第三步，启动应用。**

```powershell
.\mvnw.cmd spring-boot:run
```

在 macOS 或 Linux 下可用以下等价命令。显式使用 `sh` 可以避免脚本缺少可执行权限。

```bash
sh ./mvnw -v
ollama list
ollama pull qwen2.5-coder:7b
sh ./mvnw spring-boot:run
```

等控制台出现 `Started CodeReviewAgentApplication`，打开 [评审工作台](http://127.0.0.1:8080/)。另开终端访问 [任务状态](http://127.0.0.1:8080/api/review/progress)，应能看到 `stage`、`percent` 等字段。这个检查只能验证 Web 服务，下一节会实际调用模型。

停止手动启动的服务时按 Ctrl+C。若 Ollama 在另一个终端或桌面进程中运行，关闭 Spring Boot 后它可能仍在运行。

### 2.3 其他入口

- **一键脚本**。Windows 执行 `.\start.bat --check`，检查通过再执行 `.\start.bat`。macOS / Linux 对应 `bash start.sh --check` 和 `bash start.sh`。这些脚本直接调用 `mvn`。
- **打包运行**。在 PowerShell 执行 `.\mvnw.cmd package`，测试通过后执行 `java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar`。包名随 [项目版本](../pom.xml) 变化。
- **命令行读补丁**。将补丁路径作为第一个参数，如 `java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar docs/examples/price.diff`。[启动入口](../src/main/java/com/example/codereviewagent/CodeReviewAgentApplication.java) 识别 UTF-8 的 `.diff` 和 `.patch`，把评审结果打印到控制台。它还会启动 Web 服务，端口不能与已有实例冲突。这个入口不经过控制器的手动报告存档逻辑。

<a id="demo"></a>
## 3. 第一次评审：两行删除怎样改变程序行为

打开 [示例补丁 price.diff](examples/price.diff)，复制全部内容到工作台的 Diff 输入框并发起评审。无需在电脑上另建 `PriceTable.java`。也可以直接执行下方的 API 示例。

```diff
diff --git a/src/PriceTable.java b/src/PriceTable.java
--- a/src/PriceTable.java
+++ b/src/PriceTable.java
@@ -1,7 +1,5 @@
 class PriceTable {
     void show(int[] prices, int index) {
-        if (index < prices.length) {
             System.out.println(prices[index]);
-        }
     }
 }
```

读补丁时，`-` 表示原来存在、现在删除的行，行首空格表示保留的上下文。`@@ -1,7 +1,5 @@` 表示旧文件从第 1 行起有 7 行，新文件同一段有 5 行。这里没有任何新增行，却引入了新的失败路径。

| 输入 | 修改前 | 修改后 | 评审判断 |
|---|---|---|---|
| `prices = [10, 20]`，`index = 1` | 打印 20 | 打印 20 | 正常路径保持 |
| 同一数组，`index = 2` | 跳过打印 | 数组访问越界 | 本次变更新增的风险 |
| 同一数组，`index = -1` | 越界 | 越界 | 旧实现已有风险，需要单独讨论 |

**预期观察**：寻找指向 `PriceTable.java`、`show` 和 `prices[index]` 的 R2 意见。它应说明删除了上界检查。若业务要求越界时跳过打印，恢复 `index < prices.length` 可修复本次回归。若同时要求处理负数，再加入 `index >= 0`。单纯给数组加 null 判断无法修复第二行输入。

### 直接调用接口

```powershell
$api = 'http://127.0.0.1:8080/api/review'
$diff = Get-Content -LiteralPath ./docs/examples/price.diff -Raw -Encoding UTF8
$json = @{ diff = $diff } | ConvertTo-Json -Compress
$result = Invoke-RestMethod -Method Post -Uri "$api/diff" `
    -ContentType 'application/json; charset=utf-8' `
    -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 900
$result.reviewComments
$result.tokenUsage
$result.reportFile
```

如果已经从网页提交，等它完成再运行。`reviewComments` 是分区文本，`tokenUsage` 是结构化用量。模型输出会随采样变化，请比较触发条件和修复方向，无需逐字比对措辞。

<a id="input"></a>
## 4. 评审自己的仓库

**先决定要审哪一段变化。** Git 有提交、暂存区和工作区三种状态。选错比较范围，可能得到一份完全正确但没有覆盖目标代码的报告。

| 需要检查的内容 | 如何取得输入 | 入口 |
|---|---|---|
| 已跟踪文件中尚未暂存的修改 | 在目标仓库运行 `git diff` 预览 | 仓库模式或粘贴 Diff |
| 已经执行 `git add` 的修改 | `git diff --cached` | 粘贴 Diff |
| 已跟踪文件相对最近提交的全部变化 | `git diff HEAD` | 粘贴 Diff |
| 当前分支从与主分支的共同祖先起的提交 | `git diff main...HEAD`，按实际分支名调整 | 粘贴 Diff |
| 一个从未跟踪的新文件 | `git diff --no-index -- /dev/null src/NewFile.java`，Windows 可用 `NUL` 作为空文件 | 粘贴 Diff；发现差异时 Git 可返回状态码 1 |

[GitDiffParser](../src/main/java/com/example/codereviewagent/service/GitDiffParser.java) 调用 JGit 默认的 `git.diff()`，比较索引与工作区。仓库模式需要含 `.git` 目录的本机仓库根路径。不要把项目子目录、远程仓库网址或 `.git` 自身传给它。

**仓库模式的额外价值**是能读取当前工作区的 Java 文件，补回片段外的方法、获取同类调用线索、尝试计算真实行号。若指定的是历史补丁，直接粘贴可以避免把今天的文件内容误当作历史版本。

```powershell
$api = 'http://127.0.0.1:8080/api/review'
$repo = 'D:\work\shop'  # 改为实际仓库根目录，并确认在允许范围内
git -C $repo status --short
git -C $repo diff --stat
$json = @{ repoPath = $repo } | ConvertTo-Json -Compress
$result = Invoke-RestMethod -Method Post -Uri "$api/repo" `
    -ContentType 'application/json; charset=utf-8' `
    -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 900
$result.reviewComments
```

默认允许根目录是用户主目录。示例中的 D 盘路径通常要先按[配置章节](#config)授权。评审期间尽量不要切分支或继续编辑同一文件，以免 Diff 和语法树来自不同版本。

<a id="report"></a>
## 5. 怎样读报告，怎样判断建议

示例在隔离实例上实际返回了这一条意见，以下为报告正文摘录。

```text
[R2][P0] 文件:src/PriceTable.java | 方法:show | 移除上界检查后，index >= prices.length 时访问 prices[index] 会越界 | 恢复 index<prices.length 条件，只在范围内访问 | 来源:确定性直报
```

可以按下面的顺序阅读报告。

1. **先看范围**。如果有忽略、截断、跳过补问或模型无有效输出的提示，先确认目标文件是否真的被评审。没有意见不能证明整份变更安全。
2. **再看分区**。分区说明程序掌握了多少代码证据。严重度说明规则类别的优先级。两者独立。
3. **复查触发路径**。找到输入、分支和出错表达式。打开完整方法，检查外层条件、调用者约束、提前返回和异常路径。
4. **验证建议**。至少选一个触发失败的用例和一个应保持正常的用例。涉及业务默认值时，先问清原有契约。标注前同时检查问题描述和修复方向。

| 分区 | 程序给出的信息 | 你的下一步 |
|---|---|---|
| √ 已核实 | 代码实体和对应形态有证据，或新旧代码满足确定性检测条件 | 核实业务前提、严重度和修复建议，必要时补测试 |
| △ 未核实 | 片段或调用契约不完整，无法确认全部条件 | 查完整源码、调用方和测试。缺少方法名时不要猜位置 |
| × 已拒绝 | 规则、实体、归属或代码形态校验不通过 | 看具体拒绝理由。若真实问题被拦下，保存最小补丁做回归测试 |

**如何理解来源和用量？** 示例意见有“来源:确定性直报”标记，说明这条内容由程序构造。该次请求仍有 1 次模型调用，输入 571、输出 52，合计 623 token。整次请求的成本和单条意见的来源要分开看。不同机器、模型版本和采样轮次的数字会变化。

**怎样辨认经过校正的建议？** 带有 `正文:代码证据校正` 的意见由模型提出规则和位置，程序依据方法语法树重写问题描述和修复方向。统计时仍归入模型候选。未出现这个标记时，不要假定修法经过语法树复核。

例如，方法从调用方接收 `Connection`，在本地创建 `Statement` 并返回查询得到的 `ResultSet`。若在方法返回前关闭语句，调用方可能拿到失效的结果集。可在方法内读取完数据并释放本地资源，或明确把语句与结果集的释放责任交给调用方。核对建议时，先确认谁拥有连接、谁消费结果。

**标注与采纳是两种反馈。** 工作台可以将意见标为属实或误报，也可撤销。标注记录影响人工判定统计。仓库模式还会为能定位的意见记录代码片段，后续检查片段是否发生变化。重构、改名或删除同样会改变片段，因此“采纳率”只能粗略反映后续修改，不能替代人工判断。

<a id="architecture"></a>
## 6. 技术地图

```mermaid
flowchart TD
    UI["浏览器工作台 / REST 客户端"] --> API["ReviewController · 参数与任务登记"]
    API --> D["Diff 文本"]
    API --> G["GitDiffParser · 本地仓库"]
    G --> F["忽略过滤与输入预算"]
    D --> F
    F --> M["MethodBodies · 变更方法"]
    G --> C["JavaParser · 同类调用线索"]
    M --> L["Spring AI → Ollama · 生成与补问"]
    C --> L
    L --> P["ItemParser · 解析候选"]
    P --> V["CommentVerifier · 规则与位置核验"]
    M --> R["程序检测 · 保护条件变化、空 catch、魔法值"]
    R --> A["ReviewReportAssembler · 合并与分区"]
    V -->|通过且可绑定| T["EvidenceAdvice · 按方法证据校正正文"]
    T --> A
    V -->|其他候选| A
    API -->|可选的四项实测字段| B["BusinessEvidence · 业务输出对照"]
    B -->|独立提示| A
    A --> O["报告正文 + UsageTrace"]
    O --> H["JSON 存档与反馈"]
    O --> E["EvalService · 有已知答案时评测"]
```

图按职责组织。实际执行中，校验还参与补问前的覆盖判断和候选去重。主流程在 [CodeReviewService](../src/main/java/com/example/codereviewagent/service/CodeReviewService.java) 的 `runPipeline`，从这里进入比按文件名字母顺序阅读更容易。

| 技术 | 在项目里承担的职责 | 建议先读 |
|---|---|---|
| Java 17、Spring Boot 3.3.5、Spring MVC | 用服务组件划分职责，控制器收发 JSON，Java record 携带结果和快照 | [ReviewController](../src/main/java/com/example/codereviewagent/controller/ReviewController.java)、[ReviewReport](../src/main/java/com/example/codereviewagent/model/ReviewReport.java) |
| JGit 6.10 | 本地比较索引与工作区，直接输出补丁文本 | [GitDiffParser](../src/main/java/com/example/codereviewagent/service/GitDiffParser.java) |
| Spring AI 1.0.0、Ollama | 用 `ChatClient` 发送提示词，设置 JSON 输出、上下文窗口和模型保活，读取调用用量 | [PromptFactory](../src/main/java/com/example/codereviewagent/service/PromptFactory.java)、[ModelClientConfig](../src/main/java/com/example/codereviewagent/config/ModelClientConfig.java) |
| JavaParser 3.26.0 | 解析完整 Java 文件，识别代码标识符、方法范围与调用关系；部分 Diff 检查会解析完整语句 | [JavaStructureParser](../src/main/java/com/example/codereviewagent/service/JavaStructureParser.java)、[CallContext](../src/main/java/com/example/codereviewagent/service/CallContext.java) |
| SnakeYAML、Jackson | 将规则配置读入内存，解析模型返回，序列化存档 | [RuleCatalog](../src/main/java/com/example/codereviewagent/service/RuleCatalog.java)、[ItemParser](../src/main/java/com/example/codereviewagent/service/ItemParser.java) |
| Java 并发工具 | 原子引用管理活动任务与进度，原子布尔值传递取消信号，并发映射保存近期任务 | [ReviewJobRegistry](../src/main/java/com/example/codereviewagent/service/ReviewJobRegistry.java) |
| 文件系统与 JSON | 将历史、标注和评测结果保存在本地，便于隔离实验、追溯结果 | [AtomicJsonWriter](../src/main/java/com/example/codereviewagent/service/AtomicJsonWriter.java)、[FalsePositiveStore](../src/main/java/com/example/codereviewagent/service/FalsePositiveStore.java) |
| HTML、CSS、JavaScript、springdoc | 单页工作台调用同源 REST API，Swagger UI 用于独立测试接口 | [index.html](../src/main/resources/static/index.html)、[OpenApiConfig](../src/main/java/com/example/codereviewagent/config/OpenApiConfig.java) |
| JUnit 5、Maven Wrapper、GitHub Actions | 将规则匹配、补问策略、报告解析、任务隔离等行为变成可重复验证的测试 | [测试目录](../src/test/java/com/example/codereviewagent/service)、[CI 工作流](../.github/workflows/ci.yml) |

<a id="trace"></a>
## 7. 跟踪一条请求，理解关键实现

在 IDE 中导入根目录的 Maven 项目，选择 JDK 17，以调试模式运行 `CodeReviewAgentApplication.main`。先停止占用同一端口的实例。在下列位置设置断点，再提交第 3 节的示例。

### 7.1 从 HTTP 请求到可评审的代码

**断点一**：[ReviewController.reviewByDiff](../src/main/java/com/example/codereviewagent/controller/ReviewController.java)。观察 `body.get("diff")` 和 `jobRegistry.tryStart()`。空文本和超过 2,000,000 个字符的输入会被拒绝。评审与评测共享一个活动任务，第二个请求不会自动排队。

**断点二**：[DiffIgnoreFilter](../src/main/java/com/example/codereviewagent/service/DiffIgnoreFilter.java) 和 [DiffBudget](../src/main/java/com/example/codereviewagent/service/DiffBudget.java)。程序按文件新路径匹配忽略规则，再估算可放入的变更量。HTTP 上限与实际送入模型的大小相差很大。

| 预算项 | 默认值 | 含义 |
|---|---:|---|
| 上下文窗口 | 4096 token | 输入和生成内容共享的空间 |
| 预留输出 | 768 token | 用于规划输入，并非强制生成长度上限 |
| 提示词预留 | 620 token | 估算的固定开销 |
| Diff 预算 | 2708 token | 4096 − 768 − 620 |
| 文件数上限 | 15 | 即使还有 token 也受文件数限制 |

输入按文件顺序装入。后续文件放不下就停止；首个文件单独超限时只取前半部分。估算无法覆盖所有编码和额外调用线索。检查 `tokenUsage.details` 中的 `estimatedPromptTokens`、`promptTokens` 和 `contextLimitSuspected`，能判断某次请求是否接近窗口。大 PR 建议按业务变更拆分，同时保留相互依赖的调用者和被调用者。

### 7.2 为什么同时使用文本处理和 AST

**断点三**：[MethodBodies.ofWithFile](../src/main/java/com/example/codereviewagent/service/MethodBodies.java)。Diff 可能从方法中间开始，缺少包、类、声明或闭合括号。程序先用声明匹配和花括号配平提取方法片段，把当前方法体与已删除的保护条件分开保存。示例中可观察到 `show` 的当前方法体仍包含数组访问。若新旧代码混在一起检查，就会误以为旧判断仍在保护访问。

仓库模式还能打开完整源文件。抽象语法树（AST）把源码表示成方法声明、调用、返回语句等节点。例如下面的改动中，开发者将 `size` 改为直接使用 `lookup` 的返回值。

```java
class Directory {
    String lookup(int id) {
        if (id < 0) return null;
        return "ok";
    }
    int size(int id) {
        return lookup(id).length();
    }
}
```

[CallContext.describe](../src/main/java/com/example/codereviewagent/service/CallContext.java) 会尝试识别 `size → lookup(int)`、显式返回 null 的分支以及调用后直接解引用。这样模型有机会把 `id < 0` 和 `length()` 联系起来。你仍要检查外部调用者是否保证 `id >= 0`。

该分析只跟踪同类的直接调用，按方法名和参数个数寻找唯一候选。遇到同名同参数数量的重载会跳过；解析失败时继续按 Diff 评审。最多查看 8 个候选文件，每个文件不超过 256000 字节，最多补 4 条线索。这里没有完整的跨类类型解析或多跳数据流证明。

### 7.3 模型如何生成意见，为什么一次评审可能请求多次

**断点四**：[CodeReviewService.generateComments](../src/main/java/com/example/codereviewagent/service/CodeReviewService.java)。查看共享上下文、任务说明和这一次的补问目标。Spring AI 将请求交给 Ollama，项目使用 JSON 输出约束。以下是便于学习的候选格式示意，实际 REST 返回会再经过核验和渲染。

```json
{
  "items": [{
    "rule": "R2",
    "file": "src/PriceTable.java",
    "method": "show",
    "problem": "index 等于 prices.length 时数组访问越界",
    "advice": "恢复访问前的上界检查"
  }]
}
```

[ItemParser](../src/main/java/com/example/codereviewagent/service/ItemParser.java) 优先解析结构化结果，也兼容旧文本。[SupplementPolicy](../src/main/java/com/example/codereviewagent/service/SupplementPolicy.java) 帮助决定是否继续问。

- **主调用**扫描预算内的变更。首次得到空结果或调用失败时，可能再尝试一次。
- **按方法补问**优先处理有可疑形态但尚未覆盖的方法，每轮上限 6 个目标。
- **按规则补问**检查已涉及的方法是否遗漏另一类问题，每轮上限 4 个目标。例如同一方法可能同时有资源关闭和异常处理问题。

这些上限限制目标数。一次目标可能重试，实际请求次数以 [UsageTrace](../src/main/java/com/example/codereviewagent/model/UsageTrace.java) 记录为准。失败且没有返回用量的尝试还需结合服务日志查看。

### 7.4 核验、一致性检查与直接报告

**断点五**：[CommentVerifier.verify](../src/main/java/com/example/codereviewagent/service/CommentVerifier.java)。带着一条模型候选问四个问题。

1. 规则 ID 是否存在且已启用？
2. 声称的文件、方法和调用是否出现，彼此归属是否合理？
3. 仓库模式下，标识符能否在真实代码中找到，是否只出现在注释或字符串中？
4. 目标方法是否包含规则对应的代码形态？例如一条除零意见需要在对应范围找到除法或取模证据。

代码还会尝试纠正部分错标规则或错误位置，再进行校验和去重。程序发现确定性问题有两条路径。

- [CodeReviewService.deterministicFindings](../src/main/java/com/example/codereviewagent/service/CodeReviewService.java) 在适用条件下补充 R5 空 catch 和 R8 魔法值，生成的意见继续经过核验。
- [GuardChanges.scan](../src/main/java/com/example/codereviewagent/service/GuardChanges.java) 对比同一变更块里的新旧语句。示例中检查的是被删条件中的 `index` 与 `prices` 是否对应留下的 `prices[index]`。[ReviewReportAssembler](../src/main/java/com/example/codereviewagent/service/ReviewReportAssembler.java) 合并候选，根据配对证据完整度决定分区。缺少方法签名或剩余重载等证据时，可给出条件性提示。

**从候选到最终正文**。在 [CommentVerifier](../src/main/java/com/example/codereviewagent/service/CommentVerifier.java) 的 `changedArithmetic` 观察 R1、R3、R8 如何使用方法内的新增行和删除行。例如，修改取模结果的比较值并未改变除数，删除除数的判零守卫却可能引入风险。缺少逐行信息时会回到方法级判断。跨方法数据流仍可能超出检查范围。

对通过校验的模型候选，[EvidenceAdvice.refine](../src/main/java/com/example/codereviewagent/service/EvidenceAdvice.java) 核对文件和方法，解析方法声明，再按已识别的语法形态生成建议。遇到同名歧义、解析失败或未覆盖的形态时保留原文。可运行 [ReviewEvidenceTest](../src/test/java/com/example/codereviewagent/service/ReviewEvidenceTest.java) 查看正反例。

**断点六**：[AstLineResolver](../src/main/java/com/example/codereviewagent/service/AstLineResolver.java) 和 `ReviewController.archive`。仓库模式会尝试把方法定位为具体行号，再组装正文、用量和存档信息。没有足够信息时保留文件或方法层面的定位。调用结束后，观察任务状态和报告文件是否一致。

<a id="api"></a>
## 8. REST API 速查

<a id="business"></a>
### 可选的业务实测对照

在 Diff 和仓库模式下可以展开「核对业务实测结果」。两个接口均支持在原请求中同时添加 `contract`、`input`、`before`、`after` 四项字符串，每项 1 至 500 字符。前后输出相同时跳过对照，否则增加一次模型调用，结论写入报告，单独标注为待核对的业务线索。请先脱敏并确保复现环境一致。参见[请求示例和实验限制](../evidence/logic/README.md)。

| 字段 | 示例 |
| --- | --- |
| `contract` | 同币种按一倍汇率换算，应保留原金额 |
| `input` | GBP 2.33 转 GBP，汇率 1.00000 |
| `before` | GBP 2.33 |
| `after` | IllegalArgumentException |

请将四项放在与 `diff` 或 `repoPath` 同一层。任意字段缺失、为空白或超长会返回 HTTP 400。普通评审请省略全部四项。更换补丁后同步更新或清空实测字段，避免沿用上一次的数据。

[BusinessEvidence](../src/main/java/com/example/codereviewagent/service/BusinessEvidence.java) 对两份输出按文本排序，向模型提供约束、输入和匿名结果 A、B，再将选择映射回前后版本。常规代码评审和业务对照各自判断。接口不执行测试，也无法核实实测结果属于当前补丁。在 `reviewComments` 中查找「业务实测对照」。

| 状态 | 如何处理 |
| --- | --- |
| `REVIEW` | 模型认为旧输出更符合约束。复现输入并核对预期，再决定是否修复 |
| `CLEAR` | 模型倾向新输出，仅限当前输入，仍需阅读代码意见 |
| `UNCHANGED` | 两份输出完全相同，跳过额外模型调用，两者仍可能都错 |
| `UNCERTAIN` | 模型无法选择，需补充边界样本或人工判断 |
| `INVALID` | 对照调用或响应解析失败，常规评审结果仍可阅读 |

### 接口列表

默认前缀为 `http://127.0.0.1:8080/api/review`。服务启动后可打开 [Swagger UI](http://127.0.0.1:8080/swagger-ui.html) 试用，或读取 [OpenAPI JSON](http://127.0.0.1:8080/v3/api-docs)。以下 13 条路径共提供 14 个 HTTP 操作。请求体使用 UTF-8 JSON。

| 操作 | 参数或请求体 | 结果和注意事项 |
|---|---|---|
| POST `/diff` | `{"diff":"…"}` | 同步评审补丁，返回报告和用量 |
| POST `/repo` | `{"repoPath":"D:/work/shop"}` | 同步评审本地未暂存修改 |
| GET `/progress` | 可选 `?jobId=…` | 当前任务或最近结束的任务，含阶段、进度和状态 |
| POST `/cancel` | 可选 `?jobId=…` | `cancelRequested` 表示请求是否被接受 |
| GET `/reports` | 无 | 手动评审存档列表 |
| GET `/reports/{name}` | 以存档文件名替换占位符 | 下载 `review-report-*.json` 或 `eval-report-*.json` |
| POST `/eval` | 可选 `?group=…` | 执行评测，需模型在线 |
| GET `/evals` | 无 | 评测历史汇总 |
| POST `/history` | `{"repoPath":"D:/work/shop"}` | 查询片段变化和最近记录 |
| GET `/false-positives` | 无 | 人工标注和统计 |
| POST `/false-positives` | `ruleId`、`file`、`method`、`text`、`verdict` | `ok` 属实，`fp` 误报。正文不可为空，请显式填写判定 |
| DELETE `/false-positives/{key}` | 标注返回的 16 位小写十六进制键 | 撤销该条标注 |
| GET `/browse` | 可选 `?path=…` | 仅本机，浏览目录 |
| POST `/locate` | `{"name":"shop","entries":["src","pom.xml"]}` | 仅本机，按目录名和目录内容查候选路径 |

### 8.1 跟踪任务与取消

`/diff`、`/repo` 和 `/eval` 都会等待任务结束后才返回。在请求尚未完成时，另开终端查询状态。以下取消命令默认注释，先确认任务属于自己。

```powershell
$api = 'http://127.0.0.1:8080/api/review'
$job = Invoke-RestMethod "$api/progress"
$job | Select-Object jobId, status, stage, percent
# 仅在确认要取消这个 running 任务时执行下一行
# Invoke-RestMethod -Method Post -Uri "$api/cancel?jobId=$($job.jobId)"
```

取消在后续检查点生效。当前同步模型调用可能仍在运行，收到 `cancelRequested=true` 后应继续查看终态。客户端超时也可能留下运行中的服务端任务。遇到 HTTP 409，先查看响应中的 `activeJobId`。任务状态保存在内存中，长期查询请使用存档。

### 8.2 保存和读取结果

成功的手动请求通常包含 `jobId`、`reviewComments`、`tokenUsage`、`record` 和 `reportFile`。若存档失败，仍可能拿到正文和 `archiveError`。建议集成时分别检查 HTTP 状态、任务结果和存档状态。

```powershell
# 接上第 3 节的 $api 和 $result
if ($result.reportFile) {
    Invoke-RestMethod "$api/reports/$($result.reportFile)"
}
Invoke-RestMethod "$api/false-positives"
```

人工标注按规则、文件、方法和意见正文生成键。重复提交同一条不会增加条目数；改变判定会覆盖原判定。使用工作台原文即可避免手写文本导致同一问题生成多个键。

<a id="config"></a>
## 9. 配置、文件与数据边界

运行配置在 [application.yml](../src/main/resources/application.yml)，规则与路径过滤在 [rules.yml](../src/main/resources/rules.yml)。临时试验可用启动参数覆盖运行配置，无需改动仓库默认值。

| 配置 | 默认值 | 作用 |
|---|---|---|
| `server.address`、`server.port` | `127.0.0.1`、`8080` | 本机工作台与 API |
| `spring.ai.ollama.base-url` | `http://localhost:11434` | 模型服务地址 |
| `spring.ai.ollama.chat.model` | `qwen2.5-coder:7b` | 当前基线模型 |
| `spring.ai.ollama.chat.options.temperature` | `0.8` | 采样配置，同一输入可能产生不同意见 |
| `review.model.connect-timeout`、`review.model.read-timeout` | `5s`、`300s` | 单次模型连接与读取等待时间，整次评审可能包含多次请求 |
| `review.allowed-roots` | `${user.home}` | 仓库评审允许访问的根目录，多个目录用逗号分隔 |
| `review.report-dir` | `.` | 报告目录，相对启动工作目录 |
| `review.history-file` | `review-history.json` | 记录规则统计和可追踪的代码片段 |
| `review.false-positive-file` | `false-positives.json` | 人工判定记录 |
| `review.external-eval-manifest` | 未配置 | 外部评测清单路径，使用 external 组时需要 |

### 在独立目录做一次实验

先完成打包。下面的示例创建独立的输出目录并启用随仓库提供的外部清单。把 `D:/work` 改成实际存在、允许评审的父目录。新实例的工作台地址为 `http://127.0.0.1:8081/`。

```powershell
New-Item -ItemType Directory -Force -Path ./target/lab | Out-Null
java -jar target/code-review-agent-0.0.1-SNAPSHOT.jar `
    --server.port=8081 `
    "--review.allowed-roots=D:/work" `
    --review.report-dir=target/lab `
    --review.history-file=target/lab/history.json `
    --review.false-positive-file=target/lab/labels.json `
    --review.external-eval-manifest=evidence/defects4j-v3/cases.json
```

- **目录限制**。[PathGuard](../src/main/java/com/example/codereviewagent/service/PathGuard.java) 会解析真实路径。当前实现忽略无效根目录，最终为空时不再额外限制路径。请先确认目录存在，避免误以为拼错的配置仍能限制访问。
- **访问范围**。当前工具没有登录鉴权。保持回环监听，避免直接对外开放。关联方法线索和 Diff 会送到配置的模型端点。若改用远端地址，先确认代码外发权限。
- **数据留存**。报告可能包含路径、代码、意见和仓库信息。分享前先检查敏感内容。修改报告目录不会自动迁移历史与标注文件。`target` 适合试验，执行 Maven clean 时会清除其中的内容，长期资料请放到其他目录。
- **隔离效果**。单独的文件路径能隔离报告和标注。若两个实例都连接同一个 Ollama，它们仍会竞争本机算力。

<a id="rules"></a>
## 10. 规则体系与扩展方法

下面列的是常见检查点。配置表达规则意图，实际支持范围由提示词、规则签名和检测代码共同决定。P0、P1、P2 表示默认优先级，不能用来推断模型置信度。

| 规则 | 优先级 | 常见检查点 | 复核时问什么 |
|---|---|---|---|
| R1 运算符语义 | P0 | 条件赋值、整数先除后乘 | 用不能整除的输入，结果是否符合预期？ |
| R2 空值与边界 | P0 | 越界、删除判空、条件性拆箱 | 哪个输入能走到危险的访问？ |
| R3 除零 | P0 | 变量作除数或模数 | 进入这条路径前是否已排除零？ |
| R4 并发事务 | P0 | 共享状态和并发操作 | 多个线程能否同时改动同一状态？ |
| R5 异常处理 | P0 | 空 catch、吞掉异常 | 调用方如何知道操作失败？ |
| R6 资源释放 | P0 | 流、连接和语句对象未关闭 | 异常路径也能释放吗？谁拥有资源？ |
| R7 注入与敏感信息 | P0 | SQL 拼接、硬编码密钥 | 数据来源和传递方式是什么？ |
| R8 可维护性 | P2 | 无解释的数字比较 | 数值是否表达应命名的业务状态？ |
| R9 性能 | P1 | 循环重复编译正则等 | 操作是否位于高频路径，能否移出循环？ |

### 只调整已有规则

编辑 `review-rules` 下的相应字段，保留原有 `rules` 列表和需要的路径。以下是局部示意，直接覆盖整个文件会丢失其他规则。

```yaml
review-rules:
  disabled: [R8]
  ignore-paths:
    - "**/target/**"
    - "**/generated/**"
    - "**/vendor/**"
```

[RuleCatalog](../src/main/java/com/example/codereviewagent/service/RuleCatalog.java) 在初始化时从 classpath 加载规则。修改后重新启动，使用 JAR 时先重新打包。路径过滤会排除整个文件，优先排除能确定为生成物的目录。

### 开发一条新规则

1. 收集两个最小示例，一个确实有问题，一个只有相似外观。明确触发条件、风险和正确修复方式。
2. 在 `rules.yml` 中定义唯一 ID、类别、严重度、名称、简短提示 `hint` 与说明 `check`。检查提示词能否引导模型给出具体证据。
3. 在 `CommentVerifier` 查看 `SIGNATURES` 和相关判断。为新规则写能验证的代码形态，考虑相邻方法同名、字符串、注释以及已有保护。
4. 若要参与补问，核对 `SupplementPolicy` 和可疑度权重。需要程序直接报告时，明确其证据、启用条件、分区、来源和去重逻辑。
5. 补充规则、解析、报告、前端展示与评分测试。用独立样本观察漏报与误报，保留改动前后的输入和报告。只在 YAML 中登记一个 ID，无法自动获得相应的 Java 检测能力。

<a id="lab"></a>
## 11. 三个动手实验

三个练习都可先读测试再运行，避免等待模型。使用 PowerShell 时把带逗号的 Maven 参数整体放在引号中。

### 实验 A：确认保护条件属于同一个对象

打开 [GuardChangesTest](../src/test/java/com/example/codereviewagent/service/GuardChangesTest.java)，看 `matchesGuardToTheExactAccess`。保留被删除的 `i < rows.length`，把留下的 `rows[i]` 改成 `rows[j]`。原条件无法证明 `j` 受过保护，这条确定性检测应停止报告。再看外层已经判空的对照测试，理解重复保护为何容易误报。

```powershell
.\mvnw.cmd "-Dtest=GuardChangesTest,BoundaryRegressionTest" test
```

### 实验 B：验证模型说对文件但说错方法

阅读 [CommentVerifierTest](../src/test/java/com/example/codereviewagent/service/CommentVerifierTest.java) 和 [RetargetSafetyTest](../src/test/java/com/example/codereviewagent/service/RetargetSafetyTest.java)。构造同一文件内的两个方法，一个含风险，另一个只是名称相似。保持意见正文不变，仅替换方法名。观察拒绝理由，再检查在什么条件下程序才允许更正位置。

```powershell
.\mvnw.cmd "-Dtest=CommentVerifierTest,RetargetSafetyTest,MethodBodiesEnrichTest" test
```

### 实验 C：验证跨方法上下文与评分边界

先查看 `GuardChangesTest.callerContextIsBoundedAndSkipsAmbiguousOverloads`。它在临时目录创建 Java 文件，加入同名同参数个数的重载后，原本唯一的调用关系就不再可靠。再读 [EvalServiceTest](../src/test/java/com/example/codereviewagent/service/EvalServiceTest.java)，观察同一位置的意见在不同分区如何计分。

```powershell
.\mvnw.cmd "-Dtest=GuardChangesTest,EvalServiceTest,EvalReproducibilityTest" test
.\mvnw.cmd test
```

完整测试运行在项目自身的测试与夹具上。执行后检查 `BUILD SUCCESS`、失败数和 `target/surefire-reports/`。如果准备提交代码，可再运行 `.\mvnw.cmd -DskipTests package` 验证打包。

<a id="eval"></a>
## 12. 如何评测，以及怎样避免读错数字

### 12.1 三种不同的验证

| 你想确认的事 | 做法 | 需要模型吗 |
|---|---|---|
| 修改是否破坏程序行为 | 运行 Maven 测试 | 不需要 |
| 当前版本能否发现有标准位置的变更 | 运行内置或外部评测 API | 需要 |
| 已存档外部报告的数字能否重新算出 | 运行 `compare.py` | 不需要，需 Python 3.9+ |

内置题目索引在 [eval/cases/index.txt](../src/main/resources/eval/cases/index.txt)。`stress` 有 2 个用例，`real-repo` 有 3 个，`hold-out` 有 3 个。每个目录包含补丁和期望位置，例如 [运费变更](../src/main/resources/eval/cases/h01-freight-quote/diff.txt) 与 [对应答案](../src/main/resources/eval/cases/h01-freight-quote/expected.txt)。答案以 `规则 ID | 文件 | 方法` 组织。新建开发用例时请单独登记，避免把用于调试的内容混进冻结的留出组。

使用第 9 节的 8081 实例，在另一个终端按需逐条执行。

```powershell
$api = 'http://127.0.0.1:8081/api/review'
# 仅跑内置留出组
Invoke-RestMethod -Method Post -Uri "$api/eval?group=hold-out" -TimeoutSec 3600
# 跑全部内置组
Invoke-RestMethod -Method Post -Uri "$api/eval" -TimeoutSec 7200
# 运行服务器配置的外部清单
Invoke-RestMethod -Method Post -Uri "$api/eval?group=external" -TimeoutSec 7200
```

完整内置评测写入 `eval-report-*.json`，分组评测写入 `eval-group-<组名>-*.json`。分组文件直接到报告目录读取。外部清单中已经包含 Diff 和来源信息，评测调用不会为每个样本克隆仓库或运行上游测试。内置 `hold-out` 和外部证据中的 `holdout` 指向两批不同数据。

### 12.2 位置和内容要分别统计

| 指标 | 如何计算 | 回答的问题 |
|---|---|---|
| 严格位置召回率 | 已核实区匹配到的期望位置数 ÷ 期望位置数 | 已知目标有多少被准确定位？ |
| 位置精确率 | 严格位置命中数 ÷ 已核实意见数 | 已核实区有多少意见对上了答案表？ |
| 内容准确率 | 属实意见数 ÷（属实意见数 + 错误意见数） | 能判定的意见中，有多少把问题和建议都说对？ |
| 已知缺陷语义召回率 | 被正确意见解释的已知缺陷数 ÷ 冻结的已知缺陷数 | 实际解释了多少个不同的缺陷？ |
| 修复对照误报占比 | 出现错误意见的修复对照数 ÷ 修复对照总数 | 正确修复有多常被错误质疑？ |

例如，系统正确指出 `show` 存在 R2，却只建议检查 `prices != null`。位置可能命中，内容仍然错误。反过来，缺少完整方法签名的提示若能正确解释问题，经过语义核对后可以计入语义召回。被拒绝的意见不计入展示内容准确率。多个意见命中同一个缺陷，语义召回只算一次。

工作台按用户标注统计内容准确率。外部评测另有逐条判定，允许登记证据不足，并要求报告标注覆盖情况。没有可判定意见时不能声称准确率为 100%。

当前版本的[两轮复测](quality.md)分别统计定位、正文、修复样本误报和业务对照。评测页面不会自动给出逐条语义判定。原留出组已经参与调试，后续应作为回归集使用。

### 12.3 复算仓库附带的外部证据

```powershell
python -B evidence/defects4j-v3/compare.py
```

[对比脚本](../evidence/defects4j-v3/compare.py) 读取已保存的报告与判定，检查清单、题集、模型设置和评分版本。它不会发起新评审。打开 [分组结果](../evidence/defects4j-v3/comparison.json)，先看 `final.all`，再看 `final.holdout`。

| 归档结果 | 全部外部样本 | 原留出仓库 jsoup、Gson |
|---|---:|---:|
| 缺陷样本 + 修复对照 | 8 + 8 | 4 + 4 |
| 语义召回 | 7/8 | 4/4 |
| 严格位置命中 | 3/8 | 1/4 |
| 内容准确率 | 7/7 | 4/4 |
| 有误报的修复对照 | 0/8 | 0/4 |

这份报告中 7 条展示意见均来自确定性检查，其中 4 条位于待核实区。漏报的是 Commons Lang 的码点读取问题。原留出仓库已用于调试，样本集中在 R2，语义判定没有第三方独立盲审。这组数字只能描述归档运行。模型自身发现能力、完整仓库上下文的增益和新仓库泛化仍要单独测量。

如需评估一次新运行，请保留新报告，在 [语义评测工具](../scripts/semantic_eval.py) 中为它生成新的意见包，再独立核对问题、原因和建议。先用 `python scripts/semantic_eval.py --help` 查看命令。复用旧标签会造成报告与判定标识不一致。完整步骤见 [外部评测说明](../evidence/defects4j-v3/README.md) 和 [项目评测协议](evaluation.md)。

<a id="trouble"></a>
## 13. 常见故障排查

| 现象 | 优先检查 | 处理方法 |
|---|---|---|
| Java 命令正常，编译仍失败 | `.\mvnw.cmd -v` 的 Java home | 将当前终端的 `JAVA_HOME` 指向 JDK 17，确认 `javac` 可用 |
| 一键启动提示 Maven 不存在 | `mvn -v` | 改用 Wrapper 手动启动，或安装全局 Maven |
| 网页打开了，评审没有有效输出 | Ollama 模型列表、服务日志中的 `[llm]` | 检查 11434、模型完整名称和内存占用。先用小补丁复测 |
| 网页按钮请求失败 | 地址栏是否是 `file://` | 使用服务提供的 HTTP 地址，并确认端口 |
| HTTP 400 | 响应中的 `error` | 检查 `diff`、`repoPath`、允许目录、分组名称和清单配置 |
| HTTP 409 | `/progress` 与 `activeJobId` | 等待当前任务结束，或只取消自己确认过的任务 |
| 仓库有改动，报告却没有内容 | `git status --short`、`git diff`、`git diff --cached` | 区分未跟踪、已暂存和未暂存。检查忽略列表和截断提示 |
| 没有行号或只有待核实意见 | 文件是否完整，方法是否重载 | 用仓库模式或补充上下文，例如 `git diff -U12`；再次确认未超预算 |
| 评审有正文但没有存档 | `archiveError`、启动工作目录 | 检查报告目录权限和磁盘空间。分组评测请直接查看目录 |
| 结果与历史截图不一致 | 模型、温度、输入、提示词指纹、题集版本 | 区分重新采样与离线复算，比较相同口径的多轮结果 |

## 14. 第一次贡献前的自检

- [ ] 用最小补丁展示问题，写清输入、实际行为和期望行为。
- [ ] 加一个应命中的例子和一个应保持安静的对照。跨方法问题再加同名、重载或片段缺失情况。
- [ ] 改动提示词或解析逻辑时，同时检查报告分区、意见来源、补问次数及 token 用量。
- [ ] 跑完单元测试并确认能打包。涉及模型效果的变更另外做实测，记录未覆盖部分。
- [ ] 检查 `git status --short`，避免提交个人标注、临时报告、绝对路径或包含私有代码的日志。

可从 [项目首页](../README.md) 进入评测记录和开发文档。准备深入实现时，建议从第 3 节同一个小补丁出发，沿第 7 节的六个断点逐步观察数据如何变化。
