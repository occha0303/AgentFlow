# Full Application RAG E2E — 一次真实 Vue AgentRun

日期：2026-10-23（Asia/Shanghai）。Git 基线：main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed。

## A. 结论与边界

**截至 2026-10-24 对同一 Run #164 的免费只读刷新补验，完整 RAG 应用 E2E 累计结论：PASS。真实核心链路与 live SSE 依据 2026-10-23 付费执行证据，刷新恢复依据 2026-10-24 只读补验；多工具预算兼容：VERIFIED。2026-10-23 当轮结论仍为 PARTIAL，以下原始记录按当时事实保留，补验说明见第 L 节。**

唯一任务 Task #123，唯一 Run #164，最终 COMPLETED。没有第二个问题、自动 Retry、重复 POST /run、重新上传或额外供应商调用。

缺口来自本轮项目外观测器，而不是已完成的 Agent：Run 终态后，观测器用未注册 Java 时间模块的独立 ObjectMapper 序列化 JDBC 结果中的时间对象，出现 IllegalStateException / InvalidDefinitionException。其 catch 按保护逻辑调用 budget.fail 并关闭 Spring Boot，导致无法继续原进程上的刷新恢复验收。本轮没有修改业务代码、重启应用清零或再次付费。不能把本次完整验收写成无缺口 PASS，也不能把 Run 写成 FAILED。

## B. 安全预检、实际启动方式

- 开始时 main / 27d45c9，40 个待处理文件：6 个 tracked 修改、34 个 untracked，暂存区为空。git diff --check 通过，仅有 LF/CRLF 提示。
- Docker Desktop 29.5.3 正常；MySQL 8.4、PGvector PG17 healthy，Redis PING=PONG；RocketMQ 5.3.2 NameServer/Broker 运行，Broker activated。没有恢复、重建或清理容器/卷，未操作 Social Browser。
- 复用既有 --agent-dry-run：文档事实、来源及 1536 维检查通过；Task12/Run7/Step16/Approval0/vector1；非终态 Run=0，PENDING/APPROVED 审批=0；全部模型计数0。
- 启动前业务 Consumer Group 不在线，MQ 所有队列 Diff/Inflight=0。启动后只看到一个 Consumer，订阅 agent-run-execution，客户端 PID81144；没有另一个 AgentFlow 后端。
- DeepSeek 与百炼独立配置在 Spring Environment 中加载；只记录 Key 已配置且独立，不输出值。模型 deepseek-flash / text-embedding-v4，FLOAT / 1536。
- 完整应用确认 Primary Manager=RagQaToolCallingManager，RagQaBudget.applicationOneRun=true，AgentRunService 注入同一预算实例。
- max_tokens=256；Chat60秒/Embedding30秒；SDK retries=0，专用实际网络传输不重试、不重定向。严格会话2 Chat / 1 Embedding / 1实际知识检索，只注册 searchKnowledge。
- 应用启动及 GET /api/health、/api/tasks、/api/runs/162、/api/runs/7/events 均200，之后计数仍0。
- 实际启动不是独立 AgentAiService.execute：项目外 FullRagVueLive20261023 使用 SpringApplication(AgentflowBackendApplication.class, Observers.class) 启动完整应用，profile=bounded-rag-qa。额外配置只增加脱敏 HTTP 观测/更窄请求保护和真实 VectorStore 只读观测代理；没有 Fake Provider、替换检索结果或手工调用工具。
- 后端命令（backend目录）：Java21 执行项目外 rag-vue-live.args；前端命令（frontend目录）：npm.cmd run dev -- --host=127.0.0.1 --strictPort。实际页面 http://127.0.0.1:5173/。
- 防重复标记保留于项目外 rag-vue-live-20261023.once，未删除或覆盖。进程限额不是跨进程/重启预算、exactly-once 或金额硬限制。

## C. 唯一 Vue 提交、HTTP 与生命周期

没有标题完全相同的可复用 Task。Vue 创建 Task #123，HTTP200，浏览器记录耗时77ms。当前产品没有独立 Prompt 字段，title 即任务文本；添加 QA 前缀满足现有安全门禁：

> QA 请根据已上传的 CIP-482 项目文档，回答该项目的运行日志保留期限是多少天，并指出来源文件。如果文档没有提供答案，请明确说明。

