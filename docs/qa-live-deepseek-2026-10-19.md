# AgentFlow Live AI Milestone — DeepSeek QA 汇总

日期：2026-10-19，Asia/Shanghai。Git基线：main / 5f49d85。

本文归档已发生的两次获授权真实测试，以及本轮免费的代码审查和安全回归。本轮没有新付费请求、没有创建Task/Run、没有修改真实.env或业务数据，也没有暂存、commit或push。

## 1. 验证等级与环境

- Phase A（2026-10-18）：真实普通Agent执行链路通过，但Java示例不完整且缺少元数据，内容/观测验收结论为PARTIAL。
- Phase B（2026-10-19）：真实模型自主选择Calculator并完成两轮交互，完整场景结论为PASS。
- 这是本地单用户Demo中的两个专用场景，不是生产可用、全面E2E、exactly-once、平均性能或吞吐量证明。
- Java21、Spring Boot4.1.1、Spring AI2.0.1、已安装OpenAI Java SDK4.49.0；Vue3/TypeScript/Vite。
- 实际使用本地MySQL8.4、PGvector/PostgreSQL17、Redis8.2.10、RocketMQ5.3.2 NameServer/Broker。真实AI场景没有调用Embedding。
- 真实Chat配置模型别名为deepseek-flash，端点为https://api.deepseek.com/chat/completions。具体供应商模型修订版本未单独保留，不能据别名推断。
- 前端localhost/127.0.0.1:5173，后端127.0.0.1:8080；只操作本机。
- Spring从被Git忽略的根目录.env加载配置，进程环境变量优先；不在本文保存密钥、密码、认证头、Cookie或完整日志。

执行链：Vue → POST /run → MySQL QUEUED → RocketMQ → Consumer/Redis Lease → Spring AI/DeepSeek → Tool Calling → Step/Run持久化 → live SSE/GET → Vue。

### QA控制及时间线

真实测试均以显式bounded-qa运行：每Run最多2次模型HTTP发送尝试、每进程最多4次且最多两个不同Run、每请求最多256输出Token/60秒、零自动重试、每Run最多一次Calculator。只注册Calculator，不暴露Search、RAG、URL Reader、Browser或写工具；不强制tool_choice。

Phase A在旧进程PID49576执行。元数据修复完成后，先核对非终态任务/审批恢复/消息积压为0，再经授权重启为PID70636，免费预检后才执行Phase B。重启重置了内存计数：A的1次和B的2次属于不同进程，不能宣称是跨重启共享的全局硬限制。限额也不是人民币金额硬上限。

## 2. Phase A：普通自然语言任务

- Task121：QA DeepSeek Real E2E Phase A 2026-10-18。
- 题目：请用三句话解释Java Spring Boot中的依赖注入，并给出一个简单例子。
- 现有任务只有title字段，QA名称与题目用分隔符组合保存，没有独立prompt字段。
- POST /api/tasks/121/run：HTTP202、runId162，浏览器耗时269.6ms；只发生一次有效Run提交，无Retry。
- 上游真实模型HTTP请求1次，返回200；工具执行0次。
- 浏览器实际观察QUEUED → RUNNING → COMPLETED。
- Step363 PLAN、364 EXECUTE、365 FINALIZE均COMPLETED。
- 回答解释容器提供依赖、解耦与便于Mock，但Java示例止于 `public Greeting`。
- MySQL保存的754字符与浏览器result-ready一致，结果SHA256：
  `2b9bf5f521a261c2536693554ee29c711d8c838d375dbee145f16af60e280155`。
- Vue真实显示回答和Step；刷新后恢复同一Run，没有额外执行。
- live SSE：snapshot1次、run-status2次、step-update6次、result-ready1次，另有open1次。
- POST发出至result-ready为6573ms；模型阶段4546ms。是单次记录，不能推导平均耗时。
- finish_reason、input/output/total usage均未捕获；实际扣费未知，缺失不是0。
- 256 Token存在不足风险，但没有历史finish_reason或压缩响应证据，不能断言此次一定因length结束或使用gzip。
- 不补造历史元数据，不付费复跑或自动续写；执行成功和内容质量分开评价。

## 3. Phase B：真实Calculator Tool Calling

