# 保险产品与投保设计

责任人 hjw　｜　基线 [公共设计](common.md)　｜　[条款来源](../ai/rag-sources.md)　｜　[实测](../sql-evidence/policy/README.md)　｜　[复现](../../scripts/policy/README.md)

## 1　从选航班到查保单

1. 产品管理员配置保险责任、保费、准备金池和条款版本。新建为 DRAFT，核对后上架为 ACTIVE，下架为 INACTIVE。改价或改规则新增版本，已签发保单保持原规则。
2. 旅客选具体航班实例。根据 flight_id 在 flight_identity 取得出发日期与始发机场时区，用 (flight_date, flight_id) 查分区表 flight_schedule。航班号跨日复用，不能代替实例主键。仅模拟计划航班可投保，历史 BTS 记录供回放和分析。
3. 服务端取旅客身份、验证产品和航班状态。起飞地当地时刻用机场 IANA 时区换成 UTC。夏令时重叠、缺失时刻或未知时区都暂停受理。购买时和生效前各检查一次截止时间。
4. 在一个主库事务中写待生效保单，收取保费、登记流水、置 ACTIVE。成功才返回保单号。异常回滚全部变更。
5. 旅客查询自己的列表和详情。理赔模块按 policy_id 取保单、条款快照、保障起止时间和准备金归属，后续按航班事件判断赔付，案件与赔付防重由下游完成。

```mermaid
sequenceDiagram
    actor P as 旅客
    participant V as Vue 投保
    participant S as PolicyService
    participant D as MySQL 主库
    participant F as PremiumPort
    P->>V: 确认航班和产品
    V->>S: flightId + productId + 请求号
    S->>D: 锁旅客、查幂等、读当前在售版本和计划航班
    alt 同键且同内容
        D-->>S: 返回已有保单
    else 新请求
        S->>D: 写 PENDING 与快照
        S->>F: collect（同一连接事务）
        F->>D: 准备金、钱包与唯一 PREMIUM 流水
        S->>D: 截止前置 ACTIVE 并提交
    end
    S-->>V: 保单详情或回滚后的错误
```

## 2　项目模拟条款 v1.0

|产品及编码|保费 CNY|到达延误门槛|达到门槛|航班取消|
|---|---:|---:|---:|---:|
|轻享版 BASIC|10.00|≥180 分钟|100.00|100.00|
|标准版 STD|20.00|≥120 分钟|200.00|200.00|
|优享版 PLUS|35.00|≥60 分钟|300.00|300.00|

以上为课程自拟示例。保费与赔付金额不来自 BTS 或公开监管条款。所有档次须在计划起飞前 120 分钟的截止时刻之前完成支付。以 ATL 的 AA9901 为例，当地 09:00 起飞，标准版提前 120 分钟截止。冬季起飞为 14:00 UTC，截止为北京时间 20:00。夏令时起飞为 13:00 UTC，截止为北京时间 19:00。入口校验与扣费完成时均要求严格早于截止时刻。投保窗口和赔付门槛是两个字段。

签发生效时起至原计划起飞后 48 小时止，区间为 [effective_at, expires_at)。保障期内按事件 occurredAt 取值，消息迟到仍检查当时的有效性。ARRIVED 使用带符号的到达延误分钟数 ≥ 快照阈值，CANCELLED 按取消金额，取消与延误最多给付一次。DIVERTED、到达数据缺失转人工。旅客主动退票除外，须有有效退票证据。航班取消与保单取消含义不同。保障期和产品责任均为本模块待联审的模拟设定。

|当前|后继|条件|
|---|---|---|
|PENDING|ACTIVE|钱包扣费、准备金入账及流水均成功且未到截止。支付失败回滚，不留半张保单|
|ACTIVE|EXPIRED|保障截止，按原始事件发生时间核准已发生责任|
|ACTIVE|CANCELLED|仅为将来经授权的撤销预留。涉及退款及撤销时刻的流程待联审|
|EXPIRED、CANCELLED|无|终态仍占用旅客与航班唯一键，初版不开放重投|

