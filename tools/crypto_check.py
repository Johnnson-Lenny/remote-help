#!/usr/bin/env python3
"""
remote-help 信令认证规范向量的独立实现（Python 标准库）。

用途：
  1. 交叉验证 Kotlin 实现 SignalCrypto.kt 的密码学参数与规范一致；
  2. 当怀疑某个平台实现有偏差时，可用本脚本快速复核。

规范（任何实现不得偏离）：
  key       = PBKDF2-HMAC-SHA256(password=安全码, salt="remote-help/v1|"+连接码,
                                 iterations=60000, dkLen=32)
  canonical = "rh1|" + 连接码 + "|" + 角色 + "|" + ts(秒) + "|" + hex(SHA256(body))
  auth      = base64( HMAC-SHA256(key, canonical) )   （标准 base64 含 padding）

运行： python3 tools/crypto_check.py
"""

import base64
import hashlib
import hmac

ITERATIONS = 60_000
SALT_PREFIX = "remote-help/v1|"
CANONICAL_PREFIX = "rh1"


def derive_key(security_code: str, room_code: str) -> bytes:
    return hashlib.pbkdf2_hmac(
        "sha256",
        security_code.encode("utf-8"),
        (SALT_PREFIX + room_code).encode("utf-8"),
        ITERATIONS,
        32,
    )


def canonical(room_code: str, role: str, ts: int, body: bytes) -> str:
    digest = hashlib.sha256(body).hexdigest()
    return f"{CANONICAL_PREFIX}|{room_code}|{role}|{ts}|{digest}"


def sign(key: bytes, canonical_str: str) -> str:
    mac = hmac.new(key, canonical_str.encode("utf-8"), hashlib.sha256).digest()
    return base64.b64encode(mac).decode("ascii")


def vector(security_code: str, room_code: str, role: str, ts: int, body: str) -> dict:
    key = derive_key(security_code, room_code)
    can = canonical(room_code, role, ts, body.encode("utf-8"))
    return {
        "security_code": security_code,
        "room_code": room_code,
        "role": role,
        "ts": ts,
        "body": body,
        "key_hex": key.hex(),
        "canonical": can,
        "auth": sign(key, can),
    }


if __name__ == "__main__":
    vectors = [
        vector("1234", "654321", "helper", 1733600000, '{"offer":"test","name":"Amy"}'),
        vector("99887766", "012345", "elder", 1733601234, '{"answer":"sdp"}'),
    ]
    for v in vectors:
        print(f"security_code = {v['security_code']}")
        print(f"room_code      = {v['room_code']}")
        print(f"role           = {v['role']}")
        print(f"ts             = {v['ts']}")
        print(f"body           = {v['body']}")
        print(f"key_hex        = {v['key_hex']}")
        print(f"canonical      = {v['canonical']}")
        print(f"auth           = {v['auth']}")
        print("-" * 60)
