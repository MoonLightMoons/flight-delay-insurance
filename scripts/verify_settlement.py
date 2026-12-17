"""在单个远端连接内验证模拟清算。仅创建会话临时表，跳过外键。"""
import os
import re
import ssl

import pymysql
from policy.lab import Remote, ROOT


def prepare(cursor):
    expected = {"insurance_reserve", "insurance_claim", "claim_appeal", "passenger_wallet", "fund_transaction"}
    for file in ("reserve", "claim", "finance"):
        source = (ROOT / "sql/schema" / f"{file}.sql").read_text("utf8")
        source = re.sub(r"(?m)^--.*$", "", source)
        for statement in source.split(";"):
            if not statement.strip():
                continue
            match = re.match(r"CREATE TABLE (\w+) ", statement.strip())
            if not match or match[1] not in expected:
                raise ValueError("只接受建表语句")
            cursor.execute("SET @ddl=%s", (statement,))
            cursor.execute("PREPARE checkddl FROM @ddl")
            cursor.execute("DEALLOCATE PREPARE checkddl")
            statement = re.sub(r"(?m)^ +CONSTRAINT .* FOREIGN KEY .*,$", "", statement)
            if "FOREIGN KEY" in statement:
                raise ValueError("请核对临时表脚本")
            cursor.execute(statement.replace("CREATE TABLE ", "CREATE TEMPORARY TABLE ", 1))
            cursor.execute("SHOW CREATE TABLE " + match[1])
            if "TEMPORARY" not in cursor.fetchone()[1]:
                raise RuntimeError("未建成临时表")
            expected.remove(match[1])
    if expected:
        raise RuntimeError("缺少临时表，停止写入")


def expect_error(cursor, query, code):
    try:
        cursor.execute(query)
    except pymysql.MySQLError as exc:
        if exc.args[0] == code:
            return
        raise
    raise AssertionError(query)


def write_one(cursor, query):
    if cursor.execute(query) != 1:
        raise AssertionError(query)


def verify(db):
    c = db.cursor()
    c.execute("SELECT VERSION()")
    print(c.fetchone()[0])
    c.execute("SELECT 1")
    print(c.fetchone()[0])
    c.execute("SHOW STATUS LIKE 'Ssl_cipher'")
    print(c.fetchone()[1])
    c.execute("SET time_zone='+00:00'")
    prepare(c)
    write_one(c, "INSERT INTO insurance_reserve VALUES(1,'CNY',1000)")
    write_one(c, "INSERT INTO passenger_wallet VALUES(1,1,'CNY',500)")
    claim = """INSERT INTO insurance_claim(claim_id,policy_id,event_id,status,reason_code,payout_amount)
               VALUES(1,1,1,'APPROVED','DELAY',200)"""
    premium = """INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
                 VALUES(1,1,1,NULL,'PREMIUM','CNY',20,UTC_TIMESTAMP(3))"""
    payout = """INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
                VALUES(1,1,1,1,'PAYOUT','CNY',200,UTC_TIMESTAMP(3))"""
    db.begin()
    write_one(c, "UPDATE insurance_reserve SET balance_amount=balance_amount+20 WHERE reserve_id=1")
    write_one(c, "UPDATE passenger_wallet SET balance_amount=balance_amount-20 WHERE wallet_id=1 AND balance_amount>=20")
    write_one(c, premium)
    db.commit()
    write_one(c, claim)
    expect_error(c, claim.replace("(1,1,1,", "(2,1,1,"), 1062)
    expect_error(c, premium, 1062)
    expect_error(c, "UPDATE insurance_claim SET status='PAID'", 3819)
    expect_error(c, "UPDATE passenger_wallet SET balance_amount=-1", 3819)
    expect_error(c, "UPDATE insurance_reserve SET balance_amount=-1", 3819)
    expect_error(c, payout.replace("1,'PAYOUT'", "NULL,'PAYOUT'"), 3819)
    db.begin()
    write_one(c, """INSERT INTO insurance_claim(claim_id,policy_id,event_id,status,reason_code)
                    VALUES(2,2,1,'REJECTED','BELOW_THRESHOLD')""")
    appeal = """INSERT INTO claim_appeal(claim_id,request_id,request_hash,reason)
                VALUES(2,UUID(),SHA2('test',256),'test')"""
    write_one(c, appeal)
    expect_error(c, appeal, 1062)
    write_one(c, "UPDATE claim_appeal SET status='REVIEWING', reviewer_ref='test'")
    write_one(c, """UPDATE claim_appeal SET status='ACCEPTED', review_note='ok', reviewed_at=UTC_TIMESTAMP(3)""")
    write_one(c, "UPDATE insurance_claim SET status='PENDING' WHERE claim_id=2 AND status='REJECTED'")
    db.rollback()

    def check(reserve, wallet, status, count):
        c.execute("""SELECT r.balance_amount,w.balance_amount,i.status,
                            (SELECT COUNT(*) FROM fund_transaction)
                     FROM insurance_reserve r CROSS JOIN passenger_wallet w CROSS JOIN insurance_claim i""")
        row = c.fetchone()
        if row != (reserve, wallet, status, count):
            raise AssertionError(row)
        print(*row)

    debit = "UPDATE insurance_reserve SET balance_amount=balance_amount-200 WHERE reserve_id=1 AND balance_amount>=200"
    credit = "UPDATE passenger_wallet SET balance_amount=balance_amount+200 WHERE wallet_id=1"
    db.begin()
    write_one(c, "UPDATE insurance_reserve SET balance_amount=199.99")
    if c.execute(debit) != 0:
        raise AssertionError("余额不足仍扣款")
    db.rollback()
    check(1020, 480, "APPROVED", 1)
    for fail in (True, False):
        db.begin()
        c.execute("SELECT status FROM insurance_claim WHERE claim_id=1 FOR UPDATE")
        if c.fetchone() != ("APPROVED",):
            raise AssertionError("状态不匹配")
        write_one(c, debit)
        write_one(c, credit)
        write_one(c, payout)
        write_one(c, """UPDATE insurance_claim SET status='PAID',paid_at=UTC_TIMESTAMP(3)
                        WHERE claim_id=1 AND status='APPROVED'""")
        if fail:
            expect_error(c, payout, 1062)
            db.rollback()
            check(1020, 480, "APPROVED", 1)
        else:
            db.commit()
    expect_error(c, payout, 1062)
    check(820, 680, "PAID", 2)
    c.execute("SELECT SUM(IF(business_type='PREMIUM',amount,-amount)) FROM fund_transaction")
    if c.fetchone()[0] != -180:
        raise AssertionError("流水净额异常")
    print("PASS")


if __name__ == "__main__":
    remote = Remote.from_env()
    context = ssl.create_default_context(cafile=os.environ.get("MYSQL_SSL_CA"))
    with pymysql.connect(host=remote.host, port=remote.port, user=remote.username,
                         password=remote.password, database=remote.schema,
                         ssl=context, autocommit=True, connect_timeout=8) as connection:
        verify(connection)
