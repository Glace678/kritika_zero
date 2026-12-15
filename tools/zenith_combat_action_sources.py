# 【模块职责】分清本职可核动作、清单大小写、共享声明、通用职责与未解决命令。
# 【上游入口与下游输出】校验原始声明和只读静态库；可追加本地已结束的计时试验，按来源统计。
# 【线程模型与不变量】单线程只读，动作名精确匹配；多义或缺项不是技能许可，也不能改写计时证据。
# 【安全修改指南（供人类与轻量 AI 阅读）】不拼接近似动作名，不用候选替换服务端选择或已发生的请求。

import argparse
from collections import Counter, defaultdict
from contextlib import closing
import json
import math
import os
from pathlib import Path
import re
import sqlite3

from zenith_combat_catalog import DETAILS, Resources, file_hash, require, static_catalog
from zenith_combat_rolegraph import COMMON, ROLE, build, invariants
from zenith_combat_verify import load


def uniqueness(keys):
    result = {}
    for key in keys:
        require(key.isascii(), "unreviewed path encoding")
        folded = key.casefold()
        require(folded not in result, "ambiguous file spelling")
        result[folded] = key
    return result


def declarations(db, resources):
    files = {}
    changes = {}
    for file, code in resources.listed("Action"):
        if file.startswith("Action/Player/"):
            clean = code.strip()
            require(clean and clean not in files, "duplicate or unnamed player group")
            files[clean] = file
            if code != clean:
                changes[clean] = code
    sql = """SELECT row_id,src_file,Id,PlayTime,NextActionId FROM ActionInfo
             WHERE src_file LIKE 'Action/Player/%' OR src_file=? ORDER BY row_id"""
    entries = defaultdict(list)
    ids = defaultdict(list)
    origins = set()
    for row, path, key, play, following in db.execute(sql, (COMMON,)):
        entries[key].append(dict(row=row, file=path, seconds=play, following=following))
        ids[path, key].append(row)
        if path != COMMON:
            origins.add(path)
    physical = uniqueness(sorted(origins))
    names = uniqueness(files.values())
    require(names.keys() == physical.keys(), "missing file or extra player source")
    canonical = {code: physical[file.casefold()] for code, file in files.items()}
    duplicates = [dict(file=path, key=key, rows=v) for (path, key), v in ids.items() if len(v) > 1]
    report = dict(owners=files, actual=canonical, stripped_whitespace=changes, duplicate_actions=duplicates,
                  case_only={key: [p, canonical[key]] for key, p in files.items() if p != canonical[key]})
    return report, entries


def choose(group, skill, entry, names, matches, role_skills):
    require(len(matches) <= 1, "duplicate start requires manual disambiguation")
    paths = set(group["action_sources"])
    require(paths == {names["owners"][group["code"]], names["owners"][group["root"]]}, "wrong class scope")
    key = skill["skill"]
    if not matches:
        require(entry["candidates"] == 0 and key not in role_skills, "missing expected declaration")
        return "missing"
    [found] = matches
    path = found["file"]
    if path in paths:
        require(entry["candidates"] == 1 and entry["action"]["row"] == found["row"], "changed exact mapping")
        return "class_or_base_exact"
    require(entry["candidates"] == 0, "lost direct start")
    if key in role_skills:
        require(path == COMMON and skill["owner"] == "UNKNOWN" and group["code"] in skill["usable"],
                "role outside declaration")
        return "common_role"
    actual = names["actual"]
    if path in (actual[group["code"]], actual[group["root"]]):
        require(path.casefold() in {p.casefold() for p in paths}, "not a spelling-only variation")
        return "case_only_source"
    require(group["code"] in skill["usable"], "foreign skill")
    if actual.get(skill["owner"]) == path:
        return "explicit_skill_owner_only"
    require(any(actual.get(code) == path for code in skill["usable"]), "foreign specialized action")
    return "other_usable_specialist_only"


