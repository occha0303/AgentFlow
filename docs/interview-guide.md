# AgentFlow 面试讲解指南

适用范围：本地单用户 V1，真实 Calculator 与完整 RAG 应用 E2E 已通过。测试数量、耗时和 Token 均取自已归档记录，不代表生产性能、覆盖率或一般模型准确率。

建议先展示 [Demo](demo-script.md)，再选 2～3 个工程问题展开。不要把固定 PLAN / EXECUTE / FINALIZE 骨架说成自主规划系统，也不要把进程内 QA 限额说成计费平台。

## 1. 为什么分离 Task / Run，而不是在 HTTP 中同步执行？

**问题与原始风险**

模型、工具和网络耗时不确定。在 HTTP 线程中执行整个任务，会长时间占用 Tomcat 请求线程，增加超时和重复点击风险。把任务定义与一次执行混在一起，也难以保存重试历史和解释哪个结果对应哪次操作。

**方案**

Task 保存任务定义；每次启动创建独立 QUEUED Run，Step 记录固定执行骨架与工具轨迹，Approval 保存需人工确认的动作快照。Run 提交到 MySQL 后发送 runId，Consumer 根据数据库真实状态执行。Retry 创建带 retryOfRunId 的新 Run，保留旧结果和审批；不能沿用旧批准自动重做副作用。

HTTP202 在持久化接受后返回，不等待 LLM 完成。但初次 MQ 发送是同步尝试，仍可能等待发送超时，不能说“所有请求都立即返回”。业务状态为 QUEUED → RUNNING → COMPLETED / FAILED，审批分支经过 WAITING_APPROVAL。

**核心代码**

- [AgentTaskController](../backend/src/main/java/com/agentflow/backend/task/controller/AgentTaskController.java)
- [AgentRunService](../backend/src/main/java/com/agentflow/backend/run/service/AgentRunService.java)
- [消息 Producer](../backend/src/main/java/com/agentflow/backend/run/messaging/AgentRunExecutionProducer.java)

**证据**

[完整 RAG 实测](qa-full-vue-rag-live-2026-10-23.md)：Vue 发起 Run164，202 用时492.1ms；实际观察 QUEUED / RUNNING / COMPLETED，模型结果及三个 Step 落库。此耗时只是单次样本。

**局限**

没有调度优先级、全局排队 SLA 或跨标签页请求幂等键。Task 的 title 同时作为任务内容；旧 Task.status 不是单次执行的权威状态。

**面试简答**

“我把用户要做什么和每次怎么执行分开保存。HTTP 先持久化 Run，再交给 MQ Worker；前端按 runId 追踪状态。这样模型耗时不会一直占用整个请求生命周期，失败重试也不会覆盖旧执行记录。不过当前接受请求仍包含一次 MQ 同步发送，并非严格即时返回。”

## 2. MQ 消息丢失、重复投递和 ACK 丢失怎么处理？

**问题与原始风险**

MySQL 提交成功、发送前进程退出，会留下未投递的 Run。发送异常可能只是 ACK 丢失，消息实际上已被 Consumer 执行；如果立即把 Run 标为失败或创建新 Run，可能覆盖结果或重复副作用。

**方案**

消息只带 runId，执行数据以 MySQL 为准。Producer 检查 SEND_OK；ACK 不确定时保留已接受的 Run，不覆盖 Consumer 结果。QueuedRunDispatchScheduler 每60秒扫描老于60秒、尚未开始的 QUEUED 记录，以同一 runId 补投，发送前重新读取状态；使用轮转小批次、时间预算并在失败后停止本轮扫描。

重复投递先过数据库状态判断，再取得 Redis Lease 和条件状态转换。RUNNING / 终态消息不会重复运行；仍有资格执行但租约忙的消息交还 MQ 重投，包含审批恢复与旧 Worker 释放锁之间的竞争。

**核心代码与回归**

- [Producer](../backend/src/main/java/com/agentflow/backend/run/messaging/AgentRunExecutionProducer.java)、[Consumer](../backend/src/main/java/com/agentflow/backend/run/messaging/AgentRunExecutionConsumer.java)
- [QUEUED 补投](../backend/src/main/java/com/agentflow/backend/run/service/QueuedRunDispatchScheduler.java)
- [接受与发送回归](../backend/src/test/java/com/agentflow/backend/run/service/AgentRunDispatchTests.java)
- [补投回归](../backend/src/test/java/com/agentflow/backend/run/service/QueuedRunDispatchSchedulerTests.java)

