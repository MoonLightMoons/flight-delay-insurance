# 精算与条款问答的共用工具循环

原有两个单次入口保留请求与响应格式。业务模式下，精算、投保、理赔共用 AssistantChat 和 POST /api/ai/chat。单轮工具缓存随请求结束释放，多轮追问通过服务端短期记忆衔接。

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

## 多轮对话与流式响应

前端用带登录令牌的 fetch 发起 POST，响应为 UTF-8 的 text/event-stream。请求包含 topic（analytics 或 policy）和 question。旅客沿用 productId、flightId 或 policyId。追问携带上轮返回的 previous。浏览器只在当前组件中显示历史，刷新页面或点击新对话会重新开始。

- 服务端重新检查登录角色和保单归属。对话凭据绑定 actor、主题、产品、保单和航班。内存中最多保留 256 个轮次快照，每个快照包含最近 6 轮，15 分钟后失效，后续读取时清理。服务重启后需新建对话，多实例部署需会话亲和或共享存储。
- phase 提示阶段，tool 记录实际调用、时间、返回行数或引用数。精算模型读取工具返回后，DeepSeek 的答复以 delta 增量传输。最终 result 包含完整答案、图表和数据。前端只展示最新一轮图表，历史文字和执行记录可回看。断流时提示错误，停止按钮终止浏览器接收，已发出的模型调用可能继续计费。
- 精算追问向模型提供历史问题和回答摘要，要求重新读取统计数据。旅客追问只解析明确到达延误后的时长变化和依据追问，逐次校验保单和审核条款。旅客端显示处理进度，最终答复通过引用和金额校验后整条显示。通用开放域对话不在当前范围内。
- 发生 400 或 403 时检查对话是否过期以及当前角色和业务对象。流建立后的错误通过 error 和 status 字段传递。兼容的旧问答接口、手动统计与演示入口仍可使用。

## 航班统计扩展

保险管理员可使用 flight_sql。服务端重建参数化查询，固定使用航司日粒度 grain='C'。允许 MAX、MIN、SUM、AVG 和 total、cancelled、delay_count 三列。均值仅统计该航司有数据的日期。

```sql
SELECT bts_carrier_code, MAX(cancelled)
FROM v_analytics_rollup
WHERE flight_date >= '2025-12-01' AND flight_date < '2026-01-01'
GROUP BY bts_carrier_code
```

## 浏览器验收记录

2026-12-22 在本地 Vite 预览代理、独立 Spring Boot 测试端口、Docker MySQL 和 Qdrant 上使用 Edge 验收。测试结束退出测试账号。

| 场景 | 结果 |
| --- | --- |
| 管理员问 2025 年 12 月各航司单日最多取消多少班，再问那上个月呢 | 依次查询 12 月和 11 月，各 14 行并生成柱状图，两轮均收到多个文本增量 |
| 标准版到达延误 119 分钟，追问那 2 小时呢 | 分别试算 0 和 200 元，新对话后可见轮次归零 |
| 理赔详情内查询本人保单的赔付情况 | 返回审核依据和一条引用 |
| 改产品复用上一轮凭据 | HTTP 400 |
| 运控员访问旅客工具、旅客和运控员访问精算 | 均为 HTTP 403 |

在仓库根目录使用 PowerShell 运行以下命令可单独复测对话。端口改为本次启动的业务后端端口。测试会调用真实模型，要求当前标准版为 120 分钟赔 200 元。脚本从 local-docs 下的课设测试账号.txt 或测试账号.txt 读取测试账号。

```powershell
$env:FDI_TEST_PORT='18082'
$env:FDI_CHAT_ONLY='1'
python -X utf8 scripts/backend/verify_ai.py
Remove-Item Env:FDI_CHAT_ONLY
```
