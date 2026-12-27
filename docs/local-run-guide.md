# 本地运行与复现指南

适用基线：V1 RAG 里程碑 cda4e5c及后续文档归档。命令使用 Windows PowerShell；每个终端从项目根目录开始。本文依据仓库配置和历史实测编写，2026-12-27仅复核文档，未重新启动服务或调用供应商。

2026-10-30已完成四个数据库身份的密码轮换，新密码及JDBC只读连接验证通过；改密后的Spring Boot HTTP健康接口与历史GET尚未验证。剩余安全边界见[V1交付清单](v1-release-checklist.md)。不要从Git历史恢复旧密码。

## 1. 选择复现路径

| 路径 | 需要什么 | 是否调用付费 API |
| --- | --- | --- |
| 阅读源码、报告、截图 | Git 与编辑器 | 否 |
| 安全单元测试、Fake HTTP、构建 | Java 21、Node 22.11+、可下载依赖的网络 | 否；Fake 不证明真实供应商可用 |
| 基础设施与历史结果只读查看 | Docker、数据库凭据、已存在的历史数据 | GET 不调用模型；启动后台组件前必须排查旧任务 |
| 新的 Chat / Calculator Run | Chat Key、模型、正常基础设施 | 是，工具调用可能需要多轮 Chat |
| 文件上传或 RAG 问答 | 独立 Embedding Key、兼容模型和 Chat 配置 | 上传调用 Embedding；RAG 问答通常调用 Chat 与查询 Embedding |

不要把“有额度”理解为无限授权。首次真实测试应单独限定 Run、请求数、工具和停止条件。构建过程可能下载 Maven / npm 包，但不应访问模型接口。

## 2. 环境要求

- Java 21 JDK，JAVA_HOME 指向 JDK 根目录，不能指向 bin 或只有 JRE 的目录。
- Node.js 22.11+；当前测试命令使用 Node 的 --experimental-strip-types。
- Docker Desktop，启用 Linux containers / WSL2，带 Compose v2。
- Git；Maven 使用 backend/mvnw.cmd，无需全局安装 Maven。
- 可用端口：3306、5432、6379、9876、10909、10911、10912、8080、5173。

```powershell
java -version
node --version
npm.cmd --version
docker version
docker compose version
Set-Location backend
.\mvnw.cmd -v
Set-Location ..
```

后端/前端未容器化，分别运行在 Windows 主机。Broker 配置的 127.0.0.1 与这个部署方式一致；迁移到远端或全容器环境时需要重新评估网络配置。

## 3. 本地配置

仅对新克隆执行以下保护性复制；不要覆盖已有文件：

```powershell
if (-not (Test-Path .env)) { Copy-Item -LiteralPath .env.example -Destination .env }
```

在本机编辑 .env，格式为不带引号的 KEY=value，不使用 export 或反斜线续行。不要粘贴密钥到聊天、命令输出或截图。模板是通用 OpenAI 配置，复现本项目历史 DeepSeek / 百炼组合时需在本机分别设置：

| 变量 | 用途 / 本地填写要求 |
| --- | --- |
| MYSQL_PASSWORD | MySQL 应用账户密码；新卷创建 agentflow 账户 |
| MYSQL_ROOT_PASSWORD | 新卷初始化 root 密码；应用不应使用 root |
| RAG_DB_PASSWORD | PGvector 的 agentflow_rag 账户密码 |
| AI_BASE_URL | 历史实测为 https://api.deepseek.com；配置门禁也接受其 /v1 路径 |
| AI_API_KEY | 仅填本地 DeepSeek Key |
| AI_MODEL | 历史实测别名 deepseek-flash，不代表固定模型修订版本 |
| AI_TIMEOUT | 普通模式默认 60s |
| EMBEDDING_BASE_URL | 北京业务空间 OpenAI-compatible 地址，结尾 /compatible-mode/v1；不再加 /embeddings |
| EMBEDDING_API_KEY | 独立百炼 Key，不使用 DeepSeek Chat Key |
| EMBEDDING_MODEL | text-embedding-v4 |
| EMBEDDING_DIMENSIONS | 1536 |
| EMBEDDING_TIMEOUT | 默认 30s |
| REDIS_PASSWORD | 可选；Compose 与后端读取同一值，本地默认不认证 |