- Task122：QA DeepSeek Calculator Phase B 2026-10-19。
- 题目：请准确计算12345 × 67，并告诉我结果。
- 未在题目中强制使用工具，未设置强制tool_choice，测试代码未在Run前直接调用Calculator。
- 从Vue创建一个Task，仅提交一次POST /api/tasks/122/run。
- HTTP202、runId163、初始QUEUED，客户端耗时214.4ms。
- 第一轮真实DeepSeek响应HTTP200，finish_reason=tool_calls。
- 模型选择multiply，参数left=12345、right=67；Java实际工具返回827115。
- QA_TOOL成功记录、QA_RUN的toolAttempts=1/completedTools=1，与Step367中保存的参数和返回值一致；不是仅凭工具名或正确答案认定调用。
- Spring AI工具回调返回后完成第二轮真实HTTP200，finish_reason=stop；最终答案为 `12345 × 67 = **827,115**`。
- 上游HTTP发送尝试2次、应用层尝试2次、工具执行1次，无第三次调用或自动Retry。
- 不保存原始上游认证头或敏感请求体；工具闭环以真实两轮响应、实际Java回调和最终答案交叉验证。
- Run163：QUEUED → RUNNING → COMPLETED，三个状态均实际观察。

| Step | 类型 | 最终状态 | 数据库存储耗时 |
|---|---|---|---:|
| 366 | PLAN | COMPLETED | 1秒 |
| 367 | EXECUTE | COMPLETED | 3秒 |
| 368 | FINALIZE | COMPLETED | 0秒 |

数据库DATETIME为秒级；这些数字不是精确服务端毫秒计时。

Step367持久化的脱敏执行摘要包含：

```text
Tools Used: CalculatorTool.
Model: finish_reason=stop; usage_scope=run_http;
input_tokens=1498; output_tokens=65; total_tokens=1563.
CalculatorTool.multiply left=12345.0 right=67.0 result=827115.0.
12345 × 67 = **827,115**
```

### 真实元数据与耗时

| 轮次 | HTTP | finish_reason | 输入Token | 输出Token | 总Token |
|---|---|---|---:|---:|---:|
| 1 | 200 | tool_calls | 714 | 54 | 768 |
| 2 | 200 | stop | 784 | 11 | 795 |
| Phase B合计 | — | 最后一轮stop | 1498 | 65 | 1563 |

这些值来自供应商响应，合计写入EXECUTE Trace。1563只属于Phase B；Phase A usage未知，因此不能得出A+B总Token用量。两个场景共观察到3次成功模型HTTP发送，HTTP次数与实际计费条目也不能直接等同。

- POST发出：2026-10-19 01:45:12.251+08。
- 浏览器result-ready：2026-10-19 01:45:17.527+08。
- 浏览器端到端：5276ms；模型阶段：3512ms。
- 无吞吐量、均值、分位延迟或性能提升比例结论。
- 未读取供应商账单/余额，实际人民币扣费unknown；¥0.10仅为当时预算目标。

### Vue与live SSE

Vue显示COMPLETED、三个Step、工具参数/结果和最终答案。刷新后通过持久化GET恢复同一Run、Step和答案，未重新执行模型。

实际事件为snapshot1次、run-status2次、step-update6次、result-ready1次，另有一次open。snapshot为QUEUED，run-status依次RUNNING/COMPLETED，result-ready包含最终答案。终态后Live updates: Closed为正常关闭。本场景未观察到JavaScript异常或模型/Lease/MQ错误。

## 4. 数据与原始证据

| 表 | Phase A前 | Phase A后/B前 | Phase B后 |
|---|---:|---:|---:|
| agent_task | 10 | 11 | 12 |
| agent_run | 5 | 6 | 7 |
| agent_step | 10 | 13 | 16 |
| agent_approval | 0 | 0 | 0 |

两轮分别只增加一个Task、一个Run、三个Step。排除本轮新增记录后的历史Task/Run/Step摘要与各自执行前一致；旧记录未改删。Phase B结束时非终态Run=0、待处理Approval=0、MQ backlog/inflight=0。

本轮汇总再次通过只读HTTP核对Run162/163及各自三个Step仍COMPLETED，当前业务进程累计仍只有Phase B的两次模型请求，没有本轮新调用。

