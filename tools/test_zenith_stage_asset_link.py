# 【模块职责】独立组合带符号 SDBM 的小字节样本，验证限定的五字段模型前缀和扇区分组。
# 【上游入口与下游输出】调用真实读取与分组函数；测试结果只证明格式处理与拒绝分支。
# 【线程模型与不变量】不读取外部游戏资源，不将未知演员映射到相似名称。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行本文件后用 zenith_stage_asset_link.py 读取原库及独立原生图，不能跳过全表对账。

import struct
import unittest

from zenith_stage_asset_link import AssetTrace, compare_zone, logical_id, npc_prefix, token, verify_key


def sample(name, path):
    payload = bytearray()
    for text in (name, "display", "gender", "class", path):
        body = text.encode("utf-16le") + b"\0\0"
        payload.extend(struct.pack("<I", len(body) // 2))
        payload.extend(body)
    return payload


class AssetLinkTests(unittest.TestCase):
    def test_fields(self):
        payload = sample("A", "/Folder/Á.modelinfo")
        self.assertEqual(npc_prefix(65, payload), ("A", token("folder/á.modelinfo")))
        self.assertEqual(npc_prefix(65, sample("A", "/Folder//b.modelinfo")), ("A", None))
        with self.assertRaises(ValueError):
            npc_prefix(65, payload[:-1])
        with self.assertRaises(ValueError):
            npc_prefix(66, payload)
        with self.assertRaises(ValueError):
            verify_key(65 + (1 << 32), "A")

    def test_no_fallback(self):
        for path in ("/../x.mesh", "x.mesh", "C:/x.mesh", "/x.csv", "/A/./x.mesh"):
            with self.assertRaises(ValueError):
                logical_id(path, ".mesh")

    def test_both_groups_verified(self):
        trace = AssetTrace({"local": token("known.modelinfo")})
        trace.record("sector", "A", "/M.exportedmap", False, 0)
        trace.record("actor", "local")
        trace.record("pool", 0)
        trace.record("actor", "unknown")
        zone = trace.sectors["A"]
        self.assertEqual(zone["initial"], {token("known.modelinfo"): 1})
        self.assertEqual(zone["absent_waves"], {token("unknown"): 1})
        audit = dict(map_sha256=token("/M.exportedmap"), initial=1, rules=[dict(pool_sizes=[1])])
        compare_zone(zone, audit)
        with self.assertRaises(ValueError):
            compare_zone(zone, dict(audit, initial=2))
        with self.assertRaises(ValueError):
            compare_zone(zone, dict(audit, rules=[]))


if __name__ == "__main__":
    unittest.main()
