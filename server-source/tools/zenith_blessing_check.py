# 【模块职责】只在全新空玩家库中验证正常付费施法、两属性投影、双房间火属性命中与自然过期。
# 【上游入口与下游输出】真实静态数据、客户端原表和已编译服务端，输出原始 TSV 与机器可复核的摘要。
# 【线程模型与不变量】单机与原版各自独立进程，绝不接触在线服务；每次运行后自动释放本次临时目录。
# 【安全修改指南（供人类与轻量 AI 阅读）】只接受已知空档静态种子，保存归纳数值，不打包数据库或商业内容。
"""Run paid blessing and real HP delivery in embedded rooms.

Uses the production server's tables, dispatcher and damage path. Sources for
other game features, e.g. shop memberships, are intentionally not projected.
No TCP login, FX icon, real client clock or full BuffList coverage is implied.
"""
from __future__ import annotations

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import uuid
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parent))
from zenith_crest_panel import digest, validate_static_seed

EMPTY = ("account", "game_character", "character_skill", "character_quest", "character_inventory")
SEED_SHA = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a"
CONFIG = set("""
    locale_text guild_rule login_protocol_config opcode_registry
    character_status_def character_template class_actor_status_default
    class_actor_status_source class_default_customizing class_default_equipment
    class_equip_category class_frame_uid class_palette class_skill class_skin_colors
    class_template consumable_item_definition consumable_package_definition equipment_slot_map
    gameplay_import_state gameplay_setting input_command_default input_command_default_source
    inventory_expansion_product inventory_tab_map monster_exp_curve monster_exp_import
    monster_exp_level_diff monster_exp_multiplier monster_exp_setting monster_loot_category
    monster_loot_gold monster_loot_import monster_loot_npc monster_loot_npc_definition
    monster_loot_npc_retired monster_loot_rank monster_loot_rule npc_vital_class
    npc_vital_default npc_vital_import npc_vital_level npc_vital_policy npc_vital_race
    promotion_default_quick_slot promotion_local_npc promotion_trial_mentor
    protocol_frame_binding protocol_frame_sequence quest_category_zh quest_equip_part_enum
    quest_frame_segment quest_reward_by_level quest_rule_definition quest_stage_license_reward
    quest_title_definition role_protocol_actor_status_default role_protocol_default
    role_protocol_equipment_group role_protocol_inventory_group role_protocol_scene_rule
    role_protocol_status_type stage_combat_power_critical_requirement
    stage_combat_power_import_state stage_combat_power_setting stage_default_license
    stage_difficulty_enum stage_difficulty_rule stage_frame_segment stage_settlement_import
    stage_settlement_policy stage_settlement_rule stage_settlement_template_status
    vip_effect_import_state vip_effect_status vip_fatigue_rule vip_level_rule
    vip_scene_step_enum
""".split())
CATALOGUE = {
    "ActionInfo": 126146,
    "AddBuffInfo": 5465,
    "Buff": 4074,
    "ClassInfo": 32,
    "CreateProjectileIds": 1095,
    "CreateProjectileInfo": 538,
    "DefaultStatusData": 585,
    "InventoryExpandInfo": 8,
    "NamedNpc": 531,
    "Npc": 4976,
    "NpcDropInfo": 890,
    "PopInfo": 21784,
    "Projectile": 16421,
    "Quest": 3247,
    "RaceInfo": 8,
    "Sector": 1880,
    "Skill": 995,
    "SkillTooltipInfo": 983,
    "StageInfo": 591,
    "StatusDeltaInfo": 1567,
}


def require(ok, detail):
    if not ok:
        raise ValueError("blessing fixture: " + detail)


def copy_rules(copy, name, ddl):
    require(re.fullmatch("[A-Za-z0-9_]+", name) and ddl.startswith("CREATE TABLE "), "schema")
    copy.execute(ddl)
    if name not in CONFIG and name not in CATALOGUE:
        return
    copy.execute(f'INSERT INTO main."{name}" SELECT * FROM seed."{name}"')
    if name in CATALOGUE:
        count = copy.execute(f'SELECT count(*) FROM main."{name}"').fetchone()[0]
        require(count == CATALOGUE[name], "catalogue size changed: " + name)


