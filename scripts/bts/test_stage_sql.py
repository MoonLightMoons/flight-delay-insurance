import io
import tempfile
import unittest
from pathlib import Path

from stage_sql import write_stage_file, write_statements


ROW = ('2024-01-02', '20436', '0072', '13303', '10397', '600', '750', '550', '2400',
       '-10', '15', r'\N', '0', '0', r'\N', '0', r'\N', r'\N', r'\N', r'\N',
       'AA', 'MIA', 'ATL')


class StageSqlTest(unittest.TestCase):
    def test_keeps_flight_number_and_sql_null_with_bounded_batches(self):
        source = io.StringIO(('\t'.join(ROW) + '\n') * 3)
        output = io.StringIO()
        self.assertEqual(write_statements(source, output, batch_size=2), 3)
        statements = output.getvalue()
        self.assertEqual(statements.count('INSERT INTO flight_bts_stage'), 2)
        self.assertIn("'2024-01-02',20436,X'30303732'", statements)
        self.assertIn('2400,-10,15,NULL,0,0,NULL,0,NULL', statements)

    def test_bad_input_leaves_no_sql_file(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as scratch:
            folder = Path(scratch)
            path = folder / 'input.tsv'
            target = folder / 'out.sql'
            values = list(ROW)
            values[9] = '0); DROP TABLE flight_identity; --'
            path.write_text('\t'.join(ROW) + '\n' + '\t'.join(values) + '\n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, '第 2 行'):
                write_stage_file(path, target, batch_size=1)
            self.assertFalse(target.exists())
