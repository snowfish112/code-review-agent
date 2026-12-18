# Hold-out 留出集记录（2026-12-17）

> 目的：补上评测体系里最后一块诚实性缺口——**从没见过的新题还能不能评对**。
> 结论先行：3 卷 / 18 雷，N=3 实弹**严格召回三轮全满 18/18**，位置精确率均值 **0.949**（1.000 / 0.947 / 0.900），共 3 条误报、1 条被门拒、0 条漏报。
> **但这个 1.000 有明确上限**：题目是同一作者按同一套规则造的规范形态，不是外部无偏考试；它证明「没见过的具体写法认得出来」，不证明「自然复杂代码上的内容正确」。详见「诚实解读」。

## 1. 为什么造、怎么造

`[stress]` 与 `[real-repo]` 两组的问题在 `index.txt` 里已经写明：c07/c08 的形态签名照着题调，出题人与阅卷人同源。此前给的补法是**造一份没参与过规则设计的新题，冻结，只跑一次/取 N 轮均值，不计分好坏都如实写**。

本次选择以「新业务域 + 新命名 + 新写法」构造三卷，并刻意与旧题错开：

| 组 | 用例 | 业务域 | 形态 | 雷 | 埋雷方法（规则） | 干净对照 / 中性方法 |
|---|---|---|---|---|---|---|
| `[hold-out]` | `h01-freight-quote` | 物流运费 | 新增方法（纯 `+`） | 7 | `quote`(R1 整数截断) · `heaviest`(R2 空集合 get(0)) · `insuranceFee`(R8 魔法值) · `findByTracking`(R7 SQL 拼接 + R6 资源泄漏) · `updateStatus`(R5 空 catch，try-with-resources 正确) · `extractCodes`(R9 循环内编译正则) | `quoteSafe`、`describe`、`findByTrackingSafe`、`extractCodesFast` |
| `[hold-out]` | `h02-insurance-claim` | 保险理赔 | 新增方法（纯 `+`） | 5 | `dailyAllowance`(R3 除数为变量无守卫) · `approve`(R4 新线程 read-modify-write 无同步) · `loadPolicy`(R6 BufferedReader/FileReader 未关) · `logAudit`(R5 空 catch) · `signClaim`(R7 硬编码 secret) | `dailyAllowanceSafe`、`approveSafely`（synchronized 方法）、`loadPolicySafe`、`signClaimFromEnv` |
| `[hold-out]` | `h03-hotel-booking` | 酒店预订 | 改坏已有方法（PR 有删有增，-U10 保证方法完整可切） | 6 | `confirm`(R1 `==` 误写为 `=`) · `firstRoom`(R2 删掉空集合守卫) · `discountPercent`(R8 常量改回字面量) · `readGatewayConfig`(R6 Scanner 未关) · `parseAmount`(R5 空 catch) · `totalLines`(R9 循环内 Files.readAllLines) | `confirmedNights`、`gatewayVersion`、`readRule` |

说明：

- **覆盖**：R1~R9 九条规则在 hold-out 内部全部至少命中一次；单方法双雷只有 h01 的 `findByTracking`（R7+R6），其余一方法一雷。
- **误报可显影**：每卷都带「形似但无病」的干净对照（如 `quoteSafe` vs `quote`、`findByTrackingSafe` vs `findByTracking`、`parseAmount` 改坏前 vs 后）。
- **题面自检**（离线、不调模型）：`EvalCaseIntegrityTest` 新增三条门禁——
  1. 18 条埋雷的方法体都能被 `MethodBodies` 切出，且各自满足规则形态签名；
  2. 干净/中性方法不会被确定性直报（R5/R8）误伤（误报必须是模型真错，不是题面自带）；
  3. **冻结指纹**：三卷的 `diff.txt + expected.txt` SHA-256 前 16 位写进测试，任何改动直接变红。

## 2. 冻结指纹（测试锁定）

| 用例 | 指纹 |
|---|---|
| `h01-freight-quote` | `82de462ec2c6667f` |
| `h02-insurance-claim` | `b40c1ed10fb89c54` |
| `h03-hotel-booking` | `69c6fe432685ac68` |

> 改题 = 改指纹 = 测试红。要改先承认这一卷不再是 hold-out（已看过分数再调就是过拟合），必须另造新卷。

题目内容通过 SHA-256 指纹冻结，可检测未记录的变化。留出用例未参与先前规则设计，作者与规则设计仍同源。复现依赖代码、模型、参数、提示词和题集版本，采样结果允许波动。外部泛化能力需要外部仓库和独立评定验证。

## 3. 实跑：N=3（隔离实例 8092，主数据零污染）

