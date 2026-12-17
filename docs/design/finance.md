# S1-05 资金清算

## 表与账户

按[环境指南](../database/environment.md)建表。[准备金](../../sql/schema/reserve.sql)先于产品建表，避免循环依赖。[钱包和流水](../../sql/schema/finance.sql)在保单及理赔之后创建。复用[投保](policy.md)的 PremiumPort 和[理赔](claim.md)的审批状态。模拟钱包标志仅用于 S1-03 演示。

- 每个资金池由 reserve_id 标识，每位旅客一个钱包。准备金取签发时锁定的 reserve_id，钱包按保单 passenger_id 定位。服务端比对双方归属、快照及币种。初版限 CNY，金额 DECIMAL(19,2)，Java BigDecimal 拒绝超出两位的非零小数，API 传两位小数字符串。
- 一笔流水记双方账户，金额严格为正。保费 PREMIUM 为钱包 OUT、准备金 IN，赔付 PAYOUT 相反。业务号由 business_type 与 policy_id 组成，联合唯一。赔付必须带唯一 claim_id，复合外键确保同单，保费必须留空。应用对流水仅 SELECT、INSERT。按账户、发生时间、流水号建索引，跨账户报表走时间索引。

## 主库事务

同一连接、同一事务，业务记录 → 准备金 → 钱包，多个同类对象按主键升序。读当前状态用 FOR UPDATE。所有写入检查恰好一行，异常向外抛出使整个事务回滚。

| 环节 | 收取保费 | 理赔打款 |
|---|---|---|
| 锁业务记录 | 按投保约定锁航班、产品，核验请求键，插入 PENDING 保单 | 锁航班、保单、案件，核实事件版本与 APPROVED，金额取核准值 |
| 准备金 | 增加快照保费 | 条件扣除赔款 |
| 钱包 | 条件扣除保费 | 增加赔款 |
| 登记与完成 | 写 PREMIUM，再核验截止时刻，PENDING → ACTIVE 并设 effective_at | 写 PAYOUT，APPROVED → PAID，设 paid_at 与流水时间相同 |
| 失败结果 | 整笔回滚，无签发和扣费 | 整笔回滚，仍为 APPROVED，可重试 |

赔付核心 SQL 如下。冒号变量由服务绑定，调用方负责事务、锁定及逐步检查。重复请求先核对原流水、状态、账户及金额，一致返回原结果，矛盾则冻结并告警。并发唯一键冲突先回滚再读主库。余额不足报 409，死锁或锁等待超时在事务外用原业务号最多尝试三次，耗尽报 503。提交结果未知先查主库确认。

~~~sql
UPDATE insurance_reserve SET balance_amount=balance_amount-:amount
 WHERE reserve_id=:reserve AND currency='CNY' AND balance_amount>=:amount;
UPDATE passenger_wallet SET balance_amount=balance_amount+:amount
 WHERE wallet_id=:wallet AND passenger_id=:passenger AND currency='CNY';
INSERT INTO fund_transaction
 (reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
 VALUES (:reserve,:wallet,:policy,:claim,'PAYOUT','CNY',:amount,:now);
UPDATE insurance_claim SET status='PAID', paid_at=:now
 WHERE claim_id=:claim AND policy_id=:policy AND status='APPROVED' AND payout_amount=:amount;
~~~

## 查询与对账

沿用[公共响应与分页](common.md)。旅客只能读本人钱包和流水，财务可按授权范围查资金池、流水及对账。资金余额和对账使用主库同一一致性快照，时间为 UTC 左闭右开。

| GET 路径 | 条件 | data |
|---|---|---|
| /api/wallets/{walletId} | 钱包 ID | walletId、currency、balanceAmount |
| /api/reserves | currency | 分页 reserveId、currency、balanceAmount |
| /api/fund-transactions | walletId 或 reserveId 二选一、from、to，可选 businessType | 分页 transactionId、policyId、claimId、businessType、direction、amount、currency、occurredAt |
| /api/finance/reconciliation | 同一账户、from、to | opening、income、expense、expected、closing、difference、currency |

期初和期末取经核对的账户快照，首期使用初始化记录。缺快照时只报告净变动，差额置 null。每期按账户分别核对，差额 = 实际期末 − (期初 + 收入 − 支出)。钱包和准备金净额互为相反数。以下按单个准备金统计，钱包将 reserve_id 换为 wallet_id 并交换两类收支。

~~~sql
SELECT COALESCE(SUM(IF(business_type='PREMIUM',amount,0)),0) AS income,
       COALESCE(SUM(IF(business_type='PAYOUT',amount,0)),0) AS expense
FROM fund_transaction
WHERE reserve_id=:reserve AND currency=:currency AND occurred_at>=:fromUtc AND occurred_at<:toUtc;

-- 预期零行。核对已签发保单、案件与双边流水。
SELECT p.policy_id
FROM insurance_policy p
LEFT JOIN insurance_claim c ON c.policy_id=p.policy_id
LEFT JOIN fund_transaction a ON a.policy_id=p.policy_id AND a.business_type='PREMIUM'
LEFT JOIN fund_transaction b ON b.policy_id=p.policy_id AND b.business_type='PAYOUT'
LEFT JOIN passenger_wallet w ON w.passenger_id=p.passenger_id
WHERE (p.effective_at IS NOT NULL) <> (a.transaction_id IS NOT NULL)
   OR (COALESCE(c.status='PAID',0) <> (b.transaction_id IS NOT NULL))
   OR (a.transaction_id IS NOT NULL AND
       (w.wallet_id IS NULL OR a.amount<>p.premium_amount OR a.reserve_id<>p.reserve_id OR a.wallet_id<>w.wallet_id))
   OR (b.transaction_id IS NOT NULL AND
       (w.wallet_id IS NULL OR b.amount<>c.payout_amount OR b.reserve_id<>p.reserve_id OR b.wallet_id<>w.wallet_id));
~~~

按 UTC 日和币种汇总收入、支出与各自笔数供精算使用。月赔付比为总支出除以总收入，分母零返回 null。[小样本、故障回滚与双会话步骤](../sql-evidence/settlement.md)
