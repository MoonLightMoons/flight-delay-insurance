# 投保与条款问答运行指南

[投保设计](../../docs/design/policy.md) · [条款与评测](../../docs/ai/rag-sources.md) · [复测记录](../../docs/sql-evidence/policy/README.md)

## 1　配置与构建

在仓库根目录操作。需要 JDK 21 或兼容版本、Python 3.10+ 和支持 TLS 的 MySQL 8 命令行**客户端**，构建前端另需 Node.js 与 npm。数据库使用团队远端 MySQL。脚本不安装或启动数据库服务，也不建库、创建用户或授予权限。

由数据库负责人私下提供连接参数。以下 PowerShell 示例的占位符需换成团队配置，密码从当前会话的安全输入读取。客户端使用可信 CA 文件，Java 使用 JDK 信任库。若组织使用私有 CA，需同时配置 JVM 信任库。

```powershell
$env:DB_URL = 'jdbc:mysql://<团队域名>:<端口>/<库名>?sslMode=VERIFY_IDENTITY&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:DB_USERNAME = '<团队账号>'
$env:DB_PASSWORD = [System.Net.NetworkCredential]::new('',(Read-Host '数据库密码' -AsSecureString)).Password
$env:MYSQL_SSL_CA = '<可信 CA 的 PEM 文件路径>'
```

- `MYSQL_CLIENT` 可指定 mysql 客户端完整路径，默认使用 PATH 里的 mysql。已安装 Python certifi 且使用公共 CA 时，可省略 `MYSQL_SSL_CA`。
- `POLICY_LAB_HOME` 可指定本地日志和测试输出目录，默认在用户主目录的 `.flight-delay-insurance/policy`。该目录不保存数据库文件或账户密码。
- 保留团队的完整 JDBC 地址。连接校验使用同一主机、端口、用户名和库名。缺失变量、回环地址、降级 TLS、库名不明确时停止。

```powershell
Push-Location backend
.\mvnw.cmd test
.\mvnw.cmd clean verify
Pop-Location
Push-Location frontend
npm.cmd ci
npm.cmd run build
Pop-Location
```

## 2　共享库只读预览

航班取自航班运控模块的[公共表](../../sql/schema/flight.sql)与[联调种子](../../sql/seed/flight-policy-fixtures.sql)。团队库已有样本时直接读取，成员无需执行初始化 SQL。

```powershell
python scripts/policy/verify.py
python scripts/policy/lab.py
```

