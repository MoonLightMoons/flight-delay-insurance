# 公共架构与跨模块接口设计

第二阶段的角色、API 和状态返回以[后端接口手册](backend.md)为准。模型侧的自然语言解析通过受控工具接口读取汇总数据。


- 负责人：hjy（公共架构、查询与精算分析）
- 更新日期：2026-12-21（按远端主库核对 ER 图）
- 范围：五大业务模块共享的数据契约、模块依赖、接口和全局 ER 图
- 依据：[项目 README](../../README.md)、[模块与接口开发约定](../README.md)、[第一阶段计划](../plans/01-data-and-design.md)

远端开发库已部署 24 张表和 10 个视图。下文列出跨模块字段、关联和接口设计。实际建表与事务验证见[航班入库记录](../sql-evidence/flight-import-and-query.md)和[理赔清算记录](../sql-evidence/settlement.md)。接口联审与并发验证进度见第 6 节。

## 1. 开发环境与系统架构

Java 21、Spring Boot 3.5、MyBatis-Plus 后端采用模块化单体。Vue 3、TypeScript 和 Vue Router 前端按 feature 组织。所有业务 HTTP 请求经过 `/api`；开发环境由 Vite 转发。在服务层划分交易与只读数据源，事务跨模块调用采用本地 service 方法。

```mermaid
flowchart LR
    UI["Vue 3 · 总览及五个业务模块"] --> API["Spring Boot /api"]
    API --> F["flight 航班运控"]
    API --> P["policy 保险投保"]
    API --> C["claim 理赔与申诉"]
    API --> M["finance 资金清算"]
    API --> A["analytics 查询与精算"]
    F --> DB[("远端 MySQL 主库")]
    P --> DB
    C --> DB
    M --> DB
    A -->|强一致航班详情| DB
    DB -->|binlog 复制| R[("远端 MySQL 从库")]
    A -->|历史统计和受限查询| R
    A <-->|结构化工具调用| L["大模型服务"]
```

- 主库负责交易、状态更新及写后立即读取。普通航班列表与历史统计读取从库，显式区分实时详情与历史分析；Agent 固定使用单独的从库只读数据源。复制不可用时历史分析返回服务不可用，交易主库不承担 Agent 查询。
- MySQL 使用团队指定的远端实例，前后端在成员本机运行。数据库初始化、DDL、导入和实测通过 MySQL 客户端、应用或团队认可的管理方式连接指定远端库执行。目标 MySQL 版本、主从部署、开发与测试库、连接信息及账户权限由数据库负责人统一确认。
- 各模块依照后端 `com.flightdelayinsurance.module.<module>` 和前端 `src/features/<module>` 目录组织。公共响应及业务异常沿用 `common/api`、`common/exception`。不能跨模块直接修改其他模块拥有的 Mapper 数据，必要的状态变更由所属服务协调。

### 1.1 启动与环境对齐

| 项目 | 约定 |
| --- | --- |
| JDK | 21；用 `java -version` 和在 `backend/` 执行 `.\mvnw.cmd -v` 检查实际使用的 JDK |
| Node.js / npm | 20.19 系列或 >=22.12（以 `frontend/package.json` 的 engines 为准）；使用锁文件执行 `npm ci` |
| 后端 | 在 `backend/` 执行 `.\mvnw.cmd test` 和 `.\mvnw.cmd spring-boot:run`，默认 8080 |
| 前端 | 在 `frontend/` 执行 `npm ci`、`npm run build`、`npm run dev`，默认 5173 |
| 配置 | `DB_URL`、`DB_USERNAME`、`DB_PASSWORD` 配置为团队远端开发库；`SERVER_PORT`、`API_PROXY_TARGET` 沿用 README；实际凭据由环境变量注入 |
| 连接验证 | 后端 `GET http://localhost:8080/api/health`；前端代理 `GET http://localhost:5173/api/health` |

本机验证见第 7 节。若组员无法构建，先检查 `JAVA_HOME`、`PATH`、JDK/Node 版本和当前工作目录，依赖下载失败时查看 Maven Wrapper 与 npm 的网络/代理配置。端口被占用则修改 `SERVER_PORT`，同步设置 `API_PROXY_TARGET`，按 Vite 实际输出地址访问。健康检查正常但业务接口无法访问数据库时，核对远端数据库地址、端口、网络连通性、账户权限和 JDBC 配置。当前骨架允许无数据库启动，健康检查只表示应用进程可用。

## 2. 公共数据契约

### 2.1 核心关联标识

数据库内部主键与关联标识统一使用有符号 `BIGINT`，取正整数；Java 使用 `Long`，API JSON 使用十进制字符串（例如 `"10001"`），TypeScript 使用 `string`，避免超过 JS 安全整数范围时丢失精度。所有标识由所属模块生成，通常采用数据库自增主键；客户端、其他模块和导入程序不得自行重编号或复用已分配 ID。业务单号另设唯一字段。

