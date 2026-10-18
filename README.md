# AgentFlow

Full-stack AI task-execution platform built with Spring Boot, Vue 3 and distributed task execution.

## Project structure

- `frontend/` — Vue 3 + TypeScript application
- `backend/` — Spring Boot application
- `docs/` — project documentation

## Current status

AgentTask, asynchronous AgentRun, RocketMQ, Execution Trace and Spring AI LLM execution are implemented incrementally.

## Local AI configuration

Spring Boot (from `backend/` or the project root) and Docker Compose read the ignored root `.env`.
On a new checkout, copy `.env.example` to `.env` and fill in the database passwords and provider keys.
Do not overwrite an existing `.env`. Existing database volumes retain their original credentials;
changing the file does not rotate database passwords. Keep values as unquoted `KEY=value` lines,
without shell `export` statements or backslash escapes. Process environment variables take precedence.
Never commit `.env`. You can also configure the backend in PowerShell:

```powershell
$env:AI_BASE_URL = "https://api.openai.com/v1"
$env:AI_API_KEY = "your-api-key"
$env:AI_MODEL = "your-model"
$env:SEARCH_API_KEY = "your-tavily-api-key"
# Optional. Defaults to https://api.tavily.com
$env:SEARCH_API_BASE_URL = "https://api.tavily.com"
$env:EMBEDDING_BASE_URL = "https://api.openai.com/v1"
$env:EMBEDDING_API_KEY = "your-embedding-api-key"
$env:EMBEDDING_MODEL = "text-embedding-3-small"
$env:EMBEDDING_DIMENSIONS = "1536"
```

The WebSearchTool uses Tavily's public Search REST API. UrlReaderTool reads only public `http` and `https`
pages; it blocks local and private-network addresses, validates every redirect target, and limits returned text.
URL reads wait for a size-bounded response body, not an unbounded input stream. Each HTTP exchange,
including its body, has a 15-second deadline and a 2,000,000-byte cap; redirects share a 45-second
network budget. Timeout or worker interruption cancels the exchange. DNS resolution is still subject
to the operating system resolver, and URL validation is not a substitute for network egress isolation.

Task creation accepts only a non-blank string title of at most 255 Unicode code points after trimming.
Invalid input returns HTTP 400 before accessing MySQL; existing tasks and schema are unchanged.

Missing chat credentials cause `/run` and `/retry` to return HTTP 503 before a new Run is inserted
or a message is sent. Missing embedding credentials cause uploads to return HTTP 503 before indexing.
The UI displays the configuration error. This checks configuration presence, not provider authentication
or model availability: a real provider request is still required to verify those.
Provider 401/403/404/429 and connection failures are reported without storing the provider response body.
`AI_TIMEOUT` defaults to 60 seconds and `EMBEDDING_TIMEOUT` to 30 seconds; SDK retries are disabled.

### Bounded local model QA (explicit opt-in)

The `bounded-qa` Spring profile is a single-process safety harness, not permission to spend API credit.
After checking Docker health and confirming no historical non-terminal Runs or pending approvals can
resume external actions, start the backend with `./mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=bounded-qa`.
Do not start this profile against an unchecked business queue. Do not create a Run until explicitly authorized.

- At most two distinct Run IDs per backend process, two upstream HTTP send attempts per Run, four total.
  New Run IDs do not reset the counters. Restarting the backend **does** reset this in-memory session;
  do not restart between the two authorized scenarios or run multiple QA backend instances.
- Only CalculatorTool is registered. Search, RAG, time, URL/browser and write tools are not available.
  The HTTP boundary also rejects embedding, streaming, unscoped calls, forced tool selection and
  requests advertising other tools, including calls from other Spring AI OpenAI clients.
- `max_tokens` is at most 256, one completion, each request has a 60-second deadline and no more than
  one Calculator invocation per Run. Unsafe SDK retry/timeout/token startup overrides fail closed.
  A QA-only direct HTTP/1.1 transport disables connection retries and redirects; non-2xx responses
  are rejected before follow-up handling (including 503 with `Retry-After: 0`). Normal mode is unchanged.
- `QA_MODEL`, `QA_TOOL` and `QA_RUN` logs contain only Run IDs, counters/status, numeric Calculator
  arguments/results, AI-phase elapsed milliseconds and provider-supplied token usage when present.
  AI elapsed time is not total Run duration: measure acceptance-to-terminal externally and compare
  the existing persisted Run timestamps. HTTP send attempts are not proof of billable requests.
  Missing usage remains unknown, not estimated. No raw prompt/body, credentials or headers are logged.

