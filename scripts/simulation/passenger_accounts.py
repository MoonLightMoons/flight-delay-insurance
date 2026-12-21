"""为 BTS-SIM-500K-V1 生成本地凭据及导入摘要。仅在仓库根目录执行。"""
import csv
import hashlib
import os
import secrets
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

DIRECTORY = Path('local-docs')
ACCOUNTS = DIRECTORY / '旅客账号.csv'
CHECKPOINT = DIRECTORY / '旅客账号生成进度.tsv'
COUNT = 50_000
OFFSET = 10_000_000


def generate(index):
    password = 'P' + secrets.token_urlsafe(18)
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac('sha256', password.encode(), salt, 600_000)
    return (str(OFFSET + index), f'passenger{index:05d}', password, salt.hex() + '$' + digest.hex())


def main():
    for path in (ACCOUNTS, CHECKPOINT):
        subprocess.run(['git', 'check-ignore', '-q', '--', str(path)], check=True)
    if ACCOUNTS.exists():
        raise SystemExit('本地账密清单已存在，保留原文件。')
    DIRECTORY.mkdir(exist_ok=True)
    done = 0
    if CHECKPOINT.exists():
        with CHECKPOINT.open(encoding='ascii') as stream:
            for done, line in enumerate(stream, 1):
                row = line.rstrip().split('\t')
                if (len(row) != 4 or row[0] != str(OFFSET + done) or row[1] != f'passenger{done:05d}'
                        or len(row[2]) != 25 or len(row[3]) != 97 or not line.endswith('\n')):
                    raise SystemExit(f'生成进度文件第 {done} 行不完整，请核对。')
    workers = max(1, min(24, (os.cpu_count() or 2) - 2))
    with ThreadPoolExecutor(workers) as pool, CHECKPOINT.open('a', encoding='ascii') as out:
        for start in range(done + 1, COUNT + 1, 500):
            end = min(start + 500, COUNT + 1)
            rows = list(pool.map(generate, range(start, end)))
            out.writelines('\t'.join(row) + '\n' for row in rows)
            out.flush()
            os.fsync(out.fileno())
            print(f'Generated {end-1}/{COUNT}', flush=True)
    with CHECKPOINT.open(encoding='ascii') as stream:
        records = [line.rstrip().split('\t') for line in stream]
    if len(records) != COUNT or len({r[2] for r in records}) != COUNT:
        raise SystemExit('账号总数或密码唯一性校验失败')
    pending = ACCOUNTS.with_suffix('.csv.part')
    with pending.open('w', encoding='utf-8-sig', newline='') as out:
        writer = csv.writer(out)
        writer.writerow(['旅客ID', '用户名', '密码'])
        writer.writerows(row[:3] for row in records)
    pending.replace(ACCOUNTS)


if __name__ == '__main__':
    main()