def project(source, target, nonce):
    require(not target.exists() and not target.is_symlink(), "test-only.db must be new")
    require(digest(source) == SEED_SHA, "only the approved static seed may supply table definitions")
    require(shutil.disk_usage(target.parent).free > 1280 * 1024 * 1024, "free space")
    with target.open("xb"):
        pass
    with closing(sqlite3.connect(target.as_uri() + "?mode=rw", uri=True)) as copy:
        copy.execute("PRAGMA trusted_schema=OFF")
        copy.execute("PRAGMA cache_size=-32768")
        copy.execute("PRAGMA max_page_count=163840")
        copy.execute("ATTACH DATABASE ? AS seed", (source.as_uri() + "?mode=ro&immutable=1",))
        for name in EMPTY:
            require(not copy.execute(f'SELECT 1 FROM seed."{name}" LIMIT 1').fetchone(), "nonempty seed")
        copy.execute("BEGIN")
        query = "SELECT name,sql FROM seed.sqlite_schema WHERE type='table' AND name<>'sqlite_sequence'"
        tables = dict(copy.execute(query))
        require(len(tables) == 654 and (CONFIG | set(CATALOGUE)) <= set(tables), "unexpected static schema")
        for name, ddl in tables.items():
            copy_rules(copy, name, ddl)
        copy.execute("CREATE TABLE blessing_test_boundary(nonce TEXT NOT NULL)")
        copy.execute("INSERT INTO blessing_test_boundary VALUES(?)", (nonce,))
        copy.commit()
        copy.execute("DETACH DATABASE seed")
        require(copy.execute("PRAGMA quick_check").fetchall() == [("ok",)], "fixture integrity")


def jvm_sources(options, work):
    tests = options.server / "server-source" / "src" / "test" / "java"
    local = Path(__file__).resolve().parents[1] / "src" / "test" / "java"
    files = sorted(tests.glob("Phase9*.java"))
    files.append(local / "ZenithBlessingRegression.java")
    files.append(local / "org/jfzr/combat/ZenithBlessingContract.java")
    files.append(local / "org/jfzr/combat/ZenithNativeLaunchContract.java")
    target = work / "classes"
    target.mkdir()
    lib = options.server / "app" / "lib"
    require(lib.is_dir() and options.classes.exists(), "build production classes before testing")
    fields = [target, options.classes, options.server / "server-source" / "src" / "main" / "resources", lib / "*"]
    require(all(os.pathsep not in str(p) for p in fields), "ambiguous classpath")
    classpath = os.pathsep.join(map(str, fields))
    compile_args = [
        "javac", "-J-Xms256m", "-J-Xmx768m", "-proc:none", "--release", "21", "-encoding", "UTF-8",
        "-cp", classpath, "-d", target, *files,
    ]
    subprocess.run(compile_args, cwd=work, check=True)
    return classpath


def execute_mode(options, work, classpath, mode, solo):
    root = work / ("blessing-test-" + mode)
    root.mkdir()
    nonce = uuid.uuid4().hex
    profile = root / "test-only.db"
    project(options.seed, profile, nonce)
    sys.path.insert(0, str(options.server / "server-source" / "tools"))
    from gameplay_e2e import build_hit
    for number in range(4):
        with (root / f"hit-{number}.bin").open("xb") as handle:
            handle.write(build_hit(41001 + number, 31001, 0))
    args = [
        "java", "-Xms256m", "-Xmx768m", "-ea", "-cp", classpath, "ZenithBlessingRegression",
        options.resources, nonce, str(solo).lower(),
    ]
    result = subprocess.run(args, cwd=root, check=True, stdout=subprocess.PIPE, timeout=240)
    markers = re.findall(rb"^BLESSING PASS pid=([0-9]+)\r?$", result.stdout, flags=re.MULTILINE)
    require(len(markers) == 1, "missing blessing result")
    with (options.output / (mode + ".tsv")).open("xb") as dst:
        dst.write((root / "blessing.tsv").read_bytes())
    return int(markers[0])