**证据**

[2026-10-13 QA](qa-2026-10-13.md)记录了真实 MySQL / MQ / Redis、Mock AI 下的发送后注入 ACK 异常与补投验证；它不是一次真实模型故障注入。Run164 的真实执行记录了队列 offset 增长与 Consumer 获取租约，但没有单独捕获 Producer ACK / 消息 ID，不能补写。

**局限**

没有事务 Outbox。补投提供至少一次调度修复，不是 exactly-once。审批决策提交到发送之间仍有崩溃窗口，需要显式人工恢复；不会自动重放已批准的任意外部写操作。

**面试简答**

“我把发送超时当作结果未知，而不是消息一定没到。接受记录继续保留，用同一 runId 补投，再靠数据库状态和租约控制重复执行。这样避免 ACK 丢失后新建执行造成重复副作用，但它仍不是跨 MySQL 和 MQ 的原子事务。”

## 3. Redis Lease 如何约束旧 Worker，为什么还不能叫强一致锁？

**问题与原始风险**

Worker 失去租约后，如果继续刷新心跳、调用工具或保存结果，可能与新的执行者冲突。单纯 DEL 锁还可能删除别人新获得的锁。

**方案**

SET NX + TTL 获得随机令牌；Lua 仅在令牌相同的情况下续期或释放。默认 TTL900秒、续期间隔最多60秒。Watchdog 续期失败或无法确认所有权时失败关闭、停止心跳并中断等待中的 Worker；工具回调执行前后和最终持久化前再次检查原令牌。关闭 Watchdog 会取消任务，避免晚到定时器中断复用后的 MQ 线程。

MySQL 使用条件状态更新。Recovery 每60秒检查 stale RUNNING，超过600秒且无租约时将 Run 与未完成 Step 一起标失败；不把 WAITING_APPROVAL 当卡死，也不自动重新执行。

**核心代码与回归**

- [Lease / Lua](../backend/src/main/java/com/agentflow/backend/run/service/RunExecutionLockService.java)
- [Watchdog](../backend/src/main/java/com/agentflow/backend/run/service/RunExecutionWatchdog.java)
- [工具执行权检查](../backend/src/main/java/com/agentflow/backend/ai/tool/GuardedToolCallback.java)
- [Recovery](../backend/src/main/java/com/agentflow/backend/run/service/RunRecoveryScheduler.java)
- [Watchdog 测试](../backend/src/test/java/com/agentflow/backend/run/service/RunExecutionWatchdogTests.java)、[锁测试](../backend/src/test/java/com/agentflow/backend/run/service/RunExecutionLockServiceTests.java)

**证据**

安全测试覆盖令牌续期/释放、失锁停止与线程清理。[Run164](qa-full-vue-rag-live-2026-10-23.md)真实观察获取/释放，结束后锁不存在；任务较短，未覆盖实际长任务续期和失锁故障。

**局限**

这是协作式取消，不是数据库 fencing token。执行权检查和后续写入之间存在竞态；已经发出的 HTTP 请求或外部副作用不能撤销。Redis 丢失时不能证明外部动作未发生，人工 Retry 前必须核实。

**面试简答**

“我没有把 Redis 锁当成永久执行权。Worker 需要持续证明仍持有原令牌；失败就停止后续工作，工具和保存边界也检查。但因为没有数据库 fencing token，检查到写入间仍有窗口，所以我明确保留了这一限制。”

## 4. DeepSeek 为什么返回多个 tool_calls？如何控制预算并保持消息协议？

**问题与原始风险**

真实请求已携带 parallel_tool_calls=false，DeepSeek 仍返回两个 searchKnowledge。能确认的是服务端返回行为不满足本地单次检索预期，不能仅凭结果认定 Spring AI 序列化错误，也无法从客户端证据解释供应商内部决策。

Spring AI 的工具调用处理会围绕模型响应执行回调并继续请求模型。若直接允许整批调用，可能消耗多次查询 Embedding；若只删除第二个工具响应，后续消息又可能缺少对应 tool_call_id。

