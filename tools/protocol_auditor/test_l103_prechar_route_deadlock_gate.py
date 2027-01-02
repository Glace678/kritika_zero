# 【模块职责】验证 L103 登录前 C2S 二进制路由跨层门禁冲突审计器的召回率、零误报、兼容性与复现帧编码。
# 【上游入口与下游输出】纯标准库 unittest 调用 l103_prechar_route_deadlock_gate.py 对合成临时目录与真实仓库只读回归验证。
# 【线程模型与不变量】所有合成样本均在 tempfile.TemporaryDirectory 隔离执行，不修改任何存量源码，不硬编码任何行号。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest -v tools/protocol_auditor/test_l103_prechar_route_deadlock_gate.py。

from __future__ import annotations

import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_prechar_route_deadlock_gate as gate  # noqa: E402

EXPECTED_EIGHT_OPCODES = {
    0x22E7,
    0x3B22,
    0x6995,
    0x85BE,
    0x9E2C,
    0xD30B,
    0x3E07,
    0xE411,
}

SPLIT_CATALOG_JAVA = """
package org.jfzr.handler;
public final class OpcodeCatalog {
  static final int OP_CREATE_SECOND_PWD = 0x22E7;
  static final int OP_DELETE_SECOND_PWD_RESET = 0x3B22;
  static final int OP_RESET_SECOND_PWD = 0x6995;
  static final int OP_CHANGE_SECOND_PWD = 0x85BE;
  static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  static final int OP_DELETE_SECOND_PWD = 0xD30B;
  static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  static final int OP_SORT_SELECT_SLOT = 0xE411;

  static boolean isPreCharacterSecondPassword(int opcode) {
    return switch (opcode) {
      case OP_CREATE_SECOND_PWD, OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD, OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD, OP_DELETE_SECOND_PWD -> true;
      default -> false;
    };
  }

  static boolean isPreCharacterSelectSlot(int opcode) {
    return opcode == OP_SWAP_SELECT_SLOT || opcode == OP_SORT_SELECT_SLOT;
  }

  public static boolean isPreCharacterBinaryAllowed(int opcode) {
    return isPreCharacterSecondPassword(opcode) || isPreCharacterSelectSlot(opcode);
  }
}
"""

INLINED_CATALOG_JAVA = """
package org.jfzr.handler;
public final class OpcodeCatalog {
  static final int OP_CREATE_SECOND_PWD = 0x22E7;
  static final int OP_DELETE_SECOND_PWD_RESET = 0x3B22;
  static final int OP_RESET_SECOND_PWD = 0x6995;
  static final int OP_CHANGE_SECOND_PWD = 0x85BE;
  static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  static final int OP_DELETE_SECOND_PWD = 0xD30B;
  static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  static final int OP_SORT_SELECT_SLOT = 0xE411;

  public static boolean isPreCharacterBinaryAllowed(int opcode) {
    return switch (opcode) {
      case OP_CREATE_SECOND_PWD, OP_DELETE_SECOND_PWD_RESET, OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD, OP_AUTH_SECOND_PWD, OP_DELETE_SECOND_PWD,
          OP_SWAP_SELECT_SLOT, OP_SORT_SELECT_SLOT -> true;
      default -> false;
    };
  }
}
"""

FEATURE_ROUTER_JAVA = """
package org.jfzr.handler;
final class FeatureCommandRouter {
  static void binaryRequest(GameHandler game, Session session, Packet packet) {
    boolean allowPreCharacterBinary =
        OpcodeCatalog.isPreCharacterBinaryAllowed(packet.opcode())
            && session.accountId() > 0L;
    if (session.characterId() <= 0 && !allowPreCharacterBinary) {
      return;
    }
    P12WaveRouter.tryHandle(game.ctx, session, packet);
  }
}
"""

SELECT_SLOT_SVC_JAVA = """
package org.jfzr.feature;
final class ActorSelectSlotService {
  static Packet accountBusinessPacket(Session session, Packet packet) {
    require(session != null && session.accountId() > 0L, "missing account");
    require(session.characterId() <= 0, "character already selected");
    return packet;
  }
}
"""

P12_DEADLOCK_JAVA = """
package org.jfzr.feature;
public final class P12WaveRouter {
  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (!isEnabled()
        || clientSession == null
        || clientSession.characterId() <= 0) {
      return false;
    }
    return true;
  }

  private static boolean dispatchInternal(GameContext context, Session clientSession, Packet packet) {
    if (routeSchema == null || clientSession.characterId() <= 0) {
      return false;
    }
    return true;
  }
}
"""

