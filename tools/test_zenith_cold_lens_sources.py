"""【模块职责】防止薄透镜冷验收把不明生产模块误认成已经验证的三版。
【上游入口与下游输出】测试用已审的版号和陌生摘要，返回是否采用精确白名单。
【线程模型与不变量】不执行浏览器或文件；真实 D24 原始像素的比较由光学验收执行。
【安全修改指南（供人类与轻量 AI 阅读）】新增版本前需对原门限逐像素对照；不允许宽松规则。
"""
import unittest

from zenith_cold_lens import LENS_MODULE, LENS_MODULE_V2, LENS_MODULE_V3, SOURCES, reviewed_inputs


class OpticsSourceControls(unittest.TestCase):
    def test_all_previous_sources_remain_valid(self):
        for version in (SOURCES[LENS_MODULE], LENS_MODULE_V2, LENS_MODULE_V3):
            with self.subTest(version=version):
                self.assertEqual(reviewed_inputs(version), dict(SOURCES) | {LENS_MODULE: version})

    def test_wrong_source_does_not_widen_scope(self):
        for version in ("0" * 64, LENS_MODULE_V3[:-1] + "0"):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "lens source changed"):
                reviewed_inputs(version)


if __name__ == "__main__":
    unittest.main()
