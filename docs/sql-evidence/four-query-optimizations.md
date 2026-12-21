# 管理员列表、产品赔付比与航班号检索优化

2026-12-21，团队远端 MySQL 8.4.13，Java 21，Connector/J 9.7.0。应用的读写路径、接口字段和权限范围保持不变。主库有 500,002 份保单、500,002 件理赔、527,738 笔资金流水。历史快照覆盖 2024、2025 两年。以下均为开发库实测，未清空缓存，未做并发压测。

## 怎么读结果

[复现 SQL](../../sql/optimization/four-query-plans.sql)按基线和优化后成对排列。先看 EXPLAIN ANALYZE 的实际 rows、loops 和排序节点，再去掉分析前缀，用同一环境的 JDBC 连接取完全部结果。下表记录三次耗时（毫秒），含网络往返，不含建连。理赔、航班号和结算分别交替运行两种 SQL，保单在创建索引前后分批执行。计划采样与计时分开。倍数为前后中位数之比，仅描述本次样本。

| 查询 | 基线三次 | 优化后三次 | 中位耗时变化 | 倍数 |
| --- | --- | --- | --- | ---: |
| 管理员理赔总数，主库 | 3650 / 3816 / 3861 | 102 / 96 / 99 | 3816 → 99 | 38.5 |
| 管理员最近 20 份保单，主库 | 186 / 147 / 148 | 9 / 6 / 6 | 148 → 6 | 24.7 |
| 仅 ACTIVE 的保单，主库 | 121 / 122 / 159 | 6 / 6 / 6 | 122 → 6 | 20.3 |
| 仅 EXPIRED 的保单，主库 | 314 / 255 / 263 | 12 / 7 / 7 | 263 → 7 | 37.6 |
| 两年产品现金赔付比，从库 | 4754 / 4471 / 4440 | 109 / 113 / 111 | 4471 → 111 | 40.3 |
| 2025 年 12 月航班号 1234 取 13 个键，主库 | 264 / 112 / 113 | 7 / 6 / 6 | 113 → 6 | 18.8 |

表中保单耗时只含取页，理赔只含计数，航班只含内层取键。接口还需取明细、计数、检查从库水位和序列化。实测管理员理赔首页 172 ms，保单首页首次 796 ms，复测 63、94 ms。已过期保单精确计数仍需读取 50 万条索引记录，两次接口复测均为 187 ms。两年产品报表接口首次 1734 ms，复测 516 ms。不要把单条 SQL 的提升倍数直接当成页面加速倍数。

## 1. 理赔列表只在需要时关联保单

[ClaimController](../../backend/src/main/java/com/flightdelayinsurance/module/claim/ClaimController.java) 原来把同一个 FROM 片段交给明细和总数查询。执行计划先扫描 uk_claim_policy 的 500,002 个键，再对保单 PRIMARY 单行查找 500,002 次。核验 policy_id 非空、fk_claim_policy 存在，左连接未匹配数为 0。

管理员且 changedOnly=false 时计数只读 insurance_claim，状态和保单编号照常绑定。旅客必须通过保单判断归属，事件变更筛选依赖保单航班号，这两种计数保留 JOIN。明细也保留关联。[Page](../../backend/src/main/java/com/flightdelayinsurance/common/Page.java) 的原分页方法仍支持其他模块。

优化后计划为 Count rows in insurance_claim。两种计数均为 500,002，PAID 均为 27,736。管理员 APPROVED 返回 0。抽取一名旅客，10 个案件的保单编号集合和本人保单列表一致。新增测试覆盖计数权限、变更条件以及过滤参数顺序。

## 2. 管理员保单按时间取页

原 idx_policy_history 首列是 passenger_id，适合个人历史。管理员不限制旅客时，计划为 Covering index scan 500,002 行，再 Sort 取 20 行。保留原索引，另加两条窄索引，避免把所有展示列复制进二级索引。

| 查询 | 实际选用索引 | 执行计划实读 |
| --- | --- | ---: |
| 全部 | idx_policy_created (created_at, policy_id) | 反向扫描 20 行 |
| ACTIVE | idx_policy_status_created (status, created_at, policy_id) | 等值定位后反向读 2 行 |
| EXPIRED | 同上 | 等值定位后反向读 20 行 |

三组均无额外排序。policy_id 处理时间相同的记录。前后有序结果的行数和字段摘要一致。新索引增加写入维护和磁盘成本，后续重点观察批量投保时的写入吞吐量。

## 3. 产品赔付比改为按日维护

旧视图每次从流水关联保单和产品后分日汇总。主库开发账号的计划显示扫描 527,738 笔流水，区间命中 527,197 笔，分别查找保单及产品主键各 527,197 次。新计划按日汇总表主键范围读取 2,193 行，再查产品 2,193 次，最后聚合 3 个产品代码。执行计划在主库采集，从库分析账号只读视图，计时在从库执行。

