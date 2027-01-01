#!/usr/bin/env python3
# 【模块职责】回归校验 L115 双端公式对账门禁的常规精度、四类漂移检出与哈希审计。
# 【上游入口与下游输出】通过 unittest 运行；调用本地 server.jar 实测 Java 公式并核对纯 Python 镜像回退。
# 【线程模型与不变量】仅在临时目录编译一次性 Java 探针，不修改任何存量源码、脚本或数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得放宽 1e-4 相对误差阈值或削弱四类漂移断言覆盖。
"""Regression tests for tools/balance_simulator/l115_formula_parity_gate.py."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import l115_formula_parity_gate as gate  # noqa: E402
import l115_formulas as sim_formulas  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
RESOURCE_ROOT = REPO_ROOT / "resource-minimal"
SERVER_SRC = REPO_ROOT / "server-source/src/main/java"
SERVER_JAR = REPO_ROOT / "app/server.jar"
SERVER_LIB = REPO_ROOT / "app/lib/*"

JAVA_HARNESS = r"""
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.combat.FormulaTables;

public final class L115JavaProbe {
  private static Map<String, Double> parseStats(String encoded) {
    var stats = new HashMap<String, Double>();
    if (encoded == null || encoded.isEmpty()) {
      return stats;
    }
    for (String entry : encoded.split(",")) {
      String[] kv = entry.split("=", 2);
      stats.put(kv[0], Double.parseDouble(kv[1]));
    }
    return stats;
  }

