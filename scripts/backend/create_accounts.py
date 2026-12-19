"""生成四名隔离测试用户的参数化口令摘要。原口令只读取进程环境。"""
import hashlib
import os
import secrets
import sys

ACCOUNTS = [
    ("traveller", "PASSENGER", 1),
    ("another", "PASSENGER", 2),
    ("ops", "OPERATIONS", None),
    ("insurer", "INSURER", None),
]


def create_sql():
    rows = []
    for username, role, passenger in ACCOUNTS:
        variable = "TEST_" + username.upper()
        pwd = os.environ.get(variable, "")
        if not 12 <= len(pwd) <= 128:
            raise SystemExit(f"请设置 {variable}，要求 12 至 128 位")
        salt = secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac("sha256", pwd.encode("utf-8"), salt, 600_000)
        hashed = salt.hex() + "$" + digest.hex()
        person = passenger if passenger else "NULL"
        rows.append(f"('{username}','{hashed}','{role}',{person})")
    return ("INSERT INTO app_user(username,password_hash,role_code,passenger_id) VALUES\n"
            + ",\n".join(rows) + ";\n")


if __name__ == "__main__":
    sys.stdout.write(create_sql())
