# RAG Embedding Compatibility Fix & Bounded QA Preparation

## 1. Scope and verification level

- Baseline: main / 27d45c91683c5ca81f5d134068c1dd104bdaaeed; worktree was clean before this task.
- Java 21, Spring Boot 4.1.1, Spring AI 2.0.1, OpenAI Java SDK 4.49.0; no dependency/version changes.
- This task used local Fake HTTP providers, Mock models/JDBC/transactions and partial Spring contexts only.
- No paid API request, real document upload, business database mutation, Docker repair, .env modification, commit or push.
- Real Bailian authentication, PGvector persistence/rollback and RAG answer quality remain NOT VERIFIED.
- DeepSeek Calculator PASS from the previous milestone is historical evidence, not a newly executed live test.

## 2. Compatibility fixes

- `EMBEDDING_DIMENSIONS` now binds both `rag.vector.dimensions` and the Spring AI 2.0.1 flat property `spring.ai.openai.embedding.dimensions`.
- `spring.ai.openai.embedding.encoding-format=float` is explicit. Fake HTTP verifies the actual outgoing body, credentials isolation and `/compatible-mode/v1/embeddings` route, not merely property strings.
- The missing `prompt_tokens` exception occurs in Spring AI's private response mapper when it calls the SDK required-field getter. SDK JSON parsing itself retains the optional field.
- A model-specific `CompatibleOpenAiEmbeddingModel` reuses Spring AI options, OpenAiSetup, the installed SDK and HTTP customizers. Only its Embedding response mapping is localized; no SDK parser patch, separate HTTP client implementation or Chat mapper replacement.
- `ReportedEmbeddingUsage` exposes provider-reported prompt/total counts only. Missing values are null/unavailable; reported zero remains zero. It does not derive prompt tokens from totals or invent output tokens. Malformed usage is rejected.
- Both plain and gzip responses are exercised through the actual installed SDK. Logs contain only fixed model ID, dimensions, vector count and reported Token fields, never source text or credentials.
- Other model IDs keep Spring AI's original auto-configured EmbeddingModel. Normal Chat/Calculator metadata handling is unchanged.

## 3. Vector, batching and transaction boundaries

- Preserve the original ordinary CL100K token batching budget, then split every batch into at most 10 rows.
- PgVectorStore uses a validating EmbeddingModel decorator. Response counts, unique input indexes, finite components and configured dimensions must match before JDBC writes. Out-of-order valid indexes are sorted.
- The v4 response mapper also validates results, including direct one-request probes. Oversized direct calls must use the batching strategy, not silently bypass the limit.
- The normal configured dimension remains adjustable; bounded-rag-qa specifically requires 1536. Existing table/column validation remains in place; no schema or HNSW change.
- The installed PgVectorStore computes embeddings before JDBC inserts. Mock JDBC tests verify zero inserts for dimension/count/index/value errors and middle Embedding batch failure.
- KnowledgeIngestionService retains the original PostgreSQL TransactionTemplate and source metadata. Tests verify rollback/no commit after a failed upload. Real PostgreSQL driver/transaction behavior still requires an isolated integration environment.
- A database rollback cannot refund prior upstream Embedding calls.

## 4. Independent bounded-rag-qa profile

The profile must be explicitly enabled. It is mutually exclusive with bounded-qa and does not enable itself or authorize spending.

Required local settings (placeholders only; do not send keys in chat):

```dotenv
EMBEDDING_BASE_URL=https://<Beijing-workspace-API-Host>/compatible-mode/v1
EMBEDDING_API_KEY=<fill-only-in-local-ignored-env>
EMBEDDING_MODEL=text-embedding-v4
EMBEDDING_DIMENSIONS=1536
```

