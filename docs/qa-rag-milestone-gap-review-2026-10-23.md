# Real RAG Milestone：最终缺口分析与 Git 就绪审查

日期：2026-10-23（Asia/Shanghai）。本任务在2026-10-22完成usage修复及测试，2026-10-23续接完成打包、文件审查和提交规划。基线 main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed；未commit/push。本轮没有真实供应商请求、业务数据库操作或应用服务启动。

## A. Token usage 为 null 的准确原因

本地安装的Spring AI2.0.1字节码与新增回归一致证明：

1. DeepSeek原始HTTP响应有usage；2026-10-21真实证据两轮分别为443/101/544及668/57/725，总1269 Token。
2. SDK原始CompletionUsage由Spring AI映射进入每轮ChatResponse，仍保留nativeUsage。
3. ToolCallingAdvisor在每轮调用UsageAccumulator.addRoundResponse，最终applyAccumulatedUsage；UsageCalculator.getCumulativeUsage生成新的DefaultUsage，数值真实累加，但构造时nativeUsage明确传null。
4. 项目AgentAiResponseMetadata.from只接受nativeUsage instanceof CompletionUsage，避免把Spring AI默认0或部分聚合值当成真实完整用量，因此最终Token字段变为unavailable。
5. 自定义RagQaToolCallingManager保留ChatResponse/Generation元数据，不是它清除了usage。数值没有在HTTP解析时丢失；问题是框架聚合改变来源类型后，RAG应用层没有HTTP观测补充路径。

差异：单轮普通Chat仍可读取SDK原始字段；多轮正常模式也可能出现相同unavailable限制。本轮不扩大修改正常模式。Calculator bounded-qa已有QaModelHttpBoundary/QaModelBudget逐HTTP补录，RAG此前没有。不能把先前1269补造为历史数据库已经保存的值。

## B. 最小修复与证据

修改4个既有文件：

- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaHttpBoundary.java：Chat网络响应保存状态；应用拦截器读取有界响应副本的元数据，兼容gzip，不消耗SDK正文，不保存请求体或凭据。
- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java：每个实际Chat HTTP尝试预留一项ChatObservation(sequence,status,metadata)，保留每轮来源；严格逐字段求和，任一轮缺失或溢出时该字段为null，真实0仍为0；不同Run不串用。Embedding用量不混入Chat合计。
- backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java：仅RagQaBudget非空时采用上述run_http元数据。
- backend/src/test/java/com/agentflow/backend/ai/qa/KnowledgeParallelCallingQaTests.java：新增9个参数化展开用例，覆盖1/2/5调用、gzip/普通响应、任一轮usage缺失及自动配置Builder真实装配。

新增backend/src/test/java/com/agentflow/backend/ai/qa/RagQaResponseMetadataTests.java，4项测试验证框架原生类型转换、真实0/缺失字段、溢出、跨Run隔离和不能借用估算SDK值。

新增合计13项免费测试；没有更换SDK、依赖、Advisor、状态机、数据库结构、正常供应商配置、Calculator QA或真实.env。业务代码修改仅3处，普通模式行为保持不变。HTTP观察有64KiB边界，过大或无法解析时记录unavailable，不编造用量。

## C. 真实应用路径审查

Vue创建Task（当前模型只有title，没有独立prompt字段）→ POST /api/tasks/{taskId}/run返回202和持久化Run → Producer发送runId → Consumer先检查MySQL状态、获取Redis Lease和Watchdog → AgentRunService条件更新QUEUED为RUNNING → PLAN/EXECUTE → AgentAiService → ChatClient默认ToolCallingAdvisor → Primary RagQaToolCallingManager → 一次真实KnowledgeSearchTool/Embedding/PGvector → 第二轮Chat → EXECUTE摘要/FINALIZE → MySQL resultText → result-ready/SSE → Vue；刷新由保存的runId和GET接口恢复。

