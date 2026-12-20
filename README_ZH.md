# FlowTrail Server

### 可恢复的 Java 工作流服务，支持检查点与持久化事件重放

**用 Java 编排 JSON 工作流并回放持久化事件。报告服务返回 HTTP 202 接单或丢失最终响应时，工作流可等待签名回执，确认写入后再执行后继节点。**

[English](README.md) | 中文

[快速开始](#快速开始) · [异步报告回执](#异步报告回执) · [签名回执复核](#签名回执复核) · [业务报告演示](#业务报告演示) · [已实现能力](#已实现能力) · [文档与验证](#文档与验证)

<img src="docs/images/monitor-result.jpg" alt="实际网页执行结果：mock 摘要成功、节点尝试与事件追平状态" width="320">

*0.2.0 实际网页运行：mock 文档摘要成功，展示节点尝试与已追平的事件。另见[完整页面截图](docs/images/monitor-demo.jpg)。*

基于 Java 21、Spring Boot 和 Spring AI，支持有界并行、持久化 SSE、MySQL 检查点和外部写幂等核查。运行先持久化，再由后台执行；独立分支并行处理，节点成功提交后才释放后继依赖。

## 快速开始

源码构建需要 JDK 21+、Maven 3.8.5+：

```sh
mvn clean verify
java -jar target/flowtrail-server.jar
```

打开 **http://127.0.0.1:18081**。默认 H2 文件数据库支持离线文本和显式 mock 模板；无需额外服务即可查看摘要的流式执行。

Windows 可双击 `start.bat`，或运行 `bin/start.ps1`；Linux/macOS 使用 `sh bin/start.sh`。启动器优先使用 `JAVA_HOME` 并固定项目工作目录。构建产生 `target/flowtrail-server-dist.zip`，解压后只需 JDK 21+。`start.bat -Check` 可检查环境。

## 异步报告回执

报告服务接单时，报告可能尚未写入。POST 或按操作键查单返回 HTTP 202 时，FlowTrail 将写入节点停在 `MANUAL_REVIEW`，释放工作线程，暂缓后继。普通同步 200 仍直接使用响应正文。

### 现场演示

构建 JAR 后，使用已安装 `cryptography` 的 Python 3.10+ 运行脚本。脚本自行启动本地服务和临时 H2，在下游生成一次性签名密钥。

```sh
python scripts/receipt_smoke.py --interactive
```

1. 打开终端打印的本地地址。下游 SQLite 中有 0 份报告。`save` 显示接单待回执，`publish` 尚未执行。
2. 在终端按回车。下游写入报告，先发一份被篡改的回执，再并发投递两份相同的有效回执。页面会按事件游标自动追赶。查看 `publish` 的尝试记录，可见它只执行一次，使用了最终的 `SAVED` 响应。
3. 再按回车关闭本次临时服务。

<img src="docs/images/receipt-confirmed.png" alt="本地运行页显示 save 节点只有一条签名回执自动确认记录" width="620">

### 收件与复核

- 每个实例都要开启 `FLOWTRAIL_RECEIPTS_ENABLED=true` 并配置相同的 `FLOWTRAIL_REVIEW_PUBLIC_KEY`。收件箱默认关闭。启用后，**同一签发方可确认所有待核查写入**，包括丢失响应的请求。当前没有租户隔离和操作人鉴权，限可信环境使用。
- 下游提交报告后，将[签名回执](#接口和信任边界)本身作为 JSON 发给 `POST /api/runs/{id}/receipts/{nodeId}`。HTTP 202 和 `{"state":"RECEIVED","duplicate":false}` 表示已持久化收件。相同回执重投返回 200，不追加事件。验签失败返回 400，未知操作返回 404，绑定冲突返回 409，未启用返回 503。
- 从 `GET /api/runs/{id}/reviews` 的 `deliveries` 查看进度。回执可早于 HTTP 响应到达。同步 200 与回执一致时标记 `HTTP_CONFIRMED`，证据相互矛盾时标记 `CONFLICT` 并转人工核查。接单后，缺少可信凭证会一直挂起，普通恢复也不会重发这笔写入。
- 每个启用的实例每隔 500 毫秒扫描至多 32 条可处理回执。消费者锁住运行记录后再次验签，收件状态、节点输出、审计和必要的重新排队在同一事务提交。人工确认 `MANUAL` 与自动确认 `APPLIED` 共用一个裁决入口。更换信任公钥后，原签发方的待处理签名会停止自动生效。
- H2 启动时初始化 `receipt_inbox`，MySQL 使用 Flyway V2。发起异步写入前请升级全部执行实例。重启保护从本地接单标记或回执提交后开始。接单审计写入失败时，会在新事务中重新校验租约并尝试恢复接单标记。若两个事务均失败或进程在提交前中断，仍依赖下游按约定执行幂等写入和可靠查单。

### 批量对照

```sh
python scripts/receipt_smoke.py --batch
python scripts/receipt_smoke.py --batch --baseline /path/to/7840860.jar
```

第二条命令可选，使用另行构建的上一版 JAR。分别在本地 H2 与 MySQL 8.4 上运行合成报告服务，先扣住全部 64 份报告，记录每笔运行状态后再统一允许写入。新版为每份报告并发投递两次回执。两种数据库得到相同结果。

| 版本 | 放行前写入 | 提前执行后继 | POST 总数 | 有效回执 | 放行后执行后继 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `7840860` | 0 | 64 | 64 | 0 | 0 |
| 收件箱版 | 0 | 0 | 64 | 64 | 64 |

按下文配置独立测试库后追加 `--mysql`，新版会让两个 JVM 共享同一数据库。逐笔记录保存在 `target/receipt-*.json`。脚本还会验证回执早到与迟到、收件后强制终止进程再重启、人工竞争和事件重放。以上是受控条件下的正确性实验。

## 签名回执复核

报告服务把数据写入 SQLite 后立即断开连接。这条工作流没有自动核查协议。即使点过普通恢复，写入节点仍停在 `MANUAL_REVIEW`，后继节点保持跳过。

### 90 秒演示

构建 JAR 后，在 Python 3.10 以上环境运行以下命令。脚本自行启动本地服务和临时 H2 数据库，在 Java 服务之外生成临时签名密钥。

```sh
python -m pip install cryptography
python scripts/review_smoke.py --interactive
```

1. 在两个标签页打开终端给出的本地地址。查看待核查的 `save` 和尚未执行的 `publish`。
2. 两页都粘贴终端打印的签名回执，复核人标记分别填 `desk-A` 和 `desk-B`。核对操作键和响应预览。
3. 先在第一页确认，再提交第二页的旧表单。刷新复核状态后，可以看到一条已确认记录和一条 HTTP 409 冲突记录。后继节点只执行一次。按 Ctrl+C 结束演示。

<img src="docs/images/review-confirmed.png" alt="本地报告复核页面显示回执已确认，保存和后继节点都执行成功" width="580">

### 接口和信任边界

- `GET /api/reviews/pending` 按等待时间列出待复核运行，每页 50 条。将响应头 `X-Next-Offset` 的值作为下一页的 `offset` 参数，队列发生变化时从首页刷新。`GET /api/runs/{id}/reviews` 返回待复核操作、验签是否启用和最近 100 条通过验签的裁决或冲突记录。完整记录可从事件历史读取。
- `POST /api/runs/{id}/reviews/{nodeId}` 的请求结构为 `{"reviewer":"desk-A","receipt":{...}}`，其中 `receipt` 填入下游完整签名回执。成功时返回 HTTP 200 和更新后的运行。缺证或验签失败返回 400，已验签但不匹配或已处理返回 409，未配置公钥返回 503。
- `FLOWTRAIL_REVIEW_PUBLIC_KEY` 使用 Base64 编码的 Ed25519 X.509 SubjectPublicKeyInfo 公钥。下游必须把服务指定的 `Idempotency-Key`、`X-FlowTrail-Request-Hash` 与已提交的响应一起保存。后者是冻结请求 JSON 的 SHA-256 小写十六进制摘要，下游原样保存即可。
- 回执含 `operationKey`、`requestHash`、`receiptId`、`response` 和 Base64 编码的 `signature`。签名原文按顺序拼接固定文本 `flowtrail:confirmed:v1`、操作键、请求摘要、回执编号和响应 UTF-8 字节的 SHA-256 小写十六进制摘要。各段用 LF 分隔，末尾不加换行，整体按 UTF-8 编码。下游仅对已确认写入的结果签名。参见[演示签发器](scripts/review_smoke.py)。
- 复核与调度、恢复共用运行行锁。外部写结果、节点输出、审计事件及重新排队在同一笔事务中提交，保留原尝试历史。还有待核查节点时，汇合节点继续等待。独立分支失败时保持失败状态。复核操作不会重发原始 POST。

本地服务信任一个下游签发方。复核人标记仅用于记录，当前演示没有操作员认证或租户隔离。缺少可信凭证时应继续挂起。

### 复现实验

```sh
python scripts/review_smoke.py
python scripts/review_smoke.py --baseline /path/to/pre-review.jar
```

第二条命令可选。按下文配置本地专用测试库后，追加 `--mysql` 参数即可让两个 Java 进程连接同一个 MySQL 库竞争复核。H2 模式由两个客户端访问同一服务。两种模式均使用本地 HTTP 模拟下游，原始数据保存在 `target/review-*.json`。

| 单笔回执丢失 · 本地 H2 与 MySQL 8.4 | POST 次数 | 下游写入 | 有效复核 | 后继提交 |
| --- | ---: | ---: | ---: | ---: |
| 旧版普通恢复 | 1 | 1 | 0 | 0 |
| 签名回执、双人竞争与进程重启 | 1 | 1 | 1 | 1 |

脚本还会让两条并行分支同时丢失回执，依次验证正序、倒序和四人同步竞争。每组下游写入两次，汇合节点仅提交一次，并从原游标核对事件重放。`ReviewStoreTest` 在重新排队的最后一条事件写入时触发失败，核对整笔事务是否回滚。

## 业务报告演示

另一个终端启动本地报告服务：

```sh
python scripts/mock_reports.py --port 18082 --database target/demo-reports.sqlite
```

报告服务在初始化及每次数据库请求结束后显式关闭 SQLite 连接，释放 Windows 文件句柄，同时保留事务提交与回滚行为。

页面选择“并行生成业务报告（mock）”，载入模板、校验并运行。流程获取模拟指标，并行生成摘要和风险，汇总报告后写入提供幂等查询协议的本地服务。页面明确显示 mock 模板，事件与节点执行来自实际运行时。

```mermaid
flowchart LR
  A[项目输入] --> B[HTTP 指标]
  B --> C[LLM 摘要]
  B --> D[LLM 风险]
  C --> E[TEXT 报告]
  D --> E
  E --> F[HTTP 幂等保存]
```

另外提供文档摘要、接口数据解读和离线文本模板。LLM 使用 `modelRef` 选择 `mock-demo` 或 `live-default`；Spring AI 调用的地址、模型与版本在创建时固定，凭据通过环境变量获取，错误明确返回。

## 已实现能力

| 能力 | 行为 |
| --- | --- |
| JSON DSL 与 DAG | 运行前拒绝重复 ID、环、未知依赖、非祖先引用和缺失输入 |
| 节点注册表 | TEXT、HTTP、LLM 共享执行接口，不可变运行输入与祖先结果快照 |
| 有界并行 | 每实例默认 8 个工作线程、32 个等待任务，每运行最多 4 个投递任务 |
| 失败与重试 | 停止新后继，已启动任务真实收敛；只读可重试错误最多再试两次 |
| 检查点与接管 | 成功节点逐步提交；数据库时间租约、owner/epoch 校验阻止旧持有者写回 |
| 外部写核查 | 冻结请求、稳定键、PREPARED / UNKNOWN / CONFIRMED / DECLINED；结果不明先按原键查询 |
| SSE | 事件先持久化；运行内序号、Last-Event-ID 重放、按 attempt 区分模型输出 |
| 网页 | 模板、输入、节点与尝试结果、流式片段、历史和显式恢复 |

LLM 中断后创建新 attempt 重新生成，成功输出直接复用。POST 无可靠核查协议时进入 `MANUAL_REVIEW`；租约不撤回已经发送的 HTTP 请求。幂等语义依赖下游实际遵守声明契约。

## 异步 API

```powershell
$base = 'http://127.0.0.1:18081'
$definition = Get-Content examples/hello-workflow.json -Raw -Encoding UTF8
$workflow = Invoke-RestMethod "$base/api/workflows" -Method Post -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($definition))
$body = Get-Content examples/run-inputs.json -Raw -Encoding UTF8
$run = Invoke-RestMethod "$base/api/workflows/$($workflow.id)/runs" -Method Post -Headers @{'Idempotency-Key'='hello-demo-1'} -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body))
Invoke-RestMethod "$base/api/runs/$($run.id)"
```

创建运行返回 **202 Accepted + Run**，并设置 `Location`。同工作流的同键同参返回原运行，异参返回 409。通过查询或 SSE 等待终态。0.1 的同步返回语义已变更，见 [迁移说明](docs/migration-0.2.md) 与 [API](docs/api.md)。

## MySQL 与配置

默认 H2 路径为 `./data/flowtrail-runtime-v2`，旧 `./data/flowtrail` 不会被覆盖。MySQL 使用 Flyway 建表：

```powershell
$env:FLOWTRAIL_DB_PASSWORD = 'replace-with-a-local-password'
docker compose up -d mysql
$env:SPRING_PROFILES_ACTIVE = 'mysql'
$env:FLOWTRAIL_DB_URL = 'jdbc:mysql://127.0.0.1:13306/flowtrail_runtime?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:FLOWTRAIL_DB_USER = 'flowtrail'
java -jar target/flowtrail-server.jar
```

| 环境变量 | 用途或默认 |
| --- | --- |
| `SERVER_ADDRESS` / `SERVER_PORT` | `127.0.0.1` / `18081` |
| `FLOWTRAIL_DB_URL` / `FLOWTRAIL_DB_USER` / `FLOWTRAIL_DB_PASSWORD` | JDBC 连接配置 |
| `FLOWTRAIL_MODEL_BASE_URL` | OpenAI 兼容服务地址 |
| `FLOWTRAIL_MODEL_NAME` / `FLOWTRAIL_MODEL_VERSION` | 模型与部署版本 |
| `FLOWTRAIL_MODEL_API_KEY` | 部署凭据，不进入 DSL、事件或配置快照 |

`.env.example` 为说明文件，启动器不会自动加载。`data/`、本地状态与构建日志不进入版本管理。服务默认只监听本机，当前没有认证和租户隔离；执行器接受可信工作流定义。

## 文档与验证

收件箱版在启用 MySQL 的环境中通过 **68 项 Maven 测试**、15 项网页回归和 6 项报告服务 HTTP 测试。回执与人工复核演示在 H2 和 MySQL 8.4 均通过。H2 还通过原有五组恢复场景。独立的 MySQL 恢复脚本在模型重启场景中出现过 2 秒短租约提前到期，模型实际尝试 3 次，脚本预期 2 次。早期基线见 [0.2.0 验证记录](docs/verification-0.2.md)。

`ExternalWriteTest` 检查返回 202 后正文超长或中途断开是否触发重发。`ReceiptInboxTest` 验证回滚、证据冲突和并发裁决，还会将连接池占用到仅剩一个可用连接，再读取运行详情、历史列表和执行快照。嵌套查询复用同一连接，独立快照使用可重复读。

```sh
mvn clean verify
python scripts/collect_licenses.py --check
python scripts/smoke.py
python scripts/recovery_smoke.py
python scripts/receipt_smoke.py --batch
python -m unittest discover -s scripts -p test_mock_reports.py
node --test scripts/ui-state.test.cjs scripts/ui-replay.test.cjs
```

许可证检查将已记录的全部运行时依赖及其许可证、声明原始字节与构建后的 JAR 对比。Git 保留 `licenses/` 中的原始换行，不进行转换。

MySQL JUnit 设置 `FLOWTRAIL_TEST_MYSQL_URL / USER / PASSWORD`。真实进程恢复脚本使用独立测试库，设置 `FLOWTRAIL_TEST_DB_URL / USER / PASSWORD` 后加 `--mysql`；库名必须以 `_test` 结尾并位于本机。

- [持久化运行时](docs/runtime-implementation.md)
- [API](docs/api.md)与[迁移说明](docs/migration-0.2.md)
- [简历能力与证据](docs/resume-evidence.md)
- [本地验证记录](docs/verification-0.2.md)与[更新记录](CHANGELOG.md)

## 许可与来源

初始版本在 AI 编程助手协助下实现，设计解释与演示可从上述代码和操作记录复现。

代码采用 [MIT](LICENSE)，依赖保留各自许可，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 界面体验

本地持久化工作流服务，提供易读的执行面板、明确的操作反馈、键盘导航和窄屏布局。

在运行监视器勾选“隐藏模型文本增量事件”后，可集中查看节点及运行状态。取消勾选即可查看保留窗口内的全部事件。回放游标和已拼接的模型输出持续更新。

事件时间线支持按节点 ID 或事件类型搜索最近 150 条记录，忽略大小写，可同时隐藏模型增量。清空条件即可恢复缓冲中的记录，回放游标保持不变。

实时事件时间线支持暂停自动滚动，便于阅读较早的记录。新事件仍会更新回放游标和显示数／总数，取消勾选即可重新跟随最新事件。

调用 `GET /api/workflows?name=demo` 可按工作流名称片段筛选目录，忽略大小写。省略参数时返回全部工作流。

在事件时间线勾选 **仅异常事件**，可在最近 150 条中筛选失败、中断、取消和人工复核事件。可叠加关键词，后台回放和游标照常推进。

用 `GET /api/workflows?nodeTypes=http,llm&name=demo` 可找出名称含 demo 且同时含 HTTP 和 LLM 节点的工作流。类型允许 TEXT、HTTP、LLM，忽略大小写和重复项，逗号分隔列表中的空项或未知类型会返回 HTTP 400。
