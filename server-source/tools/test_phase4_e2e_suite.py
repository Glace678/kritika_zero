"""Regression for running Phase 4 QA on a runtime without a compiler."""

import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import phase4_e2e_suite as suite


class CompilerDiscoveryTests(unittest.TestCase):
    def test_runtime_without_javac_has_actionable_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            bin_dir = home / "bin"
            bin_dir.mkdir()
            java = bin_dir / ("java.exe" if os.name == "nt" else "java")
            java.touch()
            # No subprocess should be launched: this case exercises actual PATH lookup.
            with patch.object(suite, "find_java", return_value=str(java)):
                with patch.dict(os.environ, {"JAVA_HOME": str(home), "PATH": str(bin_dir)}):
                    with self.assertRaisesRegex(RuntimeError, r"^JDK 21\+ javac is required$"):
                        suite.compile_regressions(home / "server.jar", home)


if __name__ == "__main__":
    unittest.main()
