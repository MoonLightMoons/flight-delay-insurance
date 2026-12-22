# 航班查询与精算分析 Agent 设计

- 负责人：hjy
- 版本：v0.1（第一阶段设计稿）
- 公共数据契约：[common.md](common.md)
- 数据来源：BTS On-Time Reporting Carrier On-Time Performance，字段定义见 [BTS 官方数据字典](https://www.transtats.bts.gov/Fields.asp?gnoyr_VQ=FGJ)。测试保单、赔付以及计划航班属于项目模拟数据。

本模块负责航班检索、历史风险指标、精算报表、自然语言分析及图表展示。历史指标将作为投保页风险提示的事实来源。以下接口、工具和 SQL 模板均已按本节实现，样本结果为人工计算。

## 1. 数据粒度与统计口径

### 1.1 共享过滤条件

| 参数（JSON/Query） | 类型与约束 | 含义 |
| --- | --- | --- |
| `dateFrom`、`dateTo` | YYYY-MM-DD，必填，from < to；列表和历史分析最多 731 天 | 按始发地计划航班日期，左闭右开 |
| `carrierId` | 可选字符串 ID | 航司内部 ID，与 BTS reporting carrier 对应 |
| `originAirportId`、`destinationAirportId` | 可选字符串 ID | 起降机场内部 ID，有向航线；A→B 与 B→A 分别统计 |
| `flightNumber` | 可选字符串，完整匹配；列表、历史准点率使用 | 航班号，需结合日期、航司和航线消除歧义 |
| `status`、`delayStatus` | 可选，见公共状态枚举；列表使用 | 生命周期与到达延误状态 |
| `dataSource` | 列表可选 BTS / SIMULATED；历史统计固定 BTS | 区分真实历史记录与模拟业务数据 |
| `groupBy` | `CARRIER`、`ROUTE`、`DAY`、`MONTH`，按场景支持 | 分组维度 |
| `limit`、`minSampleCount` | 1–100 / >=1；管理页按日准点率和结算报表最多 731 行，Agent 返回最多 100 行，排名默认样本下限 30 | 排名结果条数、合格分组最少有效样本数 |

历史查询的基础粒度为 `flight_schedule` 每个航班实例一行，按 `flight_date` 过滤并固定 `data_source='BTS'`。用 `flight_id` 左连接 0 或 1 条 `flight_delay_cause`；保单与理赔等 1:N 数据先按自身粒度预聚合，再按需要连接。

### 1.2 统计定义

定义 E 为所选条件下已到达（`ARRIVED`）、非取消、非备降且 `arrival_delay_minutes` 非空的真实历史航班数，取消、备降、未完成及缺失到达延误的记录单独计数。D 为 E 中到达延误 >=15 分钟的航班数。15 分钟阈值依据 BTS `ArrDel15`；它与保单赔付阈值无关。

| 指标 / 字段 | 计算口径 |
| --- | --- |
| 总航班数 `totalFlights` | 范围内所有 BTS 航班实例（包括取消、备降及缺失记录） |
| 有效样本数 `eligibleFlights` | E |
| 准点航班数、准点率 `onTimeFlights`, `onTimeRate` | E − D；(E − D) / E |
| 延误航班数、延误率 `delayedFlights`, `delayRate` | D；D / E |
| 取消数、备降数 `cancelledFlights`, `divertedFlights` | 生命周期为 CANCELLED / DIVERTED 的航班数；取消率如需展示为 cancelledFlights / totalFlights |
| 缺失或未完成数 `excludedOtherFlights` | totalFlights − eligibleFlights − cancelledFlights − divertedFlights |
| 平均到达延误 `averageArrivalDelayMinutes` | Σ max(0, arrival_delay_minutes) / E，提前到达按 0 分钟计，包含 0–14 分钟迟到 |
| 延误航班平均延误 `averageDelayedFlightMinutes` | D 中的 Σ arrival_delay_minutes / D |
| 归因覆盖 `causeKnownFlights`, `causeCoverageRate` | D 中五类归因均有值且合法的航班数 K；K / D |
| 五类归因分钟 `causeMinutes`, `causeShare` | 分别对 K 的 carrier、weather、NAS、security、late aircraft 分钟数求和；每类分钟 / 五类分钟总和。总和为 0 时占比 null |
| 天气有效样本 `weatherKnownFlights` | E 中未达 15 分钟迟到的航班按天气归因 0 计入；D 中 `weather_delay_minutes` 非空者计入。单独返回覆盖率和未明数 |
| 天气延误航班占比 `weatherDelayRate` | 天气有效样本中天气归因 >0 的航班数 / weatherKnownFlights |
| 严重天气延误航班占比 `severeWeatherDelayRate` | 天气有效样本中天气归因严格 > `weatherThresholdMinutes` 的航班数 / weatherKnownFlights；默认阈值 120 |
| 低样本提示 `lowSample` | 对应有效分母 <30，阈值为初版产品展示约定；排名可通过 minSampleCount 排除 |

缺失归因的延误航班不填成零，分母及覆盖率随结果一起展示；五类归因统计采用完整归因样本以确保各类别分母一致，记录与实际延误总分钟不一致的清洗异常。天气有效样本中的 <15 分钟迟到按零计只是该统计的约定，保留 BTS 原始归因 NULL。零分母时比率与平均值为 null；前端渲染为“无有效样本”，不显示为 0%。航班类比率为 0–1 数值，返回四位小数；平均分钟保留两位小数，排名用未舍入比率。

### 1.3 数据时效与权限

- `dataAsOf` 表示本次查询可见的导入批次或主从数据水位；`null` 时明确数据水位未知。返回 `dataSource`、`dateFrom`、`dateTo`、`metricVersion: "v1"`、`dataAsOf` 和覆盖信息。历史报表及 Agent 固定从库，写后强一致详情由主库提供。
- 缺少归因、样本不足或复制滞后时，在结果和风险提示中显式标记。历史风险是历史统计，不能直接保证未来航班发生概率或必然赔付。
- 旅客可读取公共航班和自身可投保航线风险，分析师可使用历史报表及 Agent；保单/资金报表仅向授权角色开放。Agent 仅访问授予的非识别性视图及聚合视图。

## 2. 业务场景及接口

### 2.1 场景 A：多条件航班检索

`GET /api/flights?dateFrom=2025-01-01&dateTo=2025-02-01&carrierId=11&originAirportId=101&destinationAirportId=102&dataSource=BTS&page=1&pageSize=20`

- 筛选：必传日期区间，可选第 1.1 节的航司、机场、航班号、生命周期、延误状态、来源；同一始发地和目的地不合法。未限定来源的列表可展示真实历史与模拟航班，显示 dataSource。
- 返回：公共分页结构；每条 `flightId`、`flightDate`、`carrierId`、`carrierCode`、`flightNumber`、`originAirportId`、`originCode`、`destinationAirportId`、`destinationCode`、`scheduledDepartureAt`、`scheduledArrivalAt`、`actualDepartureAt`、`actualArrivalAt`、`arrivalDelayMinutes`、`status`、`delayStatus`、`dataSource`。不确定的时间和延误为 null。
- 默认按 `(flightDate ASC, flightId ASC)` 稳定排序。详情 `GET /api/flights/{flightId}` 读取主库，额外返回航班版本及归因详情；投保以该事实校验资格。
- 样本验证：按第 5 节数据，返回 10001–10008 共 8 条，取消、备降和缺失记录保留并正确标记；模拟 10015 排除。

### 2.2 场景 B：航司或航班历史准点率

`GET /api/analytics/on-time-rates?dateFrom=2025-01-01&dateTo=2025-02-01&carrierId=11&originAirportId=101&destinationAirportId=102&groupBy=CARRIER`

- 输入：共享日期、航司、机场筛选；可按 CARRIER、DAY、MONTH 分组；查询特定航班号时也传 flightNumber（配合 carrierId）。
- 返回：`items` 每行分组键、`totalFlights`、`eligibleFlights`、`onTimeFlights`、`onTimeRate`、`delayedFlights`、`delayRate`、`cancelledFlights`、`divertedFlights`、`excludedOtherFlights`、`averageArrivalDelayMinutes`、`lowSample`。
- 统计：按 E、D 计算，14 分钟计准点，15 分钟计延误，取消、备降及缺失记录仅报告数量。用于按月趋势折线图或航司对比柱状图。
- 样本：航司 11 的 101→102 共 8 条，其中 E=5、准点=2、延误=3、取消=1、备降=1、其他=1，准点率 0.4000，延误率 0.6000，平均到达延误 47.80 分钟。

### 2.3 场景 C：航线历史延误率与风险提示

`GET /api/analytics/route-delay-rates?dateFrom=2025-01-01&dateTo=2025-02-01&limit=10&minSampleCount=1`

- 输入：日期必填，航司可选，机场条件可选，有向航线分组；默认按未舍入延误率降序，再按有效样本数降序、起降机场 ID 升序稳定排序。minSampleCount 默认 30，样本对照显式取 1。
- 返回：起降机场 ID/代码及第 1.2 节 E、D、准点率、延误率、平均到达延误和取消/备降/缺失样本计数、低样本标记。
- 投保页使用 `GET /api/analytics/route-risk?dateFrom=2025-01-01&dateTo=2025-02-01&originAirportId=101&destinationAirportId=102`，必须指定两机场，可选航司，返回单条风险对象，额外包含 `averageDelayedFlightMinutes`、`weatherKnownFlights`、`weatherUnknownFlights`、`weatherCoverageRate`、`weatherDelayFlights`、`weatherDelayRate`。该接口也保留少量样本并标注 lowSample；无有效样本返回 null 比率。
- 样本：101→102 航线 E=5、D=3、延误率 60%、延误航班平均 75 分钟；天气有效 4，天气延误 2，天气延误占比 50%，天气覆盖率 80%。101→103 的 E=5、D=3、延误率亦为 60%；102→101 E=1、D=0、延误率 0%。

### 2.4 场景 D：五类延误归因与严重天气排名

`GET /api/analytics/delay-causes?dateFrom=2025-01-01&dateTo=2025-02-01&originAirportId=101&destinationAirportId=102`

- 输入：日期、航司和机场可选过滤（日期必填）。归因结果返回类别数组 `causeType`（CARRIER、WEATHER、NAS、SECURITY、LATE_AIRCRAFT）、`causeMinutes`、`causeShare`，另返回 D、K、覆盖率、归因总分钟。图表采用柱状图；占比饼图仅当总分钟 >0。
- 严重天气航线排名使用 `GET /api/analytics/severe-weather-routes?dateFrom=2025-01-01&dateTo=2025-05-01&weatherThresholdMinutes=120&limit=5&minSampleCount=1`。天气阈值 0–1440 分钟，按天气有效样本筛选、严重天气占比降序排序；同比分组按天气有效样本降序、机场 ID 升序。返回航线标签 `route`（机场代码或示例 ID 拼接）及起降机场 ID、E、天气有效及未知数、严重天气航班数、严重天气占比、覆盖率和低样本标签。
- 样本：101→102 的 D=3，K=2，归因分钟合计 165，天气 135 分钟，占 81.82%；严重天气航班 1 / 4=25%。101→103 为 1 / 5=20%；恰好 120 分钟不计严重天气。

### 2.5 场景 E：资金清算统计（精算报表扩展）

`GET /api/analytics/settlement-ratios?dateFrom=2025-01-01&dateTo=2025-02-01&currency=CNY&groupBy=MONTH`

- 日期区间按 `fund_transaction.occurred_at` UTC 的结算发生日期（左闭右开）；币种必填，分组 DAY 或 MONTH。仅统计已经提交的流水，每个业务结算记录只计一次。
- 返回 `premiumCount`、`premiumAmount`、`payoutCount`、`payoutAmount`、`cashPayoutRatio`（赔款总额 / 保费总额，保费为 0 时 null；可能 >1）、`currency`、数据来源与时间范围。金额使用两位小数的 JSON 字符串，按币种分别汇总。
- 样本：3 笔保费 100.00、50.00、50.00，2 笔赔付 120.00、30.00；保费 200.00，赔款 150.00，结算赔付比 0.7500。使用资金结算期间的现金收支口径，未来如需保险精算意义的已赚保费赔付率，应定义已赚保费、已发生赔款与未决准备金等数据。
- 此场景使用模拟业务流水，结果标注 SIMULATED，流水字段见[资金清算设计](finance.md)，只读聚合视图待按[运维方案](../database/operations.md)部署。

## 3. 查询实现与数据库性能验证设计

### 3.1 SQL 基准口径与索引

以下为基准模板示例，字段遵循 [公共架构设计](common.md)，所有外部输入通过 JDBC/MyBatis 绑定参数，表名对应[远端 MySQL 8.4.13](../database/environment.md) 中的正式表。运行 SQL 与 EXPLAIN 时通过 MySQL 客户端连接团队指定的远端开发库或隔离测试库，实际性能验证采用相同实例和测试条件。

**航线延误率基准模板**（仅传必填日期及排名限制；可选筛选由服务端组合预定义条件）：

```sql
SELECT origin_airport_id, destination_airport_id,
       COUNT(*) AS total_flights,
       SUM(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes IS NOT NULL THEN 1 ELSE 0 END) AS eligible_flights,
       SUM(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes >= 15 THEN 1 ELSE 0 END) AS delayed_flights,
       SUM(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes < 15 THEN 1 ELSE 0 END) AS on_time_flights,
       SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled_flights,
       SUM(CASE WHEN status = 'DIVERTED' THEN 1 ELSE 0 END) AS diverted_flights,
       AVG(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes IS NOT NULL
                THEN GREATEST(arrival_delay_minutes, 0) END) AS average_arrival_delay_minutes,
       CAST(SUM(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes >= 15 THEN 1 ELSE 0 END)
            AS DECIMAL(30,15)) / NULLIF(SUM(CASE WHEN status = 'ARRIVED' AND arrival_delay_minutes IS NOT NULL THEN 1 ELSE 0 END), 0) AS delay_rate
FROM flight_schedule
WHERE flight_date >= :dateFrom AND flight_date < :dateTo
  AND data_source = 'BTS'
GROUP BY origin_airport_id, destination_airport_id
HAVING eligible_flights >= :minSampleCount
ORDER BY delay_rate DESC, eligible_flights DESC, origin_airport_id, destination_airport_id
LIMIT :limit;
```

服务端由 total、eligible、cancelled、diverted 推导 excludedOtherFlights，以完整精度计算 onTimeRate。无排名场景保留零分母分组并返回 null。归因查询严格使用 `arrived + delay >= 15` 过滤及五类有效值检查；天气严重排名使用 E 左连接原因表，先判断 <15 分钟或具有已知天气归因才计天气有效样本，再计算 >阈值的分子。

索引现状与验证计划

| 查询 | 现有索引与优化方向 | 验证 |
| --- | --- | --- |
| 按日期及航司检索 | 主键 (flight_date, flight_id)，联合 (carrier_id, flight_date, flight_id) | EXPLAIN 按 partitions、key、rows 比较日期范围及航司条件 |
| 航线查询 | 已建 `idx_flight_schedule_route_date(origin_airport_id, destination_airport_id, flight_date)` | [ATL → MIA 查询实测](../sql-evidence/flight-import-and-query.md#千万级航线查询)，后续比较缺失前导列与覆盖投影 |
| 航线延误统计 | 日期分区裁剪，按实际过滤与聚合增加有限索引；从库聚合 | 基准全量聚合与裁剪、覆盖索引对比，确认结果行数及分母一致 |
| 归因统计 | `flight_delay_cause(flight_id)` 主键；对事实先按日期/状态筛选再连接 | EXPLAIN 比较连接顺序和过滤后行数；一对零或一确保基数正确 |
| 资金精算 | 已建 `idx_fund_period(occurred_at, transaction_id)` | 按币种及时间聚合，对照模拟流水手算结果，再评估候选索引 `(currency, occurred_at, business_type)` |

普通页码查询在 `(page - 1) * pageSize <= 10000` 范围内使用 OFFSET/LIMIT，超出提示改用游标分页。游标模式初版仅支持日期、ID 升序。服务端校验游标筛选条件及排序信息，在相同筛选条件下追加：

```sql
AND (flight_date > :lastDate
     OR (flight_date = :lastDate AND flight_id > :lastFlightId))
ORDER BY flight_date, flight_id
LIMIT :pageSizePlusOne
```

多取一行判断 hasMore，不额外 COUNT；同一排序键稳定推进。实时更新时游标查询为实时视图，数据快照可能变化，导出等需要固定快照的场景另行设计。后续在千万级真实数据上以相同数据范围、参数和并发条件记录优化前后 EXPLAIN、实际耗时及正确性，归档于 `docs/sql-evidence/`。

## 4. 精算分析 Agent 初版设计

### 4.1 接入方式与流程

初版采用支持结构化 function/tool calling 的 OpenAI-compatible 大模型服务，通过 Spring Boot 的 RestClient 或独立模型客户端适配层调用；后端以配置项 `LLM_BASE_URL`、`LLM_MODEL`、`LLM_API_KEY` 注入模型地址、名称和密钥，具体供应商/模型由团队确定。模型负责意图识别、调用工具及基于结果生成文字解释；依照第 1 节固定公式，由后端查询工具完成数据计算与图表数据生成。密钥仅在后端环境变量中保存。

```mermaid
flowchart TD
    U["精算分析师输入自然语言"] --> H["后端身份/角色与输入校验"]
    H --> M["模型选择工具和结构化参数"]
    M --> V["参数、授权、查询范围与模板校验"]
    V -->|通过| T["生成固定 SQL 模板并绑定参数"]
    V -->|不通过| E["返回校验错误或询问缺失条件"]
    T --> DB[("MySQL 从库 · 专用只读账号")]
    DB --> R["类型化结果、口径、数据水位与覆盖率"]
    R --> M2["模型生成有依据的文字摘要"]
    R --> CH["服务端生成受控 chartSpec"]
    M2 --> O["ApiResponse · 答案、结果、图表"]
    CH --> O
    O --> UI["Vue 图表与明细表"]
```

### 4.2 接口和工具定义

当前管理员额外拥有一个受控只读 SQL 工具，覆盖授权目录、执行计划和三张汇总视图。手动工具接口保持原有范围，详见[统一查询入口](../ai/agent-loop.md#统一查询入口)。

`POST /api/analytics/agent/queries` 请求示例：

```json
{
  "question": "统计2025年1至4月天气延误超过120分钟占比最高的5条航线，生成柱状图",
  "chartPreference": "BAR"
}
```

`question` 必填，1–1000 字符，`chartPreference` 可选 AUTO / BAR / LINE / PIE / TABLE；仅有充分数据时生成对应图表。对缺失日期、航线或歧义的要求返回 `status: "NEED_CLARIFICATION"` 与具体问题，无查询结果时正常返回空数组；历史日期范围不得超过 731 天。

模型端注册的白名单工具及入参如下。参数均采用 JSON Schema 对象，禁止未声明字段（additionalProperties=false），ID 为正整数的十进制字符串。日期、航线和其他字段的语义同第 1 节。

| 工具 | 必填入参 / 可选入参 | 结果 |
| --- | --- | --- |
| `search_flights` | dateFrom/dateTo；可选航司及机场 ID、flightNumber、status、limit（默认 20，上限 100；日期上限 731 天） | 公开航班投影，列表数据及截断标记 |
| `get_on_time_rates` | dateFrom/dateTo/groupBy（CARRIER、DAY、MONTH）；可选航司、机场、flightNumber、limit | 场景 B 数据 |
| `get_route_delay_rates` | dateFrom/dateTo；可选航司、机场、minSampleCount（默认 30）、limit | 场景 C 排名 |
| `get_delay_causes` | dateFrom/dateTo；可选航司、机场 | 场景 D 五类归因及覆盖 |
| `get_severe_weather_routes` | dateFrom/dateTo/weatherThresholdMinutes；可选航司、机场、limit（默认 5）、minSampleCount（默认 30） | 场景 D 严重天气排名 |
| `get_settlement_ratios` | dateFrom/dateTo/currency/groupBy（DAY、MONTH）；可选 limit | 场景 E 授权后的聚合数据 |

以严重天气航线排名工具为例，其参数模式如下，其他工具复用对应的日期、标识和分页字段约束。

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["dateFrom", "dateTo", "weatherThresholdMinutes"],
  "properties": {
    "dateFrom": {"type": "string", "format": "date"},
    "dateTo": {"type": "string", "format": "date"},
    "carrierId": {"type": "string", "pattern": "^[1-9][0-9]{0,18}$"},
    "originAirportId": {"type": "string", "pattern": "^[1-9][0-9]{0,18}$"},
    "destinationAirportId": {"type": "string", "pattern": "^[1-9][0-9]{0,18}$"},
    "weatherThresholdMinutes": {"type": "integer", "minimum": 0, "maximum": 1440},
    "limit": {"type": "integer", "minimum": 1, "maximum": 100, "default": 5},
    "minSampleCount": {"type": "integer", "minimum": 1, "default": 30}
  }
}
```

日期区间、ID 是否在 BIGINT 正整数范围内、阈值、排序、分组、LIMIT 均由服务端进行二次校验；展示航司、机场代码时由应用先通过受控基础资料查询解析为 ID，无法唯一匹配时请求澄清。天气排名工具参数示例如第 5.3 节。

### 4.3 SQL 校验与执行链路

- 查询工具只允许调用审查过的 SELECT 模板或授权视图；管理员可使用受限 SELECT 子集，其他统计使用固定工具。由服务端根据枚举选择模板和固定投影，所有值使用 MyBatis/JDBC 参数绑定，禁止将模型文字拼接为 SQL、表名、排序表达式或函数。
- 在模板注册阶段进行 SQL 静态解析，检查单条只读 SELECT、允许的表/视图、列、连接及函数；拒绝写入、DDL、多语句、锁定读取、调用存储过程和文件读写。执行前校验模板标识、参数、日期、行数、权限与数据源；执行账号仅授予公共航班投影、归因、基础资料和必要的聚合结算视图 SELECT 权限。具体授权视图例如 `v_analytics_flights`、`v_analytics_delay_causes`、`v_analytics_settlement_daily`（仅按日币种聚合），由航班运控与数据库负责人落地并确认。
- 从库 Agent 账号与普通业务账号隔离，使用专用数据源独立连接池；Agent 最大返回 100 行、SQL 执行时间 5 秒、工具循环按时间和上下文预算收尾，详见[共用工具循环](../ai/agent-loop.md)、分析账号并发初值 2（后续压测调优）。SQL 侧设置 LIMIT（允许多取一行判断是否截断，实际回传最多 100 行）与 MySQL SELECT 执行时限，JDBC 设置 query timeout/max rows，超时应取消执行并回收连接。对无法在限定时间完成的长区间查询提示缩小范围或使用预聚合报表。
- 读取从库数据水位，复制不可用/过度滞后（初值 60 秒，待联审确认）或权限失败时返回错误，查询不回退主库。工具输出按列类型序列化，披露样本数、覆盖、时间范围和口径版本。日志记录查询 ID、模板名、经过脱敏的参数、执行时长、行数、数据源及失败原因；不记录密钥或旅客隐私。
- 异常、无数据和模型调用失败由统一 REST 错误约定处理。仅向模型发送必要聚合数据和公开航班字段；后端返回原始类型化结果，图表数值由后端直接从查询结果生成。
- 统计数值全部由服务端生成：`AgentFacts.conclusions` 按固定模板输出比例（`81.3%`）、班次（`1,234 班`）、延误分钟（`18.8 分钟`）与金额（`1,234.50 元`），响应中的 `facts` 直接来自这份结果。模型的分析文字原样保留在 `answer`，不做事后数字剔除或正则核验；它与 `facts` 并列展示，前端明确标注“AI 分析仅供参考，具体数据以数据库统计结果为准”。
- 放弃自然语言数值核验：不解析模型文本里的数字、不做指标与数值配对、不按分句删除数字。约束改由 System Prompt 承担——只能依据工具数据引用真实数值、可做派生比较、禁止编造与无依据的因果归因——配合受控工具调用、参数校验、服务端统计结果、响应结构校验与异常降级。理由是这套正则式核验维护成本高，且会破坏回答的语义完整性。
- 自检口径：数据可信性由数据库与后端负责，解释由模型负责，避免在后端重复实现一套自然语言理解系统。
- 无有效结果时禁止模型输出统计结论，按三类分别处理：参数不明确（`AMBIGUOUS`）返回澄清提示；查询执行成功但无匹配行返回“没有匹配记录”提示，均不带任何数字；全部工具都是查询服务异常（`SERVICE`）时返回 503，由前端回退受控统计接口。

### 4.4 工具结果及图表输出

工具内部统一返回 `queryId`、`tool`、`metricVersion`、`parameters`、`columns`（key、label、type、unit）、`rows`、`dataAsOf`、`dataSource`、`rowCount`、`truncated`（存在更多匹配行时为 true）、`warnings`。比率用 number，金额为定点字符串，null 保留。应用的 HTTP 成功响应使用 `ApiResponse<AgentQueryResult>`，其中 data 包含：

| 字段 | 结构 |
| --- | --- |
| `status` | COMPLETED / NEED_CLARIFICATION |
| `answer` | 模型的自然语言分析，原样返回；澄清场景为澄清问题；模型未给出内容则为空并记 warning |
| `facts` | 服务端按固定模板计算的指标事实数组，模型不可改写 |
| `results` | 工具结果数组，包含统计条件、数据水位、列及原始数值 |
| `chart` | 受控 chartSpec 对象或 null |
| `warnings` | 低样本、缺失覆盖、时效、截断等说明 |

前端把 `facts` 渲染为“数据库统计结果”，把 `answer` 渲染为“AI 分析”并附固定免责句“AI 分析仅供参考，具体数据以数据库统计结果为准。”，两类内容视觉上分开。

chartSpec 由服务端根据查询结果构建，限定 BAR、LINE、PIE、TABLE；字段包括 title、categoryKey、valueKey、unit、labels、values、sourceQueryId。Vue 端建议使用 ECharts（下一阶段引入依赖）将这些固定字段映射到柱状/折线/饼图选项；始终保留数据表和查询口径。航班类百分比 values 维持 0–1（结算赔付比可能 >1），轴标签与 tooltip 格式化成百分数；空值保留空白，低样本在 tooltip 或表格中注明。多工具结果分别显示，避免合并不同统计粒度。图表与结果使用相同排序及数据来源，不接受模型生成的脚本、HTML 或任意图表配置。

### 4.5 评审整改与回归验证

针对 PR #7 评审逐条落实：

| 评审项 | 整改 | 回归测试 |
| --- | --- | --- |
| P1-1 数值校验只比对数字 | 关键数值改由服务端 `facts` 生成（该轮的模型文本剔除与指标核验已在第三轮按评审建议移除，见下） | `AnalyticsAgentTest.serverFactsCarryIndicatorNamesAndValues` |
| P1-2 工具失败仍可能输出统计结论 | 无有效结果按参数不明确 / 无匹配数据 / 服务异常分流，不再采用模型数字 | `AnalyticsAgentFlowTest.failedToolNeverLeaksModelStatistics`、`emptyResultExplainsWithoutAnyNumbers`、`allToolFailuresSurfaceAsUnavailable` |
| P2-3 Qdrant 就绪检查不完整 | 校验距离类型 Cosine、稀疏向量 idf、payload 索引、模型指纹与预期条款命中 | `PolicyRagCollectionTest.compatibilityRequiresCosineDistanceAndIdfSparseVector`、`readinessRequiresStructureDimensionAndCompleteChunks` |
| P2-4 结算币种参数不一致 | `currency` 改为必填且仅接受 CNY，集成测试同步传参 | `AnalyticsAgentTest.settlementToolRequiresCurrencyUpfront` |
| P2-5 前端手动选工具失效 | 显式选择工具直连受控接口，自动模式才交给模型，502/503/504 降级 | `vue-tsc --noEmit && vite build` |
| 复审 P1 数值核验仍不严 | 服务端出数、模型只做定性解释，比例/班次/分钟/金额统一由服务端格式化 | `AnalyticsAgentTest.serverFactsCoverCountsAmountsAndMinutes`、`AnalyticsAgentFlowTest.runsToolCallAndReturnsModelAnalysisBesideServerFacts` |
| 复审 P2 就绪检查单点抽样 | 全量 scroll 当前指纹片段，按条款清单逐条核对 ID、摘要与数量，并统计旧指纹残留与多余片段 | `PolicyRagCollectionTest.chunkComparisonFlagsMissingDigestDriftAndUnexpected`、`chunkComparisonRejectsMixedFingerprintsEvenWhenCountMatches` |
| 三轮 P1 自然语言核验过度设计 | 删除 `qualitative` / `metricsMatch` / `grounded` 等正则式校验与 `analysis` 字段，改由 System Prompt 约束 + 前端区分“数据库统计结果 / AI 分析”并加免责句 | `AnalyticsAgentFlowTest.runsToolCallAndReturnsModelAnalysisBesideServerFacts`、`modelAnalysisIsKeptWhileFactsStayAuthoritative`、`emptyModelAnalysisKeepsFactsAndWarns`、`AnalyticsAgentTest.cashAnswerAlwaysCarriesSimulatedNotice`、`vue-tsc --noEmit && vite build` |
| 三轮 P2 增量 sync 残留 | 删除 `PolicyRagSync`，改为全量重建：写入暂存集合 → 校验 → 别名原子切换，失败保留线上集合；只清理本次创建的暂存集合，不误删并发重建的同名集合 | `PolicyRagRebuildTest.rebuildWritesStagingThenSwitchesAliasAndKeepsPrevious`、`failedVerificationKeepsLiveCollectionAndDropsStaging`、`dryRunOnlyPlansStagingWithoutTouchingQdrant`、`legacyPhysicalCollectionRequiresSeparateAlias`、`lostResponseAfterSwapKeepsBothCollections`、`rejectedSwapKeepsPreviousAndCandidate`、`createConflictDoesNotDeleteCollectionOwnedByAnotherRun` |

原提交 `1c124b2` 的作者验证记录：后端 `87` 个测试全绿（本轮删除 7 个正则核验用例、新增 6 个 rebuild 用例），前端类型检查与构建通过。真实 Qdrant（1.x，本机容器）上实测 `rebuild` 全流程：首次重建创建暂存集合并建立别名（`activeCollection=s103_e2e__20261220t112552`，25 个片段、`chunksComplete=true`），换 Embedding 模型名后再重建完成别名原子切换且旧集合保留（`previousCollection=s103_e2e__20261220t112552`），`status` 返回 `ready=true`。团队从库、真实 Embedding / 生成模型的联调结果待单独补充。

整合验证（基于 `1c124b2`）：后端 `clean verify` 通过 93 项，其中 12 项重建测试使用本机 HTTP 模拟服务，覆盖创建重名、旧物理集合保护、别名切换被拒、切换后返回 504 和并发修改等场景。前端类型检查与生产构建通过。本轮未复测真实 Qdrant、团队从库及模型服务。

## 5. 样本手工验证与 Agent 演练

### 5.1 航班样本

以下为人为构造的小样本，仅用于验证统计规则；日期均为 2025 年 1 月，航司 11/12 和机场 101/102/103 为示例标识。五类归因按“航司、天气、NAS、安全、前序航班”排列；“—”表示 NULL。10001–10014 模拟 BTS 字段语义，工具演练视作 BTS 样本；10015 为 SIMULATED 业务航班，故历史查询排除。

| flightId | 日期 | 航司 | 航线 | status | 到达延误 | 五类归因 | 来源 |
| --- | --- | --- | --- | --- | ---: | --- | --- |
| 10001 | 01-01 | 11 | 101→102 | ARRIVED | -5 | — | BTS 样本 |
| 10002 | 01-02 | 11 | 101→102 | ARRIVED | 14 | — | BTS 样本 |
| 10003 | 01-03 | 11 | 101→102 | ARRIVED | 15 | 10,5,0,0,0 | BTS 样本 |
| 10004 | 01-04 | 11 | 101→102 | ARRIVED | 150 | 10,130,10,0,0 | BTS 样本 |
| 10005 | 01-05 | 11 | 101→102 | CANCELLED | — | — | BTS 样本 |
| 10006 | 01-06 | 11 | 101→102 | DIVERTED | — | — | BTS 样本 |
| 10007 | 01-07 | 11 | 101→102 | ARRIVED | — | — | BTS 样本 |
| 10008 | 01-08 | 11 | 101→102 | ARRIVED | 60 | — | BTS 样本 |
| 10009 | 01-01 | 12 | 101→103 | ARRIVED | 0 | — | BTS 样本 |
| 10010 | 01-02 | 12 | 101→103 | ARRIVED | 130 | 9,121,0,0,0 | BTS 样本 |
| 10011 | 01-03 | 12 | 101→103 | ARRIVED | 120 | 0,120,0,0,0 | BTS 样本 |
| 10012 | 01-04 | 12 | 101→103 | ARRIVED | 30 | 0,0,20,0,10 | BTS 样本 |
| 10013 | 01-05 | 11 | 102→101 | ARRIVED | 0 | — | BTS 样本 |
| 10014 | 01-06 | 12 | 101→103 | ARRIVED | 0 | — | BTS 样本 |
| 10015 | 01-09 | 11 | 101→102 | ARRIVED | 200 | 0,200,0,0,0 | SIMULATED |

### 5.2 手工核算

| 核验场景 | 手工计算 | 预期结果 |
| --- | --- | --- |
| A 航班查询 | 101→102、航司11、2025-01 月、BTS，依次匹配10001–10008 | total=8、八条按日期和 ID 排序 |
| B 历史准点率 | 10001、10002、10003、10004、10008 为有效航班，前两条准点；3 条排除 | 2/5=0.4000；3/5=0.6000；(0+14+15+150+60)/5=47.80 分钟 |
| C 航线延误率 | 101→102 为 3/5、101→103 为 3/5、102→101 为 0/1 | 0.6000、0.6000、0.0000；前两条同分同样本数，按机场 ID 排序 |
| C 风险提示 | 101→102 延误航班平均 (15+150+60)/3=75；10001/10002天气按 0，10003/10004 已知，10008 归因缺失 | weatherKnownFlights=4，weatherUnknownFlights=1，coverage=0.8000，weatherDelayFlights=2，weatherDelayRate=0.5000 |
| D 归因占比 | 101→102 的两条完整归因，航司20、天气135、NAS10、安全0、前序0，合计165；10008 无归因 | 覆盖率2/3=0.6667；各类占比 0.1212、0.8182、0.0606、0、0 |
| D 严重天气排名 | 101→102：10004 的130>120；101→103：10010 的121>120，10011的120不满足；102→101无严重天气 | 1/4=0.2500，1/5=0.2000，0/1=0.0000 |
| E 精算结算比 | 第2.5节模拟保费100+50+50=200，赔款120+30=150 | 3笔保费，2笔赔付，cashPayoutRatio=0.7500 |
| 边界空样本 | 将日期设为2025-02月；另构造仅取消的航线 | 列表空；仅取消组 eligibleFlights=0，比率、平均值为 null |

所有航班样本的有效分母均低于 30，故低样本提示为真。2026-12-03 已在本地从本节 Markdown 样本逐行解析并用 Python 独立复算所有航线的 E、D、天气有效数、平均分钟、五类归因及模拟资金结算比，均与上表人工计算一致；同时核对第 5.3 节 Agent 返回行、列定义、图表标签及数值一致。真实库验收时将上述样本载入团队远端的隔离测试库（保留模拟标签）并与基准 SQL/服务输出对照，检查精度、排序、空值与状态排除。

### 5.3 自然语言查询完整推演

用户提问：“按这组样本，统计 2025 年 1 至 4 月天气延误超过 120 分钟占比最高的 5 条航线，样本少也展示，生成柱状图并说明口径。”

1. 模型解析关键词“航线”“天气归因时长 >120”“占比排名”“前 5”“显示低样本”，选择 `get_severe_weather_routes`，时间范围为 2025-01-01（含）至 2025-05-01（不含）。
2. 结构化工具调用如下，所有参数均通过第 4.3 节服务校验。

```json
{
  "name": "get_severe_weather_routes",
  "arguments": {
    "dateFrom": "2025-01-01",
    "dateTo": "2025-05-01",
    "weatherThresholdMinutes": 120,
    "limit": 5,
    "minSampleCount": 1
  }
}
```

3. 服务端选择严重天气查询模板，绑定日期、阈值、限制参数，授权从库只读执行。其逻辑为先构造 E（已到达且到达延误非空的 BTS 样本），左连接归因，计算每行 weatherKnown（到达延误 <15 或 weather_delay_minutes 非空），以及 severeWeather（到达延误 >=15 且天气归因 >120），随后按有向航线聚合天气有效数与严重天气数，以未舍入占比降序、样本数降序、ID 升序取 Top 5。对照第 5.1 节，以人工结果模拟工具成功返回（样本来源标记 BTS_TEST_FIXTURE，实际历史库返回 BTS）。

```json
{
  "queryId": "sample-weather-001",
  "tool": "get_severe_weather_routes",
  "metricVersion": "v1",
  "parameters": {"dateFrom":"2025-01-01","dateTo":"2025-05-01","weatherThresholdMinutes":120,"limit":5,"minSampleCount":1},
  "columns": [
    {"key":"route","label":"航线","type":"string","unit":null},
    {"key":"originAirportId","label":"始发机场ID","type":"string","unit":null},
    {"key":"destinationAirportId","label":"目的机场ID","type":"string","unit":null},
    {"key":"eligibleFlights","label":"有效航班","type":"integer","unit":"flights"},
    {"key":"weatherKnownFlights","label":"天气有效航班","type":"integer","unit":"flights"},
    {"key":"weatherUnknownFlights","label":"天气归因未知航班","type":"integer","unit":"flights"},
    {"key":"severeWeatherFlights","label":"严重天气延误航班","type":"integer","unit":"flights"},
    {"key":"severeWeatherDelayRate","label":"严重天气延误占比","type":"number","unit":"PERCENT"},
    {"key":"weatherCoverageRate","label":"天气覆盖率","type":"number","unit":"PERCENT"},
    {"key":"lowSample","label":"低样本","type":"boolean","unit":null}
  ],
  "dataSource": "BTS_TEST_FIXTURE",
  "dataAsOf": null,
  "rowCount": 3,
  "truncated": false,
  "rows": [
    {"route":"101→102","originAirportId":"101","destinationAirportId":"102","eligibleFlights":5,"weatherKnownFlights":4,"weatherUnknownFlights":1,"severeWeatherFlights":1,"severeWeatherDelayRate":0.25,"weatherCoverageRate":0.8,"lowSample":true},
    {"route":"101→103","originAirportId":"101","destinationAirportId":"103","eligibleFlights":5,"weatherKnownFlights":5,"weatherUnknownFlights":0,"severeWeatherFlights":1,"severeWeatherDelayRate":0.20,"weatherCoverageRate":1.0,"lowSample":true},
    {"route":"102→101","originAirportId":"102","destinationAirportId":"101","eligibleFlights":1,"weatherKnownFlights":1,"weatherUnknownFlights":0,"severeWeatherFlights":0,"severeWeatherDelayRate":0.0,"weatherCoverageRate":1.0,"lowSample":true}
  ],
  "warnings": ["人为构造测试样本；各航线有效样本不足30"]
}
```

4. 结果原样回传模型生成说明，例如“样本中 101→102 的严重天气延误占比为 25.00%（1/4），101→103 为 20.00%（1/5），102→101 为 0%（0/1）。天气时长严格超过 120 分钟才计入分子。分母为天气有效样本，101→102 有 1 条延误航班归因未知，所有航线样本量均偏低。”
5. 后端从返回行创建图表，Vue 据此绘制三根柱形及明细，实现文字、图表与后端数据可对照验证。仅 3 条航线满足条件，返回 3 条。

```json
{
  "type": "BAR",
  "title": "航线严重天气延误占比（2025-01至04，样本）",
  "categoryKey": "route",
  "valueKey": "severeWeatherDelayRate",
  "unit": "PERCENT",
  "labels": ["101→102", "101→103", "102→101"],
  "values": [0.25, 0.20, 0.0],
  "sourceQueryId": "sample-weather-001"
}
```

### 5.4 后续联调验收

| 验证项 | 预期 |
| --- | --- |
| 统计与 SQL | 在团队指定的远端 MySQL 测试库导入可控样本，五类场景与第 5.2 节数值一致；记录原始 SQL 和结果 |
| Agent 工具参数 | ≥1 条正常自然语言问题完整调用；缺失条件请求澄清；越界日期、阈值、未知维度和未授权数据请求在执行前拒绝 |
| 从库约束 | 只读账号只能读取白名单视图，查询超限截断/拒绝，查询超时后取消，从库故障返回明确错误 |
| 图表 | 图表标签、顺序、数值与查询原始行逐项一致；0 和 null 正确区分；样本不足展示说明 |
| 精算结果 | 使用基准 SQL 评估工具选择、参数准确率、数值一致性、图表一致性及非法调用拦截；本阶段仅推演，实际模型、从库查询与 UI 图表实现待下一阶段 |

## 两年汇总

前端“完整两年”使用 `[2024-01-01, 2026-01-01)`。航班按始发地计划出发日统计，资金按 UTC 入账日统计。日、月、航司分组都可覆盖 731 天。GET 准点率与结算按日默认返回最多 731 行，Agent 工具保持 100 行上限。列表使用 `cursor=` 请求第一页，按日期与 flight_id 取页后关联维表。跨页沿用同一筛选、排序和上次 nextCursor。

### 部署与复算

在仓库根目录用 JDK 21、MySQL Connector/J 和具备创建视图、临时表及写入权限的开发账号执行。连接参数为 DB_URL、DB_USERNAME、DB_PASSWORD，进程变量优先，缺项从 .env 读取。脚本只在团队主库执行。先确认 2024—2025 年 BTS 已清洗入库，共 14,080,679 班，航班标识、航班事实和延误归因已经核对。首次部署会产生大批复制日志，需预留同步窗口。

~~~powershell
$jdbc = "$env:USERPROFILE/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
java -cp $jdbc scripts/backend/RefreshRollup.java
~~~

[刷新程序](../../scripts/backend/RefreshRollup.java) 读取[汇总定义](../../sql/schema/analytics-rollup.sql)和[天气样本定义](../../sql/schema/analytics-weather.sql)。命名锁串行执行。每月在独立事务内重建三种粒度，核对班数后提交。中断后原命令跳过已完成的月份。BTS 源数据修正后，命令末尾追加月份如 `2025-12`，重算该月并重建天气样本。更换数据集时同时调整快照日期、总量检查及页面快捷日期。汇总范围内默认使用已验证的 BTS 静态快照，资金统计使用实时维护的日汇总，关闭汇总时回退流水视图。

等从库复制追平后，再按部署环境向视图定义者授予两张底表的 SELECT，向分析账号授予以下四个视图的 SELECT。保持原有四个视图授权。校验分析账号可读、从库只读、心跳在 60 秒内后，在本机 .env 启用 `ANALYTICS_ROLLUP=true` 并重启后端。默认关闭以兼容仅部署基础视图的环境。

~~~sql
GRANT SELECT ON flight_delay_insurance.v_analytics_rollup TO 'adb_agent'@'%';
GRANT SELECT ON flight_delay_insurance.v_analytics_weather TO 'adb_agent'@'%';
GRANT SELECT ON flight_delay_insurance.v_analytics_rollup_routes TO 'adb_agent'@'%';
GRANT SELECT ON flight_delay_insurance.v_analytics_airports TO 'adb_agent'@'%';
SELECT grain, COUNT(*) AS buckets, SUM(total) AS flights, SUM(eligible) AS eligible,
       SUM(delay_count) AS delayed_flights, SUM(severe) AS severe_flights
FROM v_analytics_rollup GROUP BY grain;
~~~

### 查询口径

- C 保存各航司逐日计数和分钟数。准点率、取消率及平均分钟数从合计的分子分母计算。五类归因仅累计五项均有值的延误航班。
- D 保存逐日航线，M 保存整月航线。完整月份读 M，两端剩余天数读 D。跨月且没有完整月份时只读 D。样本量下限在合并后判断。每条航线先汇总成一行，再关联机场代码和天气事件。
- 天气阈值默认严格大于 120 分钟。自定义非负阈值从 189,008 条正天气延误样本筛选，分母沿用汇总中的天气已知航班。有效到达且晚到不足 15 分钟的航班按天气延误 0 分钟计入。
- 航班号、按航司筛航线、按机场筛航司等更细的交叉筛选使用原始视图，保留 5 秒执行限制。超时可缩小区间。


## 精算问答与图表回归

历史快照覆盖 [2024-01-01, 2026-01-01)。未指定时间的最近 30 天查询使用 [2025-12-02, 2026-01-01)。按年对比应分别查询两个自然年。POST /api/analytics/agent/queries 的 charts 与非空 results 一一对应，chart 兼容旧客户端的末次结果。前端把同维度同指标的柱状图按分类对齐，缺失项显示为横线，保留各次查询的明细表。超过 30 个分类时退回表格，超过 8 个扇区时使用柱状图。

| 工具 | 参数 | 业务口径 |
| --- | --- | --- |
| get_severe_weather_routes | rankBy=MINUTES | 按有效班次天气延误分钟合计排名，默认最低样本 1，不套用严重天气阈值 |
| get_severe_weather_routes | rankBy=RATE 或省略 | 天气延误严格超过阈值的班次除以已知天气班次，默认阈值 120 分钟、最低样本 30 |
| get_settlement_ratios | groupBy=PRODUCT | 按产品代码合并版本，按资金流水 UTC 日统计模拟赔款和保费，分母为零时返回空比率 |

在已有资金、投保和分析表的主库执行一次[产品结算视图脚本](../../sql/schema/analytics-settlement-product.sql)。复制后由运维核对视图定义者对资金流水和关联列的读取权限。定义者需要 insurance_policy 的 policy_id、product_id 和 insurance_product 的 product_id、product_code。仅给分析账号授予新视图的 SELECT。原日汇总视图保持不变。

启用 ANALYTICS_ROLLUP 的环境还需部署[产品日汇总表和增量触发器](../../sql/schema/analytics-settlement-product-daily.sql)，完成[回填、授权和逐日核对](../sql-evidence/four-query-optimizations.md)后再切换应用。按日、月、产品查询均使用产品日汇总，原视图保留用于对账。

### 复现步骤

1. 运行 business 后端，启用团队分析从库、预聚合、条款库和真实模型。生产数据导入和运维操作不在回归脚本内。
2. 设置 FDI_TEST_DIR 为私有测试资料目录，默认 local-docs。课设测试账号.txt 按用户名和密码两列用制表符分隔，含 admin 与 passenger。典型旅客账号.csv 含用户名、密码、示例保单号、理赔号，前五行使用不同旅客并包含已赔取消案例。两个文件均采用 UTF-8，禁止提交。
3. 在仓库根目录运行 python -X utf8 scripts/backend/verify_ai.py。默认访问本机 18080，可用 FDI_TEST_PORT 指定端口。脚本会登录、只读查询、退出，并产生真实模型调用费用。断言或接口失败时以非零状态退出。
4. 管理员在精算分析中依次提交脚本里的饼图、折线图和跨年问题，核对可见图形及两张分年表。自动脚本核对接口图表数据，不判断浏览器像素。

2026-12-21 联调采用远端 MySQL 和本机业务服务。2025 年 12 月 BASIC、STD、PLUS 模拟保费分别为 67200、133560、234920 元，赔款分别为 24100、66600、224700 元，合计与原月报一致。2024 与 2025 航司准点率分别返回 15 和 14 行。历史回放数据可能因后续导入变化，回归按当次月报对账。

## 分析读取和管理员监控

管理员进入精算分析，点击“查看监控”调用 GET /api/analytics/monitor。primary 与 replica 返回连接状态、只读标志、慢日志开关与秒阈值。replica.age 为心跳距今秒数，不能直接等同于复制延迟。汇总启用时附带覆盖行数和最新日期。reports 为最近 200 次实际分析读取的耗时统计，cacheHits 和 reconciliation 统计本次进程启动以来的缓存命中及对账请求。checked 包含 mismatched，另计 missing。重复查看同一账户会重复计数。仅返回聚合指标。

从库分析并行度为 2，公平排队最多 2 秒，超时返回 429。仅开启汇总且命中 BTS 聚合模板时，按 SQL、绑定值及上限合并并发读取。进程内缓存最多 64 项、20 秒，命中时要求原水位距今不足 60 秒。命中不会重新探测从库。资金和明细逐次读取。天气与结算可单独更新。实测见[分析与对账记录](../sql-evidence/reporting-reconciliation.md)。
