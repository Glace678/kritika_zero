# 【模块职责】检验计时样本、像素身份、时域负对照与量纲边界，绝不生成可签发的正式实测回执。
# 【上游入口与下游输出】纯字段单测；真图形阶段另由软件渲染器在三次独立进程完成。
# 【线程模型与不变量】每例单独构造台架，不依赖图形设备、前一轮输出或外部资源。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改样本数或分辨率时，先修改生产者和独立读回对照。
import unittest

from zenith_ktssr_profile import PIXELS, REPEATS, inspect, quality, temporal


def plates():
    def case(weak, cut, ghost):
        return dict(disabledDepthGuard=weak, cameraCut=cut, revealedPixels=6, revealedGhostAbsoluteMax=ghost,
                    historyMax=0 if cut else .9, referenceMaxError=1e-7, gpuWallSamplesNs=list(range(1, 31)))
    values = [case(False, False, 0.), case(True, False, .02), case(False, True, 0.)]
    return dict(renderer="software-probe", cases=values)


def frame(shape, letters):
    score = dict(independentPixels=PIXELS, actual=dict(psnrDb=36., ssimLuma=.97),
                 bicubic=dict(psnrDb=33., ssimLuma=.95), antiRingingMaxViolation=0.)
    software = dict(driver="software-probe", tensorWallNs=[200] * REPEATS, spatialWallNs=[300] * REPEATS)
    return dict(input=shape, output=[3840, 2160], quality=score, software=software,
                inputSha256=letters[0] * 64, outputSha256=letters[1] * 64)


def run():
    frames = [frame([1280, 720], "01"), frame([1920, 1080], "23")]
    return dict(actual=frames, pid=123, timeProbe=plates())


def empty():
    return {k: [] for k in ("tensor_720p", "tensor_1080p", "spatial_720p", "spatial_1080p", "temporal")}


class TimingBridge(unittest.TestCase):
    def test_independent_resolution(self):
        records = empty()
        hashes, scores = inspect(run(), records)
        self.assertEqual(len(set(hashes)), 4)
        self.assertTrue(all(scores["1080p"].values()))
        self.assertEqual(records["temporal"][0]["units_per_sample"], 64 * 48)
        self.assertEqual(records["tensor_720p"][0]["units_per_sample"], 1280 * 720)
        self.assertEqual(records["spatial_1080p"][0]["units_per_sample"], PIXELS)

    def test_missing_control(self):
        for index, key, value in ((0, "revealedPixels", 0), (0, "revealedGhostAbsoluteMax", .1),
                                  (1, "revealedGhostAbsoluteMax", .005), (2, "historyMax", .1),
                                  (2, "gpuWallSamplesNs", [1] * 29), (1, "referenceMaxError", 6e-6)):
            target = plates()
            target["cases"][index][key] = value
            with self.assertRaises(ValueError):
                temporal(target)

    def test_unrelated_source_or_timing(self):
        for key, value in (("input", [3840, 2160]), ("output", [640, 480]),
                           ("inputSha256", "1" * 64), ("outputSha256", "X" * 64)):
            data = run()
            data["actual"][1][key] = value
            with self.assertRaises(ValueError):
                inspect(data, empty())
        data = run()
        data["actual"][0]["software"]["spatialWallNs"].pop()
        with self.assertRaises(ValueError):
            inspect(data, empty())

    def test_preserve_regressions(self):
        target = frame([1280, 720], "45")
        target["quality"]["actual"]["ssimLuma"] = .94
        self.assertFalse(quality(target)["ssimLuma"])
        target["quality"]["actual"]["psnrDb"] = float("nan")
        with self.assertRaises(ValueError):
            quality(target)


if __name__ == "__main__":
    unittest.main()
