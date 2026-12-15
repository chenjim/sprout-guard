#!/usr/bin/env python3
"""
青芽守护 (SproutGuard) 零依赖局域网加密 AI 配置客户端（免 MCP · 免自签证书）。

协议：
- 配对：ECDH P-256 + 6 位一次性配对码 PSK（6 位码绝不明文跨网）-> POST /api/pair-e2ee
- 调用：Protocol v2（方向隔离 + AAD 防篡改 + 防重放）-> POST /api/rpc-e2ee

用法：
  python3 tools/sprout_ai_cli.py pair http://192.168.1.50:18765 123456
  python3 tools/sprout_ai_cli.py tools
  python3 tools/sprout_ai_cli.py call get_device_overview
  python3 tools/sprout_ai_cli.py call grant_bonus '{"packageName":"tv.danmaku.bili","minutes":15}'
"""

import base64
import hashlib
import hmac
import json
import os
import secrets
import sys
import time
import urllib.request
from pathlib import Path

SESSION_FILE = Path("/tmp/.sprout_ai_e2ee_session.json")

# NIST P-256 (secp256r1) parameters
P256_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
P256_A = P256_P - 3
P256_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
P256_GX = 0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296
P256_GY = 0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5


def _point_add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and (y1 + y2) % P256_P == 0:
        return None
    if p1 == p2:
        lam = ((3 * x1 * x1 + P256_A) * pow(2 * y1, -1, P256_P)) % P256_P
    else:
        lam = ((y2 - y1) * pow((x2 - x1) % P256_P, -1, P256_P)) % P256_P
    x3 = (lam * lam - x1 - x2) % P256_P
    y3 = (lam * (x1 - x3) - y1) % P256_P
    return (x3, y3)


def _scalar_mul(k, point):
    res = None
    addend = point
    while k:
        if k & 1:
            res = _point_add(res, addend)
        addend = _point_add(addend, addend)
        k >>= 1
    return res


def _b64u_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64u_decode(s: str) -> bytes:
    pad = "=" * ((4 - len(s) % 4) % 4)
    return base64.urlsafe_b64decode(s + pad)


def _hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    out = bytearray()
    t = b""
    counter = 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes([counter]), hashlib.sha256).digest()
        out.extend(t)
        counter += 1
    return bytes(out[:length])


def _xor_stream(key_bytes: bytes, iv_hex: str, data: bytes) -> bytes:
    out = bytearray(len(data))
    iv_b = iv_hex.encode("utf-8")
    off = 0
    ctr = 0
    while off < len(data):
        blk = hashlib.sha256(key_bytes + iv_b + f":{ctr}".encode("utf-8")).digest()
        take = min(len(blk), len(data) - off)
        for i in range(take):
            out[off + i] = data[off + i] ^ blk[i]
        off += take
        ctr += 1
    return bytes(out)


def encrypt_v2(root_key: bytes, direction: str, ctx_id: str, req_id: str, seq: int, plaintext: str) -> dict:
    iv = secrets.token_hex(12)
    enc_k = hmac.new(root_key, f"Sprout-v2-{direction}-enc".encode(), hashlib.sha256).digest()
    mac_k = hmac.new(root_key, f"Sprout-v2-{direction}-mac".encode(), hashlib.sha256).digest()
    pkt_k = hmac.new(enc_k, f"pkt:{iv}:{seq}:{req_id}".encode(), hashlib.sha256).digest()
    ct = _xor_stream(pkt_k, iv, plaintext.encode("utf-8")).hex()
    aad = f"v2|{direction}|{ctx_id}|{req_id}|{seq}|{iv}|{ct}"
    mac = hmac.new(mac_k, aad.encode("utf-8"), hashlib.sha256).hexdigest()
    return {"v": 2, "reqId": req_id, "iv": iv, "seq": seq, "ct": ct, "mac": mac}


def decrypt_v2(root_key: bytes, direction: str, ctx_id: str, env: dict, exp_req_id: str, exp_seq: int) -> str:
    if env.get("v") != 2 or env.get("reqId") != exp_req_id or env.get("seq") != exp_seq:
        raise RuntimeError("Envelope metadata mismatch")
    iv = str(env["iv"]).lower()
    ct = str(env["ct"]).lower()
    mac = str(env["mac"]).lower()
    mac_k = hmac.new(root_key, f"Sprout-v2-{direction}-mac".encode(), hashlib.sha256).digest()
    aad = f"v2|{direction}|{ctx_id}|{exp_req_id}|{exp_seq}|{iv}|{ct}"
    expected_mac = hmac.new(mac_k, aad.encode("utf-8"), hashlib.sha256).hexdigest()
    if not hmac.compare_digest(expected_mac, mac):
        raise RuntimeError("Envelope MAC verification failed")
    enc_k = hmac.new(root_key, f"Sprout-v2-{direction}-enc".encode(), hashlib.sha256).digest()
    pkt_k = hmac.new(enc_k, f"pkt:{iv}:{exp_seq}:{exp_req_id}".encode(), hashlib.sha256).digest()
    return _xor_stream(pkt_k, iv, bytes.fromhex(ct)).decode("utf-8")