- bounded-rag-qa可用于该路径：AgentAiService使用真实traceRecorder.runId建立同线程预算；只注册KnowledgeSearchTool。QA任务title必须以QA空格开头，否则会失败，不能直接使用无前缀普通任务。
- BoundedRagQaConfiguration只在对应profile提供Primary Manager。新增Fake测试直接取得ChatClientAutoConfiguration生成的Builder，不手动添加Advisor，确认两个调用只执行一次检索、另一个SKIPPED、第二轮成功，并取得正确usage与来源。该测试不是完整SpringBootTest/真实MQ验收。
- Manager对整个工具批次先校验、确定性执行首个合法调用，保留所有ID响应；未知/写工具、重复ID、全部无效参数在执行前失败。第二轮继续请求工具时不发送第三次Chat。
- Redis Lease/Watchdog与消费状态检查不依赖模型元数据；同Run重复消息由状态/租约防护，QA重复登记也失败。重试会创建新Run，但仍消耗同进程有限会话，不是免费追加额度。
- RunRecoveryScheduler只把过期RUNNING标FAILED，不自动重新执行模型；QueuedRunDispatchScheduler会重发旧QUEUED消息。审批恢复可直接进入BrowserWrite/MockWrite服务，不经过本次工具白名单。因此QA profile不是整个应用所有入口的账号写操作防火墙，启动前必须排除QUEUED/RUNNING/WAITING_APPROVAL、可恢复审批、积压消息和其他Consumer。
- 独立启动器没有上述Consumer、Recovery、Queued dispatch、业务写入或SSE；它另有2 Chat/1 Embedding且仅一次执行的拦截器。应用profile本身是每Run2 Chat/1查询Embedding、同进程最多2 Run/4 Chat/4 Embedding（包含上传和探针），不能将两者的会话上限混为一谈。
- 已显式配置1536维时PgVectorStore可使用已知维度初始化；源码未发现必需的启动模型请求。完整应用仍会执行SQL/向量库初始化和注册Consumer，不能据静态代码保证实际启动绝无外部调用，需下一轮零调用烟测核实。

## D. 剩余缺口与严重性

没有发现阻止本次候选文件安全保存/审查的P0，未发现需要重写架构的确定性业务故障。但不应立即发起完整付费应用E2E：

- P1/QA执行保护：应用profile缺少独立启动器那层“一次授权执行”的更紧会话门禁。下一步先免费准备仅本次Run的授权/限额覆盖和可审计HTTP观测，不能仅靠不点第二次按钮声称有2/1全会话硬限制。
- P1/验证缺口：真实MQ→RAG Run→数据库Step→Vue/Live SSE仍未验证；Fake装配成功不能代替完整真实应用验收。
- P2/Trace裁剪：AgentRunService将toolUsageDetails限制240码点、总摘要500码点。QA决策ID排在RAG query/sources之前，多个长ID可能使source摘要被截断。KnowledgeSearchTool确实记录sourceFileName，但不能声称完整来源元数据一定已入Step。最终Run resultText可保存完整带来源回答；documentId/ChunkId当前也不属于KnowledgeResult/工具摘要契约。本轮不扩大修改Trace或加表。
- P2/观测范围：正常非QA多轮usage仍可能unavailable；每轮ChatObservation为进程内数据，Run结果只带合计，数据库没有逐轮usage专表。进程重启会重置限额；不构成持久化预算或exactly-once。
- P2/RAG质量：当前只有1个Chunk，检索无tenant/document过滤；不能证明多文档排序、权限隔离、无答案拒答或生产可用。

## E. 最新免费验证

2026-10-22实际执行：

```powershell
.\mvnw.cmd -o '-Dtest=KnowledgeParallelCallingQaTests,RagQaResponseMetadataTests,BoundedQaTests,AgentAiResponseMetadataTests' test
.\mvnw.cmd -o '-Dtest=*Tests,!AgentflowBackendApplicationTests' test
```

定向59项通过。全安全范围41个正式测试类、374项通过，0失败/错误/跳过。2026-10-23续接读取正式XML复核一致，并执行：

```powershell
.\mvnw.cmd -o package -DskipTests
```

Maven BUILD SUCCESS，2026-10-23 16:07:04 +08。打包跳过测试不能当成再次运行374项。保留target中旧隔离门禁故意失败/跳过探针，不混入本次正式测试结果。

本轮未运行危险全上下文测试，不连接共享数据库/MQ，不调用DeepSeek或百炼。前端未改、未重跑；55项前端通过为此前历史记录。

## F. 证据等级

- 真实通过（历史）：百炼单请求1536维；TXT入库；KnowledgeSearchService真实语义检索；2026-10-21独立AgentAiService完成真实两轮DeepSeek+一次百炼+一次PGvector检索，17天/真实来源正确，多调用兼容VERIFIED。
- 免费Fake/Mock：本轮新增usage来源/合计、gzip、缺失/0/溢出、多个工具ID及自动配置Builder路径；已有预算耗尽、失败停止、来源传递、正常Calculator/非QA回归。
- 静态确认：真实Controller/Producer/Consumer/Lease/Step/SSE/Vue代码衔接和启动风险。
- 未验证：本轮修复后的真实供应商用量写入应用结果、完整RAG应用Run/SSE/UI、缺答案与多文档质量、供应商异常和并发能力。此前真实响应或耗时不能冒称新代码重新E2E通过。

