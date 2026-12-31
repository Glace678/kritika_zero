#!/usr/bin/env python3
"""Self-test suite for L103 C2S wire-protocol diff auditor.

【模块职责】构造 12 类人为注入的线协议缺陷合成样本与 54 个合法负样本，验证审计器 100% 召回率与 <= 2% 误报率。
【上游入口与下游输出】通过 python3 -m unittest tools/protocol_auditor/test_l103_c2s_wire_diff_pr1381.py 运行，验证 CLI、JSON/Markdown 报告与退出码。
【线程模型与不变量】每个用例使用独立临时目录，纯 Python 3 标准库实现，不修改仓库任何文件。
【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_c2s_wire_diff_pr1381.py
"""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_wire_diff_pr1381 as auditor  # noqa: E402


def _write_file(root: Path, rel: str, content: str) -> None:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _base_clean_repo(root: Path) -> None:
    """Populate a minimal clean synthetic repo with zero defects."""
    op_accept = auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept")
    op_complete = auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Complete")
    op_reply = auditor.compute_opcode("Apple::Protocol::FromServer::QuestSystem::AcceptResult")
    _write_file(
        root,
        "server-source/src/main/resources/opcodes.csv",
        (
            "# opcode,name,direction,status,note\n"
            f"0x{op_accept:04X},Apple::Protocol::ToServer::QuestSystem::Accept,C2S,formula-verified,ok\n"
            f"0x{op_complete:04X},Apple::Protocol::ToServer::QuestSystem::Complete,C2S,formula-verified,ok\n"
            f"0x{op_reply:04X},Apple::Protocol::FromServer::QuestSystem::AcceptResult,S2C,formula-verified,ok\n"
        ),
    )
    _write_file(
        root,
        "server-source/src/main/resources/p12_wire_schemas.tsv",
        (
            "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec\n"
            f"{op_accept}\t{op_reply}\t1\tQuestSystem\tAccept\tAcceptResult\treply\t0x0100\t0x0200\tResult|i32|0|0\n"
        ),
    )
    _write_file(
        root,
        "server-source/src/main/java/org/jfzr/protocol/OpcodeRegistry.java",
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


def _build_12_injected_defects() -> list[tuple[str, str, dict[str, str]]]:
    """Return (defect_class, expected_severity, extra_files_map) for all 12 classes."""
    op_accept = auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept")
    op_reply = auditor.compute_opcode("Apple::Protocol::FromServer::QuestSystem::AcceptResult")
    # Real C2S-vs-C2S collision pair from IG5 hash16(md5(...)) -> 0x06D8
    col_a = "Apple::Protocol::ToServer::EventSystem::RequestPlayingAttendRoulette"
    col_b = "Apple::Protocol::ToServer::FriendSystem::BestFriendRequestCancel"
    col_op = auditor.compute_opcode(col_a)
    assert col_op == auditor.compute_opcode(col_b)

    return [
        # 1. 公式漂移
        (
            "FORMULA_DRIFT",
            "P0",
            {
                "server-source/src/main/resources/opcodes.csv": (
                    "# opcode,name,direction,status,note\n"
                    f"0x{(op_accept ^ 0x00FF):04X},Apple::Protocol::ToServer::QuestSystem::Accept,C2S,formula-verified,drifted\n"
                ),
                "server-source/src/main/resources/p12_wire_schemas.tsv": "",
            },
        ),
        # 2. P12 C2S 错号
        (
            "P12_C2S_OPCODE_DRIFT",
            "P0",
            {
                "server-source/src/main/resources/p12_wire_schemas.tsv": (
                    "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec\n"
                    f"{(op_accept ^ 0x0001)}\t{op_reply}\t1\tQuestSystem\tAccept\tAcceptResult\treply\t0x0100\t0x0200\tResult|i32|0|0\n"
                ),
            },
        ),
        # 3. 幽灵 C2S
        (
            "GHOST_C2S_OPCODE",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/protocol/ClientUplinkTable.java": """package org.jfzr.protocol;
public final class ClientUplinkTable {
  private static void put(int op, int disp, String name, String note) {}
  static {
    put(0xBEEF, 1, "ToServer::GhostSystem::PhantomAction", "not in opcodes.csv");
  }
}
""",
            },
        ),
        # 4. C2S-vs-C2S 未隔离冲突
        (
            "UNISOLATED_C2S_COLLISION",
            "P1",
            {
                "server-source/src/main/resources/opcodes.csv": (
                    "# opcode,name,direction,status,note\n"
                    f"0x{col_op:04X},{col_a},C2S,formula-verified,collision_a\n"
                    f"0x{col_op:04X},{col_b},C2S,formula-verified,collision_b\n"
                ),
                "server-source/src/main/resources/p12_wire_schemas.tsv": "",
                "server-source/src/main/java/org/jfzr/protocol/OpcodeRegistry.java": """package org.jfzr.protocol;
import java.util.TreeMap;
import java.util.Map;
public final class OpcodeRegistry {
  private final Map<Integer, String> byId = new TreeMap<>();
  public void register(int id, String name) {
    byId.put(id, name);
  }
}
""",
            },
        ),
        # 5. 大端 ByteBuffer 误读
        (
            "BIG_ENDIAN_BYTEBUFFER_READ",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticBigEndianDecoder.java": """package org.jfzr.feature;
import java.nio.ByteBuffer;
public final class SyntheticBigEndianDecoder {
  static int decodeBadHeader(byte[] body) {
    return ByteBuffer.wrap(body).getInt();
  }
}
""",
            },
        ),
        # 6. i8/i16/i32 符号扩展丢失
        (
            "SIGNED_EXTENSION_LOSS",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/protocol/SyntheticSignedLossCodec.java": """package org.jfzr.protocol;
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
        # 7. 数组计数位宽冲突
        (
            "ARRAY_COUNT_WIDTH_CONFLICT",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticArrayCountConflict.java": """package org.jfzr.feature;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.PacketReader;
public final class SyntheticArrayCountConflict {
  static List<Long> decodeIds(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int itemCount = reader.u16();
    if (itemCount > 100 || itemCount * 4 > reader.remaining()) {
      throw new IllegalArgumentException("bad count");
    }
    List<Long> out = new ArrayList<>(itemCount);
    for (int i = 0; i < itemCount; i++) {
      out.add(reader.u32());
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("tail");
    }
    return out;
  }
}
""",
            },
        ),
        # 8. UTF-16LE 缺 NUL 校验
        (
            "WIDE_STRING_MISSING_NUL_CHECK",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticMissingNulWideString.java": """package org.jfzr.feature;
import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.PacketReader;
public final class SyntheticMissingNulWideString {
  static String decodeWideNoNul(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("truncated");
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
""",
            },
        ),
        # 9. 宽字符截断静默吞错
        (
            "WIDE_STRING_TRUNCATION_SILENT_SWALLOW",
            "P1",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticSwallowWideString.java": """package org.jfzr.feature;
import java.nio.charset.StandardCharsets;
public final class SyntheticSwallowWideString {
  private static int readU16(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      throw new IllegalArgumentException("oob");
    }
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }
  static String tryReadWide(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    if (body[offset + 2 + codeUnits * 2 - 2] != 0 || body[offset + 2 + codeUnits * 2 - 1] != 0) {
      throw new IllegalArgumentException("Unterminated");
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
""",
            },
        ),
        # 10. readIntAt 无边界检查
        (
            "UNBOUNDED_READ_INT_AT",
            "P0",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticUnboundedReadInt.java": """package org.jfzr.feature;
public final class SyntheticUnboundedReadInt {
  static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }
}
""",
            },
        ),
        # 11. 无界 u32 集合 OOM 预分配
        (
            "UNBOUNDED_U32_OOM_PREALLOC",
            "P0",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticOomPrealloc.java": """package org.jfzr.feature;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.PacketReader;
public final class SyntheticOomPrealloc {
  static List<Long> decodeHugeList(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = (int) reader.u32();
    List<Long> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      items.add(reader.u32());
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("tail");
    }
    return items;
  }
}
""",
            },
        ),
        # 12. 未消费尾字节
        (
            "UNREAD_TAIL_BYTES",
            "P2",
            {
                "server-source/src/main/java/org/jfzr/feature/SyntheticUnreadTail.java": """package org.jfzr.feature;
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


def _build_negative_samples(count: int = 54) -> list[tuple[str, dict[str, str]]]:
    """Build >= 50 diverse legitimate negative samples expected to produce 0 findings."""
    samples: list[tuple[str, dict[str, str]]] = []
    patterns = [
        # 0: Clean PacketReader with remaining() == 0 check
        lambda idx: (
            f"neg_clean_packet_reader_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanReader{idx}.java": f"""package org.jfzr.feature;
import org.jfzr.protocol.PacketReader;
public final class CleanReader{idx} {{
  static long decode(byte[] body) {{
    PacketReader reader = new PacketReader(body);
    long v = reader.u32();
    if (reader.remaining() != 0) {{
      throw new IllegalArgumentException("extra bytes");
    }}
    return v;
  }}
}}
"""
            },
        ),
        # 1: Clean ByteBuffer with LITTLE_ENDIAN
        lambda idx: (
            f"neg_little_endian_bb_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanLittleEndian{idx}.java": f"""package org.jfzr.feature;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
public final class CleanLittleEndian{idx} {{
  static int decode(byte[] body) {{
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }}
}}
"""
            },
        ),
        # 2: Clean CharsetDecoder.decode(ByteBuffer.wrap(...))
        lambda idx: (
            f"neg_charset_bb_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanCharset{idx}.java": f"""package org.jfzr.feature;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
public final class CleanCharset{idx} {{
  static String decodeUtf16(byte[] raw) throws Exception {{
    return StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
  }}
}}
"""
            },
        ),
        # 3: Clean sign-extended i8/i16/i32
        lambda idx: (
            f"neg_signed_cast_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/protocol/CleanSigned{idx}.java": f"""package org.jfzr.protocol;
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
            },
        ),
        # 4: Clean u32 array count with upper-bound guard & remaining() check
        lambda idx: (
            f"neg_bounded_u32_array_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanArray{idx}.java": f"""package org.jfzr.feature;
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
    for (int i = 0; i < count; i++) {{
      out.add(reader.u32());
    }}
    if (reader.remaining() != 0) {{
      throw new IllegalArgumentException("unread tail");
    }}
    return out;
  }}
}}
"""
            },
        ),
        # 5: Clean UTF-16LE wide string with NUL check & fail-closed throw
        lambda idx: (
            f"neg_clean_wstring_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanWideString{idx}.java": f"""package org.jfzr.feature;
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
            },
        ),
        # 6: Clean bounds-checked readIntAt
        lambda idx: (
            f"neg_bounded_read_int_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanReadInt{idx}.java": f"""package org.jfzr.feature;
public final class CleanReadInt{idx} {{
  static int readIntAt(byte[] body, int offset) {{
    if (body == null || offset < 0 || offset + 4 > body.length) {{
      throw new IllegalArgumentException("oob");
    }}
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }}
}}
"""
            },
        ),
        # 7: Clean ByteBuffer variable with .order(ByteOrder.LITTLE_ENDIAN)
        lambda idx: (
            f"neg_var_le_bb_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanVarBB{idx}.java": f"""package org.jfzr.feature;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
public final class CleanVarBB{idx} {{
  static long decode(byte[] body) {{
    ByteBuffer buf = ByteBuffer.wrap(body);
    buf.order(ByteOrder.LITTLE_ENDIAN);
    return buf.getLong();
  }}
}}
"""
            },
        ),
        # 8: Clean PacketReader with .rest() consumption
        lambda idx: (
            f"neg_rest_reader_{idx}",
            {
                f"server-source/src/main/java/org/jfzr/feature/CleanRest{idx}.java": f"""package org.jfzr.feature;
import org.jfzr.protocol.PacketReader;
public final class CleanRest{idx} {{
  static byte[] decode(byte[] body) {{
    PacketReader reader = new PacketReader(body);
    reader.u32();
    return reader.rest();
  }}
}}
"""
            },
        ),
    ]
    for i in range(count):
        samples.append(patterns[i % len(patterns)](i))
    return samples


