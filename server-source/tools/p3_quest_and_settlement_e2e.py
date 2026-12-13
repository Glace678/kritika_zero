"""Phase 3: canonical quest graph, native run/quest/pickup/receipt, and endgame set model.
The seed is read-only. The starter/collection journey is unseeded; subsequent, explicitly
labelled threshold fixtures install only level, licence and initial uncredited objectives."""

from __future__ import annotations
import argparse, collections, decimal, json, math, os, random, re, sqlite3, struct, subprocess, tempfile
from pathlib import Path
from xml.etree import ElementTree as ET
from gameplay_e2e import find_java, build_start_stage, parse_spawn_npcs, read_wstr, op_hash16, wstr
from local_qa import LocalServer
from concurrency_e2e import Runner


def val(node, path, default=""):
    obj = node.find(path)
    return default if obj is None else obj.get("value", default)


def ids(node, path):
    return {a.get("value") for a in node.findall(path + "/item") if a.get("value")}


def read_quest_graph(db, resources):
    cn = ET.parse(resources / "Common/Database/Quest/Quest_CN.xml").getroot()
    source_ids = {val(row, "Id") for row in cn.findall("Quests/item")}
    stages = {r[0] for r in db.execute("select distinct Id from StageInfo")}
    defaults = dict(db.execute("select Id,DefaultQuest from ClassInfo where length(DefaultQuest)>0"))
    rules = {}
    changes = {}
    unknown_stage = set()
    gates = collections.Counter()
    collectible = collections.Counter()
    missing_drop = set()
    items = {r[0] for r in db.execute("select distinct Id from ItemInfo")}
    for qid, cat, level, xml, source in db.execute(
        "select quest_id,category,level,definition_xml,source from quest_rule_definition"
    ):
        root = ET.fromstring(xml)
        assert qid == val(root, "Id")
        if source == "Quest/Quest_CN.xml":
            assert qid in source_ids
        lim = [
            int(float(x)) for x in re.findall(r"[-+]?\d+(?:\.\d+)?", val(root, "AcceptCondition/Level"))
        ]
        allowed = ids(root, "AcceptCondition/Classes")
        target = val(root, "CompleteReward/ChangeClass")
        predecessors = ids(root, "AcceptCondition/PrecedingQuests")
        alternative = ids(root, "AcceptCondition/PrecedingQuestsTypeOr")
        exclude = ids(root, "AcceptCondition/InacceptableQuests") | ids(
            root, "AcceptCondition/InacceptableWhenCompleted"
        )
        rules[qid] = (cat, int(level), lim, allowed, predecessors, alternative, exclude, target)
        if target:
            assert len(allowed) == 1 and target not in changes
            changes[target] = (next(iter(allowed)), qid)
        if cat in ("MAIN", "SUB", "SIDE"):
            unknown_stage.update(ids(root, "StageIds") - stages)
            gates[val(root, "CompleteCondition/MinimumDifficulty", "UNSPECIFIED")] += 1
        need = {val(x, "key") for x in root.findall("CompleteCondition/Items/item")}
        for dr in root.findall("QuestItemDropInfos/item"):
            iid = val(dr, "ItemId")
            collectible["rules"] += 1
            if iid in need:
                collectible["objective_rules"] += 1
            if iid not in items:
                missing_drop.add(iid)
    assert len(changes) == 19 and len({b for b, _ in changes.values()}) == 7
    missing_dep = {p for v in rules.values() for p in v[4] | v[5] if p not in rules}
    # Keep mutually exclusive promotion histories SEPARATE. Iterate actual time/level gates and
    # both dependency kinds to a fixed point. No numeric-ID adjacency or fabricated transit quest.
    # This is a graph of authored eligibility, not a 19-character TCP playthrough.
    return source_ids, defaults, rules, changes, unknown_stage, gates, collectible, missing_drop, missing_dep


def eligible_graph_node(qid, r, lv, completed, klass, target, seed, defaults):
    cat, ql, lim, allowed, prev, alt, excluded, change = r
    if qid in completed or change and change != target or ql > lv:
        return False
    if allowed and klass not in allowed or lim and not lim[0] <= lv <= lim[-1]:
        return False
    if not prev <= completed or alt and not alt & completed or excluded & completed:
        return False
    if not completed and qid != seed:
        return False
    # Disallow another character's starter route even when a source omitted Classes.
    if qid != seed and qid in defaults.values():
        return False
    return True