| 字段 | 所属模块 / 主实体 | 业务含义与跨模块关联 |
| --- | --- | --- |
| `flight_id` | flight / `flight_identity` | 单次具体航班实例的全局标识；保单、运控日志、航班明细与归因记录均以它关联 |
| `passenger_id` | policy / `passenger` | 旅客唯一标识；保单、钱包引用。理赔与申诉通过保单获取旅客 |
| `product_id` | policy / `insurance_product` | 模拟产品标识，保单引用并保存生效条款快照 |
| `policy_id` | policy / `insurance_policy` | 一次投保签发的保单标识；理赔及保费流水关联 |
| `claim_id` | claim / `insurance_claim` | 单份保单唯一理赔案件；申诉和赔付流水关联 |
| `appeal_id` | claim / `claim_appeal` | 单次申诉记录，可对同一案件记录多次申请及结果 |
| `wallet_id` | finance / `passenger_wallet` | 旅客电子钱包标识，每位旅客最多一个钱包 |
| `reserve_id` | finance / `insurance_reserve` | 保司准备金池标识；资金记录及产品所属结算池关联 |
| `transaction_id` | finance / `fund_transaction` | 单次资金流水的标识；与保费/理赔业务标识建立幂等关系 |
| `carrier_id`、`airport_id`、`aircraft_id` | flight / 基础资料 | 内部标识，BTS 原始航司/机场代码、飞机尾号作为独立业务字段保留 |

核心表引用关系优先使用数据库 FK、`NOT NULL`、`UNIQUE`、`CHECK`；业务主键/外键双方类型一致。历史记录及已签发保单使用停用/终态管理，受引用的基础数据禁止物理删除，外键采用限制删除。

### 2.2 千万级航班分区与全局引用

MySQL InnoDB 分区表不支持外键或作为外键被引用，且分区列须包含于每个唯一键内。参考 MySQL 8.4 官方手册 [分区与存储引擎限制](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/partitioning-limitations-storage-engines.html) 和 [分区键与唯一键规则](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/partitioning-limitations-partitioning-keys-unique-keys.html)。实际表结构见[航班 DDL](../../sql/schema/flight.sql)。

- `flight_identity` 为非分区 InnoDB 标识表，`flight_id BIGINT PRIMARY KEY`，同时保存不可变 `flight_date DATE`。自然唯一键 `uk_flight_identity_natural` 为 `(data_source, flight_date, carrier_id, flight_number, origin_airport_id, destination_airport_id, scheduled_departure_local)`，上述自然键字段均须非空，无法确认自然键的记录进入清洗待核查队列，使用唯一约束避免重复导入。BTS 重复与冲突样本需按原始字段核对，不能直接覆盖不同航班。
- `flight_schedule` 为事实主表，按 `flight_date` 使用 `RANGE COLUMNS` 月度分区，主键 `(flight_date, flight_id)`，包含机场、航司、时刻、状态和到达/出发延误等字段。所有其他唯一键必须含 `flight_date`。数据来源、日期及航司/机场标识等重复字段用于分区裁剪及索引检索；它们与标识表的值须强一致。
- 新建与导入在同一事务内取得或插入标识记录，按其确定的日期写入唯一航班明细；重试按自然键复用 ID。日期修正须由运控服务检查引用后同步变更，日常更新不得改变自然键或路由日期。导入批次核对标识与明细一一对应、航司/机场合法，以及同一 `flight_id` 不跨日期重现；异常进入待核查记录。
- 保单等非分区业务表以 `flight_id` 外键引用 `flight_identity`；读取明细用标识表的 `flight_date` + `flight_id` 定位分区表，避免按 ID 扫描全分区。分区事实表中的关联由写入服务、同事务导入与定期一致性核验实现。
- 航班归因表 `flight_delay_cause` 使用 `flight_id` 主键并外键引用标识表，每个航班最多一条归因记录（五类分钟值），分析使用一对零或一连接，避免航班计数膨胀。航班主表的 `COUNT(*)` 用于千万级真实数据验收，模拟航班另按来源区分；实际 BTS 记录数以来源过滤核验。

### 2.3 字段与时间约定