当前接口开放签发和查询。到期批处理及撤单退款暂未开放。禁止直接改库模拟退款。

## 3　表设计及约束

```mermaid
erDiagram
    PASSENGER ||--o{ INSURANCE_POLICY : buys
    PASSENGER ||--o| PASSENGER_WALLET : owns
    FLIGHT_IDENTITY ||..|| FLIGHT_SCHEDULE : logical
    FLIGHT_IDENTITY ||--o{ INSURANCE_POLICY : covers
    INSURANCE_RESERVE ||--o{ INSURANCE_PRODUCT : funds
    INSURANCE_RESERVE ||--o{ INSURANCE_POLICY : frozen
    INSURANCE_PRODUCT ||--o{ INSURANCE_POLICY : snapshot
    INSURANCE_POLICY ||--o| INSURANCE_CLAIM : triggers
    INSURANCE_POLICY ||--o{ FUND_TRANSACTION : posts
    INSURANCE_CLAIM o|--o| FUND_TRANSACTION : payout
    PASSENGER_WALLET ||--o{ FUND_TRANSACTION : pays
    INSURANCE_RESERVE ||--o{ FUND_TRANSACTION : receives
```

[完整 DDL](../../sql/schema/policy.sql) 使用 InnoDB、utf8mb4、带符号 BIGINT 自增主键。主键短且追加写入，二级索引携带的定位键也较短。请求 UUID 另列唯一，跨客户端重试可复用。

|表|关键列|设计理由|
|---|---|---|
|passenger|passenger_id、account_ref 唯一、display_name 必填、status|外部账号与内部旅客一一对应，同名旅客由主键区分，停用后不新签|
|insurance_product|product_id、reserve_id 外键、(product_code,terms_version) 唯一|每行一个版本，保费及延误赔付严格正，取消额非负，限制时长、币种、状态|
|insurance_policy|policy_id，旅客、航班标识、产品、准备金四个外键|限制删除，不级联抹去历史。保存签发时的准备金、保费、币种及完整 JSON 快照，明细查询无须读取现行条款|

航班分区表只做逻辑关联，外键目标是未分区的全局标识表。金额一律 DECIMAL(19,2) 与 BigDecimal，接口用两位小数字符串。数据库 CHECK 校验快照必需路径和关键值一致，BEFORE UPDATE 触发器用 OLD、NEW 和 SIGNAL 拒绝改写签发要素和非法状态回退。快照仅由服务端构造，保存产品编号、版本、保费、币种、门槛、两种赔付金额、互斥规则、免责文本、人工核验、投保截止、起飞 UTC、时区、保障时长及准备金编号。保障起止时间独立列存，完整实例见 [example.json](../sql-evidence/policy/integration/example.json)。

## 4　防重、原子性与并发

|保护对象|实现|可现场验证|
|---|---|---|
|重传|UNIQUE(passenger_id,request_id) 与 SHA-256(flightId + 竖线 + productId)|原请求重放复用同号保单，换参数 409。复用时返回该保单当前状态|
|业务重复|UNIQUE(passenger_id,flight_id)|同一航班换产品或换请求号仍拦截|
|账务重复|UNIQUE(business_type,policy_id)|一张保单至多一笔 PREMIUM，claim_id 为空|

[PolicyService](../../backend/src/main/java/com/flightdelayinsurance/module/policy/service/PolicyService.java) 用 TransactionTemplate 将事务边界包住完整签发。选择 READ COMMITTED，减少读历史版本的滞后及一般范围扫描间隙锁开销。RC 仍可能不可重复读和幻读。按旅客主键 FOR UPDATE 串行该旅客的写请求，产品与航班 FOR SHARE 防止校验至提交间变更。唯一键处理并发插入的最后一道冲突。同一旅客不同航班也串行，简化重试语义，热点需继续压测。

