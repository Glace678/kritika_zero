# 【模块职责】L103 v2 高精度线协议规则回归测试，验证写入/BOM/HMAC 零误报、正样本召回与 0x729D 跨方向遮蔽检出。
# 【上游入口与下游输出】通过 python3 -m unittest 驱动，调用 l103_wire_rules_v2.py 对合成临时仓与现仓源码执行只读审计断言。
# 【线程模型与不变量】纯 Python 3 标准库 unittest，仅在独立临时目录写合成样本，绝不修改仓库源码或资源文件。
# 【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_wire_rules_v2.py

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_wire_rules_v2 as v2  # noqa: E402


def _write(root: Path, rel: str, content: str) -> None:
    target = root / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")


def _seed_collision_repo(root: Path) -> None:
    """Create a synthetic repo reproducing 0x729D cross-direction collision masking."""
    files = {
        "server-source/src/main/resources/opcodes.csv": (
            "# opcode,name,direction,status,note\n"
            "0x410E,Apple::Protocol::ToServer::TradeSystem::PutGold,C2S,formula-verified,ok\n"
            "0x729D,Apple::Protocol::FromServer::TradeSystem::PutGold,S2C,formula-verified,ok\n"
            "0x729D,Apple::Protocol::ToServer::ActionSystem::SetSkillInfiniteMode,C2S,formula-verified,ok\n"
        ),
        "server-source/src/main/resources/p12_wire_schemas.tsv": (
            "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode\tserialize_va\tonpacket_va\tfield_spec\n"
            "16654\t29341\t3\tTradeSystem\tPutGold\tPutGold\treply\t0x01\t0x02\tResult|i32|0|0\n"
        ),
        "server-source/src/main/java/org/jfzr/redteam/guards/L067_TradeBilateralSyncGuard.java": (
            "package org.jfzr.redteam.guards;\n"
            "public final class L067_TradeBilateralSyncGuard {\n"
            "  public static final int S2C_TRADE_PUT_GOLD = 29341;\n}\n"
        ),
        "server-source/src/main/java/org/jfzr/protocol/ClientUplinkTable.java": (
            "package org.jfzr.protocol;\npublic final class ClientUplinkTable {\n"
            '  static { put(0x729D, 0, "ToServer::ActionSystem::SetSkillInfiniteMode"); }\n'
            "  private static void put(int op, int d, String n) {}\n}\n"
        ),
        "server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java": (
            "package org.jfzr.handler;\npublic final class OpcodeCatalog {\n"
            "  static final int OP_INFINITE = 0x729D;\n}\n"
        ),
    }
    for rel, content in files.items():
        _write(root, rel, content)