未预先提供17天或来源文件名。真实请求仍是默认工具自动选择；没有强制 tool_choice。

初次浏览器点击命令未激活视窗外按钮，没有产生任何 /run 请求。只读核对 Task123 的 Run 数为0、全库 Run 数仍7、浏览器 postRunCount=0，随后滚动并通过真实按钮焦点/Enter 完成实际提交。**最终实际 Task POST=1、Run POST=1，不是重复提交或付费重试。**

- POST /api/tasks/123/run：HTTP202；响应 runId=164、status=QUEUED。
- 浏览器实测请求耗时：492.1ms。
- 请求开始：2026-10-23T15:52:04.320Z。
- snapshot：15:52:04.863Z，QUEUED。
- run-status：15:52:05.594Z，RUNNING。
- run-status：15:52:12.982Z，COMPLETED。
- result-ready：15:52:12.987Z。
- 同浏览器墙钟“POST开始 → result-ready”：8667ms；仅本次数据，不是平均时延或性能提升。
- MySQL created_at=23:52:04、started_at=23:52:06、finished_at=23:52:13。现有列为秒级精度，不能用它们伪造各Step的毫秒级耗时。

## D. MQ 与 Redis Lease

真实 Consumer 日志显示 Run164 的锁于15:52:05.476Z获取、15:52:12.992Z释放；不是测试代码直接调用执行器。Broker中 agent-run-execution 队列2的 Broker/Consumer Offset 从17/17变为18/18，其他队列不变，最终积压0、在途0。重试队列 offset 始终27，没有观察到本次重投。

执行后只读 Redis 检查 agentflow:run:lock:164 不存在（EXISTS=0、PTTL=-2）；观测器也确认 exists=false。未读取锁 token。运行期间 TTL 数值未捕获，标记 NOT OBSERVED；本次短任务未覆盖长任务续期、失锁或恢复故障路径。Broker消息ID、独立Producer ACK观测为 NOT OBSERVED，不以此虚构更细的消息追踪。

## E. 模型、真实工具和多调用协议

首轮 DeepSeek HTTP200、finish_reason=tool_calls，实际返回两个调用：

| tool_call_id | 名称与模型参数 | 实际结果 |
| --- | --- | --- |
| call_00_GGhIfgNxo7mqPxuqZ0cP7692 | searchKnowledge；query=CIP-482 运行日志保留期限 天数 | EXECUTED/SUCCESS |
| call_01_aQQX5qYSa3Oq3ti0h61i1654 | searchKnowledge；query=CIP-482 log retention period days operational logs | SKIPPED/BUDGET_EXCEEDED |

实际 wire 携带 parallel_tool_calls=false，但供应商仍返回两个调用。安全保证来自本地 Manager/工具/HTTP门禁，不是该提示参数。

只执行第一个合法查询。第二轮实际请求保留两个 tool_call_id 的各自工具响应：首个包含真实检索结果，第二个为 executed=false 的 SKIPPED/BUDGET_EXCEEDED，没有伪造检索事实。DeepSeek 第二轮HTTP200、finish_reason=stop、无新工具调用，接受该消息历史。

真实 VectorStore similaritySearch 调用数=1；知识工具实际执行1，跳过1，失败0；没有 Calculator、Search、Browser、URL Reader、写操作或上传。

## F. 百炼与 PGvector 证据

实际百炼 POST /compatible-mode/v1/embeddings，模型 text-embedding-v4，dimensions=1536，encoding_format=float，单输入为模型实际查询。HTTP200，返回1条向量，实际长度1536，元素全为有限数值；prompt_tokens=17、total_tokens=17。

真实检索 topK=5、threshold=0、filter=NONE。命中：

- documentId：6ec44586-22a3-4622-84f5-ec0432174680。
- Chunk ID：2664ef8e-e6e6-4210-8399-4a66636020a9。
- source/sourceFileName：AgentFlow-QA-CIP-482.txt。
- score=0.767829105257988。
- 实际返回 metadata.distance=0.2321709。主观测器顶层 distance 留着 NOT OBSERVED 占位，但 metadata 内实际字段已记录；上述值取自 metadata，不是根据 score 推算。

