# 【模块职责】回归验证 tools/p18_zgc_runtime.sh 防参数注入边界与根目录 *.cmd 加固契约。
# 【上游入口与下游输出】由 unittest 执行；通过假 java 探针与静态文本断言输出测试结果。
# 【线程模型与不变量】单线程隔离临时目录执行，不启动真实服务端、不修改仓库文件。
# 【安全修改指南】新增启动器或允许参数时，先更新对应契约断言并补充反例验证。
"""Regression tests for tools/p18_zgc_runtime.sh and root *.cmd launchers."""

import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parent.parent
ZGC_SCRIPT = REPO_ROOT / "tools" / "p18_zgc_runtime.sh"
EXPECTED_ROOT_CMDS = (
    "import-sdb.cmd",
    "rotate-logs.cmd",
    "start-server-eco.cmd",
    "start-server-legacy.cmd",
    "start-server.cmd",
    "stop-server.cmd",
)
PS_LAUNCHER_CMDS = {
    "start-server.cmd": "Start",
    "stop-server.cmd": "Stop",
    "start-server-eco.cmd": "Start -Eco",
}

FAKE_JAVA_SCRIPT = """#!/bin/sh
out_file="$PROBE_OUT"
python3 - "$out_file" "$(umask)" "$@" <<'PY'
import json, os, sys
out_path = sys.argv[1]
mask = sys.argv[2]
argv = sys.argv[3:]
payload = {
    "argv": argv,
    "umask": mask,
    "JAVA_TOOL_OPTIONS": os.environ.get("JAVA_TOOL_OPTIONS"),
    "_JAVA_OPTIONS": os.environ.get("_JAVA_OPTIONS"),
    "JDK_JAVA_OPTIONS": os.environ.get("JDK_JAVA_OPTIONS"),
}
with open(out_path, "w", encoding="utf-8") as handle:
    json.dump(payload, handle)
PY
"""


def make_fake_jdk(root: Path, executable: bool = True) -> Path:
    jdk_home = root / "fake-jdk"
    java_bin = jdk_home / "bin" / "java"
    java_bin.parent.mkdir(parents=True, exist_ok=True)
    java_bin.write_text(FAKE_JAVA_SCRIPT, encoding="utf-8")
    mode = 0o755 if executable else 0o644
    java_bin.chmod(mode)
    return jdk_home


