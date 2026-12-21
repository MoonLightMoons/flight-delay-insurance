# 两年航班检索与精算实测

2026-12-21，团队远端 MySQL 8.4.13，Java 21，业务模式。BTS 覆盖 2024-01-01 至 2025-12-31，接口截止日期不含当天。见[部署、刷新和口径](../design/analytics.md#两年汇总)。

## 航班列表

在管理员登录后请求 `GET /api/flights?dataSource=BTS&dateFrom=2024-01-01&dateTo=2026-01-01&pageSize=12&cursor=`。将返回的 nextCursor 原样按 URL 参数编码后取下一页。前两页合计 24 个不同 ID，升序首日 2024-01-01，降序首日 2025-12-31。将截止日期改为 2026-01-02，航班列表和准点率接口都返回 400。

最初先关联所有维表的 SQL 在客户端等待 15 秒后超时。EXPLAIN 显示计划时间表使用哈希连接，事实表使用临时表和文件排序。随后发生了一次主库连接中断，恢复后 uptime 为 10 秒，重启原因未核实。调整后[列表查询](../../backend/src/main/java/com/flightdelayinsurance/module/flight/FlightQuery.java)先沿分区主键取 13 个键，再取宽行并判定是否有下一页。EXPLAIN 中派生表 rows 估计为 13，外层排序仅处理当前页候选记录。以下 SQL 可检查取键计划。

~~~sql
EXPLAIN SELECT flight_date, flight_id FROM flight_schedule
WHERE flight_date >= '2024-01-01' AND flight_date < '2026-01-01' AND data_source='BTS'
ORDER BY flight_date, flight_id LIMIT 13;
~~~

## 同口径比对

在主库只读 JDBC 连接上，以 `[2025-12-01,2025-12-08)` 和默认参数分别执行 [ReportSql](../../backend/src/main/java/com/flightdelayinsurance/module/analytics/ReportSql.java) 的明细路径和 [RollupSql](../../backend/src/main/java/com/flightdelayinsurance/module/analytics/RollupSql.java) 的汇总路径。先运行汇总，再运行明细，逐行对照所有列，以下五组均一致。时间是一次客户端实测，含网络开销，受缓存影响。

| 统计 | 明细 ms | 汇总 ms |
| --- | ---: | ---: |
| 航司准点率 | 877 | 53 |
| 延误归因 | 731 | 7 |
| 航线延误率 | 1072 | 88 |
| 严重天气，120 分钟 | 1644 | 113 |
| 严重天气，60 分钟 | 1667 | 113 |

## 从库接口验证

主从追平后，通过前端代理登录管理员，精算分析选择“完整两年”。查询 `[2024-01-01,2026-01-01)`，每次最多并发两项。以下均返回 200。统计接口前缀为 `/api/analytics/`。

| 接口 | 返回结果 | 耗时 s |
| --- | --- | ---: |
| on-time-rates | 24 个月 / 731 天 / 15 家航司，各自合计 14,080,679 班 | 1.25 / 0.75 / 0.44 |
| route-delay-rates | 10 条，最少 30 个样本 | 0.83 |
| delay-causes | 5 类，延误 2,984,604 班 | 0.34 |
| severe-weather-routes | 120 / 60 分钟阈值各返回 10 条 | 0.84 / 0.98 |
| settlement-ratios | 24 个月 / 731 天 | 1.22 / 1.33 |

跨月边界复测使用 `[2024-01-02,2025-12-31)`。先按航线汇总再关联机场和天气后，航线排名由 4.39 秒降至 1.55 秒，90 分钟天气阈值由 504 超时变为 1.91 秒。保留 5 秒查询时限。

调用 `POST /api/analytics/agent/tools`，两年窗口的 search_flights 返回 20 行，按日 get_on_time_rates 返回 100 行，均带截断标志。初次部署期间曾出现复制积压，末次检查两个线程均为 Yes，延迟为 0 秒，两个只读开关均为 1。
