# 【模块职责】验证方向感知 Opcode 目录索引、三层静态配对表与会话级 FIFO 配对器的准确率与边界约束。
# 【上游入口与下游输出】由 pytest 或 unittest 执行；只读读取 opcodes.csv 与 p12_wire_schemas.tsv 验证行为。
# 【线程模型与不变量】所有测试无状态、可重复执行，不修改仓库内任何存量数据或源码文件。
# 【安全修改指南】增补协议场景时保持单函数 <=50 行与三层嵌套内，不弱化准确率与碰撞断言。

"""L102 方向感知 Opcode 索引与三层 C2S→S2C 会话 FIFO 配对器单元测试与多会话基准验证。"""

from __future__ import annotations

import json
from pathlib import Path
import random
import sys
import tracemalloc
import unittest

THIS_DIR = Path(__file__).resolve().parent
if str(THIS_DIR) not in sys.path:
    sys.path.insert(0, str(THIS_DIR))

from l102_protocol_pairing import (  # noqa: E402
    DEFAULT_OPCODES_CSV,
    DEFAULT_P12_TSV,
    OpcodeCatalog,
    PairingTable,
    SessionFifoPairer,
    annotate_jsonl_lines,
    main,
)

EXPECTED_CROSS_DIR: dict[int, tuple[tuple[str, str], tuple[str, str]]] = {
    0x021F: (
        ("GuildSystem", "Apple::Protocol::ToServer::GuildSystem::ReceiveSiegeReward"),
        ("StageSystem", "Apple::Protocol::FromServer::StageSystem::LicenseSet"),
    ),
    0x4719: (
        ("DailyTodoSystem", "Apple::Protocol::ToServer::DailyTodoSystem::RequestResetDailyTodo"),
        ("ActorSystem", "Apple::Protocol::FromServer::ActorSystem::DpsStageInfosChange"),
    ),
    0x584E: (
        ("StageSystem", "Apple::Protocol::ToServer::StageSystem::JoinTestVillage"),
        ("InventorySystem", "Apple::Protocol::FromServer::InventorySystem::ItemLockStateChangeList"),
    ),
    0x5C9F: (
        ("SessionSystem", "Apple::Protocol::ToServer::SessionSystem::UpdatePlayerOption"),
        ("ActionSystem", "Apple::Protocol::FromServer::ActionSystem::RollDice"),
    ),
    0x729D: (
        ("ActionSystem", "Apple::Protocol::ToServer::ActionSystem::SetSkillInfiniteMode"),
        ("TradeSystem", "Apple::Protocol::FromServer::TradeSystem::PutGold"),
    ),
    0x82C2: (
        ("StageSystem", "Apple::Protocol::ToServer::StageSystem::GetChaosTowerRandomBuff"),
        ("StageSystem", "Apple::Protocol::FromServer::StageSystem::AdditionalNpcPopFailed"),
    ),
    0xB1CA: (
        ("MarketSystem", "Apple::Protocol::ToServer::MarketSystem::RequestBuyProductInfo"),
        ("SubMissionSystem", "Apple::Protocol::FromServer::SubMissionSystem::OnActiveSubMissionChange"),
    ),
    0xBA74: (
        ("GuildSystem", "Apple::Protocol::ToServer::GuildSystem::GetSiegeOwners"),
        ("StageSystem", "Apple::Protocol::FromServer::StageSystem::StageReward"),
    ),
}

EXPECTED_SAME_DIR_KEYS: set[tuple[int, str]] = {
    (0x06D8, "C2S"),
    (0x3DD6, "S2C"),
    (0x4498, "C2S"),
    (0x498A, "S2C"),
    (0x6E21, "S2C"),
    (0x930F, "S2C"),
    (0xC843, "C2S"),
    (0xD41F, "C2S"),
    (0xE727, "S2C"),
    (0xE7E5, "S2C"),
}