  public static void main(String[] args) throws Exception {
    FormulaTables tables = FormulaTables.load(Path.of(args[0]));
    var vanilla = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.VANILLA, false);
    var zenith = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
    for (int i = 1; i < args.length; i++) {
      String[] p = args[i].split("\\|", -1);
      Actor actor = new Actor(Integer.parseInt(p[1]), true, "PLAYER", parseStats(p[2]));
      Actor target = new Actor(Integer.parseInt(p[3]), false, p[4], parseStats(p[5]));
      Attack attack = new Attack(
          Double.parseDouble(p[6]),
          Boolean.parseBoolean(p[7]),
          Boolean.parseBoolean(p[8]),
          p[9],
          p[10],
          Boolean.parseBoolean(p[11]),
          Boolean.parseBoolean(p[12]),
          Boolean.parseBoolean(p[13]),
          Boolean.parseBoolean(p[14]));
      double spread = Double.parseDouble(p[15]);
      double crit = Double.parseDouble(p[16]);
      var vRes = vanilla.roll(actor, target, attack, spread, crit);
      var zRes = zenith.roll(actor, target, attack, spread, crit);
      System.out.printf("%s\t%d\t%d\t%d\t%d%n",
          p[0], vRes.amount(), vRes.critical() ? 1 : 0, zRes.amount(), zRes.critical() ? 1 : 0);
    }
  }
}
"""


def _encode_stats(stats: dict[str, float]) -> str:
    return ",".join(f"{k}={v!r}" for k, v in sorted(stats.items()))


def _encode_case(case: dict) -> str:
    actor = case["actor"]
    target = case["target"]
    atk = case["attack"]
    fields = [
        case["id"],
        str(actor.level),
        _encode_stats(actor.stats),
        str(target.level),
        target.rank,
        _encode_stats(target.stats),
        repr(atk.power_rate),
        str(atk.back_attack).lower(),
        str(atk.guard).lower(),
        atk.elemental,
        atk.physical,
        str(atk.super_armor).lower(),
        str(atk.counter).lower(),
        str(atk.reduce).lower(),
        str(atk.posture_broken).lower(),
        repr(case["spread_draw"]),
        repr(case["critical_draw"]),
    ]
    return "|".join(fields)


def _stage_resource_root(tmp: Path) -> Path:
    res = tmp / "res"
    formula_dst = res / "Common/Script/Formula"
    formula_dst.parent.mkdir(parents=True)
    formula_dst.symlink_to(RESOURCE_ROOT / "Common/Script/Formula")
    stage_xml = res / "Common/Database/Stage/StageDifficultySettings.xml"
    stage_xml.parent.mkdir(parents=True)
    stage_xml.write_text(
        "<Root><StageDifficultySettings><item>"
        '<Id value="NORMAL"/><StatusIncreaseRate/>'
        "</item></StageDifficultySettings></Root>\n",
        encoding="utf-8",
    )
    return res


def _run_java_probe(cases: list[dict]) -> dict[str, tuple[int, bool, int, bool]]:
    cp = f"{SERVER_JAR}:{SERVER_LIB}"
    engine_java = SERVER_SRC / "org/jfzr/combat/DamageFormulaEngine.java"
    zenith_java = SERVER_SRC / "org/jfzr/combat/ZenithImpact.java"
    with tempfile.TemporaryDirectory() as tmpdir:
        tmp = Path(tmpdir)
        res_dir = _stage_resource_root(tmp)
        src = tmp / "L115JavaProbe.java"
        src.write_text(JAVA_HARNESS, encoding="utf-8")
        subprocess.run(
            [
                "javac",
                "--release",
                "21",
                "-sourcepath",
                str(SERVER_SRC),
                "-cp",
                cp,
                "-d",
                str(tmp),
                str(engine_java),
                str(zenith_java),
                str(src),
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        cmd = ["java", "-Xmx256m", "-cp", f"{tmp}:{cp}", "L115JavaProbe", str(res_dir)]
        cmd.extend(_encode_case(c) for c in cases)
        proc = subprocess.run(cmd, check=True, capture_output=True, text=True)
    results: dict[str, tuple[int, bool, int, bool]] = {}
    for line in proc.stdout.strip().splitlines():
        cid, v_amt, v_crit, z_amt, z_crit = line.split("\t")
        results[cid] = (int(v_amt), v_crit == "1", int(z_amt), z_crit == "1")
    return results


class L115FormulaParityGateTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tables = gate.FormulaTables.load(RESOURCE_ROOT)

    def test_live_java_parity_within_1e_4(self) -> None:
        if not (shutil.which("javac") and shutil.which("java") and SERVER_JAR.is_file()):
            self.skipTest("JDK or server.jar unavailable")
        cases = gate.build_reference_vectors() + gate.build_drift_vectors()
        java_out = _run_java_probe(cases)
        for case in cases:
            v_amt, v_crit, z_amt, z_crit = java_out[case["id"]]
            sim_v = gate.evaluate_vanilla(
                self.tables,
                case["actor"],
                case["target"],
                case["attack"],
                case["spread_draw"],
                case["critical_draw"],
            )
            sim_z = gate.evaluate_java_zenith(
                self.tables, case["actor"], case["target"], case["attack"], case["critical_draw"]
            )
            v_err = gate.relative_error(float(sim_v["amount"]), float(v_amt))
            z_err = gate.relative_error(float(sim_z["amount"]), float(z_amt))
            self.assertLess(v_err, 1e-4, f"Vanilla mismatch for {case['id']}: {sim_v} vs {v_amt}")
            self.assertLess(z_err, 1e-4, f"Zenith mismatch for {case['id']}: {sim_z} vs {z_amt}")
            self.assertEqual(sim_v["critical"], v_crit)
            self.assertEqual(sim_z["critical"], z_crit)

    def test_all_four_drift_categories_detected_and_classified(self) -> None:
        report = gate.run_parity_gate(server_repo=REPO_ROOT, resource_root=RESOURCE_ROOT)
        self.assertEqual(report["baseline_max_java_lua_rel_error"], 0.0)
        self.assertTrue(report["all_known_drifts_detected"])
        expected_categories = [
            "airborne_not_propagated",
            "damage_minus_rate_drift",
            "low_damage_floor_drift",
            "physical_enchant_ignored",
        ]
        self.assertEqual(report["detected_drift_categories"], expected_categories)
        by_id = {row["id"]: row for row in report["drift_results"]}

        phys = by_id["drift_physical_enchant_slash_200"]
        self.assertAlmostEqual(phys["vanilla_physical_ratio"], 1.6, delta=0.01)
        self.assertAlmostEqual(phys["zenith_physical_ratio"], 1.0, delta=1e-6)

        air = by_id["drift_airborne_not_propagated"]
        self.assertGreater(air["lua_zenith_amount"], air["java_zenith_amount"])
        self.assertAlmostEqual(air["java_vs_lua_rel_error"], 0.1, delta=0.005)

        pos_dmr = by_id["drift_damage_minus_rate_positive"]
        self.assertLess(pos_dmr["java_zenith_amount"], pos_dmr["lua_zenith_amount"])
        self.assertGreater(pos_dmr["java_vs_lua_rel_error"], 0.4)

        neg_dmr = by_id["drift_damage_minus_rate_negative"]
        self.assertAlmostEqual(neg_dmr["vanilla_vulnerability_ratio"], 1.0, delta=1e-6)
        self.assertAlmostEqual(neg_dmr["zenith_vulnerability_ratio"], 1.0, delta=1e-6)
        self.assertAlmostEqual(neg_dmr["legacy_expected_vulnerability_ratio"], 1.25, delta=1e-6)
        self.assertTrue(neg_dmr["vanilla_negative_dmr_suppressed"])

        warnings = report["contract_warnings"]
        dmr_warn = next(w for w in warnings if w["code"] == "vanilla_negative_dmr_suppressed")
        self.assertEqual(dmr_warn["case_id"], "drift_damage_minus_rate_negative")
        self.assertEqual(dmr_warn["pr"], "#768")
        self.assertIn("1.25x", dmr_warn["message"])
        self.assertIn("1.00x", dmr_warn["message"])

        low = by_id["drift_low_damage_floor_below_one"]
        self.assertEqual(low["java_zenith_amount"], 1)
        self.assertEqual(low["lua_zenith_amount"], 0)
        self.assertEqual(low["java_vs_lua_rel_error"], 1.0)

    def test_readonly_sha256_hash_audit(self) -> None:
        engine_path = SERVER_SRC / "org/jfzr/combat/DamageFormulaEngine.java"
        actual_sha256 = hashlib.sha256(
            engine_path.read_bytes().replace(b"\r\n", b"\n")
        ).hexdigest()
        audit = gate.check_damage_formula_hash(REPO_ROOT)
        self.assertEqual(audit["category"], "overlay_hash_stale")
        self.assertEqual(len(audit["current_sha256"]), 64)
        self.assertEqual(audit["current_sha256"], actual_sha256)
        if actual_sha256 not in audit["pinned_hashes"]:
            self.assertTrue(audit["stale"])
            self.assertEqual(audit["status"], "stale")
        else:
            self.assertFalse(audit["stale"])
            self.assertEqual(audit["status"], "matched")

        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = Path(tmpdir)
            fake_engine = tmp / "server-source/src/main/java/org/jfzr/combat/DamageFormulaEngine.java"
            fake_engine.parent.mkdir(parents=True)
            payload = b"class DamageFormulaEngine {}\n"
            fake_engine.write_bytes(payload)
            digest = hashlib.sha256(payload).hexdigest()
            fake_verify = tmp / "verify-overlay-parity.py"
            fake_verify.write_text(
                f'SERVER_HASHES = {{"combat/DamageFormulaEngine": ("{digest}",)}}\n',
                encoding="utf-8",
            )
            matched = gate.check_damage_formula_hash(tmp, fake_verify)
            self.assertFalse(matched["stale"])
            self.assertEqual(matched["status"], "matched")

            stale_verify = tmp / "verify-overlay-parity-stale.py"
            stale_verify.write_text(
                'SERVER_HASHES = {"combat/DamageFormulaEngine": ("' + ("0" * 64) + '",)}\n',
                encoding="utf-8",
            )
            mismatched = gate.check_damage_formula_hash(tmp, stale_verify)
            self.assertTrue(mismatched["stale"])
            self.assertEqual(mismatched["status"], "stale")

    def test_zenith_power_negative_damage_plus_rate_clamping(self) -> None:
        neg_stats = {"AttackPower": 10000.0, "DamagePlusRate": -1.5}
        self.assertAlmostEqual(gate.zenith_power(gate.ActorSpec(60, True, "PLAYER", neg_stats)), 100.0, delta=1e-9)
        self.assertAlmostEqual(sim_formulas.zenith_power(neg_stats), 100.0, delta=1e-9)
        pos_stats = {"AttackPower": 10000.0, "DamagePlusRate": 0.2}
        self.assertAlmostEqual(gate.zenith_power(gate.ActorSpec(60, True, "PLAYER", pos_stats)), 12000.0, delta=1e-9)
        self.assertAlmostEqual(sim_formulas.zenith_power(pos_stats), 12000.0, delta=1e-9)
        with self.assertRaises(ValueError):
            gate.zenith_power(gate.ActorSpec(60, True, "PLAYER", {"AttackPower": 0.0}))
        with self.assertRaises(ValueError):
            sim_formulas.zenith_power({"AttackPower": 0.0})

    def test_pr768_and_pr802_clamping_live_java_parity(self) -> None:
        if not (shutil.which("javac") and shutil.which("java") and SERVER_JAR.is_file()):
            self.skipTest("JDK or server.jar unavailable")
        cases = [
            {
                "id": "reg_zenith_neg_dpr_1_5",
                "actor": gate.ActorSpec(60, True, "PLAYER", {"AttackPower": 10000.0, "DamagePlusRate": -1.5}),
                "target": gate.ActorSpec(60, False, "BOSS", {"Armor": 5000.0}),
                "attack": gate.AttackSpec(power_rate=1.5),
                "spread_draw": 1.0,
                "critical_draw": 1.0,
            },
            {
                "id": "reg_attr_cap_100x",
                "actor": gate.ActorSpec(
                    60, True, "PLAYER", {"AttackPower": 1000.0, "ElementalEnchantFireLevel": 100000.0}
                ),
                "target": gate.ActorSpec(60, False, "BOSS", {"Armor": 5000.0, "DamageMinusRate": -0.25}),
                "attack": gate.AttackSpec(power_rate=1.0, elemental="Fire"),
                "spread_draw": 1.0,
                "critical_draw": 1.0,
            },
        ]
        java_out = _run_java_probe(cases)
        sim_tables = sim_formulas.FormulaTables.from_resource_root(
            RESOURCE_ROOT, sim_formulas.FormulaTables(self.tables._required)
        )
        for c in cases:
            v_amt, _, z_amt, _ = java_out[c["id"]]
            eval_v = gate.evaluate_vanilla(self.tables, c["actor"], c["target"], c["attack"], c["spread_draw"], c["critical_draw"])
            eval_z = gate.evaluate_java_zenith(self.tables, c["actor"], c["target"], c["attack"], c["critical_draw"])
            fa = sim_formulas.Actor(c["actor"].level, c["actor"].player, c["actor"].rank, c["actor"].stats)
            ft = sim_formulas.Actor(c["target"].level, c["target"].player, c["target"].rank, c["target"].stats)
            fk = sim_formulas.Attack(power_rate=c["attack"].power_rate, elemental=c["attack"].elemental)
            sim_v = sim_formulas.roll_damage(sim_tables, sim_formulas.VANILLA_PROFILE, False, fa, ft, fk, c["spread_draw"], c["critical_draw"])
            sim_z = sim_formulas.roll_damage(sim_tables, sim_formulas.PHASE4_PROFILE, True, fa, ft, fk, c["spread_draw"], c["critical_draw"])
            self.assertLess(gate.relative_error(float(eval_v["amount"]), float(v_amt)), 1e-4)
            self.assertLess(gate.relative_error(float(eval_z["amount"]), float(z_amt)), 1e-4)
            self.assertLess(gate.relative_error(float(sim_v.amount), float(v_amt)), 1e-4)
            self.assertLess(gate.relative_error(float(sim_z.amount), float(z_amt)), 1e-4)

    def test_lua_missing_falls_back_to_python_mirror(self) -> None:
        self.assertIsNone(gate.detect_lua51_binary(Path("/nonexistent/lua5.1")))
        actor = gate.ActorSpec(1, True, "PLAYER", {"AttackPower": 10.0})
        target = gate.ActorSpec(1, False, "BOSS", {"Armor": 1000.0, "DamageMinusRate": 0.5})
        attack = gate.AttackSpec(power_rate=0.5, reduce=True, guard=True)
        res = gate.evaluate_lua_zenith(
            self.tables, actor, target, attack, critical_draw=1.0, lua_binary=None, lua_script=None
        )
        self.assertEqual(res["backend"], "python_mirror")
        self.assertEqual(res["amount"], 0)

    def test_cli_outputs_valid_json_report(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            out = Path(tmpdir) / "report.json"
            rc = gate.main(["--server-repo", str(REPO_ROOT), "--output", str(out)])
            self.assertEqual(rc, 0)
            data = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(data["gate"], "l115_formula_parity_gate")
            self.assertTrue(data["all_known_drifts_detected"])
            self.assertIn("hash_audit", data)


if __name__ == "__main__":
    unittest.main()
