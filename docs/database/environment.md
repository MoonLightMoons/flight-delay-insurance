# 团队远端 MySQL 环境

2026-12-17 用开发账户经 TLS 连接，SELECT VERSION() 返回 8.4.13，SELECT 1 返回 1。数据库字符集 utf8mb4，排序规则 utf8mb4_0900_ai_ci，业务表按脚本使用区分大小写的规则。实测 buffer pool 384 MiB、GTID ON、binlog ON、ROW。[验证范围](../sql-evidence/settlement.md)

## 连接与复现

向管理员领取团队域名、端口、开发库名、个人账号、口令和可信 CA。按分配替换占位值，PowerShell 仅在当前会话注入变量。Java 信任库需信任相同签发机构。

~~~powershell
$env:DB_URL = 'jdbc:mysql://<团队域名>:<端口>/<开发库>?sslMode=VERIFY_IDENTITY&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true'
$env:DB_USERNAME = '<个人账号>'
$env:DB_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host '数据库口令' -AsSecureString)).Password
$env:MYSQL_SSL_CA = '<可信CA文件绝对路径>'
mysql --host=<团队域名> --port=<端口> --user=$env:DB_USERNAME --password --ssl-mode=VERIFY_IDENTITY --ssl-ca=$env:MYSQL_SSL_CA --database=<开发库>
~~~

~~~sql
SET time_zone='+00:00';
SELECT VERSION();
SELECT 1;
SELECT DATABASE(), @@character_set_database, @@collation_database, @@innodb_buffer_pool_size;
SHOW SESSION STATUS LIKE 'Ssl_cipher';
SELECT @@gtid_mode, @@log_bin, @@binlog_format;
~~~

核对目标库和非空密码套件。连接超时检查网络入口和允许来源，证书错误检查域名、CA 链和系统时间，权限错误由管理员复核库级授权。后端从[配置文件](../../backend/src/main/resources/application.yml)读取前三项。其他成员复现时登记日期、角色、版本、SELECT 1 与 TLS 结果，隐去真实地址及账号。[S1-02 既有连接记录](../sql-evidence/flight-s1-02.md)可交叉核对，本文新增步骤待另一名成员复现。

## 初始化顺序

管理员为开发与隔离测试分别分配库、账户及来源范围。下列为审批后的空测试库示例，随机口令仅经私密渠道交付。

~~~sql
CREATE DATABASE test_schema CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER 'test_builder'@'<允许来源>' IDENTIFIED BY RANDOM PASSWORD REQUIRE SSL;
GRANT SELECT, INSERT, UPDATE, CREATE, INDEX, REFERENCES, TRIGGER, CREATE TEMPORARY TABLES
 ON test_schema.* TO 'test_builder'@'<允许来源>';
~~~

共享开发库已有航班及投保测试数据。全量建表仅在分配的空库中进行，先核对 DATABASE() 与 SHOW TABLES。使用 mysql 客户端从仓库根目录执行，遇错立即停止，DDL 分段提交，重试先核对已有对象。

~~~sql
SOURCE sql/schema/flight.sql
SOURCE sql/schema/reserve.sql
SOURCE sql/schema/policy.sql
SOURCE sql/schema/claim.sql
SOURCE sql/schema/finance.sql
SHOW TABLES;
~~~

应有 15 张核心表。按[验证记录](../sql-evidence/settlement.md)复核约束。迁移账号与应用账号分离，应用按表授予所需读写，流水只追加。开发成员使用个人账户，撤销离组授权。Agent 只读视图由[运维方案](operations.md)单独配置。

## 容量估算

[两年 14,080,679 条航班](../sql-evidence/flight-s1-02.md)对应本次 information_schema.tables 的 data_length + index_length 估值，标识 2,782,904,320 字节，明细 3,065,446,400 字节，归因 145,424,384 字节，合计约 5.58 GiB。相同分布每千万条约 3.96 GiB。首期建议每节点至少为当前航班表预留三倍空间约 17 GiB，覆盖在线数据、重建副本和增长。另计业务表、暂存、binlog 日增量乘保留天数、异地备份。实际剩余磁盘和物理内存须由实例控制台核实。

384 MiB 约覆盖上述数据与索引的 6.7%。压测前后采集 SHOW GLOBAL STATUS 中 Innodb_buffer_pool_reads、Innodb_buffer_pool_read_requests、Threads_connected、Created_tmp_disk_tables 的增量或峰值，并比较查询 P95。按可用内存扣除系统、峰值连接与排序临时区后评估扩大缓存，验证无交换和延迟恶化再申请变更。