写入顺序为保单、准备金、钱包、流水、生效。准备金先加、钱包按余额充足条件扣减，每条写入均检查影响行数。未提交数据对其他普通读不可见。流水故障或余额不足时整个事务回滚。锁争用异常在事务外最多尝试 3 次，仍失败返回 503，客户端沿用原键。强一致查询访问主库。历史查询可在组内读写分离完成后按复制水位路由，签发后立即查询走主库。

## 5　接口契约与示例

基础路径 `/api`。Content-Type 为 application/json。ID 是正十进制字符串，时间是 UTC ISO 8601。成功外壳 `{"code":0,"message":"OK","data":...}`，失败示例 `{"code":409,"message":"本航班已投保，请查看原保单","data":null}`。请求中不传旅客 ID、保费或准备金覆盖值。默认的 `policy-preview` 只读取公共模拟航班，配置条款服务后还可查询所选航班的投保规则。经核对的隔离库使用 `policy-demo`，绑定演示旅客 1，管理密钥由启动脚本为单次运行生成。正式联调改由统一认证提供身份。

|接口|输入|返回 data 与错误|
|---|---|---|
|GET /insurance-products|page 默认 1，pageSize 默认 20，1 至 100|在售产品按 productId 升序，items、page、pageSize、total。分页越界 400|
|POST /insurance-products|管理员，新版本全部字段见下例|产品全字段含新 ID、CNY、DRAFT。400 格式错误，403 无权，409 重复版本或准备金无效|
|PATCH /insurance-products/{productId}|管理员，`{"status":"ACTIVE"}` 或 INACTIVE|更新后完整产品。非法值 400，无权 403，非法迁移或无记录 409|
|POST /policies|必填头 Idempotency-Key 为 UUID，正文见下|签发详情。请求无效 400，旅客停用 403，记录缺失 404，重复、非计划、超时或余额不足 409，写入失败 500，锁重试耗尽 503|
|GET /policies|page、pageSize 同上，dateFrom 含、dateTo 不含，均为 UTC 日期。sortBy 仅 createdAt，sortOrder 为 asc 或默认 desc|按创建时间和保单号稳定排序，非法范围 400|
|GET /policies/{policyId}|仅本人|详情及 termsSnapshot，缺失和越权同为 404|
|POST /policy-questions|必填 question。只读预览传 flightId，隔离库传 productId 和可选 flightId，或单独传 policyId|返回回答、引用列表及可选的航班事实和试算结果。[问答契约](../ai/rag-sources.md)|
|GET /policy-demo|计划中的模拟航班|只读预览返回 readOnly=true、questionsEnabled 和 flights，隔离投保模式另提供 account 对账信息|

航班接口同时提供机场当地的 `departure`、始发机场 `originTimeZone` 和 ISO 8601 的 `scheduledDepartureUtc`。[航班列表](../../backend/src/main/java/com/flightdelayinsurance/module/policy/demo/PolicyFlights.java)和签发服务共同调用 [PolicyRule.utc](../../backend/src/main/java/com/flightdelayinsurance/module/policy/service/PolicyRule.java)。时区未知或夏令时造成当地时刻不存在或重复时，列表排除该行，签发校验也拒绝受理。出发和到达时间按机场当地时间展示。截止时刻由 UTC 起飞时间减去所选产品的 `cutoffMinutes`，按 `Asia/Shanghai` 格式化。

首次打开页面和投保后刷新时，仅在当前可选列表里查找所选 ID。原选择仍有效就保留，失效则选中第一班。列表为空时显示“暂无可投保航班”。已结束行程的保单仍可在“我的保单”中查询。

管理员创建示例，演示请求头 X-Demo-Admin 由测试脚本注入。金额正值要求两位小数，取消额可为零。门槛 1 至 1440 分钟、截止提前量 1 至 10080 分钟、保障 1 至 336 小时，其他必填字段见 [控制器](../../backend/src/main/java/com/flightdelayinsurance/module/policy/demo/PolicyController.java)。

```json
{"productCode":"STD","productName":"标准版","termsVersion":"2.0","reserveId":"1",
 "premiumAmount":"25.00","payoutAmount":"250.00","cancellationAmount":"250.00",
 "cutoffMinutes":120,"delayThresholdMinutes":90,"coverageHours":48,"exclusionText":"改降转人工"}
```

