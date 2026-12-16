# 【模块职责】验证过门回执的方向分母、四个对照组、预算和摘要。
# 【上游入口与下游输出】合成小门表与独立构造的输入和回执；测试文件在独立临时目录生成。
# 【线程模型与不变量】单线程，不访问原始游戏、网络或真实玩家数据，不以合成时间申报性能。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留同数换门、同数换包、零提前量与跨轮补数的拒绝反例。

from copy import deepcopy
from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main

from zenith_portal_replay_evidence import partition, same_demands, summarize, truth, verify


def encoded(obj):
    return (json.dumps(obj, sort_keys=True) + "\n").encode()


def fingerprint(data):
    return sha256(data).hexdigest()


def sample(session):
    positive = session <= 2
    trigger = session != 4
    ready = int(positive)
    source = b"sample" * ready
    return dict(ready=ready, requests=int(trigger), held_bytes=int(trigger) * 6, ready_bytes=len(source),
                trigger_count=int(trigger), not_in_cache=0, unresolved=0, proof_ns=1, retire_ns=1, consume_ns=1,
                total_handoff_ns=4, required=1, prior_first_choice=trigger, entry_ready=positive,
                terrain_ready=positive, declared_keys_ready=positive, session=session,
                stage="demo", origin="A", gate="exit", destination="B", entrance="entry",
                payload_sha256=fingerprint(source))


def body():
    records = []
    for i, row in enumerate([(8.0, 0.8, 150), (36.0, 0.24, 150), (1.0, 0.12, 0), (36.0, 0.25, 0)]):
        if i > 0:
            records.append(dict(kind="new_session"))
        x, hp, lead = row
        records.append(dict(kind="open", stage="demo", sector="A"))
        records.append(dict(kind="observe", ms=0, x=x, z=2.0, hp_fraction=hp))
        records.append(dict(kind="cross", ms=lead, gate="exit", destination="B", entrance="entry"))
    return b"".join(map(encoded, records))


class PairedControls(TestCase):
    def setUp(self):
        self.mapped = {"demo": [["A", "exit", "B", "entry", 1.0, 2.0]]}
        tag = "a" * 64
        self.table = dict(scope="native-door-pair-suggestion-v1", handoff_sha256=tag,
                          stages={"demo": {"routes": self.mapped["demo"]}})
        self.digest = fingerprint(encoded(self.table))
        summary = dict(prior_first_choice=3, terrain_ready=2, entry_ready=2, declared_keys_ready=2, ready=2,
                       required=4, ready_bytes=12, not_in_cache=0, unresolved=0, triggered=3, crossings=4)
        self.audit = dict(scope="static directed demand, not player timings", table_sha256=self.digest,
                          handoff_sha256=tag, formal_acceptance=False, binding_sha256={"demo": "b" * 64},
                          stages={"demo": dict(unresolved=0, planned_stage=1, directed=1, terrain=1,
                                                declared_keys=1, all_known_and_bound=1)},
                          totals=dict(planned=1, directed=1, terrain=1, unresolved=0,
                                      declared_keys=1, all_known_and_bound=1, planned_stage=1),
                          verified_cache=dict(read=1, unresolved_in_cache=0, ordered_sha256="c" * 64))
        self.portal = dict(table_sha256=self.digest, catalog_sha256="c" * 64, binding_sha256={"demo": "b" * 64},
                           scope="timed input replay, terrain and declared initial actors only",
                           events_sha256=fingerprint(body()), sessions=4, budget=6, counts=summary,
                           topology=dict(directed=1, requested_routes=1),
                           crossings=[sample(i) for i in range(1, 5)])
        self.report = dict(exercise={"demo": {}}, handoff_sha256=tag, portal_replay=self.portal)

    def visit(self):
        return partition(self.audit, self.mapped, ["demo"], self.report, body())

    def test_independent_observation(self):
        self.assertEqual(len(self.visit()), 4)
        self.assertEqual(summarize(self.visit(), 1)["positive"]["entry_ready"], 2)

    def test_reordered_or_changed_inputs(self):
        for field in ("gate", "destination", "entrance", "session"):
            row = self.portal["crossings"][0]
            value = row[field]
            row[field] = "wrong"
            with self.assertRaises(ValueError):
                self.visit()
            row[field] = value
        changed = body().replace(b"150", b"151")
        self.portal["events_sha256"] = fingerprint(changed)
        with self.assertRaises(ValueError):
            partition(self.audit, self.mapped, ["demo"], self.report, changed)

    def test_same_count_different_receipt(self):
        for key in ("catalog_sha256", "binding_sha256", "table_sha256", "events_sha256"):
            copy = deepcopy(self.report)
            copy["portal_replay"][key] = "e" * 64
            with self.assertRaises(ValueError):
                partition(self.audit, self.mapped, ["demo"], copy, body())

    def test_missing_directions(self):
        self.portal["crossings"].pop()
        with self.assertRaises(ValueError):
            self.visit()

    def test_zero_lead_not_ready(self):
        for i in (3, 4):
            trial = dict(sample(1), session=i)
            with self.assertRaises(ValueError):
                truth(trial, 6)

    def test_cannot_exceed_static_inventory(self):
        for key in ("terrain", "declared_keys", "all_known_and_bound"):
            self.audit["stages"]["demo"][key] = 0
            with self.assertRaises(ValueError):
                self.visit()
            self.audit["stages"]["demo"][key] = 1

    def test_size_eligibility_and_time(self):
        for patch in [dict(held_bytes=7), dict(ready=True), dict(terrain_ready=False), dict(unresolved=1),
                      dict(ready_bytes=0), dict(total_handoff_ns=2), dict(payload_sha256=fingerprint(b""))]:
            with self.assertRaises(ValueError):
                truth(dict(sample(1), **patch), 6)

    def test_strict_target(self):
        rows = []
        for session in range(1, 5):
            rows.extend(sample(session) for _ in range(10))
        rows[0]["entry_ready"] = False
        self.assertFalse(summarize(rows, 10)["positive"]["above_95_percent"])

    def test_changed_requirements_and_bytes(self):
        first = sample(1)
        for patch in [dict(destination="C"), dict(required=2), dict(payload_sha256="0" * 64)]:
            with self.assertRaises(ValueError):
                same_demands([first, dict(first, **patch)], {}, {})

    def test_rounds_do_not_reuse_report(self):
        with TemporaryDirectory() as work:
            root = Path(work)
            table = root / "table"
            audit = root / "audit"
            plan = root / "plan"
            table.write_bytes(encoded(self.table))
            audit.write_bytes(encoded(self.audit))
            (root / "inputs").write_bytes(body())
            rounds = []
            for number in range(3):
                name = f"visit-{number}"
                self.portal["crossings"][0]["total_handoff_ns"] = 4 + number
                (root / name).write_bytes(encoded(self.report))
                rounds.append([dict(stages=["demo"], report=name, events="inputs")])
            plan.write_bytes(encoded(dict(rounds=rounds)))
            observed = verify(table, self.digest, audit, plan)
            self.assertFalse(observed["formal_acceptance"])
            self.assertEqual(observed["positive_ready_counts"], [2, 2, 2])
            for altered in [rounds[:2], [rounds[0]] * 3, [rounds[0] * 2] * 3, [[], *rounds]]:
                plan.write_bytes(encoded(dict(rounds=altered)))
                with self.assertRaises(ValueError):
                    verify(table, self.digest, audit, plan)


if __name__ == "__main__":
    main()
