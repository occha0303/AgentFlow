# Full RAG E2E — 免费历史 Run 刷新恢复补验

日期：2026-10-24，Asia/Shanghai。基线 main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed。

## 结论

**本轮只读刷新恢复：PASS。完整 RAG 应用 E2E 累计结论：PASS。**

依据为 2026-10-23 Task #123 / Run #164 的真实完整应用付费执行证据，加上本轮对同一历史 Run 的免费补验。本轮没有重新调用 DeepSeek、百炼或 KnowledgeSearchTool，没有创建 Task/Run，也没有重新上传文档。

此前真实执行的 MQ、Redis Lease、模型工具调用、Embedding、PGvector、MySQL、Vue 与 live SSE 结论来自 `qa-full-vue-rag-live-2026-10-23.md`，原始证据未覆盖。本轮只补齐刷新恢复，不提升多文档排序、无答案拒答、高并发、恢复故障路径等验证等级。

## 环境与启动保护

Docker Desktop 29.5.3 恢复可连接后，仅用 `docker compose start mysql pgvector redis rocketmq-nameserver rocketmq-broker` 启动既有容器。未重建容器、删除卷或干预 Social Browser。MySQL 8.4、PGvector PG17 healthy，Redis PING=PONG；RocketMQ 5.3.2 Broker activated。

启动前 Run 为 5 FAILED、3 COMPLETED，非终态=0，PENDING/APPROVED 审批=0。Consumer Group 未在线（管理命令 CODE206），各业务/重试队列积压、在途均0。8080/5173 无监听，也没有 Java 后端。应用启动后只观察到一个 AgentFlow Consumer，客户端 PID13512。结束后 MQ 偏移不变：业务队列0～3为20/18/18/16，重试队列27；Diff/Inflight仍0。

项目外 `Run164RefreshReadonly20261024` 通过 `SpringApplication(AgentflowBackendApplication.class, ReadOnlyGuards.class)` 启动完整后端，profile=bounded-rag-qa，监听127.0.0.1:8080。使用真实项目 Controller、Service、Mapper、SSE 与 MySQL；不是返回假数据的服务器。仅启动器设置 `spring.sql.init.mode=never`。严格一次 Run 门禁保持未授权状态，authorizedRunId=null。最高优先级 SDK 拦截器拒绝所有模型请求且不调用 transport，HTTP 过滤器拒绝业务写方法；所有检查均只用 GET。

后端命令：在 backend 目录用 Java21 执行项目外 `rag-refresh.args`。前端命令：在 frontend 目录执行 `npm.cmd run dev -- --host=127.0.0.1 --strictPort`。实际独立浏览器地址 `http://localhost:5173/`，会话 `agentflow-refresh164-20261024`。

只读补验完成后已正常关闭本轮后端、Vue 和独立浏览器；8080/5173 无监听，无 Java 进程。基础设施保留运行，Social Browser 未停止。

## 上次观测器异常与修复

异常来自仓库外 `FullRagVueLive20261023.java` 的 `out("persistedRun", run)`，以及 finally 中的 `out("finalRun", ...)`。JDBC Map 含 LocalDateTime；继承的 `LiveRagPhase2.JSON` 是未注册 Java 时间模块的 Jackson2 ObjectMapper。序列化抛出 InvalidDefinitionException，被证据写入包装成 IllegalStateException，catch 后关闭应用。Run 当时已 COMPLETED，产品 API/SSE 的日期序列化正常。

最小修复只在仓库外 `LiveRagPhase2.java`：显式注册 JavaTimeModule，并禁用 WRITE_DATES_AS_TIMESTAMPS，以 ISO 字符串记录时间。新只读观测器不运行旧付费入口，也不删除旧单次执行标记。

离线回归实际证明：旧 mapper 对 LocalDateTime 抛出原异常；修复后嵌套 Run/Step Map 的时间保持 `2026-10-23T23:52:13` 等字符串，null 保留为 null。实际 JDBC Run164 与三个 Step 也成功写入本轮 JSONL，观测器正常收尾。此处没有修改业务模型、数据库时间或 API 格式。

## API、数据库和历史 SSE

| GET 路径 | 实测结果 |
| --- | --- |
| /api/health | HTTP200 |
| /api/tasks | HTTP200，13条，包含Task123 |
| /api/runs/164 | HTTP200，COMPLETED，完整 resultText 与数据库逐字一致 |
| /api/runs/164/steps | HTTP200，369 PLAN / 370 EXECUTE / 371 FINALIZE 均 COMPLETED |
| /api/runs/164/events | HTTP200，text/event-stream，真实 event:snapshot |