def native_badges(server):
    base = server / "server-source" / "src" / "main" / "resources"
    schema = ET.parse(base / "native_structured_schema.xml").getroot()
    add = [("Serial", "u32"), ("TargetSerial", "u32"), ("CasterSerial", "u32"), ("CasterOwnerSerial", "u32"),
           ("Hash", "u32"), ("Level", "u16"), ("Duration", "f32"), ("RandomSeed", "u32")]
    drop = [("TargetSerial", "u32"), ("BuffSerial", "u32"), ("ProjectileSerialBound", "u32")]
    table = (base / "p12_s2c_catalog.tsv").read_text(encoding="utf-8").splitlines()
    result = {}
    for code, name, expected in [(0xBB4E, "AddBuff", add), (0x77F7, "Detach", drop)]:
        packets = schema.findall(f"./protocol[@opcode='{code}']")
        require(len(packets) == 1, "native schema missing or duplicated")
        message = packets[0]
        require(message.get("nativeClass") == "Apple::Protocol::Both::BuffSystem::" + name, "message name")
        actual = [(f.get("name"), f.get("type")) for f in message if f.get("kind") == "scalar"]
        require(len(actual) == len(message) and actual == expected, "field order and width")
        rows = [row.split("\t") for row in table if row.startswith(str(code) + "\t")]
        require(len(rows) == 1 and rows[0][2:4] == ["BuffSystem", name], "catalogue")
        require(int(rows[0][5], 16) == int(message.get("writer"), 16), "writer")
        fields = [a + "|" + b.replace("u", "i") + "|0|0" for a, b in expected]
        require(rows[0][7].split(";") == fields, "catalogue widths")
        result[name] = {"opcode": code, "writer": rows[0][5], "reader": rows[0][6]}
    return result


def verify(options):
    command = [
        sys.executable, "-I", "-B", options.client / "tools" / "zenith_blessing_audit.py",
        "--resources", options.resources, "--solo", options.output / "solo.tsv",
        "--vanilla", options.output / "vanilla.tsv",
    ]
    result = subprocess.run(command, cwd=options.output, check=True, stdout=subprocess.PIPE, timeout=90)
    report = json.loads(result.stdout)
    require(report["negative_controls"] == 36, "negative controls")
    report["badge_schemas"] = native_badges(options.server)
    for mode in ("solo", "vanilla"):
        report[mode + "_sha256"] = digest(options.output / (mode + ".tsv"))
    return report


def run(options):
    require(options.sha256 == SEED_SHA, "unreviewed static seed")
    validate_static_seed(options.seed, options.sha256)
    require(not options.output.exists(), "output directory must be new")
    options.output.mkdir(mode=0o700)
    pids = []
    with tempfile.TemporaryDirectory(prefix="compile-blessing-", dir=options.output) as temporary:
        work = Path(temporary)
        classpath = jvm_sources(options, work)
        for mode in ("solo", "vanilla"):
            with tempfile.TemporaryDirectory(prefix="profile-", dir=work) as private:
                pids.append(execute_mode(options, Path(private), classpath, mode, mode == "solo"))
    report = verify(options)
    report["jvm_pids"] = pids
    report["static_tables"] = CATALOGUE
    report["configuration_tables"] = len(CONFIG)
    require(digest(options.seed) == SEED_SHA, "static seed changed")
    data = json.dumps(report, indent=2, sort_keys=True) + "\n"
    with (options.output / "summary.json").open("x", encoding="utf-8") as log:
        log.write(data)
    print(data, end="")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--server", type=Path, default=Path(__file__).resolve().parents[2])
    for name in ("resources", "classes", "client", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    options = parser.parse_args()
    require(not options.seed.is_symlink() and not options.output.is_symlink(), "symbolic target")
    for name in ("server", "seed", "resources", "classes", "client", "output"):
        setattr(options, name, getattr(options, name).resolve())
    return run(options)


if __name__ == "__main__":
    sys.exit(main())
