# 项目文档与开发约定

第二阶段入口 · [后端部署及接口](design/backend.md) · [隔离环境验收](../scripts/backend/README.md) · [后端专项与实测](sql-evidence/backend.md)


本项目采用按业务模块组织的单体后端与独立前端架构。各模块负责人同步维护本模块的数据库设计、接口定义、前端页面以及 MySQL 技术验证实验。

## 按任务查阅

| 任务 | 入口 |
| --- | --- |
| 首次运行与联调 | [启动前后端](../README.md#快速开始) · [连接远端 MySQL](database/environment.md) · [投保预览与写入范围](../scripts/policy/README.md) |
| 核对跨模块依赖 | [全局 ER 图、字段和接口契约](design/common.md) · [建表脚本](../sql/schema/) |
| 复核真实航班数据 | [BTS 数据来源与清洗](data/bts-source.md) · [逐月对账及执行计划](sql-evidence/flight-import-and-query.md) |
| 调试条款问答 | [资料来源](ai/rag-sources.md) · [理赔评测集](ai/rag-evaluation.md) · [投保与问答实测](sql-evidence/policy/README.md) |
| 核对验收进度 | [第一阶段交付物](plans/01-data-and-design.md) · [实验记录索引](sql-evidence/README.md) · [复制与恢复方案](database/operations.md) |
| 课程交付：数据库脚本 | [建库建表、索引、数据生成与核心统计 SQL 清单](database-scripts.md) |

共享开发库已部署 24 张表和 10 个视图，见[全局 ER 总图](design/er-overview.svg)。首次联调先核对目标库与 TLS 会话，空库初始化步骤仅用于新分配的隔离库。

## 1. 业务模块划分

| 业务模块 | 后端包路径（`com.flightdelayinsurance.module.*`） | 前端目录 | 前端路由 |
| --- | --- | --- | --- |
| [航班运控](design/flight.md) | `flight` | `src/features/flight` | `/flights` |
| [保险投保](design/policy.md) | `policy` | `src/features/policy` | `/policies` |
| [自动理赔与申诉](design/claim.md) | `claim` | `src/features/claim` | `/claims` |
| [资金清算](design/finance.md) | `finance` | `src/features/finance` | `/finance` |
| [查询与精算分析](design/analytics.md) | `analytics` | `src/features/analytics` | `/analytics` |

此外，系统级基础能力统一置于公共模块中：

- 后端系统接口：`com.flightdelayinsurance.module.system`（如健康检查）
- 前端系统总览：`src/features/overview`（对应路由 `/`）

### 工程内部组织

- **后端**：各业务模块按需拆分 `controller`、`service`、`mapper`、`entity`、`dto` 等子包；公共响应体位于 `common/api/`，统一业务异常与全局异常拦截位于 `common/exception/`；MyBatis Mapper 接口统一使用 `@Mapper` 标注。
- **前端**：公共 HTTP 封装与基础接口调用位于 `src/api/`，共享组件位于 `src/components/`，各业务模块的页面、组件与局部状态归入对应 `src/features/<module>/` 目录。

## 2. 接口约定

### 路径与统一响应格式

所有后端接口统一以 `/api` 为前缀，使用 `ApiResponse<T>` 返回 JSON 响应：

```json
{
  "code": 0,
  "message": "OK",
  "data": {}
}
```

- **成功响应**：业务码 `code` 固定为 `0`，`data` 承载业务数据。
- **异常响应**：返回对应的 HTTP 状态码，且 `code` 为非零错误码（当前全局异常处理器默认与 HTTP 状态码一致），`message` 提供可读错误说明，`data` 为 `null`。
- **异常抛出**：业务层可直接抛出 `BusinessException(HttpStatus, message)`，由 `ApiExceptionHandler` 统一转换为标准错误响应；前端统一通过 `src/api/http.ts` 发起请求并解析响应。

### 已实现的公共接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/api/health` | 检查后端应用运行状态，返回服务名称与 `UP` 状态 |

健康检查只反映应用进程状态。投保预览和隔离演示的可用接口见[投保设计](design/policy.md)。跨模块接口开发前按[公共契约](design/common.md)核对字段类型、分页方式、枚举和错误码。

各模块负责人将设计写入 `design/`，把可复现的实验结果归档到 `sql-evidence/`，并在[阶段计划](plans/README.md)登记交付物和待验收项。
