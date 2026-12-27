# AgentFlow V1 交付清单

最终文档复核日期：2026-12-27，Asia/Shanghai。

**AgentFlow V1 — RELEASE COMPLETE（本地单用户开发/求职展示版本）**

本状态覆盖既定核心功能、真实 Calculator / 完整 RAG 应用验收、展示材料和已知公开凭据的失效处理，不代表生产环境部署就绪，也不代表所有安全风险清零。归档以包含本文的文档提交为准；GitHub 同步以该提交的远端 HEAD 核验为准。

## 1. Git 基线与归档范围

本轮开始时分支 main，HEAD 为 cda4e5cb63738b27589214bd300c9af743140abb。实际 fetch / ls-remote 核对本地与远端一致，ahead0 / behind0。三个 RAG 提交已在远端历史中：

- 0d344f45921ab4c7f33031f25559fcae7d366014：Embedding 兼容与向量校验。
- 9a4cc40cfc78c0d2b2c49fb1c88c9e9d2049d69b：RAG QA 预算与模型元数据。
- cda4e5cb63738b27589214bd300c9af743140abb：完整 RAG 应用 E2E 归档。

本轮仅授权以下七个文档及图片，创建一个正常文档提交并在快进检查通过后推送；不修改业务代码、数据库、真实 .env 或备份。

| 文件 | 用途 |
| --- | --- |
| [README.md](../README.md) | 中文入口、架构、执行链路、验证等级与限制 |
| [local-run-guide.md](local-run-guide.md) | 环境、配置、启动、免费测试与排错 |
| [demo-script.md](demo-script.md) | 2～3分钟历史真实结果展示脚本 |
| [interview-guide.md](interview-guide.md) | 六个工程问题、代码位置、证据及局限 |
| 本文 | V1 状态、凭据风险关闭与剩余待办 |
| [images/calculator-run-163.png](images/calculator-run-163.png) | 真实 Calculator 历史结果截图副本 |
| [images/rag-run-164.png](images/rag-run-164.png) | 真实 RAG 历史刷新恢复截图副本 |

提交名：`docs: finalize AgentFlow v1 release and portfolio materials`。不创建额外功能提交、发布标签或独立 GitHub Release 页面。

## 2. 核心功能与真实验证

| 项目 | 结果 / 证据 | 验证边界 |
| --- | --- | --- |
| Agent Runtime | Task / Run / Step / Approval、MQ、Lease、Retry、Recovery、补投、Trace 已实现；安全测试及历史基础设施 QA | 不承诺 exactly-once、高并发 SLA 或任意故障恢复均通过 |
| Calculator Run163 | 2026-10-19，真实 DeepSeek 自主选择 multiply，Java返回827115，两次Chat，Vue/SSE/刷新通过，PASS | 单个真实工具场景 |
| RAG Run164 | 10月23日真实完整应用执行，加24日同一Run只读刷新补验，累计PASS | 单文档有答案场景，不证明排序质量或一般准确率 |
| 多 tool_calls | 实际执行1、跳过1，完整ID响应被真实供应商接受，VERIFIED | 本地预算生效，不把 parallel_tool_calls=false 当硬限制 |
| 普通 Chat Run162 | 运行完成但示例不完整，历史元数据无法追溯，PARTIAL | 不补造 finish_reason 或 usage |
| 后端384项 / 前端55项 | 之前免费回归及Maven/Vite构建成功，10月24日归档审查沿用 | 本轮文档任务没有重新运行，不代表覆盖率 |
| Browser Write / Search / 多文档 / 高并发 | 完整真实E2E未验证 | 不宣称生产可用或多租户隔离 |

原始证据：[Calculator](qa-live-deepseek-2026-10-19.md)、[真实完整RAG](qa-full-vue-rag-live-2026-10-23.md)、[刷新补验](qa-run164-refresh-recovery-2026-10-24.md)。固定PLAN/EXECUTE/FINALIZE不是模型自主规划；单次耗时不能作为平均性能或吞吐量。

QA模式可从HTTP观测聚合多轮usage；普通模式依赖框架原始元数据，来源丢失时仍显示unavailable，不估算补齐。

## 3. 数据库凭据有效性 P0：CLOSED

**CLOSED — 四个数据库身份均完成密码轮换，公开旧密码在各自实际密码认证路径中被拒绝。**

依据2026-10-30 Phase 2B脱敏报告 `phase2b-completed.json`。完整报告、加密凭据和备份仅保留于持有人的仓库外受保护位置，不将其复制进公共仓库。本节记录非敏感结论供发布审阅。

