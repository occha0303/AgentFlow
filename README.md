# AgentFlow

面向本地单用户演示的 AI Agent 任务执行平台。使用 Spring Boot 与 Vue，将模型调用组织成可持久化、可追踪的异步执行流程，重点解决消息重复投递、执行权失效、工具预算和页面状态恢复等工程问题。

已完成真实 DeepSeek Calculator 与完整 RAG 应用 E2E 验证。项目用于学习、校招展示与面试讨论，尚不具备直接公开部署所需的认证、租户隔离和运维能力。

**AgentFlow V1 — RELEASE COMPLETE（本地单用户开发/求职展示版本）**。已知公开历史凭据的有效性P0已通过真实密码轮换关闭；剩余加固与未验证项见交付清单。

[本地运行指南](docs/local-run-guide.md) · [2～3 分钟 Demo](docs/demo-script.md) · [面试讲解](docs/interview-guide.md) · [V1 交付检查](docs/v1-release-checklist.md)

## 核心功能

| 能力 | 解决的问题 | 验证范围 |
| --- | --- | --- |
| Task / Run / Step / Approval | 分离任务定义、单次执行、步骤和审批决策；结果与历史保存在 MySQL | 自动化回归；真实 Run 持久化 |
| RocketMQ 异步调度 | HTTP 接受任务后由 Consumer 执行；消息只携带 runId | 真实 MQ 执行、历史补投与 ACK 不确定性 QA |
| Redis Execution Lease | 使用带令牌的租约、续期和状态条件更新约束重复执行；失去执行权后停止后续工作 | 安全测试；真实应用租约获取与释放 |
| Retry / Recovery / 补投 | Retry 创建新 Run；卡死 RUNNING 标记失败；旧 QUEUED 使用同一 ID 补投 | 自动化回归与历史基础设施 QA；不承诺 exactly-once |
| Spring AI Tool Calling | 模型自主选择 Java 工具；记录实际调用和结果 | DeepSeek 自主调用 Calculator，真实 E2E PASS |
| RAG | Tika 解析、Chunking、百炼向量化、PGvector 检索、知识工具与来源追踪 | 单文档完整应用 E2E 累计 PASS |
| 有界 QA | Chat / Embedding HTTP 边界计数、工具白名单、一次 Run 门禁；多工具调用只执行预算内调用 | Fake 回归；真实多调用跳过协议通过 |
| Vue 工作台 | 展示状态、执行轨迹、答案和审批；SSE 故障回退 GET polling；刷新恢复选中 Run | 前端回归；真实 live SSE 与历史刷新恢复 |
| Browser / Approval | Browser Read、审批后执行受限写操作，保留 URL 安全检查 | 已实现及部分自动化验证；完整 Browser Write E2E 未验证 |

Task 的 title 当前同时作为模型任务内容；PLAN / EXECUTE / FINALIZE 是应用固定执行骨架，不是模型自动生成的计划。

## 技术栈

- 后端：Java 21、Spring Boot 4.1.1、Spring AI 2.0.1、MyBatis-Plus。
- 前端：Vue 3、TypeScript、Vite、Element Plus。
- 存储与调度：MySQL 8.4、PostgreSQL 17 + PGvector、Redis 8.2、RocketMQ 5.3.2。
- 外部能力：DeepSeek Chat、百炼 text-embedding-v4、Playwright Java；另已实现 Web Search 与 URL Reader。
- 验证：JUnit / Mockito、Fake HTTP Provider、Node 内置测试运行器、真实应用 QA 证据。

## 系统架构

```mermaid
flowchart LR
    UI["Vue 工作台"] -->|"创建任务 / 启动 Run"| API["Spring Boot REST API"]
    API -->|"Task / Run / Step / Approval"| MYSQL[("MySQL：业务状态")]
    API -->|"仅发送 runId"| MQ["RocketMQ"]
    MQ --> WORKER["Consumer / Agent Runtime"]
    WORKER -->|"条件更新、持久化结果"| MYSQL
    WORKER -->|"租约 / 心跳 / 执行权检查"| REDIS[("Redis Lease")]
    WORKER --> AI["Spring AI ChatClient / Tool Advisor"]
    AI --> CHAT["DeepSeek Chat"]
    AI --> TOOLS["Java 工具回调"]
    TOOLS --> CALC["Calculator"]
    TOOLS --> SEARCH["KnowledgeSearchTool"]
    SEARCH --> EMB["百炼 Embedding"]
    SEARCH --> PG[("PGvector：Chunk / metadata / vector")]
    UI -->|"文件上传"| INGEST["Tika / Chunking / 入库事务"]
    INGEST --> EMB
    INGEST --> PG
    MYSQL --> READ["GET / SSE snapshot"]
    WORKER -->|"尽力通知"| SSE["SSE live events"]
    READ --> UI
    SSE --> UI
```

