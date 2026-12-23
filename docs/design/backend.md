# 航延险后端联调手册

后端采用 Java 21、Spring Boot 3.5.16、MyBatis-Plus 3.5.18、Spring JDBC 和 MySQL 8。业务服务使用 `business` 配置。HTTP 返回 `{code,message,data}`，业务编号用十进制字符串，金额用两位小数字符串。日期筛选采用左闭右开区间，业务时间为 UTC，航班日期按始发机场当地日期确定。

## 1. 部署与启动

**已有的 15 张正式表**由各模块共用。第二阶段新增结构由数据库负责人先在获准的隔离库部署。团队共享开发库的初始化、批量装载和运维切换按[环境指南](../database/environment.md)执行。运行中的服务不会自动建表。

1. 空库按 `sql/schema` 中的 `flight.sql → reserve.sql → policy.sql → claim.sql → finance.sql` 初始化。已有这五组表时跳过。用 MySQL 客户端执行，保留保单触发器。
2. 选定测试库，运行 [backend.sql](../../sql/schema/backend.sql)。新增登录账号、会话、模拟班次 UTC 计划、理赔任务和对账快照。可先在隔离库测试[到期索引](../../sql/optimization/backend-expiry.sql)，保单量大时启用后台任务前检查执行计划。
3. 在主库部署 [analytics.sql](../../sql/schema/analytics.sql)，复制到从库。基础分析账号只授予四个 `v_analytics_*` 视图的 SELECT。业务账号在主库按职责授权，资金流水表仅 SELECT、INSERT，主库心跳需要 UPDATE。运控、理赔和资金的强一致查询都走主库。
4. 将根目录 [.env.example](../../.env.example) 复制成私有 `.env`。配置 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`。远端 JDBC 使用团队域名、`sslMode=VERIFY_IDENTITY&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`。从库另配 `ANALYTICS_DB_URL`、`ANALYTICS_DB_USERNAME`、`ANALYTICS_DB_PASSWORD`，校验相同。凭据只保存在本机。默认监听回环地址。启用两年汇总前按[汇总部署说明](analytics.md#两年汇总)完成数据核验与授权，再设置 `ANALYTICS_ROLLUP=true` 并重启。
5. 部署分析 SQL 后，`BACKEND_HEARTBEAT=auto` 为默认配置。在配置了分析连接的实例上，每 15 秒刷新主库水位，并通过复制将时间戳传至从库。只负责心跳写入的实例可以显式设为 `true`；多实例部署的其他实例设为 `false`。水位超过 60 秒或从库不可用时拒绝统计，恢复后下次读取即可继续。经确认可在待处理队列上自动清算时开启 `BACKEND_COMPENSATE=true`，默认关闭，每 30 秒扫描未完成事件、已核准待打款案件和到期保单。心跳和补偿使用双线程调度；正常运控请求在提交后同步处理首批 100 张保单，余量由后台或手动重放完成。
6. Windows 安装 JDK 21 及 Python 3 后双击根目录[启动后端](../../启动后端.cmd)。也可以在仓库根目录执行 `python scripts/backend/start.py --build`。已构建时可去掉 `--build`。进程检查为 `GET /api/health`，登录、钱包和统计查询分别验证认证、主库及从库。前端用 `API_PROXY_TARGET` 指向服务地址。

### Nginx 接入

用进程变量 `NGINX_EXE` 指定已安装的 Nginx 程序，`GATEWAY_HOME` 可指定可写的临时目录。默认应用端口 8080，网关端口 18080，均只监听本机。自定义应用端口时给启动进程设置 `SERVER_PORT`，使网关与后端使用相同配置。

```sh
python scripts/backend/gateway.py test
python scripts/backend/start.py --gateway
```

[网关模板](../../deploy/nginx/backend.conf.template)对登录和统计请求分别限流，关闭上游重试，避免网关重放交易。访问日志只记录路径、方法、状态和耗时。网关启用后前端指向 `http://127.0.0.1:18080`。先请求网关的 `/api/health`，再查 `/api/auth/me` 验证 Authorization 转发。此分支的实测范围见[后端验收](../sql-evidence/backend.md)。

## 2. 登录和权限

| 角色 | 可执行操作 | 限制 |
| --- | --- | --- |
| PASSENGER 旅客 | 查航班与在售产品、投保、查本人保单、条款咨询、本人理赔和申诉、本人钱包和流水、指定航线风险 | 身份由会话与 passenger 关联，客户端无法指定他人旅客号 |
| OPERATIONS 运控 | 创建模拟航班、起飞、到达、取消、改降、带依据更正、查日志和重放运控事件 | BTS 历史事实只读，无法改保费、核准赔款或读取私人账户 |
| INSURER 保险管理 | 管理产品版本、查保单、核验理赔、认领和审核申诉、授权账户对账、分析查询和重试已核准的付款 | 金额取自签发快照，审核请求不能自行指定赔付金额 |

