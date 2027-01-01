# 【模块职责】验证 L109 AC-002/AC-003 规则在 10 个合成靶场、基线豁免契约、SARIF 映射与真实仓库样本上的准确性。
# 【上游入口与下游输出】通过 python3 -m unittest 运行；调用 l109_rules_auth_combat 验证召回率 100% 与零误报。
# 【线程模型与不变量】只读扫描样本与仓库源码，不修改任何被审计文件，不产生磁盘残留。
# 【安全修改指南】新增靶场或白名单配置时同步补齐正负回归用例，保持全部断言确定性通过。
from __future__ import annotations

import copy
import datetime
import json
import subprocess
import sys
import unittest
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
FIXTURES_DIR = AUDITOR_DIR / "l109_fixtures"
RULES_PATH = AUDITOR_DIR / "l109_rules.json"
JAVA_MAIN_ROOT = REPO_ROOT / "server-source" / "src" / "main" / "java"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l109_rules_auth_combat as rules  # noqa: E402

REQUIRED_FINDING_FIELDS = {
    "rule_id",
    "sub_rule",
    "severity",
    "file",
    "start_line",
    "end_line",
    "symbol",
    "message",
    "remediation",
    "evidence",
}


class L109AuthCombatRulesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.config = rules.load_config(RULES_PATH)

    def _scan_fixture(self, filename: str) -> list[dict]:
        path = FIXTURES_DIR / filename
        self.assertTrue(path.is_file(), f"Missing fixture: {path}")
        return rules.scan_file(str(path), path.read_text(encoding="utf-8"), self.config)

    def test_ac002_positive_fixtures_exact_recall(self) -> None:
        bypass = self._scan_fixture("L109_ac002_pos_bypass_dispatch.java")
        self.assertTrue(any(f["rule_id"] == "AC-002" and f["sub_rule"] == "AC-002a" and f["start_line"] == 6 for f in bypass), bypass)

        unreg = self._scan_fixture("L109_ac002_pos_unregistered_exec.java")
        self.assertTrue(any(f["sub_rule"] == "AC-002b" and f["start_line"] == 10 for f in unreg), unreg)
        self.assertTrue(any(f["sub_rule"] == "AC-002b" and f["start_line"] == 17 for f in unreg), unreg)

        grant = self._scan_fixture("L109_ac002_pos_grant_gm_call.java")
        self.assertEqual(len(grant), 1, grant)
        self.assertEqual(grant[0]["rule_id"], "AC-002")
        self.assertEqual(grant[0]["sub_rule"], "AC-002c")
        self.assertEqual(grant[0]["start_line"], 8)

    def test_ac002_negative_fixtures_zero_false_positives(self) -> None:
        for name in ("L109_ac002_neg_uplinks_delegate.java", "L109_ac002_neg_prechar_allowlist.java"):
            findings = self._scan_fixture(name)
            self.assertEqual(findings, [], f"Unexpected findings in {name}: {findings}")

    def test_ac003_positive_fixtures_exact_recall(self) -> None:
        ignored = self._scan_fixture("L109_ac003_pos_ignored_uplink_ret.java")
        self.assertEqual(len(ignored), 1, ignored)
        self.assertEqual(ignored[0]["rule_id"], "AC-003")
        self.assertEqual(ignored[0]["sub_rule"], "AC-003b")
        self.assertEqual(ignored[0]["start_line"], 16)
        self.assertEqual(ignored[0]["end_line"], 18)

        soft_gate = self._scan_fixture("L109_ac003_pos_soft_gate_pos_sync.java")
        self.assertEqual(len(soft_gate), 1, soft_gate)
        self.assertEqual(soft_gate[0]["rule_id"], "AC-003")
        self.assertEqual(soft_gate[0]["sub_rule"], "AC-003a")
        self.assertEqual(soft_gate[0]["start_line"], 10)
        self.assertEqual(soft_gate[0]["end_line"], 21)

        raw_dmg = self._scan_fixture("L109_ac003_pos_raw_client_damage.java")
        self.assertEqual(len(raw_dmg), 1, raw_dmg)
        self.assertEqual(raw_dmg[0]["rule_id"], "AC-003")
        self.assertEqual(raw_dmg[0]["sub_rule"], "AC-003c")
        self.assertEqual(raw_dmg[0]["start_line"], 12)

    def test_ac003_negative_fixtures_zero_false_positives(self) -> None:
        for name in ("L109_ac003_neg_s2c_observer.java", "L109_ac003_neg_damage_formula_guarded.java"):
            findings = self._scan_fixture(name)
            self.assertEqual(findings, [], f"Unexpected findings in {name}: {findings}")

    def test_finding_contract_and_sarif_210_mapping(self) -> None:
        findings = rules.scan_directory(FIXTURES_DIR, self.config)
        self.assertGreaterEqual(len(findings), 6)
        for item in findings:
            self.assertTrue(REQUIRED_FINDING_FIELDS.issubset(item.keys()))
            self.assertGreaterEqual(item["end_line"], item["start_line"])

        sarif = rules.to_sarif(findings, self.config)
        self.assertEqual(sarif["version"], "2.1.0")
        run = sarif["runs"][0]
        rule_ids = {r["id"] for r in run["tool"]["driver"]["rules"]}
        self.assertEqual(rule_ids, {"L109/AC-002", "L109/AC-003"})
        self.assertEqual(len(run["results"]), len(findings))
        for res in run["results"]:
            self.assertIn(res["ruleId"], rule_ids)
            loc = res["locations"][0]["physicalLocation"]
            self.assertGreater(loc["region"]["startLine"], 0)

    def test_baseline_exemption_requires_reason_and_unexpired_date(self) -> None:
        missing_reason = copy.deepcopy(self.config)
        missing_reason["baseline_exemptions"] = [
            {"rule_id": "AC-002", "file": "L109_ac002_pos_grant_gm_call.java", "expires_at": "2099-01-01"}
        ]
        with self.assertRaisesRegex(ValueError, "reason"):
            rules.validate_baseline_exemptions(missing_reason)

        expired_cfg = copy.deepcopy(self.config)
        expired_cfg["baseline_exemptions"] = [
            {
                "rule_id": "AC-002",
                "file": "L109_ac002_pos_grant_gm_call.java",
                "reason": "Legacy migration",
                "expires_at": "2020-01-01",
            }
        ]
        with self.assertRaisesRegex(ValueError, "expired"):
            rules.validate_baseline_exemptions(expired_cfg, today=datetime.date(2026, 12, 30))

        valid_cfg = copy.deepcopy(self.config)
        valid_cfg["baseline_exemptions"] = [
            {
                "rule_id": "AC-002",
                "file": "L109_ac002_pos_grant_gm_call.java",
                "reason": "Temporary verified exception",
                "expires_at": "2099-12-31",
            }
        ]
        path = FIXTURES_DIR / "L109_ac002_pos_grant_gm_call.java"
        exempted = rules.scan_file(str(path), path.read_text(encoding="utf-8"), valid_cfg)
        self.assertEqual(exempted, [])

    def test_real_repository_regression_targets_and_exemptions(self) -> None:
        game_handler = JAVA_MAIN_ROOT / "org/jfzr/handler/GameHandler.java"
        gh_hits = rules.scan_file(str(game_handler), game_handler.read_text(encoding="utf-8"), self.config)
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-002a"
                and f["symbol"] == "GameHandler.handleSlashOrGmCommand"
                and f["start_line"] >= 1
                for f in gh_hits
            ),
            gh_hits,
        )
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-002b"
                and f["symbol"] == "GameHandler.handlePacket"
                and f["start_line"] >= 1
                for f in gh_hits
            ),
            gh_hits,
        )
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-002b"
                and f["symbol"] == "GameHandler.recordUnregisteredOpcode"
                and f["start_line"] >= 1
                for f in gh_hits
            ),
            gh_hits,
        )
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-003b"
                and f["symbol"] == "GameHandler.checkAndDispatchAoiMovement"
                and f["start_line"] >= 1
                for f in gh_hits
            ),
            gh_hits,
        )

        p12 = JAVA_MAIN_ROOT / "org/jfzr/feature/P12CombatReports.java"
        p12_hits = rules.scan_file(str(p12), p12.read_text(encoding="utf-8"), self.config)
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-003a"
                and f["symbol"] == "P12CombatReports.applyHeal"
                and f["start_line"] >= 1
                for f in p12_hits
            ),
            p12_hits,
        )
        self.assertTrue(
            any(
                f["sub_rule"] == "AC-003a"
                and f["symbol"] == "P12CombatReports.applyMpBatch"
                and f["start_line"] >= 1
                for f in p12_hits
            ),
            p12_hits,
        )

        safe_files = (
            JAVA_MAIN_ROOT / "org/jfzr/protocol/ConsumableResourceSync.java",
            JAVA_MAIN_ROOT / "org/jfzr/protocol/StageProjectileContact.java",
            JAVA_MAIN_ROOT / "org/jfzr/handler/WorldStatusHandler.java",
            JAVA_MAIN_ROOT / "org/jfzr/handler/StageLifecycleRouter.java",
            JAVA_MAIN_ROOT / "org/jfzr/handler/TownServiceRouter.java",
        )
        for safe_path in safe_files:
            hits = rules.scan_file(str(safe_path), safe_path.read_text(encoding="utf-8"), self.config)
            self.assertEqual(hits, [], f"False positive in {safe_path}: {hits}")

    def test_cli_json_and_sarif_exit_zero(self) -> None:
        proc = subprocess.run(
            [
                sys.executable,
                str(AUDITOR_DIR / "l109_rules_auth_combat.py"),
                "--root",
                str(FIXTURES_DIR),
                "--rules",
                str(RULES_PATH),
                "--format",
                "sarif",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        payload = json.loads(proc.stdout)
        self.assertEqual(payload["version"], "2.1.0")
        self.assertGreaterEqual(len(payload["runs"][0]["results"]), 6)


if __name__ == "__main__":
    unittest.main()
