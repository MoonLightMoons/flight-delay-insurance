"""仅检查连接目标和脚本的只读、隔离边界，不接触数据库。"""
import os
import subprocess
from unittest import TestCase, main
from unittest.mock import patch

import lab


class RemoteTests(TestCase):
    def setUp(self):
        self.config = dict(DB_URL='jdbc:mysql://db.example.org:43306/flights?sslMode=VERIFY_IDENTITY',
                           DB_USERNAME='member', DB_PASSWORD='unit-only', MYSQL_SSL_CA=__file__)
        env = patch.dict(os.environ, self.config, clear=True)
        env.start()
        self.addCleanup(env.stop)

    def test_mysql_client_reads_config_and_forces_read_only_session(self):
        result = subprocess.CompletedProcess([], 0, b'1\n', b'')
        with patch.object(lab.sp,'run', return_value=result) as run:
            self.assertEqual('1',lab.sql('SELECT 1'))
        argv = run.call_args.args[0]
        options = run.call_args.kwargs
        for flag in ('--host=db.example.org','--port=43306','--user=member',
                     '--database=flights','--ssl-mode=VERIFY_IDENTITY'):
            self.assertIn(flag,argv)
        self.assertNotIn(self.config['DB_PASSWORD'],' '.join(argv))
        self.assertIn(b'SET SESSION TRANSACTION READ ONLY',options['input'])

    def test_no_database_defaults_or_weak_tls(self):
        for field in self.config.keys() - {'MYSQL_SSL_CA'}:
            with self.subTest(field=field),patch.dict(os.environ,{field:''}):
                with self.assertRaises(ValueError):
                    lab.Remote.from_env()
        for endpoint in ['localhost:3306/db','127.0.0.1/db','db.example.org/','db.example.org/qa/other']:
            with self.subTest(endpoint=endpoint),patch.dict(os.environ,DB_URL='jdbc:mysql://'+endpoint+'?sslMode=VERIFY_IDENTITY'):
                with self.assertRaises(ValueError):
                    lab.Remote.from_env()
        for flags in ['sslMode=DISABLED','sslMode=PREFERRED','sslMode=VERIFY_IDENTITY&sslMode=DISABLED',
                      'sslMode=VERIFY_IDENTITY&user=somebody','sslMode=VERIFY_IDENTITY&useSSL=false']:
            with self.subTest(flags=flags),patch.dict(os.environ,DB_URL=self.config['DB_URL'].split('?')[0]+'?'+flags):
                with self.assertRaises(ValueError):
                    lab.Remote.from_env()

    def test_mismatched_or_unmarked_schema_cannot_enable_writes(self):
        target = lab.Remote.from_env()
        for name in ['', 'other']:
            with patch.dict(os.environ,POLICY_TEST_DB=name),patch.object(lab,'sql') as query:
                with self.assertRaises(PermissionError):
                    lab.authorize_test(target)
                query.assert_not_called()
        with patch.dict(os.environ,POLICY_TEST_DB='flights'):
            for marker in ['', 'other\tS1-03_ISOLATED', 'flights\t']:
                with patch.object(lab,'sql',return_value=marker),self.assertRaises(PermissionError):
                    lab.authorize_test(target)
            with patch.object(lab,'sql',return_value='flights\tS1-03_ISOLATED'):
                self.assertTrue(lab.authorize_test(target).isolated)
            self.assertFalse(target.isolated)

    def test_fixtures_are_resolved_by_date_route_and_status(self):
        from verify import fixture_ids
        rows=[]
        for day, ids in [('2027-02-15',[807,803,851]),('2027-02-16',[1123,1211,1412])]:
            for num, fid in zip(('9901','9902','9903'), ids):
                route=['MIA','ATL'] if num=='9902' else ['ATL','MIA']
                status='CANCELLED' if num=='9903' else 'SCHEDULED'
                hh={'9901':'09', '9902':'14', '9903':'18'}[num]
                rows.append([day,num,str(fid),*route,'America/New_York',day+' '+hh+':00:00.000',status])
        self.assertEqual((807,803,1123,1211,851),fixture_ids(list(reversed(rows))))
        for bad in [rows[:3], rows+[rows[0]], [r for r in rows if r[7]!='CANCELLED']]:
            with self.assertRaises(ValueError):
                fixture_ids(bad)

    def test_default_verification_requires_one_complete_seed_day(self):
        import verify
        from contextlib import redirect_stdout
        from io import StringIO
        rows = [
            ['2027-01-10','9901','101','ATL','MIA','America/New_York','2027-01-10 09:00:00.000','SCHEDULED'],
            ['2027-01-10','9902','102','MIA','ATL','America/New_York','2027-01-10 14:00:00.000','SCHEDULED'],
            ['2027-01-10','9903','103','ATL','MIA','America/New_York','2027-01-10 18:00:00.000','CANCELLED'],
        ]
        with (patch('sys.argv',['verify.py']), patch.object(verify,'authorize_test') as auth,
              patch.object(verify,'check_remote') as fetch, redirect_stdout(StringIO())):
            fetch.return_value=rows
            verify.main()
            self.assertFalse(fetch.call_args.args[0].isolated)
            for incomplete in [rows[:2], [*rows[:2],rows[2][:-1]+['SCHEDULED']],
                               [rows[0][:6]+['2027-01-10 14:00:00.000','SCHEDULED'],*rows[1:]]]:
                fetch.return_value=incomplete
                with self.assertRaises(ValueError):
                    verify.main()
            auth.assert_not_called()

    def test_preview_start_preserves_connection_and_disables_payment_profile(self):
        target=lab.Remote.from_env()
        with (patch.object(lab,'process') as launch, patch.object(lab.Path,'is_file',return_value=True),
              patch.object(lab.Path,'glob',return_value=iter([lab.ROOT/'app.jar']))):
            lab.app(target)
            args,env=launch.call_args.args[:2]
            self.assertIn('--spring.profiles.active=policy-preview',args)
            self.assertIn('--spring.datasource.hikari.read-only=true',args)
            self.assertEqual(env['DB_URL'],self.config['DB_URL'])
            self.assertEqual(env['DB_USERNAME'],'member')
            self.assertEqual(env['DB_PASSWORD'],self.config['DB_PASSWORD'])
            self.assertNotIn('unit-only',' '.join(args))


if __name__ == '__main__':
    main()
