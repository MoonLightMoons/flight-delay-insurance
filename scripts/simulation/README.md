# BTS 航延险经营仿真

在仓库根目录用 JDK 21 和 MySQL Connector/J 运行 [Simulate.java](Simulate.java)。脚本读取进程变量 DB_URL、DB_USERNAME、DB_PASSWORD，缺项从根目录 .env 读取。使用团队开发账号和 VERIFY_IDENTITY 连接 flight_delay_insurance 主库。需要临时表权限，持久化另需建表、外键引用和读写权限。

~~~powershell
$jdbc = "$env:USERPROFILE/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java
~~~

默认在会话临时表运行首批 1 万单，断开即释放。临时表使用 CREATE TABLE LIKE，保留列、索引和 CHECK，外键在持久化时验证。与数据库负责人协调容量和复制窗口后，先导入 1 批，核对下方容量及从库延迟，再按需要增加至 50 批。

~~~powershell
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java --import 1
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java --import 50
~~~

参数为累计目标批数。持久化时按线上表定义建 11 张 sim_ 前缀表，保留外键，航班引用原 flight_identity，其他引用均在仿真表内部。批次由 MySQL 命名锁串行执行，每批一个事务，失败后用同一命令续跑，从已提交的最大保单编号推断进度。重复运行已达到的目标只核对数据。DDL 独立提交，中断后核对表定义和 BTS-SIM-500K-V1 注释。仅脚本维护这组表，应用交易、登录和线上报表仍使用原表。

## 迁入正式业务表

[迁移程序](Migrate.java) 针对本次固定的 BTS-SIM-500K-V1 数据。先用上面的命令生成完整 50 批暂存数据。确认正式表 10000001 至 11000000 编号区间空闲、三款产品与暂存表一致，在暂停业务写入的窗口用具备相应权限的开发账号运行。使用与生成程序相同的连接参数。程序按批次边界续跑，若正式表出现其他写入导致冲突，应先检查冲突记录。

~~~powershell
$classes = Join-Path $env:TEMP "fdi-simulation-classes"
javac -encoding UTF-8 -d $classes scripts/simulation/Simulate.java scripts/simulation/Migrate.java
java -cp "$classes;$jdbc" Migrate migrate
~~~

每批 1 万份保单，连同理赔、申诉、调度、流水和账户余额在同一事务提交。复用原航班、原产品，其他关联编号加 10000000。历史准备金为 10000001，快照 reserveId 同步调整。历史保单已到期，理赔已付款或拒赔，调度已完成。表中自增编号随显式插入向前推进。后续查询用准备金编号和保单快照 source 识别批次。按原始航班日期统计覆盖范围，投保时间提前 24 小时。

迁移末尾自动逐表核对行数、映射后的字段、钱包、准备金和航班日期。需要独立复查时执行 verify。只有确认可以删除来源表时才执行 cleanup，该命令会再次验证，然后一次删除指定的 11 张暂存表。

~~~powershell
java -cp "$classes;$jdbc" Migrate verify
java -cp "$classes;$jdbc" Migrate cleanup
~~~

清理后可在正式表中查询历史业务。

~~~sql
SELECT p.product_code, COUNT(*) AS policies, SUM(c.status='PAID') AS paid,
       SUM(i.premium_amount) AS premiums, SUM(c.payout_amount) AS payouts
FROM insurance_policy i JOIN insurance_product p USING(product_id)
JOIN insurance_claim c USING(policy_id)
WHERE i.reserve_id=10000001 AND i.terms_snapshot->>'$.source'='BTS-SIM-500K-V1'
GROUP BY p.product_code;
~~~

## 数据口径

