# 【职责】核实当前注册任务的需求道具与结构前置，区分静态存在和实际可获得。
# 【输入输出】使用只读静态库与明文 Database 根目录，输出汇总；可单独创建私有逐项证明。
# 【不变量】不改原表、不跳过缺前置、不发道具；大小写候选或仅有本地化名不算精确绑定。
# 【修改指南】使用 tests_p20/quest_catalog.py 验证来源隔离、真假道具与 AND/OR 分支。
import argparse
from collections import Counter
import json
import os
from pathlib import Path
from p20_quest_catalog_sources import db_items, loose_items, open_static, registration, required_graph


def reachable_nodes(graph):
    reached = set()
    while True:
        added = {quest for quest, (required, alternatives) in graph.items()
                 if required <= reached and (not alternatives or alternatives & reached)}
        if added == reached:
            return reached
        reached = added


def missing_edges(graph, connection):
    reached = reachable_nodes(graph)
    wider = {row[0] for row in connection.execute(
        "SELECT DISTINCT Id FROM Quest WHERE _parent_type='' AND _parent_row_id='0' AND Id IS NOT NULL"
    )}
    absent = []
    for child, (required, alternative) in sorted(graph.items()):
        for relation, parents in (("AND", required), ("OR", alternative)):
            for parent in sorted(parents - graph.keys()):
                absent.append({"child": child, "type": relation, "parent": parent,
                               "present_in_wider_Quest": parent in wider,
                               "child_structurally_reachable": child in reached})
    return reached, absent


def binding(xml_exact, db_exact, case_only):
    if xml_exact and db_exact:
        return "exact_xml_and_static_db"
    if db_exact:
        return "exact_static_db"
    if xml_exact:
        return "exact_xml"
    if case_only:
        return "case_only_xml_candidate"
    return "not_proven"


def evidence_rows(needs, database_ids, xml_ids):
    evidence = {}
    tiers = Counter()
    for key, occurrences in sorted(needs.items()):
        xml = sorted(xml_ids["exact"].get(key, ()))
        static = sorted(database_ids.get(key, ()))
        case_only = sorted(xml_ids["case_only"].get(key, ()))
        tier = binding(xml, static, case_only)
        tiers[tier] += 1
        evidence[key] = {"tier": tier, "registered_xml": xml, "registered_db": static,
                         "case_only_xml": case_only, "required_by": sorted(occurrences)}
    return evidence, dict(sorted(tiers.items()))


def audit(database, folder):
    item_sources = registration(folder, "ItemList", "ItemInfoPath")
    quest_sources = registration(folder, "QuestList", "QuestInfoPath")
    with open_static(database) as connection:
        graph, needs, origins = required_graph(connection, quest_sources)
        found = db_items(connection, item_sources, needs)
        reached, absent = missing_edges(graph, connection)
    loose, coverage = loose_items(folder, item_sources, set(needs))
    details, tiers = evidence_rows(needs, found, loose)
    summary = {
        "active_definitions": len(graph), "definition_source_tables": len(origins),
        "registered_quest_paths": len(quest_sources), "registered_item_paths": len(item_sources),
        "quest_requirement_rows": sum(map(len, needs.values())), "distinct_required_item_ids": len(needs),
        "required_ids_in_registered_static_db": len(found), "tiers": tiers,
        "structurally_reachable_ignoring_other_requirements": len(reached),
        "missing_mandatory_edges": sum(row["type"] == "AND" for row in absent),
        "missing_alternative_edges": sum(row["type"] == "OR" for row in absent),
        "missing_edge_parents_found_in_wider_Quest": sum(row["present_in_wider_Quest"] for row in absent),
        "matched_registered_item_paths": coverage["matched"],
        "malformed_matched_item_paths": len(coverage["malformed"]),
        "proof_scope": "exact registered static identity, not drop availability, rewards, or runtime completion",
    }
    return summary, {"item_ids": details, "missing_edges": absent, "loose_coverage": coverage}


def new_private_report(output, data):
    fd = os.open(output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as writer:
        json.dump(data, writer, ensure_ascii=False, indent=2, allow_nan=False)
        writer.write("\n")


def main():
    parser = argparse.ArgumentParser(description="Audit registered materials and prerequisites (read only).")
    parser.add_argument("--db", required=True, type=Path)
    parser.add_argument("--xml-root", required=True, type=Path)
    parser.add_argument("--private-report", type=Path, help="new private evidence file; keep out of Git")
    args = parser.parse_args()
    summary, proof = audit(args.db, args.xml_root)
    if args.private_report:
        new_private_report(args.private_report, {"summary": summary, **proof})
    print(json.dumps(summary, ensure_ascii=False, sort_keys=True))


if __name__ == "__main__":
    main()
