# 【模块职责】桥接本机 javac/java（5 份无 slf4j 依赖源码）生成 SboxCryptor 黄金密文，校验置换表互逆、opcodes.csv 全量碰撞与 Python 参考解密器。
# 【上游入口与下游输出】由 l101_test_kritika_sbox.py 调用，只读 server-source 的 Java 源码、置换表与 opcodes.csv。
# 【线程模型与不变量】所有 .class 编译产物严格写入 tempfile.TemporaryDirectory()，显式排除 CryptorFactory.java，绝不污染仓库目录。
# 【安全修改指南】若 SboxCryptor 新增同包无外部依赖类，仅追加至 GOLDEN_CRYPTO_SOURCES 并运行 python3 tools/wire_dissector/l101_test_kritika_sbox.py 回归。

from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import time

U32_MASK = 0xFFFFFFFF
DEFAULT_KEY_INIT = 0xF8F2F2F8
WRAP_KEY_INIT = 0xFFFFFE00

HASH_NETSTREAM = 0x55E0
HASH_COMPRESSED = 0x73DE
HASH_ADDITIONAL = 0xFCAA
OP_WHOAREYOU = 0x945D
OP_HEARTBEAT = 0x0237

GOLDEN_CRYPTO_SOURCES = (
    "ICryptor.java",
    "SboxCryptor.java",
    "SboxCryptorGenerator.java",
    "ReplayWindow.java",
    "ReplayDetectedException.java",
)
EXCLUDED_CRYPTO_SOURCES = ("CryptorFactory.java",)

ROW_TERM = tuple(((73 * b) ^ 21) & 0xFF for b in range(256))

GOLDEN_PROBE_JAVA = r"""
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jfzr.crypto.SboxCryptor;

public final class GoldenProbe {
  private static byte[] fromHex(String hex) {
    int n = hex.length() / 2;
    byte[] out = new byte[n];
    for (int i = 0; i < n; i++) {
      out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    }
    return out;
  }

  private static String toHex(byte[] data) {
    StringBuilder sb = new StringBuilder(data.length * 2);
    for (byte b : data) {
      sb.append(String.format("%02x", b & 0xFF));
    }
    return sb.toString();
  }

  public static void main(String[] args) throws Exception {
    BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    SboxCryptor enc = null;
    SboxCryptor dec = null;
    String line;
    while ((line = br.readLine()) != null) {
      if (line.isEmpty()) continue;
      String[] parts = line.split(" ", 3);
      if ("INIT".equals(parts[0])) {
        int keyInit = (int) Long.parseLong(parts[1], 16);
        enc = SboxCryptor.forServerDownlink(keyInit);
        dec = SboxCryptor.forClientUplink(keyInit);
        System.out.println("OK " + Integer.toHexString(enc.counter()));
      } else if ("FRAME".equals(parts[0])) {
        byte[] plain = fromHex(parts[1]);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        byte[] check = wire.clone();
        dec.decodeInPlace(check, 4, check.length - 4);
        if (!Arrays.equals(plain, check)) {
          throw new IllegalStateException("Java round-trip mismatch");
        }
        System.out.println(toHex(wire) + " " + String.format("%08x", enc.counter()));
      }
    }
  }
}
"""


def verify_sbox_tables(resources_dir: Path) -> tuple[bytes, bytes, dict]:
    enc_tbl = (resources_dir / "sbox_encode.bin").read_bytes()
    dec_tbl = (resources_dir / "sbox_decode.bin").read_bytes()
    if len(enc_tbl) != 65536 or len(dec_tbl) != 65536:
        raise ValueError(f"Expected 65536-byte S-box tables, got {len(enc_tbl)}/{len(dec_tbl)}")

    non_involutive = 0
    for row in range(256):
        base = row << 8
        for b in range(256):
            e = enc_tbl[base | b]
            if dec_tbl[base | e] != b:
                raise AssertionError(f"sbox_decode is not left-inverse at row={row} b={b}")
            d = dec_tbl[base | b]
            if enc_tbl[base | d] != b:
                raise AssertionError(f"sbox_decode is not right-inverse at row={row} b={b}")
            if enc_tbl[base | e] != b:
                non_involutive += 1

    if non_involutive == 0:
        raise AssertionError("sbox_encode.bin unexpectedly behaves as an involution")

    return enc_tbl, dec_tbl, {
        "table_bytes": 65536,
        "strict_inverse": True,
        "non_involutive_entries": non_involutive,
    }


