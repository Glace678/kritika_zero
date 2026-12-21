"""【模块职责】从服务端检出目录调用唯一的 Phase 18 客户端运维命令实现，不复制八个子命令。
【上游入口与下游输出】同级 client/ 或 P18_CLIENT_ROOT 指向配对仓；原样转交 CLI 参数和退出值。
【线程模型与不变量】只接受指定仓库及 Phase 18 特性分支；不下载依赖、不猜测别的工作区。
【安全修改指南】绝不回落到历史安装器或执行任意发现的脚本；非配对检出应明确失败。
"""

import os
from pathlib import Path
import subprocess
import sys

BRANCH = "feat/p18-aether-immersion-client"
ORIGIN = "https://github.com/Glace678/kritika123"


def checked_entry(root):
    def git(*args):
        return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()

    if (
        git("branch", "--show-current") != BRANCH
        or git("remote", "get-url", "origin").removesuffix(".git") != ORIGIN
    ):
        raise ValueError("expected the paired Phase 18 client branch; set P18_CLIENT_ROOT")
    entry = root / "tools" / "kritika_ctl.py"
    if entry.is_symlink() or entry.resolve() != entry or not entry.is_file():
        raise ValueError("the canonical Phase 18 client controller is unavailable")
    return entry


def main():
    sibling = Path(__file__).resolve().parents[2] / "client"
    root = Path(os.environ.get("P18_CLIENT_ROOT", sibling)).resolve()
    try:
        entry = checked_entry(root)
    except (OSError, ValueError, subprocess.CalledProcessError) as problem:
        print(str(problem), file=sys.stderr)
        return 1
    os.execv(sys.executable, [sys.executable, str(entry), *sys.argv[1:]])


if __name__ == "__main__":
    raise SystemExit(main())
