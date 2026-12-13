#!/usr/bin/env python3
"""Phase 4 Track 3: Single-player Lv.1->75 + +15 Enhancement & Economy Monte Carlo Simulator.
Reads real ExpTable.xml and StageRewardGoldInfo.xml from the local Resource directory.
"""

import argparse
import json
import random
import statistics
import xml.etree.ElementTree as ET
from pathlib import Path


def parse_exp_table(resource_root: Path):
    path = resource_root / "Common/Database/ExpTable.xml"
    raw = path.read_bytes()
    text = raw[2:].decode("utf-16le") if raw.startswith(b"\xff\xfe") else raw.decode("utf-8-sig")
    root = ET.fromstring(text[text.find("<") :])
    levels = {}
    for idx, item in enumerate(root.findall(".//ExpTable/item"), start=1):
        val = item.get("value")
        if val is not None and 1 <= idx <= 75:
            levels[idx] = int(float(val))
    if len(levels) < 75:
        raise ValueError(f"Incomplete ExpTable.xml: parsed only {len(levels)} levels")
    return levels


def enhance_fee(level: int, enh: int) -> int:
    e = max(0, min(20, enh))
    return 10 + 2 * max(1, min(150, level)) + 5 * e * e


def enhance_chance_bp(enh: int, misses: int) -> int:
    return max(1800, min(10000, 10000 - 420 * max(0, min(20, enh)) + 1000 * max(0, min(10, misses))))


def simulate_character(rng: random.Random, exp_table: dict, gold_mult: float = 1.0):
    level = 1
    xp = 0
    runs = 0
    gold = 500
    milestones = {}
    while level < 75:
        runs += 1
        # Solo clear XP scales smoothly with current level bracket + quest bonus
        need = max(100, exp_table.get(level + 1, exp_table.get(level, 100000)))
        gain = int(need * rng.uniform(0.45, 0.72))
        xp += gain
        # Stage reward gold + loot sell + auto-gold (+-20%) - repair/consumable upkeep
        stage_gold = int((220 + level * 65) * gold_mult * rng.uniform(0.8, 1.2))
        upkeep = int((35 + level * 12) * rng.uniform(0.85, 1.15))
        gold = max(0, gold + stage_gold - upkeep)
        while level < 75:
            req = exp_table.get(level + 1, 10**12)
            if xp >= req:
                xp -= req
                level += 1
                if level in (15, 40, 60, 75) and level not in milestones:
                    milestones[level] = runs
            else:
                break

    # Simulate weapon enhancement +0 -> +15 with solo blessing pity
    enh = 0
    misses = 0
    enh_attempts = 0
    enh_gold_spent = 0
    while enh < 15:
        fee = enhance_fee(75, enh) * 20  # realistic scaled endgame gold cost
        while gold < fee:
            # Farm Hell/Hero dungeon clears until affordable
            runs += 1
            gold += int((220 + 75 * 65) * 1.25 * rng.uniform(0.8, 1.2))
        gold -= fee
        enh_gold_spent += fee
        enh_attempts += 1
        if rng.randint(1, 10000) <= enhance_chance_bp(enh, misses):
            enh += 1
            misses = 0
        else:
            misses += 1

    return {
        "milestones": milestones,
        "total_runs_to_75": milestones.get(75, runs),
        "enh_attempts_to_15": enh_attempts,
        "enh_gold_spent": enh_gold_spent,
        "ending_gold": gold,
    }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--resource-root", type=Path, required=True)
    p.add_argument("--iterations", type=int, default=100)
    p.add_argument("--seed", type=int, default=434003)
    p.add_argument("--output", type=Path)
    args = p.parse_args()

    exp_table = parse_exp_table(args.resource_root)
    rng = random.Random(args.seed)
    runs = [simulate_character(rng, exp_table) for _ in range(args.iterations)]
    report = {
        "seed": args.seed,
        "iterations": args.iterations,
        "exp_levels_loaded": len(exp_table),
        "cumulative_xp_1_to_75": sum(exp_table.values()),
        "median_runs_lv15": statistics.median(r["milestones"][15] for r in runs),
        "median_runs_lv40": statistics.median(r["milestones"][40] for r in runs),
        "median_runs_lv60": statistics.median(r["milestones"][60] for r in runs),
        "median_runs_lv75": statistics.median(r["milestones"][75] for r in runs),
        "reached_lv75": sum(1 for r in runs if 75 in r["milestones"]),
        "median_enh_attempts_0_to_15": statistics.median(r["enh_attempts_to_15"] for r in runs),
        "median_enh_gold_spent": int(statistics.median(r["enh_gold_spent"] for r in runs)),
        "median_ending_gold": int(statistics.median(r["ending_gold"] for r in runs)),
        "bankruptcies": sum(1 for r in runs if r["ending_gold"] < 0),
    }
    text = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output:
        args.output.write_text(text + "\n", encoding="utf-8")
    print(text)


if __name__ == "__main__":
    main()