**方案**

仅在 bounded-rag-qa 注册自定义 RagQaToolCallingManager。执行前检查整个调用集合的名称/ID与参数，按确定性顺序选最多一个合法知识查询；其余返回明确 INVALID_ARGUMENTS 或 SKIPPED / BUDGET_EXCEEDED，不执行回调，也不编造检索事实。所有 tool_call_id 均有配对响应。

一次 Run 门禁在创建 Run 前预留并绑定 ID；工具与实际 HTTP 边界分别限制一次检索、一次 Embedding、两次 Chat。第二轮继续要工具会停止，不追加第三次模型请求。未知工具与写操作不执行。此策略不替换正常模式的工具管理器。

**核心代码与回归**

- [RagQaToolCallingManager](../backend/src/main/java/com/agentflow/backend/ai/qa/RagQaToolCallingManager.java)
- [RagQaBudget](../backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java)、[HTTP Boundary](../backend/src/main/java/com/agentflow/backend/ai/qa/RagQaHttpBoundary.java)
- [配置接入](../backend/src/main/java/com/agentflow/backend/ai/qa/BoundedRagQaConfiguration.java)
- [多调用测试](../backend/src/test/java/com/agentflow/backend/ai/qa/RagQaToolCallingManagerTests.java)、[一次 Run 门禁](../backend/src/test/java/com/agentflow/backend/ai/qa/RagQaOneRunGateTests.java)

**证据**

[免费修复回归](qa-rag-multitool-budget-fix-2026-10-20.md)、[真实供应商复测](qa-live-deepseek-rag-budget-fix-2026-10-21.md)及[Run164](qa-full-vue-rag-live-2026-10-23.md)均有对应记录。Run164 首轮两个调用，实际执行1、跳过1；第二轮 HTTP200 / stop，回答来自真实检索。

**局限**

进程内限额重启重置，不适用于多实例全局预算。HTTP 发送尝试数不等于可确认计费次数，更不是人民币硬上限。限制输出256 Token 也可能影响内容完整性。

**面试简答**

“供应商参数只是提示，我在本地执行边界落实预算。多个调用只执行一个合法查询，其余明确返回预算跳过，同时保留每个调用 ID 的响应，保证模型消息协议完整。真实测试证明第二轮能接受这种历史并基于唯一检索结果回答。”

## 5. 百炼 Embedding 与 PGvector 的 1536 维和协议问题如何解决？

**问题与原始风险**

只设置 PGvector dimensions 不会让模型请求携带 dimensions；百炼模型可能返回默认维度，导致与已有1536维列不一致。此外文档允许 usage 只有 total_tokens，SDK 便捷访问器读取缺失 prompt_tokens 时会失败，不能把合法响应误判为失败或补成0。

**方案**

显式绑定 Spring AI Embedding dimensions 与 encoding-format=float，用独立 URL/Key/model，最终路径为 /compatible-mode/v1/embeddings。CompatibleOpenAiEmbeddingModel 在局部映射使用可选字段读取实际 usage；保持 total-only 合法、缺失 unavailable、真实零值0，不影响 Chat 元数据路径。

ValidatedEmbeddingModel 限制每个 HTTP 批次最多10条，并检查返回数量、索引、有限数值和每条实际维度；全部批次由 PG 事务保护，任何失败回滚本次索引。显式维度使启动不需要付费探测；已有列不匹配时停止，不自动改列、删索引。

**核心代码与回归**

- [Embedding 兼容层](../backend/src/main/java/com/agentflow/backend/knowledge/embedding/CompatibleOpenAiEmbeddingModel.java)
- [向量校验](../backend/src/main/java/com/agentflow/backend/knowledge/embedding/ValidatedEmbeddingModel.java)
- [PG 配置](../backend/src/main/java/com/agentflow/backend/knowledge/config/PgVectorConfiguration.java)
- [入库事务](../backend/src/main/java/com/agentflow/backend/knowledge/service/KnowledgeIngestionService.java)
- [Fake HTTP 协议测试](../backend/src/test/java/com/agentflow/backend/knowledge/embedding/EmbeddingCompatibilityHttpTests.java)、[向量存储验证](../backend/src/test/java/com/agentflow/backend/knowledge/config/ValidatedEmbeddingStoreTests.java)