实际Chunk：

```text
项目代号：CIP-482。

项目联系人：橙羽。

运行日志保留期限：17 天。

系统维护窗口：每周四凌晨 02:20。
```

向量库只有一个 Chunk，此命中只证明真实检索链路工作，不能证明多文档排序、隔离或无答案拒答质量。

## G. 最终回答、持久化、usage

实际最终回答：

> **答案：CIP-482 项目的运行日志保留期限为 17 天。**
>
> 该信息来自检索到的文档片段，其中明确写明"运行日志保留期限：17 天"。
>
> **来源文件：** `AgentFlow-QA-CIP-482.txt`
>
> 补充说明：同一条记录中还包含项目联系人（橙羽）和系统维护窗口（每周四凌晨 02:20）。第二次检索因检索预算限制未执行，但首次检索已直接给出该问题的答案。

期限、来源及补充事实均匹配实际检索结果。Run164.result_text 已保存完整回答，error_message=null。Step369 PLAN、370 EXECUTE、371 FINALIZE 均 COMPLETED。

EXECUTE 实际持久化摘要包含：

```text
Tools Used: KnowledgeSearchTool.
Model: finish_reason=stop; usage_scope=run_http;
input_tokens=1109; output_tokens=204; total_tokens=1313.
RAG QA tools: executed=1, skipped=1, failed=0
RAG sources: AgentFlow-QA-CIP-482.txt
```

来源及usage修复已在真实 Consumer / AgentRun / MySQL 路径中验证。摘要500字符限制仍会截断后部调用ID/正文，不能把AgentStep称为完整Chunk或完整逐调用审计；完整ID、工具响应和Chunk保留于脱敏JSONL。

| 上游调用 | HTTP | finish_reason | 真实输入/输出/总Token | 观测到响应时耗时 |
| --- | --- | --- | --- | --- |
| DeepSeek1 | 200 | tool_calls | 442 / 101 / 543 | 1731.086601ms |
| 百炼Embedding1 | 200 | 不适用 | prompt17 / total17 | 526.5158ms |
| DeepSeek2 | 200 | stop | 667 / 103 / 770 | 1585.1809ms |

Chat合计1109输入、204输出、1313总Token；Embedding另计17Token。SDK应用层与实际网络边界均为Chat2/Embedding1，实际检索1。缺失字段没有补0；本次供应商实际提供完整usage。观测耗时包含HTTP Boundary响应预览，不冒称纯网络/首Token延迟。

未查询供应商账单或余额，实际人民币扣费 NOT OBSERVED。¥0.10只是预算目标；调用和Token限额不等于供应商金额硬上限。finish_reason=stop也不是质量保证，本次内容通过独立事实核对。

## H. Vue、live SSE 与观测器异常

浏览器实收10个事件：snapshot1、run-status2、step-update6、result-ready1。完整事件数据保存在browser.jsonl；没有根据后端代码补写未观察事件。

Vue实际显示 Run #164 COMPLETED、3个完成Step、最终17天答案与真实文件名。localStorage保存 taskId123/runId164；截图和DOM文本已保存。该存储值不等于刷新恢复成功。

23:52:12.984（北京时间）附近，观测器尝试输出 persistedRun 的 JDBC Map 时出现时间类型JSON序列化异常，之后关闭了完整应用。主JSONL保留原异常及 finalBudget.stopped=true：这是观测器 catch 调用 fail 的结果，不是工具预算超额、供应商错误或Run失败。未覆盖或重写该失败证据。

随后用另一个无Spring Context、无模型Bean、无Consumer、只读DataSource的审计器补采已有Run/Step，时间值转换为字符串后落盘；审计通过。该补采没有重新运行Agent或供应商请求。

**页面刷新恢复：NOT VERIFIED。** 未在后端已关闭时伪造恢复成功，也未重启以重置预算。下次仅需单独授权免费只读恢复验证，不应为补此项创建第二个付费Run。

## I. 数据、Git与服务收尾

| 数据表 | 执行前 | 执行后 | 允许新增 |
| --- | ---: | ---: | --- |
| agent_task | 12 | 13 | Task123 |
| agent_run | 7 | 8 | Run164 |
| agent_step | 16 | 19 | Step369～371 |
| agent_approval | 0 | 0 | 无 |
| vector_store | 1 | 1 | 无 |

