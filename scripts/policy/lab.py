"""S1-03 连接团队 MySQL，默认只读预览。数据库和账户均由 S1-05 准备。"""
import argparse
import ipaddress
import json
import os
import re
import secrets
import socket
import subprocess as sp
import time
import urllib.error
import urllib.request
from contextlib import contextmanager
from dataclasses import dataclass, field, replace
from pathlib import Path
from urllib.parse import parse_qsl, urlsplit

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
LOCAL_ROOT = Path.home()/".flight-delay-insurance"
HOME = Path(os.environ.get("POLICY_LAB_HOME", LOCAL_ROOT/"policy")).resolve()
LOG = HOME/"logs"
HOST = "127.0.0.1"  # 浏览器、Spring 和问答之间的 HTTP 通信
CREATE = getattr(sp, "CREATE_NO_WINDOW", 0)


@dataclass(frozen=True)
class Remote:
    url: str = field(repr=False)
    username: str = field(repr=False)
    password: str = field(repr=False)
    host: str
    port: int
    schema: str
    isolated: bool = False

    @classmethod
    def from_env(cls):
        url, user, password = (os.getenv(k,'') for k in ('DB_URL','DB_USERNAME','DB_PASSWORD'))
        if not url.startswith('jdbc:mysql://') or not user.strip() or not password:
            raise ValueError("请配置团队提供的 DB_URL、DB_USERNAME、DB_PASSWORD")
        parsed = urlsplit(url[5:])
        host = parsed.hostname or ''
        if not host or parsed.username is not None or parsed.fragment or not re.fullmatch(r'/[A-Za-z0-9_-]+',parsed.path):
            raise ValueError("DB_URL 应指定单个主机和库名，身份信息由独立变量传入")
        try:
            ip = ipaddress.ip_address(host)
        except ValueError:
            ip = None
        if (host.lower().rstrip('.') == 'localhost' or (ip and (ip.is_loopback or ip.is_unspecified))
                or not re.fullmatch(r'[a-zA-Z0-9.:\-]+',host)):
            raise ValueError("请使用团队指定的远端数据库地址")
        # Java 与命令行必须连接同一实例、同一个库并验证服务器身份。
        options = [(k.lower(),v) for k,v in parse_qsl(parsed.query,keep_blank_values=True)]
        if ([v for k,v in options if k=='sslmode'] != ['VERIFY_IDENTITY']
                or any(k in {'user','password','usessl','requiressl','verifyservercertificate',
                             'dbname','host','port','createschemaifnotexist','createdatabaseifnotexist',
                             'sessionvariables','allowmultiqueries'} for k,_ in options)):
            raise ValueError("DB_URL 须包含 sslMode=VERIFY_IDENTITY，移除身份、建库或冲突的连接参数")
        return cls(url, user, password, host, parsed.port or 3306, parsed.path[1:])

    def client(self):
        ca = os.getenv('MYSQL_SSL_CA')
        if not ca:
            try:
                import certifi
                ca = certifi.where()
            except ImportError:
                raise ValueError("请设置 MYSQL_SSL_CA 指向可信 CA 证书文件") from None
        if not Path(ca).is_file():
            raise ValueError("MYSQL_SSL_CA 文件不存在")
        return [os.getenv('MYSQL_CLIENT','mysql'), '--no-defaults','--protocol=tcp',
                '--host='+self.host, '--port='+str(self.port), '--database='+self.schema,
                '--user='+self.username, '--ssl-mode=VERIFY_IDENTITY', '--ssl-ca='+ca,
                '--connect-timeout=8','--default-character-set=utf8mb4','-B','-r']


