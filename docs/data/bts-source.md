# S1-02 BTS 航班数据来源与清洗

使用 `Reporting Carrier On-Time Performance (1987-present)` 的 2024 年 1 月至 2025 年 12 月月包。该数据覆盖向 BTS 报告的美国国内直达航班，含取消和改降。文件名为 `On_Time_Reporting_Carrier_On_Time_Performance_1987_present_{year}_{month}.zip`，月份不补零。24 个原包共 709,735,704 字节，直接流式读取 ZIP 内 CSV。[官方月包](https://transtats.bts.gov/PREZIP/) · [BTS 字段和码表](https://www.transtats.bts.gov/DL_SelectFields.aspx?QO_fu146_anzr=b0-gvzr&gnoyr_VQ=FGJ)

基础资料采用 BTS 提供的航司 DOT ID、报告航司代码、机场 ID、机场代码和取消原因码表；飞机尾号来自月包。各月源链接、文件字节数和 SHA-256 由下载命令写入 `sources.csv`。[复现命令](../../scripts/README.md)

| 月份 | 2024 年原始记录 | 2025 年原始记录 |
| --- | ---: | ---: |
| 01 | 547,271 | 539,747 |
| 02 | 519,221 | 504,884 |
| 03 | 591,767 | 600,872 |
| 04 | 582,185 | 583,950 |
| 05 | 609,743 | 605,648 |
| 06 | 611,132 | 611,575 |
| 07 | 634,613 | 631,428 |
| 08 | 619,025 | 602,378 |
| 09 | 582,622 | 562,439 |
| 10 | 615,497 | 605,844 |
| 11 | 575,404 | 570,550 |
| 12 | 590,581 | 582,304 |
| **合计** | **7,079,061** | **7,001,619** |

## 字段映射

| BTS 源字段 | 暂存与目标字段 | 规则 |
| --- | --- | --- |
| `FlightDate` | `flight_date` | 出发机场当地计划日期，须属于月包月份。 |
| `DOT_ID_Reporting_Airline`、`Flight_Number_Reporting_Airline` | `bts_dot_id`、`flight_number` | DOT ID 为正整数，航班号以字符串保留前导零。 |
| `OriginAirportID`、`DestAirportID` | `bts_origin_id`、`bts_destination_id` | 以 BTS 机场 ID 查找内部 `airport_id`。 |
| `CRSDepTime`、`CRSArrTime` | `scheduled_departure_hhmm`、`scheduled_arrival_hhmm` | 各机场当地计划时钟，必填，保留 `2400` 日界标记。 |
| `DepTime`、`ArrTime` | `actual_departure_hhmm`、`actual_arrival_hhmm` | 当地实际时钟，可为空。展示 `2400` 时按 `00:00` 和跨日标记处理。 |
| `DepDelay`、`ArrDelay` | `departure_delay_minutes`、`arrival_delay_minutes` | 有符号分钟，负数代表提前。 |
| `Tail_Number` | `tail_number` | 统一大写，可为空。 |
| `Cancelled`、`Diverted`、`CancellationCode` | `is_cancelled`、`is_diverted`、`cancellation_code` | 标志为 `0/1`，保留独立的取消与改降标志，原因码可空。按公共契约由标志和实绩派生航班状态。 |
| `CarrierDelay`、`WeatherDelay`、`NASDelay`、`SecurityDelay`、`LateAircraftDelay` | `carrier_delay_minutes`、`weather_delay_minutes`、`nas_delay_minutes`、`security_delay_minutes`、`late_aircraft_delay_minutes` | 非负整数分钟，空值与实测 `0` 分别保留。 |
| `Reporting_Airline`、`Origin`、`Dest` | `reporting_carrier_code`、`origin_code`、`destination_code` | 用于初始化航司与机场代码，先按 BTS 数字 ID 关联。 |

候选键由航班日期、航司 ID、航班号、起降机场 ID 和计划出发时间组成。日期把候选键限制在单月，单月保留第一条通过全部校验的记录。格式异常与重复键分别计数，异常清单保留源文件名、CSV 行号、原因和原始键字段。实际时钟和归因空值在 TSV 中写作 SQL 空值标记 `\N`，保留取消与改降航班已有的实际时刻。延误分钟沿用 BTS 字段，起降地点的当地时钟各自解释。

## 全量清洗与入库验收

全量清洗校验读到 **14,080,680** 条，接受 **14,080,679** 条，重复 **0** 条。2024 年 8 月包中 1 条缺少航班号，原始 CSV 第 234,965 行（含表头），保留在异常清单。2024 年 1 月包中的混合大小写尾号 `N360Fr` 经规范化保留。

第二阶段按月生成 TSV，以事务导入基础资料、航班标识、事实与延误归因，再与 `counts.csv` 的 `accepted` 对账。验收查询为 `SELECT COUNT(*) FROM flight_schedule WHERE data_source = 'BTS';`，目标为不少于 10,000,000 条。[导入与核对命令](../../scripts/README.md) · [航班运控设计](../design/flight.md)
