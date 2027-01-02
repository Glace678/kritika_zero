#!/usr/bin/env python3
# 【模块职责】验证 L106 切图纪元闸门接线检测、三方加载期白名单漂移比对与正负向合成夹具。
# 【上游入口与下游输出】调用 l106_loading_gate_drift_audit 对真实仓与临时夹具执行只读静态审计并断言结果。
# 【线程模型与不变量】仅在临时目录创建合成 Java 文件，对真实仓库严格只读，零修改任何服务端源码。
# 【安全修改指南】扩展告警或图谱格式后，同步补充对应正反例并运行 unittest 全量验证。

from __future__ import annotations

import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l106_loading_gate_drift_audit as audit

EXPECTED_EXTRA_OPCODES = [4761, 38875, 46725, 53506, 58300, 63239]

_BASE_LOADING_OPCODES = (
    ("OP_STAGE_LOAD_REQUEST", 65175),
    ("OP_STAGE_LOAD_REPORT", 36188),
    ("OP_ACTORS_LOADED", 36915),
    ("OP_SYNC_PROGRESS", 2828),
    ("OP_STAGE_ENTER_MID", 53775),
    ("OP_RETURN_VILLAGE", 37951),
    ("OP_REQUEST_SERVER_TIME", 43611),
    ("OP_LOGOFF", 0x7B9C),
)


def _render_opcode_catalog(extra_consts: tuple[tuple[str, int], ...] = ()) -> str:
    items = _BASE_LOADING_OPCODES + extra_consts
    const_lines = [f"  static final int {name} = {val};" for name, val in items]
    case_names = ", ".join(name for name, _ in items)
    return (
        "package org.jfzr.handler;\n"
        "final class OpcodeCatalog {\n"
        + "\n".join(const_lines)
        + "\n  static boolean isAllowedDuringLoading(int opcode) {\n"
        + f"    return switch (opcode) {{\n      case {case_names} -> true;\n"
        + "      default -> false;\n    };\n  }\n}\n"
    )


def _render_scene_transition_gate(extra_consts: tuple[tuple[str, int], ...] = ()) -> str:
    items = _BASE_LOADING_OPCODES + extra_consts
    const_lines = [f"  private static final int {name} = {val};" for name, val in items]
    case_names = ", ".join(name for name, _ in items)
    return (
        "package org.jfzr.gateway;\n"
        "public final class SceneTransitionGate {\n"
        + "\n".join(const_lines)
        + "\n  public static boolean isLoadingAllowedOpcode(int opcode) {\n"
        + f"    return switch (opcode) {{\n      case {case_names} -> true;\n"
        + "      default -> false;\n    };\n  }\n"
        + "  public void beginTransition(Object s) {}\n"
        + "  public void commitTransition(Object s) {}\n"
        + "  public void validateInFlight(Object s) {}\n"
        + "}\n"
    )


def _render_request_group(extra_literals: tuple[str, ...] = ()) -> str:
    literals = [str(val) for _, val in _BASE_LOADING_OPCODES] + list(extra_literals)
    cases = ", ".join(literals)
    return (
        "package org.jfzr.gateway;\n"
        "public final class RequestGroup {\n"
        "  public static final class Compatibility {\n"
        "    private static boolean isAllowedDuringLoading(int opcode) {\n"
        f"      return switch (opcode) {{\n        case {cases} -> true;\n"
        "        default -> false;\n      };\n    }\n  }\n}\n"
    )


def _write_synthetic_repo(
    root: Path,
    *,
    gate_extra: tuple[tuple[str, int], ...] = (),
    compat_extra: tuple[str, ...] = (),
    handler_body: str = "",
    stage_router_body: str = "",
) -> Path:
    java_root = root / "server-source/src/main/java"
    files = {
        "org/jfzr/handler/OpcodeCatalog.java": _render_opcode_catalog(),
        "org/jfzr/gateway/SceneTransitionGate.java": _render_scene_transition_gate(gate_extra),
        "org/jfzr/gateway/RequestGroup.java": _render_request_group(compat_extra),
        "org/jfzr/gateway/SceneOwnership.java": (
            "package org.jfzr.gateway;\n"
            "public final class SceneOwnership {\n"
            "  public static boolean verifyWithEpoch(SceneTransitionGate g, Object s) {\n"
            "    g.validateInFlight(s);\n    return true;\n  }\n}\n"
        ),
        "org/jfzr/handler/GameHandler.java": (
            f"package org.jfzr.handler;\npublic final class GameHandler {{\n{handler_body}\n}}\n"
        ),
        "org/jfzr/handler/StageLifecycleRouter.java": (
            f"package org.jfzr.handler;\npublic final class StageLifecycleRouter {{\n{stage_router_body}\n}}\n"
        ),
        "org/jfzr/economy/EconomyPacketRouter.java": (
            "package org.jfzr.economy;\nimport org.jfzr.gateway.RequestGroup;\n"
            "public final class EconomyPacketRouter {\n"
            "  private static final RequestGroup.Compatibility INDEX = new RequestGroup.Compatibility();\n}\n"
        ),
    }
    for rel, content in files.items():
        target = java_root / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
    return root / "server-source"


