"""按月获取、核验和清洗 BTS Reporting Carrier On-Time Performance 数据。"""

import argparse
import csv
import hashlib
import io
import re
import subprocess
import tempfile
from concurrent.futures import ProcessPoolExecutor
from contextlib import contextmanager, nullcontext
from dataclasses import astuple, dataclass
from datetime import date
from functools import lru_cache
from pathlib import Path
from zipfile import ZipFile, is_zipfile

ROOT = Path(__file__).resolve().parents[2]
BASE_URL = 'https://transtats.bts.gov/PREZIP/'
DEFAULT_MONTHS = [f'{year}-{month:02d}' for year in (2024, 2025) for month in range(1, 13)]
FIELDS = (
    'FlightDate', 'DOT_ID_Reporting_Airline', 'Flight_Number_Reporting_Airline',
    'OriginAirportID', 'DestAirportID', 'CRSDepTime', 'CRSArrTime', 'DepTime', 'ArrTime',
    'DepDelay', 'ArrDelay', 'Tail_Number', 'Cancelled', 'Diverted', 'CancellationCode',
    'CarrierDelay', 'WeatherDelay', 'NASDelay', 'SecurityDelay', 'LateAircraftDelay',
    'Reporting_Airline', 'Origin', 'Dest',
)


def archive_name(month):
    year, number = month.split('-')
    return f'On_Time_Reporting_Carrier_On_Time_Performance_1987_present_{year}_{int(number)}.zip'


@contextmanager
def read_archive(path):
    with ZipFile(path) as archive:
        members = [entry for entry in archive.namelist() if entry.lower().endswith('.csv')]
        if len(members) != 1:
            raise ValueError(f'{path.name} 应包含一个 CSV')
        with archive.open(members[0]) as binary:
            yield csv.reader(io.TextIOWrapper(binary, encoding='utf-8-sig', newline=''))


@lru_cache(maxsize=2048)
def flight_date(value):
    if date.fromisoformat(value).isoformat() != value:
        raise ValueError(value)
    return value


@lru_cache(maxsize=8192)
def integer(value):
    number = value.partition('.')[0]
    if not re.fullmatch(r'-?[0-9]+(?:\.0+)?', value):
        raise ValueError(value)
    return int(number)