[日汇总表及触发器](../../sql/schema/analytics-settlement-product-daily.sql)按 UTC 入账日、产品 ID、币种分组。保费和赔款分别累计笔数、金额。按产品代码合并版本时先求和再相除，分母为零返回 NULL。旧视图保留作对账和回退。ANALYTICS_ROLLUP=true 且 groupBy=PRODUCT 才读新视图，按日和按月的原路径不变。

- 首次回填按流水实际范围 [2023-12-31, 2026-12-21) 得到 2,199 行，含 500,002 笔保费和 27,736 笔赔款。不能只回填航班日期范围。重算 2025 年 12 月得到 93 行、20,110 笔保费、1,323 笔赔款。
- 逐日、币种、产品代码比较新旧结果，核对笔数及金额，主从差异均为 0。首次对账发现币种排序规则冲突，已统一为 utf8mb4_0900_as_cs。
- 流水只追加。AFTER INSERT 在同一事务维护汇总，按 occurred_at 落日，支持迟到事件。隔离副本首次插入测试暴露新旧列名歧义，已将旧值限定为目标表列并替换远端触发器。复测同日保费 20 元与赔款 200 元各一笔，补录闰日保费 20 元单独成行，回滚后汇总为 0 行。测试副本已清理。没有向正式流水插入测试记录。
- 热门产品的当日汇总行会增加写竞争。只有插入会自动增量维护，离线修订或删除历史流水后需按受影响日期重算。大范围重建会阻塞同范围的增量写入，宜低峰分段运行。

## 4. 航班号查询先缩小候选集

[FlightQuery](../../backend/src/main/java/com/flightdelayinsurance/module/flight/FlightQuery.java) 原来强制从 flight_schedule 按日期扫描，再逐个查 flight_identity。12 月样例取 13 个候选键，旧计划实际读 63,842 行并查主键 63,842 次。新的 idx_flight_number_date (flight_number, flight_date, flight_id) 先等值匹配航班号，再沿日期和编号有序读取 13 行，按分区主键匹配 13 次。无航班号时沿用原日期分页路径。精算 search_flights 指定航班号时也放开固定连接顺序。

取键样例前后顺序摘要相同。两年 BTS 范围内 1234 共 2,653 个结果。升序和降序分别取两页，每页 12 条，与普通分页前 24 条逐项一致，页间无重复。精算工具单月取 13 条成功。

## 部署、复测和回退

1. 先核对目标库、磁盘余量、主从线程和现有对象。现有库使用[在线索引升级](../../sql/schema/list-indexes.sql)，只执行尚未部署的语句。全新库的 flight.sql、policy.sql 已含这三条索引。INPLACE、LOCK=NONE 仍有元数据锁和复制开销。本次航班表约 69 秒，保单表约 8 秒。
2. 保留[原产品视图](../../sql/schema/analytics-settlement-product.sql)。确认资金、保单、产品表已就绪后在主库执行日汇总 DDL 一次。复制完成后，视图定义者需能读取汇总表及产品关联列，分析账号仅追加对 v_analytics_settlement_product_daily 的 SELECT。确认触发器定义者具备所需读写权限。
3. 用获授权的维护账号设置 DB_URL、DB_USERNAME、DB_PASSWORD，在仓库根目录用 JDK 21 运行[回填程序](../../scripts/backend/RefreshProductDaily.java)。连接使用 VERIFY_IDENTITY。维护程序在可重复读事务中先锁定并清除目标范围，再读流水快照、批量写入、逐项核对，失败回滚。不要并行重建重叠日期。以下第二条命令仅重算一个月。

~~~powershell
$driver = "$HOME/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
java -cp $driver scripts/backend/RefreshProductDaily.java
java -cp $driver scripts/backend/RefreshProductDaily.java 2025-12-01 2026-01-01
~~~

4. 检查新旧视图全量差异为 0，确认复制应用完成再启用汇总路径。DDL 执行过程中从库可能短暂落后。本次末次检查复制接收和应用线程均为 ON，无工作线程错误，水位距采样时刻 6 秒。执行后端 mvnw.cmd test 和 mvnw.cmd clean verify 均通过 102 项测试，真实模型与从库 verify_ai.py 回归通过。
5. 读路径异常时先关闭 ANALYTICS_ROLLUP 并重启，注意其他航班汇总也会退回明细路径。若触发器影响写入，先停用依赖该汇总的查询，并由维护账号移除 ai_fund_product_daily。恢复前重新部署触发器并重建、对账。完全回退需先恢复旧应用，核对无依赖后依次撤销新增授权、移除新视图、触发器和派生表。索引可单独用 ALTER TABLE ... DROP INDEX 按名称回退，保留原 idx_policy_history，勿删除原流水或原产品视图。以上回退动作未在共享库执行。
