# Full Application RAG E2E：一次 Run 门禁与免费就绪验收

日期：2026-10-23（Asia/Shanghai）。基线 main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed。本轮中断后检查现场继续，保留既有35个待处理文件及本轮部分修改。没有真实DeepSeek/百炼请求，没有新建真实Task/Run，没有commit/push。

## A. 结论与验证边界

**免费准备：通过。完整付费Vue RAG E2E：尚未执行，等待单独授权。**

真实完整应用已按bounded-rag-qa启动并成功提供只读HTTP；进程内确认Primary Manager为RagQaToolCallingManager、AgentRunService引用同一个严格RagQaBudget、历史Run没有执行资格。启动到关闭期间Chat/Embedding应用调用及网络HTTP计数均为0。

Vue实际渲染12条历史Task，浏览器真实EventSource收到了Run7的snapshot（FAILED、2个Step）。这不是活动RAG Run的Live SSE验证，不能替代新Run、模型、Step写入及最终页面恢复的真实验收。

## B. 一次执行门禁

仅bounded-rag-qa配置工厂创建RagQaBudget(true)。默认构造器保留原有隔离工具测试/历史探针逻辑，但完整Spring应用的QA Bean明确为严格模式；正常及Calculator模式不创建此Bean。

1. AgentRunService完成Task存在和Chat配置检查后，在任何Run INSERT前原子预留唯一创建名额，Task title必须以`QA `开头。
2. INSERT获得runId后立即绑定授权ID，再发布事件/发送MQ，避免Consumer抢先执行未绑定的Run。
3. 重复点击、并发POST和第二次创建均在INSERT前拒绝；重复请求不会中止正在合法执行的Run。创建结果不确定或失败也不退还名额，不可自动重新提交。
4. Retry接口在查询/插入业务数据之前返回409。非授权runId的MQ消息在Consumer调用的canProcessMessage前置检查中被忽略，executeRun入口也检查ID；不允许历史审批恢复绕过此入口执行外部动作。
5. 已有MySQL条件状态转换、Redis Lease与Watchdog仍保留。相同授权Run不能再次进入模型预算scope，未知线程/重复登记fail closed。
6. 严格模式会话总量最多2 Chat应用调用/2 Chat网络HTTP、1 Embedding应用调用/1 Embedding网络HTTP、1实际KnowledgeSearchTool。工具执行前与实际网络发送前分别预留，失败不退款。
7. 禁止上传及独立Embedding probe；只注册KnowledgeSearchTool，不注册Calculator、WebSearch、Browser、URL Reader或写工具。SDK retry=0、HTTP连接重试/重定向关闭；Chat60秒、Embedding30秒、max_tokens256。
8. QA profile自身配置parallel-tool-calls=false，配置绑定测试通过；这只是供应商提示，不是调用数保护。真正限制来自本地Manager、工具scope和HTTP门禁。

没有增加分布式事务或全新运行框架。门禁不等于用户认证、跨进程预算、exactly-once或人民币金额硬上限。

## C. 实际应用接入

Vue → Task API → AgentRunService.requestRun → 唯一名额/绑定runId → RocketMQ Producer → Consumer状态/授权检查 → Redis Lease/Watchdog → PLAN/EXECUTE → AgentAiService → 自动配置ChatClient/ToolCallingAdvisor → Primary RagQaToolCallingManager → 百炼/PGvector → 第二轮Chat → EXECUTE摘要/FINALIZE/Run resultText → SSE → Vue。

没有替换正常业务Advisor。此前自动配置Builder的Fake闭环继续通过，本次完整应用启动进一步证明Manager及门禁Bean真实装配，而不是只存在于测试辅助代码中。真实MQ触发这次新RAG Run尚未执行。

## D. 来源持久化与最小修复

- PGvector保留完整Chunk、documentId、sourceFileName/source、contentType及向量；只读预检确认目标documentId为6ec44586-22a3-4622-84f5-ec0432174680，Chunk为2664ef8e-e6e6-4210-8399-4a66636020a9，来源AgentFlow-QA-CIP-482.txt，实际1536维。
- KnowledgeResult/KnowledgeSearchTool目前向模型传递Chunk内容和sourceFileName，未把documentId/Chunk ID加入工具契约或MySQL引用表。
- 修复：仅RAG QA下将摘要顺序改为“执行/跳过计数 → 真实来源 → 查询 → 逐调用ID决策”。避免长tool_call_id优先占满240码点详情预算而挤掉本次短文件名。
- Fake真实结果的metadata.diagnosticSummary与toolUsageDetails送入实际createOutputSummary方法，验证总1269 Token与来源同时保留，摘要不超过500字符。长ID专用测试也通过。
- MySQL实际设计持久化EXECUTE有限摘要及Run完整最终回答；模型若在最终回答引用文件，Vue可展示并据文件名定位来源，但不是可点击、可证明全文引用的结构化引用系统。多个/很长文件名、查询或逐ID详情仍可能截断。完整Chunk和documentId仍在PGvector，不声称已复制进AgentStep。
- 本轮没有新建Run，故上述新Run/Step写入仅有代码/Fake证据，不是本轮真实数据库持久化PASS。旧历史数据及先前脱敏证据未改写。

