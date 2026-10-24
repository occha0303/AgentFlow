# 真实 DeepSeek KnowledgeSearchTool QA：单次受限执行

日期：2026-10-20（Asia/Shanghai）。Git 基线：main / 27d45c9。

## 最终判断：FAIL（本次完整验收未通过；预算保护按设计停止）

真实 DeepSeek 已自主返回 KnowledgeSearchTool 的调用请求，但同一响应包含两个 `searchKnowledge` 调用。如果完整执行，将需要两次查询 Embedding，超过本轮一次的授权。隔离 QA 启动器在工具执行前拒绝继续，没有挑选、删除或改写模型的工具调用，也没有重试。

实际完成 1 次 Chat HTTP 请求、0 次 Embedding 请求、0 次实际工具执行。没有最终回答。因此不能声称工具已检索到文档或模型已根据知识库正确作答，也不能把上一轮单独检索的成功当作本次真实工具执行证据。

## 范围、配置与真实执行入口

- 已阅读既有入库报告及 `qa-evidence/2026-10-20-rag-retrieval.jsonl`，未重复上传、入库或单独检索。
- 原有文档 documentId：`6ec44586-22a3-4622-84f5-ec0432174680`；来源 `AgentFlow-QA-CIP-482.txt`。
- 用户自然语言问题：`系统运行日志需要保存多长时间？`。
- `AgentAiService.execute` 的 bounded-rag-qa 门禁要求任务以 `QA ` 开头，因此实际 user 文本为 `QA 系统运行日志需要保存多长时间？`；没有添加答案或文档内容。
- 通过实际 AgentAiService、Spring AI ChatClient / ToolCallingAdvisor、真实 OpenAI-compatible ChatModel 执行，不使用 Fake / Mock 模型，不在测试代码中直接调用工具。
- Chat：DeepSeek 官方接口，模型 `deepseek-flash`；Embedding 独立配置为百炼 `text-embedding-v4`、1536 维、float，但本次未调用。
- 仅注册 KnowledgeSearchTool 的 `searchKnowledge(query)`，没有 Calculator、Search、Browser、URL Reader 或写操作工具。
- `tool_choice` 在实际请求中缺省，使用正常自动选择；没有强制指定工具。
- 使用现有 RAG QA system prompt，要求查询内部文档、仅回答有依据的事实、引用真实来源。该指令是现有产品路径，不是测试代码注入的工具结果。

## 隔离与预算

