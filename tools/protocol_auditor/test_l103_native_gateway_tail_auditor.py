# 【模块职责】验证 l103_native_gateway_tail_auditor.py 的原生 Schema 核验、网关契约检查与方法级尾字节检测逻辑。
# 【上游入口与下游输出】使用 Python 标准库 unittest 构造合成样本与现仓集成校验，不修改任何存量源码，不硬编码易变行号。
# 【线程模型与不变量】每个合成用例运行在独立 TemporaryDirectory 中，零外部依赖、零网络访问、可重复执行。
# 【安全修改指南（供人类与轻量 AI 阅读）】在仓库根目录执行 python3 -m unittest tools/protocol_auditor/test_l103_native_gateway_tail_auditor.py -v。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

THIS_DIR = Path(__file__).resolve().parent
REPO_ROOT = THIS_DIR.parent.parent
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))

import l103_native_gateway_tail_auditor as auditor  # noqa: E402


def _write_file(root: Path, rel: str, content: str) -> Path:
    target = root / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")
    return target


class TestNativeSchemaAudit(unittest.TestCase):
    def test_synthetic_schema_hash_drift_and_cross_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            c2s_name = "Apple::Protocol::ToServer::TestSystem::Ping"
            both_name = "Apple::Protocol::Both::TestSystem::Sync"
            s2c_name = "Apple::Protocol::FromServer::TestSystem::Pong"
            c2s_op = auditor.compute_opcode(c2s_name)
            both_op = auditor.compute_opcode(both_name)
            s2c_op = auditor.compute_opcode(s2c_name)
            drifted_c2s_op = (c2s_op + 1) & 0xFFFF

            _write_file(
                root,
                str(auditor.SCALAR_SCHEMA_REL),
                "\n".join(
                    [
                        "# opcode\tclass_name\tordinal\tfield_name\twire_type\twriter\treader",
                        f"{drifted_c2s_op}\t{c2s_name}\t0\tSeq\tu32\t1000\t2000",
                        f"{both_op}\t{both_name}\t0\tValue\ti64\t1000\t2000",
                        f"{s2c_op}\t{s2c_name}\t0\tFlag\tbool\t1000\t2000",
                    ]
                )
                + "\n",
            )
            _write_file(
                root,
                str(auditor.STRUCTURED_SCHEMA_REL),
                "\n".join(
                    [
                        '<?xml version="1.0" encoding="UTF-8"?>',
                        "<protocols>",
                        f'<protocol opcode="{drifted_c2s_op}" nativeClass="{c2s_name}" writer="1000">'
                        '<field name="SeqWrong" kind="scalar" type="i32"></field></protocol>',
                        f'<protocol opcode="{both_op}" nativeClass="{both_name}" writer="1000">'
                        '<field name="Value" kind="scalar" type="i64"></field></protocol>',
                        f'<protocol opcode="{s2c_op}" nativeClass="{s2c_name}" writer="1000">'
                        '<field name="Flag" kind="scalar" type="bool8"></field></protocol>',
                        "</protocols>",
                    ]
                )
                + "\n",
            )

            summary, findings = auditor.audit_native_schemas(root)
            self.assertEqual(summary["native_scalar_checked"], 3)
            self.assertEqual(summary["native_structured_checked"], 3)
            self.assertEqual(summary["toserver_checked"], 2)
            self.assertEqual(summary["both_checked"], 2)
            self.assertEqual(summary["fromserver_checked"], 2)
            self.assertEqual(summary["common_opcodes_checked"], 3)

            rule_ids = {f.rule_id for f in findings}
            self.assertIn("SCHEMA_HASH_DRIFT_C2S_OR_BOTH", rule_ids)
            self.assertIn("SCHEMA_CROSS_FIELD_NAME_MISMATCH", rule_ids)
            self.assertIn("SCHEMA_CROSS_FIELD_TYPE_MISMATCH", rule_ids)

            exit_code = auditor.main(["--repo-root", str(root)])
            self.assertEqual(exit_code, 1)


