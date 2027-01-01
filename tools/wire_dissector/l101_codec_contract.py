# 【模块职责】L101 校准版 Python 参考分类器与 Java 服务端 FrameCodec/RawLzmaCodec/SboxCryptor 等价性桥接。
# 【上游入口与下游输出】由 l101_test_codec_limits.py 调用，只读 server-source Java 源码与 app/lib 依赖。
# 【线程模型与不变量】所有临时 Java 编译产物严格隔离在 tempfile.TemporaryDirectory()，零修改仓库源码。
# 【安全修改指南】同步调整 0x73DE 解包、MAX_FRAME_U16 或 LZMA 字典上限后，运行 l101_test_codec_limits.py 回归。

from __future__ import annotations

import json
from pathlib import Path
import struct
import subprocess
import tempfile

from java_golden import (
    HASH_ADDITIONAL,
    HASH_COMPRESSED,
    HASH_NETSTREAM,
    OP_HEARTBEAT,
    U32_MASK,
    build_frame,
    lookup_opcode_name,
)

HEADER_LEN = 6
MAX_FRAME_U16 = 65535
LZMA_MAX_PROPS_BYTE = 224
LZMA_MIN_DICT_SIZE = 4096
LZMA_MAX_DICT_SIZE = 4 * 1024 * 1024

JAVA_ORACLE_SRC = r"""
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RawLzmaCodec;

public final class L101CodecOracle {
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
      String cmd = parts[0];
      if ("INIT".equals(cmd)) {
        int keyInit = (int) Long.parseLong(parts[1], 16);
        enc = SboxCryptor.forServerDownlink(keyInit);
        dec = SboxCryptor.forClientUplink(keyInit);
        System.out.println("OK " + Integer.toHexString(enc.counter()));
      } else if ("FRAME".equals(cmd)) {
        byte[] plain = fromHex(parts[1]);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        byte[] check = wire.clone();
        dec.decodeInPlace(check, 4, check.length - 4);
        if (!Arrays.equals(plain, check)) {
          throw new IllegalStateException("Java SboxCryptor round-trip mismatch");
        }
        System.out.println(toHex(wire) + " " + String.format("%08x", enc.counter()));
      } else if ("UNWRAP".equals(cmd)) {
        Packet pkt = FrameCodec.unwrapContainer(fromHex(parts[1]));
        if (pkt == null) {
          System.out.println("NULL");
        } else {
          System.out.println("PACKET " + pkt.opcode() + " " + toHex(pkt.body()));
        }
      } else if ("LZMA_PROPS".equals(cmd)) {
        try {
          RawLzmaCodec.Properties props = RawLzmaCodec.Properties.decode(fromHex(parts[1]));
          System.out.println("OK " + props.lc() + " " + props.lp() + " " + props.pb() + " " + props.dictionarySize());
        } catch (IllegalArgumentException ex) {
          System.out.println("ERR " + ex.getMessage());
        }
      } else if ("VALIDATE".equals(cmd)) {
        byte[] buf = fromHex(parts[1]);
        FrameCodec.Verdict v = FrameCodec.validate(buf, buf.length);
        System.out.println(v.reject().name());
      } else if ("CONSTANTS".equals(cmd)) {
        System.out.println("MAX_FRAME_U16=" + FrameCodec.MAX_FRAME_U16);
      }
    }
  }
}
"""


def validate_frame_length_py(total_len: int) -> tuple[bool, str | None]:
    if total_len < HEADER_LEN:
        return False, "LEN_TOO_SMALL"
    if total_len > MAX_FRAME_U16:
        return False, "LEN_TOO_LARGE"
    return True, None


def build_embedded_netstream_frame(outer_opcode: int, inner_opcode: int, inner_body: bytes) -> bytes:
    """Build a 0x73DE frame embedding a strict 0x55E0 NetStream frame at offset 6."""
    inner_frame = build_frame(HASH_NETSTREAM, inner_opcode, inner_body)
    return build_frame(HASH_COMPRESSED, outer_opcode, inner_frame)


def unwrap_embedded_netstream_py(plain_frame: bytes) -> dict | None:
    """Mirror FrameCodec.unwrapContainer(byte[]) exactly."""
    total_len = len(plain_frame)
    if total_len < HEADER_LEN * 2 or total_len > MAX_FRAME_U16:
        return None
    outer_len, outer_hash, outer_opcode = struct.unpack_from("<HHH", plain_frame, 0)
    if outer_len != total_len or outer_hash != HASH_COMPRESSED or outer_opcode == OP_HEARTBEAT:
        return None
    inner_len, inner_hash, inner_opcode = struct.unpack_from("<HHH", plain_frame, HEADER_LEN)
    if inner_len < HEADER_LEN or inner_hash != HASH_NETSTREAM:
        return None
    if HEADER_LEN + inner_len != total_len:
        return None
    return {
        "inner_total_len": inner_len,
        "inner_opcode": inner_opcode,
        "inner_payload": plain_frame[HEADER_LEN * 2 :],
    }


