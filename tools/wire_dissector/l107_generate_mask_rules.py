# 【模块职责】从 p12_s2c_catalog.tsv 与核心黄金回路契约确定性生成并核验 l107_mask_rules.json。
# 【上游入口与下游输出】读取 server-source/src/main/resources/p12_s2c_catalog.tsv，写出并验证声明式掩码规则与覆盖率指标。
# 【线程模型与不变量】单次顺序扫描，输出按 (direction, opcode_id, rule_id) 稳定排序；不修改任何服务端源码或目录表。
# 【安全修改指南（供人类与轻量 AI 阅读）】目录表新增动态字段后重跑本脚本 --write --verify，确保覆盖率维持 100%。
"""Generate and verify l107_golden_fixtures/l107_mask_rules.json from p12_s2c_catalog.tsv."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
DEFAULT_CATALOG = REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv"
DEFAULT_RULES = HERE / "l107_golden_fixtures/l107_mask_rules.json"

if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from l107_wire_primitives import DATETIME_TYPE_TAG, hash16  # noqa: E402


def _config_end_rules() -> list[dict]:
    server_time_tag = hash16("ServerTime")
    specs = (
        (0xFF7A, "ConfigurationEnd_EventInfos", 5),
        (0x5BC5, "ConfigurationEnd_PeriodEventInfos", 7),
        (0xF6BC, "ConfigurationEnd_EventNoticeInfos", 9),
    )
    return [
        {
            "rule_id": f"core_0x{op:04X}_ServerTime",
            "direction": "S2C",
            "opcode_id": op,
            "opcode_hex": f"0x{op:04X}",
            "message_name": msg,
            "kind": "datetime_tag",
            "tag16": server_time_tag,
            "type16": DATETIME_TYPE_TAG,
            "required": True,
            "guard": {"type": "apple_datetime_u64", "allow_zero": False},
            "action": "zero",
            "reason": f"LoginBusinessFrames.byIndex({idx}) emits live LobbyAccountViews.now() ServerTime",
        }
        for op, msg, idx in specs
    ]


def _logon_rules() -> list[dict]:
    dt_fields = (
        ("ReturnExpiration", "ReturneeInfo expiration timestamp in 0x57B6 LogOn"),
        ("MembershipExpiration", "Membership expiration timestamp in 0x57B6 LogOn"),
        ("Created", "Account creation timestamp in 0x57B6 LogOn"),
        ("BlockExpiration", "Account block expiration timestamp in 0x57B6 LogOn"),
        ("BlockGradeExpiration", "Block grade expiration timestamp in 0x57B6 LogOn"),
        ("AttendTime", "Attendance timestamp(s) in 0x57B6 LogOn"),
        ("SecondPasswordResetDateTime", "Second password reset timestamp in 0x57B6 LogOn"),
        ("ExpirationTime", "Redraw card expiration timestamp(s) in 0x57B6 LogOn"),
    )
    rules: list[dict] = [
        {
            "rule_id": "core_0x57B6_VipInfo_vipPointUpdateTime",
            "direction": "S2C",
            "opcode_id": 0x57B6,
            "opcode_hex": "0x57B6",
            "message_name": "LogOn",
            "kind": "struct_field_offset",
            "struct_tag16": hash16("VipInfo"),
            "struct_type16": hash16("Apple::VipInfo"),
            "after_header_layout": ["u32", "u32", "wstring"],
            "target_kind": "wstring",
            "canonical_char_len": 19,
            "required": True,
            "guard": {"type": "iso_datetime_utf16le"},
            "action": "zero",
            "reason": "LobbyAccountViews.readVip formats LocalDateTime.now() as ISO_LOCAL_DATE_TIME",
        }
    ]
    for fname, reason in dt_fields:
        rules.append(
            {
                "rule_id": f"core_0x57B6_dt_{fname}",
                "direction": "S2C",
                "opcode_id": 0x57B6,
                "opcode_hex": "0x57B6",
                "message_name": "LogOn",
                "kind": "datetime_tag",
                "tag16": hash16(fname),
                "type16": DATETIME_TYPE_TAG,
                "required": False,
                "guard": {"type": "apple_datetime_u64", "allow_zero": True},
                "action": "zero",
                "reason": reason,
            }
        )
    return rules


def _allow_switch_rules() -> list[dict]:
    return [
        {
            "rule_id": "core_0x706C_AllowSwitchChannel_sessionKey",
            "direction": "S2C",
            "opcode_id": 0x706C,
            "opcode_hex": "0x706C",
            "message_name": "AllowSwitchChannel",
            "kind": "positional_wstring",
            "prefix_layout": ["u32", "wstring", "wstring"],
            "required": True,
            "guard": {"type": "uuid_utf16le", "allow_nil": False},
            "action": "zero",
            "reason": "AccountRegistry.issue generates random 36-char UUID sessionKey per switch",
        },
        {
            "rule_id": "core_0x706C_AllowSwitchChannel_stagePort",
            "direction": "S2C",
            "opcode_id": 0x706C,
            "opcode_hex": "0x706C",
            "message_name": "AllowSwitchChannel",
            "kind": "struct_field_offset",
            "struct_tag16": hash16("item_0"),
            "struct_type16": hash16("AllM::Net::Address"),
            "after_header_layout": ["narrow"],
            "target_kind": "scalar",
            "width": 2,
            "required": False,
            "guard": {"type": "port_u16"},
            "action": "zero",
            "reason": "Sandbox launcher allocates random free -Djfzr.port.game per isolated run",
        },
    ]


def _handshake_and_c2s_rules() -> list[dict]:
    return [
        {
            "rule_id": "core_0x945D_WhoAreYou_ServerTime",
            "direction": "S2C",
            "opcode_id": 0x945D,
            "opcode_hex": "0x945D",
            "message_name": "WhoAreYou",
            "kind": "fixed_offset",
            "offset": 14,
            "length": 8,
            "guard": {"type": "apple_datetime_u64", "allow_zero": False},
            "action": "zero",
            "reason": "WhoAreYou handshake carries 8-byte ServerTime at fixed body offset 14",
        },
        {
            "rule_id": "core_0xB685_SwitchChannel_C2S_sessionKey",
            "direction": "C2S",
            "opcode_id": 0xB685,
            "opcode_hex": "0xB685",
            "message_name": "SwitchChannel",
            "kind": "positional_wstring",
            "prefix_layout": ["wstring", "wstring"],
            "required": True,
            "guard": {"type": "uuid_utf16le", "allow_nil": False},
            "action": "zero",
            "reason": "C2S SwitchChannel echoes dynamic 36-char UUID sessionKey backfilled from 0x706C",
        },
    ]


def _core_golden_rules() -> list[dict]:
    """Explicit rules for core login/handshake/switch-channel golden-loop opcodes."""
    return _config_end_rules() + _logon_rules() + _allow_switch_rules() + _handshake_and_c2s_rules()


def _catalog_item_serial_rules() -> list[dict]:
    return [
        {
            "rule_id": "cat_0x3D6C_ItemSerial_PetExplorationInfo",
            "direction": "S2C",
            "opcode_id": 15724,
            "opcode_hex": "0x3D6C",
            "message_name": "PartialListPlayersDynamicInfo",
            "kind": "struct_field_offset",
            "struct_tag16": 36083,
            "struct_type16": 21775,
            "after_header_layout": [],
            "target_kind": "scalar",
            "width": 8,
            "required": False,
            "guard": {"type": "item_serial_i64", "allow_zero": True},
            "action": "normalize_item_serial",
            "reason": "PetExplorationInfo.ItemSerial (i64) normalized by base-offset sequence",
        },
        {
            "rule_id": "cat_0x9FD5_ItemSerial_SyncExplorePet",
            "direction": "S2C",
            "opcode_id": 40917,
            "opcode_hex": "0x9FD5",
            "message_name": "SyncExplorePet",
            "kind": "struct_field_offset",
            "struct_tag16": 16655,
            "struct_type16": 21775,
            "after_header_layout": [],
            "target_kind": "scalar",
            "width": 8,
            "required": True,
            "guard": {"type": "item_serial_i64", "allow_zero": True},
            "action": "normalize_item_serial",
            "reason": "SyncExplorePet Info.ItemSerial (i64) normalized by base-offset sequence",
        },
        {
            "rule_id": "cat_0xC8AD_ItemSerial_PickUpItem",
            "direction": "S2C",
            "opcode_id": 51373,
            "opcode_hex": "0xC8AD",
            "message_name": "PickUpItem",
            "kind": "fixed_offset",
            "offset": 0,
            "length": 4,
            "guard": {"type": "item_serial_i32", "allow_zero": True},
            "action": "normalize_item_serial",
            "reason": "PickUpItem leading ItemSerial (i32) normalized by base-offset sequence",
        },
    ]


def _catalog_random_fixed_rules() -> list[dict]:
    create_npc_prefix = [
        "wstring", "wstring", "wstring", "wstring",
        "i32", "i32", "i32", "i32", "u64", "u32", "u64", "u32",
    ]
    return [
        {
            "rule_id": "cat_0x5CA0_RandomNumber_RollDice",
            "direction": "S2C",
            "opcode_id": 23712,
            "opcode_hex": "0x5CA0",
            "message_name": "RollDice",
            "kind": "fixed_offset",
            "offset": 4,
            "length": 4,
            "guard": {"type": "fixed_scalar", "width": 4},
            "action": "zero",
            "reason": "RollDice emits non-deterministic RandomNumber (u32) after Result (i32)",
        },
        {
            "rule_id": "cat_0xBB4E_RandomSeed_AddBuff",
            "direction": "S2C",
            "opcode_id": 47950,
            "opcode_hex": "0xBB4E",
            "message_name": "AddBuff",
            "kind": "fixed_offset",
            "offset": 26,
            "length": 4,
            "guard": {"type": "fixed_scalar", "width": 4},
            "action": "zero",
            "reason": "AddBuff emits non-deterministic RandomSeed (i32) at fixed body offset 26",
        },
        {
            "rule_id": "cat_0x6D54_RandomSeed_CreateNpc",
            "direction": "S2C",
            "opcode_id": 27988,
            "opcode_hex": "0x6D54",
            "message_name": "CreateNpc",
            "kind": "positional_scalar",
            "prefix_layout": create_npc_prefix,
            "width": 4,
            "required": False,
            "guard": {"type": "fixed_scalar", "width": 4},
            "action": "zero",
            "reason": "CreateNpc emits non-deterministic RandomSeed (i32) after NPC vital header",
        },
    ]


def _catalog_password_random_rules() -> list[dict]:
    channel_prefix = ["i32", "wstring", "wstring", "u32", "bool", "wstring", "wstring"]
    specs = (
        (6755, "ReturnChannelResult"),
        (45119, "JoinChannelResult"),
        (49034, "SwitchChannel"),
    )
    return [
        {
            "rule_id": f"cat_0x{op:04X}_PasswordRandomNumber_{msg}",
            "direction": "S2C",
            "opcode_id": op,
            "opcode_hex": f"0x{op:04X}",
            "message_name": msg,
            "kind": "positional_scalar",
            "prefix_layout": channel_prefix,
            "width": 8,
            "required": False,
            "guard": {"type": "fixed_scalar", "width": 8},
            "action": "zero",
            "reason": f"{msg} PasswordRandomNumber (i64) is per-session random",
        }
        for op, msg in specs
    ]


CORE_TIMESTAMP_S2C_OPCODES: frozenset[int] = frozenset((0xA425, 0x9A08, 0x8D99))


def _ts_fixed_rule(
    rule_id: str, op: int, msg: str, offset: int, *, allow_zero: bool, reason: str
) -> dict:
    return {
        "rule_id": rule_id,
        "direction": "S2C",
        "opcode_id": op,
        "opcode_hex": f"0x{op:04X}",
        "message_name": msg,
        "kind": "fixed_offset",
        "offset": offset,
        "length": 4,
        "guard": {"type": "timestamp_u32", "allow_zero": allow_zero},
        "action": "zero",
        "reason": reason,
    }


def _ts_positional_rule(
    rule_id: str, op: int, msg: str, prefix: list[str], *, allow_zero: bool, reason: str
) -> dict:
    return {
        "rule_id": rule_id,
        "direction": "S2C",
        "opcode_id": op,
        "opcode_hex": f"0x{op:04X}",
        "message_name": msg,
        "kind": "positional_scalar",
        "prefix_layout": prefix,
        "width": 4,
        "required": True,
        "guard": {"type": "timestamp_u32", "allow_zero": allow_zero},
        "action": "zero",
        "reason": reason,
    }


def _stage_and_catalog_timestamp_rules() -> list[dict]:
    """Exact 4-byte timestamp_u32 rules for stage/village live clocks and catalog TimeStamp/TickCount."""
    rules: list[dict] = [
        _ts_fixed_rule(
            "core_0x15F7_AllLoadEnd_TimeStamp", 0x15F7, "AllLoadEnd", 0, allow_zero=False,
            reason="StageLoadRouter.buildAllLoadEndBody writes 32-bit millis clock at offset 0",
        ),
        _ts_positional_rule(
            "core_0x487D_ChangeVillage_TimeStamp", 0x487D, "ChangeVillage",
            ["u32", "wstring", "wstring"], allow_zero=False,
            reason="TownTravelSync.reply writes System.currentTimeMillis() u32 after Result+VillageId+SectorId",
        ),
        _ts_positional_rule(
            "core_0xA425_JoinVillage_TimeStamp", 0xA425, "JoinVillage",
            ["u8", "u8", "wstring", "wstring"], allow_zero=False,
            reason="StageBusinessFrames.joinVillage writes live 32-bit TimeStamp after flags+VillageId+SectorId",
        ),
        _ts_positional_rule(
            "core_0x9A08_ChangeSector_TimeStamp", 0x9A08, "ChangeSector",
            ["wstring"], allow_zero=False,
            reason="StageBusinessFrames.changeSector writes live 32-bit TimeStamp after SectorId",
        ),
        _ts_positional_rule(
            "core_0x8D99_StageLoadParameters_TimeStamp", 0x8D99, "StageLoadParameters",
            ["u32", "wstring", "u32"], allow_zero=False,
            reason="StageLifecycleNativeCodec encodes TimeStamp u32 after StageHash+SectorId+Difficulty",
        ),
        _ts_fixed_rule(
            "cat_0x5847_TickCount_TempResponse", 0x5847, "TempResponse", 0, allow_zero=True,
            reason="p12_s2c_catalog.tsv TempResponse.TickCount (i32) at fixed offset 0",
        ),
        _ts_fixed_rule(
            "cat_0xA8B2_TimeStamp_PositionSyncPacket", 0xA8B2, "PositionSyncPacket", 16, allow_zero=True,
            reason="p12_s2c_catalog.tsv PositionSyncPacket.TimeStamp (i32) after Serial(4)+Position(vec3f,12)",
        ),
        _ts_fixed_rule(
            "cat_0xAC10_TimeStamp_ListCustomPackage", 0xAC10, "ListCustomPackage", 0, allow_zero=True,
            reason="p12_s2c_catalog.tsv ListCustomPackage.TimeStamp (i32) at fixed offset 0",
        ),
        _ts_fixed_rule(
            "cat_0x2BF9_TimeStamp_StartPvp", 0x2BF9, "StartPvp", 4, allow_zero=True,
            reason="p12_s2c_catalog.tsv StartPvp.TimeStamp (i32) after StageHash(4)",
        ),
        {
            "rule_id": "cat_0xC474_TimeStamp_TrialResult",
            "direction": "S2C",
            "opcode_id": 0xC474,
            "opcode_hex": "0xC474",
            "message_name": "TrialResult",
            "kind": "struct_field_offset",
            "struct_tag16": 7364,
            "struct_type16": 52878,
            "after_header_layout": ["u32", "u32", "u32", "u32", "u32", "i32", "i32"],
            "target_kind": "scalar",
            "width": 4,
            "required": False,
            "guard": {"type": "timestamp_u32", "allow_zero": True},
            "action": "zero",
            "reason": "p12_s2c_catalog.tsv TrialResult.TimeStamp (i32) after StaticEntryList(empty map)+6 scalars",
        },
    ]
    return rules


def _catalog_special_rules() -> list[dict]:
    """Exact field-aware rules for catalog ItemSerial (3 ops) and Random* (7 ops) fields."""
    return (
        _catalog_item_serial_rules()
        + _catalog_random_fixed_rules()
        + _catalog_password_random_rules()
    )


def _extract_catalog_datetime_rules(
    catalog_path: Path,
    reserved_op_tags: set[tuple[int, int]],
) -> tuple[list[dict], dict[str, int]]:
    rules: list[dict] = []
    seen_op_tag: set[tuple[int, int]] = set(reserved_op_tags)
    dt_ops: set[int] = set()
    dt_fields_total = 0
    for line in catalog_path.read_text(encoding="utf-8").splitlines()[1:]:
        parts = line.split("\t")
        if len(parts) < 8:
            continue
        opcode = int(parts[0])
        msg_name = parts[3]
        for field in parts[7].split(";"):
            fp = field.split("|")
            if len(fp) < 4:
                continue
            fname, ftype, tag16, type16 = fp[0], fp[1], int(fp[2]), int(fp[3])
            if ftype != "date_time" and type16 != DATETIME_TYPE_TAG:
                continue
            dt_ops.add(opcode)
            dt_fields_total += 1
            if (opcode, tag16) in seen_op_tag:
                continue
            seen_op_tag.add((opcode, tag16))
            rules.append(
                {
                    "rule_id": f"cat_0x{opcode:04X}_dt_{fname}_{tag16}",
                    "direction": "S2C",
                    "opcode_id": opcode,
                    "opcode_hex": f"0x{opcode:04X}",
                    "message_name": msg_name,
                    "kind": "datetime_tag",
                    "tag16": tag16,
                    "type16": DATETIME_TYPE_TAG,
                    "required": False,
                    "guard": {"type": "apple_datetime_u64", "allow_zero": True},
                    "action": "zero",
                    "reason": f"p12_s2c_catalog.tsv {msg_name}.{fname} (date_time, type16=30425)",
                }
            )
    stats = {"catalog_datetime_opcodes": len(dt_ops), "catalog_datetime_fields": dt_fields_total}
    return rules, stats


def build_rules_document(catalog_path: Path = DEFAULT_CATALOG) -> dict:
    """Build complete declarative mask rules JSON document."""
    core_rules = _core_golden_rules()
    reserved_op_tags = {
        (int(r["opcode_id"]), int(r["tag16"]))
        for r in core_rules
        if r.get("kind") == "datetime_tag" and r.get("direction") == "S2C"
    }
    cat_dt_rules, stats = _extract_catalog_datetime_rules(catalog_path, reserved_op_tags)
    ts_rules = _stage_and_catalog_timestamp_rules()
    all_rules = core_rules + _catalog_special_rules() + ts_rules + cat_dt_rules
    all_rules.sort(key=lambda r: (r["direction"], r["opcode_id"], r["rule_id"]))
    return {
        "schema_version": "l107.mask_rules.v1",
        "source_catalog": "server-source/src/main/resources/p12_s2c_catalog.tsv",
        "summary": {
            "total_rules": len(all_rules),
            "catalog_datetime_opcodes": stats["catalog_datetime_opcodes"],
            "catalog_datetime_fields": stats["catalog_datetime_fields"],
            "catalog_item_serial_opcodes": 3,
            "catalog_random_opcodes": 7,
            "timestamp_u32_opcodes": len(ts_rules),
        },
        "rules": all_rules,
    }


def compute_coverage_report(
    rules_doc: dict,
    catalog_path: Path = DEFAULT_CATALOG,
) -> dict:
    """Verify 100% coverage of catalog date_time, ItemSerial, Random*, 32-bit timestamps, and core opcodes."""
    rules_by_op: dict[int, list[dict]] = {}
    for rule in rules_doc["rules"]:
        if rule["direction"] == "S2C":
            rules_by_op.setdefault(int(rule["opcode_id"]), []).append(rule)

    dt_ops: set[int] = set()
    item_ops: set[int] = set()
    random_ops: set[int] = set()
    ts_ops: set[int] = set(CORE_TIMESTAMP_S2C_OPCODES)
    for line in catalog_path.read_text(encoding="utf-8").splitlines()[1:]:
        parts = line.split("\t")
        if len(parts) < 8:
            continue
        opcode = int(parts[0])
        for field in parts[7].split(";"):
            fp = field.split("|")
            if len(fp) < 4:
                continue
            fname, ftype, type16 = fp[0], fp[1], int(fp[3])
            if ftype == "date_time" or type16 == DATETIME_TYPE_TAG:
                dt_ops.add(opcode)
            elif "TimeStamp" in fname or "TickCount" in fname:
                ts_ops.add(opcode)
            if "ItemSerial" in fname:
                item_ops.add(opcode)
            if "Random" in fname:
                random_ops.add(opcode)

    core_s2c_ops = {0xFF7A, 0x5BC5, 0xF6BC, 0x57B6, 0x706C, 0x3D6C, 0x945D}
    required_ops = dt_ops | item_ops | random_ops | ts_ops | core_s2c_ops
    covered_ops = {
        op for op in required_ops
        if op in rules_by_op
        and (
            op not in ts_ops
            or any(r.get("guard", {}).get("type") == "timestamp_u32" for r in rules_by_op[op])
        )
    }
    missing = sorted(required_ops - covered_ops)
    pct = 100.0 if not required_ops else (len(covered_ops) * 100.0 / len(required_ops))
    return {
        "l107_s2c_dynamic_mask_coverage_pct": round(pct, 4),
        "required_opcodes": len(required_ops),
        "covered_opcodes": len(covered_ops),
        "missing_opcodes": [f"0x{op:04X}" for op in missing],
        "datetime_opcodes": len(dt_ops),
        "item_serial_opcodes": len(item_ops),
        "random_opcodes": len(random_ops),
        "timestamp_opcodes": len(ts_ops),
        "core_s2c_opcodes": len(core_s2c_ops),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate and verify L107 declarative mask rules.")
    parser.add_argument("--catalog", type=Path, default=DEFAULT_CATALOG)
    parser.add_argument("--output", type=Path, default=DEFAULT_RULES)
    parser.add_argument("--write", action="store_true", help="Write l107_mask_rules.json")
    parser.add_argument("--verify", action="store_true", help="Verify 100% catalog coverage")
    args = parser.parse_args(argv)
    doc = build_rules_document(args.catalog)
    if args.write:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(doc, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    report = compute_coverage_report(doc, args.catalog)
    print(json.dumps(report, indent=2, ensure_ascii=False))
    if args.verify and report["missing_opcodes"]:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
