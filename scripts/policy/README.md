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

预览连接池设为只读。页面仅访问健康检查和航班接口，按标准版提前 120 分钟展示截止时间。AA9903 已取消，保留在核验结果中。此配置不加载演示旅客、钱包及投保写接口。

## 3　独立回归测试

```powershell
python -m unittest discover -s scripts/policy -p "test_*.py"
python scripts/policy/rag_verify.py --output rag-review.json
Push-Location frontend
npm.cmd install --no-save --ignore-scripts playwright-core@1.66.0
node --test tests/policy.test.cjs
Pop-Location
```

- 浏览器用例打开已构建的前端并替换外部 HTTP 响应，覆盖行程撤下、空列表、跨时区截止和只读模式。默认使用 Edge，也可通过 `CHROME_PATH` 指定浏览器可执行文件。
- 问答回归使用 25 个片段和 [35 条固定问句](rag/cases.json)。未配置模型时使用审核条款和确定性计算。需要本地 Qwen 对照实验时，在 Windows x64 上执行下列准备操作。模型文件约 491 MB，可用 `POLICY_MODEL_DIR` 指定目录。

```powershell
Push-Location scripts/policy/rag
npm.cmd ci --ignore-scripts --omit=optional --no-audit --no-fund
python fetch_model.py
Pop-Location
python scripts/policy/rag_verify.py --output rag-model-review.json
```

## 4　S1-05 分配隔离库后执行

**截至 2026-12-16，S1-03 尚未取得指定的隔离库。** 以下内容供数据库负责人和投保模块联调使用。共享库仅执行第 2 节的只读核对。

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
|业务回归|`python scripts/policy/verify.py --integration`|两日种子按日期、航线、状态匹配 ID，运行 RC/RR、行锁、投保、回滚、并发和保单问答。需允许读取相应锁等待记录，并在隔离库创建和移除故障触发器|
|索引实验|`python scripts/policy/verify.py --performance`|仅在专用性能隔离库中写入[3 万张模拟历史保单](../../sql/policy/demo/scale.sql)及测试行程，运行执行计划和交替计时|

写入实验结果保存在 `POLICY_LAB_HOME/evidence` 下，不覆盖已归档的实测记录。跨模块验收还需 S1-05 的正式资金接口、S1-01 的登录身份和 S1-04 的保单快照联调。
