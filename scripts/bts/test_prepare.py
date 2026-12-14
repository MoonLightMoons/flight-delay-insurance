import csv
import io
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from prepare import archive_name, check_source, clean_month


FIELDS = (
    'FlightDate', 'DOT_ID_Reporting_Airline', 'Flight_Number_Reporting_Airline',
    'OriginAirportID', 'DestAirportID', 'CRSDepTime', 'CRSArrTime', 'DepTime', 'ArrTime',
    'DepDelay', 'ArrDelay', 'Tail_Number', 'Cancelled', 'Diverted', 'CancellationCode',
    'CarrierDelay', 'WeatherDelay', 'NASDelay', 'SecurityDelay', 'LateAircraftDelay',
    'Reporting_Airline', 'Origin', 'Dest',
)
BASE = ('2024-08-25', '20436', '0072', '13303', '10397', '0600', '0750', '0550',
        '2400', '-10.00', '15.00', '', '0.00', '0.00', '', '0.00', '', '', '', '', 'AA', 'MIA', 'ATL')


class PrepareTest(unittest.TestCase):
    def make_zip(self, folder):
        path = folder / archive_name('2024-08')
        records = io.StringIO()
        writer = csv.writer(records)
        writer.writerow((*FIELDS, ''))
        writer.writerow((*BASE, ''))
        duplicate = list(BASE)
        duplicate[5] = '600'
        writer.writerow((*duplicate, ''))
        missing = list(BASE)
        missing[2] = ''
        writer.writerow((*missing, ''))
        cancelled = list(BASE)
        cancelled[2] = '0073'
        cancelled[7:11] = ['', '', '', '']
        cancelled[11] = 'N360Fr'
        cancelled[12], cancelled[14] = '1.00', 'B'
        writer.writerow((*cancelled, ''))
        malformed = list(BASE)
        malformed[2], malformed[8] = '0074', '2361'
        writer.writerow((*malformed, ''))
        with ZipFile(path, 'w') as archive:
            archive.writestr('flights.csv', records.getvalue())
        return path

    def test_clean_preserves_null_zero_and_2400_and_explains_rejects(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as temporary:
            folder = Path(temporary)
            path = self.make_zip(folder)
            stats = clean_month(path, '2024-08', folder, audit_only=False)
            self.assertEqual((stats.raw, stats.accepted, stats.duplicate, stats.rejected), (5, 2, 1, 2))
            lines = (folder / '2024-08.tsv').read_text(encoding='utf-8').splitlines()
            first = lines[0].split('\t')
            self.assertEqual(first[2], '0072')
            self.assertEqual(first[8:12], ['2400', '-10', '15', r'\N'])
            self.assertEqual(first[15:17], ['0', r'\N'])
            self.assertEqual(first[-3:], ['AA', 'MIA', 'ATL'])
            self.assertEqual(lines[1].split('\t')[7:11], [r'\N'] * 4)
            self.assertEqual(lines[1].split('\t')[11], 'N360FR')
            with (folder / '2024-08-rejects.csv').open(encoding='utf-8', newline='') as source:
                reasons = [row['reason'] for row in csv.DictReader(source)]
            self.assertEqual(reasons, ['duplicate_key', 'Flight_Number_Reporting_Airline', 'ArrTime'])

    def test_source_checksum_and_audit_mode(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as temporary:
            folder = Path(temporary)
            path = self.make_zip(folder)
            source = check_source(path, '2024-08')
            self.assertEqual(source['zip_bytes'], path.stat().st_size)
            self.assertEqual(len(source['sha256']), 64)
            stats = clean_month(path, '2024-08', folder, audit_only=True)
            self.assertEqual(stats.accepted, 2)
            self.assertFalse((folder / '2024-08.tsv').exists())
