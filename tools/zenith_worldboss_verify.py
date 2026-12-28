# 【模块职责】从只读 CN 资源、白名单静态表和已有协议形状独立核对世界领主查询证据。
# 【上游入口与下游输出】编译有限源码 overlay 和回归，固定原 JAR；生成三冷逐行与计时记录。
# 【线程模型与不变量】单工作位顺序，禁止运行真实存档，临时库逐轮回收；不生成奖励、流量或外连。
# 【安全修改指南（供人类与轻量 AI 阅读）】成功的只读回执不代表开赛、共享血、组队权限或邮件发奖。
import argparse
from collections import Counter, defaultdict
from contextlib import closing
from hashlib import sha256
from pathlib import Path
import json
import os
import resource
import sqlite3
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from zenith_records import quantiles, timing


SERVER = Path(__file__).resolve().parents[1]
MAIN = SERVER / "server-source/src/main/java/org/jfzr"
TEST = SERVER / "server-source/src/test/java/org/jfzr/world/zenithboss"
REFERENCE = ("Quest", "StageInfo", "Npc", "NamedNpc", "ItemInfo", "ClassInfo", "Skill", "Sector",
             "StageDifficultySettingInfo", "locale_text", "PopInfo", "RaceInfo",
             "InventoryExpandInfo", "NpcDropInfo", "DefaultStatusData", "ItemPackageInfo")
SELECTED = ("WorldBossCatalog.java", "WorldBossQueries.java", "WorldBossXml.java")
LIMIT = 180 * 1024 * 1024
WEEKLY = 0xa135
GATE_DIGEST = "c63b764c560ebf39f75215a0ecccd6e586cb4d0f36f85e46607fc9aef7908abd"


def require(ok, label):
    if not ok:
        raise ValueError(label)


def sha(file):
    return sha256(file.read_bytes()).hexdigest()


def save(file, item):
    with file.open("x", encoding="utf-8") as target:
        json.dump(item, target, sort_keys=True, indent=2, ensure_ascii=False)
        target.write("\n")
    return sha(file)


def attributes(elem, name):
    return elem.find(name).get("value").strip()


def canonical(elem):
    return elem.tag, tuple(sorted(elem.attrib.items())), tuple(canonical(child) for child in elem)


def vector(text):
    return tuple(int(x.strip()) for x in text.strip("()").split(","))


def tab(*columns):
    return "\t".join(map(str, columns))


def serialized_rows(data):
    scopes = {"DamageRewards": "damage", "GuildRankRewards": "guild",
              "PlayerRankRewards": "rank", "PlayerRankPercentRewards": "percentile"}
    seen = set()
    for rule in data.findall("RewardPerLevel/item"):
        structure = canonical(rule)
        if structure in seen:
            continue
        seen.add(structure)
        level = vector(attributes(rule, "Range"))
        yield tab("tier", *level, attributes(rule, "FinishRewardId"))
        for parent, scope in scopes.items():
            for entry in rule.findall(parent + "/item"):
                if (source := entry.find("key")) is not None:
                    yield tab(scope, *level, int(source.get("value")), attributes(entry, "value"))
                else:
                    band = vector(attributes(entry, "ConditionRange"))
                    yield tab(scope, *level, *band, attributes(entry, "RewardId"))


