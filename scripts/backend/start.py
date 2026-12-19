"""从仓库根目录启动正式业务接口，可选本机 Nginx。"""
from pathlib import Path
import argparse
import os
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
BACKEND = ROOT / "backend"


def java_command(jar):
    java = str(Path(os.environ["JAVA_HOME"])/"bin"/"java") if os.getenv("JAVA_HOME") else shutil.which("java")
    if not java:
        raise SystemExit("请设置 JAVA_HOME 或安装 Java 21。")
    cmd = [java, "-Dfile.encoding=UTF-8"]
    if os.getenv("TEMP"):
        cmd.append("-Djava.io.tmpdir="+os.environ["TEMP"])
    return cmd+["-jar",str(jar),"--spring.profiles.active=business"]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--gateway", action="store_true")
    parser.add_argument("--build", action="store_true")
    args = parser.parse_args()
    if not (ROOT / ".env").is_file() and not all(os.getenv(k) for k in ("DB_URL","DB_USERNAME","DB_PASSWORD")):
        raise SystemExit("请在仓库根目录按 .env.example 配置数据库，或设置对应进程环境变量。")
    wrapper = BACKEND / ("mvnw.cmd" if os.name=="nt" else "mvnw")
    jar = BACKEND / "target/flight-delay-insurance-0.1.0-SNAPSHOT.jar"
    if args.build or not jar.exists():
        command = [str(wrapper)] if os.name=="nt" else ["sh", str(wrapper)]
        subprocess.run(command+["clean","verify"],cwd=BACKEND,check=True)
    gateway = [sys.executable,str(ROOT / "scripts/backend/gateway.py")]
    port = os.getenv("SERVER_PORT","8080")
    if args.gateway:
        subprocess.run(gateway+["start","--app",port],check=True)
    try:
        cmd = java_command(jar)
        if args.gateway:
            cmd.append("--server.port="+port)
        return subprocess.run(cmd,cwd=ROOT).returncode
    except KeyboardInterrupt:
        return 0
    finally:
        if args.gateway:
            subprocess.run(gateway+["stop","--app",port],check=False)


if __name__=="__main__":
    sys.exit(main())