四份旧JSONL证据已读取核验：toolcalling和serial均FAIL；retrieval和budget-aware均PASS。2026-10-21成功证据仍54事件，SHA256为E5B3ED49580C390B01749862626E4AAA9B78529F7AF5CA4763FD4F9F4AFC5B0A，未覆盖。

## G. 文件与安全审查

原33个待处理文件未删除，4个文件作上述必要修复；新增元数据测试及本报告2个文件，现共35个：5个tracked修改、30个untracked，暂存区为空。续接开始时34个候选文件另作哈希记录，结束再比对；没有其他业务开发或前端修改。

候选内容包括Model条件装配、10输入批次/数量/索引/1536维有限数值校验、PostgreSQL事务回滚、QA门禁与对应测试、历史失败/成功报告及脱敏证据。未混入临时端口/真实密钥/调试绕过。项目外单次启动器只用于验收，不作为产品代码提交。

.gitignore已排除.env、构建目录、日志及node_modules；候选路径不含数据库文件、Browser Profile/Cookie、上传目录或构建产物。fixture是专门创建的虚构QA文本，JSONL为明确保留的脱敏证据，不是可任意提交的原始运行日志。提交前仍应逐组查看cached diff并扫描敏感数据。

## H. 建议3组提交（仅规划）

不可将Manager、Budget、配置和相关测试强行拆开，它们相互引用。第一组保留baseline已有三参KnowledgeIngestionService，新增QA包装放第二组，避免第一组依赖未提交RagQaBudget。


### Commit 1：fix: align Bailian embedding compatibility and vector validation

文件9个：

- `backend/src/main/java/com/agentflow/backend/knowledge/config/PgVectorConfiguration.java`
- `backend/src/main/java/com/agentflow/backend/knowledge/config/EmbeddingCompatibilityConfiguration.java`
- `backend/src/main/java/com/agentflow/backend/knowledge/embedding/CompatibleOpenAiEmbeddingModel.java`
- `backend/src/main/java/com/agentflow/backend/knowledge/embedding/ReportedEmbeddingUsage.java`
- `backend/src/main/java/com/agentflow/backend/knowledge/embedding/ValidatedEmbeddingModel.java`
- `backend/src/main/resources/application.properties`
- `backend/src/test/java/com/agentflow/backend/knowledge/config/PgVectorConfigurationTests.java`
- `backend/src/test/java/com/agentflow/backend/knowledge/config/ValidatedEmbeddingStoreTests.java`
- `backend/src/test/java/com/agentflow/backend/knowledge/embedding/EmbeddingCompatibilityHttpTests.java`

职责：dimensions/float实际请求、total-only usage兼容、模型条件装配、10条批次、实际向量/数量校验。验证：EmbeddingCompatibilityHttpTests、PgVectorConfigurationTests、ValidatedEmbeddingStoreTests，外加安全套件/打包。依赖：已有27d45c9，无需第二组QA类。风险：专用v4适配有供应商协议边界；不能替代多文档/数据库真实回滚测试。

### Commit 2：fix: bound RAG QA tool execution and preserve HTTP usage

文件13个：

- `backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java`
- `backend/src/main/java/com/agentflow/backend/knowledge/service/KnowledgeIngestionService.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/BoundedRagQaConfiguration.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/RagQaHttpBoundary.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/RagQaToolCallingManager.java`
- `backend/src/main/resources/application-bounded-rag-qa.properties`
- `backend/src/test/java/com/agentflow/backend/ai/qa/BoundedRagQaConfigurationTests.java`
- `backend/src/test/java/com/agentflow/backend/ai/qa/BoundedRagQaTests.java`
- `backend/src/test/java/com/agentflow/backend/ai/qa/KnowledgeParallelCallingQaTests.java`
- `backend/src/test/java/com/agentflow/backend/ai/qa/RagQaResponseMetadataTests.java`
- `backend/src/test/java/com/agentflow/backend/ai/qa/RagQaToolCallingManagerTests.java`
- `backend/src/test/java/com/agentflow/backend/knowledge/service/RagQaIngestionTests.java`