class TestProtocolPairing(unittest.TestCase):
    """覆盖方向感知索引、三层静态配对与会话级 FIFO 消歧的核心验证。"""

    @classmethod
    def setUpClass(cls) -> None:
        cls.catalog = OpcodeCatalog.from_csv(DEFAULT_OPCODES_CSV)
        cls.table = PairingTable.build(cls.catalog, DEFAULT_P12_TSV)

    def test_cross_direction_collisions_exact(self) -> None:
        collisions = self.catalog.cross_direction_collisions()
        self.assertEqual(set(collisions.keys()), set(EXPECTED_CROSS_DIR.keys()))
        for opcode, (c2s_exp, s2c_exp) in EXPECTED_CROSS_DIR.items():
            c2s_entry = self.catalog.lookup(opcode, "C2S")
            s2c_entry = self.catalog.lookup(opcode, "S2C")
            self.assertIsNotNone(c2s_entry)
            self.assertIsNotNone(s2c_entry)
            self.assertEqual((c2s_entry.system, c2s_entry.primary_name), c2s_exp)
            self.assertEqual((s2c_entry.system, s2c_entry.primary_name), s2c_exp)

    def test_same_direction_collisions_preserve_aliases_and_filter(self) -> None:
        same_dir = self.catalog.same_direction_collisions()
        self.assertEqual(set(same_dir.keys()), EXPECTED_SAME_DIR_KEYS)
        for entry in same_dir.values():
            self.assertGreaterEqual(len(entry.aliases), 2)
        hit_alias = self.catalog.find(name_query="BestFriendRequestCancel", direction="C2S")
        self.assertEqual([item.opcode for item in hit_alias], [0x06D8])
        hit_sys = self.catalog.find(system_query="FriendSystem", direction="C2S")
        self.assertIn(0x06D8, {item.opcode for item in hit_sys})
        hit_s2c = self.catalog.find(name_query="SetLeader", direction="S2C")
        self.assertEqual([item.opcode for item in hit_s2c], [0x3DD6])

    def test_three_layer_pairing_coverage_and_counts(self) -> None:
        stats = self.table.coverage_stats(self.catalog)
        catalog_c2s = sum(1 for _ in self.catalog.iter_direction("C2S"))
        self.assertEqual(stats["total_c2s"], catalog_c2s)
        self.assertGreaterEqual(stats["total_c2s"], 699)
        self.assertGreaterEqual(stats["p12_reply_total"], 375)
        self.assertGreaterEqual(stats["p12_stateful_ack_total"], 114)
        self.assertGreaterEqual(stats["layer1_reply_in_catalog"], 350)
        self.assertLessEqual(stats["layer1_reply_in_catalog"], stats["p12_reply_total"])
        self.assertEqual(
            stats["paired_c2s"],
            stats["layer1_reply_in_catalog"]
            + stats["layer2_core_in_catalog"]
            + stats["layer3_derived_in_catalog"],
        )
        self.assertAlmostEqual(stats["coverage_ratio"], stats["paired_c2s"] / stats["total_c2s"])
        self.assertGreaterEqual(stats["coverage_ratio"], 0.78)
        self.assertGreaterEqual(stats["paired_c2s"], 548)
        self.assertLessEqual(
            stats["paired_c2s"] + stats["stateful_ack_unpaired_in_catalog"] + stats["one_way_in_catalog"],
            stats["total_c2s"],
        )

    def test_layer2_core_session_rules_and_one_way(self) -> None:
        expected_layer2 = {
            0x712B: (0x57B6,),
            0xF707: (0x7E0B,),
            0x1299: (0xBF8A, 0x706C),
            0xB685: (0xBF8A,),
            0x80EA: (0x0867,),
            0x7D77: (0xEF48,),
            0xD102: (0x2556,),
            0xAA5B: (0xEB45,),
            0xBEDB: (0xEF98,),
            0xE3BC: (0xDC0F,),
        }
        for c2s_op, s2c_ops in expected_layer2.items():
            rule = self.table.rule_for_c2s(c2s_op)
            self.assertIsNotNone(rule)
            self.assertEqual(rule.layer, 2)
            self.assertEqual(rule.s2c_opcodes, s2c_ops)
        logoff_rule = self.table.rule_for_c2s(0x7B9C)
        self.assertIsNotNone(logoff_rule)
        self.assertEqual((logoff_rule.layer, logoff_rule.s2c_opcodes), (1, (0xD925,)))
        shutdown_rule = self.table.rule_for_c2s(0xE349)
        self.assertIsNotNone(shutdown_rule)
        self.assertEqual(shutdown_rule.route_mode, "one_way")
        self.assertEqual(shutdown_rule.s2c_opcodes, ())

    def test_layer3_same_system_invariant(self) -> None:
        for entry in self.catalog.iter_direction("C2S"):
            rule = self.table.rule_for_c2s(entry.opcode)
            if rule is None or rule.layer != 3:
                continue
            self.assertIn(rule.system, entry.systems)
            for s2c_op in rule.s2c_opcodes:
                s2c_entry = self.catalog.lookup(s2c_op, "S2C")
                self.assertIsNotNone(s2c_entry)
                self.assertIn(rule.system, s2c_entry.systems)

    def test_shared_s2c_fifo_disambiguation_all_three_groups(self) -> None:
        pairer = SessionFifoPairer(self.catalog, self.table)
        shared_cases = _collect_shared_s2c_groups(self.catalog, self.table)
        self.assertGreaterEqual(len(shared_cases), 3)
        seq = 1
        for idx, (s2c_op, first_c2s, second_c2s) in enumerate(shared_cases):
            sid = f"shared-{idx}"
            pairer.process_frame(sid, seq, 1000, first_c2s, "C2S")
            pairer.process_frame(sid, seq + 1, 1015, second_c2s, "C2S")
            reply1 = pairer.process_frame(sid, seq + 2, 1040, s2c_op, "S2C")
            reply2 = pairer.process_frame(sid, seq + 3, 1065, s2c_op, "S2C")
            self.assertEqual(reply1.paired_c2s_seq, seq)
            self.assertEqual(reply1.paired_c2s_opcode, first_c2s)
            self.assertEqual(reply1.rtt_ms, 40)
            self.assertEqual(reply2.paired_c2s_seq, seq + 1)
            self.assertEqual(reply2.paired_c2s_opcode, second_c2s)
            self.assertEqual(reply2.rtt_ms, 50)
            self.assertEqual(pairer.pending_count(sid), 0)
            seq += 10

    def test_core_session_flow_rtt_and_multi_target_switch(self) -> None:
        pairer = SessionFifoPairer(self.catalog, self.table)
        pairer.process_frame("s1", 1, 100, 0x712B, "C2S")
        r_logon = pairer.process_frame("s1", 2, 138, 0x57B6, "S2C")
        self.assertEqual((r_logon.paired_c2s_seq, r_logon.rtt_ms), (1, 38))

        pairer.process_frame("s1", 3, 200, 0x80EA, "C2S")
        r_opt = pairer.process_frame("s1", 4, 219, 0x0867, "S2C")
        self.assertEqual((r_opt.paired_c2s_seq, r_opt.rtt_ms), (3, 19))

        pairer.process_frame("s1", 5, 300, 0x1299, "C2S")
        r_sw = pairer.process_frame("s1", 6, 355, 0xBF8A, "S2C")
        self.assertEqual((r_sw.paired_c2s_seq, r_sw.rtt_ms), (5, 55))
        r_extra = pairer.process_frame("s1", 7, 360, 0x706C, "S2C")
        self.assertIsNone(r_extra.rtt_ms)
        self.assertEqual(pairer.pending_count("s1"), 0)

    def test_timeout_one_way_server_push_and_flood_cap(self) -> None:
        pairer = SessionFifoPairer(
            self.catalog,
            self.table,
            timeout_ms=500,
            max_pending_per_session=4,
        )
        f_shutdown = pairer.process_frame("s2", 1, 1000, 0xE349, "C2S")
        self.assertIsNone(f_shutdown.rtt_ms)
        self.assertEqual(pairer.pending_count("s2"), 0)

        f_push = pairer.process_frame("s2", 2, 1010, 0x021F, "S2C")
        self.assertEqual(f_push.system, "StageSystem")
        self.assertIsNone(f_push.rtt_ms)

        pairer.process_frame("s2", 3, 2000, 0x712B, "C2S")
        f_late = pairer.process_frame("s2", 4, 2600, 0x57B6, "S2C")
        self.assertIsNone(f_late.rtt_ms)
        self.assertEqual(pairer.expired_count, 1)

        for idx in range(6):
            pairer.process_frame("flood", idx + 1, 3000 + idx, 0x80EA, "C2S")
        self.assertEqual(pairer.pending_count("flood"), 4)
        self.assertEqual(pairer.evicted_count, 2)
        unpaired = pairer.close_session("flood")
        self.assertEqual(len(unpaired), 4)
        self.assertTrue(all(item["rtt_ms"] is None for item in unpaired))

    def test_jsonl_stream_and_cli_stats(self) -> None:
        pairer = SessionFifoPairer(self.catalog, self.table)
        lines = [
            json.dumps({"session_id": "j1", "seq": 1, "ts_ms": 10, "opcode": "0x021F", "direction": "C2S"}),
            json.dumps({"session_id": "j1", "seq": 2, "ts_ms": 20, "opcode": "0x021F", "direction": "S2C"}),
            json.dumps({"session_id": "j1", "seq": 3, "ts_ms": 30, "opcode": "0x06D8", "direction": "C2S"}),
        ]
        filtered = list(annotate_jsonl_lines(lines, pairer, name_filter="BestFriendRequestCancel"))
        self.assertEqual(len(filtered), 1)
        self.assertEqual(filtered[0].opcode, 0x06D8)
        self.assertEqual(main(["--stats"]), 0)

    def test_by_s2c_bounded_memory_on_timeout_and_capacity_eviction(self) -> None:
        timeout_pairer = SessionFifoPairer(self.catalog, self.table, timeout_ms=500, max_pending_per_session=16)
        for idx in range(100):
            timeout_pairer.process_frame("timeout-leak", idx + 1, idx * 1000, 0x712B, "C2S")
        timeout_state = timeout_pairer._sessions["timeout-leak"]
        self.assertEqual(timeout_pairer.expired_count, 99)
        self.assertEqual(timeout_pairer.pending_count("timeout-leak"), 1)
        self.assertLessEqual(len(timeout_state.by_s2c.get(0x57B6, ())), 1)
        self.assertEqual(len(timeout_state.chronological), 1)
        self.assertTrue(all(not req.consumed for q in timeout_state.by_s2c.values() for req in q))

        cap_pairer = SessionFifoPairer(self.catalog, self.table, timeout_ms=30_000, max_pending_per_session=4)
        rotated_c2s = (0x712B, 0x80EA, 0x1299, 0xF707)
        for idx in range(20):
            cap_pairer.process_frame("cap-leak", idx + 1, 10_000 + idx, rotated_c2s[idx % len(rotated_c2s)], "C2S")
        cap_state = cap_pairer._sessions["cap-leak"]
        self.assertEqual(cap_pairer.pending_count("cap-leak"), 4)
        self.assertEqual(cap_pairer.evicted_count, 16)
        self.assertTrue(all(0 < len(q) <= 4 for q in cap_state.by_s2c.values()))
        self.assertTrue(all(not req.consumed for q in cap_state.by_s2c.values() for req in q))

        for idx in range(4):
            cap_pairer.process_frame("cap-leak", 21 + idx, 10_050 + idx, 0x712B, "C2S")
        self.assertEqual(set(cap_state.by_s2c.keys()), {0x57B6})
        self.assertEqual(len(cap_state.by_s2c[0x57B6]), 4)
        cap_pairer.close_session("cap-leak")
        self.assertNotIn("cap-leak", cap_pairer._sessions)

    def test_multi_session_benchmark_accuracy_and_memory(self) -> None:
        rng = random.Random(20261230)
        pairer = SessionFifoPairer(self.catalog, self.table, timeout_ms=30_000)
        benchmark_pairs = _build_benchmark_pairs(self.catalog, self.table)
        events = _build_benchmark_events(rng, num_sessions=40, rounds_per_session=25, pairs=benchmark_pairs)
        tracemalloc.start()
        correct = 0
        total_expected = 0
        for ev in events:
            frame = pairer.process_frame(ev["sid"], ev["seq"], ev["ts"], ev["op"], ev["dir"])
            if ev["dir"] == "S2C":
                total_expected += 1
                if frame.paired_c2s_seq == ev["exp_seq"] and frame.rtt_ms == ev["exp_rtt"]:
                    correct += 1
        _, peak_bytes = tracemalloc.get_traced_memory()
        tracemalloc.stop()
        accuracy = correct / total_expected
        self.assertGreaterEqual(accuracy, 0.995)
        self.assertLess(peak_bytes, 128 * 1024 * 1024)


