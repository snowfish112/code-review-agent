# 外部评测与语义判定

[Defects4J 四仓库基准与原始证据](../evidence/defects4j-v3/README.md) 收录 8 个有外部触发测试支持的缺陷、8 个修复后对照、按仓库留出的结果及逐条语义判定。

现有样本已用于调试。[当前构建的两轮复测](quality.md)用于检查回归和稳定性。下面说明如何另建独立测试集，文末保留早期探索记录。

## 建立独立测试集

独立出题人选取未参与规则调试的真实仓库变更，记录仓库地址、完整 base/head 提交号、该范围的 unified diff，以及有证据支持的规则和位置。保留无问题对照，并将出题清单冻结在模型运行前。提供本地 JSON 数组，元素结构如下。

```json
{
  "name": "project-change",
  "repository": "repository URL",
  "baseCommit": "full base hash",
  "headCommit": "full head hash",
  "diff": "unified diff text",
  "expectations": [{"ruleId": "R2", "file": "src/Example.java", "method": "load"}]
}
```

通过 `--review.external-eval-manifest=<文件路径>` 配置服务，然后调用 `POST /api/review/eval?group=external`。外部清单仅由服务端配置提供，外部组报告带仓库来源和原始 Diff，并与内置题集分开存档。

```bash
python scripts/semantic_eval.py export eval-group-external-REPORT.json packet.json labels.json
python scripts/semantic_eval.py score packet.json labels.json
```

将 packet 交由独立评审者。包隐藏自动分区、自动打分和意见来源，保留意见、Diff 和仓库版本。评审者在 labels 填写 `reviewer` 和逐条 `judgments`，每条包含包中的 `id`、`outcome` 和 `reason`。仅当问题、原因及建议均受代码证据支持时标为 `correct`，任一关键断言有误标为 `incorrect`，证据不足标为 `insufficient_context`。聚合输出按仓库呈现内容准确率、覆盖率、未标注数和证据不足数。内容准确率分母为明确判对或判错的意见，报告结果同时保留覆盖率。正式外部泛化与内容准确率需由实际独立样本和判定支持。

独立漏报评定先于模型运行。用 `inventory manifest.json case-packet.json inspection.json` 导出仅含来源和 Diff 的审阅包。评审者在 `inspections` 中登记已完整审阅的用例，每项为 `{"case":"用例名","defects":[]}`，无已知缺陷也保留该项。每个缺陷填写唯一 `id`、`location`、`finding` 和 `evidence`。用 `freeze case-packet.json inspection.json frozen.json` 冻结清单。评定输出意见后，由评审者建立 `links.json`，写入 `inventoryId`、`packetId`、`reviewer` 和 `matches`，每条匹配包含 `defectId`、`opinionId` 和 `reason`。运行 `recall packet.json labels.json frozen.json links.json`，得到已审用例覆盖、独立缺陷召回和漏报 ID。只有语义判对的意见才能用于核销缺陷；位置命中不自动计入独立召回。

`python scripts/upstream_benchmark.py target/upstream-r2.json` 生成两个真实上游修复的反向 Diff，供 `external` 组运行。该小样本使用上游已有回归测试支持真值，适合验证公开缺陷能否被重新发现。反向 Diff 会暴露删除的修复代码，外部全集表现仍需原始变更样本和独立审阅证据。

## 早期两例探索记录

小样本实跑使用本地 `qwen2.5-coder:7b`，分别复现 Commons IO 和 Commons Lang 的两处已知空值缺陷。首轮严格位置召回 0/2，拒绝 2 条。新增“删除空值检查”定向补问后，同样输入的复跑严格命中 1/2，拒绝 3 条。唯一进入意见包的结果经上游证据核对属实，按冻结缺陷清单计算语义召回 1/2。随后用第二轮的原始 Diff 和 `getStopTime` 意见做确定性回放，最终校验器将该意见从拒绝改为未核实。两轮使用随机采样，同题复跑用于诊断；样本由本轮开发选取，核对也由本轮开发完成。缺陷真值来自外部回归测试，跨仓库的一般内容准确率、漏报和误报仍需更广、独立选取和判定的原始变更。公开证据见 [Commons IO 修复](https://github.com/apache/commons-io/commit/bcf8fbbc36eba7dabfbeb88af920f0dfcc6de355) 和 [Commons Lang 修复](https://github.com/apache/commons-lang/commit/677e57f56bfae93af520637d47a615013c930266)。

本次固化的证据保存在 `evidence/`：

| 文件 | 内容 |
|---|---|
| [upstream-r2.json](../evidence/upstream-r2.json) | 冻结的外部清单：2 个上游修复的仓库、完整 base/head 提交号、反向 Diff 与期望位置 |
| [eval-group-external-2026-12-17T08-11-30-129300500Z.json](../evidence/upstream-run/eval-group-external-2026-12-17T08-11-30-129300500Z.json) | 首轮原始报告：严格位置召回 0/2，拒绝 2 条，2 次模型调用 1911 token |
| [eval-group-external-2026-12-17T08-14-37-023925600Z.json](../evidence/upstream-run/eval-group-external-2026-12-17T08-14-37-023925600Z.json) | 加入删除空值检查补问后的复跑：严格位置召回 1/2，拒绝 3 条，5 次模型调用 4944 token |
| [upstream-inventory.json](../evidence/upstream-inventory.json) | 冻结的独立缺陷清单（2 个用例、2 个缺陷 `IO-NULL` / `LANG-NULL`） |
| [upstream-retest-semantic.json](../evidence/upstream-retest-semantic.json) | 语义判定与召回链接结果：语义召回 1/2，漏报 `LANG-NULL` |

这些运行发生在初始化 Git 仓库之前，因此其中的 `gitCommit` 与 `workingTreeStatus` 如实记为 `unknown`；之后运行产生的报告会记录实际提交号和工作区状态。

R2 对直接解引用本地调用结果的情形，会在可见同文件、无参方法中检查明确的 `@Nullable` 或简单字面量空返回。被调方法契约缺失时保留为未核实。更深调用链和运行时对象状态仍需额外证据。