def row_of(counter: int) -> int:
    k = counter & U32_MASK
    b1 = (k >> 8) & 0xFF
    b2 = (k >> 16) & 0xFF
    b3 = (k >> 24) & 0xFF
    return ((k & 0xFF) + 4 + ROW_TERM[b1] + ROW_TERM[b2] + ROW_TERM[b3]) & 0xFF


class PythonSboxStream:
    """Reference Python S-box stream cipher matching SboxCryptor.java."""

    def __init__(self, table: bytes, key_init: int) -> None:
        self._table = table
        self.counter = key_init & U32_MASK

    def transform(self, data: bytes | bytearray) -> bytes:
        out = bytearray(data)
        k = self.counter
        tbl = self._table
        pos = 0
        total = len(out)
        while pos < total:
            span = min(total - pos, 256 - (k & 0xFF))
            r = row_of(k)
            for j in range(span):
                out[pos + j] = tbl[(((r + j) & 0xFF) << 8) | out[pos + j]]
            pos += span
            k = (k + span) & U32_MASK
        self.counter = k
        return bytes(out)


def _extract_missing_symbols(stderr_text: str) -> list[str]:
    matches = re.findall(r"symbol:\s+(?:class|variable|method)\s+([A-Za-z0-9_$.]+)", stderr_text)
    seen: list[str] = []
    for sym in matches:
        if sym not in seen:
            seen.append(sym)
    return seen


def _build_compile_command(crypto_dir: Path, tmp_path: Path, probe_src: Path) -> list[str]:
    source_paths: list[str] = []
    for filename in GOLDEN_CRYPTO_SOURCES:
        if filename in EXCLUDED_CRYPTO_SOURCES:
            raise ValueError(f"Excluded slf4j-dependent file must not be compiled: {filename}")
        src_file = crypto_dir / filename
        if not src_file.is_file():
            raise FileNotFoundError(f"Missing required crypto source file: {src_file}")
        source_paths.append(str(src_file))
    return ["javac", "-encoding", "UTF-8", "-d", str(tmp_path), *source_paths, str(probe_src)]


def _run_javac_with_diagnostics(compile_cmd: list[str]) -> None:
    proc = subprocess.run(compile_cmd, check=False, capture_output=True, text=True)
    if proc.returncode == 0:
        return
    stderr_text = proc.stderr or ""
    if stderr_text:
        print(stderr_text, file=sys.stderr, end="" if stderr_text.endswith("\n") else "\n")
    missing = _extract_missing_symbols(stderr_text)
    hint = (
        f" Missing symbols: {', '.join(missing)}. Check for new slf4j-free classes in org.jfzr.crypto "
        f"(never include {', '.join(EXCLUDED_CRYPTO_SOURCES)})."
        if missing
        else ""
    )
    raise RuntimeError(f"javac failed with exit code {proc.returncode}.{hint}")


def _parse_probe_output(
    out_lines: list[str],
    stream_specs: list[tuple[int, list[bytes]]],
) -> list[list[tuple[bytes, int]]]:
    cursor = 0
    results: list[list[tuple[bytes, int]]] = []
    for _key_init, frames in stream_specs:
        if cursor >= len(out_lines) or not out_lines[cursor].startswith("OK "):
            got = out_lines[cursor] if cursor < len(out_lines) else "<EOF>"
            raise RuntimeError(f"Unexpected GoldenProbe INIT response: {got}")
        cursor += 1
        stream_out: list[tuple[bytes, int]] = []
        for _ in frames:
            wire_hex, ctr_hex = out_lines[cursor].split(" ")
            stream_out.append((bytes.fromhex(wire_hex), int(ctr_hex, 16)))
            cursor += 1
        results.append(stream_out)
    return results