职责：QA白名单、原子执行前预算、HTTP边界、完整tool_call_id跳过协议、逐轮真实usage与严格汇总、上传QA包装和实现对应测试。依赖第一组。验证：BoundedRagQaConfigurationTests、BoundedRagQaTests、KnowledgeParallelCallingQaTests、RagQaToolCallingManagerTests、RagQaResponseMetadataTests、RagQaIngestionTests及Calculator/正常模式回归。风险：进程级非持久化预算、240/500摘要裁剪、完整应用真实E2E尚未执行。不能将仅一个装配测试描述成完整SpringBootTest。

### Commit 3：docs: record live RAG evidence and application QA gaps

文件13个：

- `docs/fixtures/AgentFlow-QA-CIP-482.txt`
- `docs/qa-evidence/2026-10-20-rag-agent-serial.jsonl`
- `docs/qa-evidence/2026-10-20-rag-agent-toolcalling.jsonl`
- `docs/qa-evidence/2026-10-20-rag-retrieval.jsonl`
- `docs/qa-evidence/2026-10-21-rag-agent-budget-aware.jsonl`
- `docs/qa-live-bailian-embedding-2026-10-20.md`
- `docs/qa-live-deepseek-rag-budget-fix-2026-10-21.md`
- `docs/qa-live-deepseek-rag-parallel-false-2026-10-20.md`
- `docs/qa-live-deepseek-rag-toolcalling-2026-10-20.md`
- `docs/qa-live-rag-ingestion-2026-10-20.md`
- `docs/qa-rag-embedding-compatibility-2026-10-19.md`
- `docs/qa-rag-multitool-budget-fix-2026-10-20.md`
- `docs/qa-rag-milestone-gap-review-2026-10-23.md`

职责：保留失败尝试、真实成功证据、虚构fixture、兼容修复验证范围和本轮根因/提交清单。依赖前两组以使新说明对应代码；旧报告按历史时间阅读，不改写失败或回填缺失usage。验证：JSONL可解析、结论/计数/来源/哈希一致、敏感扫描、diff --check。风险：脱敏证据及虚构文本仅用于QA，单次耗时不是生产性能或质量指标。

三组共35个文件，逐一归类，无遗漏、重复或不应提交的候选文件；本轮不执行git add/commit/push。

## I. 下一次完整应用RAG E2E最小方案（未执行）

1. 先单独授权免费应用预检：补充并离线验证本次授权Run范围和更紧2 Chat/1 Embedding全会话HTTP门禁、逐轮usage导出与请求计数；保留正常业务语义，不靠提高现有额度获PASS。
2. 在启动Consumer前只读核对CIP-482原文/1536维/来源、所有表及向量摘要、非终态Run/审批、MQ积压/Consumer连接、进程与端口。发现可恢复历史消息立即停。只允许一个QA后端；不重启来清零。
3. 使用当前bounded-rag-qa明确启动；零请求健康/只读烟测确认Manager、白名单、限额、超时、重试关闭与启动计数0。不上传文件，不开启其他工具。保留PGvector既有数据结构。
4. 待用户单独授权真实付费：从Vue创建一个QA前缀、255字符内的专用Task（title即模型任务），问题只描述CIP-482日志期限及来源，不含17天或正文；点击一次Start Run。仅允许1个Run、最多2 Chat/1查询Embedding/1实际知识工具，max_tokens256，Chat60秒/Embedding30秒。¥0.10是目标，不是金额硬上限；不虚构实际费用。
5. 同时观测POST/run的202/runId/耗时、QUEUED/RUNNING/终态、MQ与Lease、模型实际工具ID/参数、执行和SKIPPED响应、百炼1536维、PGvector命中/来源、逐轮usage、最终答案。注册浏览器SSE观测后记录snapshot/run-status/step-update/result-ready，未赶上事件记NOT OBSERVED。
6. 终态后只读核对MySQL新Task/Run/Step、EXECUTE/FINALIZE与来源摘要、真实结果；刷新Vue确认恢复；前后比较旧业务行和向量摘要。不因独立启动器曾PASS而跳过应用层验收。若摘要丢source，记录PARTIAL，不能把最终答案引用当Step来源完整。
7. 401/402/400/429、超时、第三次Chat、重复检索、未知工具、第二轮再要工具、维度/协议错误、意外历史执行、计数不明等立即停止新增请求。不自动Retry；POST超时先查已有Run，不重复提交；不修代码后自行再次付费。

本轮结论：可以准备逐组Git审查授权；完整应用付费E2E仍需上述免费控制/启动预检和单独授权，不立即执行。
