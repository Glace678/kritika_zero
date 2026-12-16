# 【模块职责】检查 Phase 4 传输回归在 Java 可用而未安装编译器时的提示。
# 【上游入口与下游输出】调用隔离的运行时发现流程，核对 compile_regressions 的实际错误。
# 【线程模型与不变量】临时目录和解释器仅供本例使用，不依赖系统 javac 或启动服务。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留真实查找、诊断文字和 Java 路径约束，不能仅断言失败。
"""Regression for running Phase 4 QA on a runtime without a compiler."""

from pathlib import Path
import tempfile
import unittest

from jdk_discovery_probe import diagnostic


class CompilerDiscoveryTests(unittest.TestCase):
    def test_runtime_without_javac_has_actionable_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(
                diagnostic(Path(tmp), "transport"),
                ["RuntimeError", "JDK 21+ javac is required"],
            )


if __name__ == "__main__":
    unittest.main()
