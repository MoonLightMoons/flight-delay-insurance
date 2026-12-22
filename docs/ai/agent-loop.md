# 精算与条款问答的共用工具循环

两个入口保留原有请求与响应格式。用户在一次请求中可以得到多轮工具查询后的答案。每个请求独立保存消息与工具结果，跨请求不保留记忆。

1. 控制器从当前登录身份决定可用工具。模型返回的角色、工具名和参数都不能扩大授权范围。
2. AgentLoop 将模型请求按原顺序分派给业务处理器，使用 tool_call_id 把结果传回。相同工具名与完全相同的参数字符串复用本次结果，整轮没有新调用时停止。
3. 新一轮或新调用开始前检查 45 秒时间预算和 96,000 字符的累计消息增量预算。预算不打断正在执行的请求，最后一次收尾调用可能额外耗时。AGENT_MAX_TOOL_CALLS 默认为 0，正整数可进一步限制精算工具次数。统计查询最多 100 行，完整传回模型，保留 truncated。若模型没有产生可用答案，检查原始行和引用。
4. 图表由服务端根据真实结果生成。金额原始值保留两位小数，仅图表序列转为数值。

## 条款问答

POST /api/policy-questions 先校验产品版本或本人保单，核对检索片段和审核原文。DeepSeek 可以调用 read_clauses 取得该问题的材料。原文范围由后端决定。生成内容需要通过引用和数值校验，否则返回审核原文。其他兼容模型保留结构化生成路径。

明确到达延误的整小时换算成分钟，试算直接由 Java 执行。起飞延误不能据此认定到达延误。三种保险有什么区别这一类问题提取每款审核产品第 1、3 条，展示保费和延误赔付，不能据此推断实际在售状态。

## 管理员精算

POST /api/analytics/agent/queries 保留原有统计工具。仅保险管理员可以使用 execute_sql。模型可生成下列语法的查询，函数可选 MAX、MIN、AVG、SUM，金额列可选 payout_amount 或 premium_amount。统计日为 UTC，区间左闭右开，只计有记录的日期。

```sql
SELECT product_code, MAX(payout_amount)
FROM v_analytics_settlement_product_daily
WHERE settled_on >= '2025-12-01' AND settled_on < '2026-01-01'
GROUP BY product_code
```

SettlementSql 校验整条语句并重建只读查询，日期限定在 2024 至 2025 两年，绑定日期、CNY 和行数，通过 ReplicaReader 执行。没有直通 SQL、明细表访问或主库回退。手动工具接口仍限原有工具。

## 本地验证

在 backend 执行 mvnw.cmd test 和 mvnw.cmd clean verify。AgentLoopTest 验证六次不同请求后遇到重复会停止，AnalyticsAgentFlowTest 验证第 24 行返回模型、非管理员无法分派 SQL、日期绑定和金额图表。PolicyRagTest 覆盖小时换算和六条引用。

2026-12-22 使用本地 MySQL 从库、Qdrant 与 DeepSeek 联调。管理员询问 2025 年 12 月各产品单日最高赔款，模拟流水返回 BASIC 2900 元、PLUS 19800 元、STD 6800 元。旅客访问精算接口得到 HTTP 403。标准版到达延误 2 小时试算 200 元，保费和截止时间问答均生成带引用的回答。既有回归覆盖七组分析、九项赔付边界、生成与拒答、五个历史旅客案例。
