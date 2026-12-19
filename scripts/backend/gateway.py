"""以独立运行目录启动本机 Nginx 网关，配置文件不包含凭据。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("test", "start", "stop"))
    parser.add_argument("--app", type=int, default=8080)
    parser.add_argument("--port", type=int, default=18080)
    args = parser.parse_args()
    if args.app == args.port or not all(1024 <= p <= 65535 for p in (args.app, args.port)):
        parser.error("请指定两个不同的非特权端口")
    exe = os.environ.get("NGINX_EXE", "nginx")
    root = Path(__file__).resolve().parents[2]
    prefix = Path(os.environ.get("GATEWAY_HOME", tempfile.gettempdir())) / f"flight-gateway-{args.port}"
    (prefix / "logs").mkdir(parents=True, exist_ok=True)
    (prefix / "temp").mkdir(exist_ok=True)
    command = [exe, "-p", prefix.as_posix() + "/", "-c", "gateway.conf"]
    if args.action == "stop":
        subprocess.run(command + ["-s", "quit"], cwd=prefix, check=True)
        return
    template = (root / "deploy/nginx/backend.conf.template").read_text(encoding="utf-8")
    config = template.replace("__APP_PORT__", str(args.app)).replace("__GATEWAY_PORT__", str(args.port))
    (prefix / "gateway.conf").write_text(config, encoding="utf-8")
    subprocess.run(command + ["-t"], cwd=prefix, check=True)
    if args.action == "start":
        subprocess.Popen(command, cwd=prefix, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                         stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))


if __name__ == "__main__":
    main()