def sql(q, db=None, fail=False, header=False):
    db = db or Remote.from_env()
    cmd = db.client()
    if not header:
        cmd.append('-N')
    prefix = "SET time_zone='+00:00';\n"
    if not db.isolated:
        prefix += 'SET SESSION TRANSACTION READ ONLY;\n'
    x = sp.run(cmd,input=(prefix+q+'\n').encode(),capture_output=True,
               env={**os.environ,'MYSQL_PWD':db.password},creationflags=CREATE,timeout=180)
    if x.returncode:
        # 只归档错误码，避免验证文件中出现主机、用户名或 SQL 实参。
        number = re.search(rb'ERROR (\d+)',x.stderr)
        error = 'ERROR '+number[1].decode() if number else 'MySQL 客户端执行失败'
        if fail:
            return error
        raise RuntimeError(error+'，请核对 TLS、权限、连接参数和前置表')
    if fail:
        raise AssertionError('应当被拒绝的 SQL 执行成功')
    return x.stdout.decode('utf8').replace('\r','').strip()


def authorize_test(db):
    if db.schema != os.getenv('POLICY_TEST_DB'):
        raise PermissionError('仅允许 S1-05 指定的独立测试库，POLICY_TEST_DB 必须与 DB_URL 的库名一致')
    marker = sql("""SELECT DATABASE(), TABLE_COMMENT FROM information_schema.tables
        WHERE table_schema=DATABASE() AND table_name='passenger_wallet'""", db)
    if marker != db.schema+'\tS1-03_ISOLATED':
        raise PermissionError('未找到 S1-03 隔离钱包标识，禁止执行写入测试')
    return replace(db,isolated=True)


# #1 的三班种子以日期区分。编号和机场主键由团队实例分配。
FIXTURES = """
SELECT i.flight_date,i.flight_number,i.flight_id,a.airport_code,b.airport_code,
       a.time_zone,i.scheduled_departure_local,s.status
FROM flight_identity i JOIN flight_schedule s
 ON s.flight_date=i.flight_date AND s.flight_id=i.flight_id AND s.data_source=i.data_source
JOIN airport a ON a.airport_id=i.origin_airport_id
JOIN airport b ON b.airport_id=i.destination_airport_id
JOIN carrier c ON c.carrier_id=i.carrier_id
WHERE i.data_source='SIMULATED' AND i.flight_number IN ('9901','9902','9903')
 AND c.bts_dot_id=19805 AND i.flight_date>UTC_DATE()
ORDER BY i.flight_date,i.flight_number LIMIT 60;
"""


def check_remote(db):
    version, tls = sql("SELECT VERSION(); SHOW SESSION STATUS LIKE 'Ssl_version';",db).splitlines()
    if not tls.startswith('Ssl_version\tTLS'):
        raise RuntimeError('未确认 TLS 会话')
    print('远端 MySQL',version,tls.split()[-1])
    rows = sql(FIXTURES,db).splitlines()
    if not rows:
        raise RuntimeError('请与 S1-02 核对 #1 的投保联调种子和出发日期')
    for line in rows:
        print(line)
    return [r.split('\t') for r in rows]


def busy(port):
    with socket.socket() as s:
        s.settimeout(0.25)
        return s.connect_ex((HOST,port))==0

def get(path, body=None, port=18083, headers=None, method=None):
    data = json.dumps(body,ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(f"http://{HOST}:{port}"+path, data=data, method=method,
                                 headers={"Content-Type":"application/json",**(headers or {})})
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req,timeout=65) as r:
            return r.status,json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code,json.loads(e.read())


@contextmanager
def process(cmd, env, port, health, filename, cwd=ROOT):
    if busy(port):
        raise RuntimeError(f"{port} 端口被占用")
    LOG.mkdir(parents=True,exist_ok=True)
    # 将数据库参数与问答服务的环境变量分开，发布密钥不进入常驻进程。
    child = {k:v for k,v in os.environ.items() if not k.upper().startswith(('DB_','MYSQL_','POLICY_'))}
    with (LOG/filename).open("ab") as log:
        p = sp.Popen(cmd,stdout=log,stderr=log,env={**child,**env},cwd=cwd,creationflags=CREATE)
        try:
            for _ in range(160):
                if p.poll() is not None:
                    raise RuntimeError(f"服务启动失败，请检查 {LOG/filename}")
                try:
                    if busy(port) and get(health,port=port)[0]==200:
                        break
                except (OSError,ValueError):
                    pass
                time.sleep(0.4)
            else:
                raise TimeoutError(str(LOG/filename))
            yield p
        finally:
            if p.poll() is None:
                p.terminate()
            try:
                p.wait(10)
            except sp.TimeoutExpired:
                p.kill()
                p.wait()