- Existing DeepSeek AI_BASE_URL / AI_API_KEY / AI_MODEL remain unchanged. The RAG QA startup gate requires explicit independent Embedding settings and never falls back to Chat credentials/URL.
- The QA configuration permits HTTPS DeepSeek Chat and Beijing Bailian workspace/DashScope Embedding endpoints. This intentionally narrow QA allowlist does not change normal product provider support.
- Startup checks verify configuration shape and limits only, not real API authentication or account/model permission.
- Only KnowledgeSearchTool is registered, with the normal automatic tool selection mechanism. Calculator, Search, URL Reader, Browser and write tools are not exposed in this mode.
- At most 2 distinct QA-prefixed Runs, 2 Chat application/HTTP attempts per Run, 4 Chat application/HTTP attempts per process, and 1 knowledge tool invocation per Run.
- Embedding has an independent process limit of 4 application/HTTP attempts: at most 1 probe, 1 upload and 1 query per Run. One input per QA Embedding request.
- One upload per session, at most 2048 bytes and exactly one Chunk. Normal-mode upload limits remain unchanged.
- Chat output cap 256 Tokens; dedicated transport timeout at most 60 seconds for Chat and 30 seconds for Embedding; connection timeout 10 seconds. SDK retries, transport connection retries and redirects are disabled.
- Exact endpoints, provider credential routing, model, dimensions, encoding, body size and tool whitelist are checked before a send. Unscoped calls fail closed.
- Counters are synchronized and shared across concurrent/new Runs and uploads. A rejected budget/request or failed scope stops later requests in the session. Already in-flight requests cannot be undone.
- Application invocations and network-interceptor attempted sends are counted separately. A network attempt does not prove supplier receipt/billing; DNS/connect failures may consume an application attempt without an HTTP send.
- Limits reset after process restart and are not a cross-process budget or supplier-side RMB hard cap.
- RAG QA Chat result metadata retains its existing last_response provenance; it must not be described as a sum across all tool-loop exchanges. Embedding usage is reported separately.

## 5. Free regression evidence

Full explicit safe whitelist: **38 test classes, 325 tests, failures 0, errors 0, skipped 0**. This is the previous 246-test baseline plus 79 added cases. Intermediate targeted runs overlap and must not be added to this total.

New/extended coverage:

| Test class | Current cases | Main evidence |
| --- | ---: | --- |
| EmbeddingCompatibilityHttpTests | 19 | Actual path/body/credential isolation; gzip; total-only/full/zero/missing/invalid usage; malformed payload; wrong dimensions; original OpenAI model retained |
| ValidatedEmbeddingStoreTests | 10 | Real PgVectorStore algorithms with Mock JDBC; 10/10/3 batching; invalid vectors/counts/indexes; middle batch failure; upload rollback |
| BoundedRagQaConfigurationTests | 15 | Explicit profile/configuration; missing credentials/unsafe settings rejected; normal/Calculator profiles unaffected |
| BoundedRagQaTests | 30 | Fake two-Chat/one-Embedding knowledge-tool loop; one-request no-store probe; shared caps; rejected tools/endpoints/parameters; provider errors without retries; concurrent reservations |
| RagQaIngestionTests | 4 | File/Chunk limits before vector work; one upload; source metadata; commit/rollback and session stop |
| PgVectorConfigurationTests | 4 | Existing 3 cases plus the small-row 10/10/3 count limit |

The original 25 BoundedQaTests also passed in the safe whitelist. Maven `package -DskipTests` succeeded; package itself skipped tests and is not extra test evidence.

Safe whitelist execution in backend (explicit positive class list, excluding the full-context integration class):

```powershell
$safeTests = @(Get-ChildItem src/test/java -Recurse -Filter '*Tests.java' |
    Where-Object { $_.BaseName -ne 'AgentflowBackendApplicationTests' })
if (@($safeTests | Where-Object {
    (Get-Content -LiteralPath $_.FullName -Raw) -match '@SpringBootTest'
}).Count -gt 0) { throw 'Unexpected full-context test; refusing execution' }
$testList = ($safeTests | ForEach-Object { $_.BaseName }) -join ','
.\mvnw.cmd -o "-Dtest=$testList" test
.\mvnw.cmd -o package -DskipTests
```

No full-context integration gate was bypassed. Historical unrelated Surefire reports are not included in the current whitelist totals. Frontend was not changed or retested.

## 6. First live Embedding probe: plan only