_BENCHMARK_C2S_OPCODES: tuple[int, ...] = (
    0x17F1, 0xF27F,
    0xC215, 0xE252,
    0x4040, 0x8796,
    0x712B, 0xF707,
    0x1299, 0x80EA,
    0x7D77,
)


def _collect_shared_s2c_groups(
    catalog: OpcodeCatalog,
    table: PairingTable,
) -> list[tuple[int, int, int]]:
    groups: list[tuple[int, int, int]] = []
    seen_s2c: set[int] = set()
    for entry in sorted(catalog.iter_direction("S2C"), key=lambda item: item.opcode):
        if entry.opcode in seen_s2c:
            continue
        seen_s2c.add(entry.opcode)
        rules = sorted(table.c2s_rules_for_s2c(entry.opcode), key=lambda rule: rule.c2s_opcode)
        if len(rules) >= 2:
            groups.append((entry.opcode, rules[0].c2s_opcode, rules[1].c2s_opcode))
    return groups


def _build_benchmark_pairs(
    catalog: OpcodeCatalog,
    table: PairingTable,
) -> tuple[tuple[int, int], ...]:
    pairs: list[tuple[int, int]] = []
    for c2s_op in _BENCHMARK_C2S_OPCODES:
        rule = table.rule_for_c2s(c2s_op)
        if rule is not None and rule.s2c_opcodes:
            pairs.append((c2s_op, rule.s2c_opcodes[0]))
    for s2c_op, first_c2s, second_c2s in _collect_shared_s2c_groups(catalog, table)[:3]:
        pairs.extend([(first_c2s, s2c_op), (second_c2s, s2c_op)])
    return tuple(dict.fromkeys(pairs))


