# 民航航班动态运控与参数化航延险自动理赔平台

> 《高级数据库技术与应用（MySQL）》期末综合项目

## 项目简介

本平台以美国交通统计局（BTS）公开航班数据为基础，面向民航运控、旅客投保与保险精算等业务场景，构建集航班查询、动态运控、航延险投保、参数化自动理赔、资金清算及精算分析于一体的全栈数据库应用系统。

## 项目目标

- **业务闭环完整**：覆盖不少于 3 类业务角色和 5 条核心业务流程，打通“航班查询 → 航延险投保 → 延误状态更新 → 自动理赔 → 资金清算”完整链路。
- **千万级真实数据**：建设不少于 10 张核心业务表的 MySQL 数据库；项目数据目标为清洗去重后实际入库不少于 **1,000 万条** BTS 真实航班记录（课程最低要求为 100 万条），以航班主表 `COUNT(*)` 结果核验。
- **MySQL 关键技术验证**：结合真实业务场景落实并验证索引与 SQL 优化、事务与并发控制、主外键与约束、大表分区、主从复制与读写分离及 binlog 时间点恢复。
- **工程可复现**：基于 Spring Boot 与 Vue 3 构建可本地独立部署运行的前后端应用，并保留完整建表、数据处理与性能验证材料。

## 技术栈

| 层级 | 技术选型 | 说明 |
| --- | --- | --- |
| 后端 | Java 21、Spring Boot 3.5、MyBatis-Plus、Maven | 按业务模块划分的单体架构，提供 Maven Wrapper |
| 前端 | Vue 3、TypeScript、Vite、Vue Router | 按业务功能目录划分，通过 `/api` 代理访问后端 |
| 数据库 | MySQL | 具体版本与主从部署配置由团队统一确认 |

> 具体依赖版本以 `backend/pom.xml` 和 `frontend/package-lock.json` 为准。

## 项目结构

```text
backend/       Spring Boot 后端工程，按业务模块分包
frontend/      Vue 3 前端工程，各业务模块独立开发
sql/           建库建表、约束、索引优化及运维演练 SQL 脚本
scripts/       BTS 数据采集、清洗校验及批量导入脚本
docs/          开发约定、系统设计、阶段计划与 MySQL 技术验证材料
```

## 快速开始

### 环境要求

- **JDK 21**
- **Node.js 20.19+ 或 22.12+**（含 `npm`）
- **MySQL**（后端初始健康检查可在未连接数据库时运行；执行真实业务前需准备对应数据库实例与表结构）

### 启动后端

在仓库根目录执行（也可直接在 IntelliJ IDEA 中导入 `backend/pom.xml`）：

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

Linux / macOS 可使用 `./mvnw spring-boot:run`。服务默认监听 `8080` 端口，访问 `GET http://localhost:8080/api/health` 返回 `code: 0` 即表示启动成功。

### 启动前端

新开一个终端，在仓库根目录执行：

```powershell
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的本地地址（默认 `http://localhost:5173`）。开发服务器会自动将 `/api` 请求代理至后端（默认 `http://127.0.0.1:8080`）。

### 环境变量配置

后端与前端开发代理均支持通过环境变量覆盖默认配置，避免将真实凭据写入仓库：

| 环境变量 | 默认值 | 适用范围 | 说明 |
| --- | --- | --- | --- |
| `DB_URL` | `jdbc:mysql://127.0.0.1:3306/flight_delay_insurance` | 后端 | MySQL JDBC 连接串 |
| `DB_USERNAME` | `flight_delay` | 后端 | 数据库登录用户名 |
| `DB_PASSWORD` | 空值 | 后端 | 数据库登录密码 |
| `SERVER_PORT` | `8080` | 后端 | 后端 HTTP 服务监听端口 |
| `API_PROXY_TARGET` | `http://127.0.0.1:8080` | 前端（开发） | Vite `/api` 代理目标地址 |

数据库实例、业务库及账户须按照团队确定的初始化方案创建。

## 构建与校验

- **后端测试与打包**：在 `backend/` 目录执行 `.\mvnw.cmd test`（快速测试）或 `.\mvnw.cmd clean verify`（交付前完整校验）。
- **前端类型检查与构建**：在 `frontend/` 目录执行 `npm ci && npm run build`。

## 文档导航

- [模块与接口开发约定](docs/README.md) — 业务模块划分、包目录规范与公共 API 契约
- [阶段任务计划与认领流程](docs/plans/README.md) — 团队任务拆解、认领规则与验收标准
- [MySQL 技术验证材料规范](docs/sql-evidence/README.md) — SQL 优化、并发、主从与恢复实验归档要求
- [数据库脚本说明](sql/README.md) — 建表、约束、索引及运维 SQL 组织方式
- [数据处理脚本说明](scripts/README.md) — BTS 数据采集、清洗与导入脚本规范
