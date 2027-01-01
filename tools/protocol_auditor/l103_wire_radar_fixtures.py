#!/usr/bin/env python3
"""Synthetic fixture builders for L103 wire radar unittest suite.

【模块职责】构造 12 类合成 C2S 线协议缺陷正样本与 >= 50 个合法负样本夹具，彻底解耦单测与现仓行号快照。
【上游入口与下游输出】供 test_l103_wire_radar_cli.py 调用，在独立临时目录中生成可复现的最小合成仓库。
【线程模型与不变量】纯 Python 3 标准库实现，仅写入调用方提供的临时目录，绝不修改真实仓库文件。
【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_wire_radar_cli.py
"""

from __future__ import annotations

from pathlib import Path
import sys

AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_wire_radar_cli as radar  # noqa: E402

CSV_PATH = "server-source/src/main/resources/opcodes.csv"
TSV_PATH = "server-source/src/main/resources/p12_wire_schemas.tsv"
TSV_HEADER = "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec\n"
FEATURE_DIR = "server-source/src/main/java/org/jfzr/feature"
PROTOCOL_DIR = "server-source/src/main/java/org/jfzr/protocol"


def write_fixture_file(root: Path, rel: str, content: str) -> None:
    """Write a UTF-8 file relative to a temporary synthetic repository root."""
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def create_clean_base_repo(root: Path) -> None:
    """Populate a minimal valid repository with zero wire-protocol defects."""
    op_accept = radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept")
    op_complete = radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Complete")
    op_reply = radar.compute_opcode("Apple::Protocol::FromServer::QuestSystem::AcceptResult")
    write_fixture_file(
        root,
        CSV_PATH,
        "# opcode,name,direction,status,note\n"
        f"0x{op_accept:04X},Apple::Protocol::ToServer::QuestSystem::Accept,C2S,formula-verified,ok\n"
        f"0x{op_complete:04X},Apple::Protocol::ToServer::QuestSystem::Complete,C2S,formula-verified,ok\n"
        f"0x{op_reply:04X},Apple::Protocol::FromServer::QuestSystem::AcceptResult,S2C,formula-verified,ok\n",
    )
    write_fixture_file(
        root,
        TSV_PATH,
        f"{TSV_HEADER}{op_accept}\t{op_reply}\t1\tQuestSystem\tAccept\tAcceptResult\treply\t0x0100\t0x0200\tResult|i32|0|0\n",
    )
    write_fixture_file(
        root,
        f"{PROTOCOL_DIR}/OpcodeRegistry.java",
        """package org.jfzr.protocol;
import java.util.HashMap;
import java.util.Map;
public final class OpcodeRegistry {
  private final Map<Integer, String> c2sById = new HashMap<>();
  private final Map<Integer, String> s2cById = new HashMap<>();
  public void register(boolean isC2s, int id, String name) {
    (isC2s ? c2sById : s2cById).put(id, name);
  }
}
""",
    )


def _defect_formula_and_p12() -> list[tuple[str, str, dict[str, str]]]:
    op_accept = radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept")
    op_reply = radar.compute_opcode("Apple::Protocol::FromServer::QuestSystem::AcceptResult")
    return [
        (
            "FORMULA_DRIFT",
            "P0",
            {
                CSV_PATH: "# opcode,name,direction,status,note\n"
                f"0x{(op_accept ^ 0x00FF):04X},Apple::Protocol::ToServer::QuestSystem::Accept,C2S,formula-verified,drifted\n",
                TSV_PATH: "",
            },
        ),
        (
            "P12_C2S_OPCODE_DRIFT",
            "P0",
            {
                TSV_PATH: f"{TSV_HEADER}{(op_accept ^ 0x0001)}\t{op_reply}\t1\tQuestSystem\tAccept\tAcceptResult\treply\t0x0100\t0x0200\tResult|i32|0|0\n",
            },
        ),
    ]