第一条命令核对 MySQL 版本、TLS 会话和未来日期的 AA9901、AA9902、AA9903。第二条启动 `policy-preview` 和前端，访问 [投保页面](http://127.0.0.1:18083/policies)。加 `--no-browser` 可关闭自动打开页面，加 `--check` 仅做只读检查。终端按回车结束。

预览连接池设为只读。默认访问健康检查和航班接口，按标准版提前 120 分钟展示截止时间。按第 3 节配置检索服务后可发起只读问答。AA9903 已取消，保留在核验结果中。此配置不加载演示旅客、钱包及投保写接口。

## 3　接入条款知识库

条款问答已内置于后端 JAR，日常运行只需团队 Qdrant 和 OpenAI 兼容的 Embedding 服务。聊天、Embedding、重排分别配置，密钥仅从当前进程环境读取。前端不会收到模型密钥或向量库密钥。保留原来的数据库配置即可。未配置条款服务时仍能查航班，隔离库仍可投保和查保单。

### 3.1　服务端配置

在仓库根目录打开 PowerShell。把占位符换成团队分配的值。Base URL 写到版本目录，客户端会追加 `/embeddings`、`/chat/completions` 或 `/rerank`。远端服务使用 HTTPS。将服务端环境配置在个人电脑或团队部署环境，凭据不入库。

```powershell
function Read-PolicySecret([string]$label) {
    [System.Net.NetworkCredential]::new('',(Read-Host $label -AsSecureString)).Password
}
$env:POLICY_QDRANT_URL = 'https://<团队向量库>'
$env:POLICY_QDRANT_COLLECTION = 's103_policy_v2'
$env:POLICY_QDRANT_API_KEY = Read-PolicySecret 'Qdrant 只读密钥'
$env:POLICY_EMBEDDING_BASE_URL = 'https://<嵌入服务>/v1'
$env:POLICY_EMBEDDING_MODEL = '<团队统一的向量模型>'
$env:POLICY_EMBEDDING_API_KEY = Read-PolicySecret 'Embedding 密钥'
$env:POLICY_CHAT_BASE_URL = 'https://<对话服务>/v1'
$env:POLICY_CHAT_MODEL = '<对话模型>'
$env:POLICY_CHAT_API_KEY = Read-PolicySecret '对话密钥'
```

- 两个服务可用不同地址、密钥和模型。嵌入模型如需专用前缀，分别设置 `POLICY_EMBEDDING_QUERY_PREFIX`、`POLICY_EMBEDDING_DOCUMENT_PREFIX`，保留词尾空格。建库和查询使用相同设置。更换模型、版本或维度时切换集合，验证后再更新部署配置。
- 可选重排服务使用 `POLICY_RERANK_BASE_URL`、`POLICY_RERANK_MODEL`、`POLICY_RERANK_API_KEY`。约定 POST /rerank 接受 model、query、documents、top_n，按相关度返回 results[].index。错误、超时、重复或越界编号均回退至 RRF。本轮基线关闭该服务。
- 聊天服务可选。金额试算由服务端直接返回，只有条款解释使用对话模型。兼容端点需支持结构化输出或 JSON 对象。接口超时或内容未通过校验时展示审核原文和规则试算。只有日常服务收到用户问题，发布命令只向 Embedding 服务发送审核资料。请勿在问题中输入账号或个人信息。

### 3.2　资料发布（全量重建）

由知识库维护者在独立终端执行。使用 Qdrant 1.x 实测，集合使用命名向量 `semantic` 和稀疏向量 `bm25`，开启 IDF。管理员为本模块分配独立集合名和写入密钥。

发布采用**全量重建 + 别名切换**，不再做增量补齐：每次把 25 个片段全部写入暂存集合 `<别名前缀>__<UTC 时间戳>_<随机串>`，按条款清单逐条核对 ID、摘要、数量与结构，通过后用一个请求把别名 `<集合名>` 原子指向新集合；校验不通过则丢弃暂存集合并保留线上别名，现有知识库不受影响。因此条款撤下、换版或 Embedding 模型/维度切换都不会残留旧片段，调用方配置的集合名也不必改。

以下命令在仓库根目录执行，需先按第 1 节打包后端，JAR 版本以 `backend/pom.xml` 为准。命令只输出统计 JSON，不监听 Web 端口。

```powershell
$jar = 'backend/target/flight-delay-insurance-0.1.0-SNAPSHOT.jar'
$common = @('--spring.main.web-application-type=none','--spring.main.banner-mode=off','--logging.level.root=WARN')
java -jar $jar @common --policy.rag.command=status
java -jar $jar @common --policy.rag.command=rebuild            # 预演：只打印计划，不写库
```

预演不访问 Qdrant，输出的 `stagingCollection` 仅为示例，实际发布会生成新的随机名称，`total` 是待写入片段数。确认无误后加写密钥执行实际重建。

```powershell
$env:POLICY_QDRANT_WRITE_KEY = Read-PolicySecret '本集合发布密钥'
try {
    java -jar $jar @common --policy.rag.command=rebuild --policy.rag.apply=true
} finally {
    Remove-Item Env:POLICY_QDRANT_WRITE_KEY
}
java -jar $jar @common --policy.rag.command=status
java -jar $jar @common --policy.rag.command=verify
```

重建报告的关键字段：`written`（实际写入点数）、`expectedChunks`/`writtenChunks`/`missingChunks`/`digestMismatches`/`chunksComplete`（片段完整性）、`switched`（是否已切换别名）、`activeCollection`（切换后对外生效的物理集合）、`previousCollection`（切换前的物理集合，保留备查）。

`status` 输出集合是否存在、`alias`（配置的集合名是否为别名）、`activeCollection`、向量维度、距离类型、稀疏向量、片段数、索引是否齐全，以及按当前模型指纹全量核对的结果：`expectedChunks`（条款清单应有多少片段）、`currentProfileChunks`、`staleChunks`（旧指纹残留）、`unexpectedChunks`（清单之外）、`missingChunks` 与 `missingIds`、`digestMismatches`、`chunksComplete`，未就绪时给出原因与下一步命令。`verify` 同样按 ID 与摘要逐条核对片段完整性，再跑四条固定检索，每条都要求命中指定条款（`STD-1.0-3`、`STD-1.0-4`、`STD-1.0-2`，mixed 用例要求同时命中 `CN-03` 与 `STD-1.0-3`），不满足即非零退出。

首次发布可直接执行 `rebuild`。`init` 为可选步骤，名称未占用时会创建空物理集合及对应别名，用于在正式重建前把集合结构（命名向量 `semantic`、稀疏向量 `bm25`、`m=16`/`ef_construct=128`、五个关键词索引与一个整数索引）先建出来并核对距离类型必须是 `Cosine`、稀疏向量必须是 `idf`；已有别名时 `init` 不覆盖线上集合。`init` 只使用只读密钥检查，创建与写入需要 `POLICY_QDRANT_WRITE_KEY`。集合不存在且未配置写密钥时会停止，不会降级到公开集合。各命令缺配置时会直接列出缺少的键名。

`verify` 会输出每条命中的 `similarity` 与 `lexical`，换用真实向量模型后先看这两列再定阈值：`POLICY_RAG_MIN_SIMILARITY`（缺省 0.78）是单条证据的准入门槛，`POLICY_RAG_STRONG_SIMILARITY`（缺省 0.90）是无主题命中时仍需强证据的门槛，两者都只读环境变量，改完重启即可，不必重新编译。`status` 会回显当前阈值与 `missingConfig` 清单。

同一别名一次只安排一个发布任务。创建遇到同名冲突时直接退出，不删除其他任务的集合。进程中断可能留下暂存集合，不能仅凭名称前缀清理。发布前记录当前物理集合、应用版本、审核清单版本与 Embedding 模型、维度及前缀配置。程序会在切换前复查别名，不能替代跨进程发布锁。

| 场景 | 操作 |
|---|---|
| 配置名已是物理集合 | `rebuild` 和兼容命令 `sync` 会停止并保留旧集合。只在发布端将 `POLICY_QDRANT_COLLECTION` 改为未占用的新别名，例如 `policy_terms_live`，执行全量重建、`status` 和 `verify`。通过后再让应用使用新别名并重启。回滚时恢复原物理集合名与配套版本。 |
| 条款换版或 Embedding 模型、维度、前缀发生变化 | 建议用新别名和新版配置先重建并验证，再一起切换应用配置与条款清单，避免旧实例使用不兼容的向量。 |
| 创建失败或校验失败 | 未发起切换时，只自动清理已确认创建、未被别名引用的失败集合。创建结果不明、索引创建失败或无法确认引用时，先核对集合列表与别名再人工处理。 |
| 切换超时、报错或回读不一致 | 停止后续发布，保留新旧集合。用 `GET /aliases` 核对稳定别名与报错中的新旧集合名，确认请求已结束、指向稳定后，再决定继续验证或回滚。 |
| 已有别名回滚 | 暂停问答流量，核实旧集合仍可用。使用一次 `POST /collections/aliases` 提交 `delete_alias` 和指向 `previousCollection` 的 `create_alias`。恢复配套应用版本、审核清单与 Embedding 配置并重启。核对 `status` 的 `activeCollection`、指纹及 `ready`，通过 `verify` 后恢复流量。 |

旧集合由维护者在确认没有别名或应用直接引用、回滚窗口结束后手工清理。每个产品的已签发版本连同审核参数保留在 [clauses.json](../../docs/ai/clauses.json)。详见[检索、版本和评测说明](../../docs/ai/rag-sources.md)。

### 3.3　预览与测试

配置完成后执行 `python scripts/policy/lab.py`。在投保页选 AA9901，提问“最晚什么时候能投保”，再切换 AA9902 核对次日截止时刻。提问“取消和延误能叠加吗”展开第 4 条和第 3 条。提问“中国规定和标准版延误门槛有何不同”分别检查公开资料和合同条款。共享库模式使用课程标准版 v1.0 示例，个人保单入口只在已授权的隔离库可用。

```powershell
# 单元测试，无需数据库、模型或向量库
python -m unittest discover -s scripts/policy -p "test_*.py"
Push-Location backend
.\mvnw.cmd "-Dtest=PolicyRagTest,PolicyRagAskControllerTest" test
Pop-Location
Push-Location frontend
npm.cmd install --no-save --ignore-scripts playwright-core@1.66.0
node --test tests/policy.test.cjs
Pop-Location

# 先完成资料发布。以下两条命令会请求向量服务，启用对话时也会请求模型
python scripts/policy/rag_verify.py --output rag-check.json
java -jar backend/target/flight-delay-insurance-0.1.0-SNAPSHOT.jar --spring.main.web-application-type=none --spring.main.banner-mode=off --logging.level.root=WARN --policy.rag.command=benchmark --policy.rag.output=retrieval-results.json
```

前端测试需先构建页面。默认使用 Edge，也可通过 `CHROME_PATH` 指定浏览器。问答回归使用同一 JAR 在独立的 18084 进程内启动兼容 `/ask` 接口，运行前结束当前预览进程。检索对比实验通过非 Web 命令行直接执行，每种方法各预热 1 次，24 个问题轮换顺序执行 3 轮，共 216 次检索，关闭重排和生成。模型计费按所配置的服务执行。

兼容接口仅在独立的 `rag-acceptance` profile 下注册，且需要显式设置 `--policy.rag.ask-api=true --server.address=127.0.0.1`（也支持 IPv6 回环地址）。验收脚本会自动设置。未指定监听地址或绑定非回环地址时，验收进程拒绝启动。业务、投保演示与只读预览 profile 下始终关闭此接口。正式业务通过已鉴权的 `/api/policy-questions` 使用进程内问答，请勿将验收进程接入对外网关。

如需复现 CPU 组，在实验环境配置 Python、numpy、onnxruntime、tokenizers，并将 `E5_BENCH_DIR` 指向包含 `tokenizer.json` 和 `model_qint8_avx512_vnni.onnx` 的 multilingual-e5-small 模型目录。单独运行 `python scripts/policy/rag/e5_bench.py`。此适配器仅用于实验，监听本机 18086。设置如下变量后，在独立的本机 Qdrant 测试集合中按 3.2 发布。回环接口允许 HTTP。使用无认证的本地服务时清除对应的云端密钥，避免混用。

```powershell
$env:POLICY_EMBEDDING_BASE_URL = 'http://127.0.0.1:18086/v1'
$env:POLICY_EMBEDDING_MODEL = 'multilingual-e5-small'
$env:POLICY_EMBEDDING_QUERY_PREFIX = 'query: '
$env:POLICY_EMBEDDING_DOCUMENT_PREFIX = 'passage: '
$env:POLICY_QDRANT_URL = 'http://127.0.0.1:6333'
$env:POLICY_QDRANT_COLLECTION = 's103_review_2'
```

### 3.4　精算分析 Agent

自然语言入口 `POST /api/analytics/agent/queries` 只在 `business` 配置注册，默认仅保险公司管理员可调用。模型只拿到六个只读工具的 JSON Schema，参数由服务端收敛后交给固定 SQL 模板，单次最多 3 次工具调用、2 个并发。分工是：数据库提供可信数据，后端负责业务规则与确定性计算（参数校验、SQL 模板、`facts` 指标格式化），模型负责理解、分析和解释。`facts` 里的数字全部由服务端生成；模型的 `answer` 原样返回，后端不再解析其中数字、也不按分句删除，约束交给 System Prompt（只能依据工具数据引用真实数值、可做派生比较、禁止编造与无依据的因果归因）。前端把 `facts` 显示为“数据库统计结果”、把 `answer` 显示为“AI 分析”，并固定附一句“AI 分析仅供参考，具体数据以数据库统计结果为准。”结算类结果若模型没写“模拟资金流水”，由服务端补一句固定披露。

```powershell
$env:AGENT_LLM_BASE_URL = 'https://<对话服务>/v1'
$env:AGENT_LLM_MODEL = '<对话模型>'
$env:AGENT_LLM_API_KEY = Read-PolicySecret '分析模型密钥'
# 可选：超时毫秒、单次工具调用上限（1 至 5）、温度、可访问角色（ADMIN / OPS）
$env:AGENT_LLM_TIMEOUT_MS = '20000'
$env:AGENT_MAX_TOOL_CALLS = '3'
$env:AGENT_LLM_TEMPERATURE = '0'
$env:AGENT_ROLES = 'ADMIN'
```

工具模板要在真实从库上确认列名与单位，配置 `ANALYTICS_DB_URL`、`ANALYTICS_DB_USERNAME`、`ANALYTICS_DB_PASSWORD` 后执行 `.\mvnw.cmd -Dtest=AnalyticsToolsIT test`，它会按最近一周跑完六个模板并打印行数、水位与告警；未配置数据库时该用例自动跳过。

未配置或从库未就绪时接口返回 503，前端自动回退到 `POST /api/analytics/agent/tools` 的手动工具选择。前端在“统计工具”里显式选定工具时直接调用受控接口，只有“根据问题匹配统计”才交给模型；模型超时（504）或不可用（502/503）同样降级到受控接口。模型没给出分析时后端保留 `facts` 并在 `warnings` 中记一条“模型未给出分析，仅返回数据库统计结果”。启动日志会打印“条款检索就绪”或“条款检索未就绪”，也可用 `GET /api/policy-questions/status`（管理员）随时核对集合、维度、片段与模型配置；加 `?refresh=true` 跳过 60 秒缓存。

## 4　共享库小样本投保

[小样本脚本](shared_check.py)和 [Spring 集成用例](../../backend/src/test/java/com/flightdelayinsurance/module/policy/demo/PolicySharedIT.java)沿用第 1 节的远端连接和第 3 节的问答配置。运行前核对目标库名、服务配置和航班运控的模拟航班。直接执行脚本只生成 DDL。

### 4.1　复核已经签发的两张测试保单

团队库已保留本轮六张专用表及两张保单。[只读对账 SQL](../../sql/policy/shared-reconcile.sql)可直接查表标记、每张保单对应的保费流水和最终余额。[本轮结果](../../docs/sql-evidence/policy/integration/shared-check.json)中的 `initialRun`、`replay`、`readOnlyReconciliation` 分别记录首次签发、原请求号复核和独立对账。

要再走一次投保接口，使用新的本地输出目录，在仓库根目录执行以下命令。

```powershell
$env:POLICY_SMOKE_DB = '<已确认的共享库名>'
python scripts/policy/shared_check.py --replay
```

脚本先核对表标记、两个旅客和产品。起始状态必须是两张保单、两笔流水、钱包余额 460.00 元和 0.00 元、准备金 100040.00 元。复核会发起投保请求，先检验零余额，再复用原请求号查回第一张保单，换请求号验证重复投保，最后用第二张保单的原请求号并发请求三次。五道问答使用第一张保单的实际 policyId。结果写入 `POLICY_LAB_HOME/evidence/shared-replay.json`。已有文件会保留。

### 4.2　首次建表和签发

以下命令仅用于尚无 `s103_test_` 表或同前缀触发器的授权环境。当前团队库已完成这一步。

```powershell
python scripts/policy/shared_check.py
$env:POLICY_SMOKE_DB = '<已确认的共享库名>'
python scripts/policy/shared_check.py --prepare
python scripts/policy/shared_check.py --run
```

1. 第一个可用出发日的 AA9901 和 AA9902 用于投保，AA9903 用于核实取消状态。公共航班和机场表只读。脚本核对数据库、TLS 和测试表名前缀，遇到已有对象会停止。
2. 从[投保 DDL](../../sql/schema/policy.sql)和演示数据生成旅客、产品、保单、准备金、钱包及流水六张表。表名和约束名加 `s103_test_`，表注释为 `S1-03_SMALL_CHECK`。保单外键引用公共 flight_identity。共享库脚本跳过正式 DDL 中的触发器。
3. `--run` 仅用于空保单、空流水和初始余额。Spring 测试借助 MockMvc 调用投保和问答控制器，第二位旅客的零余额用例直接走服务层。测试数据源替换六张表的标识符，保留 Mapper 参数绑定和事务逻辑。
4. 零余额及流水写入后模拟中断均应恢复原余额。随后在第一班投保，换请求号重复投保应返回 409。第二班并发提交三份相同请求，预期只新增一张保单和一笔流水。
5. 逐单核对币种、保费和准备金归属，查询首张保单并检查签发快照。五道问答覆盖 119 与 120 分钟、计划状态、双条引用及拒答。全部通过后写入 `POLICY_LAB_HOME/evidence/shared-check.json`。若签发后对账中断，先用第 4.1 节的 SQL 核对现场，两单齐全后用 `--replay` 复核。

## 5　独立环境的扩展实验

下列完整联调使用原始表名和两日种子。锁观察、故障触发器及性能造数仅在指定的独立环境进行。共享库的小样本验证按第 4 节执行。

1. 数据库负责人确认专用隔离库、账户、TLS、写入时段与权限。仅在该空库内按顺序部署 [航班表](../../sql/schema/flight.sql)、[模拟准备金](../../sql/policy/demo/reserve.sql)、[旅客和投保三表及触发器](../../sql/schema/policy.sql)、[模拟钱包、流水及产品](../../sql/policy/demo/sample.sql)。模拟钱包的表注释为 `S1-03_ISOLATED`，正式资金表不使用此标志。
2. 在隔离库中用 [航班联调种子脚本](../../sql/seed/flight-policy-fixtures.sql) 准备航班。演示需要一天，完整并发回归需要两天。示例在已选中隔离库的 mysql 客户端中从仓库根目录执行。

```sql
SET @s102_fixture_date = DATE_ADD(UTC_DATE(), INTERVAL 14 DAY);
SOURCE sql/seed/flight-policy-fixtures.sql
SET @s102_fixture_date = DATE_ADD(UTC_DATE(), INTERVAL 15 DAY);
SOURCE sql/seed/flight-policy-fixtures.sql
```

3. 在新的终端用第 1 节的配置连接该隔离库，再将 `POLICY_TEST_DB` 设为数据库负责人确认的精确库名。写入入口同时检查显式模式、JDBC 库名、服务端 DATABASE() 与隔离钱包标志。缺少任一条件都会停止。脚本不自动初始化或重置数据。
4. 下列场景分开执行，先确认环境和权限。每次完整回归或性能实验需使用干净的隔离数据，已有保单或流水时退出。

|场景|命令|作用范围|
|---|---|---|
|交互投保|`python scripts/policy/lab.py --demo`|启动隔离库业务接口、问答和演示旅客，写入实际测试保单与保费流水|
|隔离库对账|`python scripts/policy/inspect_demo.py`|只读查询当前指定库的保单、流水、钱包和准备金|
|业务回归|`python scripts/policy/verify.py --integration`|两日种子按日期、航线、状态匹配 ID，运行 RC/RR、行锁、投保、回滚、并发。如已配置检索服务，同时核验保单问答。需允许读取相应锁等待记录，并在隔离库创建和移除故障触发器|
|索引实验|`python scripts/policy/verify.py --performance`|仅在专用性能隔离库中写入[3 万张模拟历史保单](../../sql/policy/demo/scale.sql)及测试行程，运行执行计划和交替计时|

写入实验结果保存在 `POLICY_LAB_HOME/evidence` 下，不覆盖已归档的实测记录。跨模块验收还需联调正式资金接口、登录身份和理赔使用的保单快照。
