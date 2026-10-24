# 真实 DeepSeek + RAG：多工具预算修复验收

日期：2026-10-21（Asia/Shanghai）。Git 基线：main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed。

## 结论

**本次真实 RAG Agent 核心链路：PASS。多 tool_calls 预算兼容分支：VERIFIED。**

DeepSeek 首轮在实际发送 parallel_tool_calls=false 的情况下仍生成两个 searchKnowledge。实际装配的 RagQaToolCallingManager 执行第一个合法调用，对第二个返回 SKIPPED/BUDGET_EXCEEDED；第二轮保留原 assistant 的两个调用及各自响应。DeepSeek 接受该历史，返回 HTTP 200、finish_reason=stop，依据真实百炼 Embedding + PGvector 检索回答17天，并引用实际来源文件。

这不是完整 HTTP / MQ / 持久化 AgentRun / Vue / SSE 的 RAG E2E 验收。本次按授权复用隔离启动器，直接运行现有 AgentAiService.execute；没有创建数据库 Task、Run、Step、Approval，没有启动 Consumer、Recovery 或 Web 应用。

## 前置检查与免费验证

- 原31个待处理文件在开始时记录SHA-256，暂存区为空；未执行任何Git暂存、提交、推送或破坏性操作。
- Docker Desktop 29.5.3 正常。MySQL8.4 / PGvector PG17 healthy；Redis PING=PONG，PGvector pg_isready正常。
- RocketMQ5.3.2 NameServer及Broker运行；从Broker容器查询DefaultCluster / agentflow-broker正常、ACTIVATED=true。
- 起初从NameServer容器查询Broker广播的127.0.0.1地址失败，原因是查询容器的回环地址不是Broker；改为在Broker容器只读查询即成功，未修改MQ配置。不能将该查询位置错误认定为daemon或Broker失联。
- AgentFlow Java进程0；业务Consumer Group查询返回CODE206/not online。Social Browser的两个现有容器保持运行，未操作。
- MySQL只读核对非终态Run=0、PENDING/APPROVED审批=0；全表摘要记录用于前后比较。
- 文档及来源检查通过，vector_store仅1条，列类型vector(1536)，实际向量长度1536。
- 干跑实测activeManager=com.agentflow.backend.ai.qa.RagQaToolCallingManager。DeepSeek与百炼Key各自配置且独立，不输出具体值；模型为deepseek-flash / text-embedding-v4，FLOAT、1536维。
- 干跑Chat/Embedding应用及HTTP计数全部0；仅注册searchKnowledge，未强制tool_choice。
- 本次日期专用启动器复用既有隔离实现，仅更新问题、内存QA标识、防重复标记与证据路径，并增加安全配置/文档观测。不改正式业务实现或模型配置。
- 相同启动器拦截器的4个回环Fake场景通过：单调用、多调用、第二轮继续调用、503零重试；没有真实供应商请求。不是本轮重新运行361项后端安全套件；361项通过属于上一轮记录。