def _defect_ghost_and_collision() -> list[tuple[str, str, dict[str, str]]]:
    col_a = "Apple::Protocol::ToServer::EventSystem::RequestPlayingAttendRoulette"
    col_b = "Apple::Protocol::ToServer::FriendSystem::BestFriendRequestCancel"
    col_op = radar.compute_opcode(col_a)
    if col_op != radar.compute_opcode(col_b):
        raise AssertionError("Expected canonical C2S collision pair to share opcode")
    return [
        (
            "GHOST_C2S_OPCODE",
            "P1",
            {
                f"{PROTOCOL_DIR}/ClientUplinkTable.java": """package org.jfzr.protocol;
public final class ClientUplinkTable {
  private static void put(int op, int disp, String name, String note) {}
  static { put(0xBEEF, 1, "ToServer::GhostSystem::PhantomAction", "not in opcodes.csv"); }
}
""",
            },
        ),
        (
            "UNISOLATED_C2S_COLLISION",
            "P1",
            {
                CSV_PATH: "# opcode,name,direction,status,note\n"
                f"0x{col_op:04X},{col_a},C2S,formula-verified,collision_a\n"
                f"0x{col_op:04X},{col_b},C2S,formula-verified,collision_b\n",
                TSV_PATH: "",
                f"{PROTOCOL_DIR}/OpcodeRegistry.java": """package org.jfzr.protocol;
import java.util.TreeMap;
import java.util.Map;
public final class OpcodeRegistry {
  private final Map<Integer, String> byId = new TreeMap<>();
  public void register(int id, String name) { byId.put(id, name); }
}
""",
            },
        ),
    ]


def _defect_endian_and_sign() -> list[tuple[str, str, dict[str, str]]]:
    return [
        (
            "BIG_ENDIAN_BYTEBUFFER_READ",
            "P1",
            {
                f"{FEATURE_DIR}/SyntheticBigEndianDecoder.java": """package org.jfzr.feature;
import java.nio.ByteBuffer;
public final class SyntheticBigEndianDecoder {
  static int decodeBadHeader(byte[] body) { return ByteBuffer.wrap(body).getInt(); }
}
""",
            },
        ),
        (
            "SIGNED_EXTENSION_LOSS",
            "P1",
            {
                f"{PROTOCOL_DIR}/SyntheticSignedLossCodec.java": """package org.jfzr.protocol;
public final class SyntheticSignedLossCodec {
  static Object decodeScalar(PacketReader reader, String type) {
    return switch (type) {
      case "i8" -> reader.u8();
      case "i16" -> reader.u16();
      case "i32" -> reader.u32();
      default -> 0;
    };
  }
}
""",
            },
        ),
    ]


def _defect_array_and_wstrings() -> list[tuple[str, str, dict[str, str]]]:
    return [
        (
            "ARRAY_COUNT_WIDTH_CONFLICT",
            "P1",
            {
                f"{FEATURE_DIR}/SyntheticArrayCountConflict.java": """package org.jfzr.feature;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.PacketReader;
public final class SyntheticArrayCountConflict {
  static List<Long> decodeIds(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int itemCount = reader.u16();
    if (itemCount > 100 || itemCount * 4 > reader.remaining()) { throw new IllegalArgumentException("bad"); }
    List<Long> out = new ArrayList<>(itemCount);
    for (int i = 0; i < itemCount; i++) { out.add(reader.u32()); }
    if (reader.remaining() != 0) { throw new IllegalArgumentException("tail"); }
    return out;
  }
}
""",
            },
        ),
        (
            "WIDE_STRING_MISSING_NUL_CHECK",
            "P1",
            {
                f"{FEATURE_DIR}/SyntheticMissingNulWideString.java": """package org.jfzr.feature;
import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;
public final class SyntheticMissingNulWideString {
  static String decodeWideNoNul(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) { throw new IllegalArgumentException("trunc"); }
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
""",
            },
        ),
    ]


def _defect_wstring_swallow_and_bounds() -> list[tuple[str, str, dict[str, str]]]:
    return [
        (
            "WIDE_STRING_TRUNCATION_SILENT_SWALLOW",
            "P1",
            {
                f"{FEATURE_DIR}/SyntheticSwallowWideString.java": """package org.jfzr.feature;
import java.nio.charset.StandardCharsets;
public final class SyntheticSwallowWideString {
  private static int readU16(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) { throw new IllegalArgumentException("oob"); }
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }
  static String tryReadWide(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) { return ""; }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) { return ""; }
    if (body[offset + 2 + codeUnits * 2 - 2] != 0 || body[offset + 2 + codeUnits * 2 - 1] != 0) {
      throw new IllegalArgumentException("Unterminated");
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
""",
            },
        ),
        (
            "UNBOUNDED_READ_INT_AT",
            "P0",
            {
                f"{FEATURE_DIR}/SyntheticUnboundedReadInt.java": """package org.jfzr.feature;
public final class SyntheticUnboundedReadInt {
  static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16) | ((body[offset + 3] & 0xFF) << 24);
  }
}
""",
            },
        ),
    ]