class TestUnboundedReadRuleV2(unittest.TestCase):
    """Verify UNBOUNDED_READ_INT_AT excludes writes/formatters/guards and catches real reads."""

    def test_repo_known_nine_plus_write_and_format_negatives(self) -> None:
        excluded_sites = {
            ("server-source/src/main/java/org/jfzr/expansion/l015/L015SafeAppearanceCodec.java", 171),
            ("server-source/src/main/java/org/jfzr/expansion/l015/L015SafeAppearanceCodec.java", 176),
            ("server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java", 544),
            ("server-source/src/main/java/org/jfzr/net/ConnectionQuota.java", 301),
            ("server-source/src/main/java/org/jfzr/protocol/RoleTextFields.java", 174),
            ("server-source/src/main/java/org/jfzr/protocol/RoleTextFields.java", 245),
            ("server-source/src/main/java/org/jfzr/protocol/RoleTextFields.java", 279),
            ("server-source/src/main/java/org/jfzr/protocol/RoleTextFields.java", 284),
            ("server-source/src/main/java/org/jfzr/redteam/guards/L095_AoiFanoutBudgetGuard.java", 395),
            ("server-source/src/main/java/org/jfzr/redteam/guards/L095_AoiFanoutBudgetGuard.java", 400),
        }
        files = sorted({rel for rel, _ in excluded_sites})
        found_sites = set()
        for rel in files:
            text = (REPO_ROOT / rel).read_text(encoding="utf-8")
            for finding in v2.scan_unbounded_read_int_at(rel, text):
                found_sites.add((finding.file, finding.line))
        self.assertEqual(set(), found_sites & excluded_sites)

    def test_guarded_helpers_in_repo_are_not_flagged(self) -> None:
        for rel in (
            "server-source/src/main/java/org/jfzr/protocol/CashProductCodec.java",
            "server-source/src/main/java/org/jfzr/util/Hex.java",
        ):
            text = (REPO_ROOT / rel).read_text(encoding="utf-8")
            self.assertEqual([], v2.scan_unbounded_read_int_at(rel, text))

    def test_statement_level_read_write_role_and_positive_detection(self) -> None:
        java_src = """
package org.jfzr.protocol;
public final class MixedCodec {
  static void putLe32(byte[] buf, int off, int v) {
    buf[off] = (byte) (v & 0xFF);
    buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
    buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
    buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
  }

  static int patchAndInspectUnsafe(byte[] buf, int off) {
    buf[off + 1] = 0x11;
    return (buf[off] & 0xFF) | ((buf[off + 2] & 0xFF) << 8);
  }

  static int patchAndInspectSafe(byte[] buf, int off) {
    if (buf == null || off < 0 || off + 3 > buf.length) {
      throw new IllegalArgumentException("short");
    }
    buf[off + 1] = 0x11;
    return (buf[off] & 0xFF) | ((buf[off + 2] & 0xFF) << 8);
  }

  static int readIntAt(byte[] body, int off) {
    return (body[off] & 0xFF) | ((body[off + 1] & 0xFF) << 8);
  }
}
"""
        findings = v2.scan_unbounded_read_int_at(
            "server-source/src/main/java/org/jfzr/protocol/MixedCodec.java", java_src
        )
        symbols = [f.symbol for f in findings]
        self.assertEqual(["patchAndInspectUnsafe", "readIntAt"], symbols)
        self.assertTrue(all(f.severity == "P0" for f in findings))


class TestBigEndianByteBufferRuleV2(unittest.TestCase):
    """Verify BIG_ENDIAN_BYTEBUFFER_READ excludes BOM/HMAC/RNG and catches wire reads."""

    def test_repo_five_bom_and_hmac_negatives_are_zero(self) -> None:
        negatives = (
            "server-source/src/main/java/org/jfzr/expansion/l024/L024SafeExplorationCatalogScanner.java",
            "server-source/src/main/java/org/jfzr/feature/zenith/ExplorationEffectCatalogService.java",
            "server-source/src/main/java/org/jfzr/redteam/guards/L065_SalvageVaultGuard_PR1173.java",
            "server-source/src/main/java/org/jfzr/redteam/guards/L073_AutoBattleFairnessGuard.java",
            "server-source/src/main/java/org/jfzr/redteam/guards/L078_RebateLedgerParityGuard.java",
        )
        for rel in negatives:
            text = (REPO_ROOT / rel).read_text(encoding="utf-8")
            self.assertEqual([], v2.scan_big_endian_bytebuffer(rel, text), msg=rel)

    def test_wire_big_endian_positive_and_little_endian_negative(self) -> None:
        java_src = """
package org.jfzr.protocol;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
public final class SampleWireDecoder {
  public int decodeChainedBad(byte[] body) {
    return ByteBuffer.wrap(body).getInt();
  }

  public short decodeVarBad(byte[] payload) {
    ByteBuffer bb = ByteBuffer.wrap(payload);
    return bb.getShort();
  }

  public int decodeGood(byte[] body) {
    return ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }
}
"""
        findings = v2.scan_big_endian_bytebuffer(
            "server-source/src/main/java/org/jfzr/protocol/SampleWireDecoder.java", java_src
        )
        symbols = [f.symbol for f in findings]
        self.assertEqual(["decodeChainedBad", "decodeVarBad"], symbols)
        self.assertTrue(all(f.severity == "P1" for f in findings))