| 身份 | 实际验证路径 | 新密码 | 公开旧密码 |
| --- | --- | --- | --- |
| PostgreSQL agentflow_rag | 主机TCP，SCRAM-SHA-256 | 成功 | 明确认证失败 |
| MySQL root@% | TCP，匹配root@% | 成功 | 明确认证失败 |
| MySQL root@localhost | Unix socket，caching_sha2_password密码认证 | 成功 | 明确认证失败 |
| MySQL agentflow@% | TCP，匹配agentflow@% | 成功 | 明确认证失败 |

四账号权限及认证方式未改变，MySQL未保留次级密码。仅同步本机.env中三个数据库凭据字段，其他字节、编码、换行和原ACL保留，Chat/Embedding配置不变。两库仅使用原镜像和原命名卷重建以刷新环境，均healthy；Social Browser的容器ID、启动时间及挂载未变化。

轮换前后Task13/Run8/Step19/Approval0/vector1；Run163/164均COMPLETED；40条业务记录与完整向量、正文、metadata摘要一致，列仍为vector(1536)。独立JDBC只读验收通过；**改密后的Spring Boot HTTP健康接口与历史GET尚未执行**。

Phase 2B还通过12项审计插件分类、6项配置字节保护免费回归；日志保护检查通过，容器日志及tracked文件未匹配新凭据。这里不把扫描结果扩大为“所有未知秘密绝不存在”。

### 原历史与剩余风险

以下历史提交保留在GitHub，含有现已失效的旧数据库密码文本；本轮不重写历史：

| 历史提交 | 文件 | 类型 |
| --- | --- | --- |
| 18150515554675f1150bba446f3aefea6268e55c | backend/src/main/resources/application.properties；docker-compose.yml | PostgreSQL凭据 |
| 795cc1af3e8f97c7cba34986b96a5385e83e04a3 | backend/src/main/resources/application.properties | MySQL应用凭据 |
| d002b5f4863b55723450c07607f504a39cd9304e | docker-compose.yml | MySQL应用及管理凭据 |

不得复制或重新使用这些历史文本。忽略.env不能撤销历史泄露；本次风险关闭依据是真实改密及新旧认证验证。

以下事项**没有关闭**：

- PostgreSQL agentflow_rag仍为SUPERUSER，容器内部socket/loopback仍有trust规则。上述旧密码拒绝结论限定到实际密码认证路径，不能当作trust入口已加固。
- MySQL root@%仍有管理权限，应用账号仍有较宽的库内权限。
- GitHub旧历史未清理；已失效密码可能仍存在于其他克隆。
- DPAPI加密备份已完成独立进程解密、哈希及归档格式检查，**跨机恢复未验证，独立数据库恢复演练未完成**。
- 改密后完整Spring Boot HTTP健康及历史GET为NOT VERIFIED；不能用JDBC通过代替该验收。

## 4. 文档与展示质量

README、启动命令和架构按实际源码核对；演示脚本明确标注历史Run回放，截图为原始实测副本，未重绘或合成。没有连续录像，不将截图包装为实时录制。

Calculator展示图SHA256：7225E8F6B9DB877C0C11359323EB6BD61FE535924CE7DE84C2EDEE30B4E742EB。

RAG展示图SHA256：2E25D677F012054DFF841742FE9B2DD996823102F80FC64A969EBD5D4AC07FF4。

本轮执行相对链接、图片路径、PowerShell代码块语法、Markdown格式及git diff --check检查。暂存后再次检查恰好七个文件及空白错误，并在受保护本机进程内扫描新旧凭据，只输出匹配状态。真实.env、备份和仓库外QA工具不进入提交。

本轮不重跑真实E2E、不调用供应商、不启动应用或修改数据库。过去测试和Phase 2B的结果保留各自日期，不写成本轮重新通过。

## 5. P1/P2 与 NOT VERIFIED

- 优先安排改密后的零模型调用HTTP只读烟测，以及独立恢复演练、DPAPI恢复能力评估和账号最小权限方案；均需独立操作授权。
- 补足隔离集成测试环境、供应商错误/超时、多文档与无答案RAG质量评估。
- Browser完整写操作E2E与其他工具实测仍待验证；继续遵守审批和外部副作用边界。
- 部署需求明确后再评估Outbox、fencing、SSE跨实例与认证/租户隔离；当前未具备这些保证。
- 前端大chunk、App.vue拆分、favicon和展示细节可后续优化。
- 不在V1归档阶段扩展MCP、多Agent或微服务。

既定V1验收与展示材料完成，公开凭据仍有效的P0已关闭。以上未验证项和加固风险作为后续工作保留，不能把RELEASE COMPLETE解释为生产部署就绪。