class TestMethodLevelTailBytes(unittest.TestCase):
    def test_same_file_strict_and_leaky_methods_isolated(self) -> None:
        java_src = """
        package org.jfzr.feature;
        import org.jfzr.protocol.PacketReader;
        public final class DualDecoder {
          public int decodeStrict(byte[] body) {
            PacketReader reader = new PacketReader(body);
            int val = (int) reader.u32();
            if (reader.remaining() != 0) {
              throw new IllegalArgumentException("trailing bytes");
            }
            return val;
          }

          public int decodeLeaky(byte[] body) {
            PacketReader reader = new PacketReader(body);
            int val = (int) reader.u32();
            return val;
          }
        }
        """
        stats, findings = auditor.scan_java_method_tail_bytes(
            "server-source/src/main/java/org/jfzr/feature/DualDecoder.java",
            java_src,
        )
        self.assertEqual(stats["methods_with_reader"], 2)
        self.assertEqual(stats["methods_with_tail_check"], 1)
        self.assertEqual(stats["methods_missing_tail_check"], 1)
        self.assertEqual(len(findings), 1)
        self.assertIn("decodeLeaky", findings[0].symbol)
        self.assertTrue(findings[0].minimal_repro_hex)

    def test_prefix_guard_only_is_flagged_while_valid_tail_checks_pass(self) -> None:
        java_src = """
        package org.jfzr.feature;
        import org.jfzr.protocol.PacketReader;
        public final class GuardMatrix {
          public int prefixGuardOnly(byte[] body) {
            PacketReader reader = new PacketReader(body);
            if (reader.remaining() < 4) {
              return -1;
            }
            int first = (int) reader.u32();
            if (reader.remaining() >= 4) {
              first += (int) reader.u32();
            }
            return first;
          }

          public int zeroCheckEq(byte[] body) {
            PacketReader reader = new PacketReader(body);
            int v = (int) reader.u32();
            if (reader.remaining() == 0) {
              return v;
            }
            throw new IllegalArgumentException("extra");
          }

          public int finishHelper(byte[] body) {
            PacketReader reader = new PacketReader(body);
            int v = (int) reader.u32();
            wire.finish();
            return v;
          }

          public int exactEnvelope(Packet packet) {
            var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
            return (int) reader.u32();
          }

          public int inlineLeaky(byte[] body) {
            return (int) new PacketReader(body).u32();
          }
        }
        """
        stats, findings = auditor.scan_java_method_tail_bytes(
            "server-source/src/main/java/org/jfzr/feature/GuardMatrix.java",
            java_src,
        )
        self.assertEqual(stats["methods_with_reader"], 5)
        self.assertEqual(stats["methods_with_tail_check"], 3)
        self.assertEqual(stats["methods_missing_tail_check"], 2)
        self.assertEqual(stats["methods_prefix_guard_only"], 1)
        flagged_symbols = {f.symbol for f in findings}
        self.assertEqual(flagged_symbols, {"prefixGuardOnly(reader)", "inlineLeaky(inline.u32)"})

    def test_core_packages_included_by_default(self) -> None:
        leaky_java = """
        package org.jfzr.{pkg};
        public final class SampleCodec {{
          public long parse(byte[] body) {{
            PacketReader reader = new PacketReader(body);
            return reader.u32();
          }}
        }}
        """
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for pkg in ("protocol", "net", "handler"):
                _write_file(
                    root,
                    f"server-source/src/main/java/org/jfzr/{pkg}/SampleCodec.java",
                    leaky_java.format(pkg=pkg),
                )
            totals, findings = auditor.audit_method_tail_bytes(root)
            self.assertEqual(totals["core_package_files_scanned"], 3)
            self.assertEqual(totals["methods_missing_tail_check"], 3)
            self.assertEqual(len(findings), 3)

    def test_baseline_ratchet_allows_known_and_blocks_new(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            baseline_path = root / "baseline.json"
            _write_file(
                root,
                "server-source/src/main/java/org/jfzr/feature/LegacyCodec.java",
                """
                package org.jfzr.feature;
                public final class LegacyCodec {
                  public long parseOld(byte[] body) {
                    PacketReader reader = new PacketReader(body);
                    return reader.u32();
                  }
                }
                """,
            )
            rc_write = auditor.main(
                ["--repo-root", str(root), "--write-baseline", str(baseline_path)]
            )
            self.assertEqual(rc_write, 0)
            rc_clean = auditor.main(
                ["--repo-root", str(root), "--baseline", str(baseline_path)]
            )
            self.assertEqual(rc_clean, 0)

            _write_file(
                root,
                "server-source/src/main/java/org/jfzr/feature/NewCodec.java",
                """
                package org.jfzr.feature;
                public final class NewCodec {
                  public long parseNew(byte[] body) {
                    PacketReader reader = new PacketReader(body);
                    return reader.u32();
                  }
                }
                """,
            )
            rc_regressed = auditor.main(
                ["--repo-root", str(root), "--baseline", str(baseline_path)]
            )
            self.assertEqual(rc_regressed, 1)


class TestGatewayContractAudit(unittest.TestCase):
    def test_gateway_big_endian_and_missing_bounds_injection(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_file(
                root,
                "server-source/src/main/java/org/jfzr/gateway/SceneOwnership.java",
                """
                package org.jfzr.gateway;
                import java.nio.ByteBuffer;
                import java.nio.ByteOrder;
                public final class SceneOwnership {
                  public static boolean matches(int expectedSerial, byte[] body) {
                    int actual = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN).getInt(4);
                    return expectedSerial == actual;
                  }
                }
                """,
            )
            summary, findings = auditor.audit_gateway(root)
            self.assertEqual(summary["gateway_files_checked"], 1)
            rule_ids = {f.rule_id for f in findings}
            self.assertIn("GATEWAY_BIG_ENDIAN", rule_ids)
            self.assertIn("GATEWAY_MISSING_LITTLE_ENDIAN", rule_ids)
            self.assertIn("GATEWAY_MISSING_BOUNDS_CHECK", rule_ids)
            self.assertIn("GATEWAY_MISSING_FALLBACK", rule_ids)

            exit_code = auditor.main(["--repo-root", str(root)])
            self.assertEqual(exit_code, 1)


class TestRealRepoIntegration(unittest.TestCase):
    def test_real_repo_metrics_and_performance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            json_out = Path(tmp) / "report.json"
            exit_code = auditor.main(
                ["--repo-root", str(REPO_ROOT), "--json-out", str(json_out)]
            )
            self.assertEqual(exit_code, 0)
            report = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(report["native_scalar_checked"], 47)
            self.assertEqual(report["native_structured_checked"], 117)
            self.assertEqual(report["toserver_entries"], 0)
            self.assertEqual(report["gateway_files_checked"], 4)
            self.assertEqual(report["schema_audit"]["cross_mismatches"], 0)
            self.assertEqual(report["gateway_audit"]["violations"], 0)
            self.assertEqual(report["blocking_count"], 0)
            self.assertGreater(report["tail_audit"]["core_package_files_scanned"], 0)
            self.assertLessEqual(report["elapsed_ms"], 5000.0)


if __name__ == "__main__":
    unittest.main()
