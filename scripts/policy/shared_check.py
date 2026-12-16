"""共享库小样本复测。默认只在本地生成 DDL，--prepare 与 --run 分开执行。"""
import argparse
from dataclasses import replace
import json
import os
from pathlib import Path
import re
import subprocess as sp

from lab import ROOT, HOME, Remote, check_remote, get, rag, sql
from rag_verify import PRODUCTS, CASES, check_answer
from verify import fixture_days

PREFIX = 's103_test_'
NAMES = ('passenger', 'insurance_product', 'insurance_policy',
         'passenger_wallet', 'insurance_reserve', 'fund_transaction')
TABLES = tuple(PREFIX + name for name in NAMES)
MARKER = 'S1-03_SMALL_CHECK'


def prepare_sql():
    """只复用六张表和样本。共享环境的故障点设在测试支付适配器中。"""
    ddl = '\n'.join((ROOT / 'sql' / f).read_text('utf8') for f in
                    ('policy/demo/reserve.sql', 'schema/policy.sql', 'policy/demo/sample.sql'))
    # 共享库只建表，不运行需额外权限的存储程序。正式触发器仍保留在 policy.sql。
    ddl = re.sub(r'(?ms)^DELIMITER \$\$.*?^DELIMITER ;\s*', '', ddl)
    ddl = re.sub(r'(?m)^--.*\n', '', ddl)
    ddl = re.sub(r'\b(' + '|'.join(NAMES) + r')\b', PREFIX + r'\1', ddl)
    ddl = re.sub(r'\b(CONSTRAINT) (\w+)', r'\1 ' + PREFIX + r'\2', ddl)
    ddl = ddl.replace(" COMMENT='S1-03_ISOLATED'", '')
    ddl = re.sub(r'(ENGINE=InnoDB[^;]*);', r"\1 COMMENT='" + MARKER + "';", ddl)
    ddl = ddl.replace('demo-0', 'S1-03-check-0').replace('陈晓','S1-03 测试甲').replace('林晨','S1-03 测试乙')
    # 如果上游脚本增加了权限、清理或对外部表的写操作，停止复用。
    if (set(re.findall(r'CREATE TABLE (\w+)',ddl)) != set(TABLES)
            or ddl.count("COMMENT='" + MARKER + "'") != 6
            or re.search(r'(?i)\b(DROP|TRUNCATE|DELETE|ALTER|GRANT|REPLACE|CREATE DATABASE|TRIGGER|DELIMITER|SIGNAL)\b',ddl)
            or set(re.findall(r'(?i)REFERENCES (\w+)',ddl)) - set(TABLES) - {'flight_identity'}
            or set(re.findall(r'(?i)INSERT INTO (\w+)',ddl)) - set(TABLES)):
        raise ValueError('表定义发生变化，请重新核对复测范围')
    return ddl


def verify_target(db, ready=False):
    if not os.getenv('POLICY_SMOKE_DB') or db.schema != os.environ['POLICY_SMOKE_DB']:
        raise PermissionError('请按团队指派的库名设置 POLICY_SMOKE_DB，并核对 DB_URL')
    state = sql("""SELECT DATABASE(),
        (SELECT COUNT(*) FROM information_schema.tables
          WHERE table_schema=DATABASE() AND LEFT(table_name,10)='s103_test_'),
        (SELECT COUNT(*) FROM information_schema.triggers
          WHERE trigger_schema=DATABASE() AND LEFT(trigger_name,10)='s103_test_')""", db)
    expected = '6\t0' if ready else '0\t0'
    if state != db.schema+'\t'+expected:
        raise PermissionError('S1-03 测试区已占用或未完整初始化，请先核对，禁止覆盖')
    if ready:
        marked = sql("""SELECT TABLE_NAME FROM information_schema.tables
            WHERE table_schema=DATABASE() AND table_comment='S1-03_SMALL_CHECK'
              AND engine='InnoDB'""",db)
        if set(marked.splitlines()) != set(TABLES):
            raise PermissionError('六张 S1-03 测试表标识不一致')


def run(db, day, replay=False):
    verify_target(db, ready=True)
    out = HOME / 'evidence' / ('shared-replay.json' if replay else 'shared-check.json')
    out.parent.mkdir(parents=True,exist_ok=True)
    if out.exists():
        raise FileExistsError('已有验证记录，请指定新的 POLICY_LAB_HOME')
    with rag():
        code, result = get('/ask', {**PRODUCTS['STD'], 'question':CASES[0]['question']},port=18084)
        if code != 200 or not all(check_answer(CASES[0],result).values()):
            raise RuntimeError('请检查条款检索服务和版本，尚未投保')
        wrapper = 'mvnw.cmd' if os.name == 'nt' else 'mvnw'
        env = {k:v for k,v in os.environ.items() if not k.upper().startswith('POLICY_')}
        env.update(POLICY_SMOKE_DB=db.schema, POLICY_SMOKE_MODE="replay" if replay else "issue", POLICY_SMOKE_FILE=str(out),
                   POLICY_SMOKE_FIRST=str(day['9901']), POLICY_SMOKE_SECOND=str(day['9902']))
        sp.run([str(ROOT/'backend'/wrapper), '-Dtest=PolicySharedIT', 'test'],
               cwd=ROOT/'backend', env=env, check=True)
        print('通过用例数',len(json.loads(out.read_text('utf8'))['checks']))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--prepare', action='store_true', help='仅限首次，在授权共享库新建六张专用测试表')
    mode.add_argument('--run', action='store_true', help='仅在已核验的 S1-03 测试表执行小样本投保')
    mode.add_argument('--replay', action='store_true', help='复用已签发两单的原请求号复核幂等、对账和问答')
    flags = parser.parse_args()
    if not flags.prepare and not flags.run and not flags.replay:
        print(prepare_sql())
        return
    db = Remote.from_env()
    day = fixture_days(check_remote(db))[0]
    if flags.prepare:
        verify_target(db)
        sql(prepare_sql(), replace(db, isolated=True))
        verify_target(db, ready=True)
        print('S1-03 测试表已初始化')
    else:
        run(db, day, replay=flags.replay)


if __name__ == '__main__':
    main()