- 模型：`qwen2.5-coder:7b`，temperature 0.8，promptHash `0647546a30cc29f8`，caseSetVersion `e3150858bf7785a0`
- 入口：`POST /api/review/eval?group=hold-out`（按分组单跑，落 `eval-group-hold-out-*.json`，不写 `eval-report-*`，不进入趋势页整轮均值）
- 隔离配置：`--review.report-dir=target/holdout-reports` + 独立 history / false-positive 文件；验证后 8092 已停

| 轮次 | 严格召回 | 位置精确率 | 误报 | 被拒 | 耗时 | 模型调用 | token（prompt + completion） | 证据文件 |
|---|---|---|---|---|---|---|---|---|
| 1 | 18/18 (1.000) | 1.000 | 0 | 0 | 405.3s | 15 | 12336（10935+1401） | [eval-group-hold-out-2026-12-17T05-32-07-269161300Z.json](eval-group-hold-out-2026-12-17T05-32-07-269161300Z.json) |
| 2 | 18/18 (1.000) | 0.947 | 1 | 1 | 237.9s | 17 | 13713（11992+1721） | [eval-group-hold-out-2026-12-17T05-36-05-342667600Z.json](eval-group-hold-out-2026-12-17T05-36-05-342667600Z.json) |
| 3 | 18/18 (1.000) | 0.900 | 2 | 0 | 192.3s | 13 | 11321（9864+1457） | [eval-group-hold-out-2026-12-17T05-39-17-827137500Z.json](eval-group-hold-out-2026-12-17T05-39-17-827137500Z.json) |
| **均值** | **18/18 全满** | **0.949**（最差 0.900） | 1.0/轮 | — | 278.5s | 15 | ≈12457 | — |

逐用例（三轮均同）：

| 用例 | 轮 1 | 轮 2 | 轮 3 |
|---|---|---|---|
| `h01-freight-quote` | 7/7，fp 0 | 7/7，fp 1，拒 1 | 7/7，fp 1 |
| `h02-insurance-claim` | 5/5，fp 0 | 5/5，fp 0 | 5/5，fp 0 |
| `h03-hotel-booking` | 6/6，fp 0 | 6/6，fp 0 | 6/6，fp 1 |

**软召回 / 部分命中三轮均为 0**：18 个雷没有一个是「报在 △ 区」或「规则文件对、方法漂移」的。

## 4. 3 条误报与 1 条被拒（诚实细节）

| 轮次·用例 | 意见（√ 区多余项） | 判读 |
|---|---|---|
| 轮 2 · h01 | `[R3] 文件:FreightCalculator.java 方法:quote ｜ 远程费用未定义 ｜ 确保 REMOTE_SURCHARGE 已定义且不为 0` | 报告 Header 写明「规则定向补问 [quote·R3]」：`quote` 里 `... / STEP_GRAM` 的除数是**常量标识符**，签名把它当变量，系统主动逼模型补了一条 R3，模型只能硬编「远程费用未定义」 |
| 轮 3 · h01 | `[R3] 文件:FreightCalculator.java 方法:quote ｜ 除数为 0 ｜ 检查是否需要额外的除法操作，并确保除数不为 0` | 同一机制，第二次复现 |
| 轮 3 · h03 | `[R2] 文件:BookingService.java 方法:confirm ｜ 没有检查 booking 是否为 null` | 真·语义边界（参数约定非 null 要不要判空），与旧题 `R2` 泛化误报同族 |
| 轮 2 · h01（被拒 1 条） | `[R5] 文件:FreightCalculator.java 方法:updateStatus ｜ 空 catch` | 方法属于 `WaybillDao.java`，被确定性门以「方法归属不符」拒掉——**门在正常工作** |

**另一个必须写下的细节**：位置命中不等于正文说对，54 条命中实例里至少 3 条正文是错的：

| 轮次·用例 | 命中项 | 正文（错在哪） |
|---|---|---|
| 轮 1 · h01 | `R1@quote` | 「使用了 `=` 而不是 `==` 进行比较｜将 `=` 改为 `==`」——`quote` 根本没有条件赋值，真雷是整数截断 |
| 轮 1 · h03 | `R1@confirm` | 问题描述对了（`=` 误用），建议写成「将 `==` 改为 `!=`」——方向反了，正确是 `=` → `==` |
| 轮 3 · h01 | `R1@quote` | 「SQL 注入风险，使用字符串拼接查询条件｜改用 PreparedStatement」——把别的方法的结论贴到 `quote` 上 |

它们规则/文件/方法三要素全对，按口径照样算命中。这是「位置精确率 ≠ 内容准确率」在 hold-out 上的复现，也说明 18/18 不能读成「18 条建议全对」。

## 5. 历史指标与实验边界

**能说明**：

