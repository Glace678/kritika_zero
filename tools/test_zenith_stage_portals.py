# 【模块职责】验证预取门图的端点、坐标与歧义处理，不用游戏地图代替单测。
# 【上游入口与下游输出】模拟结构事件与原始浮点位；断言实际提取方向及排除计数。
# 【线程模型与不变量】本测试只在内存中运行，不写库，不将建议当实际通行许可。
# 【安全修改指南（供人类与轻量 AI 阅读）】变更传送门格式同时重跑全量原始图交叉比对。

import struct
import unittest

from zenith_stage_portals import DoorTrace, directions, validate_endpoints


def end(name, gate="W", world="A"):
    return dict(stage=world, sector=name, gate=gate)


class PortalCheck(unittest.TestCase):
    def setUp(self):
        self.positions = {("a", "W"): (1.25, -3.5), ("b", "W"): (2.75, 0.0), ("c", "X"): (0.0, 1.0)}

    def test_two_way(self):
        result, ignored = directions("A", [end("a"), end("b")], self.positions)
        self.assertEqual(ignored, {})
        self.assertEqual(result, [["a", "W", "b", "W", 1.25, -3.5], ["b", "W", "a", "W", 2.75, 0.0]])

    def test_ambiguous_origin(self):
        items = [end("a"), end("b"), end("a"), end("c", "X")]
        routes, excluded = directions("A", items, self.positions)
        self.assertEqual([row[0] for row in routes], ["b", "c"])
        self.assertEqual(excluded, {"multiple_targets": 2})

    def test_unresolved(self):
        items = [end("a"), end("b", world="B"), end("c", "X"), end("c", "X"), end("b"), end("d")]
        routes, excluded = directions("A", items, self.positions)
        self.assertEqual(routes, [])
        self.assertEqual(excluded, {"other_stage": 2, "same_gate": 2, "missing_gate": 2})
        with self.assertRaises(ValueError):
            directions("A", items[:-1], self.positions)

    def test_resolve_across_stages(self):
        items = [end("a"), end("b", world="B")]
        saved = [dict(items[0], resolved=False), dict(items[1], resolved=True)]
        validate_endpoints(items, saved, {("B", "b", "W")})
        with self.assertRaises(ValueError):
            validate_endpoints(items, saved, {("A", "b", "W")})
        with self.assertRaises(ValueError):
            validate_endpoints(items[::-1], saved, {("B", "b", "W")})
        saved[1]["resolved"] = 1
        with self.assertRaises(ValueError):
            validate_endpoints(items, saved, {("B", "b", "W")})

    def test_raw_bits(self):
        trace = DoorTrace()
        trace.record("sector", "a", "/Scenes/a.exportedmap", False, 2)
        bits = struct.unpack("<ii", struct.pack("<ff", 1.25, -3.5))
        trace.record("gate", "W", *bits, 1, 2, 3)
        self.assertEqual(trace.geometry["a", "W"], self.positions["a", "W"])
        with self.assertRaises(ValueError):
            trace.record("gate", "W", *bits, 1, 2, 3)
        with self.assertRaises(ValueError):
            trace.record("gate", "V", 0x7fc00000, 0, 0, 0, 0)


if __name__ == "__main__":
    unittest.main()