本机项目外保留了以下原始证据，未将日志、浏览器状态或原始数据文件提交Git。本Git文档保存可长期阅读的关键事实，但GitHub检出本身不能取回本机附件；重要截图/附件后续需要另行授权脱敏归档。

- `agentflow-live-phase-a-20261018-185819/metrics.json`：
  SHA256 `87735bc45b88797b4b4a31caec99c2764de32541218acf7843b996c2960fa6d2`。
- 同目录 `browser-evidence.json`：
  SHA256 `a41375c41ed63fa1f87b78a27e11d8c660da7d55a5bb7b4e66ae730610df0277`。
- `agentflow-live-calculator-phase-b-20261019-014400/browser-evidence.json`：
  SHA256 `e391b48d6b1613556d288b2c353f04cff9882644a2f356105b26c16efafd3b35`。
- 同目录 `persistence-and-runtime-evidence.json`：
  SHA256 `6274ed6707a9edd9f552e5d1fb36ffb3ab8605c0288d95d8f888b5af27428076`。
- A截图：completed-before-refresh、completed-after-refresh；B截图：completed-execution、after-refresh、after-refresh-result。
- 不复制完整日志，不提交Key、Authorization、Cookie、密码或浏览器profile。Hash只用于对应本机证据，不能代替原始文件或独立第三方认证。

## 5. 当前17文件审查与已知边界

未发现阻止本次里程碑分组提交的P0/P1代码问题；原有17个文件哈希保持不变。模板的凭据值为空，默认OpenAI /v1修复与显式DeepSeek根路径不冲突；真实.env不在候选文件中。候选文件模式扫描与人工审查未发现真实凭据、临时调试输出或构建产物，但扫描不是通用Secret审计保证。

- bounded-qa由Profile显式启用；正常模式不装配QA传输/预算，也不收缩原有工具。正常模式增加的是诊断，不改变Run/Approval状态机。
- HTTP Boundary在网络发送点计数，禁用连接重试/重定向及非2xx后续请求；应用调用数、HTTP发送尝试数、供应商计费次数分别说明。
- gzip只解码64KiB有界peek副本，保留SDK正文；Fake Provider回归覆盖gzip单轮/两轮。两次真实场景没有保存Content-Encoding，不能额外声称真实gzip路径已经验收。
- usage只有原生可追溯数值才记录；缺失不填0、不根据文本或输入/输出自动冒充供应商total。真实0保留0。
- QA多轮各字段完整时相加；任何一轮缺字段则该Run-wide字段unavailable。非QA多轮框架累计数据缺少native来源时保守标记unavailable，不宣称已实现通用跨模型计费统计。
- length保留警告，不自动续写/付费重试；COMPLETED代表执行成功，不是答案质量认证，stop也不保证语义正确。
- Step摘要最多500 Unicode码点，优先保存诊断；完整Run回答不使用摘要替代。诊断仍为文本，不是结构化账单表。
- QA预算为单进程内存，不跨重启/多实例共享，不是授权系统或人民币金额硬上限。
- Calculator仍用double；本次整数乘积可准确表示，不代表任意金融/高精度计算能力。
- 当前应用仅面向loopback单用户，没有生产多租户认证；外部副作用不具备exactly-once保证。
- 真实HTTP错误/断网/限额失败路径主要依赖Fake/Mock测试；本轮没有用真实供应商故意复现收费故障。

## 6. 本轮免费回归

实际执行时间2026-10-19 01:55～01:57（Asia/Shanghai）：

- 由当前测试文件名生成33个显式安全测试类白名单，明确排除AgentflowBackendApplicationTests。
- `mvnw.cmd "-Dtest=<33个显式安全类名>" test`：246项通过，Failures=0、Errors=0、Skipped=0，BUILD SUCCESS。
- BoundedQaTests25项，AgentAiMetadataTests16项，AgentRunResponseMetadataTests3项，AiEndpointConfigurationTests4项均包含在本轮246项内，不重复加总。
- `mvnw.cmd package -DskipTests`：BUILD SUCCESS；打包不启动应用，也不是再次执行测试。
- Fake Provider仅绑定本机随机端口，ChatModel、Mapper/事务或外部工具按测试范围Mock，没有调用真实DeepSeek、Embedding、业务MySQL或MQ Consumer Group。
- 完整@SpringBootTest未执行，未绕过专用数据库/账号/MQ/Redis命名空间的隔离门禁；未执行不得记PASS。
- frontend本轮没有变更，55项前端测试及Vite build为此前记录，本轮未重新运行。
- 已有Mockito动态agent、javassist依赖元数据和LF/CRLF警告未导致本轮测试/构建失败，不为消除警告改依赖或格式化代码。