class TestL103C2SWireDiff(unittest.TestCase):
    def test_formula_matches_known_opcodes(self) -> None:
        self.assertEqual(
            auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::GiveUp"),
            0x008D,
        )
        self.assertEqual(
            auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Complete"),
            0x0138,
        )
        self.assertEqual(
            auditor.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept"),
            0x04B2,
        )

    def test_12_synthetic_defect_classes_100_percent_recall(self) -> None:
        defects = _build_12_injected_defects()
        self.assertEqual(len(defects), 12)
        detected_count = 0

        for defect_class, expected_sev, overrides in defects:
            with self.subTest(defect_class=defect_class):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    _base_clean_repo(root)
                    for rel, content in overrides.items():
                        _write_file(root, rel, content)
                    report = auditor.L103C2SWireAuditor(root).run()
                    matched = [f for f in report["findings"] if f["defect_class"] == defect_class]
                    self.assertGreaterEqual(
                        len(matched),
                        1,
                        f"Expected to detect {defect_class}, got {report['findings']}",
                    )
                    self.assertEqual(matched[0]["severity"], expected_sev)
                    # minimal_repro_hex must be valid non-empty hex
                    bytes.fromhex(matched[0]["minimal_repro_hex"])
                    self.assertTrue(len(matched[0]["minimal_repro_hex"]) >= 2)
                    detected_count += 1

        recall = detected_count / len(defects)
        self.assertEqual(recall, 1.0, f"Recall must be 100%, got {recall:.2%}")

    def test_negative_samples_false_positive_rate_under_2_percent(self) -> None:
        negatives = _build_negative_samples(54)
        self.assertGreaterEqual(len(negatives), 50)
        false_positives: list[tuple[str, list[dict]]] = []

        for name, overrides in negatives:
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                _base_clean_repo(root)
                for rel, content in overrides.items():
                    _write_file(root, rel, content)
                report = auditor.L103C2SWireAuditor(root).run()
                if report["findings"]:
                    false_positives.append((name, report["findings"]))

        fpr = len(false_positives) / len(negatives)
        self.assertLessEqual(
            fpr,
            0.02,
            f"False positive rate {fpr:.2%} exceeds 2% threshold: {false_positives[:3]}",
        )

    def test_cli_outputs_json_markdown_and_fail_on_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _base_clean_repo(root)
            _write_file(
                root,
                "server-source/src/main/java/org/jfzr/feature/BadReader.java",
                """package org.jfzr.feature;
import org.jfzr.protocol.PacketReader;
public final class BadReader {
  static long decode(byte[] body) {
    PacketReader reader = new PacketReader(body);
    return reader.u32();
  }
}
""",
            )
            json_out = root / "out" / "report.json"
            md_out = root / "out" / "report.md"

            # P2 finding should pass --fail-on P0 and --fail-on P1, fail --fail-on P2
            rc_p0 = auditor.main(
                ["--repo", str(root), "--json-out", str(json_out), "--md-out", str(md_out), "--fail-on", "P0"]
            )
            self.assertEqual(rc_p0, 0)
            rc_p1 = auditor.main(["--repo", str(root), "--fail-on", "P1"])
            self.assertEqual(rc_p1, 0)
            rc_p2 = auditor.main(["--repo", str(root), "--fail-on", "P2"])
            self.assertEqual(rc_p2, 1)

            data = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertIn("summary", data)
            self.assertIn("metrics", data)
            self.assertIn("findings", data)
            self.assertEqual(data["summary"]["by_severity"]["P2"], 1)
            self.assertEqual(data["findings"][0]["defect_class"], "UNREAD_TAIL_BYTES")
            self.assertTrue(data["findings"][0]["minimal_repro_hex"])

            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("# L103 C2S Wire-Protocol Diff Audit Report", md_text)
            self.assertIn("UNREAD_TAIL_BYTES", md_text)
            self.assertIn("01000000deadbeef", md_text)


if __name__ == "__main__":
    unittest.main()
