# RAG 多工具调用预算兼容修复：免费回归

日期：2026-10-20（Asia/Shanghai）。Git 基线：main / 27d45c9。

## 结论与范围

QA 专用的最小修复和免费验证通过：首轮多个 KnowledgeSearchTool 调用只执行第一个合法调用，其余 ID 获得明确的 SKIPPED 结果，再由现有 Spring AI Advisor 完成第二轮。没有修改 SDK、依赖、数据库结构或正常产品模式的模型配置，没有真实供应商请求或业务数据库操作。

这不是新的真实 DeepSeek E2E PASS。DeepSeek 是否接受本次跳过结果并正确依据实际检索回答，仍需另行授权真实测试。

## 根因与框架执行路径

前一次真实请求已发送 parallel_tool_calls=false，但响应仍包含两个 searchKnowledge。失败发生在外部 QA 启动器的整批拒绝检查，而不是 SDK 参数序列化。相关真实证据见 `qa-live-deepseek-rag-parallel-false-2026-10-20.md` 及对应 JSONL；本轮未修改这些历史文件。

检查本地 Spring AI 2.0.1 的 ToolCallingAdvisor、ToolCallingManager 和 DefaultToolCallingManager API / 字节码，确认：Advisor 将模型响应交给 Manager；默认 Manager 按列表顺序尝试执行各工具，并构建带 ID 的 ToolResponseMessage。框架工具次数限制可能在后续调用处抛出异常，但不会自动实施本项目需要的“一个真实检索 + 其他明确跳过 + 完整第二轮”策略。