所有旧业务行的逐行摘要、向量ID/正文/metadata/完整向量摘要均一致；历史Run状态不变。没有删除、更新或重建历史数据、向量表或索引。新增Run已终态，无待恢复审批。

原40个候选文件逐一SHA256一致，真实.env字节一致。本轮只新增本报告与5个QA证据文件：最终46个待处理文件（6 tracked修改、40 untracked），暂存区为空，HEAD不变。未改业务代码、真实.env或生产配置，未暂存/commit/push；未匹配到本机配置凭据值泄露。

完整后端已由观测器关闭，本轮Vue服务和独立浏览器会话随后关闭；基础设施和Social Browser保持原状。没有为清零额度重启后端。

384后端、55前端测试及Maven/Vite成功是此前免费预检记录，**不是本轮重新运行的测试结果**。本轮实际执行的是一次真实应用E2E与只读数据审计，未运行未隔离的全上下文JUnit测试。

## J. 可复核证据

| 文件（本目录下qa-evidence/） | SHA256 |
| --- | --- |
| 2026-10-23-full-vue-rag-live.jsonl | 90DA657D9F758DBE263FBF90AD002739A97DA85049EE211685443BBE3916E9F0 |
| 2026-10-23-full-vue-rag-browser.jsonl | 58F0F470805E9D6DCA2E7BAA3EA5EE2849516802CF13B06CE290F4C3539B5D4E |
| 2026-10-23-full-vue-rag-persistence.jsonl | 8618C4542213A479092E48E900076C14207838D36EC2DD0C9FDE104CD0670552 |
| 2026-10-23-full-vue-rag-supplement.jsonl | 21561479D41D6C92415B644EFF75D92C944B1C62EA2C51695E88D8799358BB47 |
| 2026-10-23-full-vue-rag-result.png | F2C93CE8E8B8D42ADD44A04C1008D9DFAEC0A9E8A7CEF3B1CCAA0C9ED72BC653 |

不含API Key、Authorization、Cookie、数据库密码或完整向量。主JSONL保留原始观测失败；persistence/supplement是只读补证，不是第二次Agent执行。

## K. 下一步与未验证范围

建议下一轮先免费修正项目外观测器的时间序列化，再在明确禁止模型请求的前提下，只读取Run164并验证Vue刷新恢复；不需要重做本轮付费测试。仍未验证长任务续期/恢复、供应商异常、高并发、多文档排序、无答案拒答、真实Browser Write等，不能宣称生产可用或exactly-once。

本轮停止，不追加任何问题或付费调用，不自动提交或推送。

## L. 2026-10-24 免费只读刷新恢复补验

补验报告：`qa-run164-refresh-recovery-2026-10-24.md`。没有重新执行模型、工具或 AgentRun。

- 原 Run #164 仍为 COMPLETED，Step #369～371 均 COMPLETED；真实 GET API、MySQL 与 SSE snapshot 的答案、来源和步骤一致。
- 独立浏览器仅通过现有 `agentflow.activeRun` 保存 taskId=123/runId=164；没有注入 Run、Step 或回答。Vue 首次从 API 恢复成功，随后真实刷新再次 GET 恢复，同一状态、三个 Step、完整答案“17 天”和来源 `AgentFlow-QA-CIP-482.txt` 均未丢失。
- 终态 Vue 按现有实现使用 GET 恢复。额外的浏览器只读 EventSource 实际收到同一 Run 的 snapshot；该项不冒称重新验证活动 Run 的 live SSE。
- 项目外观测器注册 JavaTimeModule 后，原 LocalDateTime 异常可离线复现、修复后的嵌套日期与 null 序列化通过，实际 JDBC Run/Step 也完整落盘。未修改 AgentFlow 业务代码。
- 本轮 Chat=0、Embedding=0，模型请求拦截计数=0，浏览器及服务端业务写请求=0；Task/Run/Step/Approval/vector_store 始终为 13/8/19/0/1，全业务行及向量摘要一致。
- 2026-10-23 的原始 JSONL、截图和异常证据全部保留。累计 PASS 基于两轮证据，不能写成本轮重做了付费 E2E。
