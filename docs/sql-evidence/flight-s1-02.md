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

## 团队库实际入库

2026-12-16，按组长在 PR #1 的复审安排，使用 MySQL 8.4.13 团队开发库。客户端启用 `VERIFY_IDENTITY`，协商 `TLS_AES_256_GCM_SHA384`。建表前查询到 0 张表，执行已审查 DDL 后创建 7 张航班相关表。服务器 `local_infile=0`，首批通过暂存表批量 `INSERT` 导入。[复审授权](https://github.com/MoonLightMoons/flight-delay-insurance/pull/1#issuecomment-7757988563) · [执行安排](https://github.com/MoonLightMoons/flight-delay-insurance/pull/1#issuecomment-7760989208)

| 阶段 | 远端核验 | 用时 |
| --- | --- | ---: |
| 2024-01 首批 1,000 条 | 暂存、标识、事实各 1,000 条，日期越界及合并差异均为 0。提交后实际为 1,000 条，抽查 3 条源字段与清洗 TSV 匹配。 | 约 1.34 秒 |
| 同一批重复导入 | 标识、事实及月度计数均保持 1,000 条，各项差异为 0。 | 约 1.08 秒 |
| 2024-01 整月 | 暂存、标识、事实各 547,271 条，日期越界及合并差异均为 0。复查 `flight_schedule` 与 `flight_identity` 各为 547,271 条 BTS 记录，没有找不到标识的事实。 | 约 95.64 秒 |

耗时为暂存、合并核对及提交三个阶段的客户端实测之和，不含连接、建表和提交后查询。执行顺序为[建表](../../sql/schema/flight.sql)、[创建暂存表](../../sql/import/flight-bts-stage.sql)、[生成 1,000 条 INSERT](../../scripts/README.md#local_infile-关闭时的样本验证)、[合并核对](../../sql/import/flight-bts-merge.sql)和提交。

[投保联调种子](../../sql/seed/flight-policy-fixtures.sql)生成日期为 `2026-12-30` 的三班记录。重跑后 ID 和状态均一致，ATL 和 MIA 的时区均为 `America/New_York`。[已通知队友](https://github.com/MoonLightMoons/flight-delay-insurance/pull/1#issuecomment-7761050298)

| 航班号 | 实际 `flight_id` | 状态 |
| --- | ---: | --- |
| 9901 | 1024 | `SCHEDULED` |
| 9902 | 1025 | `SCHEDULED` |
| 9903 | 1026 | `CANCELLED` |

整月导入通过同一暂存表写入，按每条 `INSERT` 最多 5,000 行分批传输。首批已存在的 1,000 条经重跑复用，联调航班 ID 与状态保持一致。远端 `EXPLAIN` 仅扫描 `p202401`，航线查询采用 `idx_flight_schedule_route_date`，访问类型为 `range`。已从 `information_schema.TABLE_CONSTRAINTS` 核对主键、外键、唯一键及 `CHECK` 约束。真实库验证未执行故障注入。

| 航班月份 | 清洗通过 | 团队库实际 BTS 行数 | 差额 |
| --- | ---: | ---: | ---: |
| 2024-01 | 547,271 | 547,271 | 0 |

截至本次核验，团队库的 `BTS` 总量为 547,271。三张主要数据表的已分配数据及索引空间合计约 250.4 MiB，按行数外推，两年预计约 6.3 GiB，暂存、日志和备份需要额外空间。剩余 23 个月的清洗文件已生成。团队库可用空间及批量导入窗口待 S1-05 确认。全量清洗复验通过 14,080,679 条，发现 1 条缺少航班号并写入 2024-08 的异常清单。[全量数据与清洗口径](../data/bts-source.md)
