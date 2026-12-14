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

S1-02 开发账号通过 `VERIFY_IDENTITY` 成功登录团队 MySQL 8.4.13，协商密码套件为 `TLS_AES_256_GCM_SHA384`。只读查询确认 `local_infile=0`。当前获配连接指向共享开发库，团队隔离测试库验证与千万级实际导入待 S1-05 指定目标库及批量加载方式后执行。[全量清洗口径](../data/bts-source.md)