- [批次 SQL](batch.sql) 将 2024—2025 年的 731 天分为 50 个互斥区间。各区间按固定种子和航班 ID 排序，从有延误记录的到达航班（含早到、准点）及取消航班抽取 1,000 班。排除备降、缺失延误与推算到达时间异常的记录。每班 10 人，每 5 批轮换一次旅客，满规模共 5 万人、50 万单，校验 731 天每天都有航班且每人投保 10 次。固定原始 ID、时区和产品版本可重现抽样。
- 航班状态和到达延误取自 BTS。预计起飞时间按始发机场时区换算。目的地当地起飞时刻之后首次出现的计划到达钟点加上延误分钟得到推算到达时间，取消事件以计划起飞时间代替。跨夏令时和跨日期航线可能有误差。事件 JSON 带 estimatedTime 标记。
- 首次运行复制 BASIC、STD、PLUS 的 1.0 条款，按固定散列近似等概率分配。提前 24 小时投保，按保单快照门槛（含等于）与取消赔款结算，保障结束时刻不含在内。每单一条理赔决策，赔付成功才生成赔款流水。延误至少 15 分钟且未达门槛的拒赔中约 5% 模拟申诉并复核维持原判。所有保单、旅客、金额、申诉和事件均为仿真。
- 每人初始 5,000 元，准备金初始 1 亿元。首尾盘点分别为 2023-12-01 和 2026-02-01 UTC。每批校验保单、事件、理赔与收付款关联，最终逐钱包、准备金按流水对账，满规模再核对期末快照。

## 清理前核对暂存表容量与产品经营结果

InnoDB 表空间统计为估计值，另需计入 binlog、临时文件和从库空间。下方查询在持久化后运行。

~~~sql
SELECT table_name, ROUND((data_length+index_length)/1048576,2) AS allocated_mib
FROM information_schema.tables
WHERE table_schema=DATABASE() AND table_comment='BTS-SIM-500K-V1'
ORDER BY allocated_mib DESC;

SELECT p.product_code, COUNT(*) AS policies, SUM(c.status='PAID') AS paid,
       SUM(i.premium_amount) AS premiums, SUM(c.payout_amount) AS payouts,
       ROUND(100*SUM(c.payout_amount)/SUM(i.premium_amount),2) AS loss_ratio_pct
FROM sim_insurance_policy i JOIN sim_insurance_product p USING(product_id)
JOIN sim_insurance_claim c USING(policy_id) GROUP BY p.product_code;
~~~

## 2026-12-20 远端主库实测

按上述命令先导入 1 批再续跑至 50 批。以 flight_identity.flight_date 的始发地日期统计，2024 年 366 天共 250,650 单，2025 年 365 天共 249,350 单。24 个月每月抽取 1,932 至 2,148 班，每班 10 单。

5 万名旅客各 10 单。50 万条理赔中延误赔付 20,315 笔、取消赔付 7,420 笔、未达门槛 472,265 笔。共 4,365 条申诉、527,735 条流水、100,002 条盘点快照。保费 10,823,190 元，赔款 6,557,100 元，期末准备金 104,266,090 元。钱包、准备金及期末快照核对通过。按 information_schema.tables 统计，11 张仿真表数据及索引约 0.907 GiB。从库连接返回 08S01，复制进度待核验。

正式表迁移完成后，首次核对发现 49,676 条盘点金额误用初始值，已按来源逐条修正并限定初始化仅用于钱包和准备金。两次全量比对通过后清理了 11 张暂存表。清理后主库共有 500,002 份保单、500,002 条理赔、527,738 笔流水，待调度事件为零。原钱包 5,160 元，原准备金 999,840 元。

## 历史旅客登录账号

适用范围为正式表中的 BTS-SIM-500K-V1 批次。账号名从 passenger00001 到 passenger50000，后五位加 10000000 得到旅客 ID。角色为 PASSENGER，登录后按原有旅客和钱包关联查询。已完成导入的环境直接使用本机留存的清单。

首次部署在仓库根目录运行，使用具备临时表权限、项目库读取权限和 app_user 插入权限的开发账号。连接配置沿用上面的迁移程序。

~~~powershell
python -X utf8 scripts/simulation/passenger_accounts.py
$jdbc = "$env:USERPROFILE/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
java -cp $jdbc scripts/simulation/ImportPassengers.java
~~~

[生成程序](passenger_accounts.py) 为每名旅客生成独立随机密码和 16 字节盐，沿用后端 PBKDF2-HMAC-SHA256、600000 次迭代及 256 位输出。每 500 行保存进度，中断后在同一工作目录重跑。完整清单位于 Git 忽略的 local-docs/旅客账号.csv。已存在该文件时生成程序会停止。

[导入程序](ImportPassengers.java) 先核对本机清单和进度文件，再将编号、用户名和摘要批量写入会话临时表。核对旅客来源、钱包、角色、登录状态及账号冲突后，在同一事务内插入缺失账号并比对全部 50000 组绑定。导入失败时保留清单和进度文件，重新运行导入程序。核验通过后可清理本机的 local-docs/旅客账号生成进度.tsv。凭据清单仅供本机使用。
