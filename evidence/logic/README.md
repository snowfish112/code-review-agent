# 业务评审与 AI 消融实验

当前版本通过 Diff 和仓库评审接收业务实测值。仅提交代码时运行常规评审。查看[当前版本两轮结果](../../docs/quality.md#business)和[接口字段与返回状态](../../docs/guide.md#business)。

下面的请求适用于当前版本。其后的三模式对比来自历史实验，记录了为什么保留实测输出对照、移除独立代码比较和交换复核。

<a id="example"></a>
## 复现一次评审

启动 [Java 17 和 Ollama 服务](../../docs/guide.md#start)。在网页的 Diff 或仓库模式下展开「核对业务实测结果」，或从仓库根目录用 PowerShell 发送下列请求。

```powershell
$cases = Get-Content evidence/logic/cases.json -Raw -Encoding UTF8 | ConvertFrom-Json
$case = $cases | Where-Object { $_.id -eq "conversion" }
$probe = (Get-Content evidence/logic/probes.json -Raw -Encoding UTF8 | ConvertFrom-Json).conversion
$body = @{
  diff = $case.regression
  contract = $case.contract
  input = $probe.input
  before = $probe.fixed
  after = $probe.buggy
} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8080/api/review/diff -ContentType "application/json; charset=utf-8" -Body ([Text.Encoding]::UTF8.GetBytes($body))
```

本例用反向补丁重新引入缺陷。同币种按 1.00000 换算，旧行为返回 GBP 2.33，新行为抛出 IllegalArgumentException。将补丁改为 `$case.control` 并交换前后输出，可检查模型会不会错误建议撤销修复。

- 四个字段每项最多 500 字符，必须同时提供或全部省略。仅使用脱敏数据。服务不会执行提交的代码，也无法核验数据与版本是否对应。
- 在 `reviewComments` 中，`REVIEW` 表示疑似回归，`CLEAR` 仅表示模型更认可修改后结果，`UNCHANGED` 表示输出相同，`UNCERTAIN` 表示模型弃权，`INVALID` 表示对照失败。后两者都需要人工复核。对照结果不改变常规评审的定位和评分。
- 当前[业务对照实现](../../src/main/java/com/example/codereviewagent/service/BusinessEvidence.java)保留单次匿名输出选择。独立接口、匿名版本代码比较和交换复核已经移除。下表仅用于解释历史数据。

## 历史实验如何隔离 AI 的贡献

同一输入分别调用三个模式。顺序用固定种子打乱，交替反转模式顺序。每次模型请求独立执行。模型为本机 Ollama 的 `qwen2.5-coder:7b`，本机模型标识前缀 `dae161e27b0e`，CPU 推理，温度 0、种子 42、上下文 4096、最多生成 320 token。即使温度为零，不同调用的答案也可能变化。

| 模式 | 实际执行 |
| --- | --- |
| RULES | 项目已有 R2 保护条件回归、R5 空 catch、R8 魔法值直报。不解释自然语言，未引入针对这些业务样本的规则。 |
| AI | 不调用上述规则。无实测时比较两段匿名代码。有实测时模型只收到业务约束、输入和按文本排序的两个输出，选择符合约束的输出或弃权。 |
| HYBRID | 先跑相同规则。确定的 R2 风险直接提示并跳过模型，可能漏掉同一片段的其他风险。其余情况保留规则意见并运行模型，拦截实际与期望相同的推断。 |



## 样本及判定

[固定清单](cases.json)包含提交号、方法正反向补丁、约束、触发测试索引和判定依据。反向补丁引入一个已知缺陷，正向补丁作为修复对照。每对最多贡献一次召回。涉及同一格式化方法的多个错误按一个提交计。样本含修复线索，不能代表未见过的自然 PR。

- 开发组取自 [Joda-Money](https://github.com/JodaOrg/joda-money)。覆盖同币种等值换算、负金额本地化符号、三位小数分组。
- 初始留出组取自 [ThreeTen-Extra](https://github.com/ThreeTen/threeten-extra)。覆盖 ISO 周跨年、含负分量但净时长为正的日期范围、最大时刻的空区间。首次代码比较结束后已查看结果，后续实测辅助实验是复测。选择样本时已阅读上游测试，没有独立盲评。
- 两对旧回归样本来自 [Defects4J CSV 4 和 jsoup 8](../defects4j-v3/README.md)。它们只参与无实测实验。旧 ID 中的 holdout 不计入本实验的日期留出组。

判断由 Codex 对照补丁、上游测试及实测记录完成，未经独立人员复核。触发条件、行为与修复方向都合理才计命中。把结果说反、建议撤销正确修复、仅说对位置均判错。实测模式按是否选对满足约束的行为判定。内容准确率按正确展示意见除以可判定展示意见计算，无意见时不定义。误报对照按至少出现一条错误意见的修复样本计。错误意见还包括在缺陷侧给出的错误分析。两种统计分母不同。

## 历史消融结果

### 仅提供代码与约束

[完整 48 次请求](final.jsonl) · [逐条判定](final-labels.json)

| 范围 | 模式 | 召回 | 内容准确率 | 错误意见 | 误报对照 | 调用次数 |
| --- | --- | --- | --- | ---: | --- | ---: |
| 六对业务 | RULES | 0/6 | 无意见 | 0 | 0/6 | 0 |
| 六对业务 | AI | 0/6 | 0/4 | 4 | 3/6 | 12 |
| 六对业务 | HYBRID | 0/6 | 0/3 | 3 | 2/6 | 12 |
| 含两对旧回归 | RULES | 2/8 | 2/2 | 0 | 0/8 | 0 |
| 含两对旧回归 | AI | 1/8 | 1/6 | 5 | 3/8 | 16 |
| 含两对旧回归 | HYBRID | 2/8 | 2/5 | 3 | 2/8 | 14 |

在相同的五对开发与旧回归样本上，[直接合并](baseline.jsonl) → [标注增删行并拦截矛盾](pilot.jsonl) → 匿名比较，组合模式的误报对照依次为 5/5、4/5、1/5，召回始终为 2/5。历史两版仅保留运行与[基线判定](baseline-labels.json)、[中间判定](pilot-labels.json)，当前代码不提供旧策略开关。初始日期留出组组合模式召回 0/3，内容准确率 0/2，误报对照 1/3。

### 额外提供同一输入的两份实测输出

[最终 JAR 的 36 次请求](release.jsonl) · [逐条判定](release-labels.json) · [执行记录](probes.json)

| 模式 | 召回 | 内容准确率 | 误报对照 | 调用 | HTTP 总耗时 |
| --- | --- | --- | --- | ---: | ---: |
| RULES | 0/6 | 无意见 | 0/6 | 0 | 0.74 秒 |
| AI | 4/6 | 4/5 | 1/6 | 12 | 13.53 秒 |
| HYBRID | 4/6 | 4/5 | 1/6 | 12 | 16.36 秒 |

组合相对纯规则新增四个命中和一条错误意见。相对纯 AI 没有新增命中。金额组 3/3，日期组复测召回 1/3、准确率 1/2、误报对照 1/3。两个方向共用同一组匿名选项，选错一次可能同时表现为漏报和修复误报。总耗时包含 HTTP，不含启动、编译上游代码和选取输入。模型缓存和机器负载会影响时间。

| 用例 | 缺陷版本 | 修复版本 | 组合判定 |
| --- | --- | --- | --- |
| 等值换算 | IllegalArgumentException | GBP 2.33 | 正确 |
| 自定义负号 | `-234.56` | `~234.56` | 正确 |
| BHD 小数分组 | `6,345,345.735,` | `6,345,345.735` | 正确 |
| 净增十一个月 | DateTimeException | 2020-01-01/2020-12-01 | 正确 |
| ISO 2015-W53 周五 | DateTimeException | 2016-01-01 | 弃权，漏报 |
| 空区间包含最大时刻 | true | false | 选反，漏报并误报 |

最初的 JPY 2345 默认格式在两个版本都输出 2,345，未触发问题。实测评审前改用同一上游提交中的 BHD 测试。输入经过人工选取，程序已知道两份输出存在差异。应把结果理解为在给定触发输入条件下的选择能力。仅靠文本差异也能标出所有变化，但无法区分修复与回归。

[首次实测](observed.jsonl)与[交换输出复核](checked.jsonl)均命中 4/6，误报对照 1/6。复核仅对初步告警追加一次模型请求，要求交换位置后仍选择同一个输出。调用从 12 增至 17，未改善判定，已移除该策略。

## 复算与再运行

在项目根目录执行。归档复算不调用模型。核对脚本检查文件摘要、模式完整性、重复记录、实测输入输出、逐条判定覆盖和规则一致性。重新运行的意见需要重新判读，不能直接沿用旧判定。

```bash
python -B scripts/score_logic.py
python -B scripts/review_business.py target/code-run.jsonl
python -B scripts/review_business.py target/observed-run.jsonl --observed
```

后两项使用当前统一评审接口分别收集普通评审和附实测值评审的原始报告，不复现已退役的三模式接口。需要启动服务和模型，默认端口 8080，可用 `--port` 覆盖。输出路径须尚不存在。第一次命令输出的 `final` 是代码比较轮，`release` 是历史带实测输出轮。两者对应不同输入条件。

**可选的上游验证**需要本机可信的两份完整 Git 克隆、Python 3.9+ 和指向 JDK 17 的 JAVA_HOME。第二个脚本会在临时目录编译和执行清单指定的第三方 Java 代码，请在隔离环境运行。它禁用注解处理，不运行上游构建脚本，用编译期注解占位，执行手写的小程序而非完整上游测试套件。Web 服务不运行这些脚本。

```bash
python -B scripts/verify_logic_sources.py /path/to/joda-money /path/to/threeten-extra
python -B scripts/logic_probes.py /path/to/joda-money /path/to/threeten-extra target/new-probes.json
```

业务补丁截取自两份上游项目，已按方法裁剪和反向构造。Joda-Money 原作者 Stephen Colebourne，见 [Apache 2.0 许可](LICENSE-joda-money.txt)。ThreeTen-Extra 原作者 Stephen Colebourne 与 Michael Nascimento Santos，见 [BSD 许可](LICENSE-threeten-extra.txt)。