| 数据类别 | MySQL / Java | API 及业务规则 |
| --- | --- | --- |
| 金额、余额、保费、赔付 | `DECIMAL(19,2)` / `BigDecimal` | JSON 定点字符串，如 `"128.50"`；同一结算业务使用同一币种，初版模拟产品 CNY，币种 `CHAR(3)`；金额非负，以明确的账务方向表示收支；禁止浮点金额计算 |
| 航班业务日期 | `DATE` / `LocalDate` | `YYYY-MM-DD`，按始发机场当地计划出发日（BTS `FlightDate`）；查询按此分区日期筛选 |
| 航班与系统时刻 | `DATETIME(3)` / `Instant` | 可确定的绝对时间以 UTC 存储，接口用 ISO 8601 UTC（如 `2025-03-01T12:30:00Z`），同时保留必要的来源地本地时间与机场 IANA 时区 |
| 创建/更新/业务发生时间 | `created_at`、`updated_at`、`occurred_at` | 数据库会话与应用统一 UTC。历史导入时间与航班发生时间分别表达；发生时间未知允许 NULL |
| 延误、归因时长 | `INT` / `Integer` | 分钟整数；`arrival_delay_minutes` 保留提前到达负数，五类归因分钟数 >=0；缺失为 `null`，取消/备降不填造延误 |
| 状态、来源 | `VARCHAR(32)` / Enum | JSON 使用大写英文枚举；数据库 CHECK 或服务验证合法值。航班来源 `BTS` / `SIMULATED`；模拟数据与历史真实统计区分 |
| 比率与计数 | `DECIMAL` / `BigDecimal`；`BIGINT` / `Long` | 航班类比率范围 0–1（结算赔付比可超过 1），统计响应保留四位小数，空分母为 null；计数为 JSON 数字（服务校验安全整数范围），前端格式化百分比 |

BTS 原始 HHMM 属于当地钟表时刻。跨午夜、时区、夏令时和 `2400` 由航班运控按原始字段与机场时区清洗，无法可靠转换的绝对时刻置空并保留来源信息；历史到达延误优先使用 BTS `ArrDelay`，不得直接用两个当地 HHMM 相减。

数据库字段统一小写 snake_case，Java/TypeScript/JSON 统一 lowerCamelCase，例如 `flight_id` → `flightId`；名称与单位须显式，如 `arrivalDelayMinutes`、`premiumAmount`。字符集采用 utf8mb4，所有数据库表采用 InnoDB。旅客隐私字段仅按本人或具备权限的业务角色查询，分析工具只使用非识别性字段及聚合。

### 2.4 公共状态枚举与流转

以下为跨模块依赖使用的最小状态集合。各模块可补充内部细分状态，涉及其他模块的值需先协调。

| 实体 / 字段 | 枚举值 | 流转及约束 |
| --- | --- | --- |
| 航班 / `status` | `SCHEDULED`, `DEPARTED`, `ARRIVED`, `CANCELLED`, `DIVERTED` | SCHEDULED → DEPARTED → ARRIVED，或取消/备降终态；历史导入允许直接标记终态。状态修正必须留日志 |
| 航班 / `delay_status` | `UNKNOWN`, `ON_TIME`, `DELAYED` | 与生命周期分别表达；完成且已知到达延误时 <15 分钟为 ON_TIME，>=15 为 DELAYED；取消/备降及缺失实际数据为 UNKNOWN。实时预计延误另字段 |
| 产品 / `status` | `DRAFT`, `ACTIVE`, `INACTIVE` | 仅 ACTIVE 接受新投保；下架不影响已签发保单快照 |
| 保单 / `status` | `PENDING`, `ACTIVE`, `EXPIRED`, `CANCELLED` | 投保验证与保费结算成功后 ACTIVE。失效时间按快照；判定理赔资格按事件发生时的生效区间，不能因异步处理时已过期而遗漏 |
| 理赔 / `status` | `PENDING`, `APPROVED`, `REJECTED`, `PAID` | PENDING → APPROVED/REJECTED；申诉审核可使 REJECTED 返回 PENDING；资金清算成功后 APPROVED → PAID，PAID 禁止重复结算 |
| 申诉 / `status` | `SUBMITTED`, `REVIEWING`, `ACCEPTED`, `REJECTED` | SUBMITTED → REVIEWING → ACCEPTED/REJECTED；已结束申诉保留审计历史 |
| 资金流水 / `business_type` | `PREMIUM`, `PAYOUT` | 保费与赔付流水为已提交交易，采用追加记录；账户视角的 `direction` API 字段采用 `IN` / `OUT`，由业务类型和账户侧推导 |

分析使用 15 分钟统计阈值，保险赔付使用保单快照内独立的阈值、取消条件及免责规则。例如 15 分钟迟到不必然符合 120 分钟赔付档。航班状态变更事件应包含 `flightId`、`eventId`、`version`、`status`、`arrivalDelayMinutes`、`occurredAt` 及归因信息；是否满足最终触发条件由 claim 模块判断。

## 3. 全局 ER 图

![航班、投保、理赔、资金与分析表关系总览](er-overview.svg)

[打开矢量总图](er-overview.svg) · [建表脚本](../../sql/schema/) · [分析与对账验证](../sql-evidence/reporting-reconciliation.md)