First authorize only scenario A (brief Java dependency injection explanation), inspect actual counters,
usage/result and provider balance, then separately authorize scenario B (`12345 × 67 = 827115`).
Tool use must be evidenced by the actual Calculator trace, not an answer containing the correct number.
A target budget such as CNY 0.10 is an estimate, **not a provider-side monetary hard limit**.
Fake-provider regression tests do not verify a real DeepSeek key, provider compatibility or billing.

Web search explicitly uses a 5-second connect timeout and a 15-second request deadline, including
response body reading. JSON responses are capped at 1 MB, and oversized bodies are closed rather than
drained to EOF. Search redirects are rejected so the Authorization credential is never forwarded to a
redirect target. Invalid JSON or a missing results array is reported as a search error, not a successful
empty search. These bounds use Spring Framework's JDK HTTP transport; no new client dependency is added.

## Local RAG configuration

MySQL remains the business database. PGvector stores only document chunks, metadata, and embeddings for the
knowledge base. Start the local databases with `docker compose up -d`; the default PGvector connection targets
`jdbc:postgresql://localhost:5432/agentflow_rag`. Configure an embedding-capable OpenAI-compatible provider with
the `EMBEDDING_*` variables above. A chat endpoint that does not implement embeddings cannot index documents.

`EMBEDDING_DIMENSIONS` explicitly defaults to 1536; startup never calls the embedding API to infer it.
Startup checks the existing `public.vector_store.embedding` column against that value and fails clearly
on a mismatch. It never drops the table or changes existing vectors. Use the actual output dimension of
your embedding model (1–2000 with the current HNSW vector index). Switching models may require a separate,
planned reindex of existing documents even when their dimensions match.

Knowledge uploads retain a 10 MiB single-file limit; the 11 MiB request limit leaves room for multipart headers.
Extraction stops at 2,000,000 text characters (UTF-16 units). Documents above 800,000 CL100K_BASE tokens,
1,000 chunks, or 800 tokens in any resulting chunk are rejected before embedding or database writes.
Oversized files return HTTP 413 instead of being partially indexed. Split them into smaller documents.
All PGvector batches for one upload are committed together or rolled back; existing documents are preserved.
Chunk boundaries preserve complete Unicode characters and non-blank short tails. Literal model markers
such as `<|endoftext|>` are counted as ordinary text during splitting and embedding batching, not rejected
or stripped. Source metadata is retained on every chunk; existing indexed documents are not rewritten.

The backend and all published Compose ports bind to loopback for local single-user development.
The application does not provide user authentication or authorization; do not expose it publicly.

## Local run reliability

`docker compose up -d redis` starts the local Redis execution-lock service on `127.0.0.1:6379`.
It has no persistence volume: MySQL remains the source of truth for runs, steps and approvals.
The backend defaults to an unauthenticated local Redis; `REDIS_HOST`, `REDIS_PORT`, and
`REDIS_PASSWORD` can point it at a protected instance. `AGENT_RUN_LOCK_TTL_SECONDS` defaults to
900 and `AGENT_RUN_STALE_SECONDS` defaults to 600. A scheduler checks stale `RUNNING` runs
every 60 seconds, but never times out `WAITING_APPROVAL`.

Every MQ delivery has its own lease watch. Renewal or ownership-check failure stops further work,
interrupts a waiting worker, and never keeps refreshing its MySQL heartbeat. Tool callbacks check
the original Redis token before and after calling the existing tool; approved browser actions also
check immediately before the click/fill. Results are checked again before being saved. Redis command
and connect timeouts default to two seconds (`REDIS_TIMEOUT` / `REDIS_CONNECT_TIMEOUT`).
Closing the watch cancels its timer and prevents a late timer from interrupting a reused MQ thread.

After lease loss, an existing `RUNNING` run is left for the stale-run Recovery scheduler to mark
`FAILED`; the old worker does not write a final status using uncertain ownership. Duplicate RUNNING
messages do not replay side effects. `WAITING_APPROVAL` remains exempt from stale recovery.
Once a Run is conditionally changed to `FAILED`, its remaining `PENDING`, `RUNNING` and
`WAITING_APPROVAL` Steps are failed in that same MySQL transaction, with an error summary and
finish time. This includes a crash/failure between claiming an approved resume and completing its
waiting Steps. Already terminal Steps and the stored approval decision are preserved. A still-waiting
Run is not failed by Recovery, and a lost conditional Run update cannot change its Steps.
This is cooperative cancellation, not a database fencing token or exactly-once execution: an operation
already sent to an external site cannot be undone, and there is still a race between an ownership
check and the following operation. Lost-lease runs must be reviewed before manual Retry.