def _defect_oom_and_tail() -> list[tuple[str, str, dict[str, str]]]:
    return [
        (
            "UNBOUNDED_U32_OOM_PREALLOC",
            "P0",
            {
                f"{FEATURE_DIR}/SyntheticOomPrealloc.java": """package org.jfzr.feature;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.PacketReader;
public final class SyntheticOomPrealloc {
  static List<Long> decodeHugeList(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = (int) reader.u32();
    List<Long> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) { items.add(reader.u32()); }
    if (reader.remaining() != 0) { throw new IllegalArgumentException("tail"); }
    return items;
  }
}
""",
            },
        ),
        (
            "UNREAD_TAIL_BYTES",
            "P2",
            {
                f"{FEATURE_DIR}/SyntheticUnreadTail.java": """package org.jfzr.feature;
import org.jfzr.protocol.PacketReader;
public final class SyntheticUnreadTail {
  static long decodeSingleId(byte[] body) {
    PacketReader reader = new PacketReader(body);
    return reader.u32();
  }
}
""",
            },
        ),
    ]


def build_12_defect_fixtures() -> list[tuple[str, str, dict[str, str]]]:
    """Return synthetic (defect_class, expected_severity, files) tuples for all 12 classes."""
    return (
        _defect_formula_and_p12()
        + _defect_ghost_and_collision()
        + _defect_endian_and_sign()
        + _defect_array_and_wstrings()
        + _defect_wstring_swallow_and_bounds()
        + _defect_oom_and_tail()
    )


def _neg_clean_reader(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.feature;
import org.jfzr.protocol.PacketReader;
public final class CleanReader{idx} {{
  static long decode(byte[] body) {{
    PacketReader reader = new PacketReader(body);
    long v = reader.u32();
    if (reader.remaining() != 0) {{ throw new IllegalArgumentException("extra"); }}
    return v;
  }}
}}
"""
    return f"neg_clean_packet_reader_{idx}", {f"{FEATURE_DIR}/CleanReader{idx}.java": code}


def _neg_little_endian_bb(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.feature;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
public final class CleanLittleEndian{idx} {{
  static int decode(byte[] body) {{
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }}
}}
"""
    return f"neg_little_endian_bb_{idx}", {f"{FEATURE_DIR}/CleanLittleEndian{idx}.java": code}


def _neg_signed_cast(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.protocol;
public final class CleanSigned{idx} {{
  static Object decodeScalar(PacketReader reader, String type) {{
    return switch (type) {{
      case "i8" -> (byte) reader.u8();
      case "i16" -> (short) reader.u16();
      case "i32" -> (int) reader.u32();
      default -> 0;
    }};
  }}
}}
"""
    return f"neg_signed_cast_{idx}", {f"{PROTOCOL_DIR}/CleanSigned{idx}.java": code}


def _neg_bounded_array(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.feature;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.PacketReader;
public final class CleanArray{idx} {{
  private static final int MAX_ITEMS = 1024;
  static List<Long> decodeList(byte[] body) {{
    PacketReader reader = new PacketReader(body);
    int count = (int) reader.u32();
    if (count < 0 || count > MAX_ITEMS || count * 4 > reader.remaining()) {{
      throw new IllegalArgumentException("invalid count");
    }}
    List<Long> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {{ out.add(reader.u32()); }}
    if (reader.remaining() != 0) {{ throw new IllegalArgumentException("tail"); }}
    return out;
  }}
}}
"""
    return f"neg_bounded_u32_array_{idx}", {f"{FEATURE_DIR}/CleanArray{idx}.java": code}


def _neg_clean_wstring(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.feature;
import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;
public final class CleanWideString{idx} {{
  static String readWide(PacketReader reader) {{
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {{
      throw new IllegalArgumentException("truncated");
    }}
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {{
      throw new IllegalArgumentException("Unterminated wide string");
    }}
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }}
}}
"""
    return f"neg_clean_wstring_{idx}", {f"{FEATURE_DIR}/CleanWideString{idx}.java": code}


def _neg_bounded_read_int(idx: int) -> tuple[str, dict[str, str]]:
    code = f"""package org.jfzr.feature;
public final class CleanReadInt{idx} {{
  static int readIntAt(byte[] body, int offset) {{
    if (body == null || offset < 0 || offset + 4 > body.length) {{
      throw new IllegalArgumentException("oob");
    }}
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16) | ((body[offset + 3] & 0xFF) << 24);
  }}
}}
"""
    return f"neg_bounded_read_int_{idx}", {f"{FEATURE_DIR}/CleanReadInt{idx}.java": code}


def build_negative_fixtures(count: int = 54) -> list[tuple[str, dict[str, str]]]:
    """Build >= 50 diverse clean negative fixtures expected to yield 0 findings."""
    builders = (
        _neg_clean_reader,
        _neg_little_endian_bb,
        _neg_signed_cast,
        _neg_bounded_array,
        _neg_clean_wstring,
        _neg_bounded_read_int,
    )
    return [builders[i % len(builders)](i) for i in range(count)]