本轮Fake证据位于项目外：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/rag-budget-fake-preflight-2079399401915798265.jsonl`。

## 执行入口与请求保护

问题：

> 请根据已上传的 CIP-482 项目文档，回答该项目的运行日志保留期限是多少天，并指出信息来自哪个文档。如果文档没有提供答案，请明确说明。

为符合现有RagQaBudget的QA前缀门禁，实际user消息在上述内容前添加`QA `，没有添加答案、正文或来源文件名。第一轮发送前拦截器确认消息不含17或目标来源文件名。工具由模型正常自主选择，tool_choice缺省；不是测试代码直接调用检索。

入口：项目外`LiveKnowledgeBudgetAgentQa20261021`，内存执行ID为20261021001，**不是数据库Run ID**。实际使用Spring AI2.0.1、OpenAI Java SDK4.49.0及项目真实KnowledgeSearchTool / KnowledgeSearchService / ValidatedEmbeddingModel / PgVectorStore。

仅bounded-rag-qa生效，2 Chat / 1 Embedding / 1实际工具限制同时由独立拦截器和原HTTP Boundary执行。SDK max-retries=0，HTTP transport关闭连接重试、重定向及SSL重定向；Chat60秒、Embedding30秒，最大输出256 Token。工具白名单仅KnowledgeSearchTool，无Calculator/Search/Browser/URL Reader/写操作；schema初始化关闭，数据库连接只读。

防重复标记：

`C:/Users/18792/.codex/visualizations/2026/09/14/01a09fae-04d3-79c0-ae26-1ef29da31936/rag-agent-budget-aware-20261021.once`。

标记通过CREATE_NEW创建并保留。只有一次live启动，没有重启清零、重试、第二个问题、上传或入库。进程级预算不是跨重启持久化限额，¥0.10是预算目标而非供应商侧金额硬上限。

## 真实模型与工具顺序

执行时间：2026-10-21 00:18:57.706～00:19:08.828（Asia/Shanghai，含启动及最终只读检查）。

1. 首轮DeepSeek POST /chat/completions，HTTP200，finish_reason=tool_calls。
2. 模型生成两个调用：

| 调用ID | 工具与真实参数 | 实际处理 |
| --- | --- | --- |
| call_00_U76uT403u7K1byVma3av2010 | searchKnowledge，query=`CIP-482 运行日志保留期限 天` | EXECUTED / SUCCESS |
| call_01_yUFa6bAv6nvjCqR1UUxQ8906 | searchKnowledge，query=`CIP-482 project operational log retention period days` | SKIPPED / BUDGET_EXCEEDED |

3. 仅首个调用真正进入KnowledgeSearchService；使用其真实查询参数调用百炼POST /compatible-mode/v1/embeddings，HTTP200。返回1条1536维向量，元素全部为有限数值。
4. 真实PGvector similaritySearch执行topK=5、similarityThreshold=0.0、filter=NONE。返回目标唯一Chunk，未按文件名硬编码检索结果。
5. 第二轮发送前，启动器验证原assistant调用数组完整、两个ID各自恰好一个tool响应；实际执行ID包含真实检索结果，跳过ID只包含如下结构化状态，不含虚构的文档事实：

```json
{"status":"SKIPPED","reason":"BUDGET_EXCEEDED","executed":false,"message":"Not executed: QA tool budget or argument restriction"}
```

6. 第二轮DeepSeek HTTP200、finish_reason=stop，没有新tool_calls，返回正确事实与来源。因此本次确实覆盖了多调用兼容分支，不能只归因于模型刚好只调用一次。

## 检索证据与最终答案

- documentId：`6ec44586-22a3-4622-84f5-ec0432174680`。
- Chunk ID：`2664ef8e-e6e6-4210-8399-4a66636020a9`。
- source及sourceFileName：`AgentFlow-QA-CIP-482.txt`。
- metadata还包含contentType=`text/plain; charset=UTF-8`。
- similarityScore：0.7664191573858261；原始距离：NOT OBSERVED，未推算为实测距离。

实际检索到的完整专用虚构QA Chunk：

```text
项目代号：CIP-482。

项目联系人：橙羽。

运行日志保留期限：17 天。