**证据**

[兼容性修复报告](qa-rag-embedding-compatibility-2026-10-19.md)包含1536/1024、total-only、gzip、批处理及回滚的 Fake 验证；[真实一次探针](qa-live-bailian-embedding-2026-10-20.md)返回1条1536维、prompt/total24。后续 Run164 真实查询向量1536维，命中原文档，Embedding用量17。

**局限**

事务能回滚向量写入，不能退还已经发生的 Embedding 费用。同维度不同模型的向量也不能混用。当前检索 topK5，无文档/租户过滤；单 Chunk 命中不能证明排序质量。

**面试简答**

“我同时验证请求参数与实际返回维度，而不是只相信配置。协议兼容修复局限在 Embedding 映射层，保留缺失字段语义；批次结果经过校验再入库，上传各批次在同一 PG 事务中完成，失败不留下部分索引。”

## 6. 为什么同时用 SSE 与 polling，刷新如何恢复？

**问题与原始风险**

SSE 是传输连接，不是持久状态；网络断开、浏览器不支持 EventSource、旧请求晚到，都可能使前端显示错误 Run。只保存在内存的页面状态刷新后也会丢失。

**方案**

MySQL 是恢复源。页面仅把 taskId/runId 选择保存到 localStorage，刷新后真实 GET Run、Step、Approval，不缓存伪造的答案。活动 Run 使用 SSE；断流或 EventSource 缺失时切换串行5秒 GET polling，并以运行会话标识屏蔽旧回调。只有有效 snapshot 恢复后停止 fallback，不仅看 socket open；切换 Run 或卸载时取消流、定时器和旧请求影响。

服务端发送异常与业务事务隔离，清理坏连接，不让订阅者异常改变已提交 Run。终态刷新走 GET，本身不会为了显示结果重新执行模型。

**核心代码与回归**

- [Vue 工作台](../frontend/src/App.vue)、[串行追踪辅助](../frontend/src/api/runTracking.ts)
- [SSE 发布器](../backend/src/main/java/com/agentflow/backend/run/service/RunEventPublisher.java)
- [真实组件回归](../frontend/tests/appRunTracking.test.mjs)、[追踪单元测试](../frontend/tests/runTracking.test.mjs)、[API 超时测试](../frontend/tests/apiClient.test.mjs)

**证据**

前端55项历史免费测试包含 EventSource 完全不存在、构造失败、切换 Run 和清理。[Run164 实时](qa-full-vue-rag-live-2026-10-23.md)实际收到 snapshot1、run-status2、step-update6、result-ready1；[刷新补验](qa-run164-refresh-recovery-2026-10-24.md)通过 GET 恢复同一结果，另显式 EventSource 读取历史 snapshot，模型请求0、业务数据不变。

**局限**

SSE 是单实例、尽力通知；没有持久事件日志、跨实例分发或 Last-Event-ID 事件回放。发送异常隔离不等于同步 SSE 写变成非阻塞。当前无历史 Run 选择器，恢复的是保存的单个选择。

**面试简答**

“我把 SSE 当实时体验，把 MySQL 和 GET 当恢复来源。页面断流能退回串行查询，刷新只保存并恢复 runId，不重跑任务；还用会话标识阻止旧请求覆盖新选择。真实测试把活动事件与终态刷新分开验证，没有把 snapshot 当事件回放。”

## 面向不同岗位的选题

- **AI Agent**：用真实 Tool Calling、Embedding 协议适配和多调用预算说明“模型不可靠时应用如何保持边界”；引用真实调用数、来源和不足。
- **Java 后端**：重点讲 ACK 不确定性、同 ID 补投、租约丢失与事务边界，主动说明 Outbox / fencing 缺口。
- **全栈 / 前端**：讲 Run ID 贯穿 API / SSE / GET、旧响应隔离、断流降级和刷新恢复，用真实组件测试与浏览器证据支撑。
- **技术产品 / AI 产品**：说明执行完成与内容质量的区别、审批与预算如何限制风险，以及如何把验收拆成“工具执行、来源、结果、恢复”可观察条件。

可使用的真实量化证据是384项后端安全测试、55项前端测试以及上述单次 E2E 数据；不要推导覆盖率、生产用户量、节省成本比例或吞吐量。
