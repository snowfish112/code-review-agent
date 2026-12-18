# Code Review Agent

面向 Java 代码变更的本地评审工具。粘贴一段 Git Diff，或选择本机仓库，查看哪些改动可能引入缺陷、触发条件是什么、建议如何修复。

[快速启动](#start) · [动手示例](docs/guide.md#demo) · [源码导读](docs/guide.md#trace) · [API](docs/guide.md#api) · [评测证据](evidence/defects4j-v3/README.md)

![示例评审结果，删除数组边界检查后出现越界风险](docs/images/review.png)

这份[示例补丁](docs/examples/price.diff)只删除了两行。数组访问语句没有变化，但原本保护它的条件消失了。输入 `index == prices.length` 时，程序将尝试读取数组末尾以外的元素。上图是本机运行结果，具体用时和模型输出随环境变化。

<details>
<summary>查看评审工作台和历史趋势</summary>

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

## 一条意见如何产生

| 环节 | 技术 | 实现要点 |
| --- | --- | --- |
| 提取变更 | JGit、Unified Diff | 读取变更，区分新增、删除和上下文行，保留文件和行号 |
| 分析代码 | JavaParser、确定性规则 | 识别方法边界，结合可见的调用关系和保护条件寻找风险 |
| 生成候选 | Spring AI、Ollama | 按规则检查变更，在需要时对具体方法补问 |
| 核验与展示 | Java 17、Spring Boot | 核对位置和代码证据，区分通过、待核实和拒绝的意见，生成报告 |

仅提供补丁时，可用上下文受补丁范围限制。通过核验也不能保证修复建议在所有调用场景下都成立。可沿[一次请求的执行路径](docs/guide.md#trace)阅读实现，或通过[三个实验](docs/guide.md#lab)观察规则如何改变结果。

## 如何理解评测结果

内置回归集包含 8 个用例、57 个预期位置。下表单独展示 [Defects4J v3.0.1 外部评测](evidence/defects4j-v3/README.md)的归档结果，覆盖 Commons CSV、Commons Lang、jsoup 和 Gson 的 8 个空值或边界缺陷及 8 个配对修复样本。

| 指标 | 归档结果 | 如何解读 |
| --- | ---: | --- |
| 语义召回 | 7/8 | 指出了已知缺陷，漏掉 Lang 6 的 Unicode 代理对问题 |
| 严格位置命中 | 3/8 | 满足预设的规则和位置要求 |
| 内容准确率 | 7/7 | 对照上游证据判定的已展示意见，其中 4 条在界面中标为待核实 |
| 出现误报的修复样本 | 0/8 | 本轮未观察到修复后误报 |

这 7 条意见均来自确定性检查。样本已参与多轮调试，判定未经独立人工复核，结果无法代表陌生仓库上的总体表现。可查看[逐条判定](evidence/defects4j-v3/final-judgments.json)、[早期内置留出组记录](evidence/hold-out/README.md)和[新仓库评测方法](docs/evaluation.md)。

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