def resolve_promotion_branch(target, base, promote, defaults, rules):
    seed = defaults[base]
    assert seed in rules
    completed = set()
    history = []
    klass = base
    for lv in range(1, 76):
        changed = True
        while changed:
            changed = False
            for qid, r in sorted(
                rules.items(), key=lambda t: (t[0] != seed, t[1][7] != "", t[1][1], t[0])
            ):
                if not eligible_graph_node(qid, r, lv, completed, klass, target, seed, defaults):
                    continue
                change = r[7]
                if change:
                    klass = change
                completed.add(qid)
                changed = True
                history.append((qid, lv))
    terminal = [q for q in completed if rules[q][0] == "MAIN" and rules[q][1] == 75]
    assert (
        history and history[0][0] == seed and promote in completed and klass == target and terminal
    ), (target, promote, terminal)
    return {
        "base": base,
        "birth_quest": seed,
        "promotion_quest": promote,
        "completed_nodes_in_order": len(completed),
        "main": sum(rules[q][0] == "MAIN" for q in completed),
        "main_at_75": len(terminal),
    }


def check_graph(db, resources):
    source_ids, defaults, rules, changes, unknown_stage, gates, collectible, missing_drop, missing_dep = (
        read_quest_graph(db, resources)
    )
    summaries = {}
    for target, (base, promote) in sorted(changes.items()):
        summaries[target] = resolve_promotion_branch(target, base, promote, defaults, rules)
    return {
        "effective_quests": len(rules),
        "cn_source_ids": len(source_ids),
        "promotion_branches": summaries,
        "stage_refs_without_row": sorted(unknown_stage),
        "prerequisite_ids_without_rule": sorted(missing_dep),
        "min_difficulty": dict(gates),
        "drop_rules": dict(collectible),
        "nonexistent_drop_ids_never_fabricated": sorted(missing_drop),
    }


def add_stage_catalogues(db, stages):
    # Per-stage original catalogue composition, not the clear-card outcome or drop probability.
    set_rows = list(
        db.execute("""SELECT DISTINCT i.Grade,CAST(i.ItemLevel AS INT),i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart
        FROM ItemInfo i JOIN EquipmentSetInfo e ON e.Id=i.EquipInfo_EquipmentSetInfoId AND e.src_file='Item/EquipmentSetInfo.xml'
        WHERE i.Grade IN ('RARE','LEGENDARY') AND i.InventoryTab='EQUIPMENT_TAB' AND COALESCE(i.EquipInfo_EquipPart,'')<>''
          AND COALESCE(i.StatusCondition_key,'')='' AND lower(COALESCE(i.NoDropFromStageClear,'')) NOT IN ('true','1')
          AND lower(COALESCE(i.EquipInfo_IsTemplateItem,'')) NOT IN ('true','1')""")
    )
    for st in stages:
        raw = db.execute(
            "SELECT StageClearRewardRule_EquipableItemLevelRange FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
            (st["stage"],),
        ).fetchone()[0]
        lo, hi = map(int, re.findall(r"\d+", raw))
        st["set_part_catalogue"] = {}
        for key, ceiling in [("native", hi), ("hell_adjacent", hi + 1)]:
            parts = collections.defaultdict(set)
            for grade, lev, set_id, part in set_rows:
                if lo <= lev <= ceiling:
                    parts[grade + "/" + set_id].add(part)
            st["set_part_catalogue"][key] = {name: sorted(p) for name, p in sorted(parts.items())}