## E. usage复验与新发现的协议缺口

两轮均有usage、任一轮缺失、真实零值、gzip、单/多工具及SKIPPED闭环均通过Fake测试。缺失值不补0，独立字段严格求和；Chat与Embedding用量分开。

新Fake用例曾复现两处错误：Chat响应只有total_tokens时，Spring AI2.0.1的OpenAiChatModel.getDefaultUsage仍强制读取prompt_tokens并抛OpenAIInvalidDataException。最初59项定向测试有2项错误，未将其描述为PASS。

最小修复仅在RAG QA HTTP Boundary：先保存原始响应元数据；对不完整usage对象，从交给SDK的有界响应副本中移除该对象，不伪造prompt/completion字段，不改内容、工具调用或finish_reason。最终应用统计从原始HTTP观测取实际total，缺失的input/output仍为null。正常模式、Calculator和Embedding客户端不受此适配影响。

修复后严格一次Run Fake场景得到2 Chat/1 Embedding、1实际检索、1 SKIPPED；两轮total-only合计1269，input/output unavailable。真实零与total-only零均明确保留为0。此处数字是Fake夹具，不是本轮真实账单或用量。

## F. 零付费环境与启动烟测

最初Docker管道不可用；用户重新执行后Docker Desktop29.5.3已可连接，但AgentFlow五个容器停止。只正常启动已有mysql/pgvector/redis/nameserver/broker，不重建、不删卷、不停止其他项目。Social Browser原有两个容器未动。

MySQL/PGvector healthy，Redis PING=PONG，RocketMQ5.3.2集群Broker activated=true。启动应用前业务Consumer Group不在线，历史非终态Run和PENDING/APPROVED审批均0，8080/5173没有其他AgentFlow服务。

先复用隔离干跑只读核对文档和历史行，模型请求0。随后使用项目外专用FullRagReadonlySmoke入口启动真正Spring Boot应用，检查完整Bean装配并只GET接口，不运行全上下文JUnit集成测试。

首份烟测脚本误用/health，而Controller实际为/api/health，断言失败，脚本自动关闭应用；该失败证据保留。没有模型请求，没有为清零付费额度重启。改正外部脚本地址后，另存v2证据，未修改业务Controller。

| 只读项目 | 实际结果 |
| --- | --- |
| /api/health | HTTP200 |
| /api/tasks | HTTP200，12条 |
| /api/runs/7 | HTTP200，FAILED |
| /api/runs/7/steps | HTTP200 |
| /api/runs/7/events | HTTP200，text/event-stream，snapshot含FAILED |
| 完整应用Manager | RagQaToolCallingManager |
| 严格一次Run门禁 | true，AgentRunService注入同一Budget |
| Chat/Embedding计数 | 启动及结束均0，stopped=false |

前端Windows PowerShell的npm包装器首次误传Vite参数，改用npm.cmd后正常启动。实际命令为`npm.cmd run dev -- --host=127.0.0.1 --strictPort`，URL http://127.0.0.1:5173/。

按agent-browser技能使用独立临时浏览器会话，只打开页面，不点击创建/Run/Retry/上传/审批。实际DOM标题AgentFlow、任务行12；浏览器EventSource GET /api/runs/7/events收到snapshot、runId7、FAILED、2个Step。没有验证活动Run事件或新RAG结果的刷新恢复。

完成后关闭本轮浏览器与前后端，8080/5173已释放。基础设施保持运行。只读烟测最终表数量均为Task12/Run7/Step16/Approval0/vector1，全部历史行和向量摘要一致，.env字节一致。

证据：

- 首次脚本失败（14事件）：qa-evidence/2026-10-23-rag-app-readonly-smoke.jsonl。
- 成功烟测（19事件）：qa-evidence/2026-10-23-rag-app-readonly-smoke-v2.jsonl；SHA256=37456055D79D5A4690D0E0BE32248B3AF92C7F86615CA5E92D89E36183D3971C。
- 浏览器截图在项目外：C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/agentflow-rag-readonly-20261023.png。

## G. 免费测试与构建

