# 【模块职责】独立检查热备计时桥：缺行、错误吞吐单位、预散列替代、异常能量和分配必须拒绝。
# 【上游入口与下游输出】只测采样格式和分位计算；实际运行数据必须由另外的冷编译流水线产生。
# 【线程模型与不变量】每个负例独立改变一个字段，不影响其他轮次，不调用真实音频设备或原始资源。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改 CSV 或整批尺寸时需同步核对编译器、生产宿主和冷轮次。
import unittest

from zenith_hot_profiles import lookup_records, parse_audio, table


def callback():
    samples = ",".join(str(n) for n in range(1, 101))
    return "".join(f"{mode},{voices},0,4.0,{samples}\n" for mode, voices in ((1, 0), (2, 1), (2, 8)))


def address_fixture():
    domain = dict(unique_keys=7891, table_slots=7891, image_size=7891, collisions=0)
    runs = []
    for pid in (10, 11, 12):
        runs.append(dict(pid=pid, slots=7891, batch=1024, blocks=1024,
                         canonical_utf8=dict(raw_ns=[pid * 4 * 1024] * 1024),
                         prehashed=dict(raw_ns=[pid * 1024] * 1024)))
    medians = dict(canonical_utf8=[40.0, 44.0, 48.0], prehashed=[10.0, 11.0, 12.0])
    return dict(domain=domain, native=dict(runs=runs, medians_ns=medians,
                                          paths_below_35ns=False, paths_below_40ns=False))


class TimingBridge(unittest.TestCase):
    def test_complete_work(self):
        lookup = lookup_records(address_fixture())
        self.assertEqual(lookup["batch_ns"]["50"], [40960, 45056, 49152])
        self.assertEqual(lookup["paths_per_batch"], 1024)
        self.assertEqual(lookup["median_ns_per_path"], [40., 44., 48.])
        modes = parse_audio(callback(), 71)
        self.assertEqual(modes["eight_impacts"]["voices"], 8)
        self.assertEqual(modes["mono"]["percentiles_ns"]["95"], 95)
        self.assertEqual(modes["one_impact"]["samples_ns"], list(range(1, 101)))

    def test_invalid_callback(self):
        text = callback()
        for change in ("1,0,1,4.0,", "1,0,0,nan,", "1,0,0,0.0,", "2,1,0,3.0,"):
            with self.assertRaises(ValueError):
                parse_audio(text.replace("1,0,0,4.0,", change), 9)
        with self.assertRaises(ValueError):
            parse_audio(text.splitlines()[0], 10)

    def test_no_skipped_blocks(self):
        data = address_fixture()
        data["native"]["runs"][0]["canonical_utf8"]["raw_ns"].pop()
        with self.assertRaises(ValueError):
            lookup_records(data)
        for corrupt in (callback().replace(",100\n", "\n"), callback().replace(",25,", ",0,")):
            with self.assertRaises(ValueError):
                parse_audio(corrupt, 10)

    def test_no_shortcut(self):
        data = address_fixture()
        medians = data["native"]["medians_ns"]
        medians["canonical_utf8"] = medians["prehashed"]
        with self.assertRaises(ValueError):
            lookup_records(data)
        data = address_fixture()
        data["native"]["paths_below_40ns"] = True
        with self.assertRaises(ValueError):
            lookup_records(data)

    def test_no_duplicate_process_or_quantile(self):
        data = address_fixture()
        data["native"]["runs"][0]["pid"] = 11
        with self.assertRaises(ValueError):
            lookup_records(data)
        rows = [parse_audio(callback(), p)["mono"] for p in (14, 15, 16)]
        rows[0]["percentiles_ns"]["99"] = 90
        with self.assertRaises(ValueError):
            table(rows)


if __name__ == "__main__":
    unittest.main()