北京兼容地址按百炼控制台所属业务空间填写。当前代码允许 https://dashscope.aliyuncs.com/compatible-mode/v1 或业务空间的 *.cn-beijing.maas.aliyuncs.com/compatible-mode/v1；不要混用其他地域 Key 与端点。最终请求为该 Base URL 加 /embeddings。不要直接把通配符当实际域名。

Spring Boot 在从 backend 或根目录启动时，通过 application.properties 的 spring.config.import 加载根目录 .env；Docker Compose 另行读取根目录 .env。**不是只有 Docker 才会加载配置**。已有 PowerShell 进程环境变量优先，修改文件后运行中的后端不会自动换 Key。

正常模式为兼容其他供应商保留 Embedding 向 Chat 配置回退；DeepSeek 不提供这里需要的 Embedding，务必显式设置全部 EMBEDDING_*。bounded-rag-qa 启动门禁禁止该回退。

文件中的数据库密码必须与现有卷内账户匹配。更改 .env 不会修改已初始化账户；Compose 的 MYSQL_USER / POSTGRES_USER 固定为 agentflow / agentflow_rag，不能仅改 Spring 用户变量就假定数据库也已变更。旧凭据轮换须单独制定账户变更与回退方案。

配置存在只代表 CONFIGURED，真实认证与模型可用性需要另行授权真实请求，不能由启动或静态检查宣称 VERIFIED。

## 4. 启动基础设施

先在根目录检查配置；不要打印完整 docker compose config，它可能展开密码：

```powershell
docker compose config --quiet
docker info
docker compose up -d
docker compose ps
```

已有容器且不需要重新应用配置时，可使用 docker compose start。不要执行 down -v、prune 或删除数据卷来解决启动错误。

| Compose 服务 | 容器 | 数据职责 |
| --- | --- | --- |
| mysql | agentflow-mysql | Task / Run / Step / Approval，命名卷持久化 |
| pgvector | agentflow-pgvector | 文本 Chunk / metadata / vector，命名卷持久化 |
| redis | agentflow-redis | 临时执行租约，无持久卷 |
| rocketmq-nameserver | agentflow-rocketmq-nameserver | MQ 路由 |
| rocketmq-broker | agentflow-rocketmq-broker | 消息存储，命名卷持久化 |

MySQL 与 PGvector 应显示 healthy；MQ、Redis 的 Up 不等于可用，继续检查：

```powershell
docker exec agentflow-pgvector sh -c 'pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB"'
docker exec agentflow-redis sh -c 'if [ -n "$REDIS_PASSWORD" ]; then REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli PING; else redis-cli PING; fi'
docker exec agentflow-rocketmq-broker sh -c 'sh /home/rocketmq/rocketmq-5.3.2/bin/mqadmin clusterList -n rocketmq-nameserver:9876'
```

密码只在容器内由已有环境变量展开，不打印其值。mqadmin 在 Broker 容器执行，避免广告地址 loopback 指向错误容器。

### 已有数据：先排查后台执行

先只读检查 MySQL 是否已有业务表：

```powershell
'SHOW TABLES;' | docker exec -i agentflow-mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u"$MYSQL_USER" "$MYSQL_DATABASE"'
```

若四张业务表已存在，再查询：

```powershell
$qaReadSql = @'
SELECT status, COUNT(*) AS count FROM agent_run GROUP BY status;
SELECT COUNT(*) AS nonterminal FROM agent_run WHERE status NOT IN ('COMPLETED','FAILED');
SELECT status, COUNT(*) AS count FROM agent_approval WHERE status IN ('PENDING','APPROVED') GROUP BY status;
'@
$qaReadSql | docker exec -i agentflow-mysql sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u"$MYSQL_USER" "$MYSQL_DATABASE"'
docker exec agentflow-rocketmq-broker sh -c 'sh /home/rocketmq/rocketmq-5.3.2/bin/mqadmin consumerProgress -n rocketmq-nameserver:9876 -g agentflow-run-execution-consumer'
Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue | Where-Object { $_.LocalPort -in 8080,5173 }
Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Select-Object ProcessId,Name
```