def oracle(file):
    data = ET.parse(file).find("WorldBossInfo")
    rule_ids = Counter(canonical(x) for x in data.findall("RewardPerLevel/item"))
    rows = [tab("source", sha(file), attributes(data, "Enable").lower(), sum(rule_ids.values()) - len(rule_ids)),
            tab("options", int(attributes(data, "DamageDivideFactor")),
                float(attributes(data, "ElementalBonusRate")),
                float(attributes(data, "PhysicalBonusRate")), int(attributes(data, "UpdateInterval")))]
    slots = []
    for day in data.findall("Schedules/item"):
        for entry in day.findall("value/item"):
            hour, minute = vector(attributes(entry, "StartHourMinute"))
            start = "%02d:%02d" % (hour, minute)
            slots.append((attributes(day, "key").upper(), start, int(attributes(entry, "PlayTime")),
                          int(attributes(entry, "NeedMembers"))))
    aliases = [(int(attributes(e, "key")), attributes(e, "value/StageId"), attributes(e, "value/NpcId"))
               for e in data.findall("BossList/item")]
    health = [(int(attributes(row, "key")), int(attributes(row, "value")))
              for row in data.findall("HpPerLevel/item")]
    items = [(attributes(row, "key"), attributes(row, "value/key"), int(attributes(row, "value/value")))
             for row in data.findall("RewardItems/item")]
    for tag, values in [("slot", slots), ("boss", aliases), ("hp", health), ("item", items)]:
        rows.extend(tab(tag, *record) for record in values)
    rows.extend(serialized_rows(data))
    return data, dict(slots=slots, aliases=aliases, health=health, items=items, rows=Counter(rows))


def read_db(path):
    require(path.name == "static-only.db" and path.is_file() and not path.is_symlink(), "Not static seed")
    handle = sqlite3.connect(path.resolve().as_uri() + "?mode=ro&immutable=1", uri=True)
    handle.execute("PRAGMA query_only=ON")
    return handle


def compare_tables(sql, document):
    pluck = ("SELECT StartHourMinute,PlayTime,NeedMembers FROM ScheduleInfo WHERE src_file=? ORDER BY row_id",
             "SELECT Range,FinishRewardId,DamageRewards_key,DamageRewards_value,GuildRankRewards_key,"
             "GuildRankRewards_value FROM LevelRewardInfo WHERE src_file=? ORDER BY row_id")
    static_schedules = [(attributes(v, "StartHourMinute"), attributes(v, "PlayTime"), attributes(v, "NeedMembers"))
                        for v in document.findall("Schedules/item/value/item")]
    scopes = ("Range", "FinishRewardId", "DamageRewards/item/key", "DamageRewards/item/value",
              "GuildRankRewards/item/key", "GuildRankRewards/item/value")
    reward_levels = document.findall("RewardPerLevel/item")
    rules = [tuple(attributes(x, tag) for tag in scopes) for x in reward_levels]
    source = ("WorldBossInfo_CN.xml",)
    require(list(sql.execute(pluck[0], source)) == static_schedules, "SQL schedule field drift")
    require(list(sql.execute(pluck[1], source)) == rules, "SQL reward prefix drift")
    ranks = []
    for rule in reward_levels:
        positions = rule.findall("PlayerRankRewards/item") + rule.findall("PlayerRankPercentRewards/item")
        ranks.extend((attributes(x, "ConditionRange"), attributes(x, "RewardId")) for x in positions)
    declared = ("SELECT ConditionRange,RewardId FROM PlayerRankReward "
                "WHERE src_file=? AND _parent_table='LevelRewardInfo' ORDER BY row_id")
    require(list(sql.execute(declared, source)) == ranks, "SQL rank/percent rows drift")
    return dict(schedule=len(static_schedules), tier_prefix_rows=len(rules), rank_rows=len(ranks),
                full_reward_tables_from_xml=True, sql_flattened_prefix_not_full_definition=True)


def check_encounter(sql, home, stage, npc):
    path = home / "Common/Database/Stage/Wb" / (stage + ".xml")
    node, = ET.parse(path).findall("Stage/item")
    q = ("SELECT Id,StageType,StartingSectorId,Level,MinimumPlayerLimit,MaximumPlayerLimit,"
         "EnterLevelRange,MaxDailyPlayCount FROM StageInfo WHERE src_file=?")
    spec = ("Id", "StageType", "StartingSectorId", "Level", "MinimumPlayerLimit", "MaximumPlayerLimit",
            "EnterLevelRange", "MaxDailyPlayCount")
    fields = tuple(attributes(node, name) for name in spec)
    require(list(sql.execute(q, ("Stage/Wb/" + path.name,))) == [fields], "SQL stage rule drift")
    require(fields[:3] == (stage, "STAGE", "Sector01") and fields[4:6] == ("1", "1"), "Wrong authored entry")
    area, = node.findall("Sectors/item")
    initial = [attributes(row, "NpcId") for row in area.findall("PopInfos/item")]
    require(attributes(area, "Id") == fields[2] and initial.count(npc) == 1, "No unique target definition")
    require(not area.findall("AdditionalNpcPopInfos/item"), "Unexpected extra wave targets")
    prop, = sql.execute("SELECT src_file FROM Npc WHERE Id=?", (npc,))
    require(prop[0].endswith("/WbBossNpc.xml"), "Target ownership drift")
    return dict(stage=stage, target_sha256=sha256(npc.encode()).hexdigest(), stage_source_sha256=sha(path),
                initial=len(initial), level=int(fields[3]), entering=vector(fields[6]), max_daily=int(fields[7]),
                min_party=int(fields[4]), max_party=int(fields[5]), starting_sector=fields[2])