P12_PARTIAL_FIX_JAVA = """
package org.jfzr.feature;
public final class P12WaveRouter {
  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    boolean allowPreChar =
        OpcodeCatalog.isPreCharacterBinaryAllowed(packet.opcode()) && clientSession.accountId() > 0L;
    if (!isEnabled()
        || (clientSession.characterId() <= 0 && !allowPreChar)) {
      return false;
    }
    return true;
  }

  private static boolean dispatchInternal(GameContext context, Session clientSession, Packet packet) {
    if (routeSchema == null || clientSession.characterId() <= 0) {
      return false;
    }
    return true;
  }
}
"""

P12_FIXED_JAVA = """
package org.jfzr.feature;
public final class P12WaveRouter {
  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    boolean allowPreChar =
        OpcodeCatalog.isPreCharacterBinaryAllowed(packet.opcode()) && clientSession.accountId() > 0L;
    if (!isEnabled()
        || (clientSession.characterId() <= 0 && !allowPreChar)) {
      return false;
    }
    return true;
  }

  private static boolean dispatchInternal(GameContext context, Session clientSession, Packet packet) {
    if (routeSchema == null
        || (clientSession.characterId() <= 0
            && !OpcodeCatalog.isPreCharacterBinaryAllowed(packet.opcode()))) {
      return false;
    }
    return true;
  }
}
"""


def _write_fixture_repo(
    root: Path,
    catalog_java: str,
    p12_java: str,
    feature_router_java: str = FEATURE_ROUTER_JAVA,
    select_slot_java: str = SELECT_SLOT_SVC_JAVA,
) -> None:
    files = {
        gate.REL_OPCODE_CATALOG: catalog_java,
        gate.REL_FEATURE_ROUTER: feature_router_java,
        gate.REL_P12_ROUTER: p12_java,
        gate.REL_SELECT_SLOT_SVC: select_slot_java,
    }
    for rel_path, content in files.items():
        full_path = root / rel_path
        full_path.parent.mkdir(parents=True, exist_ok=True)
        full_path.write_text(content, encoding="utf-8")