系统维护窗口：每周四凌晨 02:20。
```

DeepSeek最终原样回答：

> **CIP-482 项目的运行日志保留期限是 17 天。**
>
> 信息来源：`AgentFlow-QA-CIP-482.txt`
>
> 该文档中同时记录的项目信息包括：项目联系人为橙羽，系统维护窗口为每周四凌晨 02:20。

最终期限、来源及额外两条事实均与实际检索内容一致。只有一个Chunk，topK=5不代表返回了5条，也不能证明多文档语义排序、隔离或无答案拒答质量。

## 请求次数、usage与耗时

| 调用 | HTTP状态 | finish_reason | 输入 / 输出 / 总Token | 至响应头耗时 | 调用含响应观测耗时 |
| --- | --- | --- | --- | --- | --- |
| DeepSeek Chat1 | 200 | tool_calls | 443 / 101 / 544 | 753.2145 ms | 1721.1095 ms |
| 百炼查询Embedding1 | 200 | 不适用 | prompt=16 / total=16 | 701.8473 ms | 704.4712 ms |
| DeepSeek Chat2 | 200 | stop | 668 / 57 / 725 | 116.0336 ms | 974.3089 ms |

两轮Chat真实usage合计：输入1111、输出158、总1269 Token。Embedding另计16 Token，不将不同供应商用量混成一张账单。未查询实际扣费，账单金额NOT OBSERVED。

AgentAiService.execute总耗时6086.3962 ms；检索Service含Embedding耗时932.5192 ms；Embedding含解析851.1799 ms。上述均为单次运行数据，不是平均时延、吞吐量或性能提升比例。

最终应用拦截器计数Chat2/Embedding1；HTTP网络边界计数Chat2/Embedding1；实际KnowledgeSearchService调用1次。预算snapshot为runs=1、uploads=0、probes=0、stopped=false；runs只代表内存QA登记。

## Trace与未覆盖范围

真实AgentAiExecutionResult包含usedTools=[KnowledgeSearchTool]，以及：

```text
RAG QA tools: executed=1, skipped=1, failed=0
RAG QA call call_01_yUFa6bAv6nvjCqR1UUxQ8906: SKIPPED/BUDGET_EXCEEDED
RAG QA call call_00_U76uT403u7K1byVma3av2010: EXECUTED/SUCCESS
RAG query: CIP-482 运行日志保留期限 天
RAG sources: AgentFlow-QA-CIP-482.txt
```

这些结果、真实调用ID、工具响应及决策已持久化到独立JSONL证据；**没有写入agent_run或agent_step**。HTTP POST /run、MQ调度、Redis Lease执行、Run状态机、数据库Step/Trace写入、Vue展示及Live SSE均为本轮NOT VERIFIED。Redis和MQ仅完成就绪检查。

## 新观察：应用结果usage保留缺口

供应商原始HTTP响应的两轮usage均存在且已通过AgentAiResponseMetadata.fromJson完整保存，finish_reason也正常。不能将其写为“供应商没有返回usage”。

但最终AgentAiExecutionResult.metadata的inputTokens/outputTokens/totalTokens仍为null，usageScope=last_response；最终finish_reason=stop被保留。当前AgentAiResponseMetadata.from(ChatResponse)只在nativeUsage为CompletionUsage时取原始字段，否则有意返回unavailable；AgentAiService仅对Calculator QA的QaModelBudget调用responseMetadata，RagQaBudget没有相同HTTP元数据补充路径。

这是本次实际观察到的应用结果层可观测性缺口。具体最终ChatResponse的usage运行时类型本轮未记录，不能进一步断言是哪一SDK/框架层丢失。没有将外部记录的1269伪造为应用对象或数据库已保存的值；也没有修改代码后再付费复测。建议后续用Fake两轮调用免费定位并最小修复RAG QA元数据衔接。

未观察到鉴权、HTTP、响应解析、向量维度、检索、工具响应协议或预算超额错误。

## 数据保护

| 表 | 执行前 | 执行后 |
| --- | ---: | ---: |
| agent_task | 12 | 12 |
| agent_run | 7 | 7 |
| agent_step | 16 | 16 |
| agent_approval | 0 | 0 |
| vector_store | 1 | 1 |

四个MySQL表全部行摘要及向量库ID/正文/metadata/完整向量摘要前后一致。历史Run1/2/3/4/7仍FAILED，162/163仍COMPLETED；无新增非终态任务或审批。真实.env字节比较及本轮独立哈希检查均未变化。未删除、更新或重建任何历史业务记录、向量及索引。

## 可复核执行证据

真实证据：[2026-10-21-rag-agent-budget-aware.jsonl](qa-evidence/2026-10-21-rag-agent-budget-aware.jsonl)。54条事件，12102字节，SHA-256：

`E5B3ED49580C390B01749862626E4AAA9B78529F7AF5CA4763FD4F9F4AFC5B0A`。

关键事件依次为activeManager、modelCallsBeforeAuthorization、registeredTools、modelResponse、modelToolCalls、actualToolServiceInvocation、embeddingResponse、retrievedChunk、toolResultSentToModel、skippedToolResultSentToModel、toolBudgetDecisions、agentResult、acceptance、budget、allBusinessAndVectorRowsUnchanged、envUnchanged、result。

没有保存API Key、Authorization、Cookie、数据库密码或完整向量。原31个待处理文件逐一哈希一致；仅新增本报告与上述真实证据2个项目文件。当前共33个待处理文件，5个tracked修改、28个untracked，暂存区为空，HEAD不变。项目外旧QA源码和历史证据未覆盖。

## 停止与下一步

本轮唯一授权执行已结束，不再启动该live入口，不继续第二个问题、无答案测试、Browser或其他付费测试，不commit/push。下一步优先免费定位上述RAG结果元数据缺口，之后由用户决定证据归档与后续验收范围。
