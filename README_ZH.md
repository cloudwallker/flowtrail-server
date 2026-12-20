# FlowTrail Server

### 支持检查点恢复、按时重试与 SSE 断点续读的 Java 工作流服务

**用 Java 执行 JSON 工作流，限制并发量，按数据库时间调度重试，并在服务重启后从检查点恢复。可在本地网页查看节点尝试、回放事件和核查外部写入结果。**

[English](README.md) | 中文

[快速开始](#快速开始) · [业务报告演示](#业务报告演示) · [已实现能力](#已实现能力) · [文档与验证](#文档与验证)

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

## 调度与查询开销

调度器在分配线程前按数据库时钟排除仍在退避的节点。工作线程启动节点时，在事务里再次检查租约、状态和到期时间。只有一个投递名额时，就绪的独立分支可以先执行。

调度快照用两条 SELECT 读取节点状态、已提交的输出和冻结的流程定义。运行详情和非空历史页用三条 SELECT 分别读取运行、尝试和节点，按运行 ID 与节点 ID 归组，保持节点顺序和尝试次序。空结果只需一条查询。

使用 `mvn -Dtest=RuntimeDispatchTest test` 在 H2 上复现。MySQL 用例另核对相同查询次数与 249、250 毫秒的重试边界。对于每条含 30 个节点的 3 条运行记录，单次调度快照从 32 条 SELECT 降至 2 条，历史页从 94 条降至 3 条。统计范围限于这两处读取操作预编译的 SELECT，不含其他调度步骤和端到端耗时。

## 断线续读与连接上限

`GET /api/runs/{id}/events` 分别校验 `after` 和 `Last-Event-ID`，从较大值的下一条开始读。每页用一条查询取至多 100 个事件、运行状态及当前最大序号。重试或恢复可能追加事件，读到旧终态事件时仍要追到本页查出的末尾。历史接口每页最多返回 1000 条。

每条订阅使用独立的 Java 21 虚拟线程，单实例最多同时接入 40 条。第 41 条返回 HTTP 429 和 `SSE_CAPACITY`。如果接入时已追平活动运行，先发一条注释，空闲期间约每 2 秒发一次心跳。注释不分配序号，不写入历史。连接约 28 秒后正常结束，客户端可带上已处理的序号重连。

`mvn -Dtest=EventReplayTest test` 覆盖断点、整页边界与游标校验。在 H2 和 MySQL 上回放 205 条已提交事件，预编译 SELECT 从 19 次减到 3 次。该计数仅覆盖终态回放，不含活动订阅的轮询。打包后运行 `python scripts/sse_smoke.py`，通过回环 HTTP 验证超额拒绝、空闲断开后重新接入和全部订阅的尾部序列。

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

任务领取、续租、接管扫描和重试判断都使用数据库的微秒时间，与截止时间字段精度一致。假定第 3.875 秒接管任务，2 秒租约要到第 5.875 秒才到期。MySQL 测试固定当前连接的时钟，分别验证续租截止时刻和 250 毫秒重试边界，无需让测试线程等待。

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

本次调度和回放改动通过 60 项 Maven 测试，其中 6 项连接 MySQL 8.4.0。三轮回环实测均允许 40 条订阅并拒绝第 41 条，断开空闲连接后可重新接入。H2 连接池限定为一个连接时，能从 51 条运行记录中有序取回最新 50 条，共 1,500 个节点。另用三个独立测试库各跑一轮，每轮强制重启 Java 进程两次，五类场景均通过。模型和报告接口由本地服务模拟。两种回执丢失场景各只发出一次 POST，包括需要人工核查的分支。

0.2.0 本地完整验收通过 **48 项 Maven 测试**、7 项网页回归和 5 项报告服务 HTTP 测试。最终 JAR 在 MySQL 上通过五组恢复场景，其中两组真实强杀并重启 Java 进程；覆盖成功检查点复用、模型尝试隔离、SSE 重放和响应丢失后的外部写核查。完整环境与结果见[验证记录](docs/verification-0.2.md)。

```sh
mvn clean verify
python scripts/collect_licenses.py --check
python scripts/smoke.py
python scripts/recovery_smoke.py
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