class TestGhostDirectionIsolationV2(unittest.TestCase):
    """Verify direction-isolated C2S ghost detection catches 0x729D without duplex FP."""

    def test_0x729d_detected_despite_guard_s2c_const_and_p12_s2c_column(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _seed_collision_repo(root)
            findings = v2.scan_ghost_c2s_opcodes(root)
            ghost_ops = [f.opcode for f in findings]
            self.assertEqual([0x729D], ghost_ops)
            self.assertEqual(
                "Apple::Protocol::ToServer::ActionSystem::SetSkillInfiniteMode",
                findings[0].symbol,
            )

    def test_s2c_constant_in_business_router_still_reports_ghost(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _seed_collision_repo(root)
            _write(
                root,
                "server-source/src/main/java/org/jfzr/handler/TradeRouter.java",
                (
                    "package org.jfzr.handler;\n"
                    "public final class TradeRouter {\n"
                    "  public static final int S2C_TRADE_PUT_GOLD = 29341;\n"
                    "  public static final int OP_S2C_PUT_GOLD = 0x729D;\n"
                    "}\n"
                ),
            )
            findings = v2.scan_ghost_c2s_opcodes(root)
            self.assertEqual([0x729D], [f.opcode for f in findings])

    def test_duplex_router_with_case_or_register_c2s_is_not_ghost(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _seed_collision_repo(root)
            _write(
                root,
                "server-source/src/main/java/org/jfzr/handler/DuplexRouter.java",
                (
                    "package org.jfzr.handler;\n"
                    "public final class DuplexRouter {\n"
                    "  public static final int S2C_TRADE_PUT_GOLD = 29341;\n"
                    "  public void dispatch(int opcode) {\n"
                    "    switch (opcode) {\n"
                    "      case 0x729D -> handleInfinite();\n"
                    "      default -> {}\n"
                    "    }\n"
                    "  }\n"
                    "  private void handleInfinite() {}\n"
                    "}\n"
                ),
            )
            self.assertEqual([], v2.scan_ghost_c2s_opcodes(root))


class TestLiveRepoAuditV2(unittest.TestCase):
    """End-to-end verification on the live repository."""

    def test_live_repo_fp_rate_and_0x729d_detection(self) -> None:
        report = v2.audit_repository(REPO_ROOT)
        by_class = report["summary"]["by_defect_class"]
        self.assertEqual(0, by_class[v2.RULE_BIG_ENDIAN_BB])
        self.assertIn("0x729D", report["ghost_c2s_opcodes"])

        ghost_729d = [
            f
            for f in report["findings"]
            if f["defect_class"] == v2.RULE_GHOST_C2S and f["opcode"] == 0x729D
        ]
        self.assertEqual(1, len(ghost_729d))
        self.assertIn("SetSkillInfiniteMode", ghost_729d[0]["symbol"])

        unbounded_findings = [
            f for f in report["findings"] if f["defect_class"] == v2.RULE_UNBOUNDED_READ
        ]
        write_or_format_fps = [
            f
            for f in unbounded_findings
            if f["symbol"].lower().startswith(("write", "encode", "format"))
        ]
        total = max(1, report["summary"]["total_findings"])
        fp_rate = (len(write_or_format_fps) + by_class[v2.RULE_BIG_ENDIAN_BB]) / total
        self.assertLessEqual(fp_rate, 0.02)

    def test_cli_json_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _seed_collision_repo(root)
            out_json = root / "out" / "report.json"
            exit_code = v2.main(["--repo", str(root), "--json-out", str(out_json)])
            self.assertEqual(0, exit_code)
            payload = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(["0x729D"], payload["ghost_c2s_opcodes"])


if __name__ == "__main__":
    unittest.main()