DeepSeek 的 [Chat Completions 协议](https://api-docs.deepseek.com/api/create-chat-completion/)定义 tool 消息的 content 以及对应的 tool_call_id。本修复将跳过状态放在 content 的 JSON 字符串内，不新增非法消息角色或伪造顶层协议字段。Fake HTTP 实测进一步验证了实际 SDK 发出的消息形状与全部 ID 配对；这仍不替代真实供应商验收。

## 策略

仅在 bounded-rag-qa 配置中提供 Primary `RagQaToolCallingManager`，包装现有默认 Manager；没有重写 ToolCallingAdvisor。

1. 工具执行前检查整个响应：只允许一个 generation、1～16 个调用、function 类型、searchKnowledge 名称、唯一且有界的调用 ID。未知或写工具、重复/非法 ID 会使整批失败，任何工具都不执行。
2. 按模型原始顺序选择第一个参数合法的调用：参数必须是只有 query 字段的 JSON 对象，query 为非空字符串且不超过2048字符。拒绝重复 JSON 键、尾随 JSON、额外字段或非法类型。
3. 只有选中调用交给原 Manager，实际 callback 仍经过现有 GuardedToolCallback、RagQaBudget.guardKnowledge 和 HTTP Boundary。它返回的真实工具结果不被替换。
4. 其他合法调用不执行，返回 SKIPPED / BUDGET_EXCEEDED；非法参数返回 SKIPPED / INVALID_ARGUMENTS。全部参数非法时直接失败，不请求下一轮模型来伪造答案。
5. 最终发给模型的历史保留原 assistant 的完整 tool_calls、消息 metadata 和调用顺序；每个原始 ID 都有一个 tool 响应。执行结果和跳过结果分别为真实数据与明确未执行状态，没有复制答案给跳过调用。
6. 第二轮若继续请求工具，预算批次门禁直接失败；不触发第二次检索或第三次 Chat。工具异常、空最终回答、已停止的 QA session 同样失败，不伪造成功结果。

示意（JSON 为协议中的 content，不是检索结果）：

```json
{"status":"SKIPPED","reason":"BUDGET_EXCEEDED","executed":false,"message":"Not executed: QA tool budget or argument restriction"}
```

## 修改文件

业务实现仅四处：

- `backend/src/main/java/com/agentflow/backend/ai/qa/RagQaToolCallingManager.java`：新增 QA 专用 Manager 包装器，选择、验证、ID 完整配对和真实跳过结果。
- `backend/src/main/java/com/agentflow/backend/ai/qa/BoundedRagQaConfiguration.java`：仅 RAG QA profile 注册 Primary Manager，保留默认 Manager 的一个实际工具调用限制。
- `backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java`：增加每 Run 一批工具的门禁、受控调用决策记录和 Trace 摘要；现有实际工具与 HTTP 计数上限不变。
- `backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java`：RAG QA 下检查最终非空回答及 session 健康；把预算 Trace 摘要置于原有工具详情之前。正常模式不应用该策略。

回归文件：

- 新增 `RagQaToolCallingManagerTests.java`。
- 扩充 `KnowledgeParallelCallingQaTests.java`：Fake 多调用、参数、失败、空回答等场景。
- 调整 `BoundedRagQaTests.java` 的 QA Manager 装配，让测试匹配新的实际策略。
- `BoundedRagQaConfigurationTests.java` 增加 QA Manager 装配断言。

没有修改正式模型配置、`.env`、HTTP Boundary、Run 状态机、Redis Lease 或 MQ Consumer 的业务实现。

## Trace 与并发边界

- `toolDecisions(runId)` 保留受控的 callId / EXECUTED、SKIPPED、FAILED / reason；每项决策记录脱敏 QA 日志，不保存原始请求体、密钥或 Chunk 正文。
- AgentAiExecutionResult 的 toolUsageDetails 以 `RAG QA tools: executed=1, skipped=N, failed=0` 开头，然后列出逐调用状态；现有 RunService 将其写入 EXECUTE 摘要。
- EXECUTE 摘要仍遵守既有长度上限，很多调用时逐 ID 详情可能截断；首部计数保留，完整列表由 QA 日志 / toolDecisions / 独立执行证据保存。工具失败时没有成功的 AgentAiExecutionResult，失败决策保存在 QA 日志和预算观察接口，不伪造成功 Trace。
- 现有 actual callback 预留、批次预留与 HTTP 计数均在同步门禁内；重复 runId 预留被拒绝，外线程没有合法 ThreadLocal scope 时失败，不允许工具执行。测试覆盖这些 fail-closed 行为。
- 这是进程级 QA 保护，不是跨重启的持久化预算或 exactly-once 保证。跨进程仍依赖已有 Run 状态与 Redis 执行租约；本轮只做安全回归，没有真实 MQ/Redis 集成重测。

## 实际免费测试结果

先执行5个相关测试类：86项通过。随后执行全部既有安全范围：**40个正式测试类、361项通过，0失败、0错误、0跳过**。

```powershell
.\mvnw.cmd -o '-Dtest=*Tests,!AgentflowBackendApplicationTests' test
.\mvnw.cmd -o package -DskipTests
```

Maven package：成功。唯一全上下文 AgentflowBackendApplicationTests 明确排除，没有绕过其隔离门禁；没有连接共享业务数据库或运行 Consumer。

测试使用本机 Fake Provider、Mock 检索和 Fake Embedding，不是真实 DeepSeek、百炼或 PGvector 效果验证。实际覆盖：

- 两个不同 ID、不同查询：只执行首个查询，第二轮收到两个对应响应；跳过响应没有检索内容。
- 单调用、零调用、3/5个调用；最终最多一个实际检索及一个 Embedding，最多两次 Chat。
- 参数缺失、空白、类型错误、重复键、尾随 JSON、非法 JSON、额外字段；优先第一个合法参数。
- 全部参数无效、工具执行失败、空最终回答：失败停止，无自动重试或伪造答案。
- 第二轮继续请求工具、第三次 Chat 申请、503 / Retry-After: 0：阻止超额真实 HTTP 或隐藏重试。
- 未知工具、写工具、非法/重复 ID、过大批次：实际工具执行前拒绝。
- 外线程绕过 scope、重复 Run 预留，以及正常模式仍可按原逻辑执行多个知识工具。
- 原 assistant metadata、完整 tool_calls、每个 tool_call_id 及真实成功/跳过内容保持对应。

`target/surefire-reports` 还含2026-10-14内部隔离门禁探针的旧 XML（故意失败和跳过）。本轮361来自实际 Maven汇总及40个正式源测试类，未将这些旧探针当作本轮结果，也没有删除它们。

## 下一次独立 QA 启动器的免费准备

旧启动器的原始多调用整批拒绝规则不能直接用于新策略，故保留旧文件，另建项目外预算感知版本：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/LiveKnowledgeBudgetAgentQa20261020.java`。

它不再以调用数大于1为唯一拒绝条件，但继续校验工具白名单、调用 ID、一次实际检索、每个 tool 响应的对应关系、完整 assistant 调用数组及实际 EXECUTED / SKIPPED 决策。它不会静默删调用、手工执行额外检索或增加请求预算。该 live 入口本轮**没有运行**。

配套外部 Fake 启动器4个场景通过：单调用和多调用均2 Chat / 1 Embedding / 1实际工具；第二轮继续调用在2/1/1处停止；503在1/0/0处停止。均为回环 Fake，真实供应商请求0。

独立 Fake 证据：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/rag-budget-fake-preflight-8760448708572027126.jsonl`。

这些4个启动器场景单独报告，不与 Maven 361项混为一组，也不描述成真实 Agent E2E。

## 真实验证剩余项与停止条件

下次需单独授权，最多一次 QA 执行、2次 Chat、1次查询 Embedding、1次实际知识工具；复用已有文档和向量、不上传或入库。仍使用正常 auto 工具选择，不预先注入答案；parallel_tool_calls=false 只作提示性配置，不作预算保证。

若出现未知工具、歧义ID、全部参数无效、工具错误、第二轮继续请求工具、HTTP/超时错误或无最终回答，停止，不重试、不增加额度。请求限额不是金额硬上限。

仍需真实 DeepSeek 验证：接受含 SKIPPED 内容且每个ID完整配对的消息历史，依据实际检索返回回答“17天”并引用来源。正常请求是否会再次需要额外检索、是否出现 reasoning_content 或供应商协议差异，也不能由 Fake 测试保证。

本轮没有真实付费请求、业务数据库写入、历史清理、commit 或 push；旧 QA 文件及既有变更保留。

## 最终文件保护检查

原28个待处理文件全部存在；逐文件哈希对比确认本轮只改动上述6个既有文件，新增Manager、Manager测试和本报告3个文件，其余22个原文件内容未变。当前31个待处理文件：5个tracked修改、26个untracked，暂存区为空；仍为main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed。

真实.env哈希未变且未被Git跟踪。对31个候选文件进行本地配置密钥值匹配扫描，未发现匹配；没有输出密钥值。git diff --check通过，新增文件的空白符检查无错误（只有既有LF/CRLF提示）。