def inspect_lzma_header_py(plain_frame: bytes) -> tuple[dict | None, str | None, int | None]:
    """Lightweight 5-byte LZMA properties validation aligned with RawLzmaCodec.Properties."""
    if len(plain_frame) < HEADER_LEN + 5:
        return None, None, None
    props_byte = plain_frame[HEADER_LEN]
    if props_byte > LZMA_MAX_PROPS_BYTE:
        return None, None, None
    lc = props_byte % 9
    lp = (props_byte // 9) % 5
    pb = props_byte // 45
    if lc + lp > 4 or pb > 4:
        return None, None, None
    dict_size = struct.unpack_from("<I", plain_frame, HEADER_LEN + 1)[0]
    if dict_size > LZMA_MAX_DICT_SIZE:
        return None, "LZMA_DICT_EXCEEDS_LIMIT", dict_size
    if dict_size < LZMA_MIN_DICT_SIZE:
        return None, "LZMA_DICT_TOO_SMALL", dict_size
    return (
        {
            "props_hex": plain_frame[HEADER_LEN : HEADER_LEN + 5].hex(),
            "lc": lc,
            "lp": lp,
            "pb": pb,
            "dict_size": dict_size,
        },
        None,
        dict_size,
    )


def _inspect_compressed_py(plain_frame: bytes, info: dict) -> dict:
    if info["opcode"] == OP_HEARTBEAT:
        info["container"] = "COMPRESSED_HEARTBEAT"
        return info
    unwrapped = unwrap_embedded_netstream_py(plain_frame)
    if unwrapped is not None:
        info["container"] = "COMPRESSED_EMBEDDED_NETSTREAM"
        info["inner_opcode"] = unwrapped["inner_opcode"]
        info["inner_payload"] = unwrapped["inner_payload"].hex()
        return info
    lzma, lzma_err, dict_size = inspect_lzma_header_py(plain_frame)
    if lzma is not None:
        info["container"] = "COMPRESSED_LZMA"
        info["lzma_props"] = lzma["props_hex"]
        info["lzma_dict_size"] = lzma["dict_size"]
        return info
    if lzma_err is not None:
        info["container"] = "COMPRESSED_LZMA_ANOMALY"
        info["codec_anomaly"] = lzma_err
        info["lzma_dict_size"] = dict_size
        return info
    info["container"] = "COMPRESSED_RAW"
    return info


def inspect_container_l101(
    stream_hash: int, plain_frame: bytes, direction: str, opcodes_by_dir: dict,
) -> dict:
    ok_len, len_err = validate_frame_length_py(len(plain_frame))
    if not ok_len:
        return {
            "container": "INVALID_FRAME_LENGTH",
            "opcode": 0,
            "opcode_name": "INVALID",
            "inner_opcode": None,
            "inner_payload": None,
            "lzma_props": None,
            "lzma_dict_size": None,
            "codec_anomaly": len_err,
        }
    opcode = struct.unpack_from("<H", plain_frame, 4)[0]
    info = {
        "container": "NETSTREAM",
        "opcode": opcode,
        "opcode_name": lookup_opcode_name(opcodes_by_dir, direction, opcode),
        "inner_opcode": None,
        "inner_payload": None,
        "lzma_props": None,
        "lzma_dict_size": None,
        "codec_anomaly": None,
    }
    if stream_hash == HASH_ADDITIONAL:
        info["container"] = "ADDITIONAL"
        return info
    if stream_hash == HASH_COMPRESSED:
        return _inspect_compressed_py(plain_frame, info)
    return info


def run_java_oracle(repo_root: Path, commands: list[str]) -> list[str]:
    """Compile L101CodecOracle against server-source in a temp dir and run commands."""
    src_root = repo_root / "server-source/src/main/java"
    res_dir = repo_root / "server-source/src/main/resources"
    lib_glob = str(repo_root / "app/lib/*")
    with tempfile.TemporaryDirectory(prefix="l101_java_oracle_") as tmp:
        tmp_path = Path(tmp)
        oracle_src = tmp_path / "L101CodecOracle.java"
        oracle_src.write_text(JAVA_ORACLE_SRC, encoding="utf-8")
        compile_cmd = [
            "javac",
            "--release", "21",
            "-encoding", "UTF-8",
            "-sourcepath", str(src_root),
            "-cp", lib_glob,
            "-d", str(tmp_path),
            str(oracle_src),
        ]
        subprocess.run(compile_cmd, check=True, capture_output=True, text=True)
        run_cmd = ["java", "-cp", f"{tmp_path}:{res_dir}:{lib_glob}", "L101CodecOracle"]
        proc = subprocess.run(
            run_cmd,
            input="\n".join(commands) + "\n",
            check=True,
            capture_output=True,
            text=True,
        )
    return [ln.strip() for ln in proc.stdout.splitlines() if ln.strip()]


def encrypt_streams_with_java_l101(
    repo_root: Path,
    stream_specs: list[tuple[int, list[bytes]]],
) -> list[list[tuple[bytes, int]]]:
    cmds: list[str] = []
    for key_init, frames in stream_specs:
        cmds.append(f"INIT {key_init & U32_MASK:08x}")
        cmds.extend(f"FRAME {frame.hex()}" for frame in frames)
    out_lines = run_java_oracle(repo_root, cmds)
    cursor = 0
    results: list[list[tuple[bytes, int]]] = []
    for _key_init, frames in stream_specs:
        if not out_lines[cursor].startswith("OK "):
            raise RuntimeError(f"Unexpected Java oracle INIT response: {out_lines[cursor]}")
        cursor += 1
        stream_out: list[tuple[bytes, int]] = []
        for _ in frames:
            wire_hex, ctr_hex = out_lines[cursor].split(" ")
            stream_out.append((bytes.fromhex(wire_hex), int(ctr_hex, 16)))
            cursor += 1
        results.append(stream_out)
    return results
