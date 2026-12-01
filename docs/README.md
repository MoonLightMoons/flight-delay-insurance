# 模块与接口开发约定

本项目采用按业务模块组织的单体后端与独立前端架构。各模块负责人同步维护本模块的数据库设计、接口定义、前端页面以及 MySQL 技术验证实验。

## 1. 业务模块划分

| 业务模块 | 后端包路径（`com.flightdelayinsurance.module.*`） | 前端目录 | 前端路由 |
| --- | --- | --- | --- |
| 航班运控 | `flight` | `src/features/flight` | `/flights` |
| 保险投保 | `policy` | `src/features/policy` | `/policies` |
| 自动理赔与申诉 | `claim` | `src/features/claim` | `/claims` |
| 资金清算 | `finance` | `src/features/finance` | `/finance` |
| 查询与精算分析 | `analytics` | `src/features/analytics` | `/analytics` |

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

各模块在进入编码前，须共同确认跨模块关联字段、业务状态枚举及接口请求/响应契约，并将定稿设计文档提交至 `docs/` 对应子目录。

## 3. 文档目录约定

```text
docs/
├── README.md          # 本文档：模块划分与接口开发约定
├── plans/             # 阶段任务计划与认领记录
├── sql-evidence/      # MySQL 性能调优、并发、主从与恢复实验记录
├── design/            # 公共架构、ER 图与各业务模块详细设计（阶段一产出）
├── data/              # BTS 数据源清单、字段映射与清洗说明（阶段一产出）
├── database/          # 数据库环境、主从复制与运维规划（阶段一产出）
└── ai/                # RAG 条款资料、评测集与 Agent 设计（阶段一产出）
```

## 4. 阶段任务计划

查看当前阶段目标、任务认领表与验收流程：[阶段任务计划与认领流程](plans/README.md)。
