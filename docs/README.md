# 模块与接口开发约定

项目采用按业务模块组织的单体后端及独立前端。每个模块负责人同步维护数据库设计、接口、页面和性能实验。

| 业务模块 | 后端包（com.flightdelayinsurance.module 下） | 前端目录 |
| --- | --- | --- |
| 航班运控 | flight | src/features/flight |
| 保险投保 | policy | src/features/policy |
| 自动理赔与申诉 | claim | src/features/claim |
| 资金清算 | finance | src/features/finance |
| 查询与精算分析 | analytics | src/features/analytics |

后端模块内部按实际需要建立 controller、service、mapper、entity、dto 等子包。公共接口响应放在 `common/api/`，业务异常及 MVC 错误处理放在 `common/exception/`。MyBatis Mapper 接口使用 `@Mapper` 标注。前端公共请求逻辑位于 `src/api/`，业务组件与页面放入对应模块目录。

## 接口约定

初版接口统一以 `/api` 开头，响应格式为 `{ code, message, data }`。成功的业务码为 0，失败时使用对应的 HTTP 状态和非零业务码。模块可抛出 `BusinessException` 统一返回业务错误，前端通过公共请求函数获取响应。

已实现的公共接口：

| 方法 | 路径 | 功能 |
| --- | --- | --- |
| GET | /api/health | 检查后端应用是否正常启动 |

各模块在开发前共同确认关联字段、业务状态、接口请求和响应格式。完成表结构及接口设计后，将文档提交到本目录。

## 阶段任务计划

参见[阶段任务计划与认领流程](plans/README.md)。
