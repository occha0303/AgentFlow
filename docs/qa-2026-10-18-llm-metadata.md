# 2026-10-18 Live LLM Quality & Observability Follow-up

## 范围与保护

- main / 5f49d85；开始时 11 个既有未提交文件（5 tracked、6 untracked），不回滚、不暂存、不 commit/push。
- 本轮零真实模型调用；只用 Mock ChatModel、本机随机端口 Fake Provider 和 Mock Mapper/事务验证。
- 不改真实 .env、数据库结构、已有 Task/Run/Step/Approval，不重启或替换正在运行的业务 JVM。
- Task #121、Run #162、Step #363–365 保留；只读核验结果仍是 11 Task / 6 Run / 13 Step / 0 Approval，Run #162 COMPLETED、754 字符，非终态 Run=0。
- 原业务进程日志仍只有上一轮的一次模型请求，不把本轮 Fake 日志当作供应商调用证据。

## 1. 回答不完整：证据与边界

已证实：Run #162 的 MySQL result_text 与上一轮浏览器 result-ready 的哈希一致，结束于 public Greeting。不是仅 500 字符 Step 摘要或 Vue 表格 ellipsis 引起的错觉。

- Run 保存完整 resultText；Step 的 output_summary 才有 500 字符限制。
- Vue Result 直接展示 traceResultText，使用 pre-wrap，没有对最终回答做 substring。
- bounded-qa 的 max_tokens=256 确实偏紧，包含解释和多个 Java 类时存在耗尽风险。
- 但上一轮没有保存 finish_reason 或原始压缩响应，不能追溯确认是否 length，也不能证明是供应商自然停止/其他原因。
- 不追加付费复现，不回填历史 Run #162 的元数据，不猜测实际 Token 或账单。

COMPLETED 表示执行链路成功并已持久化，不代表代码示例可编译、答案正确或语义完整。stop 也不是质量认证；length 表示模型报告长度终止，应保留警告而非一律 FAILED。原有空结果、协议异常、工具上限等失败逻辑保持不变。

## 2. 元数据映射与确定的缺陷

实际依赖：Spring AI 2.0.1 / OpenAI Java core 4.49.0；未更换 SDK。

1. OpenAI SDK 提供 CompletionUsage 原始 nullable 字段；Spring AI 将已知 finish_reason 映射到 Generation metadata，将 usage 放入 ChatResponse metadata。已核对实际 JAR 和同版本官方源码。
2. 原 AgentAiService 只返回文本、工具名和工具详情，丢弃 finish_reason/usage。
3. 原 QaModelHttpBoundary 在 OkHttp network interceptor 中直接 peek 后按 JSON 解析，但 gzip 的透明解压发生在后续 BridgeInterceptor。压缩响应可被 SDK 正确解压，却令 QA 观察解析失败并留下 null。
4. 新增 gzip Fake Provider 测试在修复前真实失败：正文正确，usage 明确为 10/3/13，QA inputTokens 却为 null。修复后相同测试通过。这证实了代码缺陷，不证明 Run #162 的实际响应一定使用了 gzip。

## 3. 最小修复

- 新增 AgentAiResponseMetadata：保留规范化 finish_reason、nullable input/output/total 和 usage_scope；length 产生明确警告，未知值不填 0、不靠正文推断。
- 从原生 SDK Usage 读取可证实的字段，避免 Spring AI EmptyUsage 的默认 0 / DefaultUsage 自动 total 被当作真实供应商数据。真正供应商返回 0 时保留 0。
- QA 每次 HTTP 记录 finish_reason 和真实 usage。对压缩 peek 副本解 gzip，压缩前后都限制 64 KiB，不消费/替换实际 SDK 正文，也不扩大请求次数、超时或 Token 上限。
- QA Run-wide usage 只加总已报告的各轮数值；任一轮缺字段则对应 Run 总数字段 unavailable，不把最后一轮误作整个 Run。单轮预览超限时，可回退到该轮 SDK 原生 usage。
- 非 QA 模式无原生字段来源/只有框架累计 DefaultUsage 时，保守标记 unavailable，不冒充供应商逐轮事实。
- AgentAiExecutionResult 携带 metadata，保留兼容的三参数构造器。
- AgentRunService 将诊断和长度警告放在 EXECUTE summary 的正文预览之前，因此已有 Trace/SSE/刷新接口即可读取。Run.resultText 不添加警告、不截断、不改写。
- 不改 Run 状态、审批、工具选择协议、数据库表、前端或 SDK 依赖。finish_reason 未知/缺失明确标记 unavailable；SDK 对缺失必填 finish_reason 的响应若直接拒绝，则记录 HTTP 成功但模型解析失败，不伪造 stop。
- 日志只记录 ID、计数、状态、数值 usage 和白名单 reason；不记录 prompt、响应正文、Header、Authorization、Key。

## 4. 免费回归

新增 25 项（相对于本轮前的 221 项）：

