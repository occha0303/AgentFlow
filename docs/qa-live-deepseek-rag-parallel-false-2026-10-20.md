# DeepSeek + RAG：parallel_tool_calls=false 单次真实验收

日期：2026-10-20（Asia/Shanghai）。基线：main / 27d45c9。

## 最终判断：FAIL，预算保护生效

本轮唯一一次真实 Agent QA 请求确认发送 `parallel_tool_calls=false`，DeepSeek 仍在首轮生成两个 `searchKnowledge` 调用。多调用预检查在工具执行前安全拒绝继续，没有执行检索、没有第二轮 Chat 或最终回答。没有自动重试、再次启动或修改参数后重新测试。

可确认的是：这个参数在本次请求中未把同轮工具调用数量限制为一个，不能把它视为供应商侧硬限制。不能仅凭单次响应断言所有模型/接口版本都忽略该参数，也没有证据确定服务端内部处理原因。

## 已完成的免费前置检查

读取此前独立报告和原始脱敏证据，没有重复上传、入库或单独语义检索。26 个已有待处理文件及 `.env` 在操作前记录内容摘要。

Docker Desktop 29.5.3 可连接；现有五个 AgentFlow 基础设施容器均运行，MySQL / PGvector healthy。未发现其他 AgentFlow Java 进程。没有启动 Consumer、Recovery 或完整 Spring Boot 应用。

复用先前隔离启动器辅助代码，新增本轮专用、项目外部启动配置覆盖：

```properties
spring.ai.openai.chat.parallel-tool-calls=false
```

覆盖只写入本次临时 Spring Environment 的高优先级 PropertySource，不修改 `.env`、application.properties 或已有 QA profile。保留 SDK / 网络零自动重试、禁止重定向、256 输出 Token、Chat 60 秒和 Embedding 30 秒超时，以及 2 Chat / 1 Embedding / 1 工具的上限。

本轮 Fake 预检复用了与 live 完全相同的 `SerialRagQaOverlay20261020` 以及 `LiveKnowledgeSerialAgentQa20261020.AgentSettings.singleExecutionGate`，真实 SDK 连接的仅为 127.0.0.1 Fake Provider，不加载 ConfigData / `.env`，不连接数据库：

| Fake 场景 | 本机 Chat / Embedding / 工具次数 | 断言结果 |
| --- | --- | --- |
| 单工具正常闭环 | 2 / 1 / 1 | PASS，实际请求布尔 false，未强制 tool_choice |
| 模型同轮生成两个调用 | 1 / 0 / 0 | PASS，工具执行前拒绝 |
| 第二轮再次请求工具 | 2 / 1 / 1 | PASS，阻止第二次工具与额外请求 |
| HTTP 503 + Retry-After: 0 | 1 / 0 / 0 | PASS，无自动重试 |