def encrypt_streams_with_java(
    repo_root: Path,
    stream_specs: list[tuple[int, list[bytes]]],
) -> list[list[tuple[bytes, int]]]:
    """Compile the 5 slf4j-free crypto sources in a temp dir and return Java-encrypted frames."""
    crypto_dir = repo_root / "server-source/src/main/java/org/jfzr/crypto"
    res_dir = repo_root / "server-source/src/main/resources"
    with tempfile.TemporaryDirectory(prefix="kritika_l101_golden_") as tmp:
        tmp_path = Path(tmp)
        probe_src = tmp_path / "GoldenProbe.java"
        probe_src.write_text(GOLDEN_PROBE_JAVA, encoding="utf-8")
        compile_cmd = _build_compile_command(crypto_dir, tmp_path, probe_src)
        _run_javac_with_diagnostics(compile_cmd)

        stdin_lines: list[str] = []
        for key_init, frames in stream_specs:
            stdin_lines.append(f"INIT {key_init & U32_MASK:08x}")
            stdin_lines.extend(f"FRAME {frame.hex()}" for frame in frames)

        proc = subprocess.run(
            ["java", "-cp", f"{tmp_path}:{res_dir}", "GoldenProbe"],
            input="\n".join(stdin_lines) + "\n",
            check=False,
            capture_output=True,
            text=True,
        )
        if proc.returncode != 0:
            if proc.stderr:
                print(proc.stderr, file=sys.stderr, end="" if proc.stderr.endswith("\n") else "\n")
            raise RuntimeError(f"GoldenProbe java execution failed with exit code {proc.returncode}")
    out_lines = [ln.strip() for ln in proc.stdout.splitlines() if ln.strip()]
    return _parse_probe_output(out_lines, stream_specs)


def load_opcodes_csv(csv_path: Path) -> dict:
    by_dir: dict[str, dict[int, str]] = {"C2S": {}, "S2C": {}, "ANY": {}}
    by_dir_lists: dict[tuple[str, int], list[str]] = defaultdict(list)
    by_op_dirs: dict[int, set[str]] = defaultdict(set)
    rows: list[tuple[int, str, str]] = []
    unique_names: set[str] = set()
    with csv_path.open("r", encoding="utf-8") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            parts = [p.strip() for p in line.split(",", 4)]
            code = int(parts[0], 0)
            name = parts[1]
            direction = parts[2].upper() if len(parts) > 2 else "ANY"
            rows.append((code, direction, name))
            unique_names.add(name)
            by_dir_lists[(direction, code)].append(name)
            by_op_dirs[code].add(direction)
            bucket = by_dir.get(direction, by_dir["ANY"])
            bucket[code] = f"{bucket[code]} | {name}" if code in bucket else name
            by_dir["ANY"].setdefault(code, name)

    cross_dir = sorted(code for code, dirs in by_op_dirs.items() if len(dirs) > 1)
    same_dir = sorted(
        (direction, code, names)
        for (direction, code), names in by_dir_lists.items()
        if len(names) > 1
    )
    return {
        "by_dir": by_dir,
        "rows": rows,
        "total_rows": len(rows),
        "s2c_rows": sum(1 for _, d, _ in rows if d == "S2C"),
        "c2s_rows": sum(1 for _, d, _ in rows if d == "C2S"),
        "unique_names": len(unique_names),
        "unique_ids": len(by_op_dirs),
        "cross_dir_collisions": len(cross_dir),
        "same_dir_collisions": len(same_dir),
        "total_collision_groups": len(cross_dir) + len(same_dir),
        "cross_dir_opcodes": cross_dir,
        "same_dir_entries": same_dir,
    }


