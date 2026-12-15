# S1-02 航班表与月度导入验证

## 本机隔离测试

2026-12-14 在 MySQL Community Server 8.0.45 上验证，与项目公共契约对齐。客户端启用 `VERIFY_IDENTITY`，会话 `Ssl_cipher` 为 `TLS_AES_256_GCM_SHA384`。使用 2024 年 1 月真实 BTS 清洗数据。[复现命令](../../scripts/README.md) · [建表 SQL](../../sql/schema/flight.sql) · [导入 SQL](../../sql/import/flight-bts-merge.sql)

| 检查 | 实测结果 |
| --- | --- |
| 建表及分区 | 7 张表创建成功，`SHOW CREATE TABLE` 确认事实表按月分区。 |
| 首次导入 | 暂存 547,271 条，0 条警告；对应 547,271 个标识及 547,271 条事实，不一致数为 0。 |
| 重跑同月 | 标识及事实仍各为 547,271 条，不一致数为 0。 |
| 历史边界 | 20,389 条取消、1,512 条改降、239 条实际到达时钟为 `2400`。 |
| 航线查询 | ATL 到 MIA 的 2024 年 1 月查询使用分区 `p202401`、索引 `idx_flight_schedule_route_date`，访问类型为 `range`，预估扫描 634 行。 |
| 约束 | 无效机场外键返回 1452，非法 `2361` 时钟返回 3819，事实主键重复返回 1062。 |
| 运控事务 | 事实版本增加、写入日志后回滚，版本及日志行数都恢复为 0。 |

```sql
EXPLAIN SELECT AVG(f.arrival_delay_minutes)
FROM flight_schedule f
WHERE f.origin_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 10397)
  AND f.destination_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 13303)
  AND f.flight_date >= '2024-01-01' AND f.flight_date < '2024-02-01';
```

## 团队远端验证

2026-12-15，S1-02 开发账号通过 `VERIFY_IDENTITY` 登录团队 MySQL 8.4.13，协商密码套件为 `TLS_AES_256_GCM_SHA384`。只读查询确认 `local_infile=0`，该账号当前仅可见共享开发库。团队远端写入验证待分配隔离测试库，千万级实际导入待 S1-05 确认批量加载方式。[全量清洗口径](../data/bts-source.md)

同日，在本机隔离的 MySQL 8.0.45 上启用 `VERIFY_IDENTITY` 并关闭 `local_infile`，从 2024 年 1 月清洗 TSV 取 1,000 条生成暂存 `INSERT`。首导及重跑均得到 1,000 条暂存、1,000 个航班标识和 1,000 条航班事实，关联不一致数均为 0。[样本复现命令](../../scripts/README.md#local_infile-关闭时的样本验证)

投保联调种子也在该版本的隔离测试库中通过 SSL 运行。生成两班 `SCHEDULED` 航班和一班 `CANCELLED` 航班，三班日期均在未来，标识表和事实表逐条匹配。同日重跑后航班 ID 及状态一致。[联调种子 SQL](../../sql/seed/flight-policy-fixtures.sql)

机场资料修复后，另验证了空库直接执行种子，以及先导入 1,000 条真实 BTS 航班再执行种子两种顺序。两种顺序均为 ATL 和 MIA 补齐 `America/New_York` 与机场名称。重跑验证中，已有非空名称与时区别名得以保留，空白值被补齐，三班航班 ID 保持一致。[审查反馈](https://github.com/MoonLightMoons/flight-delay-insurance/pull/1#issuecomment-7737249265)

重复导入差异统计以同一批 1,000 条 BTS 航班验证。用原样本重跑，新增的差异计数均为 0。将 1 班设置为具有运控版本后，在暂存表模拟源数据修订，修改实际到达时刻、到达延误、取消状态与天气归因。四类分别报告 1,000 条差异，去重后按版本归类为 999 条未运控、1 条已运控。回滚后事实和归因与修订前一致。[合并脚本](../../sql/import/flight-bts-merge.sql)

复核时，S1-02 账号仍只可见共享开发库，且该库可见表数为 0。1,000 条样本所需的暂存 SQL 和导入步骤已在本地验证，远端写入待 S1-05 指定隔离测试库。