2026-12-21 按主库元数据核对了 **24 张表、184 个字段、25 个外键约束和 10 个视图**。原有 15 张核心表之外，由 [backend.sql](../../sql/schema/backend.sql) 增加 5 张表，另有 4 张分析表。视图不计入实体数。

| 数据域 | 表数 | 实体表 |
| --- | ---: | --- |
| 航班、计划与运控 | 8 | `carrier`、`airport`、`aircraft`、`flight_identity`、`flight_schedule`、`flight_delay_cause`、`flight_plan_utc`、`flight_operation_log` |
| 旅客、登录与投保 | 5 | `app_user`、`app_session`、`passenger`、`insurance_product`、`insurance_policy` |
| 判责、分发与申诉 | 3 | `claim_dispatch`、`insurance_claim`、`claim_appeal` |
| 双边流水与余额快照 | 4 | `passenger_wallet`、`insurance_reserve`、`fund_transaction`、`account_checkpoint` |
| 航班聚合、结算与复制心跳 | 4 | `analytics_rollup`、`analytics_weather`、`analytics_settlement_product_daily`、`analytics_watermark` |

下图中，实线表示物理外键，虚线表示逻辑关联。双竖线表示恰好一条，圆圈表示允许零条，叉形表示多条。跨图引用只展示表名。PK 为主键，同表多个 PK 字段组成联合主键。FK 为外键，UK 仅标单列唯一键，字段类型省略长度和精度。

### 3.1 航班、计划与运控

标识表用两个机场外键区分起点和终点。月分区明细按 `(flight_date, flight_id)` 定位，飞机可空。标识与明细的一一对应由导入和写入事务维护。模拟计划的 `created_by` 指向系统账号。运控日志按 `(flight_id, version)` 防重。

```mermaid
erDiagram
    flight_identity ||--o| flight_delay_cause : "归因"
    carrier ||--o{ flight_identity : "执飞"
    airport ||--o{ flight_identity : "到达"
    airport ||--o{ flight_identity : "起飞"
    flight_identity ||--o{ flight_operation_log : "记录"
    flight_identity ||--o| flight_plan_utc : "计划"
    app_user ||--o{ flight_plan_utc : "创建"
    flight_identity ||..|| flight_schedule : "日期与标识"
    aircraft o|..o{ flight_schedule : "执行航班"
    carrier {
        bigint carrier_id PK
        int bts_dot_id UK "可空"
        varchar bts_carrier_code
        varchar carrier_name "可空"
    }
    airport {
        bigint airport_id PK
        int bts_airport_id UK "可空"
        varchar airport_code
        varchar airport_name "可空"
        varchar time_zone "可空"
    }
    aircraft {
        bigint aircraft_id PK
        varchar tail_number UK
        varchar aircraft_type "可空"
    }
    flight_identity {
        bigint flight_id PK
        date flight_date
        varchar data_source
        bigint carrier_id FK
        varchar flight_number
        bigint origin_airport_id FK
        bigint destination_airport_id FK
        datetime scheduled_departure_local
    }
    flight_schedule {
        date flight_date PK
        bigint flight_id PK
        varchar data_source
        bigint carrier_id
        bigint origin_airport_id
        bigint destination_airport_id
        bigint aircraft_id "可空"
        datetime scheduled_departure_local
        smallint scheduled_departure_hhmm
        smallint scheduled_arrival_hhmm
        smallint actual_departure_hhmm "可空"
        smallint actual_arrival_hhmm "可空"
        datetime actual_departure_at_utc "可空"
        datetime actual_arrival_at_utc "可空"
        int departure_delay_minutes "可空"
        int arrival_delay_minutes "可空"
        varchar status
        varchar delay_status
        char cancellation_code "可空"
        bigint version
    }
    flight_delay_cause {
        bigint flight_id PK, FK
        int carrier_delay_minutes "可空"
        int weather_delay_minutes "可空"
        int nas_delay_minutes "可空"
        int security_delay_minutes "可空"
        int late_aircraft_delay_minutes "可空"
    }
    flight_plan_utc {
        bigint flight_id PK, FK
        datetime departure_at
        datetime arrival_at
        bigint created_by FK
    }
    flight_operation_log {
        bigint event_id PK
        bigint flight_id FK
        bigint version
        varchar operator_ref
        varchar previous_status
        varchar status
        json change_detail
        datetime occurred_at
    }
```

### 3.2 旅客、登录与投保

只有旅客角色关联旅客档案，`app_user.passenger_id` 可空且唯一。产品按 `(product_code, terms_version)` 区分版本。保单冻结条款和准备金归属，`(passenger_id, flight_id)` 防止重复投保，`(passenger_id, request_id)` 支持幂等重试。