def static_cross(seed, home, doc, data):
    with closing(read_db(seed)) as sql:
        mappings = [check_encounter(sql, home, stage, npc) for _, stage, npc in data["aliases"]]
        known = {item for _, item, _ in data["items"]}
        for item in known:
            count, = sql.execute("SELECT COUNT(*) FROM ItemInfo WHERE Id=?", (item,)).fetchone()
            require(count == 1, "Reward candidate missing from immutable ItemInfo")
        cross = compare_tables(sql, doc)
    return dict(placements=mappings, typed_item_reference_count=len(known), validated_flattened=cross)


def create_fixture(seed, db):
    require(db.name == "boss-fixture.sqlite" and not db.exists(), "Private database must be new")
    with closing(read_db(seed)) as base, closing(sqlite3.connect(db)) as out:
        for name in REFERENCE:
            rows = base.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (name,))
            schema, = rows.fetchone()
            require(schema.upper().startswith("CREATE TABLE "), "Unexpected fixture DDL")
            out.execute(schema)
        quests = base.execute("SELECT Id,Category,Level,src_file FROM Quest WHERE Id IS NOT NULL")
        out.executemany("INSERT INTO Quest(Id,Category,Level,src_file) VALUES(?,?,?,?)", quests)
        project_installed_promotion(base, out)
        out.execute("CREATE TABLE worldboss_isolated_fixture(allowed INTEGER NOT NULL CHECK(allowed=1))")
        out.execute("INSERT INTO worldboss_isolated_fixture VALUES(1)")
        out.commit()


def project_installed_promotion(base, out):
    table_rows = {"promotion_local_npc": 16, "promotion_trial_mentor": 6, "promotion_default_quick_slot": 99}
    for name, count in table_rows.items():
        schema, = base.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone()
        out.execute(schema)
        original = base.execute("SELECT * FROM " + name).fetchall()
        require(len(original) == count, "Promotion reference changed")
        out.executemany("INSERT INTO " + name + " VALUES(" + ",".join("?" for _ in original[0]) + ")", original)
    original = base.execute("SELECT source,stamp FROM gameplay_import_state WHERE source IN (?,?)",
                            ("promotion-local-npc-v1", "promotion-default-slots-v1")).fetchall()
    require(len(original) == 2, "Missing genuine imported promotion provenance")
    query = "SELECT sql FROM sqlite_master WHERE type='table' AND name='gameplay_import_state'"
    schema, = base.execute(query).fetchone()
    out.execute(schema)
    out.executemany("INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?)", original)


def hash16(text):
    total = 0
    for char in text:
        total = (ord(char) % 31 + total * 31) % 64_000_000
    return total & 65_535


def expected_body_hashes():
    info = bytes(32)
    info += struct.pack("<HHHHQIB", hash16("FinishPlayer"), hash16("Apple::WorldBossPlayerData"), 1, 0, 0, 0, 0)
    for name in ("StartTime", "EndTime"):
        info += struct.pack("<HHq", hash16(name), 30425, 0)
    weekly = struct.pack("<HHHHHH", 47281, 45978, 1, 0, 1, 0)
    bodies = {"info": info, "sync": bytes(18), "weekly": weekly}
    return {key: sha256(body).hexdigest() for key, body in bodies.items()}

