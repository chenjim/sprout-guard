#!/usr/bin/env python3
"""
青芽守护 (SproutGuard) 第 2 层静态前端安全门禁与 Kotlin ↔ Node.js 协议 v2 互通验证器。

用法：
  python3 scripts/verify_security_gates.py [--require-node] [--static-only] [pages_output_dir]
"""

import argparse
import json
import re
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

REMOTE_SOURCES = [
    ROOT / "web/remote/index.html",
    ROOT / "app/src/main/java/com/tjz/padguard/remote/LanRemoteWebHtml.kt",
    ROOT / "app/src/main/java/com/tjz/padguard/remote/MqttRemoteWebExporter.kt",
    ROOT / "app/src/main/java/com/tjz/padguard/security/TotpWebExporter.kt",
]


def fail(msg: str) -> None:
    print(f"[SECURITY GATE FAILED] {msg}", file=sys.stderr)
    sys.exit(1)


def check_static_gates(pages_dir: Path | None) -> None:
    for src in REMOTE_SOURCES:
        if not src.is_file():
            fail(f"缺少待扫描源文件: {src}")
        text = src.read_text(encoding="utf-8")

        if "Math.random(" in text:
            fail(f"{src.relative_to(ROOT)} 存在禁止使用的伪随机源 Math.random(")

        for lineno, line in enumerate(text.splitlines(), start=1):
            if ".innerHTML" in line:
                stripped = line.strip()
                # 仅允许极少数清空 innerHTML = ''（实际远控端已全面改用 clearEl，零 innerHTML）
                if not re.search(r"\.innerHTML\s*=\s*(''|\"\")\s*;?$", stripped):
                    fail(f"{src.relative_to(ROOT)}:{lineno} 存在禁止的动态 .innerHTML 赋值: {stripped}")

            if re.search(r'\bonclick\s*=', line, flags=re.IGNORECASE):
                fail(f"{src.relative_to(ROOT)}:{lineno} 存在内联 onclick 事件属性: {line.strip()}")

        if "Content-Security-Policy" not in text:
            fail(f"{src.relative_to(ROOT)} 缺少内联 Content-Security-Policy meta 头")

    if pages_dir is not None:
        if not pages_dir.is_dir():
            fail(f"站点产物目录不存在: {pages_dir}")
        html_files = sorted(pages_dir.rglob("*.html"))
        if not html_files:
            fail(f"站点产物目录中未找到任何 HTML 文件: {pages_dir}")

        changelog_page = pages_dir / "reference/changelog/index.html"
        if not changelog_page.is_file():
            fail(f"缺少构建产物: {changelog_page}")

        for html_file in html_files:
            content = html_file.read_text(encoding="utf-8")
            rel = html_file.relative_to(pages_dir)
            if "Math.random(" in content:
                fail(f"构建产物 {rel} 存在 Math.random(")
            if 'onclick="copyText(' in content or "onclick='copyText(" in content:
                fail(f"构建产物 {rel} 仍存在高危内联 onclick=\"copyText(...\"")

        remote_out = pages_dir / "remote/index.html"
        if not remote_out.is_file():
            fail(f"缺少在线远控构建产物: {remote_out}")
        remote_text = remote_out.read_text(encoding="utf-8")
        if ".innerHTML" in remote_text:
            fail("public/remote/index.html 存在 .innerHTML 赋值")

    print("✅ [Gate 1/2] 静态 DOM / CSP / Math.random / 内联 onclick 安全门禁全部通过")


