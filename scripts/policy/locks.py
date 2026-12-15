"""显式两会话读可见性与行锁等待实验。仅传入刚创建的 qa 实验库。"""
from lab import *
from concurrent.futures import ThreadPoolExecutor
def observe(db):
    assert db.startswith("s103_qa_")
    def q(s): return sql(s,db).replace("\r","")
    def wait_probe(name):
        for _ in range(45):
            if q(f"SELECT IS_USED_LOCK('{name}') IS NOT NULL")=="1": return
            time.sleep(.04)
        raise RuntimeError(name)
    logs={"isolation":[]}
    with ThreadPoolExecutor(3) as pool:
        for lvl in ["READ COMMITTED","REPEATABLE READ"]:
            q("UPDATE passenger_wallet SET balance_amount=500 WHERE passenger_id=1")
            # 命名锁仅作跨连接的就绪信号，事务行为由 InnoDB 负责。
            reader=pool.submit(q,f"""SET TRANSACTION ISOLATION LEVEL {lvl};
                START TRANSACTION;
                SELECT CONNECTION_ID(),balance_amount FROM passenger_wallet WHERE passenger_id=1;
                SELECT GET_LOCK('s103_read',0),SLEEP(1.8);
                SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1;
                SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1 FOR UPDATE;
                COMMIT;""")
            wait_probe("s103_read")
            writer=q("""START TRANSACTION; SELECT CONNECTION_ID();
                UPDATE passenger_wallet SET balance_amount=480 WHERE passenger_id=1; COMMIT;""")
            result=reader.result().splitlines()
            before=result[0].split("\t")
            assert result[2:]==(["480.00","480.00"] if lvl=="READ COMMITTED" else ["500.00","480.00"]),result
            logs["isolation"].append({"level":lvl,"reader":before[0],"writer":writer,"first":before[1],
                "second":result[2],"lockingRead":result[3]})
        owner=pool.submit(q,"""START TRANSACTION; SELECT CONNECTION_ID(),passenger_id FROM passenger WHERE passenger_id=1 FOR UPDATE;
             SELECT GET_LOCK('s103_held',0),SLEEP(2.8);ROLLBACK;""")
        wait_probe("s103_held")
        wait=pool.submit(q,"""SET TRANSACTION ISOLATION LEVEL READ COMMITTED;START TRANSACTION;
             SELECT CONNECTION_ID(),passenger_id FROM passenger WHERE passenger_id=1 FOR UPDATE;ROLLBACK;""")
        stmt="""SELECT r.OBJECT_NAME,r.INDEX_NAME,r.LOCK_TYPE,r.LOCK_MODE,r.LOCK_STATUS,b.LOCK_STATUS,
           r.LOCK_DATA,r.ENGINE_TRANSACTION_ID,b.ENGINE_TRANSACTION_ID
           FROM performance_schema.data_lock_waits w
           JOIN performance_schema.data_locks r ON w.REQUESTING_ENGINE_LOCK_ID=r.ENGINE_LOCK_ID
           JOIN performance_schema.data_locks b ON w.BLOCKING_ENGINE_LOCK_ID=b.ENGINE_LOCK_ID
           WHERE r.OBJECT_SCHEMA=DATABASE() AND r.OBJECT_NAME='passenger'"""
        for _ in range(22):
            lock=q(stmt)
            if "WAITING" in lock: break
            time.sleep(.05)
        assert "WAITING" in lock,lock
        logs["lock"]={"waiting":wait.result().split("\t")[0],"owner":owner.result().split("\t")[0],
          "columns":"table,index,type,mode,request,blocker,key,waitingTrx,blockingTrx","sample":lock.split("\t")}
    q("UPDATE passenger_wallet SET balance_amount=500 WHERE passenger_id=1")
    path=ROOT/"docs/sql-evidence/policy/locks.json"
    path.write_text(json.dumps(logs,indent=2),encoding="utf8")
    print(logs)
if __name__=="__main__":
    with database(): observe(fresh("qa"))