`POST /api/auth/login` 的 JSON 字段为 `username`、`password`。响应 data 包含 `accessToken`、`expiresIn=7200` 与 `user`。后续请求头带 `Authorization: Bearer <accessToken>`。用 `GET /api/auth/me` 取得角色、用户号、旅客号和钱包号。用 `POST /api/auth/logout` 撤销令牌。密码用逐用户随机盐和 PBKDF2 摘要，数据库只存令牌散列。日志不输出口令、令牌和正文。

下文的编号和时间用于说明字段，联调时使用上一步真实返回的编号。列表默认 `page=1&pageSize=20`，最大 100。响应 data 包含 `items,page,pageSize,total`。测试请求可直接参考[端到端脚本](../../scripts/backend/verify.py)。

## 3. 一张保单从投保到入账

### 3.1 保险管理端配置产品

`GET /api/reserves?currency=CNY` 取得准备金编号。向 `POST /api/insurance-products` 发送以下正文，创建 DRAFT。用 `PATCH /api/insurance-products/{productId}` 提交 `{"status":"ACTIVE"}` 上架，下架提交 `{"status":"INACTIVE"}`。改价或改条款时创建新版本，旧保单沿用原始快照。产品编码加版本唯一。

```json
{"reserveId":"1","productCode":"STD","productName":"标准版","termsVersion":"1.0",
 "premiumAmount":"20.00","payoutAmount":"200.00","cancellationAmount":"200.00",
 "cutoffMinutes":120,"delayThresholdMinutes":120,"coverageHours":48,"exclusionText":"主动退票除外"}
```

### 3.2 运控端建班，旅客查班投保

`GET /api/carriers`、`GET /api/airports`、`GET /api/aircraft` 返回基础资料。向 `POST /api/flights` 提交未来的模拟班次，使用带可信 IANA 时区的机场。下例的起飞、到达时刻精确到分钟。

```json
{"carrierId":"1","flightNumber":"T7001","originAirportId":"12","destinationAirportId":"16",
 "scheduledDepartureAt":"2030-08-01T14:00:00Z","scheduledArrivalAt":"2030-08-01T16:00:00Z"}
```

旅客在 `GET /api/flights?dateFrom=2030-08-01&dateTo=2030-08-02&originAirportId=12&destinationAirportId=16&carrierId=1&dataSource=SIMULATED` 查班。还可组合 `flightNumber,status,delayStatus`。最多查 731 天。按航班日期与编号排序。深分页首请求传 `cursor=&pageSize=20`，后续带相同筛选条件和 `nextCursor`，不要同时带 page。游标由当前服务实例签名，重启后从首页开始。详情取 `GET /api/flights/{flightId}`。

旅客通过 `GET /api/insurance-products` 比较在售产品。向 `POST /api/policies` 发送 `{"flightId":"10009","productId":"1"}`，请求头加 `Idempotency-Key: 9bdf0ba8-1865-4323-9847-9e77abce312c`。首次请求用新 UUID，网络重试沿用相同 UUID。响应示意如下，完整响应另含签发条款和保障期。

```json
{"code":0,"message":"OK","data":{"policyId":"20","status":"ACTIVE","premiumAmount":"20.00","currency":"CNY"}}
```

同一进程中，旅客、航班、产品与请求号完全相同的并发重试共享一次事务结果。等待线程最多等待 8 秒，超时返回 503，原事务可能仍在执行，客户端须沿用原请求号。事务结束后再次请求会重新核对数据库。跨实例仍通过旅客行锁与唯一约束防重。见[32、64 路投保并发实测](../sql-evidence/policy-concurrency.md)。

在 `GET /api/policies?status=ACTIVE` 查看列表，`GET /api/policies/{policyId}` 核对 `termsSnapshot`。旅客详情按保单号和本人旅客号查询，保险管理员详情按唯一保单号直接查询。同一旅客同一航班换请求号再次购买返回 409。用 `POST /api/policy-questions` 提交 `{"policyId":"20","question":"晚到两小时能赔多少？"}`。正式业务后端核对本人保单，提供签发版本及航班事实，再调用同一 Java 进程内的 `PolicyQuestionService`。按[问答指南](../../scripts/policy/README.md)在业务进程配置 Qdrant、Embedding 和可选模型环境变量。问答兼容接口仅供独立 `rag-acceptance` 验收进程使用，必须显式启用并绑定本机回环地址，在业务 profile 下禁止注册。业务接口不依赖 18084 端口。检索服务未配置或不可用时返回 503，保单查询与清算独立运行。

