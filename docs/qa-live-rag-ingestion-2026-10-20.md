# Real RAG Phase 2：TXT 入库与语义检索证据核对

日期：2026-10-20（Asia/Shanghai）。基线：main / 27d45c9。

## 最新结论：只读语义检索补测 PASS；原始试验的观测缺口保留

2026-10-20 14:35（Asia/Shanghai），经另行授权，仅新增一次查询 Embedding 请求，现有 KnowledgeSearchService 实际返回指定 Chunk，内容及来源均正确。补测的完整脱敏观测已持久化，详见末节。当前只能证明单 Chunk 的真实检索链路可用，不能证明多文档语义排序质量或完整 Agent RAG 问答效果。

以下原始试验结论和未观察项按历史事实保留，不追溯补造上传 HTTP 状态、usage 或耗时。

## 原始试验结论：PARTIAL

专用 TXT 已通过现有入库链路持久化至 PGvector；Docker 恢复后仍能读取完整中文内容、来源元数据与合法的 1536 维向量。

唯一一次 live 启动的最终标准输出未能在交互恢复后取回。不能确认语义检索是否完成，也不能恢复准确的 HTTP 状态、请求总数、usage、耗时和相似度。没有再次运行上传或检索来补造证据；不得将本轮标记为完整 RAG Phase 2 PASS。

## 执行方式与安全边界

- 使用项目外部的一次性 QA 启动器；未修改业务代码，未新增检索接口。
- 显式加载 `bounded-rag-qa` 配置与已有 Embedding 兼容实现。临时本机 HTTP 服务使用原有 KnowledgeController / KnowledgeIngestionService；检索计划直接调用原有 KnowledgeSearchService。
- 无 ChatModel、AgentRuntime、MQ Consumer 或 Recovery Bean；未创建 Task / Run。
- PGvector 使用现有表，禁止 schema 初始化；没有修改 HNSW 索引。
- 请求门禁只允许百炼 Embedding 的确切端点；外层最多两次 SDK 调用，现有上传作用域与独立探针作用域分别最多一次实际 HTTP 尝试。自动重试与重定向关闭，超时 30 秒。
- Live 启动只执行了一次；项目外保留原子单次执行标记。恢复阶段没有再次调用任何 Embedding、Chat 或语义检索。
- 这是本次外部 QA 执行器的额外收紧，不代表正常应用所有进程都具有跨重启的全局两次限额，也不是供应商侧金额硬上限。

## 免费预检：实际已观察

- `docs/fixtures/AgentFlow-QA-CIP-482.txt`：UTF-8，140 字节。
- 原有 Tika 解析及 Chunking：四条中文事实完整，恰好 1 Chunk。
- 干跑供应商请求数为 0；ChatModel / Consumer Bean 数为 0。
- 干跑前后 MySQL 内容摘要相同，向量数保持 0；干跑确认 `.env` 未变。
- MySQL 非终态 Run 为 0，Approval 为 0；实际 MQ 消费组积压及 in-flight 均为 0，无在线 AgentFlow Consumer。

## 真实入库：恢复后直接核实

| 字段 | 实际值 |
| --- | --- |
| sourceFileName | AgentFlow-QA-CIP-482.txt |
| documentId | 6ec44586-22a3-4622-84f5-ec0432174680 |
| Chunk ID | 2664ef8e-e6e6-4210-8399-4a66636020a9 |
| contentType | text/plain; charset=UTF-8 |
| 向量维度 | 1536 |
| 向量元素 | 无 NaN / Infinity |
| 新增向量数 | 1 |

数据库保存的 Chunk 全文：

```text
项目代号：CIP-482。

项目联系人：橙羽。

运行日志保留期限：17 天。

系统维护窗口：每周四凌晨 02:20。
```

这是入库事实证据，不等同于查询已命中。没有通过 SQL 手工插入向量。

## 未恢复的运行观测