def describe_drop_rule(pool, diff, rank, xml, source, probabilities, item_ids,
                       category_sources, categories, unresolved):
    row = ET.fromstring(xml)
    assert (val(row, "DropRuleName"), val(row, "Difficulty"), val(row, "Rank")) == (
        pool,
        diff,
        rank,
    )
    details = {"source": source}
    for group in ("RandomDropInfo", "SurelyDropInfo"):
        n = row.find(group)
        parts = probabilities(n, "Equipable/EquipPartProbabilities", "EquipPart")
        grades = probabilities(n, "Equipable/GradeProbability", "ItemGrade")
        specific = probabilities(
            n, "DropInfos" if group == "RandomDropInfo" else "Specific/DropInfos", "Id"
        )
        unresolved.update(set(specific) - item_ids)
        details[group] = {
            "equip_weight": val(n, "Equipable/Probability", "0") if n is not None else "0",
            "parts": parts,
            "grades": grades,
            "specific_weights": specific,
        }
    cats = sorted(ids(row, "CategoryDropInfoIds"))
    details["categories"] = cats
    for name in cats:
        if name not in category_sources:
            unresolved.add("category:" + name)
            continue
        if name in categories:
            continue
        n = ET.fromstring(category_sources[name])
        assert val(n, "Id") == name
        specific = probabilities(n, "DropInfos", "Id")
        unresolved.update(set(specific) - item_ids)
        categories[name] = {"drop_probability": val(n, "DropProbability"), "items": specific}
    return details


def audit_drop_pools(db, stages):
    """Inspect the actual nested random/sure/category weights; a rank row alone is not evidence."""
    item_ids = {x[0] for x in db.execute("SELECT DISTINCT Id FROM ItemInfo")}
    category_sources = dict(db.execute("SELECT category_id,definition_xml FROM monster_loot_category"))
    pools = {}
    categories = {}
    unresolved = set()
    weights = 0

    def probabilities(n, path, label):
        nonlocal weights
        if n is None:
            return {}
        result = {}
        for i in n.findall(path + "/item"):
            k = val(i, label)
            v = decimal.Decimal(val(i, "Probability", "0").strip())
            assert k and v.is_finite() and v >= 0, (path, k, v)
            result[k] = result.get(k, decimal.Decimal(0)) + v
            weights += 1
        return {k: str(v) for k, v in sorted(result.items())}

    for pool in sorted({st["rule"] for st in stages}):
        ranks = {}
        for diff, rank, xml, source in db.execute(
            "SELECT difficulty,rank,definition_xml,source FROM monster_loot_rule WHERE rule_id=? ORDER BY 1,2",
            (pool,),
        ):
            details = describe_drop_rule(pool, diff, rank, xml, source, probabilities, item_ids,
                                         category_sources, categories, unresolved)
            ranks[rank + "/" + diff] = details
        assert set(ranks) == {
            r + "/" + d
            for r in ("NORMAL", "ELITE", "CHAMPION", "NAMED", "BOSS")
            for d in ("NORMAL", "CHALLENGE", "MASTER", "HELL")
        }
        pools[pool] = ranks
    add_stage_catalogues(db, stages)
    assert weights > 0 and categories
    return {
        "unique_native_rules": len(pools),
        "rank_difficulty_rows": sum(map(len, pools.values())),
        "individual_weight_leaves_audited": weights,
        "rules": pools,
        "supplemental_categories": categories,
        "unresolved_native_references_not_synthesized": sorted(unresolved),
    }


def parse_quest_oracle(stdout):
    rates = {}
    geom = 0
    min_service = {}
    prod = None
    for line in stdout.splitlines():
        fields = line.split("\t")
        if fields[0] == "WEIGHT":
            d, ch, lg, new, own = map(int, fields[1:])
            rates[d] = (ch, lg, new, own)
        if fields[0] == "GEOMETRY":
            geom = int(fields[1])
        if fields[0] == "MIN_DIFFICULTY":
            min_service[fields[2]] = {"quest": fields[1], "reject_below_accept_at": int(fields[3])}
        if fields[0] == "SET_DRAWS":
            prod = {
                "draws": int(fields[1]),
                "different_item": int(fields[2]),
                "partial_set": fields[3],
                "hell_legendary": fields[4],
            }
    assert (
        len(rates) == 4
        and geom > 0
        and set(min_service) == {"NORMAL", "CHALLENGE", "MASTER", "HELL"}
        and prod
        and prod["draws"] >= 8
    )
    return rates, geom, min_service, prod


