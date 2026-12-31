# 【模块职责】验证 L103 全仓 C2S 路由引用图与三级幽灵指令分类审计器的基线召回、误报率与合成样本检测。
# 【上游入口与下游输出】调用 l103_c2s_ghost_auditor.py 对真实仓库与临时合成仓库执行审计并断言结果。
# 【线程模型与不变量】所有合成测试均在 pytest tmp_path 隔离目录执行，绝不触碰任何存量服务端源码。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 pytest -v tools/protocol_auditor/l103_test_c2s_ghost_auditor.py。

from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_ghost_auditor as auditor  # noqa: E402


def test_real_repo_full_c2s_audit_baseline_and_37_ghosts() -> None:
    result = auditor.run_audit(REPO_ROOT)
    baseline = result["baseline"]
    summary = result["summary"]
    tiers = result["tiers"]

    assert baseline["total_entries"] == 1614
    assert baseline["unique_opcodes"] == 1596
    assert summary["c2s_total"] == 703
    assert baseline["c2s_unique_opcodes"] == 699
    assert summary["ghost_total"] == 37
    assert summary["routed_c2s"] == 703 - 37

    assert summary["tier_counts"]["zero_ref_business"] == 9
    assert summary["tier_counts"]["mismatched_opcode"] == 19
    assert summary["tier_counts"]["devenv_debug"] == 9

    zero_names = {item["short_name"] for item in tiers["zero_ref_business"]}
    assert {"RequestResetDailyTodo", "GetSiegeOwners", "GetSiegeBidList"}.issubset(zero_names)

    mismatched_by_name = {item["short_name"]: item for item in tiers["mismatched_opcode"]}
    assert "ChargeCash" in mismatched_by_name
    assert mismatched_by_name["ChargeCash"]["opcode"] == 0x0561
    assert mismatched_by_name["ChargeCash"]["mismatched_registrations"][0]["registered_opcode"] == 0x890F

    assert "RequestSendPetition" in mismatched_by_name
    assert mismatched_by_name["RequestSendPetition"]["opcode"] == 0xCF2E
    assert mismatched_by_name["RequestSendPetition"]["mismatched_registrations"][0]["registered_opcode"] == 0xC50F

    devenv_names = {item["short_name"] for item in tiers["devenv_debug"]}
    assert "Cheat" in devenv_names

    excluded = set(result["scan_scope"]["excluded_metadata_files"])
    assert {
        "handler/OpcodeCatalog.java",
        "protocol/OpcodeRegistry.java",
        "protocol/ClientUplinkTable.java",
    }.issubset(excluded)


def test_real_repo_registration_mismatches_include_use_soul_stone() -> None:
    result = auditor.run_audit(REPO_ROOT)
    by_name = {item["short_name"]: item for item in result["registration_mismatches"]}

    assert "UseSoulStone" in by_name
    assert by_name["UseSoulStone"]["official_opcode"] == 0x4498
    assert by_name["UseSoulStone"]["registrations"][0]["source"] == "Phase9Wire.java"
    assert by_name["UseSoulStone"]["registrations"][0]["registered_opcode"] == 0x4496

    assert "RequestSendPetition" in by_name
    assert by_name["RequestSendPetition"]["official_opcode"] == 0xCF2E
    assert by_name["RequestSendPetition"]["registrations"][0]["registered_opcode"] == 0xC50F


def test_minimal_frame_header_and_hash_formula() -> None:
    # ChargeCash = 0x0561 -> LE bytes: 06 00 E0 55 61 05
    assert auditor.build_minimal_frame_hex(0x0561) == "06 00 E0 55 61 05"
    assert auditor.build_minimal_frame_hex(0xCF2E) == "06 00 E0 55 2E CF"
    assert auditor.opcode_of("Apple::Protocol::ToServer::CashShopSystem::ChargeCash") == 0x0561
    assert auditor.opcode_of("Apple::Protocol::ToServer::PetitionSystem::RequestSendPetition") == 0xCF2E
    assert auditor.opcode_of("Apple::Protocol::ToServer::CollectionSystem::UseSoulStone") == 0x4498