class PreCharRouteDeadlockGateTests(unittest.TestCase):
    def test_positive_unconditional_reject_triggers_p0_and_strict_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_fixture_repo(root, SPLIT_CATALOG_JAVA, P12_DEADLOCK_JAVA)
            report = gate.run_audit(root)
            self.assertEqual(report["status"], "FAIL")
            self.assertEqual(report["severity"], "P0")
            self.assertEqual(report["summary"]["whitelisted_prechar_opcodes"], 8)
            self.assertEqual(report["summary"]["deadlocked_opcodes"], 8)
            self.assertEqual(report["summary"]["full_state_deadlock_count"], 2)
            self.assertEqual(report["summary"]["silent_drop_count"], 6)

            found_ops = {item["opcode"] for item in report["findings"]}
            self.assertEqual(found_ops, EXPECTED_EIGHT_OPCODES)
            by_op = {item["opcode"]: item for item in report["findings"]}
            self.assertEqual(by_op[0x3E07]["conflict_type"], "FULL_STATE_DEADLOCK")
            self.assertEqual(by_op[0xE411]["conflict_type"], "FULL_STATE_DEADLOCK")
            self.assertEqual(by_op[0x9E2C]["conflict_type"], "PRE_CHAR_SILENT_DROP")

            json_out = root / "out.json"
            md_out = root / "out.md"
            rc = gate.main([
                "--repo-root", str(root),
                "--json-out", str(json_out),
                "--md-out", str(md_out),
                "--strict",
            ])
            self.assertEqual(rc, 1)
            self.assertEqual(json.loads(json_out.read_text(encoding="utf-8"))["status"], "FAIL")
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("0x3E07", md_text)
            self.assertIn("0x9E2C", md_text)

    def test_negative_fixed_exemption_passes_with_zero_false_positives(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_fixture_repo(root, SPLIT_CATALOG_JAVA, P12_FIXED_JAVA)
            report = gate.run_audit(root)
            self.assertEqual(report["status"], "PASS")
            self.assertEqual(report["severity"], "NONE")
            self.assertEqual(report["summary"]["deadlocked_opcodes"], 0)
            self.assertEqual(report["findings"], [])

            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                rc = gate.main(["--repo-root", str(root), "--strict"])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads(buf.getvalue())["status"], "PASS")

    def test_partial_fix_flags_only_unexempted_dispatch_internal(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_fixture_repo(root, SPLIT_CATALOG_JAVA, P12_PARTIAL_FIX_JAVA)
            report = gate.run_audit(root)
            self.assertEqual(report["status"], "FAIL")
            self.assertEqual(report["summary"]["deadlocked_opcodes"], 8)
            for item in report["findings"]:
                self.assertEqual(item["blocked_by"], ["P12WaveRouter.dispatchInternal"])

    def test_inlined_opcode_catalog_allowlist_supported(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_fixture_repo(root, INLINED_CATALOG_JAVA, P12_DEADLOCK_JAVA)
            report = gate.run_audit(root)
            self.assertEqual(report["status"], "FAIL")
            self.assertEqual({f["opcode"] for f in report["findings"]}, EXPECTED_EIGHT_OPCODES)
            by_op = {f["opcode"]: f for f in report["findings"]}
            self.assertEqual(by_op[0x3E07]["category"], "select_slot")
            self.assertEqual(by_op[0xE411]["category"], "select_slot")

    def test_parse_failure_raises_explicit_error_and_nonzero_exit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            broken_catalog = "package org.jfzr.handler; final class OpcodeCatalog {}\n"
            _write_fixture_repo(root, broken_catalog, P12_FIXED_JAVA)
            with self.assertRaises(gate.AuditParseError):
                gate.run_audit(root)

            stderr_buf = io.StringIO()
            with contextlib.redirect_stderr(stderr_buf):
                rc = gate.main(["--repo-root", str(root)])
            self.assertEqual(rc, 2)
            self.assertIn("isPreCharacterBinaryAllowed", stderr_buf.getvalue())

    def test_minimal_repro_frames_and_native_crc16_contract(self) -> None:
        self.assertEqual(gate.build_minimal_header_hex(0x3E07), "06 00 E0 55 07 3E")
        self.assertEqual(gate.build_minimal_header_hex(0x9E2C), "06 00 E0 55 2C 9E")

        for opcode in sorted(EXPECTED_EIGHT_OPCODES):
            frame_bytes = bytes.fromhex(gate.build_native_envelope_frame_hex(opcode))
            total_len = int.from_bytes(frame_bytes[0:2], "little")
            stream_hash = int.from_bytes(frame_bytes[2:4], "little")
            wire_op = int.from_bytes(frame_bytes[4:6], "little")
            self.assertEqual(total_len, len(frame_bytes))
            self.assertEqual(stream_hash, 0x55E0)
            self.assertEqual(wire_op, opcode)

            body = frame_bytes[6:]
            self.assertGreaterEqual(len(body), 3)
            expected_crc = gate.compute_native_envelope_crc16(opcode, body[:-2])
            received_crc = int.from_bytes(body[-2:], "big")
            self.assertEqual(received_crc, expected_crc)

    def test_real_repo_readonly_regression_without_hardcoded_lines(self) -> None:
        report = gate.run_audit(REPO_ROOT)
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual(report["severity"], "P0")
        self.assertEqual(report["summary"]["whitelisted_prechar_opcodes"], 8)
        self.assertEqual(report["summary"]["deadlocked_opcodes"], 8)
        self.assertEqual(report["summary"]["full_state_deadlock_count"], 2)
        self.assertEqual(report["summary"]["silent_drop_count"], 6)

        found_ops = {item["opcode"] for item in report["findings"]}
        self.assertEqual(found_ops, EXPECTED_EIGHT_OPCODES)
        self.assertTrue(report["upstream"]["allows_prechar_character_id"])
        self.assertTrue(report["upstream"]["delegates_to_p12_wave_router"])
        self.assertTrue(report["downstream"]["tryHandle"]["unconditional_reject"])
        self.assertTrue(report["downstream"]["dispatchInternal"]["unconditional_reject"])
        self.assertTrue(report["downstream"]["actorSelectSlotService"]["requires_pre_character"])
        self.assertGreater(len(report["downstream"]["tryHandle"]["guard_lines"]), 0)
        self.assertGreater(len(report["downstream"]["dispatchInternal"]["guard_lines"]), 0)


if __name__ == "__main__":
    unittest.main()
