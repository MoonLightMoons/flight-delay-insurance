# 数据库脚本交付清单

仅对应评分标准材料清单第 2 项：**建库建表脚本、索引脚本、数据生成脚本、核心统计 SQL**。只整理仓库已有内容，未新增数据库脚本。

## 1. 建库建表脚本

| 材料 | 仓库路径 | 说明 |
| --- | --- | --- |
| 独立建库脚本 | [sql/schema/00-database.sql](../sql/schema/00-database.sql) | 创建 `flight_delay_insurance` 库（utf8mb4 / utf8mb4_0900_ai_ci）并切换当前库；不创建账号、不保存口令 |
| 授权与初始化顺序 | [docs/database/environment.md](database/environment.md) | 包含授权示例，以及按 `SOURCE` 执行各模块脚本的顺序 |
| 15 张核心业务表 | [sql/schema/flight.sql](../sql/schema/flight.sql)、[reserve.sql](../sql/schema/reserve.sql)、[policy.sql](../sql/schema/policy.sql)、[claim.sql](../sql/schema/claim.sql)、[finance.sql](../sql/schema/finance.sql) | 含主键、外键、唯一、CHECK、分区、保单快照保护触发器 `bu_policy_guard` |
| 5 张后端扩展表 | [sql/schema/backend.sql](../sql/schema/backend.sql) | `app_user`、`app_session`、`flight_plan_utc`、`claim_dispatch`、`account_checkpoint` |
| 4 张分析表与 10 个视图 | [analytics.sql](../sql/schema/analytics.sql)、[analytics-rollup.sql](../sql/schema/analytics-rollup.sql)、[analytics-weather.sql](../sql/schema/analytics-weather.sql)、[analytics-settlement-product.sql](../sql/schema/analytics-settlement-product.sql)、[analytics-settlement-product-daily.sql](../sql/schema/analytics-settlement-product-daily.sql) | 分析水位/汇总表、产品结算日汇总触发器 `ai_fund_product_daily` 与只读分析视图 |
| 对象基线 | [README.md](../README.md)、[docs/design/common.md](design/common.md) | 团队库现状为 24 张表、10 个视图；共享开发库已存在，**不要重复初始化** |

## 2. 索引脚本

| 材料 | 仓库路径 | 说明 |
| --- | --- | --- |
| 建表内嵌索引 | [flight.sql](../sql/schema/flight.sql)、[policy.sql](../sql/schema/policy.sql)、[claim.sql](../sql/schema/claim.sql)、[finance.sql](../sql/schema/finance.sql)、[backend.sql](../sql/schema/backend.sql) | 航线、航班号、保单排序、理赔/申诉队列、资金对账等索引与唯一键均写在表定义中 |
| 索引汇总脚本 | [sql/schema/indexes.sql](../sql/schema/indexes.sql) | 集中声明 33 条显式二级/唯一索引及业务依据，按 `information_schema` 判断缺失才创建，可重复执行；末尾输出索引清单核验 |
| 既有库在线补建 | [sql/schema/list-indexes.sql](../sql/schema/list-indexes.sql) | 补齐 `idx_flight_number_date`、`idx_policy_created`、`idx_policy_status_created` |
| 索引实验与执行计划 | [four-query-plans.sql](../sql/optimization/four-query-plans.sql)、[flight-bts-route-explain.sql](../sql/optimization/flight-bts-route-explain.sql)、[backend-route.sql](../sql/optimization/backend-route.sql)、[backend-expiry.sql](../sql/optimization/backend-expiry.sql) | 索引优化前后 `EXPLAIN` / `EXPLAIN ANALYZE` 与对照脚本 |
| 说明文档 | [sql/README.md](../sql/README.md) | 目录分工与执行规范；索引同时保留在建表语句中，并汇总到 `sql/schema/indexes.sql` |

## 3. 数据生成脚本

