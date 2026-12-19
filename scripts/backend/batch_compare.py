"""将按固定顺序导出的 10,000 行 BTS 投影转为单连接临时表对照 SQL。"""
from pathlib import Path
from datetime import date
import sys

COLUMNS = """flight_id BIGINT PRIMARY KEY,flight_date DATE NOT NULL,carrier_id BIGINT NOT NULL,
origin_airport_id BIGINT NOT NULL,destination_airport_id BIGINT NOT NULL,status VARCHAR(16) NOT NULL,
arrival_delay_minutes INT,KEY idx_route(origin_airport_id,destination_airport_id,flight_date)"""


def encode(line):
    fid, day, carrier, src, dst, state, minutes = line.split()
    if state not in ("SCHEDULED","DEPARTED","ARRIVED","DIVERTED","CANCELLED"):
        raise ValueError("航班状态无效")
    value = "NULL" if minutes == "NULL" else str(int(minutes))
    return f"({int(fid)},'{date.fromisoformat(day)}',{int(carrier)},{int(src)},{int(dst)},'{state}',{value})"


def generate(path):
    rows = [encode(line) for line in Path(path).read_text(encoding="utf-8-sig").splitlines() if line.strip()]
    if len(rows) != 10000:
        raise ValueError("请用 10000 行无表头样本")
    order = (100, 1000, 5000)
    for i in range(3):
        for size in order[i:] + order[:i]:
            table = f"bench_{i}_{size}"
            yield f"CREATE TEMPORARY TABLE {table} ({COLUMNS}) ENGINE=InnoDB;"
            yield "START TRANSACTION;"
            yield "SET @begin_at=NOW(6);"
            for start in range(0,len(rows),size):
                yield f"INSERT INTO {table} VALUES " + ",".join(rows[start:start+size]) + ";"
            yield "COMMIT;"
            yield "SET @elapsed=TIMESTAMPDIFF(MICROSECOND,@begin_at,NOW(6));"
            yield (f"SELECT {i+1} AS round_no,{size} AS batch_rows,@elapsed/1000 AS elapsed_ms,"
                   f"COUNT(*) AS row_count,SUM(flight_id) AS id_sum FROM {table};")
            yield f"DROP TEMPORARY TABLE {table};"


if __name__ == "__main__":
    for line in generate(sys.argv[1]):
        print(line)