## 7. 下一阶段RAG：静态检查与最少准备

本轮不调用真实Embedding、不上传文件、不修改向量维度/索引、不申请API。

### 已实现但未因此证明真实供应商RAG已通过

- `KnowledgeController`：POST /api/knowledge/files，multipart字段file；支持PDF/DOCX/TXT/Markdown。
- `KnowledgeIngestionService`：10MiB文件、2M提取字符、800000文档Token/1000Chunk限制，Chunk最多800 Token；Tika解析，保存sourceFileName/contentType/documentId元数据，保留Unicode与短尾。
- `PgVectorConfiguration`：独立ragDataSource/ragJdbcTemplate，默认public.vector_store与1536维；启动只检查现有维度，不调用模型推断、不删除表或旧向量。
- 文件所有PGvector批次由同一PG数据源的TransactionTemplate包裹，异常回滚本次数据库写入；Embedding已发生的外部请求/费用不能回滚。
- `KnowledgeSearchService`：查询Embedding后topK=5向量检索；`KnowledgeSearchTool`返回真实sourceFileName和有界内容，Trace保存query/sources而非完整Chunk。
- Sources由系统提示词要求模型输出，当前不是强制结构化引用校验；需要真实E2E验证答案与文件内容的对应关系，不能仅有Sources字样就算通过。

### 当前阻断与配置

本机根.env及本轮工具进程没有显式非空EMBEDDING_BASE_URL、EMBEDDING_API_KEY、EMBEDDING_MODEL、EMBEDDING_DIMENSIONS。此结论是本地配置存在性检查，不是供应商鉴权检查。

配置当前会令Embedding地址/Key回退到Chat，默认模型仍为text-embedding-3-small；requireEmbedding只检查存在性/格式，不验证供应商能力。DeepSeek Chat已通过不代表Embedding接口/该默认模型可用，不能把回退配置当作VERIFIED。

最少需要：

1. 一个实际支持OpenAI-compatible POST /embeddings的Embedding服务（独立云API或本地兼容服务），以及合法模型和凭据；继续使用现有DeepSeek作Chat，无需更换SDK。
2. 显式配置EMBEDDING_BASE_URL、EMBEDDING_API_KEY、EMBEDDING_MODEL、EMBEDDING_DIMENSIONS=1536、EMBEDDING_TIMEOUT。本文不替用户修改.env。
3. 供应商模型实际输出1536维，与现有vector(1536)一致。EMBEDDING_DIMENSIONS当前只配置VectorStore与本地校验，不会自动把供应商任意模型改为1536维；不要靠改变量掩盖模型输出不匹配。
4. 入库和查询使用同一个Embedding模型/维度；即使维度相同也不能混用不同模型向量。若要更换维度/重建索引，另立计划授权，不能删除旧索引试错。
5. 一个非敏感、单Chunk的小TXT夹具，含模型不应凭常识猜中的专用事实；一个对应问题和一个无答案问题，用来源/检索Trace和实际数据库记录证明检索发生。
6. 单独设计并批准有界RAG QA控制。当前bounded-qa有意只允许Calculator并拒绝Embedding，不能用它直接验收RAG；也不建议直接关闭限额后以宽工具/模型循环上限盲跑正常模式。
7. 先用Fake确认Embedding上传/查询批次、Chat两轮工具链、超时、零重试和预算停止条件，再分别授权真实Embedding与Chat请求。上传/检索/Chat费用分开控制，不承诺金额硬上限。
8. 静态/Mock的回滚证据不等于真实PGvector全批次故障验收。本轮没有专用隔离数据库，完整集成套件继续不运行。

## 8. 待提交分组（仅规划）

原有17文件，加本轮唯一新增的本文，共18个候选文件，建议3个提交：3+12+3。以下清单逐文件覆盖且无重复；本轮没有git add/commit/push。