最终回答保留“运行日志保留期限为 17 天”，来源 `AgentFlow-QA-CIP-482.txt`。EXECUTE 摘要保留 finish_reason=stop、usage_scope=run_http、input_tokens=1109、output_tokens=204、total_tokens=1313、executed=1/skipped=1/failed=0 与真实来源。它们是历史实际执行数据，并非本轮新增用量。

Step 摘要仍受既有500字符限制，后部调用ID/正文有截断；最终 resultText 完整，本轮没有补造历史字段或重写摘要。

## 真实 Vue 首次恢复与刷新

页面没有历史 Run 选择器，使用已存在的 localStorage 选择恢复机制。独立浏览器原 selection=null，仅设置 `agentflow.activeRun={"taskId":123,"runId":164}`；不注入 Run、Step 或答案。页面第一次重载用于激活该既有选择，随后再执行一次真实刷新验证恢复。

首次恢复实际 GET tasks/run164/steps/approvals 均200。2026-10-24T06:42:44.739Z 的 DOM 保存 Run164 COMPLETED、三个完成Step、完整答案及来源。

随后再次 `agent-browser reload`，浏览器 navigationType=reload；06:42:51Z 附近再次真实 GET tasks/run164/steps/approvals 均200。06:43:07.892Z 保存刷新后 DOM；selection、答案、步骤文本、整个执行面板文本与首次恢复均相同。前后全页截图已保存并视觉检查。

终态 Vue 的 `restoreActiveRun` 直接 GET 恢复，不调用 `openStream`，页面 Live updates: Closed 符合现有设计。06:43:14.260Z 起另用浏览器原生 EventSource 只读访问历史 events，实际收到 snapshot，包含同一 Run164 COMPLETED、三个Step、真实答案与来源，随后立即关闭。它是显式历史 snapshot 检查，不是 Vue 刷新自动建立的流，也不是本轮重新验证活动 live SSE。

浏览器网络元数据包含10次本机API GET，均200，包括首次列表、两次恢复及一次显式EventSource；没有 POST /run、Retry、Approval写请求或任何外部HTTP请求。JS errors为空；仅观察到原有 favicon.ico 404，不影响恢复。

## 零调用与数据保护

模型 SDK/HTTP 计数均为0，拦截到的模型尝试也为0。RagQaBudget 最终 runs/uploads/probes、Chat应用/HTTP、Embedding应用/HTTP全部0，stopped=false。服务端记录15次API GET（含5次Java只读预检），拦截写请求0。

| 数据 | 前 | 后 |
| --- | ---: | ---: |
| agent_task | 13 | 13 |
| agent_run | 8 | 8 |
| agent_step | 19 | 19 |
| agent_approval | 0 | 0 |
| vector_store | 1 | 1 |

全部业务行逐行摘要、完整向量/正文/metadata摘要一致；Run状态不变，非终态仍0，真实.env字节一致。无业务写入，无新增付费请求，因此本轮新增模型API费用为0。

本轮未修改业务代码，未运行未隔离的全上下文测试。384项后端、55项前端和 Maven/Vite 构建成功属于此前免费预检记录，不是本轮重新运行结果。本轮实际执行：外部观测器编译、日期序列化回归、真实只读API/SSE、Vue刷新及数据摘要审计。

## 证据与 Git

新增证据位于 docs/qa-evidence：

- `2026-10-24-run164-refresh-server.jsonl`：日期回归、前后数据库、实际HTTP/SSE响应、SDK/HTTP零调用计数与收尾PASS。
- `2026-10-24-run164-refresh-browser.jsonl`：首次及刷新后DOM、逐项一致性、显式浏览器snapshot、无头部的网络元数据。
- `2026-10-24-run164-refresh-audit.jsonl`：原46文件核对、基础设施/MQ收尾、证据及外部脚本SHA256。
- `2026-10-24-run164-before-refresh.png` / `2026-10-24-run164-after-refresh.png`：真实页面前后截图。

开始时46个候选文件逐一SHA256核对一致。本轮仅更新原 `qa-full-vue-rag-live-2026-10-23.md` 的累计结论并追加补验节，原始当轮PARTIAL和异常事实保留，其余45个文件未变。新增本报告与5个证据文件，共52个待处理文件（6 tracked修改、46 untracked）；暂存区为空，HEAD不变，无commit/push。外部观测脚本与参数文件未加入项目Git。

未保存API Key、Authorization、Cookie、数据库密码或完整向量。本轮到此停止。