- BoundedQaTests 新增 6：gzip usage、gzip 两轮 Calculator、length 警告、不完整多轮 usage、解压预览上限/SDK 正文完整、SDK 缺失 finish_reason 的失败不重试。
- AgentAiMetadataTests 16：stop/length/缺失 × usage 有/无 × 完整/不完整文本共 12；加 null/EmptyUsage、原生 total 缺失不得计算、真实零值、任意 provider 字段不泄漏。
- AgentRunResponseMetadataTests 3：stop/length/unavailable 均保持既有 COMPLETED 语义、完整长正文原样保存，500 字符 Trace 中诊断和 length 警告不丢失。
- 既有 400/401/402/429/503、不重试、限额、并发、白名单、审批与恢复测试继续保留。

过程记录：
- gzip 新回归修复前 1 FAIL（预期的红灯）。
- 初步修复后定向 25 PASS。
- 扩展测试中 nullable fixture 曾误用 SDK 不存在的 ofNull；按实际 ofNullable(null) 修正，只涉及测试构造。
- 最终定向 49 PASS、0 失败/错误/跳过。

全量安全单测：246 PASS，0 失败/错误/跳过，33 个显式安全测试类；相对原 221 项新增 25 项。命令由测试文件名生成白名单，明确排除 AgentflowBackendApplicationTests，不启用隔离集成测试。
Maven package -DskipTests：BUILD SUCCESS，未启动应用、未再次执行测试。
前端没有修改，本轮不运行 npm test/build；此前前端 55 项记录不是本轮结果。
完整 @SpringBootTest 未运行，不绕过隔离环境门禁。

## 5. Calculator 下一轮准备

目标：模型自主返回 multiply(left=12345,right=67)，本地工具输出 827115，再由第二次模型请求返回最终答案。

Fake Provider 的真实 Spring AI / SDK / Calculator 链已经验证：
第一轮 tool_calls → 一次本地乘法 → 第二轮 stop，严格两次 HTTP、一次工具；gzip 和 usage 同时覆盖，不使用强制 tool_choice。
这些请求只发往随机本机端口，不是真实 DeepSeek 自主选择证据。

保留每 Run 两次、进程四次、每 Run 一次 Calculator、256 Token、60 秒、零自动重试。
Calculator 数值答复暂不需要提高 Token 上限；若再次返回 tool_calls 或需要第三次请求，按限额停止，不能自动增加。
对于较长 Java 示例，后续可以另行评估 512 Token，但仅增加输出预算就可能令最大输出计费部分翻倍，并且必须同步修改 fail-closed 的配置/传输校验及回归，需用户另行授权。本轮未调整。

真实 Calculator 尚不能自动开始：需单独付费授权，并安全部署新代码、重新检查历史非终态 Run 与 QA 计数。当前运行 JVM 不会因 Maven 编译自动加载本轮修复，重启会重置进程限额，应明确记录。

## 6. 官方参考

- Spring AI 2.0.1 OpenAiChatModel：
  https://github.com/spring-projects/spring-ai/blob/v2.0.1/models/spring-ai-openai/src/main/java/org/springframework/ai/openai/OpenAiChatModel.java
- Spring AI UsageCalculator（累计时可能丢失 nativeUsage）：
  https://github.com/spring-projects/spring-ai/blob/v2.0.1/spring-ai-model/src/main/java/org/springframework/ai/support/UsageCalculator.java
- OkHttp BridgeInterceptor（在 network chain 返回后透明解 gzip）：
  https://github.com/square/okhttp/blob/master/okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/http/BridgeInterceptor.kt
- DeepSeek Chat Completions finish_reason / usage：
  https://api-docs.deepseek.com/api/create-chat-completion/

## 7. 未验证项

- Run #162 的历史 finish_reason、Token usage、gzip Header、实际扣费无法追补。
- 本轮修复未发送真实供应商请求，也未在业务 JVM 上部署，不宣称真实元数据观测已验证。
- stop 不能证明语义完整；本轮未增加通用答案质量/Java 编译评估器。
- 无 SDK 原始字段来源或多轮 usage 不完整时有意保守显示 unavailable；64 KiB 元数据预览也可能不含字段。
- 现有数据库没有结构化模型计费字段；诊断沿用 Step summary 与脱敏日志，不是账单系统。

## 8. 本轮文件范围与 Git

实现 6 个文件：
- backend/src/main/java/com/agentflow/backend/ai/model/AgentAiResponseMetadata.java（新增）
- backend/src/main/java/com/agentflow/backend/ai/model/AgentAiExecutionResult.java
- backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java
- backend/src/main/java/com/agentflow/backend/ai/qa/QaModelHttpBoundary.java
- backend/src/main/java/com/agentflow/backend/ai/qa/QaModelBudget.java
- backend/src/main/java/com/agentflow/backend/run/service/AgentRunService.java

回归 3 个文件：
- backend/src/test/java/com/agentflow/backend/ai/qa/BoundedQaTests.java
- backend/src/test/java/com/agentflow/backend/ai/service/AgentAiMetadataTests.java（新增）
- backend/src/test/java/com/agentflow/backend/run/service/AgentRunResponseMetadataTests.java（新增）

以及本文档。原 11 个 pending 路径全部保留，7 个完全未变，另外 4 个仅叠加本轮修复（AgentAiService、QaModelBudget、QaModelHttpBoundary、BoundedQaTests）。另有 2 个此前 clean 的 tracked 文件修改、4 个新增文件，合计 17 个 pending（7 tracked 修改、10 untracked），暂存区为空。没有 frontend、pom.xml 或真实 .env 修改，没有暂存/提交/推送。