def endgame_stages(db):
    stages = []
    for name, level, pool, reward, src in db.execute(
        "SELECT Id,Level,ItemDropRule_Id,StageClearRewardRule_Id,src_file FROM StageInfo WHERE StageType='STAGE' ORDER BY Id"
    ):
        if not re.fullmatch("Ep0[456]Stage[0-9A-F]{2}", name):
            continue
        ranks = db.execute(
            "SELECT rank,difficulty,COUNT(*) FROM monster_loot_rule WHERE rule_id=? GROUP BY 1,2",
            (pool,),
        ).fetchall()
        assert ranks, (name, pool)
        stages.append(
            {
                "stage": name,
                "level": int(level),
                "rule": pool,
                "clear_rule": reward,
                "rank_difficulties": {
                    r: sorted(d for rr, d, _ in ranks if rr == r)
                    for r in sorted({rr for rr, _, _ in ranks})
                },
            }
        )
    assert any(re.search(r"0[A-D]$", x["stage"]) for x in stages)
    return stages


def model_set_collection(db, rates):
    # Nine-part CN sets share the draw of a part, not one independent roll per duplicate weapon.
    player_sets = db.execute("""SELECT DISTINCT e.Id,e.EquipParts FROM EquipmentSetInfo e JOIN ItemInfo i ON i.EquipInfo_EquipmentSetInfoId=e.Id
       WHERE e.src_file='Item/EquipmentSetInfo.xml' AND i.InventoryTab='EQUIPMENT_TAB' AND CAST(i.ItemLevel AS INT) BETWEEN 35 AND 60
       AND i.Grade='RARE' AND length(e.EquipParts)>0 ORDER BY e.Id""").fetchall()
    assert player_sets
    selected, parts = max(player_sets, key=lambda x: len(set(x[1].split("|"))))
    n = len(set(parts.split("|")))
    assert n >= 2
    rng = random.Random(623075)
    models = {}
    for d, (chance, lg, new, own) in rates.items():
        # Conditional on a chosen card being eligible and a wearable set at this tier. If the
        # native pool has no appropriate set, these are not real-world per-clear promises.
        t = 0
        means = []
        p = chance / 100
        for _ in range(1200):
            draws = 0
            for k in range(n):
                succeed = p * ((n - k) * new / ((n - k) * new + k * own))
                draws += (
                    1 + math.floor(math.log1p(-rng.random()) / math.log1p(-succeed))
                    if succeed < 1
                    else 1
                )
            means.append(draws)
        means.sort()
        expect = sum(((n - k) * new + k * own) / ((n - k) * new * p) for k in range(n))
        assert abs(sum(means) / len(means) - expect) < 0.12 * expect
        models[d] = {
            "eligible_card_rate": p,
            "legendary_if_eligible": lg / 100,
            "expected_chosen_cards": round(expect, 3),
            "mean_1200": round(sum(means) / len(means), 3),
            "p90": means[len(means) * 9 // 10],
        }
    return selected, n, models


def endgame(db, jar, dbpath):
    base = Path(__file__).resolve().parents[2]
    cp = os.pathsep.join(map(str, [jar, *sorted((base / "app/lib").glob("*.jar"))]))
    stdout = subprocess.check_output(
        [find_java(), "-cp", cp, "org.jfzr.balance.Phase3QuestAudit", str(dbpath)], text=True
    )
    rates, geom, min_service, prod = parse_quest_oracle(stdout)
    stages = endgame_stages(db)
    pool_audit = audit_drop_pools(db, stages)
    selected, n, models = model_set_collection(db, rates)
    return {
        "stages": stages,
        "native_pools": pool_audit,
        "geometry_centers_and_outside_checked": geom,
        "example_set": selected,
        "parts": n,
        "graduate_model": models,
        "server_set_draws": prod,
        "native_difficulty_gates": min_service,
        "note": "Chosen eligible card opportunities, not full-run or Windows-client measurements.",
    }


def body_for_selection(q, selected=""):
    return wstr(q) + wstr(selected) + bytes([0])


def check_difficulty_fixture(s, r):
    """Two phase-isolated fixtures AFTER the unfaked starter/collection/settlement proof.
    Install ONLY the documented initial progress and the level/licence for each quest, in
    this disposable DB. No kill, death, item, objective credit or settlement is injected.
    Test each actual spawned target below/at the configured entry threshold over native TCP.
    """
    results = []
    for q, st, npc in [
        ("Ep02Stage01_004_Uh", "Ep02Stage01", "Parliament_Gun"),
        ("Ep03Stage01_006_Uh", "Ep03Stage01", "HobGoblinMiner"),
    ]:
        d, threshold = seed_difficulty_fixture(s, r, q, st)
        for selected in (threshold - 1, threshold):
            observe_difficulty_credit(s, r, q, st, npc, selected, d, threshold, results)
    return results


def actual(z):
    with LocalServer(z.jar, z.db, z.resource_root, z.work_dir / "wire") as s:
        r = Runner(s, 6307)
        r.visible_loot = set()
        state, counts, trace, diffs, tested, ledger, rewardop, replay = collection_context(s, r)
        r.after_claim = replay
        try:
            assert r.login() == (True, "Ep01Stage01")
            r.dungeon("Ep01Stage01", True)
            assert r.login() == (False, "Ep01Village01")
            r.go_town()

            def reject_location(index):
                if index:
                    return
                old = state("Ep01Stage01_001")
                # An unauthenticated position claim cannot satisfy a quest. This sector event is not
                # a configured QuestCondition; don't manufacture a success acknowledgement.
                r.g.send(0xD67A, b"")
                r.g.drain()
                assert state("Ep01Stage01_001") == old

            r.dungeon("Ep01Stage02", on_sector=reject_location)
            selection = select_starter_reward(s, r)
            quest, stage, iid, seen = begin_collection_stage(r, state, counts)
            for index, sector in enumerate(("Sector01", "Sector02", "Sector03", "Sector04")):
                play_collection_sector(s, r, stage, sector, index)
                trace.append(sector)
            collect_quest_item(s, r, state, counts, quest, iid, seen, rewardop, replay)
            pick = submit_collection_reward(s, r, counts, quest, iid)
            records = ledger()
            verify_native_stage_xp(s, r, records, diffs)
            min_cases = check_difficulty_fixture(s, r)
            s.verify_log()
        finally:
            r.close()
    s.verify_log()
    return {
        "real_item_quest": quest,
        "acquired_then_consumed": iid,
        "native_choice": selection,
        "collection_choice": pick,
        "min_difficulty_tcp_fixtures": min_cases,
        "sector_order": trace,
        "duplicate_pickup_and_submission_checked": True,
        "native_replay_runs": tested,
        "ledger_rows": len(records),
        "native_xp": diffs,
        "invalid_location_uplink_granted_nothing": True,
        "zero_server_errors": True,
    }




def seed_difficulty_fixture(s, r, q, st):
    with sqlite3.connect(s.db) as c:
        c.execute("PRAGMA foreign_keys=ON")
        c.execute("BEGIN IMMEDIATE")
        rule = ET.fromstring(
            c.execute(
                "SELECT definition_xml FROM quest_rule_definition WHERE quest_id=?", (q,)
            ).fetchone()[0]
        )
        d = val(rule, "CompleteCondition/MinimumDifficulty")
        threshold = c.execute(
            "SELECT wire_value FROM stage_difficulty_enum WHERE name=?", (d,)
        ).fetchone()[0]
        level = c.execute(
            "SELECT MAX(CAST(Level AS INTEGER)) FROM StageInfo WHERE Id=?", (st,)
        ).fetchone()[0]
        c.execute("UPDATE game_character SET level=MAX(level,?) WHERE id=?", (level, r.cid))
        c.execute(
            "INSERT INTO character_quest(character_id,quest_id,state,state_num,source) VALUES(?,?,'ACCEPTED',3,'isolated-minimum-difficulty-fixture') ON CONFLICT(character_id,quest_id) DO UPDATE SET state='ACCEPTED',state_num=3",
            (r.cid, q),
        )
        for objective in rule.findall("CompleteCondition/NpcConditions/item"):
            key = val(objective, "Key")
            n = int(val(objective, "Value"))
            stages = "|".join(sorted(ids(objective, "ApprovedStages")))
            c.execute(
                "INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?)",
                (r.cid, q, val(objective, "Type"), key, n, n, stages),
            )
        c.execute(
            """INSERT OR IGNORE INTO character_stage_license(character_id,stage_id,difficulty,oid,source)
              SELECT ?,?,?,COALESCE(MAX(oid),0)+1,'isolated-minimum-difficulty-fixture' FROM character_stage_license""",
            (r.cid, st, d),
        )
        c.commit()
    return d, threshold


def observe_difficulty_credit(s, r, q, st, npc, selected, d, threshold, results):
    r.g.send(0xD20F, build_start_stage(st, difficulty=selected))
    r.g.until(0x8D99)
    r.g.drain()
    r.g.send(0xFE97, struct.pack("<I", 87))
    _, a = r.g.until(0x9F65)
    a += r.g.drain()
    r.g.send(0x8D5C, bytes(16))
    _, b = r.g.until(0x15F7)
    b += r.g.drain()
    mapping = r.popids(st, "Sector01")
    targets = [
        m
        for m in parse_spawn_npcs(a + b)
        if (m[5] if m[0] == "wave" else mapping.get(m[2])) == npc
    ]
    assert targets, (q, st, npc)
    remaining = lambda: s.query(
        "SELECT remaining_count FROM character_quest_objective WHERE character_id=? AND quest_id=? AND condition_key=?",
        (r.cid, q, npc),
    )[0][0]
    before = remaining()
    r.hits(targets[:1], st, "Sector01", 0x43D1)
    after = remaining()
    assert before - after == int(selected >= threshold), (q, selected, before, after)
    results.append(
        {
            "quest": q,
            "stage": st,
            "wire_difficulty": selected,
            "minimum": d,
            "target": npc,
            "kill_credit": before - after,
        }
    )
    r.g.send(0x943F)
    r.g.until(0x2B67)
    r.go_town()


def collection_context(s, r):
    state = lambda name: s.query(
        "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", (r.cid, name)
    )
    counts = lambda iid: s.query(
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0",
        (r.cid, iid),
    )[0][0]

    def rows(table, cols="*"):
        return s.query(
            f"SELECT {cols} FROM {table} WHERE character_id=? ORDER BY run_id,asset", (r.cid,)
        )

    tested = []
    trace = []
    diffs = {}

    def ledger():
        lines = rows(
            "p3_stage_ledger",
            (
                'asset,before_value,stage_base,difficulty_delta,card_delta,solo_d'
                'elta,cap_delta,after_value,run_id'
            ),
        )
        assert lines and all(x[1] + sum(x[2:7]) == x[7] for x in lines)
        assert set(x[0] for x in lines) == {"XP", "GOLD", "CASH", "BOUND"}
        for n, t in s.query(
            "SELECT COUNT(*),SUM(amount) FROM p3_stage_posting WHERE character_id=? GROUP BY run_id,asset",
            (r.cid,),
        ):
            assert n == 2 and t == 0
        return lines

    rewardop = op_hash16("dfaaf8a1f9b84f14172a64c8eb308760")

    def replay():
        lines = ledger()
        p = s.query(
            "SELECT level,exp,gold,cash_point,bound_cash_point FROM game_character c JOIN account a ON a.id=c.account_id WHERE c.id=?",
            (r.cid,),
        )
        r.g.send(6941, struct.pack("<I", 1))
        r.g.until(rewardop)
        assert lines == ledger() and p == s.query(
            "SELECT level,exp,gold,cash_point,bound_cash_point FROM game_character c JOIN account a ON a.id=c.account_id WHERE c.id=?",
            (r.cid,),
        )
        tested.append(len(lines) // 4)

    return state, counts, trace, diffs, tested, ledger, rewardop, replay


def select_starter_reward(s, r):
    start = s.query(
        "SELECT ci.DefaultQuest FROM ClassInfo ci JOIN game_character ch ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=?",
        (r.cid,),
    )[0][0]
    selection = s.query(
        """SELECT q.CompleteReward_SelectableItems_key FROM Quest q JOIN ItemInfo i ON i.Id=q.CompleteReward_SelectableItems_key
             JOIN game_character ch ON ch.id=? WHERE q.Id=? AND (COALESCE(i.EquipInfo_EquipCategory,'')='' OR EXISTS
              (SELECT 1 FROM class_equip_category ce WHERE ce.class_type=ch.class_id AND ce.category=i.EquipInfo_EquipCategory))
              ORDER BY q.row_id LIMIT 1""",
        (r.cid, start),
    )[0][0]
    r.g.send(0x0138, body_for_selection(start, selection))
    r.g.drain()
    assert s.query(
        "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?",
        (r.cid, start),
    ) == [(1,)]
    return selection


def begin_collection_stage(r, state, counts):
    quest = "Ep01Stage03_009"
    stage = "Ep01Stage03"
    iid = "Ep01Stage03_009_QuestItem_001"
    r.g.send(1202, wstr(quest))
    r.g.drain()
    assert state(quest) == [("ACCEPTED",)], state(quest)
    assert counts(iid) == 0
    # Keep the actual S2C drops, including non-first items in a multi-drop frame.
    seen = []
    listener = r.g.on_frame

    def rx(op, b):
        listener(op, b)
        if op == 0x75A0:
            seen.append(b)

    r.g.on_frame = rx
    r.g.send(0xD20F, build_start_stage(stage))
    r.g.until(0x8D99)
    r.g.drain()
    return quest, stage, iid, seen


def play_collection_sector(s, r, stage, sector, index):
    if index:
        r.g.send(0xD753, wstr("Warp01" if index == 1 else "Warp02"))
        b, _ = r.g.until(0x9A08)
        assert read_wstr(b)[0] == sector
    r.g.send(0xFE97, struct.pack("<I", 92))
    _, load = r.g.until(0x9F65 if not index else 0x7B86)
    load += r.g.drain()
    r.g.send(0x8D5C, bytes(16))
    _, finish = r.g.until(0x15F7)
    finish += r.g.drain()
    target = 0xBA2A if index == 3 else 0x43D1
    before = r.rx[target]
    seenspawn = set()

    def fight(frames):
        npcs = [n for n in parse_spawn_npcs(frames) if n[1] not in seenspawn]
        seenspawn.update(n[1] for n in npcs)
        r.hits(npcs, stage, sector, target)

    fight(load + finish)
    if r.rx[target] == before:
        # Only request canonical group ordinals; never synthesize actor deaths.
        groups = s.query(
            """SELECT DISTINCT CAST(w._ordinal AS INT) FROM AdditionalNpcPopInfosType w JOIN Sector s ON
                      w._parent_row_id=CAST(s.row_id AS TEXT) AND w._parent_table='Sector' JOIN StageInfo t
                      ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY 1""",
            (stage, sector),
        )
        for (g,) in groups:
            r.g.send(0x59CB, struct.pack("<II", g, 0))
            _, sp = r.g.until(0xF8EC)
            fight(sp + r.g.drain())
            if r.rx[target] > before:
                break
    assert r.rx[target] > before, (stage, sector, target)


def collect_quest_item(s, r, state, counts, quest, iid, seen, rewardop, replay):
    assert state(quest) == [("ACCEPTED",)] and counts(iid) == 0
    drop = s.query(
        "SELECT id,quantity FROM monster_ground_loot WHERE character_id=? AND item_id=? AND sector_id='Sector04' AND state='GROUND'",
        (r.cid, iid),
    )
    assert len(drop) == 1 and drop[0][1] == 1, drop
    serial = 0x60000000 + drop[0][0]
    assert any(struct.pack("<I", serial) in packet for packet in seen)
    for n in range(2):
        r.g.send(0x825B, struct.pack("<I", serial))
        b, _ = r.g.until(0xC8AD)
        assert struct.unpack_from("<II", b) == (serial, 0) and counts(iid) == 1
    assert state(quest) == [("COMPLETABLE",)]
    r.g.send(6941, struct.pack("<I", 1))
    r.g.until(rewardop)
    replay()
    r.g.send(0x943F)
    b, _ = r.g.until(0x2B67)
    assert read_wstr(b)[0] == "Ep01Village01"
    r.go_town()


def submit_collection_reward(s, r, counts, quest, iid):
    # Empty choice must not consume the collectible. Then select an actual role-wearable reward.
    r.g.send(0x0138, body_for_selection(quest))
    r.g.drain()
    assert counts(iid) == 1
    pick = s.query(
        """SELECT DISTINCT q.CompleteReward_SelectableItems_key FROM Quest q JOIN ItemInfo i ON i.Id=q.CompleteReward_SelectableItems_key
               JOIN game_character ch ON ch.id=? JOIN class_equip_category ce ON ce.class_type=ch.class_id AND ce.category=i.EquipInfo_EquipCategory
               WHERE q.Id=? ORDER BY q.row_id LIMIT 1""",
        (r.cid, quest),
    )[0][0]
    held = counts(pick)
    r.g.send(0x0138, body_for_selection(quest, pick))
    r.g.drain()
    assert (
        counts(pick) == held + 1
        and counts(iid) == 0
        and s.query(
            "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?",
            (r.cid, quest),
        )
        == [(1,)]
    )
    r.g.send(0x0138, body_for_selection(quest, pick))
    r.g.drain()
    assert counts(pick) == held + 1
    assert s.query(
        "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE'",
        (r.cid, quest),
    ) == [(1,)]
    return pick


def verify_native_stage_xp(s, r, records, diffs):
    runs = {x[8] for x in records}
    for run in runs:
        stage_name, difficulty = s.query(
            "SELECT stage_id,difficulty FROM stage_settlement_run WHERE character_id=? AND run_id=?",
            (r.cid, run),
        )[0]
        raw, rate = s.query(
            "SELECT s.ClearExp,d.StageClearBonus_ExpBonusRate FROM StageInfo s JOIN StageDifficultySettingInfo d ON d.Id=? WHERE s.Id=? ORDER BY s.row_id LIMIT 1",
            (difficulty, stage_name),
        )[0]
        xp = next(x for x in records if x[8] == run and x[0] == "XP")
        mult = s.query(
            "SELECT multiplier FROM character_exp_event WHERE character_id=? AND event_key=?",
            (r.cid, "stage:clear:" + run),
        )[0][0]
        expected = int(decimal.Decimal(raw) * (1 + decimal.Decimal(rate))) * mult
        assert xp[2] + xp[3] == expected, (stage_name, expected, xp)
        diffs[stage_name] = {
            "difficulty": difficulty,
            "xp_base": xp[2],
            "xp_difficulty_delta": xp[3],
            "native_xp_at_launch_multiplier": expected,
        }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    root = Path(__file__).resolve().parents[2]
    env = os.environ
    for key, default in [
        ("jar", env.get("JFZR_JAR", root / "server-source/build/server.jar")),
        ("db", env.get("JFZR_TEST_DB", root / "data/jfzr.db")),
        ("resource-root", env.get("JFZR_RESOURCE_ROOT", root / "Resource")),
        ("work-dir", env.get("JFZR_P3_WORK_DIR")),
    ]:
        p.add_argument("--" + key, type=Path, default=default)
    p.add_argument("--audit-only", action="store_true")
    z = p.parse_args()
    if z.work_dir is None:
        z.work_dir = Path(tempfile.mkdtemp(prefix="jfzr-p3-track3-"))
    z.jar = z.jar.resolve()
    z.db = z.db.resolve()
    z.resource_root = z.resource_root.resolve()
    z.work_dir = z.work_dir.resolve()
    if (
        not z.jar.is_file()
        or not z.db.is_file()
        or not (z.resource_root / "Common/Database/Quest/Quest_CN.xml").is_file()
    ):
        p.error(
            (
                'Provide an actual compiled --jar, verified --db and full --resource-'
                'root (or JFZR_JAR/JFZR_TEST_DB/JFZR_RESOURCE_ROOT).'
            )
        )
    z.work_dir.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(z.db.resolve().as_uri() + "?mode=ro&immutable=1", uri=True) as db:
        db.execute("PRAGMA temp_store=MEMORY")
        report = {"quest_graph": check_graph(db, z.resource_root), "endgame": endgame(db, z.jar, z.db)}
    if not z.audit_only:
        report["tcp"] = actual(z)
        report["zero_server_errors"] = report["tcp"]["zero_server_errors"]
    (z.work_dir / "p3-quest-settlement.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(
        json.dumps(
            dict(
                quests=report["quest_graph"]["effective_quests"],
                branches=len(report["quest_graph"]["promotion_branches"]),
                endgame_stages=len(report["endgame"]["stages"]),
                tcp=report.get("tcp"),
                zero_server_errors=report.get("zero_server_errors"),
            )
        )
    )


if __name__ == "__main__":
    main()