class TestL106LoadingGateDriftAudit(unittest.TestCase):
    def test_real_repo_readonly_snapshot_regression(self) -> None:
        report = audit.run_audit(REPO_ROOT / "server-source")

        self.assertEqual(report["opcode_catalog_loading_allowed_count"], 8)
        self.assertEqual(report["scene_transition_gate_loading_allowed_count"], 14)
        self.assertEqual(report["request_group_loading_allowed_count"], 14)
        self.assertEqual(report["extra_opcodes"], EXPECTED_EXTRA_OPCODES)
        self.assertEqual(report["production_business_callers"], [])

        inst_files = {(item["file"], item["line"]) for item in report["request_group_compatibility_instantiations"]}
        self.assertIn(("org/jfzr/economy/EconomyPacketRouter.java", 57), inst_files)
        self.assertIn(("org/jfzr/feature/P4FeatureRouter.java", 25), inst_files)

        internal_refs = report["internal_wrapper_references"]
        self.assertTrue(any(r["symbol"] == "validateInFlight" for r in internal_refs))

        alert_codes = {a["code"] for a in report["alerts"]}
        self.assertEqual(alert_codes, {"LOADING_WHITELIST_DRIFT", "EPOCH_GATE_DISCONNECTED"})

    def test_cli_json_dot_and_mermaid_outputs(self) -> None:
        for fmt in ("json", "dot", "mermaid"):
            buf = io.StringIO()
            with patch.object(sys, "stdout", buf):
                exit_code = audit.main(
                    ["--repo", str(REPO_ROOT / "server-source"), "--format", fmt],
                )
            self.assertEqual(exit_code, 0)
            output = buf.getvalue()
            if fmt == "json":
                payload = json.loads(output)
                self.assertEqual(payload["extra_opcodes"], EXPECTED_EXTRA_OPCODES)
            elif fmt == "dot":
                self.assertIn("digraph L106LoadingGateDrift", output)
                self.assertIn("STAGE_LOADING -> LOADING_DRIFT_BYPASS", output)
            else:
                self.assertIn("flowchart LR", output)
                self.assertIn("STAGE_LOADING -->", output)

    def test_synthetic_positive_fixture_zero_alerts(self) -> None:
        handler_body = (
            "  void onPacket(Object s) {\n"
            "    SceneOwnership.verifyWithEpoch(SceneTransitionGate.DEFAULT, s);\n"
            "  }"
        )
        router_body = (
            "  void enterStage(Object s) {\n"
            "    SceneTransitionGate.DEFAULT.beginTransition(s);\n"
            "  }\n"
            "  void finishLoad(Object s) {\n"
            "    SceneTransitionGate.DEFAULT.commitTransition(s);\n"
            "  }"
        )
        with tempfile.TemporaryDirectory() as tmp:
            server_src = _write_synthetic_repo(
                Path(tmp), handler_body=handler_body, stage_router_body=router_body,
            )
            report = audit.run_audit(server_src)

        self.assertEqual(report["alert_count"], 0)
        self.assertEqual(report["alerts"], [])
        self.assertEqual(report["extra_opcodes"], [])
        self.assertEqual(report["opcode_catalog_loading_allowed_count"], 8)
        self.assertEqual(report["scene_transition_gate_loading_allowed_count"], 8)
        self.assertEqual(report["request_group_loading_allowed_count"], 8)
        self.assertEqual(report["caller_symbol_counts"]["beginTransition"], 1)
        self.assertEqual(report["caller_symbol_counts"]["commitTransition"], 1)
        self.assertEqual(report["caller_symbol_counts"]["verifyWithEpoch"], 1)
        self.assertIn("EPOCH_VERIFIED", report["graph_fragments"]["dot"])
        self.assertIn("EPOCH_VERIFIED", report["graph_fragments"]["mermaid"])

    def test_synthetic_negative_single_party_high_risk_opcode_drift(self) -> None:
        handler_body = (
            "  void onPacket(Object s) {\n"
            "    SceneOwnership.verifyWithEpoch(SceneTransitionGate.DEFAULT, s);\n"
            "  }"
        )
        router_body = (
            "  void enter(Object s) { SceneTransitionGate.DEFAULT.beginTransition(s); }\n"
            "  void done(Object s) { SceneTransitionGate.DEFAULT.commitTransition(s); }"
        )
        with tempfile.TemporaryDirectory() as tmp:
            server_src = _write_synthetic_repo(
                Path(tmp),
                compat_extra=("0xE61E",),
                handler_body=handler_body,
                stage_router_body=router_body,
            )
            report = audit.run_audit(server_src)

        self.assertEqual(report["extra_opcodes"], [0xE61E])
        self.assertEqual(report["alert_count"], 1)
        alert = report["alerts"][0]
        self.assertEqual(alert["code"], "LOADING_WHITELIST_DRIFT")
        self.assertIn("0xE61E", alert["shortest_drift_path"][-1])

    def test_synthetic_negative_missing_commit_transition_and_comment_isolation(self) -> None:
        handler_body = (
            "  // SceneTransitionGate.DEFAULT.commitTransition(s);\n"
            "  void onPacket(Object s) {\n"
            '    String note = "commitTransition(s)";\n'
            "    SceneOwnership.verifyWithEpoch(SceneTransitionGate.DEFAULT, s);\n"
            "  }"
        )
        router_body = (
            "  void enter(Object s) { SceneTransitionGate.DEFAULT.beginTransition(s); }"
        )
        with tempfile.TemporaryDirectory() as tmp:
            server_src = _write_synthetic_repo(
                Path(tmp), handler_body=handler_body, stage_router_body=router_body,
            )
            report = audit.run_audit(server_src)

        self.assertEqual(report["caller_symbol_counts"]["beginTransition"], 1)
        self.assertEqual(report["caller_symbol_counts"]["commitTransition"], 0)
        self.assertEqual(report["missing_lifecycle_hooks"], ["commitTransition"])
        self.assertEqual(report["alert_count"], 1)
        alert = report["alerts"][0]
        self.assertEqual(alert["code"], "EPOCH_LIFECYCLE_INCOMPLETE")
        self.assertEqual(
            alert["shortest_drift_path"],
            ["STAGE_LOADING", "MISSING_HOOK:commitTransition"],
        )


if __name__ == "__main__":
    unittest.main()
