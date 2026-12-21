# 数据库脚本

第二阶段在五组现有结构后执行 [backend.sql](schema/backend.sql) 与 [analytics.sql](schema/analytics.sql)。[模拟种子](seed/backend-isolated.sql)仅限空隔离库。部署前阅读[后端说明](../docs/design/backend.md)。


本目录统一存放项目的 MySQL 脚本，所有表结构与约束均以各模块共同确认的 ER 设计为准。

已有库按[四项优化部署说明](../docs/sql-evidence/four-query-optimizations.md)检查索引、产品日汇总及触发器。新库无需重复执行 [list-indexes.sql](schema/list-indexes.sql)。

## 建议目录结构

```text
sql/
├── schema/        # 建库、建表及主外键、唯一、CHECK 等约束脚本（按模块拆分）
├── seed/          # 开发与功能联调用的小规模测试数据初始化脚本
├── optimization/  # 二级索引、大表分区及 SQL 优化实验脚本
└── ops/           # 数据规模核验、对账、主从复制及 binlog 恢复演练 SQL
```

> 初始业务表结构待第一阶段各模块负责人共同评审定稿后陆续合入 `sql/schema/`。

## 编写与执行规范

- **执行环境**：通过 MySQL 客户端或团队认可的管理方式连接团队指定的远端 MySQL；执行前确认目标库与权限，样本和约束验证使用隔离测试库。
- **头部元信息**：每个脚本开头以注释写明用途、适用 MySQL 版本、前置依赖与推荐执行顺序。
- **数据安全**：初始化与演练脚本须避免在生产/主库误删现有数据；binlog 恢复等破坏性演练仅限可控测试数据范围。
- **可复现性**：所有表结构变更须同步更新对应的设计文档及 `docs/sql-evidence/` 中的实验记录。
- **凭据安全**：严禁在脚本中硬编码真实数据库密码。