def _append_session_events(
    events: list[dict[str, object]],
    rng: random.Random,
    s_idx: int,
    rounds: int,
    seq: int,
    pairs: tuple[tuple[int, int], ...],
) -> int:
    sid = f"bench-{s_idx}"
    now = 10_000 + s_idx * 50
    for r_idx in range(rounds):
        c2s_op, s2c_op = pairs[(s_idx + r_idx) % len(pairs)]
        rtt = rng.randint(5, 180)
        events.append({"sid": sid, "seq": seq, "ts": now, "op": c2s_op, "dir": "C2S"})
        events.append({
            "sid": sid, "seq": seq + 1, "ts": now + rtt, "op": s2c_op,
            "dir": "S2C", "exp_seq": seq, "exp_rtt": rtt,
        })
        seq += 2
        if r_idx % 5 == 0:
            events.append({
                "sid": sid, "seq": seq, "ts": now + rtt + 2, "op": 0x021F,
                "dir": "S2C", "exp_seq": None, "exp_rtt": None,
            })
            events.append({"sid": sid, "seq": seq + 1, "ts": now + rtt + 4, "op": 0xE349, "dir": "C2S"})
            seq += 2
        now += rtt + 25
    return seq


def _build_benchmark_events(
    rng: random.Random,
    num_sessions: int,
    rounds_per_session: int,
    pairs: tuple[tuple[int, int], ...],
) -> list[dict[str, object]]:
    """构造含共享 S2C、核心会话、Server Push 与单向帧的多会话仿真事件流。"""
    events: list[dict[str, object]] = []
    seq = 1
    for s_idx in range(num_sessions):
        seq = _append_session_events(events, rng, s_idx, rounds_per_session, seq, pairs)
    events.sort(key=lambda item: (item["ts"], item["seq"]))
    return events


if __name__ == "__main__":
    unittest.main()
