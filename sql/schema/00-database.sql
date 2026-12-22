-- 用途：创建项目数据库（MySQL 8.4）。
-- 适用版本：MySQL 8.4.13（团队远端环境），字符集 utf8mb4、排序规则 utf8mb4_0900_ai_ci。
-- 前置依赖：无；执行账号需要 CREATE DATABASE 权限，随后建表账号需要 CREATE、INDEX、REFERENCES、TRIGGER、CREATE VIEW 等权限。
-- 执行顺序：首次部署先执行本脚本，再按 docs/database/environment.md 的顺序执行各模块建表脚本。
-- 说明：库名与 .env.example 的默认 DB_URL 一致；如需改名请同步修改本脚本与连接配置。
-- 安全：不创建账号、不保存口令；团队账号按最小权限由管理员另行授权。

CREATE DATABASE IF NOT EXISTS `flight_delay_insurance`
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

USE `flight_delay_insurance`;
