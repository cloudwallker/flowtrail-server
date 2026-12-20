# FlowTrail Server

### Recoverable Java workflows with checkpoints and persistent event replay

**Run JSON workflows with Java, inspect parallel execution and replay committed events. If a report service accepts a job with HTTP 202 or loses the final response, use a signed receipt to release the next step.**

用 Java 编排 JSON 工作流并回放持久化事件。报告服务返回 HTTP 202 接单或丢失最终响应时，工作流可等待签名回执，确认写入后再执行后继节点。

English | [中文](README_ZH.md)

[Quick Start](#quick-start) · [Asynchronous reports](#asynchronous-reports) · [Receipt review](#receipt-review) · [Report Demo](#report-demo) · [Features](#features) · [Documentation and Verification](#documentation-and-verification)

<img src="docs/images/monitor-result.jpg" alt="Actual web execution: successful mock summary, node attempt, and caught-up events" width="320">

*Actual 0.2.0 web execution: a successful mock document summary with its node attempt and caught-up event stream. See the [full-page screenshot](docs/images/monitor-demo.jpg).*

Built with Java 21, Spring Boot, and Spring AI. Runs are persisted before background execution starts. Independent branches execute concurrently, and downstream nodes become eligible only after successful results are committed.

## Quick Start

Build from source with JDK 21+ and Maven 3.8.5+:

```sh
mvn clean verify
java -jar target/flowtrail-server.jar
```

Open **http://127.0.0.1:18081**. The default file-backed H2 database supports offline text workflows and explicitly labeled mock templates. Stream a summary without running additional services.

On Windows, use `start.bat` or `bin/start.ps1`; on Linux/macOS, use `sh bin/start.sh`. Launchers prefer `JAVA_HOME` and set the project working directory. The build creates `target/flowtrail-server-dist.zip`; the extracted package requires only JDK 21+. Run `start.bat -Check` to check the environment.

## Asynchronous reports

A report service can accept a job before it saves the report. FlowTrail treats HTTP 202 from the POST or its by-key lookup as acceptance. It parks the write in `MANUAL_REVIEW`, releases the worker and leaves successors untouched. A normal synchronous 200 still supplies the output directly.

### Try a delayed callback

Build the JAR, then run this demo with Python 3.10+ and `cryptography`. The script starts its own loopback services, temporary H2 database and ephemeral issuer.

```sh
python scripts/receipt_smoke.py --interactive
```

1. Open the printed URL. The downstream SQLite table has zero reports. The `save` node shows `WAITING` and `publish` has no attempts.
2. Press Enter in the terminal. The peer saves the report, tests a tampered callback and sends the authentic receipt twice. The page follows the event cursor and updates automatically. Check that `publish` used the final `SAVED` response once.
3. Press Enter again to stop the temporary services.

<img src="docs/images/receipt-confirmed.png" alt="The local run monitor shows one automatic receipt confirmation for the save node" width="620">

### Delivery contract

- Enable `FLOWTRAIL_RECEIPTS_ENABLED=true` and set the same `FLOWTRAIL_REVIEW_PUBLIC_KEY` on every instance. The default is off. This trusts **one issuer for all pending writes**, including lost replies. Use only on a trusted network. There is no tenant isolation or operator authentication.
- POST the [signed receipt](#api-and-trust-boundary) itself as JSON to `/api/runs/{id}/receipts/{nodeId}`. The issuer must commit the final report first. HTTP 202 with `{"state":"RECEIVED","duplicate":false}` acknowledges durable admission. A repeat returns 200 without adding an event. Invalid proof returns 400, an unknown operation 404, a conflicting binding 409 and a disabled inbox 503.
- Inspect `deliveries` in `GET /api/runs/{id}/reviews`. A callback can arrive before the POST returns. If a synchronous 200 agrees, the slot becomes `HTTP_CONFIRMED`. Contradictory evidence enters `CONFLICT` for human inspection. After a 202, a missing or invalid proof leaves the job on hold. An ordinary resume cannot resend the accepted write.
- Each enabled instance scans up to 32 eligible receipts every 500 ms. Consumption verifies the stored proof again under the run lock. Receipt state, node output, audit and any requeue commit together. A manual confirmation (`MANUAL`) and a worker (`APPLIED`) compete for the same decision. If the trusted key changes, earlier pending signatures stop qualifying for automatic processing.
- H2 initializes `receipt_inbox` at startup. MySQL uses Flyway V2. Upgrade all workers before sending asynchronous writes. Recovery depends on the local acceptance marker or receipt committing. If the acceptance audit write fails, a fresh transaction checks the lease and tries to restore the marker. If both transactions fail or the process dies before either commits, the existing unknown-write protocol still depends on downstream idempotency and reliable lookup.

### Reproduce the gate

```sh
python scripts/receipt_smoke.py --batch
python scripts/receipt_smoke.py --batch --baseline /path/to/7840860.jar
```

The optional comparison uses a separately built earlier JAR. Each row below was observed with a local synthetic peer on both H2 and MySQL 8.4. The peer held all 64 jobs until the workflow states were recorded. The new build then received two concurrent deliveries per report.

| Build | Reports saved before release | Premature successors | Total POSTs | Effective receipts | Successors after release |
| --- | ---: | ---: | ---: | ---: | ---: |
| `7840860` | 0 | 64 | 64 | 0 | 0 |
| Receipt inbox | 0 | 0 | 64 | 64 | 64 |

Append `--mysql` with the isolated test settings below to run two JVMs against one database on the new build. JSON evidence is written under `target/receipt-*.json`. The script also tests early and late callbacks, a forced stop after admission, restart, manual competition and event replay. These are correctness checks with a controlled peer.

## Receipt review

An HTTP peer commits a report to SQLite and drops the connection. The workflow has no automatic lookup contract. Even after a normal resume, the write remains in `MANUAL_REVIEW` and the next node stays skipped.

### 90-second demo

After building the JAR, use Python 3.10+ with `cryptography` installed. The demo starts its own loopback servers, uses a temporary H2 database and generates an ephemeral signing key outside the Java service.

```sh
python -m pip install cryptography
python scripts/review_smoke.py --interactive
```

1. Open the printed local URL in two tabs. Find the pending `save` node and the skipped `publish` node.
2. In both tabs paste the signed JSON printed by the script. Use reviewer labels `desk-A` and `desk-B`. Check the operation key and response preview.
3. Confirm in the first tab, then submit the stale second form. Refresh the review panel. One receipt took effect, the other request returned HTTP 409 and the successor ran once. Stop the demo with Ctrl+C.

<img src="docs/images/review-confirmed.png" alt="Local report review with a confirmed receipt and both save and publish completed" width="580">

### API and trust boundary

- `GET /api/reviews/pending` lists pending runs oldest first, 50 per page. When present, pass the `X-Next-Offset` response header as the next `offset` query parameter. Refresh from the first page after the queue changes. `GET /api/runs/{id}/reviews` shows pending operations, whether a trusted key is configured and the latest 100 verified decisions or conflicts. The event history retains the full sequence.
- `POST /api/runs/{id}/reviews/{nodeId}` accepts `{"reviewer":"desk-A","receipt":{...}}`. Supply the complete signed receipt. HTTP 200 returns the updated run. A malformed or invalid receipt gets 400, a valid but mismatched or already settled receipt gets 409, and an unconfigured verifier returns 503.
- Set `FLOWTRAIL_REVIEW_PUBLIC_KEY` to the issuer's Base64-encoded X.509 SubjectPublicKeyInfo for Ed25519. The issuer must persist the server-assigned `Idempotency-Key` and `X-FlowTrail-Request-Hash` alongside the committed response. The latter is the lowercase SHA-256 of the frozen request JSON. Treat it as an opaque identifier.
- A receipt contains `operationKey`, `requestHash`, `receiptId`, `response`, and Base64 `signature`. The signed UTF-8 message joins the literal `flowtrail:confirmed:v1`, operation key, request hash, receipt ID and lowercase SHA-256 of the UTF-8 response with LF separators and no trailing LF. Only attest to a confirmed write. See the [demo issuer](scripts/review_smoke.py).
- The run row lock serializes review with scheduling and resume. One transaction records the external result, node output, audit and requeue event. Original attempts remain intact. Other pending reviews block the join. A separate failed branch keeps the run failed. Review cannot resend the original POST.

This local application trusts one downstream issuer. A reviewer label supplies audit context only. The demo provides no operator authentication or tenant isolation. Without credible evidence leave the write pending.

### Reproduce the comparison

```sh
python scripts/review_smoke.py
python scripts/review_smoke.py --baseline /path/to/pre-review.jar
```

The second command is optional. For a MySQL test use the dedicated loopback database settings below and append `--mysql`. This mode races two Java processes against the same database. The H2 mode races two clients in one process. Both modes use a local HTTP peer and emit JSON under `target/review-*.json`.

| Single lost response · local H2 and MySQL 8.4 | POSTs | Downstream writes | Effective reviews | Successor commits |
| --- | ---: | ---: | ---: | ---: |
| Earlier build, ordinary resume | 1 | 1 | 0 | 0 |
| Signed receipt, two competing reviewers and restarts | 1 | 1 | 1 | 1 |

The script also drops two parallel responses and checks both review orders and a four-client race. Each case commits two writes and one join. It checks replay from a saved event cursor. `ReviewStoreTest` forces the last enqueue event to fail and checks that all changes roll back.

## Report Demo

Start the local report service in another terminal:

```sh
python scripts/mock_reports.py --port 18082 --database target/demo-reports.sqlite
```

The report service closes SQLite connections after initialization and each database request, releasing file handles on Windows while preserving transaction commits and rollbacks.

Select the parallel business report mock template in the web UI, load it, validate it, and run it. The workflow fetches synthetic metrics, generates a summary and risks concurrently, combines them into a report, and saves it to a local service with an idempotency lookup protocol. The template is labeled mock; events and node execution come from the actual runtime.

```mermaid
flowchart LR
  A[Project inputs] --> B[HTTP metrics]
  B --> C[LLM summary]
  B --> D[LLM risks]
  C --> E[TEXT report]
  D --> E
  E --> F[HTTP idempotent save]
```

Other templates cover document summaries, API data interpretation, and offline text. LLM nodes select `mock-demo` or `live-default` through `modelRef`. The Spring AI endpoint, model, and deployment version are fixed when a run is created; credentials come from environment variables, and errors are reported explicitly.

## Features

| Capability | Behavior |
| --- | --- |
| JSON DSL and DAG validation | Rejects duplicate IDs, cycles, unknown dependencies, non-ancestor references, and missing inputs before execution |
| Node registry | TEXT, HTTP, and LLM share an execution interface with immutable run inputs and ancestor-result snapshots |
| Bounded parallel execution | Defaults to 8 workers and 32 queued tasks per instance, with at most 4 submitted tasks per run |
| Failure and retry handling | Stops new successors while started tasks settle; retryable read-only failures receive at most two additional attempts |
| Checkpoints and takeover | Commits successful nodes incrementally; database-time leases and owner/epoch checks fence stale holders |
| External-write reconciliation | Freezes requests and stable keys; tracks PREPARED / UNKNOWN / CONFIRMED / DECLINED and looks up uncertain results by their original key |
| Persistent SSE | Persists events before delivery; supports run-local sequence IDs, Last-Event-ID replay, and model output separated by attempt |
| Web monitor | Provides templates, inputs, node and attempt results, streaming fragments, history, and explicit resume |

Interrupted LLM nodes regenerate in a new attempt; committed successful outputs are reused. A POST without a reliable reconciliation protocol enters `MANUAL_REVIEW`. A lease cannot retract an HTTP request already sent, and idempotency depends on the downstream service honoring its declared contract.

## Asynchronous API

```powershell
$base = 'http://127.0.0.1:18081'
$definition = Get-Content examples/hello-workflow.json -Raw -Encoding UTF8
$workflow = Invoke-RestMethod "$base/api/workflows" -Method Post -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($definition))
$body = Get-Content examples/run-inputs.json -Raw -Encoding UTF8
$run = Invoke-RestMethod "$base/api/workflows/$($workflow.id)/runs" -Method Post -Headers @{'Idempotency-Key'='hello-demo-1'} -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body))
Invoke-RestMethod "$base/api/runs/$($run.id)"
```

Run creation returns **202 Accepted + Run** and a `Location` header. Within a workflow, the same key and inputs return the existing run; changed inputs return 409. Poll or use SSE to wait for a terminal status. This changes the synchronous response behavior of 0.1; see the [migration guide](docs/migration-0.2.md) and [API reference](docs/api.md).

## MySQL and Configuration

The default H2 path is `./data/flowtrail-runtime-v2`; the previous `./data/flowtrail` database is preserved. MySQL tables are managed with Flyway:

```powershell
$env:FLOWTRAIL_DB_PASSWORD = 'replace-with-a-local-password'
docker compose up -d mysql
$env:SPRING_PROFILES_ACTIVE = 'mysql'
$env:FLOWTRAIL_DB_URL = 'jdbc:mysql://127.0.0.1:13306/flowtrail_runtime?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:FLOWTRAIL_DB_USER = 'flowtrail'
java -jar target/flowtrail-server.jar
```

| Environment variable | Purpose or default |
| --- | --- |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `18081` |
| `FLOWTRAIL_DB_URL` / `FLOWTRAIL_DB_USER` / `FLOWTRAIL_DB_PASSWORD` | JDBC connection settings |
| `FLOWTRAIL_MODEL_BASE_URL` | OpenAI-compatible endpoint |
| `FLOWTRAIL_MODEL_NAME` / `FLOWTRAIL_MODEL_VERSION` | Model and deployment version |
| `FLOWTRAIL_MODEL_API_KEY` | Deployment credential; excluded from the DSL, events, and configuration snapshots |

`.env.example` documents configuration and is not loaded automatically by the launchers. Local data, runtime state, and build logs are excluded from version control. The server listens on localhost by default. It currently has no authentication or tenant isolation and accepts trusted workflow definitions.

## Documentation and Verification

The inbox build passed **68 Maven tests** with MySQL enabled, 15 web-state tests and 6 report-service HTTP tests. The receipt and manual review demos passed on H2 and MySQL 8.4. All five original recovery checks passed on H2. In the separate MySQL recovery script, a two-second lease occasionally expired during the model restart test. The model took three attempts and the script expected two. See the [earlier 0.2.0 verification report](docs/verification-0.2.md) for the original baseline.

`ExternalWriteTest` checks that an oversized or truncated 202 body cannot trigger another write. `ReceiptInboxTest` checks rollback, conflicting evidence and competing consumers. It also reserves all but one database connection and reads the run, history and execution snapshot. Nested reads share a connection and standalone snapshots use repeatable read.

```sh
mvn clean verify
python scripts/collect_licenses.py --check
python scripts/smoke.py
python scripts/recovery_smoke.py
python scripts/receipt_smoke.py --batch
python -m unittest discover -s scripts -p test_mock_reports.py
node --test scripts/ui-state.test.cjs scripts/ui-replay.test.cjs
```

The license check compares every recorded runtime dependency and its original license/notice bytes with the built JAR. Git preserves `licenses/` without changing line endings.

MySQL JUnit tests use `FLOWTRAIL_TEST_MYSQL_URL / USER / PASSWORD`. For process recovery tests, set `FLOWTRAIL_TEST_DB_URL / USER / PASSWORD` and add `--mysql`; the isolated database must be local and its name must end in `_test`.

- [Durable runtime implementation](docs/runtime-implementation.md)
- [API reference](docs/api.md) and [migration guide](docs/migration-0.2.md)
- [Project capabilities and evidence](docs/resume-evidence.md)
- [Local verification report](docs/verification-0.2.md) and [changelog](CHANGELOG.md)

The linked implementation documents are currently in Chinese.

## License and Attribution

The initial version was implemented with assistance from an AI coding assistant. The design and demonstrations can be reproduced from the source code and recorded procedures above.

Project code is licensed under [MIT](LICENSE). Dependencies retain their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Interface

A local durable workflow service with readable execution panels, clear operation feedback, keyboard navigation, and layouts for narrower screens.

In the run monitor, select the delta filter to see lifecycle events while the model continues streaming. Clearing the filter restores the retained event window. The replay cursor and assembled output stay available.

Search the most recent 150 timeline events by node ID or event type. The filter ignores case and works alongside the model delta toggle. Clearing it restores buffered events without moving the replay cursor.

Pause automatic scrolling in the live timeline to read earlier events. Incoming events still update the replay cursor and the visible/total counter. Clear the checkbox to follow the newest event again.

Filter the workflow catalog by passing a case-insensitive name fragment to `GET /api/workflows?name=demo`. Omit the parameter to list every workflow.

Select **仅异常事件** in the event timeline to isolate failures, interruptions, cancellations and manual review among the latest 150 events. The search filter still applies, and the stream keeps advancing.

Find workflows that combine specific node types with `GET /api/workflows?nodeTypes=http,llm&name=demo`. The optional comma-separated list accepts TEXT, HTTP and LLM without case sensitivity. A workflow must contain every requested type. Unknown types and empty list elements return HTTP 400.
