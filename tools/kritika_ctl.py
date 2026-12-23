"""【模块职责】从服务端检出目录调用已配对的客户端运维命令实现，不复制八个子命令。
【上游入口与下游输出】同级 kritika123/（或旧 client/）及显式配对路径指向客户端仓；原样转交 CLI 参数和退出值。
【线程模型与不变量】只接受已登记的同阶段双仓特性分支和同一 GitHub 项目；不下载依赖、不猜测别的工作区。
【安全修改指南】绝不回落到历史安装器或执行任意发现的脚本；非配对检出应明确失败。
"""

import os
from pathlib import Path
import subprocess
import sys

PAIR = {
    "feat/p18-aether-immersion-server": "feat/p18-aether-immersion-client",
    "feat/p21-wincloud-server": "feat/p21-wincloud-client",
    "feat/p22-wincloud-server": "feat/p22-wincloud-client",
}
CLIENT_ORIGINS = {
    "https://github.com/Glace678/kritika123",
    "git@github.com:Glace678/kritika123",
    "ssh://git@github.com/Glace678/kritika123",
}


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args], text=True).strip()


def checked_entry(root, expected):
    if git(root, "branch", "--show-current") != expected:
        raise ValueError("paired client is not on " + expected)
    if git(root, "remote", "get-url", "origin").removesuffix(".git") not in CLIENT_ORIGINS:
        raise ValueError("the configured client origin is not the registered Kritika repository")
    entry = root / "tools" / "kritika_ctl.py"
    if entry.is_symlink() or entry.resolve() != entry or not entry.is_file():
        raise ValueError("canonical client controller is unavailable")
    return entry


def paired_root(server):
    override = os.environ.get("KRITIKA_CLIENT_ROOT") or os.environ.get("P18_CLIENT_ROOT")
    if override:
        return Path(override).resolve(strict=True)
    modern = server.parent / "kritika123"
    if modern.is_dir():
        return modern.resolve(strict=True)
    return (server.parent / "client").resolve(strict=True)


def main():
    server = Path(__file__).resolve().parents[1]
    try:
        server_branch = git(server, "branch", "--show-current")
        if server_branch not in PAIR:
            raise ValueError("not a registered paired server feature branch")
        entry = checked_entry(paired_root(server), PAIR[server_branch])
    except (OSError, ValueError, subprocess.CalledProcessError) as problem:
        print(str(problem), file=sys.stderr)
        return 1
    # On Windows execv starts another process and exits before its output/status arrives.
    return subprocess.run([sys.executable, str(entry), *sys.argv[1:]], check=False).returncode

if __name__ == "__main__":
    raise SystemExit(main())