def _write_synth_resources(res: Path) -> None:
    op_idof = auditor.opcode_of("Apple::Protocol::ToServer::SynthSystem::RoutedByIdOf")
    op_hashof = auditor.opcode_of("Apple::Protocol::ToServer::SynthSystem::RoutedByHashOf")
    op_hash16 = auditor.opcode_hash16("SynthHash16Tag")

    (res / "opcodes.csv").write_text(
        "\n".join(
            [
                "# synthetic opcodes",
                "0x1111,Apple::Protocol::ToServer::SynthSystem::RoutedByHex,C2S,formula-verified,test",
                "0x1234,Apple::Protocol::ToServer::SynthSystem::RoutedByCaseDec,C2S,formula-verified,test",
                "0x1337,Apple::Protocol::ToServer::SynthSystem::RoutedByCatalogConst,C2S,formula-verified,test",
                f"0x{op_idof:04X},Apple::Protocol::ToServer::SynthSystem::RoutedByIdOf,C2S,formula-verified,test",
                f"0x{op_hashof:04X},Apple::Protocol::ToServer::SynthSystem::RoutedByHashOf,C2S,formula-verified,test",
                f"0x{op_hash16:04X},Apple::Protocol::ToServer::SynthSystem::RoutedByHash16,C2S,formula-verified,test",
                "0x2222,Apple::Protocol::ToServer::SynthSystem::RoutedByP12,C2S,formula-verified,test",
                "0x3333,Apple::Protocol::ToServer::SynthSystem::RoutedByPhase9,C2S,formula-verified,test",
                "0xAAAA,Apple::Protocol::ToServer::SynthSystem::GhostZeroRef,C2S,formula-verified,test",
                "0xBBBB,Apple::Protocol::ToServer::SynthSystem::GhostOnlyInMetadata,C2S,formula-verified,test",
                "0xCCCC,Apple::Protocol::ToServer::SynthSystem::GhostMismatchP12,C2S,formula-verified,test",
                "0xDDDD,Apple::Protocol::ToServer::PetitionSystem::GhostMismatchP9,C2S,formula-verified,test",
                "0xEEEE,Apple::Protocol::ToServer::DevEnvSystem::GhostDevEnv,C2S,formula-verified,test",
                "0x9999,Apple::Protocol::FromServer::SynthSystem::SomeS2C,S2C,formula-verified,test",
            ]
        )
        + "\n",
        encoding="utf-8",
    )
    (res / "p12_wire_schemas.tsv").write_text(
        "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\n"
        f"{0x2222}\t0\t1\tSynthSystem\tRoutedByP12\tNONE\n"
        f"{0xCCCD}\t0\t1\tSynthSystem\tGhostMismatchP12\tNONE\n",
        encoding="utf-8",
    )