MySQL 保存真实执行状态；Redis 不代替业务持久化。后端是单体应用，MQ 和租约用于执行协调，并未拆分微服务。审批链路及 Browser 安全边界详见源码和[面试材料](docs/interview-guide.md)。

## 核心执行流程

1. Vue 创建 Task，并调用 `POST /api/tasks/{taskId}/run`。
2. 后端先保存 QUEUED Run，再尝试同步发送 runId 消息，返回 HTTP 202 与已保存的 runId。HTTP 不等待模型执行，但可能等待初次 MQ 发送完成或超时。
3. Consumer 按 ID 查询 MySQL，检查状态并获取 Redis Lease，条件转换为 RUNNING。
4. EXECUTE 调用 Spring AI；模型自主选择可用工具，工具执行结果进入后续模型消息。
5. 保存 Step、最终答案与 COMPLETED / FAILED，向前端发送 SSE。需要审批时进入 WAITING_APPROVAL。
6. Vue 使用 GET / SSE snapshot 恢复真实状态；断流时串行 polling。Retry 创建新 Run，不覆盖旧结果。

202 表示已持久化接受，不表示 Broker 已确认或任务已成功。补投、租约和状态判断降低重复执行风险，不提供跨系统事务或 exactly-once。

## 真实 E2E 结果

以下为历史单次测试数据，本轮文档整理没有重新调用供应商，也不是平均性能或吞吐量指标。

| 场景 | 实际证据 | 结果与边界 |
| --- | --- | --- |
| Calculator，2026-10-19 | Task #122 / Run #163；DeepSeek 自主选择 multiply(12345, 67)；Java 返回 827115；2 次模型 HTTP 200，finish_reason 为 tool_calls / stop；1563 Token | PASS；Vue、live SSE、刷新恢复通过。POST /run 202 用时 214.4 ms，整体观测 5276 ms |
| 完整 RAG，2026-10-23 + 10-24 补验 | Task #123 / Run #164；2 次 Chat + 1 次查询 Embedding；1536 维；PGvector 返回 CIP-482；回答“17 天”并引用真实文件；Chat 1313 Token | 累计 PASS；POST /run 202 用时 492.1 ms，整体观测 8667 ms；live SSE、持久化与次日只读刷新恢复通过 |
| 多工具预算 | RAG 首轮返回两个 searchKnowledge；实际执行一次，另一次返回 SKIPPED / BUDGET_EXCEEDED；第二轮接受全部 tool_call_id 响应 | 真实协议兼容 VERIFIED；未执行调用没有伪造检索结果 |
| 普通 Chat，Run #162 | 模型响应与执行链路成功，但 Java 示例不完整，历史 usage / finish_reason 无法追溯 | PARTIAL，保留原始不足，不补造元数据 |

RAG 用量：Chat input 1109 / output 204 / total 1313；查询 Embedding prompt / total 为 17。Calculator 和 RAG 均没有可确认的实际账单金额；请求数或 Token 数不等于费用硬上限。

详细证据：[Calculator QA](docs/qa-live-deepseek-2026-10-19.md)、[完整 RAG 实测](docs/qa-full-vue-rag-live-2026-10-23.md)、[同一 Run 刷新补验](docs/qa-run164-refresh-recovery-2026-10-24.md)。

向量库当时只有一个 Chunk；上述 PASS 证明链路及来源一致性，不能证明多文档排序、无答案拒答或一般问答准确率。最初上传的部分 HTTP 观测缺失仍保留在[入库报告](docs/qa-live-rag-ingestion-2026-10-20.md)，不因后续 PASS 被追溯补齐。

## 快速启动

先阅读[完整本地运行指南](docs/local-run-guide.md)。需要 Java 21、Node.js 22.11+、Docker Desktop / Compose；Maven 使用仓库 wrapper。

新克隆仅在没有 `.env` 时复制模板，填写本地数据库凭据及各供应商配置。已有持久卷保留原账户密码，修改文件不等于轮换密码。进程环境变量优先于 `.env`。