def absent(db, skill, matches):
    key = skill["start"]
    require(not matches.get(key), "declared start in missing set")
    rows = db.execute("SELECT row_id,src_file FROM ActionInfo WHERE Id=?", (key,)).fetchall()
    require(not rows, "out-of-scope declaration requires review")
    commands = db.execute("SELECT row_id,src_file FROM ActionCommand WHERE Id=?", (key,)).fetchall()
    others = {name: matches[name] for name in skill["actions"] if matches.get(name)}
    return dict(name=skill["skill"], start=key, file=skill["file"], owner=skill["owner"],
                learn_level=skill["learn_level"], commands=commands, other_declarations=others)


def omitted_definitions(db, catalog):
    keys = ["SkillDetailInfo_" + item for item in DETAILS[:6]]
    query = "SELECT Id,src_file," + ",".join(keys) + " FROM Skill WHERE SkillType='ACTIVE'"
    results = []
    declared = set()
    for name, source, *values in db.execute(query):
        if not source.casefold().startswith("skill/"):
            continue
        require(name not in declared, "duplicate active ability")
        declared.add(name)
        if name in catalog["skills"]:
            continue
        reasons = []
        if name in catalog["quarantined"]:
            reasons.append("conflicting_xml")
        for i, value in enumerate(values):
            try:
                number = int(value) if i < 2 else float(value)
            except (ValueError, TypeError):
                reasons.append(keys[i] + ":unparsed")
                continue
            if not math.isfinite(number) or number < 0 or (i < 3 and number == 0) or (i == 1 and number > 256):
                reasons.append(keys[i] + ":unsupported")
        require(reasons, "unexplained active skill exclusion")
        results.append(dict(key=name, file=source, reasons=reasons))
    require(len(declared) == catalog["counts"]["active"], "active skill source count")
    return results


def collect(db, catalog, metadata, records, role_skills):
    classifications = {}
    omissions = {}
    seen = set()
    for number, group in catalog["classes"].items():
        rows = {}
        for name, current in group["candidates"].items():
            skill = catalog["skills"][name]
            seen.add(name)
            start = skill["start"]
            all_rows = records.get(start, [])
            matches = [x for x in all_rows if (x["file"] == COMMON) == (name in role_skills)]
            other = [x for x in all_rows if x not in matches]
            kind = choose(group, skill, current, metadata, matches, role_skills)
            if not matches:
                omissions[name] = absent(db, skill, records)
            rows[name] = dict(source=kind, start=start, match=matches[0] if matches else None)
            if other:
                rows[name]["other_scopes"] = other
        classifications[str(number)] = dict(code=group["code"], skills=rows)
    detached = {}
    for name in sorted(set(catalog["skills"]).difference(seen)):
        skill = catalog["skills"][name]
        require(not skill["owner"] and not any(skill["usable"]), "unexplained missing class link")
        detached[name] = skill["file"]
    return dict(classes=classifications, unknown=omissions, detached=detached, represented=len(seen))

def controls(catalog, names, records, assignments):
    stored = catalog["classes"]
    common = next(iter(sorted(assignments)))
    sample = next((row, key) for row in stored.values() for key, entry in row["candidates"].items()
                  if entry["candidates"] == 1 and len(records[catalog["skills"][key]["start"]]) == 1)
    parent, skill = sample
    specs = catalog["skills"]
    rule = specs[skill]
    detail = parent["candidates"][skill]
    rows = records[rule["start"]]
    role = next(g for g in stored.values() if common in g["candidates"])
    repeated = rows + rows
    lost = dict(parent, action_sources=[])
    renamed = dict(detail, candidates=0)
    wrong = dict(specs[common], owner=role["code"])
    role_rows = records[specs[common]["start"]]
    substitutions = {
        "two_declarations": (parent, rule, detail, names, repeated),
        "wrong_original_count": (parent, rule, renamed, names, rows),
        "foreign_class_file": (lost, rule, detail, names, rows),
        "missing_record": (parent, rule, detail, names, []),
        "foreign_role_owner": (role, wrong, role["candidates"][common], names, role_rows),
        "missing_role_start": (role, specs[common], role["candidates"][common], names, []),
    }
    rejected = []
    for label, values in substitutions.items():
        try:
            choose(*values, assignments)
        except ValueError:
            rejected.append(label)
        else:
            raise ValueError("false declaration accepted: " + label)
    key = next(iter(names["owners"].values()))
    try:
        uniqueness([key, key.upper()])
    except ValueError:
        rejected.append("case_collision")
    else:
        raise ValueError("case alias collision")
    return rejected


