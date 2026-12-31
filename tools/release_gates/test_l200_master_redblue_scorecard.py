#!/usr/bin/env python3
# 【模块职责】验证 L200 双格式战报器的字节级确定性、全局 SHA-256 冻结校验与历史基线防回退差分门禁。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/release_gates -p "test_l200_*.py" -v 执行断言验收。
# 【线程模型与不变量】每个用例使用独立 TemporaryDirectory，不触碰任何仓库存量文件或生产目录。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增用例时保留正反例，禁止放宽防篡改与防回退阻断断言。
"""L200 字节级确定性双格式战报器与基线防回退差分单元测试套件。"""

from __future__ import annotations

import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import time
import unittest

RELEASE_GATES_DIR = Path(__file__).resolve().parent
if str(RELEASE_GATES_DIR) not in sys.path:
    sys.path.insert(0, str(RELEASE_GATES_DIR))

import master_redblue_scorecard as scorecard_mod


def _write_json(path: Path, payload: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def _sample_gates() -> list[dict[str, object]]:
    return [
        {
            "gate_id": "L173-FORM-01", "pillar": "correctness", "repo": "kritika123",
            "status": "pass", "score": 100.0, "timestamp_utc": "2026-12-30T10:00:00Z", "reason": "",
        },
        {
            "gate_id": "L109-SEC-01", "pillar": "security", "repo": "kritika_zero",
            "status": "pass", "score": 100.0, "timestamp_utc": "2026-12-30T11:30:00Z", "reason": "",
        },
        {
            "gate_id": "L166-PERF-01", "pillar": "performance", "repo": "kritika123",
            "status": "pass", "score": 100.0, "timestamp_utc": "2026-12-30T12:15:00Z", "reason": "",
        },
        {
            "gate_id": "L125-OPS-01", "pillar": "operability", "repo": "kritika_zero",
            "status": "pass", "score": 100.0, "timestamp_utc": "2026-12-30T12:45:00Z", "reason": "",
        },
    ]


class TestL200MasterRedblueScorecard(unittest.TestCase):
    """覆盖字节级确定性、SHA-256 冻结校验、基线防回退差分与 CLI 护栏。"""

    def test_byte_level_determinism_across_repeated_runs(self) -> None:
        """同输入目录间隔两次运行写入不同输出目录，scorecard.json 与 SCORECARD.md 原始字节完全相等。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ev_dir = root / "evidence"
            _write_json(ev_dir / "bundle.json", {"gates": _sample_gates()})
            out1 = root / "run_alpha"
            out2 = root / "run_beta"

            rc1 = scorecard_mod.main(["--evidence-dir", str(ev_dir), "--output-dir", str(out1)])
            time.sleep(0.05)
            rc2 = scorecard_mod.main(["--evidence-dir", str(ev_dir), "--output-dir", str(out2)])

            self.assertEqual(rc1, 0)
            self.assertEqual(rc2, 0)

            json_bytes_1 = (out1 / "scorecard.json").read_bytes()
            json_bytes_2 = (out2 / "scorecard.json").read_bytes()
            md_bytes_1 = (out1 / "SCORECARD.md").read_bytes()
            md_bytes_2 = (out2 / "SCORECARD.md").read_bytes()

            self.assertEqual(json_bytes_1, json_bytes_2)
            self.assertEqual(md_bytes_1, md_bytes_2)
            self.assertEqual(hashlib.sha256(json_bytes_1).hexdigest(), hashlib.sha256(json_bytes_2).hexdigest())
            self.assertEqual(hashlib.sha256(md_bytes_1).hexdigest(), hashlib.sha256(md_bytes_2).hexdigest())
            self.assertNotIn(b"\r\n", json_bytes_1)
            self.assertNotIn(b"\r\n", md_bytes_1)

            parsed = json.loads(json_bytes_1.decode("utf-8"))
            self.assertEqual(parsed["as_of_utc"], "2026-12-30T12:45:00Z")
            self.assertEqual(parsed["verdict"], "GO")
            self.assertEqual(parsed["total_score"], 100.0)

    def test_global_sha256_independent_recomputation_and_tamper_detection(self) -> None:
        """独立复算 global_sha256 通过，且篡改任意字段后复算必然失配。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ev_dir = root / "evidence"
            out_dir = root / "out"
            _write_json(ev_dir / "bundle.json", {"gates": list(reversed(_sample_gates()))})

            rc = scorecard_mod.main(["--evidence-dir", str(ev_dir), "--output-dir", str(out_dir)])
            self.assertEqual(rc, 0)
            payload = json.loads((out_dir / "scorecard.json").read_text(encoding="utf-8"))

            body_without_sha = {k: v for k, v in payload.items() if k != "global_sha256"}
            canonical = json.dumps(body_without_sha, sort_keys=True, indent=2, ensure_ascii=False) + "\n"
            expected_sha = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
            self.assertEqual(payload["global_sha256"], expected_sha)
            self.assertTrue(scorecard_mod.verify_scorecard_integrity(payload))

            tampered_score = copy.deepcopy(payload)
            tampered_score["total_score"] = 99.9
            self.assertFalse(scorecard_mod.verify_scorecard_integrity(tampered_score))

            tampered_gate = copy.deepcopy(payload)
            tampered_gate["gates"][0]["status"] = "fail"
            self.assertFalse(scorecard_mod.verify_scorecard_integrity(tampered_gate))

            tampered_ts = copy.deepcopy(payload)
            tampered_ts["as_of_utc"] = "2026-12-31T00:00:00Z"
            self.assertFalse(scorecard_mod.verify_scorecard_integrity(tampered_ts))

    def test_baseline_score_regression_triggers_blocked_and_nonzero_exit(self) -> None:
        """注入历史基线分数下降（如 100.0 -> 99.5）时准确输出 delta 并触发 NO-GO (BLOCKED) 与非零退出码。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base_ev = root / "base_ev"
            base_out = root / "base_out"
            _write_json(base_ev / "gates.json", {"gates": _sample_gates()})
            self.assertEqual(scorecard_mod.main(["--evidence-dir", str(base_ev), "--output-dir", str(base_out)]), 0)
            baseline_json = base_out / "scorecard.json"

            curr_ev = root / "curr_ev"
            curr_out = root / "curr_out"
            regressed_gates = _sample_gates()
            regressed_gates[2]["score"] = 97.5  # performance weight 0.20 -> total drops by -0.50 (100.0 -> 99.5)
            _write_json(curr_ev / "gates.json", {"gates": regressed_gates})

            rc = scorecard_mod.main([
                "--evidence-dir", str(curr_ev),
                "--output-dir", str(curr_out),
                "--baseline-scorecard", str(baseline_json),
            ])
            self.assertNotEqual(rc, 0)

            payload = json.loads((curr_out / "scorecard.json").read_text(encoding="utf-8"))
            self.assertEqual(payload["verdict"], "NO-GO (BLOCKED)")
            self.assertEqual(payload["total_score"], 99.5)
            self.assertEqual(payload["baseline_diff"]["total_score_delta"], -0.5)
            self.assertEqual(payload["baseline_diff"]["pillar_deltas"]["performance"], -2.5)
            kinds = {item["kind"] for item in payload["regression_findings"]}
            self.assertIn("total_score_regression", kinds)
            self.assertIn("pillar_score_regression", kinds)
            self.assertIn("gate_score_regression", kinds)

            md_text = (curr_out / "SCORECARD.md").read_text(encoding="utf-8")
            self.assertIn("NO-GO (BLOCKED)", md_text)
            self.assertIn("-0.50", md_text)
            self.assertIn("-2.50", md_text)

    def test_baseline_gate_degradation_and_silent_deletion_blocked(self) -> None:
        """历史通过门禁退化为 fail 或被静默删除时均强制触发 NO-GO (BLOCKED) 与非零退出码。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base_ev = root / "base_ev"
            base_out = root / "base_out"
            _write_json(base_ev / "gates.json", {"gates": _sample_gates()})
            self.assertEqual(scorecard_mod.main(["--evidence-dir", str(base_ev), "--output-dir", str(base_out)]), 0)
            baseline_json = base_out / "scorecard.json"

            # Case A: pass -> fail
            fail_ev = root / "fail_ev"
            fail_out = root / "fail_out"
            degraded = _sample_gates()
            degraded[1]["status"] = "fail"
            degraded[1]["reason"] = "anti-cheat regression"
            _write_json(fail_ev / "gates.json", {"gates": degraded})
            rc_fail = scorecard_mod.main([
                "--evidence-dir", str(fail_ev),
                "--output-dir", str(fail_out),
                "--baseline-scorecard", str(baseline_json),
            ])
            self.assertEqual(rc_fail, 1)
            fail_doc = json.loads((fail_out / "scorecard.json").read_text(encoding="utf-8"))
            self.assertEqual(fail_doc["verdict"], "NO-GO (BLOCKED)")
            self.assertIn("gate_status_regression", {f["kind"] for f in fail_doc["regression_findings"]})

            # Case B: silent deletion of a historical gate
            del_ev = root / "del_ev"
            del_out = root / "del_out"
            deleted = _sample_gates()[:-1]
            _write_json(del_ev / "gates.json", {"gates": deleted})
            rc_del = scorecard_mod.main([
                "--evidence-dir", str(del_ev),
                "--output-dir", str(del_out),
                "--baseline-scorecard", str(baseline_json),
            ])
            self.assertEqual(rc_del, 1)
            del_doc = json.loads((del_out / "scorecard.json").read_text(encoding="utf-8"))
            self.assertEqual(del_doc["verdict"], "NO-GO (BLOCKED)")
            self.assertIn("gate_silently_deleted", {f["kind"] for f in del_doc["regression_findings"]})

    def test_tampered_baseline_scorecard_rejected(self) -> None:
        """历史基线 scorecard.json 自身 global_sha256 被篡改时立即阻断。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ev_dir = root / "ev"
            base_out = root / "base_out"
            curr_out = root / "curr_out"
            _write_json(ev_dir / "gates.json", {"gates": _sample_gates()})
            self.assertEqual(scorecard_mod.main(["--evidence-dir", str(ev_dir), "--output-dir", str(base_out)]), 0)

            tampered_base = json.loads((base_out / "scorecard.json").read_text(encoding="utf-8"))
            tampered_base["total_score"] = 90.0
            tampered_path = root / "tampered_baseline.json"
            _write_json(tampered_path, tampered_base)

            rc = scorecard_mod.main([
                "--evidence-dir", str(ev_dir),
                "--output-dir", str(curr_out),
                "--baseline-scorecard", str(tampered_path),
            ])
            self.assertEqual(rc, 1)
            doc = json.loads((curr_out / "scorecard.json").read_text(encoding="utf-8"))
            self.assertEqual(doc["verdict"], "NO-GO (BLOCKED)")
            self.assertEqual(doc["baseline_diff"]["status"], "TAMPERED")
            self.assertIn("baseline_sha256_mismatch", {f["kind"] for f in doc["regression_findings"]})

    def test_markdown_fixed_sections_and_no_ephemeral_paths(self) -> None:
        """SCORECARD.md 按固定五章渲染，且不泄露任何临时目录绝对路径。"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ev_dir = root / "evidence"
            out_dir = root / "out"
            _write_json(ev_dir / "gates.json", {"gates": _sample_gates()})
            self.assertEqual(scorecard_mod.main(["--evidence-dir", str(ev_dir), "--output-dir", str(out_dir)]), 0)

            md_text = (out_dir / "SCORECARD.md").read_text(encoding="utf-8")
            json_text = (out_dir / "scorecard.json").read_text(encoding="utf-8")
            headings = [
                "## 1. 终极发布裁决与全局 SHA-256 冻结凭证",
                "## 2. 四大作战维度短板雷达表",
                "## 3. 红黑榜",
                "## 4. 阻断根因逐条定位",
                "## 5. 一键复验命令",
            ]
            positions = [md_text.index(h) for h in headings]
            self.assertEqual(positions, sorted(positions))
            self.assertNotIn(str(root), md_text)
            self.assertNotIn(str(root), json_text)

    def test_forbids_bypass_flags_and_missing_timestamp(self) -> None:
        """拒绝 --ignore-regression / --update-baseline-on-fail 绕过开关，且缺时间戳时不回退墙钟。"""
        parser = scorecard_mod.build_arg_parser()
        for forbidden in ("--ignore-regression", "--update-baseline-on-fail"):
            with contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as ctx:
                    parser.parse_args(["--evidence-dir", "ev", "--output-dir", "out", forbidden])
            self.assertNotEqual(ctx.exception.code, 0)

        with tempfile.TemporaryDirectory() as tmp:
            ev_dir = Path(tmp) / "ev"
            gates = _sample_gates()
            for gate in gates:
                gate["timestamp_utc"] = ""
            _write_json(ev_dir / "gates.json", {"gates": gates})
            with self.assertRaises(ValueError):
                scorecard_mod.build_scorecard(ev_dir)


if __name__ == "__main__":
    unittest.main()
