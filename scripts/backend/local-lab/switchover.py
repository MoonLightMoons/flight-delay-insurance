"""仅允许两个独立 WSLC 练习容器。停止实验应用后执行计划切换，验证后切回。"""
import subprocess
import time

PRIMARY = 'fdi-local-84'
STANDBY = 'fdi-standby-84'


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def query(node, sql):
    require(node in (PRIMARY, STANDBY), '容器名不匹配')
    r = subprocess.run(['wslc', 'exec', node, 'mysql', '--defaults-file=/tmp/local.cnf',
                        '--protocol=socket', '--raw', '-BN', '-e', sql], capture_output=True)
    require(r.returncode == 0, f'{node} 本地命令失败，请核对当前只读状态与复制状态')
    return r.stdout.decode().strip()


def wait_for(node, source):
    # 只接受此实验实例自身的 GTID 集。
    gtid = query(source, 'SELECT @@GLOBAL.gtid_executed')
    require(bool(gtid) and all(c in '0123456789abcdefABCDEF:-,\n ' for c in gtid), 'GTID 无效')
    require(query(node, f"SELECT WAIT_FOR_EXECUTED_GTID_SET('{gtid}',20)") == '0', '复制未追平，禁止提升')
    require(query(node, f"SELECT GTID_SUBSET(@@global.gtid_executed,'{gtid}')") == '1', '发现额外 GTID，终止切换')
    require(query(node, "SELECT COUNT(*) FROM performance_schema.replication_connection_status "
                        "WHERE service_state='ON' AND last_error_number=0") == '1', '复制接收线程异常')
    require(query(node, "SELECT COUNT(*) FROM performance_schema.replication_applier_status "
                        "WHERE service_state='ON'") == '1', '应用线程异常')


def switch(source, target):
    require(query(source, 'SELECT @@global.read_only') == '0', '当前主库不可写')
    require(query(target, 'SELECT @@global.super_read_only') == '1', '目标缺少严格只读保护')
    require(query(target, 'SELECT host FROM performance_schema.replication_connection_configuration') == source,
            '复制来源与预期不符')
    begin = time.monotonic()
    query(source, 'SET GLOBAL super_read_only=ON')
    require(query(source, 'SELECT @@global.read_only,@@global.super_read_only') == '1\t1', '旧主隔离失败')
    wait_for(target, source)
    query(target, 'STOP REPLICA; RESET REPLICA ALL')
    # 在新主开放写入前确认旧主仍然被隔离。
    require(query(source, 'SELECT @@global.super_read_only') == '1', '旧主隔离丢失')
    query(target, 'SET GLOBAL read_only=OFF')
    require(query(target, 'SELECT @@global.read_only,@@global.super_read_only') == '0\t0', '目标未开放')
    print(f'{source} -> {target} writable_ms={(time.monotonic()-begin)*1000:.0f}', flush=True)
    # 仅使用容器内私有配置，凭据不出现在命令行。
    command = f"sed 's/fdi-local-84/{target}/g' /lab/link.sql | mysql --defaults-file=/tmp/local.cnf --protocol=socket"
    r = subprocess.run(['wslc','exec',source,'bash','-c',command], capture_output=True)
    require(r.returncode == 0, '反向复制配置失败，旧主保持只读')


def main():
    for node, server_id in ((PRIMARY, '8121'), (STANDBY, '8122')):
        require(query(node,'SELECT @@server_id,@@gtid_mode,@@log_replica_updates') ==
                server_id+'\tON\t1', '实例不匹配')
    require(query(PRIMARY,'SELECT @@server_uuid') != query(STANDBY,'SELECT @@server_uuid'), 'UUID 冲突')
    wait_for(STANDBY, PRIMARY)
    schema = 'fdi_ha_'+str(time.time_ns())
    query(PRIMARY, f'CREATE DATABASE {schema}; CREATE TABLE {schema}.probe(id INT PRIMARY KEY) ENGINE=InnoDB; '
                   f'INSERT INTO {schema}.probe VALUES(1)')
    for i, (old, new) in enumerate(((PRIMARY, STANDBY), (STANDBY, PRIMARY)), 2):
        switch(old, new)
        query(new, f'INSERT INTO {schema}.probe VALUES({i})')
        wait_for(old, new)
        for node in (old,new):
            require(query(node,f'SELECT COUNT(*) FROM {schema}.probe') == str(i),'标记不一致')
        print(f'probe_count={i} verified on both nodes')
    print('SWITCHOVER PASS', schema)


if __name__ == '__main__':
    main()