def observations(path, analysis, catalog):
    require(path.resolve(strict=True) == path, "unexpected observation path")
    evidence = path / "combat.json"
    data = load(evidence)
    require(data["seed"]["source_hash"] == catalog["seed_sha256"], "different source")
    require((path / "copy-cleanup.json").is_file() and data["observe60"], "unclosed observation")
    require(file_hash(path / "catalog.json") == data["catalog"], "changed catalog")
    require(load(path / "catalog.json") == json.loads(json.dumps(catalog)), "catalog differs")
    incident = path / "incident.json"
    audit = incident if incident.is_file() else path / "verified.json"
    report = load(audit)
    digest = report["combat"] if audit == incident else report["evidence_sha256"]
    require(digest == file_hash(evidence) and report["jar"] == data["jar"], "different run binding")
    sources = Counter()
    receipts = Counter()
    counts = defaultdict(Counter)
    for actor in data["roles"]:
        group = analysis["classes"][str(actor["number"])]
        require(group["code"] == actor["code"], "different character")
        for item in actor["casts"]:
            skill = item["skill"]
            kind = group["skills"][skill]["source"]
            sources[kind] += 1
            counts[kind][skill] += 1
            if item.get("cost_matches"):
                receipts[kind] += 1
    return dict(kind="input_only", jar=report["jar"], evidence=digest, review=file_hash(audit),
                outcome=report["whole_run"] if audit == incident else "minute_review_present",
                requested=sources, mp_receipts=receipts, by_source=counts)


def main():
    parser = argparse.ArgumentParser(description="Static role and ability-source audit.")
    parser.add_argument("runs", nargs="*")
    args = parser.parse_args()
    root = Path(os.environ["P14_ROOT"]).resolve(strict=True)
    require(root / "server/tools" == Path(__file__).resolve().parent, "unexpected script location")
    require(len(set(args.runs)) == len(args.runs), "duplicate observation")
    require(all(re.fullmatch(r"combat-minute\d{2}", item) for item in args.runs), "invalid observation")
    catalog = static_catalog(root)
    resources = Resources(root / "runtime/Resource/Common/Database")
    path = root / "runs/static-only.db"
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        graph = build(db, resources, catalog)
        common = invariants(graph)
        keys = set(graph["profiles"][ROLE]["roles"].values())
        names, rows = declarations(db, resources)
        analysis = collect(db, catalog, names, rows, keys)
        omissions = omitted_definitions(db, catalog)
        negative = controls(catalog, names, rows, keys)
    observations_by_name = {}
    for key in args.runs:
        observations_by_name[key] = observations(root / "runs/social" / key, analysis, catalog)
    counts = Counter()
    collisions = []
    for number, group in analysis["classes"].items():
        for name, item in group["skills"].items():
            counts[item["source"]] += 1
            if "other_scopes" in item:
                collisions.append((number, name))
    require(counts.total() == catalog["counts"]["cast_edges"], "edge accounting error")
    require(counts["common_role"] == common["class_links"], "different role graph")
    result = dict(source_count=counts, cross_scope_names=collisions, review_sha=file_hash(Path(__file__)),
                  catalog_counts=catalog["counts"], seed=catalog["seed_sha256"], actions=analysis, manifest=names,
                  static_omissions=omissions, observations=observations_by_name, rejected=negative)
    result["limits"] = [
        "A unique file and exact start identify a declaration, never runtime action ownership.",
        "Case-only, explicit skill owner, other specialist and generic role observations stay separate.",
        "Only exact original class/base declarations were used for the 09 test's optional time markers.",
        "A command or a similar action name cannot replace a missing ActionInfo start.",
        "Inputs in a failed test remain failed; no hits, permissions, or script triggers are inferred.",
    ]
    print(json.dumps(result, indent=2, ensure_ascii=False, allow_nan=False))


if __name__ == "__main__":
    main()
