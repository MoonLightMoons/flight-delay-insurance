# MySQL 技术验证材料

[第二阶段后端记录](backend.md)包含实查行数、航线索引、批次对照、投保并发、故障回滚、主从延迟与接口回归。


本目录用于集中归档各业务模块的 MySQL 技术实验记录与实证材料，作为课程验收和答辩的核心依据。所有性能数据、执行计划及恢复结果均须来自真实运行环境。

## 按验证目标查阅

- [WSLC 本地双备份恢复、主从切换、死锁、分区归档及网关验收](local-recovery.md)

- [投保高并发场景实测与优化](policy-concurrency.md)（32、64 路重试，含事务锁、优化前后 P95 和[逐轮原始数据](policy-replay.csv)）

- [结算、理赔更正、跨快照对账与分析监控](reporting-reconciliation.md)（含主从慢日志及 2、5 并发读验证）

| 验证目标 | 记录与范围 | 复现入口 |
| --- | --- | --- |
| 理赔、保单、产品结算、航班号 | [四项优化前后实测](four-query-optimizations.md) | [执行计划与对账 SQL](../../sql/optimization/four-query-plans.sql) |
| 两年检索与精算 | [游标分页与预聚合实测](two-year-analytics.md) | [部署与刷新](../design/analytics.md#两年汇总) |
| 航班规模、分区与索引 | [航班入库与查询](flight-import-and-query.md)涵盖 24 个月对账、主表计数和 ATL → MIA 执行计划 | [全量核验 SQL](../../sql/ops/flight-bts-verify.sql) · [航线查询对照](../../sql/optimization/flight-bts-route-explain.sql) |
| 投保与条款问答 | [投保记录](policy/README.md)按日期列出团队库小样本、隔离环境事务和检索评测 | [投保联调步骤](../../scripts/policy/README.md) |
| 理赔与资金一致性 | [联合验证](settlement.md)记录正式表外键、触发器和单连接回滚。脚本仅复现临时表用例 | [清算回归脚本](../../scripts/verify_settlement.py) |

理赔双连接锁等待实验见[待复测步骤](settlement.md#待隔离库复测与联审)。主从复制、读写分离、binlog 恢复与 Agent 视图授权处于[方案设计阶段](../database/operations.md)，实际演练后再归档输出。

## 实验记录必备要素

每份实验文档须结构清晰、支持他人复现，至少包含以下内容：

1. **实验环境**：MySQL 具体版本、关键参数（如隔离级别、缓冲池大小）、远端数据库实例配置、客户端网络及测试条件。
2. **数据规模**：相关表的实际 `COUNT(*)` 行数与数据分布概况。
3. **基准场景与 SQL**：优化前的原始 SQL、压测脚本或故障演练初始状态。
4. **优化 / 实施方案**：索引定义、表分区策略、SQL 改写、事务控制或运维命令。
5. **实测对比与证据**：同等测试条件下的 `EXPLAIN` / `EXPLAIN ANALYZE` 输出、耗时对比、锁等待/死锁日志、`SHOW REPLICA STATUS` 或 binlog 恢复前后数据比对。
6. **原理分析与结论**：结合 MySQL 执行原理说明优化生效或一致性得以保障的原因，并附上可复现的脚本路径或完整操作步骤。