```powershell
# 项目根目录；不要覆盖已有 .env
if (-not (Test-Path .env)) { Copy-Item -LiteralPath .env.example -Destination .env }
docker compose config --quiet
docker compose up -d
docker compose ps
```

确认没有历史非终态 Run、可恢复审批或未检查的 MQ 消息，再分别打开终端：

```powershell
# 终端一：从项目根目录进入 backend
Set-Location backend
.\mvnw.cmd spring-boot:run
```

```powershell
# 终端二：从项目根目录进入 frontend
Set-Location frontend
npm.cmd ci
npm.cmd run dev -- --host=127.0.0.1 --strictPort
```

访问 [Vue 工作台](http://localhost:5173/) 与[健康接口](http://127.0.0.1:8080/api/health)。Compose 只启动基础设施，不包含前后端应用。

安装依赖、Fake 测试、读取历史结果不调用模型；启动 Consumer 可能处理历史任务，Start Run / Retry / 上传文件可能产生真实 API 费用。请先完成指南中的安全检查。没有真实 Key 时可阅读源码和运行安全测试，不应使用假 Key 冒充真实 E2E。

## 测试与构建

```powershell
# backend 目录：排除需要专用隔离环境的全上下文测试
.\mvnw.cmd '-Dtest=*Tests,!AgentflowBackendApplicationTests' test
.\mvnw.cmd package -DskipTests
```

```powershell
# frontend 目录
npm.cmd test
npm.cmd run build
```

最近归档的免费回归：后端 **384 项安全测试**、前端 **55 项测试**通过，Maven package / Vite build 成功。它们是 2026-10-24 归档审查所用记录，非本轮重新执行，不代表覆盖率。全上下文测试默认启动前门禁关闭，必须准备独立数据库、受限账号、MQ 命名空间和 Redis 隔离资源，见[测试隔离说明](docs/qa-2026-10-14-p1.md)。

## 项目截图

以下均为真实历史 Run 页面，不是当前重新执行或生成的效果图。截图来源及演示步骤见 [Demo 脚本](docs/demo-script.md)。

**Calculator：Run #163，工具参数、返回值与最终答案**

![Run 163 Calculator 实际工具轨迹与结果](docs/images/calculator-run-163.png)

**RAG：Run #164，历史刷新恢复后的状态、轨迹与来源**

![Run 164 RAG 历史结果恢复](docs/images/rag-run-164.png)

## 已知限制与后续规划

- 本地单用户项目，无认证授权和多租户隔离；API 与 Compose 端口绑定 loopback，不应直接开放公网。
- MQ 与 MySQL 无事务 Outbox；初始补投使用同一 runId，审批提交后发消息的崩溃窗口仍需人工恢复。
- Lease 是协作式停止机制，没有数据库 fencing token；检查与写入间存在竞态，已发出的外部副作用不能撤销。
- QA 计数为单进程内存状态，重启重置、多实例不共享；无法提供供应商侧金额硬限制。
- SSE 连接保存在单实例，无持久事件回放；终态页面刷新主要通过 GET，显式历史 snapshot 另有真实验证。
- Step 摘要长度受限，来源优先保留但并非完整引用数据库；模型回答与引用尚无通用事实校验。
- QA 模式从实际 HTTP 观测聚合多轮 usage；普通模式依赖框架保留的原始元数据，多轮聚合丢失来源时仍可能显示 unavailable，不能保证所有路径都有完整用量。
- 真实 RAG 仅覆盖单文档有答案路径；Search、完整 Browser Write、供应商异常路径、多文档排序及高并发尚未完成完整 E2E。
- Browser URL 检查不是网络隔离沙箱，DNS 重绑定与任意页面脚本仍需部署层防护；有审批不等于任意写操作安全。
- Vite 构建存在大 chunk 警告；App.vue 仍承载较多工作台逻辑，可在后续版本按证据驱动优化。
- 四个数据库身份已完成轮换，公开旧密码在实际密码认证路径均被拒绝；Git历史仍保留失效文本。SUPERUSER、内部trust、root管理权限、灾备演练及改密后HTTP验收等剩余事项见[V1安全交付清单](docs/v1-release-checklist.md)。

后续优先补足隔离集成环境、供应商异常/无答案路径和多文档检索质量验证，再考虑扩展功能。当前不规划通过堆叠框架替代这些验证工作。