四个 Fake 场景全部通过，但其回答、向量和 usage 均为明确的测试夹具，不能算真实供应商证据。证据保存在项目外：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/rag-serial-fake-preflight-15356388927914838635.jsonl`。

实际配置免费干跑也通过：parallelToolCalls=false、仅注册 searchKnowledge、Chat/Embedding 请求 0、无非终态 Run 或待恢复审批、数据库和 `.env` 前后摘要一致。临时 Fake 启动器曾出现 main 异常声明编译冲突，修正仅限项目外测试辅助文件，发生在所有请求前；未改业务实现。

## 实际执行入口与隔离边界

问题：`系统运行日志需要保存多长时间？`。

由于现有 RagQaBudget 要求任务以 `QA ` 开头，实际 user 文本为 `QA 系统运行日志需要保存多长时间？`。第一轮没有注入“17 天”、文档正文或文件名。

实际调用现有 `AgentAiService.execute`，由真实 Spring AI ChatClient / ToolCallingAdvisor 和 OpenAI-compatible SDK 生成请求，不在测试代码中直接调用工具、不使用 Mock 模型。仅暴露真实 KnowledgeSearchTool 的 `searchKnowledge(query)`；tool_choice 在请求中缺省，正常自动选择。

组件版本为 Spring AI 2.0.1 / OpenAI Java SDK 4.49.0；Chat 模型为 deepseek-flash。独立 Embedding 配置保持百炼 text-embedding-v4、1536 维，但本轮没有调用。

本轮使用内存 QA 标识 `20261020004`，不是新数据库 Run ID。没有创建 Task、Run、Step 或 Approval。所有业务数据库连接均只读，PGvector schema 初始化关闭。

复用文档：documentId `6ec44586-22a3-4622-84f5-ec0432174680`，来源 `AgentFlow-QA-CIP-482.txt`。向量库当前只有该一个 Chunk。现有检索服务仍为无 documentId / tenant 过滤的全库 topK=5，启动器以只读前置校验约束测试数据范围；不能把它当成产品层多租户隔离能力。本次并未到达检索阶段。

## 真实请求与模型响应

时间：2026-10-20 19:11:11～19:11:21（Asia/Shanghai）。

| 项目 | 实际观测 |
| --- | --- |
| Provider / Model | DeepSeek 官方 / deepseek-flash |
| 请求路径 | POST /chat/completions |
| parallel_tool_calls | JSON 布尔 false，经发送前真实请求体校验 |
| tool_choice | 缺省，正常自动选择 |
| HTTP 状态 | 200 |
| finish_reason | tool_calls |
| prompt_tokens / completion_tokens / total_tokens | 411 / 77 / 488，供应商真实返回 |
| HTTP 至响应头耗时 | 1144.6702 ms |
| HTTP 调用含响应观测耗时 | 1743.7373 ms |
| Agent 执行至停止耗时 | 4412.271 ms |
| Chat 应用调用 / 网络 HTTP 尝试 | 1 / 1 |
| Embedding 应用调用 / 网络 HTTP 尝试 | 0 / 0 |
| 模型提出的工具调用数 | 2 |
| 实际 KnowledgeSearchTool / 检索 Service 执行次数 | 0 / 0 |
| 第二轮 Chat / 最终回答 | 未执行 / NOT OBSERVED |
| 检索结果、相似度、工具结果和最终引用 | NOT OBSERVED，未执行检索 |
| 实际账单金额 | NOT OBSERVED，未查询账单 |

这些耗时是单次测量，不是平均性能或吞吐量。请求计数不是金额硬上限。

模型原样返回的 tool_calls：

```json
[
  {
    "id": "call_00_ej7TRD76wgcZrELLWFAo9560",
    "name": "searchKnowledge",
    "arguments": {"query": "QA 系统运行日志保存期限"}
  },
  {
    "id": "call_01_AHAdQfXYoRX75TfdmjW86639",
    "name": "searchKnowledge",
    "arguments": {"query": "日志保留时长 归档 策略"}
  }
]
```

多调用检查在 SDK 把响应交给工具执行层之前抛出 IllegalStateException，阶段为 AGENT_EXECUTE，QA session stopped=true。没有挑选或删除调用，没有手工注入检索结果，也没有把以前的检索命中当成本次执行结果。

## 数据保护

| 表 | 执行前 | 执行后 |
| --- | ---: | ---: |
| agent_task | 12 | 12 |
| agent_run | 7 | 7 |
| agent_step | 16 | 16 |
| agent_approval | 0 | 0 |
| vector_store | 1 | 1 |

四个 MySQL 表全部行的摘要，以及 vector_store 的 ID、全文、metadata、完整向量摘要均前后一致。历史 Run #162 / #163 仍为 COMPLETED，另外五个历史 Run 仍为 FAILED。`.env` 字节比较一致。没有输出密钥、Authorization、数据库密码或完整向量。

## 验收标准与证据

| 标准 | 结果 |
| --- | --- |
| 模型自主发起恰好一个 searchKnowledge | FAIL，本次返回两个 |
| 真正执行 KnowledgeSearchTool | 未执行，保护中止 |
| 真实 Embedding / PGvector 命中指定文档 | NOT OBSERVED |
| 工具结果正确回传模型 | NOT OBSERVED |
| 基于工具结果产生正确最终回答 | NOT OBSERVED |
| 保存请求、响应元数据、usage、次数和异常 | 已保存 |
| 业务数据与历史状态无意外变化 | 通过摘要比较 |

独立 live 证据：[2026-10-20-rag-agent-serial.jsonl](qa-evidence/2026-10-20-rag-agent-serial.jsonl)。逐事件刷盘保存，原始 QA 报告和证据未覆盖。核心事件为 qaOnlyOverride、registeredTools、modelResponse、modelToolCalls、exception、budget、allBusinessAndVectorRowsUnchanged 和 envUnchanged。

证据为 28 条 JSONL 事件、5038 字节，SHA-256：`DBE54175FCEB669322EA2407D91F5E2EFD3DF553AF7F7C7B68598F2ACFF21A4F`。

启动器源码位于项目外同一目录的 `LiveKnowledgeSerialAgentQa20261020.java`、`SerialRagQaOverlay20261020.java`；保留本轮独立原子执行标记 `rag-agent-serial-20261020.once`，禁止以重启删除计数或重新提交来获得 PASS。

## 原因与下一步建议

这次提供了明确反例：即使本地 SDK 确实发送 false，也不能靠这个供应商参数维持“一次检索”的硬预算。没有观察到 HTTP、认证、响应解析或数据库错误；本次失败位置仍是模型生成多个调用与严格预算之间的冲突。

不建议无条件再花费重试同一方案。下一步应先免费评审本地 QA 工具预算协议，并取得新的明确授权后才调整：例如继续整批拒绝；或评估最多执行一个调用、对其他每个 tool_call_id 明确返回“未执行：预算拒绝”的协议闭环；或者明确批准更高的检索预算并同步修改保护。不得静默丢弃调用、伪造工具结果，或暗中增加 Embedding 次数。本轮没有实施这些策略，也没有继续付费。

当前没有完成模型根据真实 RAG 工具结果回答的验收，也没有验证多文档排序、无答案拒答或完整 MQ/AgentRun/Vue RAG 链路。本轮不修改正式业务代码或配置、不提交、不推送。