Initial delivery has a separate repair pass: every 60 seconds, it republishes the same `runId`
for old `QUEUED` rows (older than 60 seconds) whose `startedAt` and `finishedAt` are both null.
This covers a process exit after saving a new run or Retry but before sending its MQ message.
It rechecks MySQL before sending, uses rotating ID pages of at most ten rows and a ten-second
elapsed budget (finishing the current send), and stops the pass on the first send failure.
It never creates another Run or marks a queue backlog as `FAILED`; duplicate delivery still
uses the existing Redis lease and conditional state claim. It does not replay `RUNNING`,
terminal runs or approval resumes. Initial Run/Retry requests return HTTP 202 and the saved
`runId` once MySQL persistence succeeds, including when the initial MQ acknowledgement is
missing. Producer checks `SEND_OK`; an exception, a missing result or another send status
does not mark the Run `FAILED` or overwrite a Consumer's outcome. A still-`QUEUED` Run waits
for the same-ID repair pass, and Vue continues tracking it without resubmitting the request.
HTTP 202 means durable acceptance, not successful execution or confirmed Broker delivery.
The request still waits for its initial synchronous send to succeed or time out; ongoing MQ
downtime keeps the Run queued with no completion-time guarantee. Missing chat configuration
still returns 503 before insertion, and persistence/commit errors still fail without sending.
This is at-least-once dispatch repair, not a transactional Outbox or an exactly-once guarantee.

`POST /api/runs/{runId}/retry` accepts only a `FAILED` run, creates a new `QUEUED` run with
`retryOfRunId`, and returns HTTP 202. The old run and its approvals remain unchanged; any
new side-effect proposal requires a new approval. A timeout is not automatically retried
because an external browser action may have succeeded just before the worker stopped.

## Run live updates (SSE v1)

`GET /api/runs/{runId}/events` streams a database-backed `snapshot` followed by
`run-status`, `step-update`, `approval-update`, `result-ready`, and `error` events.
Live notifications are best-effort: send/connection-cleanup failures cannot interrupt Run execution,
MQ delivery or an already committed approval decision. A broken subscriber is removed independently;
other subscribers still receive events, and terminal cleanup attempts every connection. After-commit
notification failures do not become business failures. Snapshot database-read errors still propagate
as API errors rather than being hidden by transport cleanup. MySQL/GET remains the recovery source;
this isolates exceptions but does not make synchronous SSE writes non-blocking or replay missed events.
The Vue page uses `EventSource`; on a transport failure, it falls back
to GET requests every five seconds until the SSE connection recovers. Existing GET
endpoints remain available. Browser action payloads are not sent over SSE; the UI
fetches approval details only when an approval event or snapshot requires them.

An SSE transport error starts fallback queries immediately. Queries run serially, and fallback stops
only after a valid snapshot arrives (not merely when the socket opens). Closing or switching runs
invalidates in-flight queries so an old response cannot overwrite the active trace. Temporary API
failures during page restoration preserve the saved run ID; only an invalid stored ID or a 404 from
the primary Run endpoint removes it. Failed Step/Approval detail reads do not discard a valid Run
or hide its saved result. Active restoration starts live tracking after loading the Run, without
waiting for ancillary details. Background restoration responses cannot replace a Run explicitly
selected meanwhile, and a late old 404 cannot clear that newly saved Run ID.
Approval payload GET failures retry every five seconds even when SSE itself is healthy. Read
revisions prevent an older PENDING response from overwriting a newer SSE or Approve/Reject decision.
These retries are read-only, apply only to the current trace, and stop on termination, selection
change or unmount; background Run polling cannot cancel them. Fallback can display terminal Run
results even if a secondary detail endpoint is unavailable. Retry confirmation also keeps its
original Run ID and submits nothing if the selection changes while the confirmation is open.
Task creation rejects repeated Enter/click submissions while its request is pending, and an accepted
response does not erase a new title drafted in the meantime. Task-list reads apply only the latest
request, including its loading/error state; late responses after unmount are ignored. Start Run and
Retry acceptance requests are mutually exclusive at the handler and button levels, and an already
tracked active task cannot be started again from this page. This is client-side accidental-submission
protection, not server-side exactly-once execution or cross-tab deduplication. Completed/failed tasks
can still start distinct new Runs, and different tasks can execute in parallel after acceptance.
REST requests time out after 15 seconds so a stalled GET cannot permanently suspend serial polling.
Synchronous knowledge uploads have a separate five-minute timeout. A timed-out POST is not proof
that the server rejected it: the UI asks the user to verify records instead of immediately resubmitting.
Neither path automatically retries writes; these deadlines do not cancel an already accepted backend Run.
Disabled/full browser storage cannot turn an accepted Run or Retry into a failure or prevent its live
tracking. The page warns when refresh restoration cannot be saved, and does not silently keep an older
Run ID if replacing it fails. If EventSource cannot be constructed or is absent entirely, existing GET
polling is used. A single reconnect timer retries SSE initialization; polling stops after a valid snapshot,
not merely an open socket. Run/session guards and unmount cleanup apply to both paths.