```mermaid
erDiagram
    app_user ||--o{ app_session : "登录"
    passenger o|--o| app_user : "绑定"
    flight_identity ||--o{ insurance_policy : "承保"
    passenger ||--o{ insurance_policy : "投保"
    insurance_product ||--o{ insurance_policy : "条款版本"
    insurance_reserve ||--o{ insurance_policy : "锁定准备金"
    insurance_reserve ||--o{ insurance_product : "提供资金"
    app_user {
        bigint user_id PK
        varchar username UK
        char password_hash
        varchar role_code
        bigint passenger_id FK, UK "可空"
        tinyint enabled
    }
    app_session {
        binary token_hash PK
        bigint user_id FK
        datetime expires_at
    }
    passenger {
        bigint passenger_id PK
        varchar account_ref UK
        varchar display_name
        varchar status
        datetime created_at
    }
    insurance_product {
        bigint product_id PK
        bigint reserve_id FK
        varchar product_code
        varchar product_name
        varchar terms_version
        decimal premium_amount
        char currency
        int cutoff_minutes
        int delay_threshold_minutes
        decimal payout_amount
        decimal cancellation_amount
        int coverage_hours
        varchar exclusion_text
        varchar status
        datetime created_at
    }
    insurance_policy {
        bigint policy_id PK
        bigint passenger_id FK
        bigint flight_id FK
        bigint product_id FK
        bigint reserve_id FK
        char request_id
        char request_hash
        decimal premium_amount
        char currency
        json terms_snapshot
        datetime created_at
        datetime effective_at "可空"
        datetime expires_at
        varchar status
    }
```

### 3.3 判责、分发与申诉

每个事件最多有一条分发任务，`after_policy_id` 是续跑游标。一个事件可支撑多件理赔，每份保单最多一件理赔。案件可有多次历史申诉，生成列 `open_claim_id` 的唯一约束限制同时在办的申诉。

```mermaid
erDiagram
    insurance_claim ||--o{ claim_appeal : "申诉"
    flight_operation_log ||--o| claim_dispatch : "分发"
    flight_operation_log ||--o{ insurance_claim : "判责"
    insurance_policy ||--o| insurance_claim : "出险"
    claim_dispatch {
        bigint event_id PK, FK
        bigint after_policy_id
        tinyint completed
        datetime next_attempt
    }
    insurance_claim {
        bigint claim_id PK
        bigint policy_id FK, UK
        bigint event_id FK
        varchar status
        varchar reason_code
        decimal payout_amount
        varchar reviewer_ref "可空"
        varchar review_note "可空"
        datetime created_at
        datetime updated_at
        datetime paid_at "可空"
    }
    claim_appeal {
        bigint appeal_id PK
        bigint claim_id FK
        char request_id
        char request_hash
        varchar reason
        varchar evidence_ref "可空"
        varchar status
        varchar reviewer_ref "可空"
        varchar review_note "可空"
        datetime submitted_at
        datetime reviewed_at "可空"
        bigint open_claim_id UK "可空"
    }
```

### 3.4 双边流水与余额快照

`PREMIUM` 从钱包转到准备金，`PAYOUT` 反向转账。`(business_type, policy_id)` 限制每张保单同类流水至多一笔。保费的 `claim_id` 为空，赔款用 `(claim_id, policy_id)` 复合外键校验案件归属。每条快照仅关联钱包或准备金之一，账户与 `as_of` 联合唯一。

```mermaid
erDiagram
    passenger_wallet o|--o{ account_checkpoint : "钱包快照"
    insurance_reserve o|--o{ account_checkpoint : "准备金快照"
    insurance_claim o|--o| fund_transaction : "赔付归属"
    insurance_policy ||--o{ fund_transaction : "结算"
    insurance_reserve ||--o{ fund_transaction : "记账"
    passenger_wallet ||--o{ fund_transaction : "记账"
    passenger ||--o| passenger_wallet : "拥有"
    passenger_wallet {
        bigint wallet_id PK
        bigint passenger_id FK, UK
        char currency
        decimal balance_amount
    }
    insurance_reserve {
        bigint reserve_id PK
        char currency
        decimal balance_amount
    }
    fund_transaction {
        bigint transaction_id PK
        bigint reserve_id FK
        bigint wallet_id FK
        bigint policy_id FK
        bigint claim_id FK, UK "可空"
        varchar business_type
        char currency
        decimal amount
        datetime occurred_at
    }
    account_checkpoint {
        bigint checkpoint_id PK
        bigint wallet_id FK "可空"
        bigint reserve_id FK "可空"
        datetime as_of
        decimal balance_amount
    }
```

### 3.5 航班聚合、结算与复制心跳

