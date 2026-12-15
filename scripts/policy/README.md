# 运行 S1-03

[设计与接口](../../docs/design/policy.md) · [问答](../../docs/ai/rag-sources.md) · [证据](../../docs/sql-evidence/policy/README.md)

## 环境

从项目根目录操作。后端目标 Java 21，前端 Node 24、npm，Python 3.10+ 仅标准库，Windows x64 版 MySQL 8.0.45 的 bin 目录需有 mysqld.exe 和 mysql.exe。本机演示只绑定 127.0.0.1，端口 13373、18083、18084。脚本不使用现有系统 MySQL 服务。

1. 准备 S1-02 的 [航班建表脚本](https://github.com/MoonLightMoons/flight-delay-insurance/blob/72a1d89089d369c4b28562c992cbed121a196e27/sql/schema/flight.sql)。脚本默认读取仓库中的 `sql/schema/flight.sql`。如该文件尚未合入，请用环境变量 POLICY_FLIGHT_SQL 指定下载的 SQL 文件绝对路径。
2. 通过 JAVA_HOME 或 PATH 指定 Java。MySQL 安装在非默认目录时，设置 POLICY_MYSQL_BIN 指向 bin 目录。演示库和模型默认保存在用户主目录下的 .flight-delay-insurance 中，可分别用 POLICY_LAB_HOME 和 POLICY_MODEL_DIR 指定存储目录。运行目录请选全新专用目录，演示脚本会初始化一个独立实例，凭据和模型只留本机。不要指向已有 MySQL 数据目录。
3. 首次构建需要 Maven/npm 与模型下载网络。构建和下载完成后，再次启动只需运行最后一条命令。

```powershell
Push-Location backend
.\mvnw.cmd test
.\mvnw.cmd clean verify
Pop-Location
Push-Location frontend
npm.cmd ci
npm.cmd run build
Pop-Location
Push-Location scripts/policy/rag
npm.cmd ci --ignore-scripts --omit=optional --no-audit --no-fund
python fetch_model.py
Pop-Location
python scripts/policy/lab.py
```

打开 http://127.0.0.1:18083/policies 。结束时在启动窗口按回车，测试数据保留。重启创建新演示库。另开命令行运行 `python scripts/policy/inspect_demo.py` 查看当前签发记录和最近一次性能库计划。投保演示以单个模拟身份和可替换资金适配器运行。全组登录认证、真实准备金接口和读写分离由相应模块完成后接入。

## 复测

关闭演示后执行 `python scripts/policy/verify.py`。该命令在新的独立库中建表，运行性能、双会话、接口、并发、回滚、RAG 回归，并更新本模块证据目录。对照原始报告时请在单独副本内运行以保留本轮记录。计时与本机负载相关。

- [团队 DDL](../../sql/schema/policy.sql) 仅定义 3 张表和 1 个不可改写触发器。前置依赖 flight_identity 和 insurance_reserve。需具备相应建表、外键、索引和触发器权限。
- [本机资金示例](../../sql/policy/demo/reserve.sql) 与 [种子数据](../../sql/policy/demo/sample.sql) 限独立演练使用。团队隔离库应先由 S1-05 确认建表顺序和资金契约，接入正式资金表。授权必须覆盖当前读 FOR UPDATE 的锁定权限。演示账号只获得用到的读写范围。
- [性能样本](../../sql/policy/demo/scale.sql) 为 3 万条合成保单。前端 replay.json 为 BTS 2024 年 1 月 6 条记录中 FlightDate、Reporting_Airline、Flight_Number_Reporting_Airline、Origin、Dest、ArrDelay、Cancelled 的投影，空延误保留 null。来源为 [BTS 月度数据](https://transtats.bts.gov/PREZIP/)。仅用于条款回放。
- 远端联审使用团队指定 MySQL 隔离库和 SSL 连接，按公共规范注入 DB_URL、DB_USERNAME、DB_PASSWORD。本机启动器固定连接回环地址，远端不可运行含本地建库、模拟资金或故障注入的启动器。共享库发布由负责人汇总。
