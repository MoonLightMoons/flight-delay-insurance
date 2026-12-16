"""只检查小规模复测脚本的目标范围，不连接数据库。"""
import os
import re
from unittest import TestCase
from unittest.mock import patch

from lab import Remote
from shared_check import prepare_sql, verify_target, TABLES


class SharedCheckTests(TestCase):
    def setUp(self):
        self.target = Remote('jdbc:mysql://host/db?sslMode=VERIFY_IDENTITY', 'unit', 'unit', 'host', 3306, 'db')

    def test_explicit_schema_and_empty_namespace_required(self):
        with patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(PermissionError):
                verify_target(self.target)
        with patch.dict(os.environ, {'POLICY_SMOKE_DB':'db'}):
            with patch('shared_check.sql', return_value='db\t0\t0'):
                verify_target(self.target)
            for result in ['db\t1\t0', 'db\t0\t1', 'wrong\t0\t0']:
                with patch('shared_check.sql',return_value=result), self.assertRaises(PermissionError):
                    verify_target(self.target)

    def test_six_marked_tables_have_no_financial_or_passenger_dependency_outside_test(self):
        ddl = prepare_sql()
        self.assertEqual(set(re.findall(r'CREATE TABLE (\w+)',ddl)), set(TABLES))
        self.assertEqual(ddl.count("COMMENT='S1-03_SMALL_CHECK'"), 6)
        self.assertNotRegex(ddl, r'(?i)\b(DROP|TRUNCATE|DELETE|ALTER|GRANT|REPLACE|CREATE DATABASE)\b')
        self.assertTrue(set(re.findall(r'REFERENCES (\w+)',ddl)) <= set(TABLES)|{'flight_identity'})
        self.assertIn('REFERENCES flight_identity(flight_id)',ddl)
        self.assertTrue(all(t in TABLES for t in re.findall(r'INSERT INTO (\w+)',ddl)))
        self.assertNotIn('CREATE TRIGGER',ddl)
        self.assertNotIn('DELIMITER',ddl)
        self.assertNotIn('SIGNAL SQLSTATE',ddl)
        self.assertIn('s103_test_fk_policy_flight',ddl)
        self.assertIn('S1-03-check-01',ddl)
        self.assertIn('S1-03-check-02',ddl)
