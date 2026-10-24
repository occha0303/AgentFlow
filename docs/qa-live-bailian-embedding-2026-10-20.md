# Real RAG Phase 1 — First Live Bailian Embedding Probe

## Result: PASS

On 2026-10-20 at 01:24:17.579 Asia/Shanghai, one explicitly authorized live Embedding request was executed. No second request or retry was made.

This proves the live provider/SDK/response-mapping/vector-shape path only. TXT upload, real PGvector persistence, retrieval quality and knowledge-tool AgentRun E2E remain unverified.

## Scope and runtime isolation

- Baseline: main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed, with 19 existing uncommitted files.
- A standalone AI-only context loaded the existing EmbeddingCompatibilityConfiguration, CompatibleOpenAiEmbeddingModel and bounded-rag-qa boundary; no component scanning or full Spring Boot application startup.
- ChatModel beans: 0; DataSource beans: 0; Consumer beans: 0.
- A zero-request dry run passed before the live attempt.
- Existing probe scope permits one Embedding invocation; an additional one-shot interceptor validates the exact URL/model/dimensions/encoding/input and rejects another invocation.
- A persistent, project-external atomic marker prevents repeating the live command. The process exited successfully after the single attempt; no restart/retry was performed.
- SDK max-retries=0; dedicated transport connection retries and redirects disabled; request deadline 30 seconds.
- Local credentials were loaded without displaying values, fragments, Authorization, Cookie or sensitive bodies. No vector array was logged or saved.

## Request and observed response

| Item | Actual observation |
| --- | --- |
| Provider | Alibaba Cloud Bailian, Beijing workspace HTTPS endpoint |
| Request model / response model | text-embedding-v4 / text-embedding-v4 |
| Method and path | POST /compatible-mode/v1/embeddings |
| Wire dimensions | 1536 |
| Wire encoding_format | float |
| Input count | 1 |
| HTTP status | 200 |
| Returned vectors | 1 |
| Returned vector length | 1536 |
| All vector elements finite | true |
| Provider-reported prompt_tokens | 24 |
| Provider-reported total_tokens | 24 |
| HTTP boundary elapsed time | 2074.9414 ms |
| Model call including SDK parsing | 3488.5986 ms |

Input: `AgentFlow QA 文档 CIP-482 的日志保留期限是 17 天。`

HTTP-boundary timing measures the exchange until the response object returns; model-call timing additionally includes SDK body parsing and validation. These are one-off measurements, not average latency, throughput or an improvement percentage.

This gateway returned both prompt_tokens and total_tokens, and the adapter preserved both. The total-only response branch retains its prior Fake HTTP regression evidence; it was not the response shape observed in this live request.

## Request counts and non-actions

| Counter | Final value |
| --- | ---: |
| One-shot SDK interceptor invocations | 1 |
| Embedding application attempts | 1 |
| Embedding HTTP boundary attempted sends | 1 |
| Chat application attempts / HTTP sends | 0 / 0 |
| Probe scopes | 1 |
| Business Run scopes / upload scopes | 0 / 0 |
| Business database writes | 0 |
| Retry performed | false |

The HTTP 200 plus a successfully parsed live response confirms authentication and provider execution for this request. No Task, Run, Step or Approval was created; no file uploaded; no MySQL/PGvector access, MQ Consumer startup, Search or Browser call occurred. Historical record counts were not re-queried, because this probe deliberately had no database path.

## Cost evidence

- Actual provider usage available: 24 input/total Tokens.
- Actual charged amount/balance change: NOT VERIFIED; no billing or balance API was queried.
- At the published Beijing synchronous price of RMB 0.5 per million input Tokens, the arithmetic estimate is RMB 0.000012. This is not a confirmed invoice amount; free quota or account billing rules may affect the charge. See [official model pricing](https://help.aliyun.com/zh/model-studio/model-pricing).
- RMB 0.10 was a target budget, not a supplier-side hard currency cap. Process-local counters are not billing counters and reset with a new process; the retained one-shot marker additionally prevents accidental replay of this particular probe.

## Preservation and verification boundaries

- Content digests of all original 19 pending files matched before/after the live attempt.
- The local .env digest also matched; it was not edited.
- This report is the only new project file in this round. No business code, configuration, dependency, schema or index was changed; no git add/commit/push.
- The previous 325 safe backend tests are historical evidence, not rerun for this live probe. No unisolated full-context integration test ran.
- No new compatibility issue was observed in this response. This does not validate other gateways, provider failure paths under real billing, or sustained/concurrent load.

## Next stage: preparation only

The Embedding provider compatibility blocker is cleared for this configuration. A separately authorized RAG stage can next validate one QA TXT upload, PGvector storage and semantic retrieval. Before starting the complete application, recheck Docker/infrastructure, old non-terminal Runs and historical vector model provenance; do not mix vectors from different models merely because their dimensions match.

Use a controlled file and scoped source metadata; verify transactional failure/rollback in an isolated test environment. Vector persistence alone does not certify RAG answers or citations. No upload, retrieval or additional paid request is authorized or performed by this report.
