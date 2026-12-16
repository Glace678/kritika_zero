# 【模块职责】在隔离解释器内复现仅安装 Java 运行时、没有 javac 的编译器发现路径。
# 【上游入口与下游输出】功能与传输回归通过 diagnostic 调用，只返回真实发现和编译预检结果。
# 【线程模型与不变量】每次使用独立临时目录；仅子进程切换 PATH，不启动 Java 或游戏服务。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留生产查找函数和运行时目录校验，不能改成固定结论。
"""Reproduce a runtime-only installation in a disposable interpreter without changing the host PATH.

Only discovery and compiler preflight are called. Neither a Java child nor a game service is launched.
The shipped runtime on Windows must not make these two tests pass by accident.
"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys


def diagnostic(root, entry):
    home = root / "runtime only"
    bin_dir = home / "bin"
    bin_dir.mkdir(parents=True)
    tools = root / "isolated" / "server-source" / "tools"
    tools.mkdir(parents=True)
    # Keep exactly the production lookup and its __file__-relative bundled-runtime check.
    shutil.copyfile(Path(__file__).with_name("gameplay_e2e.py"), tools / "gameplay_e2e.py")
    name = "java"
    if os.name == "nt":
        name += ".exe"
    runtime = shutil.which(name)
    if not runtime:
        raise RuntimeError("The test requires an installed Java runtime")
    shutil.copy2(runtime, bin_dir / name)
    env = os.environ.copy()
    env.update(JAVA_HOME=str(home), PATH=str(bin_dir))
    exe = [sys.executable, "-I", "-B", str(Path(__file__).resolve()), str(tools), entry]
    result = subprocess.run(exe, env=env, cwd=root, timeout=20, text=True, capture_output=True)
    if result.returncode:
        raise AssertionError(result.stderr or result.stdout)
    return json.loads(result.stdout)


def preflight(entry):
    if entry == "feature":
        from p4_feature_completion_e2e import compile_helper

        compile_helper(None)
    elif entry == "transport":
        from phase4_e2e_suite import compile_regressions

        compile_regressions(Path("absent.jar"), Path.cwd())
    else:
        raise AssertionError("Unknown compiler entry")


def run(tools, entry):
    sys.path[:0] = [str(tools), str(Path(__file__).resolve().parent)]
    import gameplay_e2e

    if Path(gameplay_e2e.__file__).resolve() != (tools / "gameplay_e2e.py").resolve():
        raise AssertionError("Unexpected lookup module")
    java = Path(gameplay_e2e.find_java())
    if java.parent != Path(os.environ["JAVA_HOME"]) / "bin" or shutil.which("javac") is not None:
        raise AssertionError("Compiler isolation failed")
    try:
        preflight(entry)
    except (RuntimeError, ValueError) as error:
        print(json.dumps([type(error).__name__, str(error)]))
        return
    raise AssertionError("Compiler preflight succeeded without a JDK")


if __name__ == "__main__":
    run(Path(sys.argv[1]), sys.argv[2])