### 3.3 运控事件触发按单理赔

同一班次连续两次 `PATCH /api/flights/{flightId}/operations`。先从详情读取 version，第二次使用第一次响应的 `data.event.version`。

```json
{"version":0,"status":"DEPARTED","occurredAt":"2030-08-01T14:00:00Z"}
```

```json
{"version":1,"status":"ARRIVED","occurredAt":"2030-08-01T18:00:00Z"}
```

新建模拟班次以实际与计划到达 UTC 之差计算晚到分钟。额外传入 `arrivalDelayMinutes` 时后端核对一致性。原有联调班次没有完整 UTC 计划时，可由运控填报到达延误，缺失转人工。取消事件用 `CANCELLED` 和可选 `cancellationCode`，改降用 `DIVERTED`。终态更正必须提交 `correctionReason`。保障窗口核对首个终态事件发生时间，延误按当前经确认的航班事实计算。

`GET /api/flights/{flightId}/operations` 查看版本日志。响应 `data.claims` 显示 processed、replayed、awaitingPayment、pending。运控已提交但下游中断时，pending 为 true。运控或保险管理可用 `POST /api/internal/claim-events` 和 `{"eventId":"30"}` 重放。旧事件按最新运控版本核验。已付款案件冻结金额，管理端用 `GET /api/claims?changedOnly=true` 查看有后续事件的案件。

### 3.4 查看赔款和申诉

- 用 `GET /api/claims?policyId=20` 找案件，再取 `GET /api/claims/{claimId}`。标准版到达晚 120 分钟时，原始保费 20.00，赔款 200.00，钱包净增加 180.00。准备金不足时保留 APPROVED，核实补足后由保险管理调用 `POST /api/claims/{claimId}/settlements`。
- 另选一班晚到 119 分钟的测试保单，案件为 REJECTED。旅客向 `POST /api/claims/{claimId}/appeals` 提交 `{"reason":"到达时刻有误","evidenceRef":"E9"}` 并附新 UUID。相同请求返回原申诉，同案只允许一份处理中申诉。
- 管理员用 `GET /api/appeals?status=SUBMITTED` 查询，向 `PATCH /api/appeals/{appealId}` 提交 `{"status":"REVIEWING"}` 认领。运控核对凭据，更正至 121 分钟。原审核人提交 `{"status":"ACCEPTED","reviewNote":"已核对更正记录 E9"}`，案件回到 PENDING。驳回申诉用 REJECTED。
- 管理员向 `PATCH /api/claims/{claimId}` 提交 `{"eventId":"最新事件编号","decision":"APPROVED","reviewNote":"航司已更正到达时刻"}`。核验重算签发快照，结论冲突返回 409。经人工核实主动退票时须传 `refundVerified=true`、证据引用 `evidenceRef` 与 REJECTED 结论。

### 3.5 对账

旅客读取 `GET /api/wallets/{walletId}`。用 `GET /api/fund-transactions?walletId=1&policyId=20&from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z` 查保费和赔款。管理端可改用 reserveId，两种账户二选一。可选 `businessType=PREMIUM` 或 `PAYOUT`。以钱包视角，保费 OUT，赔款 IN。准备金视角方向相反。

`GET /api/finance/reconciliation` 接收相同的账户与时间区间。区间按流水入账 UTC 时间计算。实际期末减去期初加净变动即差额。同一只读可重复读事务中，期初取不晚于起点的最近快照，加上从快照到起点的净变动。期末取不早于终点的最近快照，减去从终点到快照的净变动。各段均左闭右开。openingSource 和 closingSource 分别标记精确快照 SNAPSHOT、推算 DERIVED 或缺失 MISSING。openingAnchor 和 closingAnchor 为实际快照 UTC 时间。缺任一侧时差额为 null。推算时差额反映两个快照间的整体偏差，不能据此定位差异发生在所选月份。复核 SQL 见[核对脚本](../../sql/ops/backend-reconcile.sql)。

#### 快照采集与实时核对

当截止时间晚于数据库当前时刻，期末改为同一可重复读事务内读取的账户余额，`closingSource=LIVE`，`closingAnchor` 表示本次读取的 UTC 时间。先读账户建立一致性视图，再读取数据库时钟，按毫秒精度计入截至该时刻已提交的流水。开始时间不能晚于当前。历史区间沿用两侧独立快照，缺期初时依然显示收入、支出和可获取的期末，预计期末与差额留空。

