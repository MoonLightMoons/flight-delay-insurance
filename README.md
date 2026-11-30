# 民航航班动态运控与参数化航延险自动理赔平台

《高级数据库技术与应用（MySQL）》期末综合项目。

## 项目简介

平台基于美国交通统计局（BTS）公开航班数据，提供航班查询、运控管理、航延险投保、自动理赔、资金清算及精算分析功能。

## 项目目标

- 实现不少于 3 类角色、5 条核心业务流程。
- 建立包含至少 10 张核心业务表的 MySQL 数据库，项目数据目标为清洗去重后不少于 1,000 万条真实航班记录实际入库（课程最低要求为 100 万条）。
- 实现并验证索引与 SQL 优化、事务与并发控制、主外键及约束、binlog 恢复、主从复制与读写分离。
- 基于 Spring Boot 构建可本地部署运行的系统。

## 技术栈

- 后端：Java 21、Spring Boot 3.5、MyBatis-Plus、Maven。
- 前端：Vue 3、TypeScript、Vite、Vue Router。
- 数据库：MySQL，具体版本及部署配置由团队统一确认。

## 项目结构

```text
backend/       Spring Boot 后端，按业务模块划分
frontend/      Vue 3 前端，各业务模块独立开发
sql/           建表、索引、核验及数据库实验脚本
scripts/       数据获取、清洗及导入脚本
docs/          共享设计文档、接口契约及技术证据
```

## 本地启动

需要 JDK 21、Node.js 20.19+ 或 22.12+（含 npm）。后端提供 Maven Wrapper，也可直接在 IntelliJ IDEA 中导入 `backend/pom.xml`。

### 后端

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

Linux 或 macOS 可运行 `./mvnw spring-boot:run`。默认监听 8080 端口，`GET http://localhost:8080/api/health` 可验证服务是否启动。

### 前端

新开一个终端并在仓库根目录执行：

```powershell
cd frontend
npm ci
npm run dev
```

打开 Vite 输出的本地地址（默认 `http://localhost:5173`）。开发服务器将 `/api` 请求代理至后端的 8080 端口。

### MySQL 配置

后端从环境变量读取数据库配置。

| 环境变量 | 默认值 |
| --- | --- |
| DB_URL | jdbc:mysql://127.0.0.1:3306/flight_delay_insurance |
| DB_USERNAME | flight_delay |
| DB_PASSWORD | 空值 |

数据库和账户需要按团队确定的建表及初始化方案创建。项目骨架的健康检查可在没有数据库的情况下运行，真实数据库业务需要正确的连接配置及表结构。

## 构建与检查

- 后端：在 `backend/` 执行 `.\mvnw.cmd clean verify`。
- 前端：在 `frontend/` 执行 `npm ci` 和 `npm run build`。

参见[模块与接口开发约定](docs/README.md)。各模块同步提交数据库脚本、业务代码及可复现的技术实验材料。
