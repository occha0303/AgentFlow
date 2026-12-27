# AgentFlow V1：2～3 分钟 Demo 脚本

本脚本默认展示**历史真实结果**，不在演示时重新调用模型。证据分别来自2026-10-19 Calculator 与2026-10-23 / 24 RAG实测。本轮没有录制视频或执行新的 Run。

## 展示准备

1. 打开 README 架构图、本页和两张截图；可完全离线讲解。
2. 若需要真实工作台回放，先按[运行指南](local-run-guide.md)完成基础设施、历史任务与单 Consumer 安全检查，并确认只读演示保护。不要为了展示启动未检查的旧队列。
3. 使用含原始 QA 数据的本机库；新克隆没有 Run163/164，不要手工注入结果或导入伪造记录。
4. 隐藏终端、配置文件、浏览器个人账号和未经审查的 Network headers。不要展示 .env、Authorization 或 Cookie。
5. 页面无历史选择器。此前免费补验在独立浏览器只保存选择：
   localStorage 键 agentflow.activeRun，值 {"taskId":123,"runId":164}。
   这是现有页面恢复机制，随后答案和 Step 必须由真实 GET 加载，不可注入答案、Run 或 Step。
6. 不点击 Create Task、Start Run、Retry、Approve、Reject 或 Upload File。仅切换查看、GET 与刷新；若无法保证零模型请求，使用仓库截图讲解即可。

真实历史 Task / Run 关系：Calculator Task122 / Run163；RAG Task123 / Run164。

## 时间脚本

| 时间 | 页面 / 操作 | 中文讲解 |
| --- | --- | --- |
| 0:00～0:20 | README 架构图 | “这是一个把模型任务做成可追踪异步执行的平台。这里展示的是已验收历史运行，不会现场重新扣费。Task 是定义，Run 是一次执行，Step 记录过程；MySQL 保存真实状态。” |
| 0:20～0:45 | 工作台整体与 Run164 的三步轨迹；无安全运行环境则展示 RAG 截图 | “用户从 Vue 启动任务，接口先返回202和runId，再由RocketMQ Consumer执行。Redis租约控制执行权，页面用SSE接收状态，断流后回退GET。这里的三步是固定应用骨架，不是模型自动规划。” |
| 0:45～1:15 | Run163 EXECUTE 与 Result | “这次题目是12345乘67，没有强制指定工具。DeepSeek自主选择multiply，Java收到12345和67，实际返回827115，再交给模型生成答案。执行轨迹保留参数、返回值和两次模型请求的1563 Token，不是仅凭答案正确认定用了工具。” |
| 1:15～1:55 | Run164 EXECUTE 与 Result，放大文件来源 | “这次问题询问CIP-482日志保留期限，提示词没有答案。模型选择知识检索，经百炼生成1536维查询向量，PGvector返回原文17天，最终引用AgentFlow-QA-CIP-482.txt。真实首轮返回两个工具调用，本地只执行一次，另一个明确回复预算跳过，保留所有调用ID。” |
| 1:55～2:20 | Run164 刷新前后历史截图，或安全环境中的真实刷新 | “最终回答、三个Step和来源已保存在数据库。次日只读补验刷新后恢复同一Run，模型请求为零。终态页面主要通过GET恢复；另行验证过历史SSE snapshot，活动事件来自前一晚真实运行。” |
| 2:20～2:45 | QA报告与已知限制 | “完整RAG应用累计PASS；这证明链路、来源和恢复可工作。向量库只有一个Chunk，还不能证明多文档排序质量。项目无认证、没有exactly-once，QA额度为进程级，仍有明确边界。免费回归归档为后端384项、前端55项。” |

演示不必逐个朗读 Token 或毫秒；把重点放在“真实工具执行证据”“失败/预算边界”“结果持久化与恢复”。

## 截图与来源

### Calculator：真实工具轨迹和结果

![Calculator Run163 历史结果](images/calculator-run-163.png)

原始文件为上一轮独立 QA 浏览器的 after-refresh-result.png，位于本机外部证据目录 agentflow-live-calculator-phase-b-20261019-014400。本次只复制图像，未重绘、改字或合成。页面包含实际 Java 工具参数、结果、usage 和最终答案。

对应[历史报告](qa-live-deepseek-2026-10-19.md)。原始 screenshot 不是完整运行录像；图中 Live updates: Closed 是终态表现，不能据此伪称正在流式执行。

### RAG：真实历史刷新恢复页面

![RAG Run164 刷新后页面](images/rag-run-164.png)

原始仓库证据：[2026-10-24-run164-after-refresh.png](qa-evidence/2026-10-24-run164-after-refresh.png)。本次逐字节复制，保留完整页面，无模拟数据。图片较长，GitHub 中可点击查看或在演示时滚动。

对照[真实执行报告](qa-full-vue-rag-live-2026-10-23.md)、[免费刷新补验](qa-run164-refresh-recovery-2026-10-24.md)和[刷新前截图](qa-evidence/2026-10-24-run164-before-refresh.png)。

## 可复核的关键数字

| 项目 | Calculator Run163 | RAG Run164 |
| --- | --- | --- |
| /run | 202 / 214.4ms | 202 / 492.1ms |
| Chat HTTP | 2次200 | 2次200 |
| 实际工具 | 1次multiply | 1次searchKnowledge；另1次跳过 |
| Embedding | 无 | 1次200，1536维，prompt/total17 |
| Chat Token | input1498 / output65 / total1563 | input1109 / output204 / total1313 |
| finish_reason | tool_calls → stop | tool_calls → stop |
| 单次整体观测 | 5276ms | 8667ms |
| 结果与来源 | 827115；Java计算 | 17天；AgentFlow-QA-CIP-482.txt |

这些时间是各自单次客户端观测，不是平均性能。费用账单未获得，不展示推算的真实扣费。不要把 Chat 与 Embedding Token 混作一个供应商账单。

## 录像状态与后续录制方式

本轮**没有生成真实视频**。现有材料是截图、JSONL 与报告，没有完整连续录像；不能把截图拼接视频冒充真实运行录屏。

若后续需要视频，可以在已检查的只读环境录制历史结果讲解，画面明确标注“历史 Run 回放”。需另行确认可用录屏工具、窗口范围和存储位置；若要录制新的实时模型执行，则必须另行获得付费请求与数据写入授权，不能沿用本轮文档授权。
