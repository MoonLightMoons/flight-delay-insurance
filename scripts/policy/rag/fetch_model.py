"""下载并验证项目演示使用的 Qwen GGUF。所有模型文件保存在项目目录之外。"""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
import os
import time
from urllib.request import Request, urlopen

FILENAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
SOURCE = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/"
REVISION = "9217f5db79a29953eb74d5343926648285ec7e67"
SIZE = 491400032
DIGEST = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
TARGET = Path(os.environ.get("POLICY_MODEL_DIR", Path.home() / ".flight-delay-insurance" / "s103-models"))
STEP = 4 * 1024 * 1024


def fetch(start):
    end = min(SIZE, start + STEP) - 1
    part = TARGET / f"{FILENAME}.{start}.part"
    if part.is_file() and part.stat().st_size == end - start + 1:
        return part
    for attempt in range(5):
        revision = REVISION if attempt % 2 == 0 else "main"
        req = Request(f"{SOURCE}{revision}/{FILENAME}?download=true&offset={start}",
                      headers={"Range": f"bytes={start}-{end}", "User-Agent": "S103-course/1.0"})
        try:
            with urlopen(req, timeout=25) as res:
                if res.getheader("Content-Range") != f"bytes {start}-{end}/{SIZE}":
                    raise OSError("模型分片范围不匹配")
                block = res.read(end - start + 2)
            if len(block) != end - start + 1:
                raise OSError("模型分片不完整")
            part.write_bytes(block)
            return part
        except OSError as exc:
            if attempt == 4:
                raise RuntimeError(f"读取分片 {start} 失败，{type(exc).__name__}") from None
            time.sleep(1 + attempt)


def main():
    TARGET.mkdir(parents=True, exist_ok=True)
    out = TARGET / FILENAME
    if out.is_file() and sha256(out.read_bytes()).hexdigest() == DIGEST:
        print("已验证", out)
        return
    temp = out.with_suffix(".pending")
    digest = sha256()
    with ThreadPoolExecutor(4) as pool, temp.open("wb") as stream:
        for part in pool.map(fetch, range(0, SIZE, STEP)):
            block = part.read_bytes()
            stream.write(block)
            digest.update(block)
    if digest.hexdigest() != DIGEST:
        raise SystemExit("模型摘要不匹配，请核对下载来源")
    temp.replace(out)
    for i in range(0, SIZE, STEP):
        (TARGET / f"{FILENAME}.{i}.part").unlink(missing_ok=True)
    print(out, out.stat().st_size, DIGEST)


if __name__ == "__main__":
    main()