- 上传 HTTP 状态码：NOT OBSERVED。现有 Controller 的正常成功状态为 201，但不能把静态代码当作本次实际响应观测。
- 上游 HTTP 精确状态码、总次数、Token usage、耗时：未恢复。至少一次成功向量化可由受控入库链路及已提交向量交叉支持；不能声称已观察到两次成功 HTTP 请求。
- 检索问题：`CIP-482 项目的运行日志会保存多少天？`。
- 是否执行该检索、是否命中新文档、相似度：NOT OBSERVED。
- 实际费用：未知，未查询账单；不得沿用前一阶段独立探针的 24 Token 当作本轮用量。预算目标为人民币 0.10 元，并非金额保证。
- 元数据输出采用临时进程标准输出，未持久化完整观测结果，这是此次 QA 证据保存的缺口，不是已证实的业务代码缺陷。

## 数据记录核对

| 表 | 执行前 | 恢复后 |
| --- | ---: | ---: |
| agent_task | 12 | 12 |
| agent_run | 7 | 7 |
| agent_step | 16 | 16 |
| agent_approval | 0 | 0 |
| vector_store | 0 | 1 |

Task #121 / #122 仍存在，Run #162 / #163 仍为 COMPLETED，Step #363～365 仍存在。没有删除或更新历史业务数据的操作。Live 结束后的逐行内容摘要输出未恢复，不能宣称本轮已取得前后全部历史行逐字节一致的证据。

## 环境与后续条件

恢复核查时 Docker Desktop 29.5.3 可连接；仅启动已有五个 AgentFlow 容器。MySQL / PGvector healthy，Redis PONG，RocketMQ 5.3.2 Broker 注册正常。PGvector 扩展 0.8.6，原有 `vector(1536)` 列与 `spring_ai_vector_index` 保留。

恢复前曾观察到 Docker 进程不存在、WSL Stopped 和 daemon 管道不可达；不能仅凭这些后续状态断言 live 请求失败或确定故障发生时刻。未强制终止 WSL，未删除/重建数据卷。

原始试验结束时的建议为：另行授权最多一次仅检索的真实 Embedding 请求。该补测现已获得授权并完成，详见后文；没有重复上传或调用 Chat。当前仍不进入 DeepSeek 自主 KnowledgeSearchTool 问答。

本轮未执行 commit / push，未修改真实 `.env`。原有 20 个待处理文件保留，项目内仅新增专用 TXT fixture 和本报告。

## 只读语义检索补测：PASS

### 执行范围与证据

- 执行时间：2026-10-20 14:34:58～14:35:06（Asia/Shanghai）。
- 证据文件：[2026-10-20-rag-retrieval.jsonl](qa-evidence/2026-10-20-rag-retrieval.jsonl)。每个事件均带 UTC 时间；在发送请求前及各关键阶段追加写入并强制刷盘，而非仅保留终端输出。
- 证据为 26 条 JSONL 事件，4262 字节；SHA-256：`E747953FE6A80FD2539512BF112064EAA25C9601C7D1DB01EFF69D7DDAD33BE5`。
- 复用项目外隔离启动器的配置加载、数据库快照和辅助逻辑，增加单次只读检索入口；未修改任何业务实现或新增 HTTP 接口。
- 执行器源码：`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/ReadOnlyRagRetrieval20261020.java`，复用同目录 `LiveRagPhase2.java`；保留独立的单次执行标记防止重复启动。
- 免费干跑先通过：供应商请求 0 次，目标数据及配置门禁通过，前后数据摘要与 `.env` 均一致。

### 实际调用链与隔离检查

```text
KnowledgeSearchService.search(自然语言问题)
→ VectorStore.similaritySearch(SearchRequest)
→ ValidatedEmbeddingModel
→ CompatibleOpenAiEmbeddingModel
→ 原有 RagQaHttpBoundary
→ 百炼 text-embedding-v4
→ PgVectorStore 查询
→ KnowledgeSearchService 返回内容与 sourceFileName
```