def rag_configured():
    return all(os.getenv('POLICY_'+k) for k in ('QDRANT_URL','EMBEDDING_BASE_URL','EMBEDDING_MODEL'))


def rag_env():
    keys = ['QDRANT_URL','QDRANT_COLLECTION','QDRANT_API_KEY','EMBEDDING_QUERY_PREFIX','EMBEDDING_DOCUMENT_PREFIX']
    keys += [name+'_'+key for name in ('EMBEDDING','CHAT','RERANK') for key in ('BASE_URL','API_KEY','MODEL')]
    return {'POLICY_'+k:os.environ['POLICY_'+k] for k in keys if 'POLICY_'+k in os.environ}


def jar_path():
    jar = next((ROOT/'backend/target').glob('flight-delay-insurance-*.jar'),None)
    if not jar:
        raise RuntimeError("请先在 backend 目录执行 .\\mvnw.cmd -DskipTests package")
    return jar


def java_bin():
    return str(Path(os.environ['JAVA_HOME'])/'bin/java.exe') if os.getenv('JAVA_HOME') else 'java'


def rag():
    if not rag_configured():
        raise RuntimeError('请先配置 Qdrant 与 Embedding 并发布条款。详见 scripts/policy/README.md')
    # 兼容脚本的 /ask 入口：与主应用同一套 Java 问答实现，只在本地回环提供该接口。
    return process([java_bin(),'-Xmx192m','-jar',str(jar_path()),'--server.port=18084',
        '--server.address=127.0.0.1','--spring.profiles.active=rag-acceptance',
        '--policy.rag.ask-api=true','--spring.main.banner-mode=off',
        '--logging.level.root=WARN'],rag_env(),18084,'/health','rag.log')


def app(db, port=18083, admin=None, questions=False, qa_env=None):
    jar = jar_path()
    if not (ROOT/'frontend/dist/index.html').is_file():
        raise RuntimeError("请先构建前端")
    env = dict(DB_URL=db.url,DB_USERNAME=db.username,DB_PASSWORD=db.password,SERVER_PORT=str(port))
    if questions:
        env['POLICY_PREVIEW_QA']='true'
        env.update(qa_env or {})
    if db.isolated:
        env.update(POLICY_ADMIN_KEY=admin or secrets.token_hex(20),POLICY_TEST_DB=db.schema)
    profile = 'policy-demo' if db.isolated else 'policy-preview'
    return process([java_bin(),'-Xmx288m','-Dfile.encoding=UTF-8','-jar',str(jar),
        '--spring.profiles.active='+profile,'--spring.datasource.hikari.read-only='+str(not db.isolated).lower(),
        '--server.address=127.0.0.1','--spring.web.resources.static-locations='+(ROOT/'frontend/dist').as_uri()+'/',
        '--spring.jackson.deserialization.fail-on-unknown-properties=true'],
        env,port,'/api/policy-demo','java.log')


def main():
    from contextlib import ExitStack
    import webbrowser
    parser = argparse.ArgumentParser(description="预览远端航班，默认只读")
    parser.add_argument('--demo',action='store_true',help='仅在 S1-05 指定且已初始化的隔离库开放模拟投保')
    parser.add_argument('--no-browser',action='store_true')
    parser.add_argument('--check',action='store_true',help='仅核验 TLS 和公共航班')
    args = parser.parse_args()
    db = Remote.from_env()
    check_remote(db)
    if args.check:
        return
    with ExitStack() as stack:
        if args.demo:
            db = authorize_test(db)
        questions = rag_configured()
        stack.enter_context(app(db,questions=questions,qa_env=rag_env() if questions else None))
        url = 'http://127.0.0.1:18083/policies'
        print('隔离投保演示' if db.isolated else '远端航班只读预览',url,flush=True)
        if not args.no_browser:
            webbrowser.open(url)
        input('按回车关闭本次启动的服务。')


if __name__=='__main__':
    main()