def sources():
    code = [MAIN / "world/zenithboss" / name for name in SELECTED]
    code.append(MAIN / "feature/P4ReadOnlyQueries.java")
    tests = [TEST / "WorldBossCatalogRegression.java", TEST / "WorldBossQueryRegression.java"]
    tracked = [*code, *tests, Path(__file__), SERVER / "tools/zenith_records.py"]
    checks = {p.resolve().relative_to(SERVER).as_posix(): sha(p) for p in tracked}
    return code, tests, checks


def verify_shape(jar):
    with ZipFile(jar) as package:
        layout = package.read("native_structured_schema.xml")
    known = {}
    for packet in ET.fromstring(layout):
        if int(packet.get("opcode", "0")) in (0xd479, 0x9ed3):
            known[packet.attrib["nativeClass"].split("::")[-1]] = [(x.get("name"), x.get("type")) for x in packet]
    require(known.get("GetWorldBossInfo") == [("Index", "i32"), ("Level", "i32"), ("Weakness", "u32"),
            ("Weakness2", "u32"), ("Hp", "i64"), ("DealtDamage", "i64"), ("FinishPlayer", None),
            ("StartTime", None), ("EndTime", None)], "Frozen info wire layout drift")
    require(known.get("GetWorldBossReward") == [("Result", "u32"), ("BossHp", "i32"), ("Level", "i32"),
            ("RewardPoint", "i32"), ("IsReceivable", "bool8"), ("IsRankRewardReceived", "bool8")],
            "Frozen inactive reward layout drift")
    return sha256(layout).hexdigest()


def tested_classes(jar):
    require(sha(jar) == GATE_DIGEST, "Frozen binary changed")
    root = "org/jfzr/"
    names = ["feature/P4ReadOnlyQueries", "feature/P4FeatureRouter", "handler/GameHandler"]
    with ZipFile(jar) as package:
        retain = [name for name in package.namelist() if name.endswith(".class") and name.startswith(root)]
        relevant = [name for name in retain if name.startswith(root + "world/zenithboss/")]
        for name in names:
            relevant.append(root + name + ".class")
        require(len(relevant) == len(set(relevant)) and len(relevant) > 12, "Missing frozen activity classes")
        return {name: sha256(package.read(name)).hexdigest() for name in sorted(relevant)}


def compile_test(out, jar):
    classes = out / "test"
    classes.mkdir()
    libraries = os.pathsep.join((str(jar), str(SERVER / "app/lib/*")))
    code, tests, hashes = sources()
    frozen = SERVER.parent / "runs/gate10/src"
    for path in code:
        filename = path.resolve().relative_to(SERVER)
        message = "Current production source differs from freeze: " + str(filename)
        require(sha(path) == sha(frozen / filename), message)
    with (out / "compile.log").open("xb") as log:
        compiler = ["javac", "--release", "21", "-encoding", "UTF-8", "-cp", libraries, "-d", str(classes)]
        subprocess.run([*compiler, *map(str, tests)], cwd=out, stdout=log, stderr=subprocess.STDOUT, check=True)
    cp = os.pathsep.join((str(classes), libraries))
    test_classes = {p.relative_to(classes).as_posix(): sha(p) for p in classes.rglob("*.class")}
    require(not set(test_classes).intersection(tested_classes(jar)), "Test class shadows production")
    return dict(observed_source_files=hashes, tested_classes=tested_classes(jar), test_classes=test_classes,
                measured_classpath="unmodified gate10 jar plus test-only classes",
                compile_log_sha256=sha(out / "compile.log")), cp


def command(work, cp, cls):
    return ["java", "-Xms64m", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(work),
            "-cp", cp, "org.jfzr.world.zenithboss." + cls]


def log_line(file, prefix):
    matches = [line for line in file.read_text(encoding="utf-8").splitlines() if line.startswith(prefix)]
    require(len(matches) == 1, "Missing process receipt")
    return dict(piece.split("=", 1) for piece in matches[0].split()[1:])