执行前只读 SQL 仅用于校验数据范围、维度与快照，不用于代替语义检索。观测代理原样转发现有服务的 SearchRequest 并记录结果，没有添加过滤、修改分数或硬编码答案。

现有服务使用全库检索，`topK=5`、`similarityThreshold=0.0`、`filter=NONE`，没有租户或 documentId 过滤。本次启动器要求向量库恰好只有一个且来源匹配的目标 QA Chunk，否则拒绝付费执行；这不是产品层多租户隔离能力。

本次不启动 ChatModel、Consumer、Recovery、上传 Controller 或 AgentRuntime。MySQL 和 PGvector 的每个连接均设置只读，VectorStore 禁止 schema 初始化；外层只允许一次、确切 Embedding 端点和指定查询，现有 probe scope 在实际网络边界也只允许一次。SDK 重试、网络重试与重定向均关闭，Embedding 超时 30 秒。

### 实际请求、响应与结果

| 项目 | 实际观测 |
| --- | --- |
| 查询 | 系统运行日志需要保存多长时间？ |
| Provider / Model | 百炼北京 / text-embedding-v4 |
| 请求路径 | POST /compatible-mode/v1/embeddings |
| 请求参数 | dimensions=1536，encoding_format=float，1 条输入 |
| 上游 HTTP 状态 | 200 |
| SDK 应用层调用次数 | 1 |
| 实际网络边界 HTTP 尝试次数 | 1 |
| 返回向量 | 1 条，1536 维，全部为有限数值 |
| prompt_tokens / total_tokens | 10 / 10，来自供应商真实响应 |
| HTTP 至响应头耗时 | 1076.2681 ms |
| Embedding 含 SDK 映射耗时 | 3026.0978 ms |
| Service 检索总耗时 | 3198.3884 ms |
| topK / 实际返回数 | 5 / 1 |
| 相似度 | 0.5807909071445465，来自返回 Document.getScore() |
| 原始距离 | NOT OBSERVED，不由相似度反推 |
| 异常 | 未出现；证据中无 exception 事件 |
| Chat / 上传 / 新 Run | 0 / 0 / 0 |

以上耗时均为这一次执行的单次测量，不代表平均延迟、吞吐量或生产性能。实际账单金额未查询，不把请求限额称为金额硬上限。

检索返回：

- Chunk ID：`2664ef8e-e6e6-4210-8399-4a66636020a9`。
- documentId：`6ec44586-22a3-4622-84f5-ec0432174680`。
- source / sourceFileName：均为 `AgentFlow-QA-CIP-482.txt`。
- Chunk 包含全部四条原文事实，包括 `运行日志保留期限：17 天。`；Service 返回的内容与 sourceFileName 同样匹配，全文保存在证据的 `serviceResult` 与 `vectorStoreResult` 事件中。

### 数据保护与验收边界

| 表 | 补测前 | 补测后 |
| --- | ---: | ---: |
| agent_task | 12 | 12 |
| agent_run | 7 | 7 |
| agent_step | 16 | 16 |
| agent_approval | 0 | 0 |
| vector_store | 1 | 1 |

执行前后对四个 MySQL 表的全部行、以及向量表的 ID、内容、元数据和完整向量分别计算内容摘要，比较结果一致；未输出向量全文或敏感业务内容。Run #162 / #163 仍为 COMPLETED，其余五个历史 Run 仍为 FAILED，无非终态 Run 和待恢复审批。`.env` 内容比较一致。

结论：本次补测符合“一次真实查询、现有 Service、正确内容、可追溯来源、持久化证据、无业务写入”的验收标准，标记为 PASS。原始上传 HTTP 状态和原始试验用量仍不可追溯；真实 DeepSeek 自主 KnowledgeSearchTool、无答案测试、多文档排序与高并发均未验证。本次没有为这些范围发起额外请求，也没有执行 commit / push。
