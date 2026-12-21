# 航班数据与运控设计

按 [公共架构与接口契约](common.md)，有符号 `BIGINT` 的 `flight_identity.flight_id` 是保单、理赔、运控日志和归因的统一关联目标。业务查询先取标识表的 `flight_date`，再以 `(flight_date, flight_id)` 定位按月分区的 `flight_schedule`。API 中以十进制字符串传输 `flightId`。

```mermaid
erDiagram
    carrier ||--o{ flight_identity : operates
    airport ||--o{ flight_identity : origin
    airport ||--o{ flight_identity : destination
    flight_identity ||..|| flight_schedule : locates
    aircraft o|..o{ flight_schedule : assigned
    flight_identity ||--o| flight_delay_cause : attributes
    flight_identity ||--o{ flight_operation_log : audits
    flight_identity ||--o| flight_plan_utc : plans
    app_user ||--o{ flight_plan_utc : creates
    flight_operation_log ||--o| claim_dispatch : dispatches
```

| 表 | 设计 |
| --- | --- |
| `carrier`、`airport`、`aircraft` | 有符号 `BIGINT` 内部标识。航司 DOT ID、BTS 机场 ID 和飞机尾号各自有唯一约束。码表补齐名称，共享库 358 个机场的时区已补齐。 |
| `flight_identity` | 来源、日期、航司、航班号、起降机场及计划出发当地时间组成唯一自然键。 |
| `flight_plan_utc` | 模拟航班按 `flight_id` 保存 UTC 起降计划和创建账号。见[后端扩展表](../../sql/schema/backend.sql)。 |
| `flight_schedule` | 事实表，主键 `(flight_date, flight_id)`，含来源、机场、航司、可选飞机、时刻、状态和延误。 |
| `flight_delay_cause` | 每个 `flight_id` 最多一行，保存五类归因分钟。缺失为 `NULL`。 |
| `flight_operation_log` | `event_id` 主键，`(flight_id, version)` 唯一，保留变更前后状态、操作者、时间和 JSON 明细。 |

历史事实按月 `RANGE COLUMNS (flight_date)` 分区，含 2024、2025 年的 24 个月度分区、早期和后续分区。MySQL 分区 InnoDB 不支持外键，分区事实与标识表由同一事务写入，运控日志、归因及跨模块业务表以普通外键引用标识表。航线索引按起降机场和日期排列，航司索引按航司、日期和航班 ID 排列。月度导入按自然键复用已有 ID，保留已经写入的事实，核对候选记录与事实的一一关系后提交。[建表 DDL](../../sql/schema/flight.sql) · [MySQL 分区限制](https://dev.mysql.com/doc/refman/8.0/en/partitioning-limitations.html)

## 运控与理赔对接

历史记录按取消、改降、已有到达实绩、已有出发实绩的顺序确定状态。到达记录具有延误分钟时，以 15 分钟为界分别标为 `ON_TIME` 或 `DELAYED`，其余记为 `UNKNOWN`。BTS 当地时钟原值保留；计划出发 `2400` 映射为次日 00:00，但分区日期沿用出发地来源日期。缺少可靠时区或到达日期时，UTC 绝对时间留空。

运控更新在同一事务中按 `(flight_date, flight_id, version)` 更新事实并写一条新版本日志。版本不符时重读，日志版本唯一约束可检测重复。拟按团队契约发布 `flightId`、`eventId`、`version`、`status`、`arrivalDelayMinutes`、`occurredAt` 和归因。保险赔付门槛、取消和改降处理按保单条款，由理赔模块判断。

## 航线风险指标

以 `data_source='BTS'` 且已到达、到达延误分钟已知的航班为有效样本，以到达晚点至少 15 分钟为延误样本。航线延误率以有效样本为分母，平均延误以延误样本为分母。天气有效样本包括未达延误阈值的航班及有天气归因值的延误航班。未达阈值的天气归因按分析口径计零，延误班次缺失的 BTS 归因保留未知。严重天气分子按天气延误严格大于配置阈值计；零分母返回 `NULL`。随响应保留有效样本量和归因覆盖率。[航班统计与精算口径](analytics.md)
