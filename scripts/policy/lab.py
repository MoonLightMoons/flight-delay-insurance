"""只在本机独立端口运行，绝不读取团队的 DB_* 环境变量。"""
import os, secrets, subprocess as sp, sys, time, socket, shutil, json, urllib.request, urllib.error
from pathlib import Path
from contextlib import contextmanager
from datetime import datetime
ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
LOCAL_ROOT = Path.home() / ".flight-delay-insurance"
HOME = Path(os.environ.get("POLICY_LAB_HOME", LOCAL_ROOT / "s103-mysql-v1")).resolve()
BIN = Path(os.environ.get("POLICY_MYSQL_BIN", r"C:\Program Files\MySQL\MySQL Server 8.0\bin"))
PORT = 13373
HOST = "127.0.0.1"
CREATE = getattr(sp,"CREATE_NO_WINDOW",0)
LOG = HOME/"logs"
DATA = HOME/"data"
KEY = HOME/"private.json"
MODEL=Path(os.environ.get("POLICY_MODEL_DIR",LOCAL_ROOT / "s103-models"))/"qwen2.5-0.5b-instruct-q4_k_m.gguf"
FLIGHT=Path(os.environ.get("POLICY_FLIGHT_SQL",ROOT/"sql/schema/flight.sql"))
def busy(port):
    with socket.socket() as s:
        s.settimeout(0.25)
        return s.connect_ex((HOST,port))==0
def secrets_local():
    return json.loads(KEY.read_text())
def sql(q, db="",fail=False,header=False):
    if db and not valid(db): raise ValueError("库名超出实验范围")
    cmd=[str(BIN/"mysql.exe"),"--no-defaults","--protocol=tcp","-h",HOST,"-P",str(PORT),"-uroot",
         "--ssl-mode=REQUIRED","--connect-timeout=4","--default-character-set=utf8mb4","-B","-r"]
    if not header: cmd.append("-N")
    if db: cmd.append(db)
    x=sp.run(cmd,input=("SET time_zone='+00:00';\n"+q+"\n").encode(),capture_output=True,
             env={**os.environ,"MYSQL_PWD":secrets_local()["root"]},creationflags=CREATE,timeout=180)
    err=x.stderr.decode("utf8","replace")
    if fail:
        if x.returncode==0: raise AssertionError("预期拒绝，但语句成功")
        return err.strip()
    if x.returncode: raise RuntimeError(err[:500])
    return x.stdout.decode("utf8").strip()
def valid(db):
    import re
    return re.fullmatch(r"s103_(demo|qa|perf)_\d{14}",db)
@contextmanager
def database():
    if busy(PORT): raise RuntimeError("本机 13373 端口已占用，关闭上次演示后再启动。")
    if not BIN.joinpath("mysqld.exe").exists(): raise RuntimeError("请指定 POLICY_MYSQL_BIN")
    LOG.mkdir(parents=True,exist_ok=True)
    if not KEY.exists():
        if DATA.exists(): raise RuntimeError("数据目录存在，未找到对应凭据，已停止。")
        with KEY.open('x') as f: json.dump(dict(root=secrets.token_hex(25),app=secrets.token_hex(25),admin=secrets.token_hex(20)),f)
    cmd=[str(BIN/"mysqld.exe"),"--no-defaults","--basedir="+BIN.parent.as_posix(),"--datadir="+DATA.as_posix(),
         "--log-error="+(LOG/"mysql.log").as_posix(),"--innodb-buffer-pool-size=96M","--innodb-redo-log-capacity=33554432"]
    if not DATA.exists():
        sp.run(cmd+["--initialize-insecure"],check=True,creationflags=CREATE)
    key=secrets_local()
    init=HOME/"local-init.sql"
    init.write_text("ALTER USER 'root'@'localhost' IDENTIFIED BY '"+key["root"]+"';\n",encoding="ascii")
    proc=sp.Popen(cmd+["--port="+str(PORT),"--bind-address="+HOST,"--mysqlx=OFF",
        "--require-secure-transport=ON","--secure-file-priv=NULL","--server-id=13373","--binlog-expire-logs-seconds=172800",
        "--default-time-zone=+00:00","--init-file="+init.as_posix()],creationflags=CREATE)
    try:
        for _ in range(100):
            if proc.poll() is not None: raise RuntimeError("MySQL 未能启动，请查看 "+str(LOG/"mysql.log"))
            if busy(PORT):
                try:
                    if sql("SELECT @@server_id")=="13373": break
                except RuntimeError: pass
            time.sleep(0.3)
        else: raise TimeoutError("MySQL 启动超时")
        init.unlink(missing_ok=True)
        sql("CREATE USER IF NOT EXISTS 's103'@'127.0.0.1' IDENTIFIED BY '"+key["app"]+"' REQUIRE SSL;")
        print("MySQL",sql("SELECT VERSION(); SHOW STATUS LIKE 'Ssl_version';"),flush=True)
        yield proc
    finally:
        init.unlink(missing_ok=True)
        if proc.poll() is None:
            try: sql("SHUTDOWN;")
            except Exception: pass
            try: proc.wait(15)
            except sp.TimeoutExpired: proc.terminate()