Eligible messages that encounter a busy execution lease are rejected for RocketMQ redelivery.
This includes an approved resume arriving before the original worker has released its lease.
RUNNING and terminal duplicates remain ignored by the database gate. The backend test suite uses
an isolated approved demo action to verify real MQ/Redis contention and cleans up its fixture records.
`npm test` verifies saved-ID validation and serial, cancellable fallback queries with Node's built-in
test runner; Node 22.11+ is required for the TypeScript test flag. No test invokes a real browser write.
Frontend tests also compile the real Vue component's setup code with isolated browser/API fixtures
to reproduce blocked storage, accepted Run/Retry tracking and EventSource fallback. An isolated local
HTTP server verifies the actual 15-second Axios deadline and subsequent polling; it does not send
requests to user tasks, a model provider, or an external site.
Full-context QA is disabled by default before Spring starts. Explicit opt-in requires dedicated QA MySQL
and PGvector databases/accounts, a namespace-derived MQ topic/group and isolated Redis keys/database.
It never loads the local `.env`, and background Recovery/dispatch schedulers and provider model beans
are mocked. Missing/unsafe opt-in settings fail before context startup. The normal runtime defaults are
unchanged; business resources must never be used for these tests. Run safe tests with
`mvnw.cmd "-Dtest=*Tests,!AgentflowBackendApplicationTests" test`. See
[isolated testing and the P1 regression report](docs/qa-2026-10-14-p1.md) before enabling integration QA.

Approval decisions commit before sending the resume message. If MQ delivery cannot be confirmed,
the approval remains `APPROVED` (a timeout does not prove that the message was not delivered).
Repeating `POST /api/approvals/{approvalId}/approve` resends only while the run is still waiting;
for an already running or terminal approved run it returns the same decision without sending.
The UI exposes this recovery action for an approved waiting run. It does not create another run,
change the approved payload, or automatically repeat a browser write. This is not a transactional
outbox: a process crash between committing the decision and sending still requires manual resend.

Run failure and cleanup of its remaining running steps commit together. Trace summary/error columns
are bounded to 500 Unicode code points before writing. Upstream browser, tool, result and approval
summaries also truncate at code-point boundaries, so emoji are not split before database validation.
Spring AI 2's tool advisor can return `toolCallLimitExceeded` as a final response rather than throw.
The execution service checks that finish reason before accepting answer text: exhausted per-tool
or total tool budgets fail the run and EXECUTE step, without storing a partial answer as success.
The framework's existing limits remain unchanged (40 calls per tool, 150 total by default).
Browser write safety checks use the full current target text, aria-label and href, not their display
summaries. Native input-button labels are read from `value`; ordinary input values are not captured.
Targets whose identity exceeds the displayed 120-code-point name or 300-code-point href are read-only:
write preparation/execution rejects them rather than trusting a truncated prefix. No payload/schema changes
or rewrite of existing approvals is required. Older approvals with truncated identities or missing native
button labels may now be rejected and need a freshly prepared Run. Clicking a native submit button follows the same demo-form
rules as SUBMIT, including its effective `formaction` and `formtarget`. A normal CLICK or TYPE never opens
a POST window; only a validated demo-form submission may send action-scoped same-origin POST requests.
Demo recognition remains a URL/title heuristic, not a trusted-site allowlist.
These checks cannot prove what arbitrary page JavaScript will do or that a public server's GET is read-only;
do not treat the browser tool as a hardened sandbox for untrusted production sites.
Public URL checks reject embedded credentials,
private/special addresses and IPv6 translation ranges. These checks are defense in depth, not an
egress firewall: DNS is not pinned across validation and connection, so DNS rebinding still requires
network-level isolation before deployment outside this local single-user environment.

Manual QA when Java 21, MySQL, RocketMQ, Redis, PGvector and AI credentials are available:

1. Run a normal LLM task: observe QUEUED, RUNNING, Step updates and COMPLETED without one-second polling.
2. Prepare a browser write: observe WAITING_APPROVAL and the approval card; approve and observe BROWSER_ACTION and COMPLETED.
3. Reject an approval: observe FAILED and the final error immediately.
4. Disconnect/reconnect the browser network: observe Reconnecting, low-frequency fallback, then a snapshot restoring the stored state.
5. Retry a FAILED run: confirm the old stream closes, a new runId is shown, and its Trace contains only new steps.

SSE keeps only connections in this Spring Boot process; MySQL remains the source of
truth. Multiple backend instances would need a cross-instance event bus and shared
authentication/authorization before this design could provide reliable user isolation.