def run_zgc_script(
    jdk_home: Path,
    probe_out: Path,
    args: list[str],
    extra_env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    env = {
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "JDK21_HOME": str(jdk_home),
        "P18_CLASSPATH": "server-source/build/server.jar:app/lib/*",
        "PROBE_OUT": str(probe_out),
    }
    if extra_env:
        env.update(extra_env)
    return subprocess.run(
        ["/bin/sh", str(ZGC_SCRIPT), *args],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


class P18ZgcRuntimeTests(unittest.TestCase):
    def test_rejects_jvm_flag_injection_without_launching_java(self):
        cases = [
            ["-Xmx16g", "org.jfzr.Bootstrap"],
            ["-Djfzr.p9.adminWrite=true", "org.jfzr.Bootstrap"],
            ["-agentlib:jdwp=transport=dt_socket", "org.jfzr.Bootstrap"],
            ["org.jfzr.Bootstrap;id"],
            ["org.jfzr.Bootstrap extra"],
            ["org.jfzr.Bootstrap\n-Xmx16g"],
            [".org.jfzr.Bootstrap"],
            ["org.jfzr.Bootstrap."],
            ["org..jfzr.Bootstrap"],
            ["9org.jfzr.Bootstrap"],
            [""],
            [],
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jdk_home = make_fake_jdk(root)
            for idx, args in enumerate(cases):
                probe_out = root / f"probe_{idx}.json"
                res = run_zgc_script(jdk_home, probe_out, args)
                self.assertEqual(res.returncode, 2, f"args={args!r} stderr={res.stderr!r}")
                self.assertFalse(probe_out.exists(), f"java should not launch for {args!r}")

    def test_rejects_missing_or_non_executable_jdk(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            non_exec_jdk = make_fake_jdk(root / "nonexec", executable=False)
            missing_jdk = root / "missing-jdk"
            for label, jdk_home in (("nonexec", non_exec_jdk), ("missing", missing_jdk)):
                probe_out = root / f"probe_{label}.json"
                res = run_zgc_script(jdk_home, probe_out, ["org.jfzr.Bootstrap"])
                self.assertEqual(res.returncode, 2, f"label={label} stderr={res.stderr!r}")
                self.assertFalse(probe_out.exists())

    def test_accepts_valid_main_class_and_sanitizes_environment(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jdk_home = make_fake_jdk(root)
            probe_out = root / "probe_ok.json"
            res = run_zgc_script(
                jdk_home,
                probe_out,
                ["org.jfzr.Bootstrap", "--schema-only"],
                extra_env={
                    "_JAVA_OPTIONS": "-Xmx16g",
                    "JDK_JAVA_OPTIONS": "-Djfzr.p9.adminWrite=true",
                    "JAVA_TOOL_OPTIONS": "-Xmx8g",
                },
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertTrue(probe_out.exists(), "fake java probe was not executed")
            payload = json.loads(probe_out.read_text(encoding="utf-8"))
            argv = payload["argv"]
            cp_idx = argv.index("-cp")
            self.assertEqual(argv[cp_idx + 1], "server-source/build/server.jar:app/lib/*")
            self.assertEqual(argv[cp_idx + 2], "org.jfzr.Bootstrap")
            self.assertEqual(argv[cp_idx + 3 :], ["--schema-only"])
            self.assertEqual(payload["JAVA_TOOL_OPTIONS"], "-Xmx2g")
            self.assertIsNone(payload["_JAVA_OPTIONS"])
            self.assertIsNone(payload["JDK_JAVA_OPTIONS"])
            self.assertEqual(payload["umask"], "0077")

    def test_rejects_malicious_or_malformed_classpath_without_launching_java(self):
        cases = [
            "@/tmp/fake.args",
            "-Dfoo=bar",
            "-Xmx16g",
            "build/server.jar:@/tmp/fake.args",
            "build/server.jar:-Xmx16g",
            "build/server.jar\n-Xmx16g",
            "build/server.jar\r-Xmx16g",
            "build/server.jar -Xmx16g",
            "build/server.jar\tlibs/a.jar",
            "build/server.jar\x01libs/a.jar",
            ":build/server.jar",
            "build/server.jar:",
            "build/server.jar::libs/a.jar",
            ":",
            "",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jdk_home = make_fake_jdk(root)
            for idx, classpath in enumerate(cases):
                probe_out = root / f"probe_cp_bad_{idx}.json"
                res = run_zgc_script(
                    jdk_home,
                    probe_out,
                    ["org.jfzr.Bootstrap"],
                    extra_env={"P18_CLASSPATH": classpath},
                )
                self.assertNotEqual(res.returncode, 0, f"classpath={classpath!r}")
                if classpath:
                    self.assertEqual(res.returncode, 2, f"classpath={classpath!r} stderr={res.stderr!r}")
                self.assertTrue(res.stderr.strip(), f"expected stderr for classpath={classpath!r}")
                self.assertFalse(probe_out.exists(), f"java should not launch for {classpath!r}")

    def test_accepts_valid_multi_segment_and_relative_at_classpath(self):
        cases = [
            "build/server.jar:libs/a.jar",
            "server-source/build/server.jar:app/lib/*",
            "./@foo/a.jar:libs/my-lib-1.0.jar",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jdk_home = make_fake_jdk(root)
            for idx, classpath in enumerate(cases):
                probe_out = root / f"probe_cp_ok_{idx}.json"
                res = run_zgc_script(
                    jdk_home,
                    probe_out,
                    ["org.jfzr.Bootstrap"],
                    extra_env={"P18_CLASSPATH": classpath},
                )
                self.assertEqual(res.returncode, 0, f"classpath={classpath!r} stderr={res.stderr!r}")
                self.assertTrue(probe_out.exists(), f"fake java probe was not executed for {classpath!r}")
                payload = json.loads(probe_out.read_text(encoding="utf-8"))
                argv = payload["argv"]
                cp_idx = argv.index("-cp")
                self.assertEqual(argv[cp_idx + 1], classpath)

    def test_script_is_executable_and_valid_posix_sh(self):
        mode = ZGC_SCRIPT.stat().st_mode
        self.assertTrue(mode & stat.S_IXUSR)
        res = subprocess.run(["/bin/sh", "-n", str(ZGC_SCRIPT)], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)


class RootCmdContractTests(unittest.TestCase):
    def test_all_six_root_cmd_scripts_meet_hardening_baseline(self):
        found = tuple(sorted(p.name for p in REPO_ROOT.glob("*.cmd")))
        self.assertEqual(found, EXPECTED_ROOT_CMDS)
        for name in found:
            raw = (REPO_ROOT / name).read_bytes()
            self.assertNotIn(b"\n", raw.replace(b"\r\n", b""), f"{name} must use CRLF")
            text = raw.decode("ascii")
            self.assertIn("setlocal", text.lower(), f"{name} missing setlocal")
            self.assertIn('cd /d "%~dp0" || exit /b 1', text, f"{name} missing checked cd")
            self.assertNotIn("%*", text, f"{name} must not pass through uncontrolled %*")

    def test_powershell_cmd_launchers_are_standardized(self):
        for name, expected_action in PS_LAUNCHER_CMDS.items():
            text = (REPO_ROOT / name).read_text(encoding="ascii")
            expected_cmd = (
                "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass "
                f'-File "%~dp0server-source\\manage-server.ps1" {expected_action}'
            )
            self.assertIn(expected_cmd, text, f"{name} missing standardized PowerShell call")
            self.assertNotIn("server-source/manage-server.ps1", text)

    def test_legacy_cmd_hardening_contracts(self):
        text = (REPO_ROOT / "start-server-legacy.cmd").read_text(encoding="ascii")
        self.assertIn('if not exist "server-source\\run" mkdir "server-source\\run"', text)
        for allowed_flag in ("--schema-only", "--localize", "--relink"):
            self.assertIn(f'"{allowed_flag}"', text)
        self.assertIn("KRITIKA_NONINTERACTIVE", text)
        self.assertIn("SESSIONNAME", text)
        self.assertNotIn("org.jfzr.Bootstrap %*", text)


if __name__ == "__main__":
    unittest.main()