def _write_synth_java(java: Path) -> None:
    (java / "protocol" / "Phase9Wire.java").write_text(
        "package org.jfzr.protocol;\npublic final class Phase9Wire {\n  static {\n"
        '    add(0x3333, "Synth", "RoutedByPhase9", "", 0x0000);\n'
        '    add(0xDDDE, "Petition", "GhostMismatchP9", "", 0x0000);\n  }\n}\n',
        encoding="utf-8",
    )
    (java / "handler" / "OpcodeCatalog.java").write_text(
        "package org.jfzr.handler;\nfinal class OpcodeCatalog {\n"
        "  static final int OP_USED = 0x1337;\n"
        "  static final int OP_UNUSED_METADATA_ONLY = 0xBBBB;\n}\n",
        encoding="utf-8",
    )
    (java / "protocol" / "ClientUplinkTable.java").write_text(
        "package org.jfzr.protocol;\npublic final class ClientUplinkTable {\n"
        '  static { put(0xBBBB, 1, "ToServer::SynthSystem::GhostOnlyInMetadata", "meta"); }\n}\n',
        encoding="utf-8",
    )
    (java / "protocol" / "OpcodeRegistry.java").write_text(
        "package org.jfzr.protocol;\npublic final class OpcodeRegistry {}\n",
        encoding="utf-8",
    )
    (java / "handler" / "SynthRouter.java").write_text(
        "package org.jfzr.handler;\npublic final class SynthRouter {\n"
        "  // Commented out ghost 0xAAAA should NOT count as routed!\n"
        "  /* 0xBBBB also commented out */\n"
        "  void dispatch(int op) {\n    if (op == 0x1111) return;\n"
        "    switch (op) {\n      case 4660 -> {} // 0x1234\n      case OP_USED -> {}\n    }\n"
        '    int a = OpcodeRegistry.idOf("Apple::Protocol::ToServer::SynthSystem::RoutedByIdOf");\n'
        '    int b = OpcodeHash.of("ToServer", "SynthSystem", "RoutedByHashOf");\n'
        '    int c = OpcodeHash.hash16("SynthHash16Tag");\n  }\n}\n',
        encoding="utf-8",
    )


def _build_synthetic_repo(root: Path) -> None:
    res = root / "server-source" / "src" / "main" / "resources"
    java = root / "server-source" / "src" / "main" / "java" / "org" / "jfzr"
    (java / "handler").mkdir(parents=True)
    (java / "protocol").mkdir(parents=True)
    res.mkdir(parents=True)
    _write_synth_resources(res)
    _write_synth_java(java)


def test_synthetic_ghost_injection_100pct_recall_and_zero_false_positives(tmp_path: Path) -> None:
    _build_synthetic_repo(tmp_path)
    result = auditor.run_audit(tmp_path)
    summary = result["summary"]
    tiers = result["tiers"]

    assert summary["c2s_total"] == 13
    assert summary["routed_c2s"] == 8
    assert summary["ghost_total"] == 5

    zero_names = {g["short_name"] for g in tiers["zero_ref_business"]}
    mismatch_names = {g["short_name"] for g in tiers["mismatched_opcode"]}
    devenv_names = {g["short_name"] for g in tiers["devenv_debug"]}

    assert zero_names == {"GhostZeroRef", "GhostOnlyInMetadata"}
    assert mismatch_names == {"GhostMismatchP12", "GhostMismatchP9"}
    assert devenv_names == {"GhostDevEnv"}

    expected_ghosts = {
        "GhostZeroRef",
        "GhostOnlyInMetadata",
        "GhostMismatchP12",
        "GhostMismatchP9",
        "GhostDevEnv",
    }
    detected_ghosts = {g["short_name"] for g in result["ghosts"]}
    recall = len(expected_ghosts & detected_ghosts) / len(expected_ghosts)
    false_positive_rate = len(detected_ghosts - expected_ghosts) / max(len(detected_ghosts), 1)
    assert recall == 1.0
    assert false_positive_rate <= 0.02


def test_cli_outputs_json_and_markdown_and_ci_gate(tmp_path: Path) -> None:
    json_out = tmp_path / "l103_audit.json"
    md_out = tmp_path / "l103_audit.md"

    rc_ok = auditor.main(
        ["--repo-root", str(REPO_ROOT), "--json-out", str(json_out), "--md-out", str(md_out)]
    )
    assert rc_ok == 0
    assert json_out.exists()
    assert md_out.exists()

    data = json.loads(json_out.read_text(encoding="utf-8"))
    assert data["summary"]["c2s_total"] == 703
    assert data["summary"]["ghost_total"] == 37

    md_text = md_out.read_text(encoding="utf-8")
    assert "ChargeCash" in md_text
    assert "RequestSendPetition" in md_text
    assert "UseSoulStone" in md_text
    assert "06 00 E0 55 61 05" in md_text
    assert "DevEnvSystem" in md_text

    rc_gate = auditor.main(["--repo-root", str(REPO_ROOT), "--fail-on-ghosts"])
    assert rc_gate == 1