def catalog_process(root, cp, home, expected):
    output = root / "catalog.tsv"
    log_path = root / "catalog.log"
    with log_path.open("xb") as log:
        subprocess.run([*command(root, cp, "WorldBossCatalogRegression"), str(home), str(output)], cwd=root,
                       stdout=log, stderr=subprocess.STDOUT, check=True)
    meta = log_line(log_path, "BOSS_CATALOG ")
    require(Counter(output.read_text().splitlines()) == expected, "Independent XML oracle mismatch")
    require(int(meta["rows"]) == len(expected) and int(meta["negatives"]) >= 13, "Lost parser negative coverage")
    return dict(pid=int(meta["pid"]), samples_ns=[int(meta["load_ns"])],
                sha256=sha(output), log_sha256=sha(log_path), negative_parser_cases=int(meta["negatives"]))


def usage(out):
    sizes = 0
    for path in out.rglob("*"):
        try:
            if path.is_file():
                sizes += path.stat().st_size
        except FileNotFoundError:
            continue
    return sizes


def start_embedded(args, home, package, trial, work, output):
    db = work / "boss-fixture.sqlite"
    create_fixture(args.seed, db)
    profile = command(work, package, "WorldBossQueryRegression")
    settings = ["-Djfzr.resource.root=" + str(home), "-Djfzr.resourceRoot=" + str(home),
                "-Djfzr.db.path=" + str(db), "-Djfzr.frame.mode=framed",
                "-Djfzr.log.dir=" + str(trial / "logs")]
    profile[1:1] = settings
    peak = usage(args.output.parent)
    with (trial / "route.log").open("xb") as log:
        with subprocess.Popen([*profile, str(output)], cwd=work, stdout=log, stderr=subprocess.STDOUT) as proc:
            while proc.poll() is None:
                peak = max(peak, usage(args.output.parent))
                if peak > LIMIT:
                    proc.terminate()
                    raise ValueError("Isolated verification workspace exceeded space bound")
                try:
                    proc.wait(timeout=0.2)
                except subprocess.TimeoutExpired:
                    continue
            require(proc.returncode == 0, "Embedded route failed; see fresh route.log")
    peak = max(peak, usage(args.output.parent))
    require(peak <= LIMIT, "Isolated result exceeded space bound")
    return peak


def embedded_process(args, home, package, trial):
    out = trial / "route.tsv"
    with tempfile.TemporaryDirectory(prefix="private-empty-", dir=trial) as temporary:
        peak = start_embedded(args, home, package, trial, Path(temporary), out)
    log = trial / "route.log"
    meta = log_line(log, "BOSS_ROUTES ")
    values = defaultdict(list)
    rejected = set()
    hashes = expected_body_hashes()
    for row in out.read_text().splitlines():
        kind, *parts = row.split("\t")
        if kind == "rejected":
            rejected.add(parts[0])
        else:
            require(parts[-1] == hashes[kind], "Inactive response body hash drift")
            if kind != "weekly":
                values[kind].append(int(parts[0]))
    require(Counter({k: len(v) for k, v in values.items()}) == {"info": 16, "sync": 16}, "Missing read sample")
    require(rejected == {"bad_checksum", "not_boolean", "too_long", "too_short", "no_owned_role"},
            "New route accepted invalid data")
    require(meta["mail_mutations"] == "0" and meta["active_permission"] == "false", "Unexpected state mutation")
    require(not list(trial.rglob("boss-fixture.sqlite")), "Leftover fixture")
    return dict(pid=int(meta["pid"]), raw_ns=dict(values), sha256=sha(out), log_sha256=sha(log),
                rejected=sorted(rejected),
                isolated_usage_peak_bytes=peak, static_schedule=meta["static_schedule"] == "true")


def span(trials, metric):
    rows = []
    for report in trials:
        values = report["samples_ns"] if metric == "catalog_load" else report["raw_ns"][metric]
        rows.append(dict(pid=report["pid"], samples_ns=values, percentiles_ns=quantiles(values)))
    summary = timing(rows)
    require(summary["passed"], "Incomplete independent timing samples")
    return rows, summary