如存在非终态 Run、待决定或可能恢复的审批、消息积压、其他 Consumer / 后端，先停止启动，核对具体状态和执行授权。不要删除消息或手工改状态来通过检查。Consumer 未在线可能返回管理错误；也需要结合历史队列积压判断，不能把命令失败当作积压为零。

全新卷还没有业务表时，不运行依赖这些表的查询。首次启动由 schema.sql 创建四张表，无历史任务可恢复。不要向旧数据库导入伪造的 Run #163 / #164；新克隆没有这些记录，可直接看仓库证据。

### 初始化边界

MySQL 使用 spring.sql.init.mode=always 执行 [schema.sql](../backend/src/main/resources/schema.sql)，CREATE IF NOT EXISTS 并按列存在性补充既有迁移字段，不清空数据。账户需要相应建表 / 变更权限。

[PgVectorConfiguration](../backend/src/main/java/com/agentflow/backend/knowledge/config/PgVectorConfiguration.java) 初始化扩展、vector_store 与索引并验证列维度，需要 PG 扩展 / DDL 权限。Compose 的本地初始化账户具备较宽权限，不是生产受限账号示例。1536 维不一致会明确失败，不会自动改列或重建索引；模型更换即使维度相同，也不能混用不同向量空间。

## 5. 启动应用

确认前述检查安全，再从独立终端启动后端：

```powershell
Set-Location backend
.\mvnw.cmd spring-boot:run
```

另一个终端启动前端：

```powershell
Set-Location frontend
npm.cmd ci
npm.cmd run dev -- --host=127.0.0.1 --strictPort
```

前端 http://localhost:5173/；后端 http://127.0.0.1:8080/api/health。CORS 默认允许 localhost / 127.0.0.1 的 5173；strictPort 避免占用时静默换成 5174。前端默认 API http://localhost:8080，可通过其现有 VITE_API_BASE_URL 调整。

启动成功应看到后端 8080 监听、数据源初始化、单个业务 Consumer 注册且无异常。不要仅凭健康接口 200 推断每项基础设施或模型认证都通过。

### 有界 QA 模式

以下是启动配置，不是付费调用授权；两个 profile 不能同时启用：

```powershell
# backend；Calculator 专用，替代普通启动命令
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=bounded-qa'
# backend；RAG 专用，替代上述命令，不能再开第二个后端
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=bounded-rag-qa'
```

| 模式 | 实际应用限制 |
| --- | --- |
| bounded-qa | Calculator 唯一工具；每 Run 2 次 Chat、进程 4 次且最多 2 个 Run；每 Run 一次 Calculator |
| bounded-rag-qa | QA 前缀任务一次 Run；进程 2 次 Chat、1 次查询 Embedding、1 次实际 KnowledgeSearch；禁上传、探针、Retry 和其他工具 |

两者最大输出 256 Token，Chat 60s；RAG Embedding 30s，SDK 重试关闭，专用网络传输不重试、不重定向。限制在实际 HTTP 发送前与工具执行前生效。正常业务模式不使用这些专用 QA 白名单。

历史独立 QA 启动器曾使用较宽的 RagQaBudget 构造配置；不要把它的 4 次 Embedding 等限额当成当前完整应用 profile 的限额。进程重启会清空计数，多实例不能共享额度，不是全局金额限制；不要通过重启绕过本轮预算。

## 6. 免费只读检查

```powershell
Invoke-RestMethod http://127.0.0.1:8080/api/health
Invoke-RestMethod http://127.0.0.1:8080/api/tasks
```

