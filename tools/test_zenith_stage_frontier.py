# 【模块职责】将事件驱动触发拓扑与原语义的逐层穷举独立对照。
# 【上游入口与下游输出】构造重复来源、同层竞争、缺失前置和有环扇区，独立核定每一层及每一条边。
# 【线程模型与不变量】固定种子，无存档、数据库或在线依赖。全部剩余节点必须保留并标阻塞。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留原顺序、完整边表、失败对照以及深链；行业务触发仍须真机关卡验证。

import copy
import random
import unittest

from zenith_stages_graph import Trace


def reference(trace):
    remaining = trace.area["rules"][:]
    complete = set()
    known = dict.fromkeys(trace.producers[None])
    while remaining:
        layer = []
        for row in remaining:
            group, index = map(int, row["node"].split(":"))
            if index and f"{group}:{index - 1}" not in complete:
                continue
            if row["predecessor"] != "-" and row["predecessor"] not in known:
                continue
            if row["threshold"] and not set(row["targets"]).intersection(known):
                continue
            layer.append(row["node"])
            trace.link(row, known)
        if not layer:
            break
        trace.area["layers"].append(layer)
        complete.update(layer)
        remaining = [row for row in remaining if row["node"] not in complete]
        for key in layer:
            for actor in trace.producers[key]:
                known.setdefault(actor, key)
    trace.area["blocked"] = [r["node"] for r in remaining]
    for row in remaining:
        trace.link(row, known)


def fixture(seed, shape):
    rng = random.Random(seed)
    graph = Trace()
    graph.begin(("sample", "local", 0, 0))
    graph.area["groups"] = shape
    actors = ["a", "b", "c", "x", "y", "z"]
    graph.producers[None].update(rng.sample(actors, 2))
    for group, size in enumerate(shape):
        for index in range(size):
            key = f"{group}:{index}"
            graph.producers[key] = set(rng.choices(actors, k=rng.randrange(4)))
            row = dict(node=key, predecessor=rng.choice(actors + ["-"] * 6 + ["external"]),
                       targets=rng.choices(actors, k=rng.randrange(4)), threshold=rng.randrange(2),
                       pool_sizes=[], pool_count=0)
            graph.area["rules"].append(row)
    return graph


class FrontierTest(unittest.TestCase):
    def test_independent_order(self):
        for seed in range(1000):
            graph = fixture(seed, [0, 1, 3, 2, 2, 1, 1])
            original = copy.deepcopy(graph)
            reference(original)
            graph.finish()
            self.assertEqual(original.area, graph.area, seed)

    def test_bad_count_and_wrong_position(self):
        graph = fixture(0, [2])
        graph.area["groups"] = [3]
        with self.assertRaises(ValueError):
            graph.finish()
        graph.area["groups"] = [1, 1]
        with self.assertRaises(ValueError):
            graph.finish()

    def test_long_single_chain(self):
        graph = fixture(5, [10000])
        for row in graph.area["rules"]:
            row.update(predecessor="-", threshold=0, targets=[])
        graph.finish()
        self.assertEqual(graph.area["blocked"], [])
        self.assertEqual(graph.area["layers"], [[f"0:{i}"] for i in range(10000)])
        self.assertEqual(len(graph.area["edges"]), 9999)


if __name__ == "__main__":
    unittest.main()
