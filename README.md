# Code Review Agent

面向 Java 代码变更的本地评审工具。粘贴一段 Git Diff，或选择本机仓库，查看哪些改动可能引入缺陷、触发条件是什么、建议如何修复。

[快速启动](#start) · [动手示例](docs/guide.md#demo) · [源码导读](docs/guide.md#trace) · [API](docs/guide.md#api) · [两轮评测](docs/quality.md)

![示例评审结果，删除数组边界检查后出现越界风险](docs/images/review.png)

这份[示例补丁](docs/examples/price.diff)只删除了两行。数组访问语句没有变化，但原本保护它的条件消失了。输入 `index == prices.length` 时，程序将尝试读取数组末尾以外的元素。上图是本机运行结果，具体用时和模型输出随环境变化。

<details>
<summary>查看工作台和趋势页的历史截图</summary>

![工作台中的示例补丁](docs/images/workbench.png)

趋势页使用内置的历史样本。不同背景区段对应不同的题集和评分口径，跨区段的召回率不能直接比较。

![按评分口径分段的评测趋势](docs/images/trend.png)

</details>

<a id="start"></a>
## 快速启动

准备 **JDK 17** 和 [Ollama](https://ollama.com/download)。启动 Ollama 桌面应用，或在另一个终端运行 `ollama serve`。在项目根目录执行以下命令，首次运行需要联网下载模型、Maven 和依赖。

**Windows PowerShell**

```powershell
ollama pull qwen2.5-coder:7b
.\mvnw.cmd spring-boot:run
```

**macOS / Linux**

```bash
ollama pull qwen2.5-coder:7b
./mvnw spring-boot:run
```

1. 打开 [本地工作台](http://127.0.0.1:8080/)，粘贴 [price.diff](docs/examples/price.diff) 的完整内容并发起评审。
2. 对照原始补丁检查触发条件、定位和修复建议。优先复核标为「待核实」的意见。
3. 评审自己的仓库时，先[确认比较范围](docs/guide.md#input)。工作区模式读取已跟踪文件的未暂存改动。

应用面向本机单人使用，能读取本机仓库。默认模型在本地运行，报告和历史可能包含源代码。请勿把服务直接暴露到公网。更换模型端点前请阅读[配置与数据边界](docs/guide.md#config)。

## 用业务约束检查一次变更

在 Diff 或仓库评审下展开 **核对业务实测结果**，填写约束、同一输入及修改前后实际输出。模型在不知道版本顺序的情况下判断哪个输出更符合约束。该提示单独展示，不加入代码缺陷计数。留空时只运行原评审，不增加模型调用。

报告中标记「正文:代码证据校正」的意见由模型提出位置和规则，程序根据方法语法树修正解释与建议。无法唯一定位时保留原文。评审不会编译或运行提交的代码。

例如，同币种按一倍汇率换算时，输入为 GBP 2.33，旧版本返回原金额，新版本抛出异常。可以把这组数据交给模型对照业务约束，再按提示补回归测试。参见[可直接运行的请求](evidence/logic/README.md#example)和[返回状态说明](docs/guide.md#business)。

## 一条意见如何产生

| 环节 | 技术 | 实现要点 |
| --- | --- | --- |
| 提取变更 | JGit、Unified Diff | 读取变更，区分新增、删除和上下文行，保留文件和行号 |
| 分析代码 | JavaParser、确定性规则 | 识别方法边界，结合可见的调用关系和保护条件寻找风险 |
| 生成候选 | Spring AI、Ollama | 按规则检查变更，在需要时对具体方法补问 |
| 核验与校正 | CommentVerifier、EvidenceAdvice | 检查被删守卫与新增运算，依据能唯一定位的方法修正部分建议 |
| 可选业务对照 | BusinessEvidence、Ollama | 给定同一输入和两份实测输出，独立判断是否疑似回归 |
| 汇总 | ReviewReportAssembler | 区分通过、待核实和拒绝的意见，展示业务对照结论和用量 |

仅提供补丁时，可用上下文受补丁范围限制。通过核验也不能保证修复建议在所有调用场景下都成立。可沿[一次请求的执行路径](docs/guide.md#trace)阅读实现，或通过[三个实验](docs/guide.md#lab)观察规则如何改变结果。

## 如何理解评测结果

同一构建对固定样本完整运行两轮，共 96 次评审。按展示告警逐条复核，**136/144 条正确（94.4%）**。其中 114 条来自内置回归集，业务样本单独只有 8/16 条正确。评估新项目时请优先看分组结果。

| 评测范围 | 第一轮 | 第二轮 | 结果含义 |
| --- | ---: | ---: | --- |
| 内置 8 个补丁 | 57/57 | 57/57 | 严格位置命中，原留出组每轮 18/18，位置误报为 0 |
| Defects4J 的 8 个缺陷 | 7/8 | 7/8 | 语义命中，严格位置命中均为 3/8，漏掉 Lang-6 |
| Defects4J 的 8 个修复对照 | 0/8 | 0/8 | 出现误报的修复样本数 |
| 6 个业务缺陷，仅补丁 | 0/6 | 0/6 | 常规评审准确指出目标缺陷的数量 |
| 同一批业务缺陷，附实测值 | 4/6 | 4/6 | 输出对照命中数，对照模型每轮还误报 1 个修复样本 |

内部 114 条意见中，89 条经过程序校正。外部每轮命中的 7 条均来自确定性检查。样本已参与调试，两轮重复使用同一批输入，未进行独立盲审。结果衡量整个系统在这些样本上的表现，不能推算模型单独的准确率或陌生仓库的召回率。

[两轮明细、错误案例及复跑方法](docs/quality.md) · [历史外部证据](evidence/defects4j-v3/README.md) · [新仓库评测方法](docs/evaluation.md)

## 开发与验证

无需启动 Ollama 即可运行测试和打包。以下命令适用于 PowerShell，macOS / Linux 可将 `.\mvnw.cmd` 换成 `./mvnw`。

```powershell
.\mvnw.cmd -B package
```

安装 Python 3 后，可用以下命令从归档报告重新计算对比结果。该命令不调用模型。

```bash
python -B evidence/defects4j-v3/compare.py
```

[完整使用与学习指南](docs/guide.md) · [扩展规则](docs/guide.md#rules) · [常见问题](docs/guide.md#trouble) · [持续集成](.github/workflows/ci.yml)

## 参考与许可

评审与过滤分阶段的设计参考了 [BitsAI-CR](https://arxiv.org/abs/2501.15134)，文件筛选与行号定位借鉴了 open-code-review。项目代码采用 [MIT 许可证](LICENSE)。外部评测补丁的来源和提交见[用例清单](evidence/defects4j-v3/cases.json)，第三方代码适用各自的许可。