分析表不设物理外键。`analytics_rollup` 按航司日 C、航线日 D、航线月 M 聚合，未使用的维度填 0。天气样本来自 BTS 有效到达且晚到至少 15 分钟、天气延误大于 0 的航班。产品日汇总由流水插入触发器在同一事务中更新。心跳独立维护，用于判断从库数据是否足够新。

```mermaid
erDiagram
    flight_schedule ||..o| analytics_weather : "天气样本"
    insurance_product ||..o{ analytics_settlement_product_daily : "产品维度"
    analytics_rollup {
        char grain PK
        date flight_date PK
        smallint carrier_id PK
        int origin_airport_id PK
        int destination_airport_id PK
        int total
        int eligible
        int delay_count
        int cancelled
        int diverted
        bigint positive_minutes
        bigint delayed_minutes
        int weather_known
        int weather_events
        int severe
        int cause_known
        bigint carrier_minutes
        bigint weather_minutes
        bigint nas_minutes
        bigint security_minutes
        bigint late_minutes
    }
    analytics_weather {
        date flight_date PK
        bigint flight_id PK
        int origin_airport_id
        int destination_airport_id
        int minutes
    }
    analytics_settlement_product_daily {
        date settled_on PK
        bigint product_id PK
        char currency PK
        bigint premium_count
        decimal premium_amount
        bigint payout_count
        decimal payout_amount
    }
    analytics_watermark {
        tinyint id PK
        datetime as_of
    }
```

### 3.6 分析视图与数据来源

| 读取路径 | 对应视图 |
| --- | --- |
| 航班、延误归因和机场 | `v_analytics_flights`、`v_analytics_delay_causes`、`v_analytics_airports` |
| 航班汇总与天气样本 | `v_analytics_rollup`、`v_analytics_rollup_routes`、`v_analytics_weather` |
| 流水日统计、产品明细聚合和产品日汇总 | `v_analytics_settlement_daily`、`v_analytics_settlement_product`、`v_analytics_settlement_product_daily` |
| 复制心跳 | `v_analytics_watermark` |

[两年航班汇总](../../sql/schema/analytics-rollup.sql)读取航班明细与延误归因，[天气样本](../../sql/schema/analytics-weather.sql)保留可重新设定阈值的分钟值。[产品日汇总](../../sql/schema/analytics-settlement-product-daily.sql)从流水经保单取得产品编号，视图再关联产品编码。账户对账始终读取主库快照与流水。

## 4. 模块依赖与事务边界

| 调用方 → 提供方 | 依赖契约 |
| --- | --- |
| policy → flight | 按 `flightId` 读取强一致航班详情、校验可投保计划航班，取得 `flightDate`；BTS 已完成历史记录用于精算分析，模拟计划航班用于业务演示 |
| policy → finance | 同一主库事务内校验钱包余额、扣保费、准备金入账、登记唯一流水、更新保单生效 |
| flight → claim | 运控更新航班事实、版本、归因与运控日志同事务提交；提交后通知理赔，允许失败重试，由日志事件作为待处理依据 |
| claim → policy | 读取生效保单与条款快照，按事件发生时间、终态及赔付规则判定，以 `policy_id` 唯一键生成/复用案件 |
| claim → finance | 同一主库事务内条件锁定 APPROVED 理赔、扣准备金、增加钱包余额、登记幂等流水、将理赔置为 PAID |
| analytics → flight / policy / claim / finance | 按授权读取航班和聚合业务事实，使用明确定义的统计粒度，避免连接造成重复计数。具体查询见 [精算分析设计](analytics.md) |

交易写入统一事务边界，重复请求先识别幂等业务键并按原结果返回，业务状态不允许时返回冲突。保费或赔付任一步失败整体回滚，包括流水与状态；余额更新应采用原子条件更新（余额充足）并检查影响行数。保单/理赔、准备金、钱包按统一顺序获取所需行锁（业务记录 → 准备金 → 钱包；同类别多个记录按 ID 升序），遇到死锁由服务在整个事务边界有限重试。运控日志事件收到重复或旧版本时，claim 以最新事实、事件版本及案件唯一键进行判定，不能生成第二笔赔付。具体实现和失败恢复由投保、理赔与资金清算负责人联合评审。

## 5. 公共 RESTful 接口契约

### 5.1 路径及资源职责

现有健康接口为 `GET /api/health`。以下业务端点为阶段一初版命名约定，详细字段由对应设计补齐。使用复数、名词资源，小写 kebab-case；业务操作以资源或子资源体现。