@lru_cache(maxsize=4096)
def local_time(value):
    if not re.fullmatch(r'[0-9]{1,4}', value):
        raise ValueError(value)
    number = int(value)
    if number != 2400 and (number // 100 >= 24 or number % 100 >= 60):
        raise ValueError(value)
    return number


def range_int(value, lower, upper):
    number = integer(value)
    if not lower <= number <= upper:
        raise ValueError(value)
    return number


def airport_or_airline(value):
    return range_int(value, 1, 4294967295)


def flight_number(value):
    if not re.fullmatch(r'[0-9]{1,8}', value):
        raise ValueError(value)
    return value


def optional_time(value):
    return local_time(value) if value else None


def optional_delay(value):
    return range_int(value, -32768, 32767) if value else None


def cause_minutes(value):
    return range_int(value, 0, 65535) if value else None


def tail_number(value):
    if value and not re.fullmatch(r'[A-Za-z0-9-]{1,16}', value):
        raise ValueError(value)
    return value.upper() if value else None


def flag(value):
    return range_int(value, 0, 1)


def cancellation_code(value):
    if value and value not in ('A', 'B', 'C', 'D'):
        raise ValueError(value)
    return value or None


def reporting_code(value):
    if not re.fullmatch(r'[A-Z0-9()]{1,12}', value):
        raise ValueError(value)
    return value


def airport_code(value):
    if not re.fullmatch(r'[A-Z0-9]{1,8}', value):
        raise ValueError(value)
    return value


CONVERTERS = (
    flight_date, airport_or_airline, flight_number, airport_or_airline, airport_or_airline,
    local_time, local_time, optional_time, optional_time, optional_delay, optional_delay,
    tail_number, flag, flag, cancellation_code,
    cause_minutes, cause_minutes, cause_minutes, cause_minutes, cause_minutes,
    reporting_code, airport_code, airport_code,
)


def normalize(raw_values):
    values = []
    for field, convert, value in zip(FIELDS, CONVERTERS, raw_values):
        try:
            values.append(convert(value))
        except ValueError as error:
            raise ValueError(field) from error
    return tuple(values)


@dataclass
class Counts:
    raw: int = 0
    accepted: int = 0
    duplicate: int = 0
    rejected: int = 0


def clean_month(path, month, output, audit_only):
    counts = Counts()
    seen = set()
    data_path = output / f'{month}.tsv'
    rejected_path = output / f'{month}-rejects.csv'
    data_file = nullcontext(None) if audit_only else data_path.open('w', encoding='utf-8', newline='')
    with read_archive(path) as reader, data_file as destination, rejected_path.open(
        'w', encoding='utf-8', newline=''
    ) as rejects:
        header = next(reader)
        indices = tuple(header.index(field) for field in FIELDS)
        unnamed = tuple(index for index, name in enumerate(header) if not name)
        if len(set(name for name in header if name)) != sum(bool(name) for name in header):
            raise ValueError(f'{path.name} 含重复 CSV 表头')
        reject_writer = csv.writer(rejects)
        reject_writer.writerow(('source', 'csv_line', 'reason', *FIELDS[:6]))
        for row in reader:
            if not row:
                continue
            counts.raw += 1
            if len(row) != len(header) or any(row[index] for index in unnamed):
                counts.rejected += 1
                reject_writer.writerow((path.name, reader.line_num, 'csv_layout'))
                continue
            raw_values = tuple(row[index] for index in indices)
            try:
                values = normalize(raw_values)
                if values[0][:7] != month:
                    raise ValueError('flight_date_outside_month')
            except ValueError as error:
                counts.rejected += 1
                reject_writer.writerow((path.name, reader.line_num, str(error), *raw_values[:6]))
                continue
            key = values[:6]
            if key in seen:
                counts.duplicate += 1
                reject_writer.writerow((path.name, reader.line_num, 'duplicate_key', *raw_values[:6]))
                continue
            seen.add(key)
            counts.accepted += 1
            if destination is not None:
                destination.write('\t'.join(r'\N' if value is None else str(value) for value in values) + '\n')
    return counts


def check_source(path, month):
    with path.open('rb') as binary:
        checksum = hashlib.file_digest(binary, 'sha256').hexdigest()
    with read_archive(path) as reader:
        date_index = next(reader).index('FlightDate')
        records = 0
        for row in reader:
            if row:
                if row[date_index][:7] != month:
                    raise ValueError(f'{path.name} 第 {reader.line_num} 行的年月不符')
                records += 1
    return {'month': month, 'raw_records': records, 'zip_bytes': path.stat().st_size,
            'sha256': checksum, 'source_url': BASE_URL + path.name}


def download_month(raw, month):
    path = raw / archive_name(month)
    if path.exists():
        return check_source(path, month)
    with tempfile.TemporaryDirectory(prefix=f'.{month}-', dir=raw) as scratch:
        partial = Path(scratch) / path.name
        for _ in range(4):
            if is_zipfile(partial):
                break
            result = subprocess.run([
                'curl', '--fail', '--silent', '--show-error', '--location', '--continue-at', '-',
                '--connect-timeout', '15', '--max-time', '210', '--output', str(partial),
                BASE_URL + path.name,
            ])
            if result.returncode == 0:
                break
        checked = check_source(partial, month)
        partial.replace(path)
        return checked


def write_report(path, header, rows):
    with path.open('w', encoding='utf-8-sig', newline='') as stream:
        writer = csv.writer(stream)
        writer.writerow(header)
        writer.writerows(rows)


def parse_month(value):
    if not re.fullmatch(r'[0-9]{4}-(0[1-9]|1[0-2])', value) or value.startswith('0000'):
        raise argparse.ArgumentTypeError('月份须为 YYYY-MM')
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('download', 'clean'))
    parser.add_argument('--month', action='append', type=parse_month)
    parser.add_argument('--raw', type=Path, default=ROOT / 'data' / 'raw')
    parser.add_argument('--output', type=Path)
    parser.add_argument('--audit-only', action='store_true')
    parser.add_argument('--workers', type=int, choices=range(1, 9), default=4)
    args = parser.parse_args()
    if args.action == 'download' and args.audit_only:
        parser.error('--audit-only 仅适用于 clean')
    months = sorted(set(args.month or DEFAULT_MONTHS))
    output = args.output or (ROOT / 'data' / 'processed' / f'bts-{args.action}')
    if output.exists():
        parser.error(f'输出路径已存在，请指定新的目录：{output}')
    output.parent.mkdir(parents=True, exist_ok=True)
    args.raw.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.bts-', dir=output.parent) as scratch:
        staging = Path(scratch) / 'result'
        staging.mkdir()
        with ProcessPoolExecutor(max_workers=args.workers) as pool:
            if args.action == 'download':
                jobs = [pool.submit(download_month, args.raw, month) for month in months]
                rows = [job.result() for job in jobs]
                write_report(staging / 'sources.csv', tuple(rows[0]), (r.values() for r in rows))
            else:
                jobs = [pool.submit(clean_month, args.raw / archive_name(month), month,
                                    staging, args.audit_only) for month in months]
                rows = []
                for month, job in zip(months, jobs):
                    counts = job.result()
                    rows.append((month, *astuple(counts)))
                    print(month, *astuple(counts), flush=True)
                write_report(staging / 'counts.csv', ('month', 'raw', 'accepted', 'duplicate', 'rejected'), rows)
        staging.rename(output)


if __name__ == '__main__':
    main()
