"""将已清洗的 BTS 月度 TSV 转为暂存表 INSERT，适用于关闭 local_infile 的数据库。"""

import argparse
import tempfile
from itertools import islice
from pathlib import Path

from prepare import FIELDS, normalize


def sql_literal(value):
    if value is None:
        return 'NULL'
    if isinstance(value, int):
        return str(value)
    return f"X'{value.encode('ascii').hex()}'"


def write_statements(source, destination, batch_size):
    def flush(rows):
        destination.write('INSERT INTO flight_bts_stage VALUES\n' + ',\n'.join(rows) + ';\n')

    batch = []
    count = 0
    for line_number, line in enumerate(source, 1):
        fields = line.rstrip('\r\n').split('\t')
        if len(fields) != len(FIELDS):
            raise ValueError(f'清洗 TSV 第 {line_number} 行列数不符')
        try:
            values = normalize('' if field == r'\N' else field for field in fields)
        except ValueError as error:
            raise ValueError(f'清洗 TSV 第 {line_number} 行字段异常：{error}') from error
        row = [f"'{values[0]}'", *(sql_literal(value) for value in values[1:])]
        batch.append('(' + ','.join(row) + ')')
        count += 1
        if len(batch) == batch_size:
            flush(batch)
            batch.clear()
    if batch:
        flush(batch)
    return count


def write_stage_file(source, output, batch_size=500, limit=None):
    if output.exists():
        raise ValueError(f'输出已存在：{output}')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.stage-sql-', dir=output.parent) as temporary:
        staging = Path(temporary) / 'output.sql'
        with source.open(encoding='utf-8', newline='') as data, staging.open(
            'w', encoding='utf-8', newline='\n'
        ) as sql:
            rows = data if limit is None else islice(data, limit)
            count = write_statements(rows, sql, batch_size)
        if not count:
            raise ValueError('清洗 TSV 中没有可暂存的航班')
        staging.rename(output)
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--limit', type=int, help='仅生成前 N 条，用于小样本验证')
    parser.add_argument('--batch-size', type=int, default=500, help='每条 INSERT 的最大行数，默认 500')
    args = parser.parse_args()
    if args.limit is not None and args.limit < 1:
        parser.error('--limit 必须大于 0')
    if args.batch_size < 1:
        parser.error('--batch-size 必须大于 0')
    count = write_stage_file(args.source, args.output, batch_size=args.batch_size, limit=args.limit)
    print(f'暂存 SQL 记录数：{count}')


if __name__ == '__main__':
    main()