| 模块 | 方法 / 路径 | 主要语义 |
| --- | --- | --- |
| flight / analytics 查询 | GET `/api/flights`、GET `/api/flights/{flightId}` | 航班检索与详情，列表由查询与精算分析模块提供，详情与字段口径由航班运控模块维护 |
| flight | POST `/api/flights`、PATCH `/api/flights/{flightId}/operations` | 创建模拟航班、提交运控变更（携带当前 version） |
| flight | GET `/api/carriers`、GET `/api/airports`、GET `/api/aircraft`、GET `/api/flights/{flightId}/operations` | 基础筛选项、运控日志 |
| policy | GET/POST `/api/insurance-products`、PATCH `/api/insurance-products/{productId}` | 产品列表、创建及更新状态 |
| policy | GET/POST `/api/policies`、GET `/api/policies/{policyId}` | 投保下单、保单列表及详情 |
| claim | GET `/api/claims`、GET `/api/claims/{claimId}`、POST `/api/claims/{claimId}/appeals` | 理赔查询及申诉提交 |
| claim | GET `/api/appeals`、PATCH `/api/appeals/{appealId}` | 申诉列表及审核状态变更 |
| claim | POST `/api/internal/claim-events`、PATCH `/api/claims/{claimId}` | 内部事件触发、审核员核验案件 |
| finance | GET `/api/wallets/{walletId}`、GET `/api/reserves`、GET `/api/fund-transactions` | 钱包、准备金、资金流水 |
| finance | GET `/api/finance/reconciliation` | 按日期、账户查看对账结果；结算写入由主库内部服务调用 |
| analytics | GET `/api/analytics/on-time-rates`、GET `/api/analytics/route-delay-rates`、GET `/api/analytics/delay-causes`、GET `/api/analytics/severe-weather-routes` | 历史准点率、航线延误率、归因与严重天气排名 |
| analytics | GET `/api/analytics/route-risk`、GET `/api/analytics/settlement-ratios`、POST `/api/analytics/agent/queries` | 风险指标、资金精算及自然语言分析 |

同一业务资源禁止多个模块重复定义相同 HTTP 路径。航班筛选、统计与 Agent 复用 analytics 服务的查询口径；投保、理赔读取所属模块服务。通过所属角色与资源归属做后端授权，身份从认证上下文取值，旅客不可通过传入他人 passengerId 访问其钱包或保单。当前骨架未实现认证与授权，详细实现留待编码阶段。

### 5.2 请求、分页与响应

- JSON 采用 UTF-8，`Content-Type: application/json`。GET 过滤参数用 camelCase，时间区间统一 `dateFrom`（包含）与 `dateTo`（排除），例如 2025-01-01 至 2025-02-01 表示 1 月整月。筛选参数可组合，明确参数类型校验、必填及范围。
- 通用列表参数 `page=1`、`pageSize=20`，页码从 1 开始，`pageSize` 范围 1–100。排序参数 `sortBy`（服务端允许的字段）与 `sortOrder=asc|desc`，同值以业务主键补充稳定排序；越界参数返回 400。
- 航班千万级列表额外提供游标分页，传 `cursor`、`pageSize`，游标为服务端签名或可复核的、不透明的上一页排序键与筛选条件；与 page 模式互斥。深分页优先使用游标，详见 [analytics.md](analytics.md)。游标模式不要求每次执行全量 COUNT。
- 创建保单、提交申诉等可重试的写请求携带 `Idempotency-Key`（客户端生成 UUID）。所属业务记录保存该请求标识与必要的请求摘要，在调用人和资源范围内唯一；同一键、同一请求返回原结果，同一键、不同内容返回 409。业务唯一约束仍用于防止不同请求键造成重复投保和重复赔付。
- 普通 GET/POST/PATCH 返回 200 并携带 `ApiResponse<T>`；无业务数据可以返回 `data: null`。创建成功可采用 201，仍使用同一成功体。列表空结果返回 `items: []`。

列表响应示例（普通分页）：

```json
{
  "code": 0,
  "message": "OK",
  "data": {
    "items": [{ "policyId": "90001", "flightId": "10001", "status": "ACTIVE", "premiumAmount": "30.00" }],
    "page": 1,
    "pageSize": 20,
    "total": 1
  }
}
```

游标响应使用 `items`、`pageSize`、`hasMore`、`nextCursor`（末页为 null）。历史分析响应附带数据范围、统计口径版本及 `dataAsOf`（来源批次/从库可见数据的水位时间；未知为 null，明确说明）。

### 5.3 错误处理

沿用已实现的 `ApiResponse<T>(code, message, data)`，成功业务码 0，失败码等于 HTTP 状态码、`data: null`。业务异常由 `BusinessException(HttpStatus, message)` 和 `ApiExceptionHandler` 处理。未来编码时应补足通用运行时异常的统一处理，以及认证模块的标准错误返回；记录服务器诊断日志，客户端仅获可读错误。