已有真实 runId 时可调用 GET /api/runs/{id}、/{id}/steps、/{id}/approvals、/{id}/events。不要假设新库中存在示例历史 ID。SSE 可用 curl.exe -N --max-time 5 加实际 events URL 检查；达到时限退出不等同于服务故障。

| 操作 | 状态码 / 影响 |
| --- | --- |
| POST /api/tasks，JSON title | 200，写 MySQL；不会立即运行模型 |
| POST /api/tasks/{taskId}/run | 202，创建 Run 并调度，可能付费；不要超时后重复提交 |
| POST /api/runs/{runId}/retry | 202，仅 FAILED 可创建新 Run；可能重新产生外部操作 |
| POST /api/knowledge/files，multipart file | 201，解析并同步向量化 / 入库；会消耗 Embedding |
| Approval approve / reject | 改变决策，approve 可能恢复外部动作，不能作为只读演示 |

COMPLETED 只说明执行流程完成，finish_reason=stop 不保证事实正确；length 需要检查内容完整性。缺失 usage 应为 unavailable，不填零。Task 的旧 status 字段不能代替 Run.status。

两个 QA profile 可从实际 HTTP 响应聚合多轮 usage；普通模式依赖框架原始元数据，若聚合后丢失字段来源则保留 unavailable，不估算补齐。历史真实 Token 数据据此限定到报告中的具体 QA 模式和 Run。

## 7. 安全测试与构建

不需要真实 API Key、Docker 或业务数据库即可运行下述安全范围；测试使用 Fake / Mock，不把它们写成真实供应商成功：

```powershell
Set-Location backend
.\mvnw.cmd '-Dtest=*Tests,!AgentflowBackendApplicationTests' test
.\mvnw.cmd package -DskipTests
Set-Location ..
Set-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run build
```

先确认 JAVA_HOME 和依赖下载网络正常。缓存齐全时可选 Maven -o 离线执行；未缓存时离线失败不代表代码错误。

完整 AgentflowBackendApplicationTests 需要显式启用及专用隔离数据库 / 账号、MQ namespace、Redis database / key 前缀。门禁在 Spring Context 启动前校验，不能用当前业务库临时绕过。详见 [P1 隔离报告](qa-2026-10-14-p1.md)和[门禁实现](../backend/src/test/java/com/agentflow/backend/qa/IsolatedIntegrationEnvironment.java)。

## 8. 常见错误

| 现象 | 先检查 / 处理 |
| --- | --- |
| java – version 报错 | 使用 ASCII 连字符且无空格的 java -version；JAVA_HOME 指向 JDK21 |
| Maven Wrapper 找不到 Java | 新终端确认 java -version 与 JAVA_HOME；不通过降级 Boot 解决环境问题 |
| docker compose 找不到配置 | 切换到有 docker-compose.yml 的项目根目录 |
| dockerDesktopLinuxEngine 管道失联 | 检查 docker context ls、docker version、Docker Desktop 与 WSL 状态、时间对应日志；不凭单个 runtime 文件断言根因 |
| DB Access denied | 比对既有卷账户与本地配置；不要删除卷或仅改 .env 冒充密码轮换 |
| PGvector 维度不一致 | 核对模型实际输出与已有列，停止索引；不要自动改表或混入异模型向量 |
| /run 或上传返回 503 | 配置门禁未通过；存在 Key 不代表 Key 有效，不输出其值排查 |
| 401 / 402 / 429 / 参数错误 | 停止新增请求，核对供应商认证、余额、模型与协议；不要无限 Retry |
| 8080 / 5173 占用 | 识别所属项目，不终止其他项目；避免重复 Consumer |
| SSE Closed | 终态 Run 不维持活动流是预期行为；以 GET 结果和 snapshot 核对 |
| favicon.ico 404 | 已知非核心展示缺口，不影响 Run 恢复 |
| Vite 大 chunk 警告 | 已知打包体积问题，构建成功不代表已优化 |

不要运行 docker system prune、Factory Reset、wsl --unregister 或清理历史数据库作为常规排错步骤。若需中断其他项目，必须先确认影响和授权。
