# 后端回归与交接

从仓库根目录执行命令。业务服务使用 Java 21 及 Maven Wrapper，验收脚本使用 Python 3 标准库。浏览器前端、模型服务与问答评测各自独立运行。接口字段见[联调手册](../../docs/design/backend.md)，验证数据见[验收记录](../../docs/sql-evidence/backend.md)。

## 1. 准备独立测试库

按[启动说明](../../docs/design/backend.md)建表，主从数据源分别授权。以下种子和验收脚本会创建模拟交易，限专用隔离库。共享库已有的六张投保专表继续由原脚本使用。

1. 在已核对的空测试库执行 [backend-isolated.sql](../../sql/seed/backend-isolated.sql)。脚本创建隔离标记，写入 2 位旅客、钱包、准备金和 2 款测试产品，另附 8 条统计用人工样本。这些样本模拟 BTS 语义，不能并入真实数据集。第二款产品专门用于测试准备金不足。
2. 为本机进程设置 `TEST_TRAVELLER`、`TEST_ANOTHER`、`TEST_OPS`、`TEST_INSURER`，分别是两个旅客、运控和保险管理员的独立口令。建议使用安全输入或临时随机值。运行 `python scripts/backend/create_accounts.py` 生成带独立盐的账号 INSERT，由测试库管理员在同一隔离库执行。不要将口令、摘要或账户文件提交仓库。
3. 配置主库及只读副本，`BACKEND_TEST_DB` 填入实际隔离库名。服务还会核对 `SELECT DATABASE()` 和 `backend_isolated_marker`。默认 `BACKEND_HEARTBEAT=auto` 在分析连接配置齐全时启动心跳，保持 `BACKEND_COMPENSATE=false`，启动业务服务并等待复制追平。读取接口验证期间关闭自动补偿，避免其他进程抢先处理故障用例。
4. 在本机启动 `python scripts/backend/start.py --build`。另一个终端设置相同的四个测试口令和 `BUSINESS_TEST_BASE=http://127.0.0.1:8080/api`、`BUSINESS_TEST_CONFIRM=isolated-backend`。执行下列命令。每次使用新班次和请求号，保留结果作为对账记录。多次重复时先查测试准备金余额。

```sh
python scripts/backend/verify.py
python scripts/backend/analytics_check.py
python scripts/backend/edge_cases.py
python scripts/backend/pressure.py
```

| 脚本 | 验收依据 |
| --- | --- |
| verify | 401 / 403 / 404、投保与申诉防重、119 和 120 分钟边界、同一保单的两条流水、申诉重开及核准待付 |
| analytics_check | BTS 历史事实写保护、游标篡改、6 个工具的样本与权限、100 行和 3 次调用上限 |
| edge_cases | 截止时刻、产品上下架、旧单取消金额、改降、保障到期、并发运控版本冲突 |
| pressure | 32 路同键请求，登记响应耗时，核对一个保单号、一次扣款、一笔保费 |

## 2. 补充验证

资金异常演练在独占隔离库由测试人员执行。对指定测试单的 `insurance_claim` 设置临时 BEFORE UPDATE 触发器，仅在该单状态将变为 PAID 时发出 `SIGNAL SQLSTATE '45000'`。单独完成 DDL 后才发送运控事件。核对保费已收、理赔为 APPROVED、钱包与准备金等于付款前余额、PAYOUT 数为 0。仅撤销本次演练建立的触发器，再并发调用同一案件付款接口，检查唯一流水、入账和案件时间。DDL 会隐式提交，不能与业务事务混用。详见[实测](../../docs/sql-evidence/backend.md)。

跑批量试验时，按[取样 SQL](../../docs/sql-evidence/backend.md)导出 10,000 行无表头制表符分隔数据。运行 `python scripts/backend/batch_compare.py sample.tsv` 生成 SQL，再用同一个隔离库客户端会话执行整个输出。数据只进入会话临时表。输出列依次是轮次、批大小、毫秒、行数及 ID 校验和。

## 3. 交给其他成员

- 前端按[三类角色流程](../../docs/design/backend.md)接入登录、投保、审核和明细页。申请超时后保留原 Idempotency-Key。运控返回 pending 时保留事件编号。
- AI 调用 `POST /api/analytics/agent/tools`，用工具名和参数获取授权数据。条款问答继续使用 `POST /api/policy-questions`。模型无权传入任意 SQL、旅客号或赔款金额。
- 测试人员按保单号运行[跨表核查](../../sql/ops/backend-reconcile.sql)，分别归档运控版本、案件、保费、赔款和账户余额。主从状态由具有运维权限的账号留存，分析账号保持最小授权。