def verify_opcodes_catalog(opcode_info: dict) -> dict:
    checks = [
        ("total_rows", 1614),
        ("s2c_rows", 911),
        ("c2s_rows", 703),
        ("unique_ids", 1596),
        ("cross_dir_collisions", 8),
        ("same_dir_collisions", 10),
        ("total_collision_groups", 18),
    ]
    for field, expected in checks:
        if opcode_info[field] != expected:
            raise AssertionError(f"opcodes.csv {field}: expected {expected}, got {opcode_info[field]}")

    by_dir = opcode_info["by_dir"]
    for code, direction, name in opcode_info["rows"]:
        bucket_val = by_dir.get(direction, by_dir["ANY"]).get(code, "")
        if name not in bucket_val.split(" | "):
            raise AssertionError(f"opcodes.csv lookup miss for ({direction}, 0x{code:04X})={name}")
    if lookup_opcode_name(by_dir, "S2C", OP_WHOAREYOU) != "WhoAreYou":
        raise AssertionError("Builtin WhoAreYou (0x945D) override mismatch")
    if lookup_opcode_name(by_dir, "C2S", OP_HEARTBEAT) != "Heartbeat":
        raise AssertionError("Builtin Heartbeat (0x0237) override mismatch")
    for code in opcode_info["cross_dir_opcodes"]:
        if by_dir["C2S"][code] == by_dir["S2C"][code]:
            raise AssertionError(f"Cross-direction opcode 0x{code:04X} did not disambiguate")
    for direction, code, names in opcode_info["same_dir_entries"]:
        aliases = by_dir[direction][code].split(" | ")
        if aliases != names:
            raise AssertionError(f"Same-direction collision mismatch at {direction}:0x{code:04X}")

    return {
        "total_rows": opcode_info["total_rows"],
        "s2c_rows": opcode_info["s2c_rows"],
        "c2s_rows": opcode_info["c2s_rows"],
        "unique_names": opcode_info["unique_names"],
        "unique_ids": opcode_info["unique_ids"],
        "cross_dir_collisions": opcode_info["cross_dir_collisions"],
        "same_dir_collisions": opcode_info["same_dir_collisions"],
        "total_collision_groups": opcode_info["total_collision_groups"],
    }


def lookup_opcode_name(opcodes_by_dir: dict, direction: str, opcode: int) -> str:
    if opcode == OP_WHOAREYOU:
        return "WhoAreYou"
    if opcode == OP_HEARTBEAT:
        return "Heartbeat"
    bucket = opcodes_by_dir.get(direction, {})
    if opcode in bucket:
        return bucket[opcode]
    return opcodes_by_dir["ANY"].get(opcode, f"UNKNOWN_0x{opcode:04X}")


def build_frame(stream_hash: int, opcode: int, body: bytes) -> bytes:
    total_len = 6 + len(body)
    return struct.pack("<HHH", total_len, stream_hash, opcode) + body


def build_who_are_you(gst: int, enc_key: int, dec_key: int) -> bytes:
    body = struct.pack(
        "<IIIHQH",
        gst,
        enc_key & U32_MASK,
        dec_key & U32_MASK,
        63730,
        4915326323185448665,
        70,
    )
    return build_frame(HASH_NETSTREAM, OP_WHOAREYOU, body)


def benchmark_python_sbox(dec_tbl: bytes, bench_frames: int) -> dict:
    sample = bytes([0x5A]) * 32
    stream = PythonSboxStream(dec_tbl, DEFAULT_KEY_INIT)
    t0 = time.perf_counter()
    for _ in range(bench_frames):
        stream.transform(sample)
    elapsed = max(time.perf_counter() - t0, 1e-9)
    return {
        "bench_frames": bench_frames,
        "elapsed_sec": round(elapsed, 4),
        "frames_per_sec": round(bench_frames / elapsed, 2),
        "final_counter": f"0x{stream.counter:08X}",
    }


def inspect_container_py(stream_hash: int, plain_frame: bytes, direction: str, opcodes_by_dir: dict) -> dict:
    opcode = struct.unpack_from("<H", plain_frame, 4)[0]
    info = {
        "container": "NETSTREAM",
        "opcode": opcode,
        "opcode_name": lookup_opcode_name(opcodes_by_dir, direction, opcode),
        "inner_opcode": None,
        "lzma_props": None,
    }
    if stream_hash == HASH_ADDITIONAL:
        info["container"] = "ADDITIONAL"
        return info
    if stream_hash != HASH_COMPRESSED:
        return info
    if opcode == OP_HEARTBEAT:
        info["container"] = "COMPRESSED_HEARTBEAT"
        return info
    for off in range(6, len(plain_frame) - 3):
        if plain_frame[off] == 0xE0 and plain_frame[off + 1] == 0x55:
            info["container"] = "COMPRESSED_EMBEDDED_NETSTREAM"
            info["inner_opcode"] = struct.unpack_from("<H", plain_frame, off + 2)[0]
            return info
    if len(plain_frame) >= 11 and plain_frame[6] < 225:
        info["container"] = "COMPRESSED_LZMA"
        info["lzma_props"] = plain_frame[6:11].hex()
        return info
    info["container"] = "COMPRESSED_RAW"
    return info
