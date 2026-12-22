# 数据库运维实施方案

本阶段记录[实测环境](environment.md)与后续验收方式。拓扑、备份和账号变更由数据库负责人安排窗口，演练使用独立实例。托管环境由管理员核实只读节点、日志导出和恢复能力，受限操作通过供应商控制台执行。

## 第二阶段 · 一主一从

1. 主从使用不同的 server_id 和 server_uuid，核验两端 SELECT @@server_id, @@server_uuid, @@gtid_mode, @@enforce_gtid_consistency, @@log_bin, @@binlog_format。目标 GTID 与一致性检查 ON，主库 ROW，记录 SHOW BINARY LOG STATUS。主库为从库来源创建仅具 REPLICATION SLAVE 权限、要求 TLS 的专用账号。
2. 从一致性全量备份初始化新从库，保留备份时间、校验和、GTID 集和日志坐标。确认备份后所需 binlog 尚存，开启从库 read_only 和 super_read_only。自管环境在从库安全管理会话注入复制凭据并配置以下参数，密钥由管理工具提供。
3. 保存脱敏的复制状态和测试标记的两端可见时间。要求 Replica_IO_Running 和 Replica_SQL_Running 均为 Yes，Last_IO_Error 和 Last_SQL_Error 为空，静止时追平。主库提交测试标记后记录 GTID 集，从库 SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 10) 返回 0 且可查到同一标记。异常时摘除从库，检查证书、来源连通性、缺失日志和 applier 错误，必要时从新快照重建。

~~~sql
CHANGE REPLICATION SOURCE TO
 SOURCE_HOST='<主库域名>', SOURCE_PORT=3306,
 SOURCE_USER='<复制账户>', SOURCE_PASSWORD='<运行时注入>',
 SOURCE_SSL=1, SOURCE_SSL_CA='<从库CA路径>',
 SOURCE_SSL_VERIFY_SERVER_CERT=1, SOURCE_AUTO_POSITION=1;
START REPLICA;
SHOW REPLICA STATUS\G
~~~

端口按团队实际配置替换。参考 MySQL 8.4 手册 [CHANGE REPLICATION SOURCE TO](https://dev.mysql.com/doc/refman/8.4/en/change-replication-source-to.html)。

## 第二阶段 · 路由与 Agent

Spring 在事务开始前选择数据源，事务内固定连接。运控更新、签发、理赔、钱包、对账和写后立即查询走主库。历史报表走从库，监控进程采集线程状态、Seconds_Behind_Source 和业务心跳水位。线程异常、延迟未知或超过 60 秒时暂停从库分析，返回 503 和最近水位。隔离演练中暂停 SQL 线程并产生测试写入，确认主库交易可用、分析拒绝服务，恢复追平后再开放。按请求记录路由、节点 UUID、水位和耗时。

管理员在从库访问入口限制 Agent 来源，分配独立 TLS 账户，最多 2 个并发连接。以最小权限的视图定义者创建 SQL SECURITY DEFINER 视图，逐个授予 SELECT，核验 SHOW GRANTS。与[精算工具](../design/analytics.md)对应如下。

| 视图 | 内容与授权工具 |
|---|---|
| v_analytics_flights | 公开航班号、日期、航司、航线、起降时间、状态、延误分钟和关联 ID，供搜索、准点率与航线延误率使用 |
| v_analytics_delay_causes | 航班 ID 与五类延误分钟，供归因和严重天气排名使用 |
| v_analytics_settlement_daily | UTC 日、币种、保费及赔款笔数与金额，仅供有财务权限的结算比工具 |

应用拒绝任意 SQL，仅执行固定 SELECT 模板并绑定参数。设置 SESSION max_execution_time=5000、JDBC 超时 5 秒、最多取 101 行检查截断，返回最多 100 行。默认不按工具次数截断，见[共用工具循环](../ai/agent-loop.md)。用专用账号验证视图 SELECT 成功，直接读 passenger、写视图及建表被拒。模拟 101 行和超时查询，核验截断标记、超时取消、连接释放与日志。审计记录模板、脱敏参数、耗时、行数和错误码。

## 第三阶段 · 按时间点恢复

1. 每日做一致性快照，持续异地归档 binlog。初拟保留 14 天，按空间和恢复窗口调整。检查 SHOW BINARY LOGS、日志连续性、快照坐标与校验和。隔离演练依次写正常交易 A 和模拟误操作 B，保存时间、业务号和预期余额。
2. 恢复最近早于事故的快照到独立空实例，隔绝应用流量。按 UTC 定位时间窗口，使用 mysqlbinlog --base64-output=DECODE-ROWS -vv 查看事务边界，记录 B 的 GTID 事件起始位置。确认上笔已 COMMIT。缺文件或校验失败则停止。
3. 从快照下一位置按顺序重放至 B 之前。示例在系统终端生成可执行文件，首文件应用起点、末文件应用终点，中间所有文件按顺序列出。恢复实例 mysql 会话执行 SOURCE replay.sql。保留原始事件，解码文本只供定位。
4. 验收 A 存在、B 未执行，核对 GTID、表行数、唯一流水、PAID 与赔款对应、[余额差额](../design/finance.md)为零。记录目标时刻、最后恢复事务、恢复耗时与数据时间差。比对通过后提交人工评审，保留原实例作为回退点。

~~~text
mysqlbinlog --start-position=<快照坐标> --stop-position=<B起点> --result-file=replay.sql <首文件> <末文件>
~~~

参考 MySQL 8.4 手册 [按事件位置恢复](https://dev.mysql.com/doc/refman/8.4/en/point-in-time-recovery-positions.html)。
