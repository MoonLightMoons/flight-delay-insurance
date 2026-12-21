# 投保高并发实测与优化

## 场景与结论

旅客提交投保后响应超时，客户端用原请求号重试。如果同一次操作被多层同时重试，已签发的保单也会反复争用旅客行锁。2026-12-21 在远端主库的已签发模拟保单上复现这一场景。64 路并发重试两份保单时，每轮实际加锁查询从 64 次降为 2 次，P95 降低 94.16%。[完整测量数据](policy-replay.csv)含预热和每轮结果。

| 并发请求 / 不同请求号 | 路径 | 每轮加锁查询 | 每轮 Mapper 查询 | P50 毫秒 | P95 毫秒 | 整批毫秒 | 请求/秒 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 32 / 1 | 原事务逐次执行 | 32 | 96 | 536.93 | 1368.55 | 1386.11 | 23.09 |
| 32 / 1 | 同一请求合并 | 1 | 3 | 94.21 | 94.45 | 94.48 | 338.70 |
| 64 / 2 | 原事务逐次执行 | 64 | 192 | 1270.97 | 2000.53 | 2175.43 | 29.42 |
| 64 / 2 | 同一请求合并 | 2 | 6 | 91.57 | 116.80 | 116.98 | 547.09 |

同一旅客的两个请求号对应不同航班，64 路均分为两组。每个场景按原版和优化版各跑三轮，轮间交替先后次序。表中时间和速率各取三轮中位数。576 次计时调用全部返回预期旅客、保单及航班，逐轮比对原有保单状态、保费、全部相关流水编号与金额、钱包和准备金余额，均未变化。

## 如何定位瓶颈

在同一 JVM 内直接调用[投保服务](../../backend/src/main/java/com/flightdelayinsurance/module/policy/service/PolicyService.java)，使用 Java 21、Spring 事务、MyBatis、HikariCP 与远端 MySQL 8.4.13 InnoDB。实查 50,001 位旅客、500,002 份保单、527,738 笔流水。缓冲池 384 MiB，实例连接上限 40。实验池上限固定为 4，连接等待上限 4 秒，实验会话锁等待上限 3 秒。未修改全局参数，未清空缓存。共享实例的网络和其他负载会影响耗时。

[原查询](../../backend/src/main/java/com/flightdelayinsurance/module/policy/mapper/PolicyMapper.java)在 READ COMMITTED 事务中按以下次序执行。第三条为简化投影，实际压测读取完整详情。以下 EXPLAIN 可在对应演示数据上复查，子查询用于就地取得请求号，应用正常使用绑定参数。

~~~sql
EXPLAIN SELECT status FROM passenger WHERE passenger_id=1 FOR UPDATE;
EXPLAIN SELECT policy_id,request_hash FROM insurance_policy
WHERE passenger_id=1 AND request_id=(
    SELECT request_id FROM insurance_policy WHERE policy_id=1 AND passenger_id=1
);
EXPLAIN SELECT policy_id,status,terms_snapshot FROM insurance_policy
WHERE policy_id=1 AND passenger_id=1;
~~~

| 步骤 | 两条路径共用的执行计划 | key_len | 估计行数 |
| --- | --- | ---: | ---: |
| 锁旅客 | const / PRIMARY | 8 | 1 |
| 查历史请求 | const / uk_policy_request | 44 | 1 |
| 查详情 | const / PRIMARY | 8 | 1 |

旅客主键等值命中一条记录，FOR UPDATE 获取排他记录锁并持有到事务结束。即使请求早已成功，后续事务仍需等待同一旅客行。其他请求还可能在连接池排队。三条查询都已有合适索引，优化选择减少重复事务。未改 SQL、索引或事务隔离级别。CSV 的 lock_call_sum_ms 为多线程执行加锁查询的累计客户端耗时，包含网络和映射，不能当成 InnoDB 纯锁等待时间。

## 并发控制与故障处理

1. 原版直接进入 issueTransaction。优化版在获取连接前，用旅客、航班、产品、请求号组成键，原子登记正在执行的请求。只有第一个线程开启事务。相同请求的其他线程等待提交结果，不占用数据库连接。
2. 事务返回后复制结果给等待者。异常传给等待者，清除登记后允许再次尝试。等待超过 8 秒或被中断时返回 503，原事务继续，客户端沿用原请求号核对。不会缓存已结束的请求。
3. 不同参数或不同实例仍由数据库处理。旅客行锁、请求摘要、唯一键 (passenger_id, request_id) 与 (passenger_id, flight_id) 共同防重。相同请求号更换产品或航班会走冲突检查。首次投保中保单、准备金、钱包与保费流水仍在同一事务内更新，失败整体回滚。详见[首次签发与故障回滚记录](backend.md)。
4. [单元测试](../../backend/src/test/java/com/flightdelayinsurance/module/policy/service/PolicyConcurrencyTest.java)控制事务返回时机，验证键隔离、结果副本、失败传播、失败后重试与等待线程中断。单进程合并不能替代数据库约束。

## 复现与边界

经团队库使用者确认，在业务低峰执行[专用实验](../../backend/src/test/java/com/flightdelayinsurance/module/policy/service/PolicyReplayIT.java)。从仓库根目录进入 backend，脚本读取上级目录本机私有配置。它核对库名、演示旅客 1 的两张模拟保单 1 和 2、请求摘要及保费流水。Mapper 拦截器只放行锁旅客、查历史请求、查详情三个查询，拒绝写操作。该实验会短时锁定演示旅客，运行期间避免操作该账号。不要把拦截器移除后在共享库运行。

~~~powershell
Set-Location backend
$env:FDI_REPLAY_CONFIRM = 'existing-demo-only'
try { .\mvnw.cmd '-Dtest=PolicyReplayIT' test }
finally { Remove-Item Env:FDI_REPLAY_CONFIRM }
~~~

过滤输出中以 REPLAY 开头的行，按 CSV 表头读取。第 0 轮为预热。每批工作线程就绪后统一放行，使用单调时钟计算服务入口到返回的时间。P95 取升序第 ceil(0.95 × 请求数) 个样本，速率为成功请求数除以放行至最后完成的秒数。每批之间间隔 250 毫秒。

上述结果仅衡量单实例在短时重复请求下的服务层处理能力，不含 HTTP、鉴权和浏览器耗时。64 路表示 64 个调用线程，数据库最多 4 个连接。每秒处理的重试请求数不能换算为新签保单数。独立新单竞争同一准备金、持续负载和多实例扩展仍需另测。
