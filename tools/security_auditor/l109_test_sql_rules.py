# 【模块职责】验证 AC-004 SQL 注入 AST 检测器在合成靶场、范围策略、SARIF 输出与降级后端上的正确性。
# 【上游入口与下游输出】通过 python3 -m unittest 运行，校验 l109_rules_sql.py 与 l109_rules_pr1463.json 契约。
# 【线程模型与不变量】纯只读离线测试，不修改业务代码、不访问网络或真实数据库。
# 【安全修改指南】新增或调整规则边界时须同步增补正负样本断言，保持负样本严格零误报。
from __future__ import annotations

import copy
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

_THIS_DIR = Path(__file__).resolve().parent
_FIXTURES_DIR = _THIS_DIR / "l109_fixtures"
_CONFIG_PATH = _THIS_DIR / "l109_rules_pr1463.json"

if str(_THIS_DIR) not in sys.path:
    sys.path.insert(0, str(_THIS_DIR))

import l109_rules_sql as sql_rules


class TestL109Ac004SqlRules(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.config = sql_rules.load_config(_CONFIG_PATH)

    def _scan_fixture(self, filename: str, config: dict | None = None) -> list[dict]:
        target = _FIXTURES_DIR / filename
        self.assertTrue(target.is_file(), f"Missing fixture: {target}")
        return sql_rules.scan_java_file(target, target.read_bytes(), config or self.config)

    def test_pos_value_concat_tier1_error(self) -> None:
        findings = self._scan_fixture("L109_ac004_pos_value_concat.java")
        _, expected_backend = sql_rules.get_java_parser()
        self.assertEqual(len(findings), 2, f"Expected 2 Tier 1 findings, got: {findings}")
        for f in findings:
            self.assertEqual(f["rule_id"], "AC-004")
            self.assertEqual(f["tier"], "tier1")
            self.assertEqual(f["severity"], "error")
            self.assertEqual(f["parser_backend"], expected_backend)
        lines = [(f["start_line"], f["end_line"]) for f in findings]
        self.assertIn((13, 18), lines)
        self.assertIn((26, 26), lines)

    def test_pos_quote_interp_tier1_error(self) -> None:
        findings = self._scan_fixture("L109_ac004_pos_quote_interp.java")
        self.assertEqual(len(findings), 2, f"Expected 2 Tier 1 findings, got: {findings}")
        for f in findings:
            self.assertEqual(f["rule_id"], "AC-004")
            self.assertEqual(f["tier"], "tier1")
            self.assertEqual(f["severity"], "error")
        lines = [(f["start_line"], f["end_line"]) for f in findings]
        self.assertIn((8, 13), lines)
        self.assertIn((17, 21), lines)

    def test_pos_dynamic_column_tier2_warning(self) -> None:
        findings = self._scan_fixture("L109_ac004_pos_dynamic_column.java")
        self.assertEqual(len(findings), 2, f"Expected 2 Tier 2 findings, got: {findings}")
        for f in findings:
            self.assertEqual(f["rule_id"], "AC-004")
            self.assertEqual(f["tier"], "tier2")
            self.assertEqual(f["severity"], "warning")
        lines = [f["start_line"] for f in findings]
        self.assertIn(12, lines)
        self.assertIn(23, lines)

    def test_neg_const_and_placeholders_zero_findings(self) -> None:
        findings = self._scan_fixture("L109_ac004_neg_const_and_placeholders.java")
        self.assertEqual(findings, [], f"Expected 0 findings on safe constants/placeholders, got: {findings}")

    def test_neg_allowlist_and_executor_zero_findings(self) -> None:
        findings = self._scan_fixture("L109_ac004_neg_allowlist_and_executor.java")
        self.assertEqual(findings, [], f"Expected 0 findings on allowlists/non-SQL executors, got: {findings}")

    def test_neg_schema_branch_builder_zero_findings(self) -> None:
        findings = self._scan_fixture("L109_ac004_neg_schema_branch_builder.java")
        self.assertEqual(findings, [], f"Expected 0 findings on schema branch builder & SAVEPOINT, got: {findings}")

    def test_scope_policy_exclude_vs_audit_mode(self) -> None:
        sample = b"""
        import java.sql.*;
        class DemoMigration {
          static void run(Statement st, String col) throws Exception {
            st.executeUpdate("SELECT " + col + " FROM t WHERE id=" + col);
          }
        }
        """
        mig_path = "server-source/src/main/java/org/jfzr/data/DemoMigration.java"
        sdb_path = "server-source/src/main/java/org/jfzr/data/sdb/DemoSdb.java"
        db_path = "server-source/src/main/java/org/jfzr/data/Database.java"

        # Default mode: exclude
        self.assertEqual(sql_rules.scan_java_file(mig_path, sample, self.config), [])
        self.assertEqual(sql_rules.scan_java_file(sdb_path, sample, self.config), [])
        self.assertEqual(sql_rules.scan_java_file(db_path, sample, self.config), [])

        # Audit mode: downgrade to note
        audit_cfg = copy.deepcopy(self.config)
        audit_cfg["scope_policy"]["mode"] = "audit"
        audit_hits = sql_rules.scan_java_file(mig_path, sample, audit_cfg)
        self.assertEqual(len(audit_hits), 1)
        self.assertEqual(audit_hits[0]["severity"], "note")

    def test_pragma_policy_modes(self) -> None:
        sample = b"""
        import java.sql.*;
        class PragmaDemo {
          static void check(Statement st, String tbl) throws Exception {
            st.executeQuery("PRAGMA table_info(" + tbl + ")");
          }
        }
        """
        # Default: note + AC-004-PRAGMA
        note_hits = sql_rules.scan_java_file("PragmaDemo.java", sample, self.config)
        self.assertEqual(len(note_hits), 1)
        self.assertEqual(note_hits[0]["severity"], "note")
        self.assertEqual(note_hits[0]["sub_rule_id"], "AC-004-PRAGMA")

        # Suppress mode
        sup_cfg = copy.deepcopy(self.config)
        sup_cfg["pragma_policy"]["mode"] = "suppress"
        self.assertEqual(sql_rules.scan_java_file("PragmaDemo.java", sample, sup_cfg), [])

    def _stage_ac004_fixtures(self, target_dir: Path) -> None:
        for src in sorted(_FIXTURES_DIR.glob("L109_ac004_*.java")):
            shutil.copy2(src, target_dir / src.name)

    def test_sarif_2_1_0_schema_structure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            self._stage_ac004_fixtures(tmp_dir)
            findings = sql_rules.scan_directory(tmp_dir, self.config)
        self.assertEqual(len(findings), 6)
        _, active_backend = sql_rules.get_java_parser()
        sarif = sql_rules.to_sarif(findings, self.config, parser_backend=active_backend)
        self.assertEqual(sarif["version"], "2.1.0")
        self.assertIn("sarif-2.1.0", sarif["$schema"])
        self.assertEqual(len(sarif["runs"]), 1)
        run = sarif["runs"][0]
        self.assertEqual(run["properties"]["parser_backend"], active_backend)
        self.assertEqual(run["tool"]["driver"]["rules"][0]["id"], "AC-004")
        self.assertEqual(len(run["results"]), 6)
        for res in run["results"]:
            self.assertEqual(res["ruleId"], "AC-004")
            self.assertIn(res["level"], ("error", "warning", "note"))
            loc = res["locations"][0]["physicalLocation"]
            self.assertGreaterEqual(loc["region"]["startLine"], 1)

    def test_stdlib_fallback_backend_metadata_and_recall(self) -> None:
        fb_cfg = copy.deepcopy(self.config)
        fb_cfg["_force_backend"] = "stdlib_fallback"
        pos_hits = self._scan_fixture("L109_ac004_pos_quote_interp.java", fb_cfg)
        self.assertEqual(len(pos_hits), 2)
        for h in pos_hits:
            self.assertEqual(h["parser_backend"], "stdlib_fallback")
            self.assertEqual(h["severity"], "error")
        dyn_hits = self._scan_fixture("L109_ac004_pos_dynamic_column.java", fb_cfg)
        self.assertEqual(len(dyn_hits), 2)
        self.assertEqual({h["start_line"] for h in dyn_hits}, {12, 23})
        for h in dyn_hits:
            self.assertEqual(h["parser_backend"], "stdlib_fallback")
            self.assertEqual(h["tier"], "tier2")
            self.assertEqual(h["severity"], "warning")
        neg_hits = self._scan_fixture("L109_ac004_neg_allowlist_and_executor.java", fb_cfg)
        self.assertEqual(neg_hits, [])

    def test_stdlib_fallback_local_var_reassignment_and_shadowing(self) -> None:
        fb_cfg = copy.deepcopy(self.config)
        fb_cfg["_force_backend"] = "stdlib_fallback"
        sample = b"""
        import java.sql.*;
        import java.util.Set;
        class LocalSqlShadowDemo {
          static void firstUnsafe(Connection conn, String col) throws Exception {
            String sql = "SELECT " + col + " FROM t WHERE id=?";
            conn.prepareStatement(sql);
          }
          static void secondSafeSameVarName(Connection conn) throws Exception {
            String sql = "SELECT id FROM t WHERE id=?";
            conn.prepareStatement(sql);
          }
          static void reassignedToSafe(Connection conn, String col) throws Exception {
            String sql = "SELECT " + col + " FROM t";
            sql = "SELECT id FROM t WHERE id=?";
            conn.prepareStatement(sql);
          }
          static void allowlistedLocal(Connection conn, String field) throws Exception {
            if (!Set.of("gold", "dia").contains(field)) {
              throw new IllegalArgumentException("bad");
            }
            String sql = "SELECT " + field + " FROM wallet WHERE id=?";
            conn.prepareStatement(sql);
          }
        }
        """
        hits = sql_rules.scan_java_file("LocalSqlShadowDemo.java", sample, fb_cfg)
        self.assertEqual(len(hits), 1, f"Expected only firstUnsafe to trigger, got: {hits}")
        self.assertEqual(hits[0]["start_line"], 7)
        self.assertEqual(hits[0]["tier"], "tier2")

    def test_cli_json_and_sarif_output(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            self._stage_ac004_fixtures(tmp_dir)
            for fmt in ("json", "sarif"):
                proc = subprocess.run(
                    [
                        sys.executable,
                        str(_THIS_DIR / "l109_rules_sql.py"),
                        "--root",
                        str(tmp_dir),
                        "--config",
                        str(_CONFIG_PATH),
                        "--format",
                        fmt,
                    ],
                    capture_output=True,
                    text=True,
                    check=True,
                )
                payload = json.loads(proc.stdout)
                if fmt == "json":
                    self.assertEqual(payload["rule_id"], "AC-004")
                    self.assertEqual(payload["total_findings"], 6)
                    self.assertEqual(payload["summary"], {"error": 4, "warning": 2, "note": 0})
                else:
                    self.assertEqual(payload["version"], "2.1.0")
                    self.assertEqual(len(payload["runs"][0]["results"]), 6)


if __name__ == "__main__":
    unittest.main()
