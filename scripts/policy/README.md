# S1-03 运行与核验

[投保设计](../../docs/design/policy.md) · [条款与评测](../../docs/ai/rag-sources.md) · [复测记录](../../docs/sql-evidence/policy/README.md)

## 1　配置与构建

在仓库根目录操作。需要 JDK 21 或兼容版本、Node 24、npm、Python 3.10+ 和支持 TLS 的 MySQL 8 命令行**客户端**。数据库使用团队远端 MySQL。脚本不安装或启动数据库服务，也不建库、创建用户或授予权限。

由 S1-05 私下提供连接参数。以下 PowerShell 示例的占位符需换成团队配置，密码从当前会话的安全输入读取。客户端使用可信 CA 文件，Java 使用 JDK 信任库。若组织使用私有 CA，需同时配置 JVM 信任库。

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

航班取自 S1-02 的[公共表](../../sql/schema/flight.sql)与[联调种子](../../sql/seed/flight-policy-fixtures.sql)。团队库已有样本时直接读取，成员无需执行初始化 SQL。

```powershell
python scripts/policy/verify.py
python scripts/policy/lab.py
```

第一条命令核对 MySQL 版本、TLS 会话和未来日期的 AA9901、AA9902、AA9903。第二条启动 `policy-preview` 和前端，访问 [投保页面](http://127.0.0.1:18083/policies)。加 `--no-browser` 可关闭自动打开页面，加 `--check` 仅做只读检查。终端按回车结束。

预览连接池设为只读。默认访问健康检查和航班接口，按标准版提前 120 分钟展示截止时间。按第 3 节配置检索服务后可发起只读问答。AA9903 已取消，保留在核验结果中。此配置不加载演示旅客、钱包及投保写接口。

## 3　接入条款知识库

日常运行只需 Node 20.19+、团队 Qdrant 和 OpenAI 兼容的 Embedding 服务。聊天、Embedding、重排分别配置，密钥仅从当前进程环境读取。前端不会收到模型密钥或向量库密钥。保留原来的数据库配置即可。未配置条款服务时仍能查航班，隔离库仍可投保和查保单。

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
- 聊天服务可选。兼容端点需支持结构化输出或 JSON 对象。接口超时或内容未通过校验时展示审核原文和规则试算。只有日常服务收到用户问题，发布命令只向 Embedding 服务发送审核资料。请勿在问题中输入账号或个人信息。

### 3.2　资料发布

由知识库维护者在独立终端执行。使用 Qdrant 1.20.4 实测，集合使用命名向量 `semantic` 和稀疏向量 `bm25`，开启 IDF。管理员为本模块分配独立集合和写入密钥。脚本只向目标集合新增或更新片段，不清空旧集合。默认模式仅报告差异。

```powershell
node scripts/policy/rag/sync.mjs
$env:POLICY_QDRANT_WRITE_KEY = Read-PolicySecret '本集合发布密钥'
try {
    node scripts/policy/rag/sync.mjs --apply
} finally {
    Remove-Item Env:POLICY_QDRANT_WRITE_KEY
}
node scripts/policy/rag/sync.mjs
```

首次发布 25 个片段，重复执行时 `pending=0`、`written=0`。每个产品的已签发版本连同审核参数保留在 [clauses.json](../../docs/ai/clauses.json)。换版时追加新编号及版本。详见[检索、版本和评测说明](../../docs/ai/rag-sources.md)。

### 3.3　预览与测试

配置完成后执行 `python scripts/policy/lab.py`。在投保页选 AA9901，提问“最晚什么时候能投保”，再切换 AA9902 核对次日截止时刻。提问“取消和延误能叠加吗”展开第 4 条和第 3 条。提问“中国规定和标准版延误门槛有何不同”分别检查公开资料和合同条款。共享库模式使用课程标准版 v1.0 示例，个人保单入口只在已授权的隔离库可用。

```powershell
# 单元测试，无需数据库、模型或向量库
python -m unittest discover -s scripts/policy -p "test_*.py"
node --test scripts/policy/rag/hybrid.test.mjs
Push-Location frontend
npm.cmd install --no-save --ignore-scripts playwright-core@1.66.0
node --test tests/policy.test.cjs
Pop-Location

# 先完成资料发布。以下两条命令会请求向量服务，启用对话时也会请求模型
python scripts/policy/rag_verify.py --output rag-check.json
node scripts/policy/rag/benchmark.mjs retrieval-results.json
```

前端测试需先构建页面。默认使用 Edge，也可通过 `CHROME_PATH` 指定浏览器。问答回归独占本机 18084 端口，运行前结束当前预览进程。对比实验每种方法各预热 1 次，24 个问题轮换顺序执行 3 轮，共 216 次检索，关闭重排和生成。模型计费按所配置的服务执行。

如需复现 CPU 组，在实验环境配置 Python、numpy、onnxruntime、tokenizers，并将 `E5_BENCH_DIR` 指向包含 `tokenizer.json` 和 `model_qint8_avx512_vnni.onnx` 的 multilingual-e5-small 模型目录。单独运行 `python scripts/policy/rag/e5_bench.py`。此适配器仅用于实验，监听本机 18086。设置如下变量后，在独立的本机 Qdrant 测试集合中按 3.2 发布。回环接口允许 HTTP。使用无认证的本地服务时清除对应的云端密钥，避免混用。

```powershell
$env:POLICY_EMBEDDING_BASE_URL = 'http://127.0.0.1:18086/v1'
$env:POLICY_EMBEDDING_MODEL = 'multilingual-e5-small'
$env:POLICY_EMBEDDING_QUERY_PREFIX = 'query: '
$env:POLICY_EMBEDDING_DOCUMENT_PREFIX = 'passage: '
$env:POLICY_QDRANT_URL = 'http://127.0.0.1:6333'
$env:POLICY_QDRANT_COLLECTION = 's103_review_2'
```

## 4　S1-05 分配隔离库后执行

**截至 2026-12-16，S1-03 尚未取得指定的隔离库。** 以下内容供数据库负责人和投保模块联调使用。共享库仅执行第 2 节的只读核对和第 3 节的航班预览问答。

1. S1-05 确认专用隔离库、账户、TLS、写入时段与权限。仅在该空库内按顺序部署 [S1-02 航班表](../../sql/schema/flight.sql)、[模拟准备金](../../sql/policy/demo/reserve.sql)、[旅客和投保三表及触发器](../../sql/schema/policy.sql)、[模拟钱包、流水及产品](../../sql/policy/demo/sample.sql)。模拟钱包的表注释为 `S1-03_ISOLATED`，正式资金表不使用此标志。
2. 在隔离库中用 [S1-02 种子脚本](../../sql/seed/flight-policy-fixtures.sql) 准备航班。演示需要一天，完整并发回归需要两天。示例在已选中隔离库的 mysql 客户端中从仓库根目录执行。

```sql
SET @s102_fixture_date = DATE_ADD(UTC_DATE(), INTERVAL 14 DAY);
SOURCE sql/seed/flight-policy-fixtures.sql
SET @s102_fixture_date = DATE_ADD(UTC_DATE(), INTERVAL 15 DAY);
SOURCE sql/seed/flight-policy-fixtures.sql
```

3. 在新的终端用第 1 节的配置连接该隔离库，再将 `POLICY_TEST_DB` 设为 S1-05 确认的精确库名。写入入口同时检查显式模式、JDBC 库名、服务端 DATABASE() 与隔离钱包标志。缺少任一条件都会停止。脚本不自动初始化或重置数据。
4. 下列场景分开执行，先确认环境和权限。每次完整回归或性能实验需使用干净的隔离数据，已有保单或流水时退出。

|场景|命令|作用范围|
|---|---|---|
|交互投保|`python scripts/policy/lab.py --demo`|启动隔离库业务接口、问答和演示旅客，写入实际测试保单与保费流水|
|隔离库对账|`python scripts/policy/inspect_demo.py`|只读查询当前指定库的保单、流水、钱包和准备金|
|业务回归|`python scripts/policy/verify.py --integration`|两日种子按日期、航线、状态匹配 ID，运行 RC/RR、行锁、投保、回滚、并发。如已配置检索服务，同时核验保单问答。需允许读取相应锁等待记录，并在隔离库创建和移除故障触发器|
|索引实验|`python scripts/policy/verify.py --performance`|仅在专用性能隔离库中写入[3 万张模拟历史保单](../../sql/policy/demo/scale.sql)及测试行程，运行执行计划和交替计时|

写入实验结果保存在 `POLICY_LAB_HOME/evidence` 下，不覆盖已归档的实测记录。跨模块验收还需 S1-05 的正式资金接口、S1-01 的登录身份和 S1-04 的保单快照联调。