Current status: code/free regression ready; live execution BLOCKED pending explicit local Bailian configuration and separate user authorization. No non-empty EMBEDDING_BASE_URL / EMBEDDING_API_KEY / EMBEDDING_MODEL / EMBEDDING_DIMENSIONS were found in the local .env during this task; no credential values were printed.

1. Apply for a Bailian Key in the selected Beijing workspace and obtain its matching API Host/model permission; configure locally, preserving existing database and DeepSeek settings.
2. Obtain separate authorization for exactly one real text-embedding-v4 request, dimensions 1536.
3. Use a minimal AI-only context with the QA boundary; do not start database/vector-store/Web/MQ/Recovery beans or create Task/Run records for this standalone probe. Do not expose an unauthenticated probe HTTP endpoint.
4. Enter `RagQaBudget.beginProbe()` once, embed `AgentFlow QA 文档 CIP-482 的日志保留期限是 17 天。`, inspect model/HTTP outcome/vector length/usage, then close the context. Never log credentials or the vector array.
5. No Chat call is permitted inside a probe scope. Search/Browser are not registered. Failed authentication, malformed responses, wrong dimensions or timeouts stop the session; no Retry or second POST.
6. Record actual request attempts, HTTP status, duration, vector count/length and provider Token usage or unavailable. An application request cap is not a RMB hard limit. No monetary charge can be claimed before supplier billing evidence.
7. A successful probe proves provider/SDK/shape compatibility only, not PGvector persistence or answer grounding. Upload, knowledge-tool Run, negative-answer test and live SSE need later separate authorization.

Docker was not repaired, started or required by the free tests. Current business DB/table/row counts and historical vector model provenance were not reverified. Before a full RAG application test, restore/check infrastructure read-only, verify no historical active Runs, and ensure old vectors are not mixed with another model merely because their dimensions match. Real failure/rollback integration tests must use isolated resources, not deliberately corrupt business data.

## 7. Changed file inventory and dependencies

Existing files modified (5):

- backend/src/main/resources/application.properties
- backend/src/main/java/com/agentflow/backend/knowledge/config/PgVectorConfiguration.java
- backend/src/main/java/com/agentflow/backend/knowledge/service/KnowledgeIngestionService.java
- backend/src/main/java/com/agentflow/backend/ai/service/AgentAiService.java
- backend/src/test/java/com/agentflow/backend/knowledge/config/PgVectorConfigurationTests.java

New files (14, including this report):

- backend/src/main/java/com/agentflow/backend/knowledge/config/EmbeddingCompatibilityConfiguration.java
- backend/src/main/java/com/agentflow/backend/knowledge/embedding/CompatibleOpenAiEmbeddingModel.java
- backend/src/main/java/com/agentflow/backend/knowledge/embedding/ReportedEmbeddingUsage.java
- backend/src/main/java/com/agentflow/backend/knowledge/embedding/ValidatedEmbeddingModel.java
- backend/src/main/java/com/agentflow/backend/ai/qa/BoundedRagQaConfiguration.java
- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaBudget.java
- backend/src/main/java/com/agentflow/backend/ai/qa/RagQaHttpBoundary.java
- backend/src/main/resources/application-bounded-rag-qa.properties
- backend/src/test/java/com/agentflow/backend/knowledge/embedding/EmbeddingCompatibilityHttpTests.java
- backend/src/test/java/com/agentflow/backend/knowledge/config/ValidatedEmbeddingStoreTests.java
- backend/src/test/java/com/agentflow/backend/ai/qa/BoundedRagQaConfigurationTests.java
- backend/src/test/java/com/agentflow/backend/ai/qa/BoundedRagQaTests.java
- backend/src/test/java/com/agentflow/backend/knowledge/service/RagQaIngestionTests.java
- docs/qa-rag-embedding-compatibility-2026-10-19.md

Compatibility configuration depends on the local response mapper and reported usage; PgVectorConfiguration depends on vector validation; QA configuration, counters, transport, profile and the two small service entry-point integrations form one coherent unit. Tests must accompany implementations. No frontend, pom.xml, database schema/index or original Calculator QA classes were modified.