def fresh(kind):
    name="s103_"+kind+"_"+datetime.now().strftime("%Y%m%d%H%M%S")
    if not valid(name): raise ValueError(name)
    sql(f"CREATE DATABASE {name} CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs;")
    for f in [FLIGHT,ROOT/"sql/policy/demo/reserve.sql",ROOT/"sql/schema/policy.sql",ROOT/"sql/policy/demo/sample.sql"]:
        sql(f.read_text("utf-8-sig"),name)
    for table,perm in [("flight_identity","SELECT"),("flight_schedule","SELECT"),("carrier","SELECT"),("airport","SELECT"),
                       ("passenger","SELECT,UPDATE(display_name)"),("insurance_policy","SELECT,INSERT,UPDATE"),("insurance_product","SELECT,INSERT,UPDATE"),
                       ("insurance_reserve","SELECT,UPDATE"),("passenger_wallet","SELECT,UPDATE"),("fund_transaction","SELECT,INSERT")]:
        sql(f"GRANT {perm} ON {name}.{table} TO 's103'@'127.0.0.1';")
    print("新建独立演示库",name,flush=True)
    return name
def get(path,body=None,port=18083,headers=None,method=None):
    data=json.dumps(body,ensure_ascii=False).encode() if body is not None else None
    req=urllib.request.Request(f"http://{HOST}:{port}"+path,data=data,method=method,
              headers={"Content-Type":"application/json",**(headers or {})})
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=65) as r:
            return r.status,json.loads(r.read())
    except urllib.error.HTTPError as e: return e.code,json.loads(e.read())
@contextmanager
def process(cmd,env,port,health,filename,cwd=ROOT):
    if busy(port): raise RuntimeError(f"{port} 端口被占用")
    with (LOG/filename).open("ab") as log:
        p=sp.Popen(cmd,stdout=log,stderr=log,env={**os.environ,**env},cwd=cwd,creationflags=CREATE)
        try:
            for _ in range(160):
                if p.poll() is not None: raise RuntimeError(str(LOG/filename))
                try:
                    if busy(port) and get(health,port=port)[0]==200: break
                except (OSError,ValueError): pass
                time.sleep(0.4)
            else: raise TimeoutError(str(LOG/filename))
            yield p
        finally:
            if p.poll() is None: p.terminate()
            try: p.wait(10)
            except sp.TimeoutExpired: p.kill()
def rag():
    return process([shutil.which("node"),"serve.mjs"],{"POLICY_MODEL":str(MODEL),"POLICY_INDEX":str(HOME/"clauses.json")},
        18084,"/health","rag.log",HERE/"rag")
def app(db,port=18083):
    if not valid(db): raise ValueError(db)
    jar=next((ROOT/"backend/target").glob("*.jar"))
    env=dict(DB_URL=f"jdbc:mysql://127.0.0.1:{PORT}/{db}?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
           DB_USERNAME="s103",DB_PASSWORD=secrets_local()["app"],SERVER_PORT=str(port),POLICY_ADMIN_KEY=secrets_local()["admin"])
    java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe" if os.getenv("JAVA_HOME") else "java"
    return process([str(java),"-Xmx288m","-Dfile.encoding=UTF-8","-jar",str(jar),"--spring.profiles.active=policy-demo",
        "--server.address=127.0.0.1","--spring.web.resources.static-locations="+(ROOT/"frontend/dist").as_uri()+"/",
        "--spring.jackson.deserialization.fail-on-unknown-properties=true"],env,port,"/api/insurance-products","java.log")
if __name__=="__main__":
    with database():
        if "db" in sys.argv:
            while not (HOME/"close-test").exists(): time.sleep(0.5)
            (HOME/"close-test").unlink()
        else:
            db=fresh("demo")
            with rag(),app(db):
                import webbrowser
                print("演示仅监听本机。http://127.0.0.1:18083/policies",flush=True)
                if "--no-browser" not in sys.argv: webbrowser.open("http://127.0.0.1:18083/policies")
                pointer=HOME/"active-demo.txt"
                pointer.write_text(db,encoding="ascii")
                try: input("演示结束后回到这个窗口，按回车关闭服务。")
                finally: pointer.unlink(missing_ok=True)