| 材料 | 仓库路径 | 说明 |
| --- | --- | --- |
| BTS 下载与清洗 | [scripts/bts/prepare.py](../scripts/bts/prepare.py)、[scripts/bts/stage_sql.py](../scripts/bts/stage_sql.py)、[test_prepare.py](../scripts/bts/test_prepare.py)、[test_stage_sql.py](../scripts/bts/test_stage_sql.py) | 2024-01 至 2025-12 月包下载、校验、清洗 TSV 并生成暂存 SQL |
| 导入 SQL | [flight-bts-stage.sql](../sql/import/flight-bts-stage.sql)、[flight-bts-merge.sql](../sql/import/flight-bts-merge.sql)、[airport-time-zones.sql](../sql/import/airport-time-zones.sql) | 暂存表、合并入库与机场时区补齐 |
| 导入核验 | [flight-bts-verify.sql](../sql/ops/flight-bts-verify.sql)、[docs/data/bts-source.md](data/bts-source.md) | 逐月对账与来源口径；实测入库 14,080,679 条 BTS 航班 |
| 业务仿真 | [Simulate.java](../scripts/simulation/Simulate.java)、[batch.sql](../scripts/simulation/batch.sql)、[Migrate.java](../scripts/simulation/Migrate.java)、[README.md](../scripts/simulation/README.md) | 基于 BTS 抽样生成 50 万保单、理赔、申诉与资金流水，支持持久化迁移与核对 |
| 小样本与性能样本 | [flight-policy-fixtures.sql](../sql/seed/flight-policy-fixtures.sql)、[backend-isolated.sql](../sql/seed/backend-isolated.sql)、[demo/reserve.sql](../sql/policy/demo/reserve.sql)、[sample.sql](../sql/policy/demo/sample.sql)、[scale.sql](../sql/policy/demo/scale.sql) | 投保联调航班、隔离测试种子、演示与性能样本 |
| 清算回归脚本 | [verify_settlement.py](../scripts/verify_settlement.py) | 会话临时表验证约束、事务回滚与账务结果 |

## 4. 核心统计 SQL

仓库没有单独的“核心统计 SQL 汇总文件”，现有内容分布在已有脚本、视图和后端查询模板中：

| 类型 | 仓库路径 | 说明 |
| --- | --- | --- |
| 数据规模与导入核验 | [flight-bts-verify.sql](../sql/ops/flight-bts-verify.sql) | 逐月计数、标识与事实一致性、表空间统计 |
| 业务对账 | [backend-reconcile.sql](../sql/ops/backend-reconcile.sql)、[shared-reconcile.sql](../sql/policy/shared-reconcile.sql)、[check.sql](../sql/policy/check.sql) | 保单、案件、保费/赔款流水与钱包余额一致性检查 |
| 结算与更正统计 | [settlement-period-check.sql](../sql/optimization/settlement-period-check.sql)、[claim-corrections-check.sql](../sql/optimization/claim-corrections-check.sql) | 日/月/产品结算对比、更正案件核验 |
| 查询与优化统计 | [four-query-plans.sql](../sql/optimization/four-query-plans.sql)、[flight-bts-route-explain.sql](../sql/optimization/flight-bts-route-explain.sql)、[backend-route.sql](../sql/optimization/backend-route.sql) | 理赔计数、保单分页、产品赔付比、航班号与航线查询 |
| 分析视图 | [analytics.sql](../sql/schema/analytics.sql)、[analytics-rollup.sql](../sql/schema/analytics-rollup.sql)、[analytics-weather.sql](../sql/schema/analytics-weather.sql)、[analytics-settlement-product.sql](../sql/schema/analytics-settlement-product.sql)、[analytics-settlement-product-daily.sql](../sql/schema/analytics-settlement-product-daily.sql) | 航班、归因、结算、汇总与天气只读视图 |
| 后端查询模板 | [ReportSql.java](../backend/src/main/java/com/flightdelayinsurance/module/analytics/ReportSql.java)、[RollupSql.java](../backend/src/main/java/com/flightdelayinsurance/module/analytics/RollupSql.java) | 准点率、航线延误、归因、天气与结算比统计查询 |
| 口径与实测 | [docs/design/analytics.md](design/analytics.md)、[two-year-analytics.md](sql-evidence/two-year-analytics.md)、[reporting-reconciliation.md](sql-evidence/reporting-reconciliation.md) | 指标口径、统计结果与性能记录 |

## 5. 本项交付缺口

- **建库脚本**：已补 [sql/schema/00-database.sql](../sql/schema/00-database.sql)。
- **索引脚本**：已补 [sql/schema/indexes.sql](../sql/schema/indexes.sql)，覆盖显式索引的幂等补建与清单核验。
- **数据生成**：真实 BTS 下载清洗/仿真主程序为 Python/Java 文件，不在纯 SQL 包中；SQL 包只含导入、种子、演示与 `batch.sql`。
- **核心统计 SQL**：统计与对账 SQL 仍分散在视图、`sql/ops`、`sql/optimization`、`sql/policy` 和后端模板中，没有单一“核心统计 SQL”汇总文件。
