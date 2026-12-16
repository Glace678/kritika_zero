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
