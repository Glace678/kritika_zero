# 【模块职责】验证 l103_c2s_wire_diff_pr1365.py 的 18 组实仓冲突检测、源码定位、改号核验及合成样本 100% 召回。
# 【上游入口与下游输出】通过 unittest 调用 l103_c2s_wire_diff_pr1365.py 接口与 CLI，输出断言结果。
# 【线程模型与不变量】所有合成测试均使用 TemporaryDirectory 隔离，绝不修改任何仓库源文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest discover -s tools/protocol_auditor -p "l103_*_test.py" -v。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_wire_diff_pr1365 as auditor  # noqa: E402


class L103OpcodeCollisionAuditTest(unittest.TestCase):
    def test_real_repository_detects_all_18_collisions_and_p1_defects(self) -> None:
        report = auditor.run_audit(
            opcodes_csv=REPO_ROOT / auditor.DEFAULT_OPCODES_REL,
            opcode_registry=REPO_ROOT / auditor.DEFAULT_REGISTRY_REL,
            p12_codec=REPO_ROOT / auditor.DEFAULT_P12_CODEC_REL,
            p12_schemas=REPO_ROOT / auditor.DEFAULT_P12_SCHEMAS_REL,
            phase9_wire=REPO_ROOT / auditor.DEFAULT_PHASE9_WIRE_REL,
        )
        col = report["collisions"]
        self.assertEqual(col["total_collisions"], 18)
        self.assertEqual(col["by_type"]["C2S_vs_C2S"], 4)
        self.assertEqual(col["by_type"]["C2S_vs_S2C"], 8)
        self.assertEqual(col["by_type"]["S2C_vs_S2C"], 6)

        c2s_ops = [g["opcode_hex"] for g in col["groups"] if g["collision_type"] == "C2S_vs_C2S"]
        self.assertEqual(c2s_ops, ["0x06D8", "0x4498", "0xC843", "0xD41F"])

        reg = report["opcode_registry"]
        self.assertEqual(reg["source_location"], "OpcodeRegistry.java:L63-90")
        self.assertFalse(reg["consumes_direction_field"])
        self.assertFalse(reg["has_direction_isolated_map"])
        self.assertTrue(reg["has_single_table_by_id_put"])
        self.assertIn("P1_UNISOLATED_OPCODE_COLLISION", report["p1_defects"])

        wire = report["c2s_wire_verification"]
        self.assertEqual(wire["p12_route_table_location"], "P12BinaryWireCodec.java:L48")
        self.assertEqual(wire["phase9_wire_table_location"], "Phase9Wire.java:L22")
        self.assertIn("P1_C2S_COLLISION_MANUAL_REMAP", report["p1_defects"])

        remaps = {
            item["short_name"]: (item["canonical_opcode_hex"], item["wired_opcode_hex"])
            for grp in wire["c2s_collision_checks"]
            for item in grp["entries"]
            if item["status"] == "manual_remap"
        }
        self.assertEqual(
            remaps,
            {
                "BestFriendRequestCancel": ("0x06D8", "0x65EF"),
                "UseSoulStone": ("0x4498", "0x4496"),
                "ReforgeDice": ("0xC843", "0xC844"),
                "RequestVipRankList": ("0xD41F", "0x3E93"),
            },
        )

    def test_synthetic_injected_collisions_achieve_100_percent_recall(self) -> None:
        base_csv = (REPO_ROOT / auditor.DEFAULT_OPCODES_REL).read_text(encoding="utf-8")
        injected = "\n".join(
            [
                "0x1111,Apple::Protocol::ToServer::AlphaSystem::ReqOne,C2S,formula-verified,synth",
                "0x1111,Apple::Protocol::ToServer::BetaSystem::ReqTwo,C2S,formula-verified,synth",
                "0x2222,Apple::Protocol::FromServer::GammaSystem::RespOne,S2C,formula-verified,synth",
                "0x2222,Apple::Protocol::ToServer::DeltaSystem::ReqThree,C2S,formula-verified,synth",
                "0x3333,Apple::Protocol::FromServer::EpsSystem::RespA,S2C,formula-verified,synth",
                "0x3333,Apple::Protocol::FromServer::ZetaSystem::RespB,S2C,formula-verified,synth",
                "0x3333,Apple::Protocol::FromServer::EtaSystem::RespC,S2C,formula-verified,synth",
            ]
        )
        with tempfile.TemporaryDirectory() as tmp:
            csv_path = Path(tmp) / "opcodes.csv"
            csv_path.write_text(base_csv.rstrip() + "\n" + injected + "\n", encoding="utf-8")
            entries, tbd = auditor.parse_opcodes_csv(csv_path)
            col = auditor.analyze_opcode_collisions(entries, tbd)

        self.assertEqual(col["total_collisions"], 21)
        self.assertEqual(col["by_type"]["C2S_vs_C2S"], 5)
        self.assertEqual(col["by_type"]["C2S_vs_S2C"], 9)
        self.assertEqual(col["by_type"]["S2C_vs_S2C"], 7)

        by_hex = {g["opcode_hex"]: g for g in col["groups"]}
        self.assertEqual(by_hex["0x1111"]["affected_systems"], ["AlphaSystem", "BetaSystem"])
        self.assertEqual(
            by_hex["0x3333"]["overwritten_names"],
            [
                "Apple::Protocol::FromServer::EpsSystem::RespA",
                "Apple::Protocol::FromServer::ZetaSystem::RespB",
            ],
        )
        self.assertEqual(
            by_hex["0x3333"]["surviving_name"],
            "Apple::Protocol::FromServer::EtaSystem::RespC",
        )

    def test_synthetic_registry_single_table_and_comment_trick_flagged_p1(self) -> None:
        sample_collision = {"total_collisions": 1}
        unisolated_java = """
public final class OpcodeRegistry {
  private final Map<Integer, String> byId = new TreeMap<>();
  public static OpcodeRegistry parse(BufferedReader rows) {
    // fields[2] and byDirectionAndId mentioned only in comment!
    String[] fields = row.split(",", 5);
    /* byDirectionAndId.put(fields[2], id, name); */
    result.byId.put(id, name);
    return result;
  }
}
"""
        isolated_java = """
public final class OpcodeRegistry {
  private final Map<String, Map<Integer, String>> byDirectionAndId = new HashMap<>();
  public static OpcodeRegistry parse(BufferedReader rows) {
    String[] fields = row.split(",", 5);
    String direction = fields[2].trim();
    result.byDirectionAndId.computeIfAbsent(direction, k -> new TreeMap<>()).put(id, name);
    return result;
  }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            bad_path = Path(tmp) / "OpcodeRegistry.java"
            bad_path.write_text(unisolated_java, encoding="utf-8")
            bad_res = auditor.audit_opcode_registry_isolation(bad_path, sample_collision)
            self.assertFalse(bad_res["isolated"])
            self.assertFalse(bad_res["consumes_direction_field"])
            self.assertFalse(bad_res["has_direction_isolated_map"])
            self.assertTrue(bad_res["has_single_table_by_id_put"])
            self.assertEqual(bad_res["defects"], ["P1_UNISOLATED_OPCODE_COLLISION"])

            good_path = Path(tmp) / "OpcodeRegistryIsolated.java"
            good_path.write_text(isolated_java, encoding="utf-8")
            good_res = auditor.audit_opcode_registry_isolation(good_path, sample_collision)
            self.assertTrue(good_res["isolated"])
            self.assertTrue(good_res["consumes_direction_field"])
            self.assertTrue(good_res["has_direction_isolated_map"])
            self.assertFalse(good_res["has_single_table_by_id_put"])
            self.assertEqual(good_res["defects"], [])

    def test_synthetic_direct_wire_collision_and_cli_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            csv_path = tmp / "opcodes.csv"
            csv_path.write_text(
                "\n".join(
                    [
                        "0x1234,Apple::Protocol::ToServer::FooSystem::ActA,C2S,formula-verified,t",
                        "0x1234,Apple::Protocol::ToServer::BarSystem::ActB,C2S,formula-verified,t",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            reg_path = tmp / "OpcodeRegistry.java"
            reg_path.write_text(
                'class OpcodeRegistry { void p() { String[] f = r.split(",", 5); byId.put(1, "x"); } }\n',
                encoding="utf-8",
            )
            codec_path = tmp / "P12BinaryWireCodec.java"
            codec_path.write_text("class P12BinaryWireCodec { RouteSchema[] ROUTE_TABLE = null; }\n", encoding="utf-8")
            schemas_path = tmp / "p12_wire_schemas.tsv"
            schemas_path.write_text(
                "\n".join(
                    [
                        "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg",
                        "4660\t1\t1\tFooSystem\tActA\tRespA",
                        "4660\t2\t1\tBarSystem\tActB\tRespB",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            phase9_path = tmp / "Phase9Wire.java"
            phase9_path.write_text("class Phase9Wire { Shape[] BY_OPCODE = new Shape[1 << 16]; }\n", encoding="utf-8")
            json_out = tmp / "out.json"
            md_out = tmp / "out.md"

            exit_code = auditor.main(
                [
                    "--opcodes-csv", str(csv_path),
                    "--opcode-registry", str(reg_path),
                    "--p12-codec", str(codec_path),
                    "--p12-schemas", str(schemas_path),
                    "--phase9-wire", str(phase9_path),
                    "--json-out", str(json_out),
                    "--markdown-out", str(md_out),
                    "--fail-on-p1",
                ]
            )
            self.assertEqual(exit_code, 2)
            data = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertIn("P1_UNISOLATED_OPCODE_COLLISION", data["p1_defects"])
            self.assertIn("P1_C2S_WIRE_TABLE_COLLISION", data["p1_defects"])
            md = md_out.read_text(encoding="utf-8")
            self.assertIn("0x1234", md)
            self.assertIn("direct_wire_collision", md)


if __name__ == "__main__":
    unittest.main()