def cli():
    parser = argparse.ArgumentParser()
    for name in ("jar", "resources", "seed", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--catalog-only", action="store_true")
    args = parser.parse_args()
    require(not args.seed.is_symlink(), "Reject symbolic-link seed")
    for k in ("jar", "resources", "seed"):
        setattr(args, k, getattr(args, k).resolve(strict=True))
    args.output = args.output.resolve()
    valid_output = SERVER.parent / "runs/worldboss"
    require(args.output.parent == valid_output, "Output must be in dedicated world boss work directory")
    return args


def main():
    args = cli()
    root = args.output
    require(sha(args.jar) == GATE_DIGEST, "Unexpected parent build input")
    root.mkdir()
    resource.setrlimit(resource.RLIMIT_FSIZE, (80 * 1024 * 1024, 80 * 1024 * 1024))
    xml = args.resources / "Common/Database/WorldBossInfo_CN.xml"
    source_sha = sha(xml)
    doc, expected = oracle(xml)
    crosscheck = static_cross(args.seed, args.resources, doc, expected)
    binding, cp = compile_test(root, args.jar)
    partial = dict(static_crosscheck=crosscheck, tested_jar=GATE_DIGEST, binding=binding,
                   source_sha256=source_sha, route_case_passed=False, full_acceptance=False)
    save(root / "static-only-receipt.json", partial)
    xml_trials, wire_trials = [], []
    for number in range(1, 4):
        trial = root / ("cold-%02d" % number)
        trial.mkdir()
        xml_trials.append(catalog_process(trial, cp, args.resources, expected["rows"]))
    require(sha(args.jar) == GATE_DIGEST and sha(xml) == source_sha, "Test inputs changed during run")
    require(sources()[2] == binding["observed_source_files"], "Measured source changed during run")
    require(len({trial["sha256"] for trial in xml_trials}) == 1, "Static receipt drifted across processes")
    catalog_samples, catalog_time = span(xml_trials, "catalog_load")
    catalog_report = dict(partial, catalog_trials=xml_trials,
                          scope="exact cold catalog and layout, no stage entry",
                          native_layout=verify_shape(args.jar), catalog_raw_ns=catalog_samples,
                          catalog_timing=catalog_time, independently_checked_rows=len(expected["rows"]))
    digest = save(root / "catalog-receipt.json", catalog_report)
    print("boss-catalog", digest, "cold processes=3", flush=True)
    if args.catalog_only:
        return
    for trial in sorted(root.glob("cold-*")):
        wire_trials.append(embedded_process(args, args.resources, cp, trial))
    require(sha(args.jar) == GATE_DIGEST and sha(xml) == source_sha, "Test inputs changed during embedded run")
    require(sources()[2] == binding["observed_source_files"], "Measured source changed during embedded run")
    raw, dist = {}, {}
    for metric, runs in [("catalog_load", xml_trials), ("info", wire_trials), ("sync", wire_trials)]:
        raw[metric], dist[metric] = span(runs, metric)
    raw_sha = save(root / "raw_ns.json", raw)
    report = dict(catalog_source_sha256=source_sha, tested_jar=GATE_DIGEST, binding=binding,
                  static_crosscheck=crosscheck, worldboss_native_layout_sha256=verify_shape(args.jar),
                  catalog_receipt_sha256=digest,
                  catalog_trials=xml_trials, route_trials=wire_trials, schedule=expected["slots"],
                  raw_sha256=raw_sha, timing=dist, count=Counter(k.split("\t", 1)[0] for k in expected["rows"]),
                  applied_worldboss_writes=0, authoritative_battle_joined=False, mail_delivered=False,
                  not_met=["authoritative activation", "cross-room HP", "native rank updates",
                           "reward eligibility and enums", "mail outbox", "original game client and rendering"],
                  max_projected_temp_bytes=max(r["isolated_usage_peak_bytes"] for r in wire_trials),
                  full_acceptance=False)
    print("boss-readonly", save(root / "receipt.json", report), "cold fixtures=3")


if __name__ == "__main__":
    main()