1. 规则表 + 形态门 + 补问 + 确定性直报这套机制，对**没见过的具体写法**依然能认出来：三卷的 13 个非直报雷全部由模型在`已核实`区命中，且没有一个是软命中。
2. 精度在没有针对 hold-out 调过任何参数的情况下，仍落在旧题同一量级（0.90~1.00）；3 条误报都指向已知薄弱点（常量除数被 R3 签名当变量、R2 参数约定），不是门失控。
3. 失败模式是**可诊断的**：误报集中在 R3@quote 的定向补问链路与 R2 语义边界，而不是随机漂移。

**不能说明**：

1. **同作者偏置**：三卷仍由同一作者按同一套 9 条规则写成，「出题人知道规则表」无法消除。它是一份「没见过的题」，不是「独立第三方出的题」。真正无偏要拿外部仓库的真实 diff + 独立第三方判分（本项目不做人工标注，只按位置口径记分）。
2. **形态偏规范**：18 雷都是单一规则、教科书式 bug（赋值误用、空 catch、SQL 拼接、循环编译正则…）。真实代码里的 bug 往往跨方法、语义含糊、一个方法叠多种味道，召回不会这么整齐。
3. **意见来源**：18 个预埋点中，5 个属于确定性直报规则范围。按每份 JSON 的逐用例「确定性规则直报」报告行求和，三轮实际直报命中分别是 3、4、4，模型命中分别是 15、14、14。原始报告的提交号为 `831de67d3e48`。
4. **只测找到没找到，不测说没说对**：报告仍是位置口径；内容准确率依然是 `—`（已明确不做人工标注，见 README「还没收口的」）。

## 6. 冻结期内的纪律与后续

- **本次不改任何东西**：已经看到分数，此时若回去改 `rules.yml`/提示词/判定代码再跑同一份 hold-out，它就变成开发集。这轮结果作为「改进前基线」存档。
- **后续如果改**：例如修「常量除数被 R3 签名误当变量」或调整 R3 定向补问的准入条件，改完可以重跑本组看变化（作为回归参考），但那时的分数**不再算 hold-out 成绩**；要重新宣称 hold-out 表现，必须另造新一批题（建议届时换外部真实仓库，至少 3 卷 / 15+ 雷）。
- **运行方式**：`POST /api/review/eval?group=hold-out`；结果写 `eval-group-hold-out-*.json`，不写 `eval-report-*`，不影响趋势页整轮均值。三份实跑结果已从 `target/holdout-reports/` 复制到本目录留存，并在 `.gitignore` 中放行、随仓库提交。


历史报告（上表三份 `eval-group-hold-out-*.json`）保留原始字节：当时未记录工作区状态、请求参数与逐条结构化评分，也未区分严格字段命中与兼容回退。用当前 `location-fields-v2` 口径对三份历史报告离线重评，指标与上表一致（三轮 18/18，位置精确率 1.000 / 0.947 / 0.900，误报 0 / 1 / 2，被拒 0 / 1 / 0），54 条命中全部为严格字段命中、无兼容回退。后续报告才写入 `workingTreeStatus`、`requestOptions`、`scoringVersion`、`itemScores` 及逐次调用的估算偏差字段。

核心评价指标为严格召回、位置精确率、确定性校验拒绝占比（疑似幻觉拦截率，下界）及 Token 消耗。诊断统计为 softHits、partialHits、falsePositives、rejected。运行统计为耗时、模型调用次数及 Diff 行数。辅助反馈为基于方法体变化的采纳推断（Outdated Rate）。内容准确率未测。被拒绝的意见不一定都是幻觉，通过校验的意见也不一定语义正确。


## 整改验证轮

本地 `qwen2.5-coder:7b` 完成一次隔离验证。严格召回 18/18，位置精确率 0.947，模型命中 14 条，确定性直报命中 4 条，拒绝 0 条。18 次调用的实际 prompt 最高为 1,783 token，prompt 加输出最高为 1,835 token。估算比实际 prompt 高 130–272 token，本轮未触及 4,096 token 窗口，保留现有预算余量。该样本覆盖三组 Hold-out，压力组的窗口上界仍需单独验证。

本轮报告保留一条 `R3@quote` 误报。随后的离线回归用同一份 Diff 和意见复验，缺少 `STEP_GRAM` 声明时将该意见归入未核实。

[整改验证轮 JSON](eval-group-hold-out-2026-12-17T07-21-09-694208900Z.json)（已从 `target/rectification-live/` 复制到本目录留存，并在 `.gitignore` 中放行、随仓库提交；该轮运行早于 Git 仓库初始化，因此 `gitCommit` / `workingTreeStatus` 为 `unknown`，后续报告记录实际提交号）
