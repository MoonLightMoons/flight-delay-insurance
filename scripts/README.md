# 数据处理脚本

本目录存放美国交通统计局（BTS）公开航班数据的采集、清洗、校验及 MySQL 批量导入脚本，以及必要的模拟业务数据生成脚本。

## 脚本分类建议

- **数据采集**：按月份下载 BTS 原始压缩包，支持断点续传或失败重试，并输出下载来源、文件大小与校验摘要清单。
- **清洗与校验**：解析原始 CSV，执行字段映射、空值/异常时间处理、去重及逐月行数统计，输出清洗通过率报告。
- **批量导入**：将清洗后的数据高效导入团队指定的远端 MySQL，并执行 `COUNT(*)` 及逐月分布核验。
- **测试数据生成**：[BTS 航延险经营仿真](simulation/README.md) 支持抽样生成 50 万份保单、理赔与资金流水，并按钱包和准备金对账。

## 数据目录与复现约定

- 原始下载文件统一存放在仓库根目录的 `data/raw/`，清洗后的中间结果存放在 `data/processed/`。
- 上述两个目录已加入 `.gitignore`，**严禁**将大型数据集提交至 Git 仓库。
- 所有脚本应避免硬编码本机绝对路径或真实数据库密码；通过运行配置指定远端数据库地址、库名及账户，确保团队成员可依据脚本与 `docs/data/` 文档完整复现千万级数据入库流程。

## BTS 航班月度数据导入与核验

从仓库根目录执行。需要 Python 3.11+；下载时需要 `curl`，已在 `data/raw/` 的月包会直接复核。默认处理 2024 年与 2025 年，可重复传入 `--month YYYY-MM` 选择月份。每次运行使用新的输出目录。

```powershell
python scripts/bts/prepare.py download
python scripts/bts/prepare.py clean --audit-only --output data/processed/bts-audit
python scripts/bts/prepare.py clean --month 2024-01 --output data/processed/bts-aligned-sample
python -m unittest discover -s scripts/bts -v
```

下载步骤保留官方 ZIP，输出逐月来源、字节数、SHA-256 和原始行数。清洗输出 `counts.csv` 与逐月异常清单；默认额外生成无表头、UTF-8 编码、LF 换行的月度 TSV。`--audit-only` 只输出统计和异常清单。全量输出 TSV 时可省略 `--month` 并指定新的 `--output` 目录。[数据与字段说明](../docs/data/bts-source.md)

### 在开发库导入单月

用已分配的开发账号连接团队指定的隔离测试库，使用 `VERIFY_IDENTITY` 和可信 CA。从仓库根目录打开 MySQL 客户端。由数据库负责人统筹开启测试库的 `local_infile`，客户端用 `--local-infile=0 --load-data-local-dir=./data/processed/bts-aligned-sample` 限制读取目录。空库首次执行 `source sql/schema/flight.sql`。每月使用一个会话，先执行 `source sql/import/flight-bts-stage.sql`，再加载该月 TSV。

```sql
LOAD DATA LOCAL INFILE 'data/processed/bts-aligned-sample/2024-01.tsv'
    INTO TABLE flight_bts_stage CHARACTER SET ascii
    FIELDS TERMINATED BY '\t' LINES TERMINATED BY '\n';
SELECT ROW_COUNT() AS staged, @@warning_count AS warnings;
```

暂存行数等于 `counts.csv` 的 `accepted` 且零警告时，再执行 `source sql/import/flight-bts-merge.sql`。脚本会开启事务并输出核对结果。执行无错误、`identified` 和 `facts` 等于暂存行数、`inconsistent_facts` 和 `source_drift_unedited` 均为 0 时，可执行 `COMMIT`。有错误或数字不符时执行 `ROLLBACK`，关闭会话并保留诊断。

重跑会复用已有标识，保留已有事实和归因。报告分别统计实际时刻、延误分钟、状态及取消原因、五类延误归因的差异，同一航班可能计入多类。`source_drift_unedited` 统计版本为 0 且至少有一项差异的航班。`source_drift_operated` 统计已有运控版本且存在差异的航班，供复核运控日志。每月导入和复核结束后关闭会话，同一月份由一个操作者导入。

全部月份按 `flight_date` 和 `data_source='BTS'` 逐月对账。最终查询为 `SELECT COUNT(*) FROM flight_schedule WHERE data_source='BTS';`。 [MySQL LOCAL 数据加载](https://dev.mysql.com/doc/refman/8.0/en/load-data-local-security.html) · [样本实测](../docs/sql-evidence/flight-import-and-query.md)

### `local_infile` 关闭时的样本验证

对同一份清洗 TSV 生成小样本暂存语句。普通 `INSERT` 只写入当前会话的 `flight_bts_stage` 临时表。

```powershell
python scripts/bts/stage_sql.py data/processed/bts-aligned-sample/2024-01.tsv data/processed/bts-aligned-sample/2024-01-stage.sql --limit 1000
```

在团队指定的隔离测试库用 SSL 连接。空测试库中的执行顺序为 `source sql/schema/flight.sql`、`source sql/import/flight-bts-stage.sql`、`source data/processed/bts-aligned-sample/2024-01-stage.sql`。确认执行无错误且 `SELECT COUNT(*) FROM flight_bts_stage;` 等于生成器输出的记录数，再执行同一合并脚本并核对后提交。

### `local_infile` 关闭时的整月导入

经数据库负责人确认容量和窗口后，在已经建好航班表的团队库通过 `VERIFY_IDENTITY` 连接。以 2024 年 2 月为例，每条暂存 `INSERT` 最多 1,000 行。月度 SQL 存放在 Git 忽略的处理目录。

```powershell
python scripts/bts/stage_sql.py data/processed/bts-release-2024-2025/2024-02.tsv data/processed/bts-remote-batches/2024-02.sql --batch-size 1000
```

每月独立使用一个会话，开头记录 `SELECT CONNECTION_ID();`。先建暂存表并执行月度 SQL，核对暂存行数等于 `counts.csv` 的 `accepted`，且所有日期落在该月。再执行合并 SQL。标识及事实均与暂存行数相等、各项差异均为 0、事务内月度实际行数等于清洗结果后提交。提交后重新查询该月实际行数。遇到差异或断连时暂停后续月份，保留 SQL、连接 ID、耗时和当月核验结果。重连后先核对正式表的月度实际行数。按月串行执行直至完成，最后运行[全量验证 SQL](../sql/ops/flight-bts-verify.sql)。

### 保险投保联调航班

在获准的联调库用 SSL 连接。首次建表执行 `source sql/schema/flight.sql`，然后执行 `source sql/seed/flight-policy-fixtures.sql`。脚本返回各样例在目标库里的 `flight_id`，投保端使用返回值关联 `flight_identity.flight_id`。

| 航班号 | 航线 | 初始状态 | 联调场景 |
| --- | --- | --- | --- |
| `9901` | ATL → MIA | `SCHEDULED` | 正常投保 |
| `9902` | MIA → ATL | `SCHEDULED` | 另一可投保航班 |
| `9903` | ATL → MIA | `CANCELLED` | 拒绝为已取消航班投保 |

三个样例均标记 `SIMULATED`，默认使用 14 天后的日期。跨天重跑同一批时，先在会话中将 `@s102_fixture_date` 设为首次输出的日期。相同日期重跑会复用 ID，并保留已经发生的状态变更。联调样例无需先导入 BTS 历史数据。

如果已经导入 BTS 历史数据，种子会补齐 ATL 和 MIA 缺失的名称及 IANA 时区，保留已有非空值。
