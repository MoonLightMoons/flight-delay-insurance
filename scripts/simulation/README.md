# BTS 航延险经营仿真

在仓库根目录用 JDK 21 和 MySQL Connector/J 运行 [Simulate.java](Simulate.java)。脚本读取进程变量 DB_URL、DB_USERNAME、DB_PASSWORD，缺项从根目录 .env 读取。使用团队开发账号和 VERIFY_IDENTITY 连接 flight_delay_insurance 主库。需要临时表权限，持久化另需建表、外键引用和读写权限。

~~~powershell
$jdbc = "$env:USERPROFILE/.m2/repository/com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar"
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java
~~~

默认在会话临时表运行首批 1 万单，断开即释放。临时表使用 CREATE TABLE LIKE，保留列、索引和 CHECK，外键在持久化时验证。与数据库负责人协调容量和复制窗口后，先导入 1 批，核对下方容量及从库延迟，再按需要增加至 100 批。

~~~powershell
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java --import 1
java '-Dstdout.encoding=UTF-8' -cp $jdbc scripts/simulation/Simulate.java --import 100
~~~

参数为累计目标批数。持久化时按线上表定义建 11 张 sim_ 前缀表，保留外键，航班引用原 flight_identity，其他引用均在仿真表内部。批次由 MySQL 命名锁串行执行，每批一个事务，失败后用同一命令续跑，从已提交的最大保单编号推断进度。重复运行已达到的目标只核对数据。DDL 独立提交，中断后核对表定义和 BTS-SIM-V1 注释。仅脚本维护这组表，应用交易、登录和线上报表仍使用原表。

## 数据口径

- [批次 SQL](batch.sql) 将 2024—2025 年的 731 天分为 100 个互斥区间。各区间按固定种子和航班 ID 排序，从有延误记录的到达航班（含早到、准点）及取消航班抽取 1,000 班。排除备降、缺失延误与推算到达时间异常的记录。每班 10 人，每 10 批轮换一次旅客，满规模共 10 万人、100 万单。固定原始 ID、时区和产品版本可重现抽样。
- 航班状态和到达延误取自 BTS。预计起飞时间按始发机场时区换算。目的地当地起飞时刻之后首次出现的计划到达钟点加上延误分钟得到推算到达时间，取消事件以计划起飞时间代替。跨夏令时和跨日期航线可能有误差。事件 JSON 带 estimatedTime 标记。
- 首次运行复制 BASIC、STD、PLUS 的 1.0 条款，按固定散列近似等概率分配。提前 24 小时投保，按保单快照门槛（含等于）与取消赔款结算，保障结束时刻不含在内。每单一条理赔决策，赔付成功才生成赔款流水。延误至少 15 分钟且未达门槛的拒赔中约 5% 模拟申诉并复核维持原判。所有保单、旅客、金额、申诉和事件均为仿真。
- 每人初始 5,000 元，准备金初始 1 亿元。首尾盘点分别为 2023-12-01 和 2026-02-01 UTC。每批校验保单、事件、理赔与收付款关联，最终逐钱包、准备金按流水对账，满规模再核对期末快照。

## 核对容量与产品经营结果

InnoDB 表空间统计为估计值，另需计入 binlog、临时文件和从库空间。下方查询在持久化后运行。

~~~sql
SELECT table_name, ROUND((data_length+index_length)/1048576,2) AS allocated_mib
FROM information_schema.tables
WHERE table_schema=DATABASE() AND table_comment='BTS-SIM-V1'
ORDER BY allocated_mib DESC;

SELECT p.product_code, COUNT(*) AS policies, SUM(c.status='PAID') AS paid,
       SUM(i.premium_amount) AS premiums, SUM(c.payout_amount) AS payouts,
       ROUND(100*SUM(c.payout_amount)/SUM(i.premium_amount),2) AS loss_ratio_pct
FROM sim_insurance_policy i JOIN sim_insurance_product p USING(product_id)
JOIN sim_insurance_claim c USING(policy_id) GROUP BY p.product_code;
~~~