仅保险管理员可调用以下接口。编号用字符串，`reserveId` 和 `walletId` 必须且只能传一个。

- `GET /api/finance/checkpoints?reserveId=1&page=1&pageSize=5` 按时间倒序分页，返回 `asOf` 和 `balanceAmount`。
- `POST /api/finance/checkpoints` 请求体示例为 `{"walletId":"1"}`，只接收账户标识，响应包含 `asOf`。不允许指定时间或金额。

采集使用独立的读已提交短事务，每次只锁一行账户。结算也先锁账户再写流水。采集取得行锁后才读数据库时钟，确保快照时间严格晚于已入账流水。遇到未来流水或时钟异常则拒绝写入。重复时点沿用原记录，唯一索引作为最终约束。启动和 UTC 零点检查准备金、缺快照的钱包及快照后有流水的钱包。候选查询会扫描钱包编号，按账户索引判断是否需要写入。多个实例只启用一个采集任务。任务失败会记日志，后续采集使用实际时间，不回填停机期间的零点。

仓库未提供在线开户入口。通过 SQL 创建账户时需要[开户触发器](../../sql/ops/account-opening-checkpoints.sql)才能在同一事务中自动记录初始余额。迁移已有历史账户时先导入原始快照，再部署触发器，避免把迁移时刻误当开户时刻。应用账号无需 DDL 权限。参见[实测记录](../sql-evidence/account-checkpoints.md)。

## 4. 统计与 AI 工具交接

旅客及其他已登录用户可查指定起降机场的 `GET /api/analytics/route-risk`。其余统计、工具调用须保险管理权限。所有历史查询固定读从库。读不到有效水位或主从延迟超过 60 秒返回 503。工具端点只接受白名单参数，单批最多三次调用，每条 SQL 上限 5 秒，每次至多 100 行，连接池上限 2。

| GET 路径，统一前缀 /api/analytics | 对应工具 | 参数 |
| --- | --- | --- |
| on-time-rates | get_on_time_rates | groupBy 取 CARRIER、DAY 或 MONTH，flightNumber 须配合 carrierId |
| route-delay-rates | get_route_delay_rates | minSampleCount 默认 30 |
| delay-causes | get_delay_causes | 航司、起降机场可选 |
| severe-weather-routes | get_severe_weather_routes | weatherThresholdMinutes 默认 120，严格大于 |
| settlement-ratios | get_settlement_ratios | currency=CNY，按 DAY 或 MONTH 统计 |
| 航班投影用工具调用 | search_flights | 最长 731 天，可筛选航司、机场、状态、航班号 |

每项传 dateFrom、dateTo，分析最长 731 天。API 响应含 `items,dataSource,dataAsOf,metricVersion,rowCount,truncated,warnings`。工具端点为 `POST /api/analytics/agent/tools`，返回各调用的 `rows,columns,queryId` 及上述元数据。AI 侧完成问题理解和图表描述。自然语言入口按[分析设计](analytics.md)由 AI 侧接入。

```json
{"calls":[{"tool":"get_route_delay_rates","parameters":{"dateFrom":"2025-01-01","dateTo":"2025-02-01","minSampleCount":1,"limit":5}}]}
```

统计只纳入 BTS 历史航班。延误率按到达延误 ≥15 分钟的班次除以已到达且延误分钟已知的班次。取消率用全部班次作分母。提前到达计 0 分钟，未完成或缺失剔出均值。完整归因样本单独计数，天气归因未知保留缺失，分母为零返回 null。按流水统计的现金赔付比为期间赔款合计除以保费合计。

## 5. 错误与回归

| HTTP | 调用方处理 |
| --- | --- |
| 400 | 校验日期、正整数编号、UUID、分页及输入体 |
| 401 / 403 | 重新登录或核对业务角色 |
| 404 | 当前身份下没有匹配记录 |
| 409 | 核对投保截止、余额、请求号及版本。版本冲突先刷新详情 |
| 429 | 降低并发频率 |
| 503 / 504 | 检查复制水位、数据库状态或上游服务。分析超时可缩小日期区间 |

重复投保示例为 `{"code":409,"message":"本航班已投保，请查看原保单","data":null}`。开发时在 backend 目录运行 `mvnw.cmd test` 与 `mvnw.cmd clean verify`。端到端回归和验收记录见[测试手册](../../scripts/backend/README.md)及[实测材料](../sql-evidence/backend.md)。