def post_json(url: str, payload: dict, headers: dict | None = None) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    hdrs = {"Content-Type": "application/json; charset=utf-8"}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, headers=hdrs, method="POST")
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def cmd_pair(base_url: str, code: str) -> None:
    base = base_url.rstrip("/")
    clean_code = code.strip().replace(" ", "").replace("-", "")
    priv = secrets.randbelow(P256_N - 1) + 1
    pub_x, pub_y = _scalar_mul(priv, (P256_GX, P256_GY))
    client_pub_b64 = _b64u_encode(b"\x04" + pub_x.to_bytes(32, "big") + pub_y.to_bytes(32, "big"))
    client_nonce = secrets.token_hex(16)
    proof_msg = f"hooklink:v1:claim|{client_nonce}|{client_pub_b64}|ai-config|lan"
    claim_proof = hmac.new(clean_code.encode("utf-8"), proof_msg.encode("utf-8"), hashlib.sha256).hexdigest()

    resp = post_json(
        f"{base}/api/pair-e2ee",
        {"clientPub": client_pub_b64, "clientNonce": client_nonce, "claimProof": claim_proof},
    )
    if not resp.get("ok"):
        print(json.dumps(resp, ensure_ascii=False, indent=2), file=sys.stderr)
        sys.exit(1)

    session_id = resp["sessionId"]
    srv_pub_b64 = resp["serverPub"]
    srv_raw = _b64u_decode(srv_pub_b64)
    if len(srv_raw) != 65 or srv_raw[0] != 4:
        raise RuntimeError("Invalid server P-256 public key")
    srv_pt = (int.from_bytes(srv_raw[1:33], "big"), int.from_bytes(srv_raw[33:65], "big"))
    shared_x, _ = _scalar_mul(priv, srv_pt)
    shared = shared_x.to_bytes(32, "big")

    ikm = shared + clean_code.encode("utf-8")
    transcript = f"{session_id}|{client_pub_b64}|{srv_pub_b64}|ai-config|lan"
    salt = hashlib.sha256(transcript.encode("utf-8")).digest()
    session_key = _hkdf_sha256(ikm, salt, b"hooklink:v1:pair-enc", 32)

    SESSION_FILE.write_text(
        json.dumps(
            {
                "baseUrl": base,
                "sessionId": session_id,
                "keyHex": session_key.hex(),
                "expiresAtMs": resp.get("expiresAtMs", 0),
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    os.chmod(SESSION_FILE, 0o600)
    print(f"加密配对成功！sessionId={session_id}（已保存至 {SESSION_FILE}）")


def cmd_rpc(body: dict) -> None:
    if not SESSION_FILE.is_file():
        print("尚未配对，请先运行: python3 tools/sprout_ai_cli.py pair <url> <6位码>", file=sys.stderr)
        sys.exit(1)
    sess = json.loads(SESSION_FILE.read_text(encoding="utf-8"))
    base = sess["baseUrl"].rstrip("/")
    sid = sess["sessionId"]
    key = bytes.fromhex(sess["keyHex"])
    ctx_id = f"ai-e2ee:{sid}"
    req_id = "req_" + secrets.token_hex(6)
    seq = int(time.time() * 1000)

    env = encrypt_v2(key, "c2s", ctx_id, req_id, seq, json.dumps(body, ensure_ascii=False))
    resp = post_json(f"{base}/api/rpc-e2ee", env, headers={"X-AI-Session": sid})
    if not resp.get("ok") or "envelope" not in resp:
        print(json.dumps(resp, ensure_ascii=False, indent=2), file=sys.stderr)
        sys.exit(1)
    plain = decrypt_v2(key, "s2c", ctx_id, resp["envelope"], req_id, seq)
    print(json.dumps(json.loads(plain), ensure_ascii=False, indent=2))


def main() -> None:
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    sub = sys.argv[1]
    if sub == "pair" and len(sys.argv) == 4:
        cmd_pair(sys.argv[2], sys.argv[3])
    elif sub == "tools":
        cmd_rpc({"action": "list_tools"})
    elif sub == "call" and len(sys.argv) >= 3:
        args = json.loads(sys.argv[3]) if len(sys.argv) >= 4 else {}
        cmd_rpc({"action": "call_tool", "name": sys.argv[2], "arguments": args})
    else:
        print(__doc__)
        sys.exit(1)


if __name__ == "__main__":
    main()
