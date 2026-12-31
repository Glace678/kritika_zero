#!/usr/bin/env python3
"""Unit tests for tools/protocol_auditor/l106_fsm_graph_audit_pr1462.py.

Verifies:
  1. Dispatcher-layer baseline parsing on server-source (Target metadata,
     GameHandler.buildRoutes/dispatchTarget, OpcodeCatalog 21/14 whitelists).
  2. Downstream guard coverage metrics (scene, alive-HP, second-password == 0)
     and clear separation of dispatcher_intercepted vs downstream_exposed.
  3. Synthetic V1 bypass fixture (removed account gate -> CONNECTED -> STAGE_LOADING).
  4. Synthetic V2 bypass fixtures (removed requiresCharacter gate AND leaked
     economy/enhance opcode in isPreCharacterAllowed -> LOBBY -> TOWN).
  5. CLI end-to-end report generation (JSON + Markdown).
"""

from __future__ import annotations

import json
import pathlib
import re
import shutil
import sys
import tempfile
import unittest

AUDITOR_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
SERVER_SOURCE = REPO_ROOT / "server-source"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l106_fsm_graph_audit_pr1462 as audit  # noqa: E402


def _build_mutated_fixture(
    tmp_dir: pathlib.Path,
    overrides: dict[str, str],
) -> pathlib.Path:
    """Create a fast temporary server-source fixture with selected Java files overridden."""
    fixture_root = tmp_dir / "server-source"
    src_main = fixture_root / "src" / "main"
    src_main.mkdir(parents=True, exist_ok=True)

    # Copy resources (small) and java tree so mutations never touch the real repo
    shutil.copytree(SERVER_SOURCE / "src" / "main" / "resources", src_main / "resources")
    shutil.copytree(SERVER_SOURCE / "src" / "main" / "java", src_main / "java")

    for rel_path, content in overrides.items():
        target = src_main / "java" / rel_path
        target.write_text(content, encoding="utf-8")

    return fixture_root