项目外启动器复用此前独立 QA 的配置加载、只读数据库及摘要检查逻辑：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/LiveKnowledgeAgentQa20261020.java`。

启动器以 AnnotationConfigApplicationContext 仅装配所需模型配置，不扫描完整应用。未启动 MQ Consumer、Recovery、HTTP Controller 或共享业务执行器。未创建持久化 Task / Run / Step；`20261020003` 只是 AgentToolTraceRecorder / QA Budget 的内存执行标识，不是新增的数据库 Run ID。排除工具的依赖不被实例化。

真实执行路径计划为：

```text
AgentAiService.execute
→ createTools：KnowledgeSearchTool
→ RagQaBudget / GuardedToolCallback
→ Spring AI ToolCallingAdvisor
→ DeepSeek Chat
→ 模型自主 tool_calls
→ KnowledgeSearchTool
→ KnowledgeSearchService / PGvector
→ 工具结果返回 DeepSeek
→ 最终回答
```

本次在“模型自主 tool_calls”之后被预算保护停止，后续节点未执行。

- 本轮外层总上限：2 次 Chat、1 次查询 Embedding、1 次 QA 执行。
- 既有实际 HTTP Boundary 继续生效：同一 QA Run 至多 2 次 Chat、一次 KnowledgeSearchTool，工具内至多一次 Embedding。
- 最大输出 256 Token；Chat 超时 60 秒、Embedding 30 秒；SDK / 网络自动重试和重定向关闭。
- 独立原子单次标记防止重复执行；无第二次启动，无失败后 Retry。
- MySQL / PGvector 连接只读，schema 初始化关闭；没有变更表、索引或向量。
- 现有 KnowledgeSearchService 全库 topK=5、无 documentId / tenant 过滤。付费前已校验向量库仍恰好一个且为指定 QA Chunk。不能把这一前置条件描述为产品层多租户隔离。

## 免费预检

实际执行一次免费干跑：配置门禁与组件装配通过；仅存在一个真实 ChatModel，工具定义只有 `searchKnowledge`，参数 schema 为必填字符串 `query`。Chat / Embedding 请求均为 0，数据库内容摘要与 `.env` 前后一致。临时启动器编译成功。

没有修改应用代码，没有运行未隔离的完整 SpringBootTest，也没有声称本轮重新通过此前的 325 项测试。

## 真实模型观测

执行时间：2026-10-20 14:56:55～14:57:04（Asia/Shanghai）。

| 项目 | 实际观测 |
| --- | --- |
| Chat 请求路径 | POST /chat/completions |
| 请求模型 / 返回模型 | deepseek-flash / deepseek-flash |
| HTTP 状态 | 200 |
| finish_reason | tool_calls |
| prompt_tokens | 411 |
| completion_tokens | 75 |
| total_tokens | 486 |
| HTTP 至响应头耗时 | 857.4656 ms |
| HTTP 调用含响应观测耗时 | 1624.0651 ms |
| Agent 执行至停止耗时 | 4456.0243 ms |
| Chat SDK 应用调用 / 网络 HTTP 尝试 | 1 / 1 |
| Embedding 应用调用 / 网络 HTTP 尝试 | 0 / 0 |
| 模型请求的工具调用数 | 2 |
| 实际工具 / 检索 Service 执行数 | 0 |
| 第二轮 Chat / 最终回答 | 未执行 / NOT OBSERVED |
| 实际账单金额 | NOT OBSERVED，未查询账单 |

以上均为单次测量，不是平均性能或吞吐量指标。486 Token 仅属于本次 Chat 请求，不包括任何历史试验，也不是估算用量。

模型真实返回的工具调用：

```json
[
  {
    "id": "call_00_reVjgOn65q0eC5HZUPmO3173",
    "name": "searchKnowledge",
    "arguments": {"query": "QA 系统运行日志保存期限"}
  },
  {
    "id": "call_01_lcWkFT348tEQkvpfEcd98385",
    "name": "searchKnowledge",
    "arguments": {"query": "日志留存时间 规定"}
  }
]
```

这证明模型有自主调用知识检索的意图，不证明 Java 工具已实际执行。启动器要求首轮至多一个工具调用，在读取原始响应后发现两个调用，抛出预算保护异常；SDK 尚未把该响应交给工具执行层。证据中的异常类为 `IllegalStateException`，阶段为 `AGENT_EXECUTE`，QA session 的 stopped=true。

## 验收逐项判断

| 标准 | 结果 |
| --- | --- |
| DeepSeek 自主发起 KnowledgeSearchTool 调用请求 | 已观察，2 个 tool_calls |
| Java KnowledgeSearchTool 实际执行 | 未执行，被保护拒绝 |
| 本次真实检索命中指定文档 | NOT OBSERVED，未执行检索 |
| 本次工具结果包含“运行日志保留期限：17 天” | NOT OBSERVED，无工具结果 |
| 模型根据真实工具结果给出正确回答与来源 | NOT OBSERVED，无第二轮回答 |
| 请求计数、证据和数据保护检查完整 | 通过 |

未发现供应商认证、JSON 解析或 SDK 协议异常。当前确认的是“模型多工具调用计划”与“单次检索预算”的冲突，不能据此认定现有 KnowledgeSearchService 有业务 Bug。

## 数据保护

| 表 | 执行前 | 执行后 |
| --- | ---: | ---: |
| agent_task | 12 | 12 |
| agent_run | 7 | 7 |
| agent_step | 16 | 16 |
| agent_approval | 0 | 0 |
| vector_store | 1 | 1 |

四个 MySQL 表所有行的内容摘要，以及向量表 ID、内容、metadata、完整向量的摘要均前后一致。Run #162 / #163 仍为 COMPLETED，其他五个历史 Run 仍为 FAILED，无历史非终态 Run 或待恢复审批。`.env` 字节比较一致。未输出 Key、Authorization、数据库密码或完整向量。

## 可复核证据与局限

完整实时落盘证据：[2026-10-20-rag-agent-toolcalling.jsonl](qa-evidence/2026-10-20-rag-agent-toolcalling.jsonl)。关键事件：

证据共 27 条 JSONL 事件、4883 字节，SHA-256：`2F56ECEC8AFC22CF73EC86F55BC903933E4D88B06A92CA2DE959CD09542C7650`。

- `preflightTools` / `registeredTools`：真实工具定义与自动选择方式。
- `request` / `networkResponse` / `response`：一次上游 Chat 尝试和 HTTP 200。
- `modelResponse` / `modelToolCalls`：真实元数据与两个调用参数。
- `exception` / `budget`：保护停止、1 Chat / 0 Embedding。
- `afterCounts` / `allBusinessAndVectorRowsUnchanged` / `envUnchanged`：完整性检查。

没有本次检索返回、工具结果、最终回答或 Sources 证据，不能借用先前成功检索来填补。即使下一次单 Chunk 测试通过，也不能证明多文档排序、无答案拒答、完整 MQ/AgentRun/Vue 链路或生产可用性。

## 下一步建议（本轮未执行）

先进行免费的配置兼容性核查和 Fake HTTP 回归，评估能否在专用 QA 模式传递 `parallel_tool_calls=false`，仍保持自动选择工具、不强制 tool_choice，并确认实际 SDK 请求生效。它是否能约束该供应商、能否避免同轮多个调用，需要验证，不能预先保证。

如需调整应用配置、工具策略或测试预算，先另行授权；修改后也必须再次单独授权真实测试。本轮没有修改应用代码、模型参数或 `.env`，没有重新执行、提交或推送 Git。