def check_node_kotlin_interop(require_node: bool = False) -> None:
    node_bin = shutil.which("node")
    if not node_bin:
        if require_node:
            fail("未检测到 node，且已启用 --require-node 门禁")
        print("⚠️ 未检测到 node，跳过 JS 运行时互通校验")
        return

    vector_candidates = [
        ROOT / "app/build/security-test-vectors/remote_v2_vectors.json",
        ROOT / "build/security-test-vectors/remote_v2_vectors.json",
    ]
    vector_file = next((p for p in vector_candidates if p.is_file()), None)
    if vector_file is None:
        fail(
            "未找到 JUnit 生成的加密测试向量 remote_v2_vectors.json，"
            "请先运行 `gradle --no-daemon testDebugUnitTest`"
        )

    vectors = json.loads(vector_file.read_text(encoding="utf-8"))
    remote_html_path = ROOT / "web/remote/index.html"

    node_script = r"""
const fs = require('fs');
const vm = require('vm');
const webcrypto = require('crypto').webcrypto;

const htmlPath = process.argv[1];
const vectorPath = process.argv[2];
const html = fs.readFileSync(htmlPath, 'utf8');
const vectors = JSON.parse(fs.readFileSync(vectorPath, 'utf8'));

const match = html.match(/<script>([\s\S]*?)<\/script>/);
if (!match) {
  throw new Error('Failed to extract <script> from web/remote/index.html');
}

const sandbox = {
  crypto: webcrypto,
  TextEncoder,
  TextDecoder,
  URL,
  Uint8Array,
  Int8Array,
  Uint32Array,
  DataView,
  ArrayBuffer,
  Map,
  Set,
  Math,
  Date,
  JSON,
  Number,
  String,
  Boolean,
  Object,
  Array,
  RegExp,
  Error,
  Promise,
  setTimeout,
  clearTimeout,
  atob: s => Buffer.from(s, 'base64').toString('binary'),
};
sandbox.globalThis = sandbox;

vm.runInNewContext(match[1], sandbox, { filename: 'web/remote/index.html', timeout: 1000 });
const core = sandbox.__SPROUT_REMOTE_CORE__;
if (!core) {
  throw new Error('__SPROUT_REMOTE_CORE__ not exported');
}

function assert(cond, msg) {
  if (!cond) throw new Error('Assertion failed: ' + msg);
}

(async () => {
  // 1. 验证 PBKDF2-HMAC-SHA256 密钥派生与 Kotlin 完全一致
  const derived = await core.deriveDeviceE2eeKey(
    { kdfSalt: vectors.kdfSalt, channelKey: vectors.channelKey, kdfIter: vectors.kdfIter },
    vectors.passphrase
  );
  assert(core.toHex(derived) === vectors.rootKeyHex, 'PBKDF2 derived key mismatch with Kotlin');

  // 2. 验证 Kotlin 生成的 s2c 回执可被 JS 成功验签解密
  const s2cDec = core.decryptV2(
    derived,
    's2c',
    vectors.cmdTopic,
    vectors.s2cEnvelope,
    vectors.s2cEnvelope.reqId,
    vectors.s2cEnvelope.seq
  );
  assert(s2cDec && s2cDec.ok === true && s2cDec.message === '已开启写作业模式', 'Kotlin -> JS s2c decrypt failed');

  // 3. 验证篡改外层 reqId 必然拒绝
  const tamperedReq = Object.assign({}, vectors.s2cEnvelope, { reqId: 'forged_req_999' });
  assert(
    core.decryptV2(derived, 's2c', vectors.cmdTopic, tamperedReq, 'forged_req_999', vectors.s2cEnvelope.seq) === null,
    'Tampered reqId must be rejected'
  );

  // 4. 验证方向反射攻击（将 c2s 请求当作 s2c 回执喂给客户端）必然拒绝
  assert(
    core.decryptV2(derived, 's2c', vectors.cmdTopic, vectors.c2sEnvelope, vectors.c2sEnvelope.reqId, vectors.c2sEnvelope.seq) === null,
    'Direction reflection c2s -> s2c must be rejected'
  );

  // 5. 验证 JS 生成的 c2s 报文与确定性向量字节级一致
  const jsC2s = core.encryptV2(
    derived,
    'c2s',
    vectors.cmdTopic,
    vectors.c2sEnvelope.reqId,
    vectors.c2sEnvelope.seq,
    JSON.parse(vectors.c2sPlaintext),
    '',
    vectors.c2sEnvelope.iv
  );
  assert(jsC2s.ct === vectors.c2sEnvelope.ct, 'JS -> Kotlin c2s ciphertext mismatch');
  assert(jsC2s.mac === vectors.c2sEnvelope.mac, 'JS -> Kotlin c2s MAC mismatch');

  // 6. 验证 isSafeHttpLanUrl 拦截恶意协议与公网地址，仅放行合法私网/Tailscale/.local
  assert(core.isSafeHttpLanUrl('http://192.168.100.141:8765/#k=ABC') === true, 'Valid 192.168 LAN URL rejected');
  assert(core.isSafeHttpLanUrl('http://100.87.32.3:8765/#k=ABC') === true, 'Valid Tailscale URL rejected');
  assert(core.isSafeHttpLanUrl('http://sprout-pad.local:8765') === true, 'Valid .local URL rejected');
  assert(core.isSafeHttpLanUrl('javascript:alert(document.domain)') === false, 'javascript: URL must be blocked');
  assert(core.isSafeHttpLanUrl('data:text/html,<script>alert(1)</script>') === false, 'data: URL must be blocked');
  assert(core.isSafeHttpLanUrl('http://8.8.8.8:8765/#k=ABC') === false, 'Public IP URL must be blocked');
  assert(core.isSafeHttpLanUrl('http://192.168.1.10:80') === false, 'Privileged port <1024 must be blocked');
  assert(core.isSafeHttpLanUrl('http://user:pass@192.168.1.10:8765') === false, 'Credentialed URL must be blocked');

  // 7. 验证 sanitizeCfgForPersistentStorage 彻底剥离长期密钥与短期授权密钥
  const dirtyCfg = {
    wss: 'wss://broker.emqx.io:8084/mqtt',
    cmdTopic: vectors.cmdTopic,
    respTopic: 'st/v1/resp',
    channelKey: vectors.channelKey,
    pinSalt: 'aabb',
    sessionKey: vectors.rootKeyHex,
    e2eeKeyHex: vectors.rootKeyHex,
    remotePassphrase: vectors.passphrase,
    grantId: 'g1',
    grantKey: vectors.rootKeyHex,
    lanUrl: 'javascript:alert(1)'
  };
  const sanitized = core.sanitizeCfgForPersistentStorage(dirtyCfg);
  assert(!('sessionKey' in sanitized), 'sessionKey leaked into persistent storage');
  assert(!('e2eeKeyHex' in sanitized), 'e2eeKeyHex leaked into persistent storage');
  assert(!('remotePassphrase' in sanitized), 'remotePassphrase leaked into persistent storage');
  assert(!('grantKey' in sanitized), 'grantKey leaked into persistent storage');
  assert(sanitized.lanUrl === '', 'Malicious lanUrl was not stripped');

  // 8. 验证 makeQrSvg 有界耗时与边界输入（回归校验反向扫码二维码生成无死循环）
  assert(typeof core.makeQrSvg === 'function', 'makeQrSvg not exported on __SPROUT_REMOTE_CORE__');
  const pairUri = 'sproutguard://pair?v=1&host=broker.emqx.io&port=8883&tls=1&topic=st%2Fv1%2Fpair_abc123&pub=0123456789abcdef0123456789abcdef';
  const t0 = Date.now();
  const qrSvg = core.makeQrSvg(pairUri);
  const elapsedMs = Date.now() - t0;
  assert(elapsedMs < 200, 'makeQrSvg exceeded 200ms budget: ' + elapsedMs + 'ms');
  assert(typeof qrSvg === 'string' && qrSvg.startsWith('<svg') && qrSvg.endsWith('</svg>'), 'makeQrSvg output must be <svg>...</svg>');
  assert(qrSvg.includes('viewBox="0 0 53 53"'), 'makeQrSvg output missing viewBox="0 0 53 53"');
  assert(qrSvg.includes('<path d="M'), 'makeQrSvg output missing non-empty <path d="M');
  assert(core.makeQrSvg('') === '', 'Empty input to makeQrSvg must return empty string');
  assert(core.makeQrSvg('a'.repeat(193)) === '', 'Oversized (>192 bytes) ASCII input to makeQrSvg must return empty string');
  assert(core.makeQrSvg('中'.repeat(65)) === '', 'Oversized (>192 bytes) UTF-8 input to makeQrSvg must return empty string');

  // 9. 验证微信单次审批票据解析与不安全协议拦截
  assert(typeof core.parseWxQuickTicket === 'function', 'parseWxQuickTicket not exported on __SPROUT_REMOTE_CORE__');
  const validWxObj = {
    v: 1,
    w: '0',
    t: '0123456789abcdef01234567',
    r: 'req_0123456789abcdef01234567',
    k: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'
  };
  const validB64 = Buffer.from(JSON.stringify(validWxObj), 'utf8').toString('base64url');
  const parsedWx = core.parseWxQuickTicket('?wxreq=' + validB64);
  assert(parsedWx && parsedWx.wss === 'wss://broker.emqx.io:8084/mqtt', 'parseWxQuickTicket preset 0 resolution failed');
  assert(parsedWx.cmdTopic === 'st/v1/0123456789abcdef01234567/cmd', 'parseWxQuickTicket cmdTopic mismatch');
  assert(parsedWx.requestId === 'req_0123456789abcdef01234567', 'parseWxQuickTicket requestId mismatch');
  const insecureWxB64 = Buffer.from(JSON.stringify(Object.assign({}, validWxObj, { w: 'ws://evil.example.com:8083/mqtt' })), 'utf8').toString('base64url');
  assert(core.parseWxQuickTicket('?wxreq=' + insecureWxB64) === null, 'Insecure ws:// broker in wxreq must be rejected');

  // 10. 验证一次性扫码免口令配对链接 (#pair=) 解析（回归防止 b64uToUtf8 笔误）
  assert(typeof core.parseOneTimePairFromHash === 'function', 'parseOneTimePairFromHash not exported on __SPROUT_REMOTE_CORE__');
  const pairPayload = {
    pid: '0123456789abcdef',
    pk: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
    wss: 'wss://broker.emqx.io:8084/mqtt',
    user: '',
    pass: '',
    dev: 'Xiaomi Pad'
  };
  const pairB64 = Buffer.from(JSON.stringify(pairPayload), 'utf8').toString('base64url');
  const parsedPair = core.parseOneTimePairFromHash('#pair=' + pairB64);
  assert(parsedPair && parsedPair.pid === pairPayload.pid && parsedPair.pk === pairPayload.pk, 'parseOneTimePairFromHash valid decode failed');
  const badPairB64 = Buffer.from(JSON.stringify(Object.assign({}, pairPayload, { pk: 'short' })), 'utf8').toString('base64url');
  assert(core.parseOneTimePairFromHash('#pair=' + badPairB64) === null, 'parseOneTimePairFromHash must reject short pk');

  console.log('✅ [Gate 2/2] Kotlin ↔ Node.js Protocol v2 双向加密向量、防重放/防反射与 URL 沙箱校验全部通过');
})().catch(err => {
  console.error(err);
  process.exit(1);
});
"""
    res = subprocess.run(
        [node_bin, "-e", node_script, str(remote_html_path), str(vector_file)],
        text=True,
        capture_output=True,
    )
    if res.returncode != 0:
        sys.stderr.write(res.stdout)
        sys.stderr.write(res.stderr)
        fail("Node.js ↔ Kotlin 加密向量互通测试失败")
    print(res.stdout.strip())


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="青芽守护 (SproutGuard) 第 2 层静态前端安全门禁与 Kotlin ↔ Node.js 协议 v2 互通验证器"
    )
    parser.add_argument(
        "pages_output_dir",
        nargs="?",
        default=None,
        help="可选的构建产物目录（如 public 或 /tmp/sprout-pages-verify）",
    )
    parser.add_argument(
        "--require-node",
        action="store_true",
        help="强制要求 node 可用；若缺少 node 则直接失败而不是跳过",
    )
    parser.add_argument(
        "--static-only",
        action="store_true",
        help="仅执行 Gate 1 静态安全门禁，跳过 Gate 2 Node.js 运行时互通校验（适用于 pages 部署阶段）",
    )
    return parser.parse_args(argv)


def main() -> None:
    args = parse_args()
    pages_dir = Path(args.pages_output_dir).resolve() if args.pages_output_dir else None
    check_static_gates(pages_dir)
    if not args.static_only:
        check_node_kotlin_interop(require_node=args.require_node)


if __name__ == "__main__":
    main()