class TestL106DispatcherBaseline(unittest.TestCase):
    """Verify baseline parsing and coverage metrics against real server-source."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.report = audit.run_audit(SERVER_SOURCE)

    def test_opcode_catalog_whitelists_exact_counts(self) -> None:
        catalog = self.report["dispatcher_baseline"]["opcode_catalog"]
        self.assertEqual(self.report["pre_character_allowed_count"], len(catalog["pre_character_allowed"]))
        self.assertEqual(self.report["loading_allowed_count"], len(catalog["loading_allowed"]))
        self.assertGreaterEqual(self.report["pre_character_allowed_count"], 21)
        self.assertGreaterEqual(self.report["loading_allowed_count"], 8)
        self.assertEqual(catalog["pre_character_second_password_count"], 6)
        self.assertGreaterEqual(catalog["allowed_before_second_password_count"], 17)
        self.assertTrue(catalog["has_scene_policy_for"])

        pre_ops = {entry["opcode"] for entry in catalog["pre_character_allowed"]}
        load_ops = {entry["opcode"] for entry in catalog["loading_allowed"]}
        # Spot-check key opcodes in each whitelist
        self.assertIn(46725, pre_ops)  # OP_SWITCH_CHANNEL
        self.assertIn(36015, pre_ops)  # OP_SELECT_PLAYER
        self.assertIn(0x80EA, pre_ops)  # raw hex literal in isPreCharacterAllowed
        self.assertIn(65175, load_ops)  # OP_STAGE_LOAD_REQUEST
        self.assertIn(36915, load_ops)  # OP_ACTORS_LOADED
        self.assertNotIn(0xE61E, pre_ops)  # OP_ECONOMY_ENHANCE must require character

    def test_unified_dispatcher_target_metadata_baseline(self) -> None:
        uod = self.report["dispatcher_baseline"]["unified_opcode_dispatcher"]
        self.assertEqual(
            uod["target_field_names"],
            ["name", "preparation", "action", "requiresCharacter", "allowDuringLoading", "scenePolicy"],
        )
        self.assertTrue(uod["declared_gate_metadata"]["requiresCharacter"])
        self.assertTrue(uod["declared_gate_metadata"]["allowDuringLoading"])
        self.assertTrue(uod["declared_gate_metadata"]["scenePolicy"])
        self.assertFalse(uod["declared_gate_metadata"]["allowedStates"])
        self.assertFalse(uod["declared_gate_metadata"]["requiresAlive"])
        self.assertFalse(uod["declared_gate_metadata"]["requiresSecondPassword"])
        self.assertEqual(
            uod["missing_gate_metadata"],
            ["allowedStates", "requiresAlive", "requiresSecondPassword"],
        )

    def test_game_handler_dispatch_target_gates_baseline(self) -> None:
        gh = self.report["dispatcher_baseline"]["game_handler"]
        self.assertTrue(gh["on_packet_gates"]["unauthenticated_channel_handoff_gate"])
        dt = gh["dispatch_target_gates"]
        self.assertTrue(dt["active_account_owner"])
        self.assertTrue(dt["requires_character"])
        self.assertTrue(dt["loading_gate"])
        self.assertTrue(dt["scene_guard_village_entry"])
        self.assertFalse(dt["alive_hp_guard"])
        self.assertTrue(dt["second_password_guard"])

        br = gh["build_routes"]
        self.assertTrue(br["uses_pre_character_predicate"])
        self.assertTrue(br["uses_loading_predicate"])
        self.assertTrue(br["uses_binary_fallback"])
        self.assertTrue(br["uses_redline_isolation"])

    def test_downstream_guard_coverage_and_status_separation(self) -> None:
        self.assertGreater(self.report["second_password_guarded_routes"], 0)
        self.assertGreater(self.report["second_password_guard_coverage_pct"], 0.0)
        self.assertTrue(
            any("GameHandler.java" in hit for hit in self.report["global_second_password_getter_callsites"])
        )

        self.assertGreater(self.report["character_required_routes"], 500)
        self.assertGreater(self.report["scene_guard_coverage_pct"], 0.0)
        self.assertGreater(self.report["alive_hp_guard_coverage_pct"], 0.0)
        self.assertLess(self.report["alive_hp_guard_coverage_pct"], 50.0)

        # Must never misrepresent static audit as runtime remediation
        self.assertEqual(self.report["runtime_remediation_status"], "audit_only_not_remediated")

        # Baseline V1/V2 are intercepted by dispatcher; alive-HP deficit remains downstream_exposed
        fsm = self.report["fsm_analysis"]
        self.assertEqual(fsm["synthetic_jump_checks"]["V1"]["status"], "dispatcher_intercepted")
        self.assertFalse(fsm["synthetic_jump_checks"]["V1"]["violated"])
        self.assertEqual(fsm["synthetic_jump_checks"]["V2"]["status"], "dispatcher_intercepted")
        self.assertFalse(fsm["synthetic_jump_checks"]["V2"]["violated"])

        deficits = {d["deficit_id"]: d for d in fsm["downstream_guard_deficits"]}
        self.assertEqual(deficits["D2_ALIVE_HP_GUARD_GAP"]["status"], "downstream_exposed")


class TestL106SyntheticJumpViolations(unittest.TestCase):
    """Verify 100% red detection and shortest attack paths on V1 & V2 synthetic fixtures."""

    def test_v1_removed_account_gate_flags_connected_to_stage_loading(self) -> None:
        gh_rel = "org/jfzr/handler/GameHandler.java"
        original_gh = (SERVER_SOURCE / "src/main/java" / gh_rel).read_text(encoding="utf-8")

        # Remove account ownership gate in dispatchTarget and handoff gate in onPacket
        mutated_gh = original_gh.replace(
            "|| !this.ctx.sessions().isActiveAccountOwner(session)", ""
        )
        mutated_gh = re.sub(
            r"if\s*\(\s*clientSession\.account\(\)\.isEmpty\(\)\s*\)\s*\{[^}]*\}",
            "// [V1 synthetic fixture] account handoff gate removed",
            mutated_gh,
            count=1,
            flags=re.S,
        )

        with tempfile.TemporaryDirectory() as tmp:
            fixture = _build_mutated_fixture(pathlib.Path(tmp), {gh_rel: mutated_gh})
            report = audit.run_audit(fixture)

        v1 = report["fsm_analysis"]["synthetic_jump_checks"]["V1"]
        self.assertTrue(v1["violated"])
        self.assertEqual(v1["severity"], "CRITICAL")
        self.assertEqual(v1["status"], "dispatcher_bypass_detected")
        self.assertEqual(v1["shortest_attack_chain"], ["CONNECTED", "STAGE_LOADING"])
        self.assertGreater(len(v1["attack_edges"]), 0)
        self.assertEqual(v1["attack_edges"][0]["from"], "CONNECTED")
        self.assertEqual(v1["attack_edges"][0]["to"], "STAGE_LOADING")

        offending_ops = {r["opcode"] for r in v1["offending_routes"]}
        self.assertIn(26606, offending_ops)  # OP_STAGE_ENTER (0x67EE)
        self.assertIn(65175, offending_ops)  # OP_STAGE_LOAD_REQUEST (0xFE97)

        # V2 must remain intercepted because requiresCharacter gate was not removed
        v2 = report["fsm_analysis"]["synthetic_jump_checks"]["V2"]
        self.assertFalse(v2["violated"])
        self.assertEqual(v2["status"], "dispatcher_intercepted")

    def test_v2_removed_character_gate_flags_lobby_to_town(self) -> None:
        gh_rel = "org/jfzr/handler/GameHandler.java"
        original_gh = (SERVER_SOURCE / "src/main/java" / gh_rel).read_text(encoding="utf-8")

        # Remove requiresCharacter gate in dispatchTarget
        mutated_gh = re.sub(
            r"if\s*\(\s*target\.requiresCharacter\(\)\s*&&\s*session\.characterId\(\)\s*<=\s*0\s*\)\s*\{[^}]*\}",
            "// [V2 synthetic fixture] requiresCharacter gate removed",
            original_gh,
            count=1,
            flags=re.S,
        )

        with tempfile.TemporaryDirectory() as tmp:
            fixture = _build_mutated_fixture(pathlib.Path(tmp), {gh_rel: mutated_gh})
            report = audit.run_audit(fixture)

        v2 = report["fsm_analysis"]["synthetic_jump_checks"]["V2"]
        self.assertTrue(v2["violated"])
        self.assertEqual(v2["severity"], "CRITICAL")
        self.assertEqual(v2["status"], "dispatcher_bypass_detected")
        self.assertEqual(v2["shortest_attack_chain"], ["LOBBY", "TOWN"])
        self.assertEqual(
            v2["full_attack_chain_from_connected"],
            ["CONNECTED", "AUTHENTICATED", "LOBBY", "TOWN"],
        )
        self.assertGreater(len(v2["attack_edges"]), 0)
        self.assertEqual(v2["attack_edges"][0]["from"], "LOBBY")
        self.assertEqual(v2["attack_edges"][0]["to"], "TOWN")

        offending_names = {r["route_name"] for r in v2["offending_routes"]}
        offending_ops = {r["opcode"] for r in v2["offending_routes"]}
        self.assertIn("economy.enhance", offending_names)
        self.assertIn(0xE61E, offending_ops)  # OP_ECONOMY_ENHANCE
        self.assertTrue(
            any("AuctionSystem" in name or "Market" in name for name in offending_names),
            f"Expected auction/market route in V2 offenders, got sample: {sorted(offending_names)[:10]}",
        )

        # V1 must remain intercepted because account gate was not removed
        v1 = report["fsm_analysis"]["synthetic_jump_checks"]["V1"]
        self.assertFalse(v1["violated"])
        self.assertEqual(v1["status"], "dispatcher_intercepted")

    def test_v2_pre_character_whitelist_leak_flags_lobby_to_town(self) -> None:
        oc_rel = "org/jfzr/handler/OpcodeCatalog.java"
        original_oc = (SERVER_SOURCE / "src/main/java" / oc_rel).read_text(encoding="utf-8")
        baseline = audit.run_audit(SERVER_SOURCE)
        base_pre_count = baseline["pre_character_allowed_count"]

        # Leak OP_ECONOMY_ENHANCE specifically into isPreCharacterAllowed
        marker = "static boolean isPreCharacterAllowed(int opcode)"
        idx = original_oc.index(marker)
        mutated_oc = original_oc[:idx] + original_oc[idx:].replace(
            "0x80EA -> true;",
            "0x80EA, OP_ECONOMY_ENHANCE -> true;",
            1,
        )

        with tempfile.TemporaryDirectory() as tmp:
            fixture = _build_mutated_fixture(pathlib.Path(tmp), {oc_rel: mutated_oc})
            report = audit.run_audit(fixture)

        self.assertEqual(report["pre_character_allowed_count"], base_pre_count + 1)
        v2 = report["fsm_analysis"]["synthetic_jump_checks"]["V2"]
        self.assertTrue(v2["violated"])
        self.assertEqual(v2["severity"], "CRITICAL")
        self.assertEqual(v2["status"], "dispatcher_bypass_detected")
        self.assertEqual(v2["shortest_attack_chain"], ["LOBBY", "TOWN"])
        self.assertEqual([r["opcode"] for r in v2["offending_routes"]], [0xE61E])


class TestL106CliOutput(unittest.TestCase):
    """Verify CLI execution generates valid JSON and Markdown reports."""

    def test_cli_generates_json_and_markdown(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = pathlib.Path(tmp) / "out"
            rc = audit.main(["--repo", str(SERVER_SOURCE), "--out-dir", str(out_dir)])
            self.assertEqual(rc, 0)

            json_file = out_dir / "l106_fsm_audit_report.json"
            md_file = out_dir / "l106_fsm_audit_report.md"
            self.assertTrue(json_file.is_file())
            self.assertTrue(md_file.is_file())

            data = json.loads(json_file.read_text(encoding="utf-8"))
            self.assertGreaterEqual(data["pre_character_allowed_count"], 21)
            self.assertGreaterEqual(data["loading_allowed_count"], 8)
            self.assertGreater(data["second_password_guarded_routes"], 0)
            self.assertIn("scene_guard_coverage_pct", data)
            self.assertIn("alive_hp_guard_coverage_pct", data)

            md_text = md_file.read_text(encoding="utf-8")
            self.assertIn("audit_only_not_remediated", md_text)
            self.assertIn("dispatcher_intercepted", md_text)
            self.assertIn("downstream_exposed", md_text)


if __name__ == "__main__":
    unittest.main()
