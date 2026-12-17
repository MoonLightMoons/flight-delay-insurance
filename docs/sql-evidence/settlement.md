# S1-03 至 S1-05 正式表与清算验证

## 远端正式表实测

2026-12-17，在已有 7 张航班表的团队开发库依次执行 reserve.sql、policy.sql、claim.sql、finance.sql，补建 8 张正式表。按[环境指南](../database/environment.md)处理错误 1419 后补建保单触发器。元数据复核得到 8 个主键、11 个唯一约束、13 个外键和 16 个 CHECK 约束。复合外键按一个约束计。

~~~sql
SELECT constraint_type, COUNT(*) AS constraint_count
FROM information_schema.table_constraints
WHERE table_schema = DATABASE()
  AND table_name IN ('insurance_reserve','passenger','insurance_product','insurance_policy',
                     'insurance_claim','claim_appeal','passenger_wallet','fund_transaction')
GROUP BY constraint_type;
~~~

正式表验证使用模拟数据，所有测试写入均在事务结束时回滚。以下为单连接实测。

| 操作 | 结果 |
|---|---|
| 引用不存在的运控事件、提交孤立申诉、用另一张保单登记本案赔款 | 三次均返回 1452 |
| 同一保单重复建案、重复登记赔付 | 两次均返回 1062 |
| 将准备金余额改为负数 | 返回 3819 |
| 收取 20 元保费后设保存点，再支付 200 元 | 准备金 820.00，钱包 680.00，PAID，2 笔流水 |
| 回滚至赔付前保存点 | 准备金 1020.00，钱包 480.00，APPROVED，1 笔流水 |
| 修改条款快照、ACTIVE 回退 PENDING、PENDING 直接转 EXPIRED | bu_policy_guard 三次均返回 1644 |
| PENDING → ACTIVE → EXPIRED | 两次合法更新均成功，最终回滚后测试保单残留 0 条 |

## 会话临时表回归

2026-12-17，团队远端开发账号只可见一个业务库。按[环境配置](../database/environment.md)连接，Python 需安装 PyMySQL，仓库根目录运行 python scripts/verify_settlement.py。[脚本](../../scripts/verify_settlement.py)对五条正式建表语句执行 PREPARE 后释放，随后移除外键行，在同一连接创建五张 InnoDB TEMPORARY 表并检查 SHOW CREATE TABLE。所有样本为模拟数据，仅当前会话可见。实测输出依次为版本、探针、TLS、三组准备金余额/钱包余额/理赔状态/流水笔数。

~~~text
8.4.13
1
TLS_AES_256_GCM_SHA384
1020.00 480.00 APPROVED 1
1020.00 480.00 APPROVED 1
820.00 680.00 PAID 2
PASS
~~~

- 初始准备金 1000、钱包 500，保费 20。准备金临时设为 199.99 时扣 200 影响零行，回滚恢复第一组。
- 赔付写完四项后再次插入同一笔流水触发 1062，回滚恢复第二组。成功重试后再插入被拒，最终准备金 1000 + 20 − 200 = 820，钱包 500 − 20 + 200 = 680，流水净额 −180，账户合计 1500。
- 重复案件、重复保费、同案第二条未结申诉触发 1062。负余额、缺支付时间的 PAID、缺案件的赔付触发 3819。申诉认领、受理和拒赔案件重开在独立事务中核对后回滚。

## 理赔与资金外键复核

以下查询限定在理赔和资金模块，覆盖上述 13 个外键中的 8 个。按约束名汇总时，流水上的复合外键对应两行字段。

~~~sql
SHOW CREATE TABLE insurance_claim;
SHOW CREATE TABLE claim_appeal;
SHOW CREATE TABLE insurance_reserve;
SHOW CREATE TABLE passenger_wallet;
SHOW CREATE TABLE fund_transaction;
SELECT table_name, constraint_name, column_name, referenced_table_name, referenced_column_name
FROM information_schema.key_column_usage
WHERE table_schema=DATABASE() AND referenced_table_name IS NOT NULL
  AND table_name IN ('insurance_claim','claim_appeal','passenger_wallet','fund_transaction')
ORDER BY table_name, constraint_name, ordinal_position;
~~~

## 待隔离库复测与联审

1. 按[建表顺序](../database/environment.md)初始化隔离库，准备一张生效保单、一条 APPROVED 案件和余额充足的准备金及对应钱包。
2. A、B 以 READ COMMITTED 开事务并按[清算顺序](../design/finance.md)对同一业务行 FOR UPDATE。A 持锁时 B 等待，A 提交后 B 读到 PAID 并返回原流水。再换新案件让 A 回滚，B 应取得 APPROVED 并只支付一次。保存等待时长、两端返回、流水数和余额快照。
3. 分别核对[五类判责场景](../design/claim.md)、条款评测和投保适配器，登记参与人及复测结果。