| HTTP / code | 使用场景 |
| --- | --- |
| 400 | 请求字段、查询时间范围、分页、状态枚举或 JSON 格式错误 |
| 401 / 403 | 未认证 / 无资源操作权限或超出 Agent 工具授权 |
| 404 | ID 对应资源不存在 |
| 409 | 重复投保、余额不足、状态冲突或航班更新版本不匹配；同一幂等请求重试返回已有结果 |
| 429 | 查询或模型调用频率超过上限 |
| 500 | 未知内部异常，返回通用消息 |
| 503 / 504 | 从库或模型服务不可用 / 查询或上游调用超时 |

例如重复投保返回 HTTP 409：

```json
{ "code": 409, "message": "该旅客已购买此航班的航延险", "data": null }
```

前端继续使用 `src/api/http.ts` 调用，业务路径传入 `/flights` 等，公共封装负责拼接 `/api`。错误文案优先展示后端 message，主动重试交易时沿用同一业务幂等键。

## 6. 启动对齐与第 2 天汇总清单

各模块已提供初稿，以下依赖按现有 DDL 和接口核对，跨模块联审及隔离库验证进度见[联合验证记录](../sql-evidence/settlement.md)。

| 待核对设计/负责人 | 必须核对的内容 | 初版解决方式 | 当前状态 |
| --- | --- | --- | --- |
| `flight.md`、`flight.sql`（航班运控 / tyj） | 航班唯一粒度、`flight_id`、日期分区、机场/航司标识、BTS 清洗、状态与五类归因 | 全局标识表＋分区明细；统一到达延误与有效样本口径 | 已完成全量入库核验 |
| `policy.md`、`policy.sql`（保险投保 / hjw） | 旅客/产品/保单 ID、重复投保唯一键、保单状态、条款与保费 | FK 引用航班标识；快照包含准备金归属及赔付规则；保费事务 | 初稿已编写，待联审 |
| `claim.md`、`claim.sql`（理赔与申诉 / zcx） | `claim_id`、保单关系、触发事件、申诉状态、幂等唯一键 | 每保单最多一理赔；通过保单追溯旅客与航班；结算后 PAID | 初稿已编写，待联审 |
| `finance.md`、`finance.sql`（资金清算 / hgj） | 钱包/准备金/流水 ID、金额币种、业务唯一键、锁顺序、主从账户 | DECIMAL 精确核算；统一双边结算流水；主库事务与从库 Agent 账号 | 初稿已编写，待联审 |
| `analytics.md`（公共架构与精算分析 / hjy） | 与公共契约一致的过滤条件、状态、数据粒度、统计输出及查询工具 | 公共 ID 字符串、日期半开区间、15 分钟到达延误标准、授权从库聚合 | 初稿已编写 |

后续联审清单

- [ ] 对照已部署的 DDL 核对各模块 Java 类型与接口序列化，重点检查 BIGINT 标识和定点金额。
- [ ] 联调运控更正事件，核对分区日期、保单快照及理赔关联，验证重复通知与迟到通知。
- [ ] 核对各接口路径、必填入参、分页字段、响应和错误码，确认前端可并行联调。
- [ ] 联审投保/赔付事务、日志事件重试、金额/币种与幂等性；从库范围与 Agent 工具逐项授权。
- [ ] 将已确认项、改动内容、负责人、未决事项写入本表，安排至少一名组员复现启动。完成后更新公共架构与精算分析认领状态。

## 7. 工程基线实测（2026-12-03）

| 检查 | 结果 |
| --- | --- |
| Java / Node / npm | OpenJDK 21.0.11、Node v24.2.0、npm 11.19.1，满足项目构建要求 |
| `.\mvnw.cmd test`（backend 目录） | BUILD SUCCESS，2 项测试通过，0 失败 / 0 错误；覆盖健康检查和未知 API 标准错误响应 |
| `npm ci && npm run build`（frontend 目录） | 安装 54 个包，TypeScript 类型检查、Vite 构建通过；npm 提示 esbuild 安装脚本授权，当前构建成功 |
| 后端启动 | Spring Boot 3.5.16 在 8080 启动；直接健康检查返回 HTTP 200，code=0、data.status=UP |
| 前端启动 | Vite 7.3.8 在 5173 启动，经 /api 代理健康检查返回同样结果 |
| 页面渲染 | 在本地浏览器从工作台逐一点击五个导航链接，`/` 工作台、`/flights` 航班运控、`/policies` 保险投保、`/claims` 理赔管理、`/finance` 资金清算、`/analytics` 精算分析均实际渲染对应标题并显示“后端在线”；五个业务页面均显示现有“模块待开发”占位内容 |
| 数据库连接 | 当日仅检查应用进程。2026-12-17 的远端连接与配置见[数据库环境](../database/environment.md) |

当日单元测试出现 Mockito 动态 agent 和业务 Mapper 尚未定义的警告，构建成功。后续投保页面与条款问答的联调结果见[投保验证](../sql-evidence/policy/README.md)。