- 修复后定向59项通过。
- 最终安全范围42类、384项通过，0失败/错误/跳过。包含新增一次Run门禁7项、Fake total-only与零值等3项，相比374增加10项。
- 排除AgentflowBackendApplicationTests，未绕过独立集成测试门禁；本轮完整应用只读烟测是单独授权的应用启动检查，不是将未隔离JUnit测试强行标PASS。
- Maven package成功；最终配置冻结后的安全套件再次通过384项，最终打包成功。
- 前端未修改，仍额外执行测试。首次本机HTTP超时用例未通过；具备本机网络权限的单独复跑55/55通过，根因未稳定复现，不断言一定是代码或权限问题。保留为测试时序/环境风险，不修改无关前端实现。
- Vite build成功；仍有大于500kB的bundle提示，不作为构建失败，不在本轮拆包重构。

## H. 文件范围与Git保护

修改原35个待处理文件中的7个：

- backend/src/main/java/com/agentflow/backend/ai/qa/BoundedRagQaConfiguration.java
- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java
- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaHttpBoundary.java
- backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java
- backend/src/main/resources/application-bounded-rag-qa.properties
- backend/src/test/java/com/agentflow/backend/ai/qa/BoundedRagQaConfigurationTests.java
- backend/src/test/java/com/agentflow/backend/ai/qa/KnowledgeParallelCallingQaTests.java

新增待处理路径：

- backend/src/main/java/com/agentflow/backend/run/service/AgentRunService.java（此前已tracked，本轮新增修改）
- backend/src/test/java/com/agentflow/backend/ai/qa/RagQaOneRunGateTests.java
- docs/qa-evidence/2026-10-23-rag-app-readonly-smoke.jsonl
- docs/qa-evidence/2026-10-23-rag-app-readonly-smoke-v2.jsonl
- 本报告

最终40个候选文件（6个tracked修改、34个untracked），暂存区为空；原35个均保留，未修改真实.env或任何旧QA报告。逐文件哈希比较确认仅上述7个原候选文件发生必要修改，其余28个原候选文件内容不变；.env哈希一致。40个候选文件未匹配到本地配置密钥值，未发现禁提路径，空白检查通过（只有LF/CRLF提示）。旧35文件提交规划是历史记录，新增门禁/证据应在下一轮Git审查时重新纳入，未自动暂存/提交/推送。

## I. 下一轮唯一真实Vue RAG计划（本轮不执行）

1. 单独取得付费授权；重新只读检查基础设施、CIP-482、历史非终态Run/审批/消息和唯一Consumer，确认没有其他本地客户端提交任务。
2. 启动一个bounded-rag-qa后端和Vue；确认严格Bean、实际HTTP计数0。启动方式为backend目录`./mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=bounded-rag-qa`（PowerShell建议引用完整-D参数），前端使用上述npm.cmd命令。不使用已运行过的旧live探针来代替应用路径。
3. 从Vue创建一个QA空格前缀的Task。当前title就是任务Prompt，没有独立Prompt字段；使用以下文本，不含答案：

> QA 请根据已上传的 CIP-482 文档，回答该项目的运行日志保留期限是多少天，并指出来源文件。如果文档没有提供答案，请明确说明。

4. 只点击一次Start Run；记录202/runId/耗时、QUEUED/RUNNING/终态、Consumer/Lease、真实工具ID/参数、执行/跳过响应、Embedding1536、真实PGvector来源、最终17天答案、每轮usage/finish_reason及Trace。最多1 Run、2 Chat、1查询Embedding、1实际工具，预算目标¥0.10不是金额硬限制。
5. 观察浏览器snapshot/run-status/step-update/result-ready，未实际看到的事件记NOT OBSERVED；检查MySQL PLAN/EXECUTE/FINALIZE与resultText，再刷新Vue验证恢复；前后核对旧数据和vector_store。不上传、不调用Search/Browser、不追加第二个问题。

## J. 剩余风险与停止条件

- 门禁是进程内状态，重启会丢失授权ID及计数；重启后历史Run不会自动获得新授权。不可为失败重启清零再试；多实例各自有预算，必须仅一个后端。Redis Lease不是跨实例金额/请求预算。
- 已在途HTTP请求不能因后来预算失败而撤销；本地无法知道供应商是否已计费。预算限制后续发送，不承诺撤销已发生费用或exactly-once。
- 阻止模型调用不等于整个应用的身份权限系统。正常调度器仍存在，必须保持启动前历史任务检查；不得利用QA模式操作旧审批或业务数据。
- 仅一个短QA文档，不能证明多文档排序、无答案拒答、权限隔离、高并发和生产可用。
- 401/402/400/429、超时、工具/协议/维度错误、预算触发、第二轮继续要求工具、请求计数不明或意外后台执行时立即停新增请求；不自动Retry。POST不确定时先查既有Run，不能重复提交。

判断：免费代码与启动准备已就绪（READY，限下一轮重新核对环境并明确授权后执行）；完整付费Vue RAG仍未验收。当前应用已停止，不自动进入真实测试。
