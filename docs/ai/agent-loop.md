# Java Agent 与只读工具

投保、理赔、购险建议和精算共用 Spring Boot 进程内的 `AgentLoop`、`ToolRegistry`、`AssistantChat` 和 `POST /api/ai/chat`。原有单轮接口继续可用。管理员和旅客各用自己的模型配置，工具权限取自登录身份。代码入口见 [ai](../../backend/src/main/java/com/flightdelayinsurance/module/ai)、[PolicyAgent](../../backend/src/main/java/com/flightdelayinsurance/module/policy/rag/PolicyAgent.java) 和 [AnalyticsAgentService](../../backend/src/main/java/com/flightdelayinsurance/module/analytics/AnalyticsAgentService.java)。

```mermaid
flowchart LR
  U[问题和 previous] --> B[认证与业务对象校验]
  B --> M[加载本范围历史并注册工具]
  M --> L[模型判断]
  L -->|按需调用| T[ToolRegistry]
  T --> S[从库报表或受控 SQL]
  T --> R[审核条款检索]
  T --> P[本人数据或规则计算]
  T --> G[按真实结果绘图]
  S & R & P & G --> F[工具事件与 tool_call_id 回传]
  F --> L
  L -->|模型正文| U2[流式 Markdown]
  F --> V[独立的资料、业务凭证及图表]
```

## 直接对话和业务证据

模型可以直接回复或调用工具。两个入口共用 [ModelStream](../../backend/src/main/java/com/flightdelayinsurance/module/ai/ModelStream.java)，只将消息的 content 作为文本增量发送，工具参数和推理片段不进入正文。最终 answer 保留最后一轮模型文字。兼容字段 mode 和 status 描述本轮的工具结果，不参与正文生成。

[AssistantChat](../../frontend/src/components/AssistantChat.vue) 渲染 Markdown 表格、列表与强调，禁用原始 HTML、模型生成的图片及链接。相关资料默认折叠，公开材料外链仅从审核清单取得。citations 收录本轮实际检索到的条款和业务工具关联的条款，不能据此推断模型逐条引用或正确理解了这些材料。

服务端不审核模型措辞、数字或结论。涉及试算时，trials 展示各次 Java 计算结果，trial 兼容最后一次试算。本人理赔工具的 claimRecord 展示账户核对结果。精算的 results、facts、charts、warnings 独立于正文。查询失败或结果为空时仍保留模型说明，工具状态单独展示。模型可能遗漏工具或写错数值，请以真实记录和适用版本的合同为准。助手工具无权修改投保、支付和理赔状态。

本人理赔的助手历史仅保留已核查的主题，后续查询重新取证。用户自己输入的原文仍在短期历史中。

## 工具与权限

| 工具 | 适用范围 | 事实来源 |
| --- | --- | --- |
| search_knowledge | 旅客、已启用检索的管理员 | 审核清单、bge-m3、Qdrant 语义和稀疏召回、RRF、bge-reranker-v2-m3。重排失败保留融合排序 |
| current_context | 旅客 | 所选产品、航班和本人保单的可展示状态 |
| claim_record | 本人保单 | 后端校验保单、旅客及对应理赔入账流水 |
| calculate_payout | 旅客 | 结构化小时与分钟或本人实际到达事件，按匹配版本试算 |
| route_risk | 有航线的旅客 | 绑定航班起降机场的 BTS 历史统计，模型只能选择日期 |
| execute_sql、build_chart | 管理员 | 授权汇总视图、最近一次有效统计结果的真实列 |
| 六个报表工具 | 获准访问精算的角色 | 现有航班明细、准点率、延误率、归因、天气和结算统计 |

模型可以澄清、调用多个工具或结束。Java 不重写用户追问，不按问句切换 SQL，也不覆盖模型选定的统计参数。工具执行时发出 SSE 记录，含名称、耗时、行数或错误类型。完全重复的调用在本轮复用，未执行的调用不计为新查询。多轮凭据绑定身份、主题和业务对象，进程内保留最近 6 轮，15 分钟失效，最多 256 份快照。重启或切换对象后需新建会话。

每轮在发起新的模型或工具调用前检查 45 秒和 96,000 字符的上下文增量预算。模型和数据库另有请求超时，正在执行的请求或精算收尾可能超出该预算。精算可额外配置 AGENT_MAX_TOOL_CALLS。请勿在问题中输入个人隐私、凭据或敏感记录，提问和必要的工具结果会发送给已配置的外部模型。

## 统一查询入口

[AnalystSql](../../backend/src/main/java/com/flightdelayinsurance/module/analytics/AnalystSql.java) 管理逻辑目录。[ReadQuery](../../backend/src/main/java/com/flightdelayinsurance/module/analytics/ReadQuery.java) 递归构造只读语法树，限定表来源、函数、列投影和语法，标识符按规则引用，值交给 JDBC 绑定。每个叶表都替换为限定 2024 至 2025 年的投影，CTE 和子查询逐层解析。MySQL 负责字段作用域、类型、分组语义和计算。

| 逻辑来源 | 行粒度 | 说明 |
| --- | --- | --- |
| v_analytics_rollup | 航司日 | grain=C，按 bts_carrier_code 查航司 |
| v_analytics_rollup_routes | 有向航线日 | 映射到带 origin_code、destination_code 的 v_analytics_rollup，grain=D。用三字码匹配机场 |
| v_analytics_settlement_product_daily | 保险产品日 | 模拟 CNY 流水，日期按 UTC |

支持 SHOW TABLES、DESCRIBE、SHOW INDEX FROM、EXPLAIN SELECT，以及聚合、表达式、CASE、JOIN ON、HAVING、派生表、子查询、非递归 CTE、窗口排名与排序。目录返回授权投影，视图没有独立索引。EXPLAIN 在账号有权限时返回裁剪后的计划，此次本机账号因 MySQL 1345 无法查看，允许继续查询。禁止任意表、任意函数和多语句。查询最多 8 个来源、6 层 SELECT、100 行结果，连接池并发 2，执行超时 5 秒。要求从库只读且心跳在 60 秒内，失败不切回主库。

航班量取 SUM(total)，COUNT(*) 只统计汇总行。关联不同粒度前应分别聚合，避免重复计数。模型可以给输出列取别名。图表序列仅来自查询结果。模型仍可能选择错误指标或分母，答辩时应同时展示工具结果。

## 复测

先启动本地 MySQL 主从、心跳、Qdrant 和业务后端。准备 `local-docs/测试账号.txt`（用户名与密码用制表符分隔）、`典型旅客账号.csv`。设置 FDI_TEST_DIR 可替换私有目录。以下命令调用实际模型并消耗配额，仅登录、查询和登出。

```powershell
$env:FDI_TEST_PORT='18082'
$env:FDI_CHAT_ONLY='1'
python -X utf8 scripts/backend/verify_ai.py
Remove-Item Env:FDI_CHAT_ONLY
python -X utf8 scripts/backend/replay_agent.py all
```

[题库](../../scripts/backend/agent_cases.json) 的 p、h、x、a、z、sum 可单独运行。输出按时间戳保存至私有目录。状态统计只说明调用结果，准确性另按 [验收记录](agent-evaluation.md) 核对。