投保与查询示例沿用[首轮独立演练的请求和响应](../sql-evidence/policy/integration/example.json)。联调时先从当前库的 GET /policy-demo 读取 flightId 并从在售列表读取 productId，使用新的 UUID 发起请求。以下数值只对应首轮样例。

```http
POST /api/policies
Content-Type: application/json
Idempotency-Key: e380fe35-7578-48ca-b3a8-0a328f300105

{"flightId":"1","productId":"2"}

GET /api/policies?page=1&pageSize=20&sortBy=createdAt&sortOrder=desc
GET /api/policies/1
```

```json
{"code":0,"message":"OK","data":{"page":1,"pageSize":20,"total":1,"items":[
 {"policyId":"1","flightId":"1","productId":"2","status":"ACTIVE","premiumAmount":"20.00","createdAt":"2026-12-14T17:32:06.157000Z"}]}}
```

### 5.1　保单与航班联合问答

- 投保前按 productId 读取产品版本、保费、投保提前量和保障规则。选中航班后，[查询语句](../../backend/src/main/java/com/flightdelayinsurance/module/policy/mapper/PolicyMapper.java)按 flight_id 找到航班标识，以 flight_date、flight_id 和 data_source 关联航班计划，并读取起飞机场时区。共享库的[只读入口](../../backend/src/main/java/com/flightdelayinsurance/module/policy/demo/FlightPreviewController.java)只使用可选的模拟航班和课程标准版 1.0。
- 投保后根据当前旅客与 policyId 找回签发快照。保单已绑定航班，客户端不能另传 flightId。已到达航班以 actual_arrival_at_utc 为事件时间，其余事件按航班号对应的 flight_id、版本和状态关联运行日志。事件须满足 effectiveAt ≤ 事件时间 < expiresAt。已到期保单仍可回查保障期内发生的到达事件。
- [问答服务](../../backend/src/main/java/com/flightdelayinsurance/module/policy/rag/PolicyAnswerService.java)依产品和版本选取证据。确定时长与条款参数由程序试算。一般条款、法规和多条比较在页面分别展示出处。例子与实测范围见[联合问答记录](../sql-evidence/policy/rag/joint-cases.json)。

## 6　团队接入

- 公共架构负责人确认账号到 passenger_id 的可信映射及管理员角色。演示身份用于隔离环境及[共享库专用测试表](../sql-evidence/policy/integration/shared-check.json)。
- 航班运控模块的[航班表](../../sql/schema/flight.sql)和[投保联调种子](../../sql/seed/flight-policy-fixtures.sql)已合入。使用 AA9901、AA9902 选班和 AA9903 取消场景，实际编号由数据库分配。BTS 历史航班仅用于回放和统计。
- 理赔模块根据保单快照和有效时间判责，双方确认 CANCELLED、DIVERTED、事件迟到与退款边界。不得从在售产品重算旧保单。
- 资金清算模块先提供 insurance_reserve。分段建 passenger、product、policy 后再由资金模块建钱包、流水。用同一事务的 PremiumPort 实现替换演示适配器。联合验证金额归属、账户币种、锁顺序和失败回滚。隔离测试库就绪后再由组内账户执行 [核验 SQL](../../sql/policy/check.sql) 并归档实测。


### 本人理赔问答

旅客提交 policyId 后，先核对保单归属，再通过 policy_id 和 passenger_id 查理赔。只有 PAID 且同一保单、理赔号和币种的 PAYOUT 流水金额与理赔一致，才确认已入账。其余状态分别解释为待处理、已核准未确认到账、拒赔或流水待核对。历史保单允许读取对应 BTS 航班，直接选航班投保仍限模拟航班。

理赔记录以 POLICY_RECORD 返回，假设情形通过 RULE_TRIAL 试算。模型可按需获取状态和金额核验摘要，不接收用户编号、钱包流水实体或数据库配置。详见[统一工具说明](../ai/agent-loop.md)。
