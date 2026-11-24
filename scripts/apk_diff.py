#!/usr/bin/env python3
"""
Zero-dependency APK binary diff & patch tool (APKPATCH1 format).

Format:
  Header (81 bytes, uncompressed):
    - magic:      9 bytes  b"APKPATCH1"
    - new_size:   8 bytes  uint64 big-endian
    - old_sha256: 32 bytes raw digest of base APK
    - new_sha256: 32 bytes raw digest of target APK
  Body (gzip stream):
    - 0x01 + old_offset(uint64 BE) + length(uint32 BE)  -> COPY from old APK
    - 0x02 + length(uint32 BE) + <literal bytes>        -> INSERT literal bytes
    - 0x00                                              -> EOF
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import struct
import sys
import zipfile
from pathlib import Path

MAGIC = b"APKPATCH1"
OP_EOF = 0x00
OP_COPY = 0x01
OP_INSERT = 0x02
CHUNK_SIZE = 4096
MAX_COPY_CHUNK = 0x7FFF_FFFF


def _sha256_bytes(data: bytes | memoryview) -> bytes:
    return hashlib.sha256(data).digest()


def _extract_zip_entry_spans(apk_bytes: bytes) -> list[tuple[int, int, int, int, int]]:
    spans: list[tuple[int, int, int, int, int]] = []
    try:
        with zipfile.ZipFile(io.BytesIO(apk_bytes), "r") as zf:
            infos = sorted(zf.infolist(), key=lambda i: i.header_offset)
    except zipfile.BadZipFile:
        return spans

    n = len(apk_bytes)
    for info in infos:
        hdr_off = info.header_offset
        if hdr_off + 30 > n or apk_bytes[hdr_off : hdr_off + 4] != b"PK\x03\x04":
            continue
        fname_len, extra_len = struct.unpack_from("<HH", apk_bytes, hdr_off + 26)
        payload_start = hdr_off + 30 + fname_len + extra_len
        payload_end = payload_start + info.compress_size
        if payload_end > n:
            continue
        spans.append((hdr_off, payload_start, payload_end, info.CRC, info.compress_size))
    return spans


def generate_patch_bytes(old_bytes: bytes, new_bytes: bytes, compresslevel: int = 6) -> bytes:
    old_len = len(old_bytes)
    new_len = len(new_bytes)
    old_mv = memoryview(old_bytes)
    new_mv = memoryview(new_bytes)

    old_spans = _extract_zip_entry_spans(old_bytes)
    new_spans = _extract_zip_entry_spans(new_bytes)

    old_by_key: dict[tuple[int, int], list[tuple[int, int, int]]] = {}
    for hdr_off, pay_start, pay_end, crc, csize in old_spans:
        if csize >= 64:
            old_by_key.setdefault((crc, csize), []).append((hdr_off, pay_start, pay_end))

    prematched: list[tuple[int, int, int]] = []
    for nhdr, npay_start, npay_end, crc, csize in new_spans:
        candidates = old_by_key.get((crc, csize))
        if not candidates:
            continue
        matched = False
        n_full_len = npay_end - nhdr
        for ohdr, opay_start, opay_end in candidates:
            o_full_len = opay_end - ohdr
            if o_full_len == n_full_len and old_mv[ohdr:opay_end] == new_mv[nhdr:npay_end]:
                prematched.append((nhdr, npay_end, ohdr))
                matched = True
                break
        if not matched:
            for _, opay_start, opay_end in candidates:
                if old_mv[opay_start:opay_end] == new_mv[npay_start:npay_end]:
                    prematched.append((npay_start, npay_end, opay_start))
                    break

    prematched.sort(key=lambda x: x[0])
    clean_prematched: list[tuple[int, int, int]] = []
    last_end = 0
    for ns, ne, os_ in prematched:
        if ns >= last_end and ne > ns:
            clean_prematched.append((ns, ne, os_))
            last_end = ne

    gap_total = new_len - sum(ne - ns for ns, ne, _ in clean_prematched)
    chunk_index: dict[bytes, int] = {}
    if gap_total >= CHUNK_SIZE * 2 and old_len >= CHUNK_SIZE:
        for off in range(0, old_len - CHUNK_SIZE + 1, CHUNK_SIZE):
            h = hashlib.blake2b(old_mv[off : off + CHUNK_SIZE], digest_size=8).digest()
            if h not in chunk_index:
                chunk_index[h] = off

    ops: list[tuple[int, int, int]] = []

    def emit_copy(o_off: int, length: int) -> None:
        if length <= 0:
            return
        if ops and ops[-1][0] == OP_COPY and ops[-1][1] + ops[-1][2] == o_off:
            prev_op, prev_o, prev_l = ops[-1]
            if prev_l + length <= MAX_COPY_CHUNK:
                ops[-1] = (prev_op, prev_o, prev_l + length)
                return
        while length > 0:
            step = min(length, MAX_COPY_CHUNK)
            ops.append((OP_COPY, o_off, step))
            o_off += step
            length -= step

    def emit_insert(n_off: int, length: int) -> None:
        if length <= 0:
            return
        if ops and ops[-1][0] == OP_INSERT and ops[-1][1] + ops[-1][2] == n_off:
            prev_op, prev_n, prev_l = ops[-1]
            ops[-1] = (prev_op, prev_n, prev_l + length)
            return
        ops.append((OP_INSERT, n_off, length))

    def diff_gap(g_start: int, g_end: int) -> None:
        if not chunk_index or (g_end - g_start) < CHUNK_SIZE * 2:
            emit_insert(g_start, g_end - g_start)
            return
        pos = g_start
        ins_start = g_start
        limit = g_end - CHUNK_SIZE
        while pos <= limit:
            h = hashlib.blake2b(new_mv[pos : pos + CHUNK_SIZE], digest_size=8).digest()
            cand = chunk_index.get(h)
            if cand is not None and old_mv[cand : cand + CHUNK_SIZE] == new_mv[pos : pos + CHUNK_SIZE]:
                back = 0
                max_back = min(pos - ins_start, cand)
                while back < max_back and old_bytes[cand - back - 1] == new_bytes[pos - back - 1]:
                    back += 1
                m_new_start = pos - back
                m_old_start = cand - back
                fwd = CHUNK_SIZE
                max_fwd = min(g_end - pos, old_len - cand)
                while fwd + 65536 <= max_fwd and old_mv[cand + fwd : cand + fwd + 65536] == new_mv[pos + fwd : pos + fwd + 65536]:
                    fwd += 65536
                while fwd + 1024 <= max_fwd and old_mv[cand + fwd : cand + fwd + 1024] == new_mv[pos + fwd : pos + fwd + 1024]:
                    fwd += 1024
                while fwd < max_fwd and old_bytes[cand + fwd] == new_bytes[pos + fwd]:
                    fwd += 1
                m_len = back + fwd
                if m_new_start > ins_start:
                    emit_insert(ins_start, m_new_start - ins_start)
                emit_copy(m_old_start, m_len)
                pos = m_new_start + m_len
                ins_start = pos
            else:
                pos += CHUNK_SIZE
        if ins_start < g_end:
            emit_insert(ins_start, g_end - ins_start)

    cursor = 0
    for ns, ne, os_ in clean_prematched:
        if ns > cursor:
            diff_gap(cursor, ns)
        emit_copy(os_, ne - ns)
        cursor = ne
    if cursor < new_len:
        diff_gap(cursor, new_len)

    raw_stream = bytearray()
    for op, arg1, length in ops:
        if op == OP_COPY:
            raw_stream.append(OP_COPY)
            raw_stream.extend(struct.pack(">QI", arg1, length))
        else:
            raw_stream.append(OP_INSERT)
            raw_stream.extend(struct.pack(">I", length))
            raw_stream.extend(new_mv[arg1 : arg1 + length])
    raw_stream.append(OP_EOF)

    compressed = gzip.compress(bytes(raw_stream), compresslevel=compresslevel, mtime=0)
    header = MAGIC + struct.pack(">Q", new_len) + _sha256_bytes(old_mv) + _sha256_bytes(new_mv)
    return header + compressed


def apply_patch_bytes(old_bytes: bytes, patch_bytes: bytes) -> bytes:
    if len(patch_bytes) < 81 or patch_bytes[:9] != MAGIC:
        raise ValueError("Invalid APKPATCH1 header")
    new_size = struct.unpack_from(">Q", patch_bytes, 9)[0]
    expected_old_sha = patch_bytes[17:49]
    expected_new_sha = patch_bytes[49:81]
    if _sha256_bytes(old_bytes) != expected_old_sha:
        raise ValueError("Base APK SHA-256 mismatch")

    body = gzip.decompress(patch_bytes[81:])
    pos = 0
    out = bytearray()
    while pos < len(body):
        op = body[pos]
        pos += 1
        if op == OP_EOF:
            break
        elif op == OP_COPY:
            old_off, length = struct.unpack_from(">QI", body, pos)
            pos += 12
            if old_off + length > len(old_bytes):
                raise ValueError("COPY out of range")
            out.extend(old_bytes[old_off : old_off + length])
        elif op == OP_INSERT:
            (length,) = struct.unpack_from(">I", body, pos)
            pos += 4
            if pos + length > len(body):
                raise ValueError("INSERT out of range")
            out.extend(body[pos : pos + length])
            pos += length
        else:
            raise ValueError(f"Unknown opcode: {op}")

    if len(out) != new_size:
        raise ValueError(f"Size mismatch: got {len(out)}, expected {new_size}")
    result = bytes(out)
    if _sha256_bytes(result) != expected_new_sha:
        raise ValueError("Patched APK SHA-256 mismatch")
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate or apply APKPATCH1 binary patches")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_diff = sub.add_parser("diff", help="Generate patch from old APK to new APK")
    p_diff.add_argument("old_apk", type=Path)
    p_diff.add_argument("new_apk", type=Path)
    p_diff.add_argument("out_patch", type=Path)
    p_diff.add_argument("--verify", action="store_true", help="Self-verify patch reconstruction")

    p_patch = sub.add_parser("patch", help="Apply patch to old APK")
    p_patch.add_argument("old_apk", type=Path)
    p_patch.add_argument("patch_file", type=Path)
    p_patch.add_argument("out_apk", type=Path)

    args = parser.parse_args()
    if args.cmd == "diff":
        old_b = args.old_apk.read_bytes()
        new_b = args.new_apk.read_bytes()
        patch_b = generate_patch_bytes(old_b, new_b)
        if args.verify:
            rebuilt = apply_patch_bytes(old_b, patch_b)
            if rebuilt != new_b:
                raise SystemExit("Verification failed: reconstructed bytes differ")
        args.out_patch.parent.mkdir(parents=True, exist_ok=True)
        args.out_patch.write_bytes(patch_b)
        ratio = (len(patch_b) / len(new_b) * 100.0) if new_b else 100.0
        print(f"OK diff: {len(old_b)} -> {len(new_b)} bytes, patch={len(patch_b)} bytes ({ratio:.1f}%)")
        return 0
    else:
        old_b = args.old_apk.read_bytes()
        patch_b = args.patch_file.read_bytes()
        rebuilt = apply_patch_bytes(old_b, patch_b)
        args.out_apk.parent.mkdir(parents=True, exist_ok=True)
        args.out_apk.write_bytes(rebuilt)
        print(f"OK patch: rebuilt {len(rebuilt)} bytes")
        return 0


if __name__ == "__main__":
    sys.exit(main())
