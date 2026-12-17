# S1-04 自动理赔与申诉

[航班运控](flight.md)提交事实与日志后通知理赔。理赔从[签发保单](policy.md)读取快照，按单判责，再调用[资金清算](finance.md)。[案件表与申诉表](../../sql/schema/claim.sql)用 policy_id 追溯旅客、准备金和航班，用 event_id 引用运控日志。每单唯一案件，同一事件可影响多张保单。

## 事件消费与判责

1. 内部消费者以 eventId 读取日志，按 flight_id 枚举已签发保单。逐单开主库事务，通过 flight_identity 取得 flight_date，按分区键与 flight_id 锁读航班，再锁保单及已有案件。核对日志、事实、保单的航班相同。日志版本落后时改取当前版本日志，领先或缺失则重试并告警。历史 BTS 导入、SCHEDULED 与 DEPARTED 不触发清算。扫描日志补偿通知失败，全部关联保单处理后才确认事件。
2. PENDING 保单跳过。ACTIVE 和 EXPIRED 均按事故发生时刻判断，要求 effective_at ≤ occurred_at < expires_at。迟到通知仍有效。更正事件需追溯原终态发生时间，时间无法确认、保单已撤销或快照规则未知时进入人工核验。保障期外拒赔，已核实主动退票拒赔。退票证据缺失且存在争议时转人工。
3. 读取 terms_snapshot 的 metric、delayThresholdMinutes、payoutAmount、cancellationAmount、exclusionText 与条款版本。航班 CANCELLED 只按取消额赔，金额为零则拒赔。ARRIVED 按 ARRIVAL_DELAY_MINUTES_GTE 比较带符号的 arrival_delay_minutes，达到门槛赔快照延误额。DIVERTED 或到达分钟缺失转人工。迟到 15 分钟的统计标签不参与判责。
4. 创建 PENDING，核定后条件更新为 APPROVED 或 REJECTED。记录 reason_code，待核验和拒赔金额为零。人工核验保存审核人、依据与证据引用，按相同快照重算。相同或旧版本返回既有案件。高版本更正对未付案件先冻结打款，PENDING 可重算，已有决定转人工比对，拒赔重开走申诉，已核准存在疑义时阻断清算并交联审。PAID 保持终态，差异转人工登记。通过日志版本及付款前再次锁读事实防止旧结论入账。
5. 核准事务提交后由任务扫描 APPROVED 补偿待付款。付款事务复核案件引用的事件仍为当前版本，条件扣准备金、加钱包、写唯一 PAYOUT、置 PAID 及 paid_at，统一提交。余额不足或异常整笔回滚，保留 APPROVED。唯一键冲突回滚后从主库核对原单。详见[核验记录](../sql-evidence/settlement.md)。

## 申诉与接口

旅客仅可对本人 REJECTED 案件申诉。锁案件后先按案件与请求键查重，规范化 reason 和 evidenceRef 后计算 SHA-256，同键同内容返回原记录，异内容返回 409。生成列 open_claim_id 只在 SUBMITTED、REVIEWING 有值，同案只允许一条处理中记录。审核员认领后按原状态与审核人条件更新。驳回保留原判，可凭新材料再次提交。受理通过时在同一事务把申诉改为 ACCEPTED、案件由 REJECTED 改回 PENDING，记录依据后重新核验。申诉通过本身不产生资金流水。

遵循[公共接口](common.md)，以下为设计样例。ID 用字符串，时间为 UTC，列表支持 page、pageSize，返回 items、page、pageSize、total。身份由服务端取得。

| 调用方与接口 | 入参示例 | data 示例或字段 |
|---|---|---|
| 内部 POST /api/internal/claim-events | {"eventId":"81"} | {"eventId":"81","processed":2,"replayed":1}，重放计入已处理数 |
| 旅客或审核员 GET /api/claims | policyId=91&status=APPROVED | 分页案件，含 claimId、policyId、status、payoutAmount |
| GET /api/claims/31 | 路径 claimId | 见下例，另可返回 paidAt |
| 审核员 PATCH /api/claims/31 | {"eventId":"81","decision":"APPROVED","reviewNote":"航司更正记录 E9"} | 返回核验后的案件，限 PENDING，金额由服务端计算 |
| 旅客 POST /api/claims/31/appeals | Idempotency-Key 为 UUID，正文 {"reason":"到达记录错误","evidenceRef":"E9"} | {"appealId":"51","claimId":"31","status":"SUBMITTED"} |
| GET /api/appeals | claimId=31&status=SUBMITTED | 分页申诉，含申请理由、证据引用、时间、状态、审核意见 |
| 审核员 PATCH /api/appeals/51 | 先提交 {"status":"REVIEWING"}，再提交 {"status":"ACCEPTED","reviewNote":"已核实 E9"} 或 REJECTED 及理由 | {"appealId":"51","status":"ACCEPTED","claimStatus":"PENDING"} |

~~~json
{"code":0,"message":"OK","data":{"claimId":"31","policyId":"91","eventId":"81","status":"APPROVED","reasonCode":"DELAY","payoutAmount":"200.00","currency":"CNY","paidAt":null}}
~~~

理由与审核意见去空白后 1–500 字符，证据引用最多 256 字符，验证归属。非法输入 400，未认证 401，越权 403，缺失 404，状态或版本冲突 409，短暂故障重试耗尽 503。失败 code 同 HTTP 状态，data 为 null。

## 标准版 1.0 独立场景推演

默认已生效、保障期内、无免责。每行从独立保单开始。

| 事实 | 判定及结果 |
|---|---|
| 准点或晚到 119 分钟 | REJECTED，BELOW_THRESHOLD，零流水 |
| 晚到 120 分钟 | APPROVED，DELAY，清算成功 PAID，200.00 元 |
| 航班取消且残留延误值 | CANCELLATION，仅一次 200.00 元 |
| 两个消费者同时收到同一事件 | 后者锁后复读，一案一笔赔款 |
| 原记录 119 分钟，旅客申诉并提供更正凭证 | 认领后核实新版本 121 分钟，受理、重开、核准，最终给付 200.00 元 |
| 改降、到达数据缺失 | PENDING，MANUAL_REVIEW，核验前零流水 |
| 证实主动退票或恰好到期 | REJECTED，REFUND 或 OUT_OF_WINDOW |