### Commit 1（3 文件）

`fix: align OpenAI-compatible endpoint defaults`

- `.env.example`
- `backend/src/main/resources/application.properties`
- `backend/src/test/java/com/agentflow/backend/ai/service/AiEndpointConfigurationTests.java`

职责：修正默认 OpenAI-compatible API 版本路径；保留显式供应商根路径和独立 Embedding 地址，不擅自给 DeepSeek 再拼接 /v1。

证据：AiEndpointConfigurationTests 4 项及本轮完整安全测试通过。该提交可独立编译、测试，不依赖后两组。

风险：默认端点变化；用户显式 AI_BASE_URL 不被重写。通过的是配置解析回归，不代表真实 OpenAI 或任意供应商 E2E 已通过。

### Commit 2（12 文件）

`fix: bound live model QA and preserve response metadata`

- `backend/src/main/java/com/agentflow/backend/ai/model/AgentAiExecutionResult.java`
- `backend/src/main/java/com/agentflow/backend/ai/model/AgentAiResponseMetadata.java`
- `backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java`
- `backend/src/main/java/com/agentflow/backend/ai/service/AiFailureMessages.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/BoundedQaConfiguration.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/QaModelBudget.java`
- `backend/src/main/java/com/agentflow/backend/ai/qa/QaModelHttpBoundary.java`
- `backend/src/main/java/com/agentflow/backend/run/service/AgentRunService.java`
- `backend/src/main/resources/application-bounded-qa.properties`
- `backend/src/test/java/com/agentflow/backend/ai/qa/BoundedQaTests.java`
- `backend/src/test/java/com/agentflow/backend/ai/service/AgentAiMetadataTests.java`
- `backend/src/test/java/com/agentflow/backend/run/service/AgentRunResponseMetadataTests.java`

职责：QA 进程/Run/HTTP/工具限额、工具白名单、无隐藏重试的传输边界，以及 finish_reason/真实 usage/gzip/Trace 观测修复，保留既有业务状态机。

证据：BoundedQaTests 25 项、AgentAiMetadataTests 16 项、AgentRunResponseMetadataTests 3 项；连同既有安全测试共246项通过。Phase B真实两轮调用和元数据持久化已通过。

依赖：建议在 Commit1 后提交。QaModelBudget、HTTP Boundary 和 AgentAiService 相互依赖 AgentAiResponseMetadata，错误映射也引用 QA 异常；同一测试文件跨越限额和元数据两类回归，因此按完整文件一起提交，不强行拆分或遗漏 helper。

风险：仅显式 bounded-qa 改变工具/传输语义；正常模式仍保留原工具，额外增加诊断。进程重启重置限额、双精度 Calculator 和非 QA 多轮 usage来源限制仍存在。不是生产金额预算或账单系统。

### Commit 3（3 文件）

`docs: record live DeepSeek agent and calculator QA`

- `README.md`
- `docs/qa-2026-10-18-llm-metadata.md`
- `docs/qa-live-deepseek-2026-10-19.md`

职责：保留配置/可靠性说明、2026-10-18修复时点记录与本次长期真实QA证据。旧报告中的“尚未部署/待真实测试”是当时状态，由本文记录后续结果，不篡改历史结论。

证据：对照两轮本机脱敏报告、浏览器事件记录、HTTP GET持久化数据与本轮安全测试核验。

依赖：Commit1和Commit2；否则文档所述实现不完整。

风险：原始截图/事件文件只在本机项目外保存，未加入Git；本文保存关键事实与证据摘要，不将个人绝对路径作为GitHub可访问链接。不得把Phase A改写成内容完整PASS，也不得把1563 Token当作A+B的总用量。

### 提交前/后验证建议

每组只暂存清单内路径，不使用git add .或-A；检查cached name-status、check、Secret/构建产物和意外删除。Commit1重跑端点4项，Commit2运行相同33类安全白名单与package，Commit3核对历史/当前验证等级及链接；不得用提交成功代替真实E2E。

当前可在用户明确授权后开始按组本地提交。最推荐先归档当前里程碑，再进行RAG供应商/1536维配置预检和独立限额方案；不进入新Agent功能。
