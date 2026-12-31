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


GIT_SAFE_FLAGS = (
    "-c", "core.fsmonitor=false",
    "-c", "core.hooksPath=/dev/null",
    "-c", "protocol.ext.allow=never",
)


ISOLATED_ENV_STRIP = frozenset({
    "PYTHONPATH",
    "PYTHONSTARTUP",
    "PYTHONHOME",
    "PYTHONINSPECT",
    "PYTHONUSERBASE",
})


def git(root, *args):
    return subprocess.check_output(
        ["git", *GIT_SAFE_FLAGS, "-C", str(root), *args], text=True
    ).strip()


def check_path_trust(path, label):
    if not hasattr(os, "getuid"):
        return
    meta = path.lstat()
    if meta.st_uid != os.getuid():
        raise ValueError(f"{label} must be owned by the current user")
    if meta.st_mode & 0o022:
        raise ValueError(f"{label} must not be group- or world-writable")


def _canonical_no_symlink(path, label):
    candidate = Path(os.path.abspath(path))
    if candidate.is_symlink():
        raise ValueError(f"{label} must not contain symlink components")
    resolved = candidate.resolve(strict=True)
    if candidate != resolved:
        raise ValueError(f"{label} must not contain symlink components")
    return resolved


def child_env(base_env=None):
    source = os.environ if base_env is None else base_env
    return {
        key: value
        for key, value in source.items()
        if key.upper() not in ISOLATED_ENV_STRIP
    }


def checked_entry(root, expected):
    root = Path(root)
    if not root.exists() or root.is_symlink() or not root.is_dir() or root.resolve(strict=True) != root:
        raise ValueError("paired client root must be a canonical directory without symlinks")
    check_path_trust(root, "client root")
    toplevel = Path(git(root, "rev-parse", "--show-toplevel")).resolve(strict=True)
    if toplevel != root:
        raise ValueError("paired client root is not a git repository top-level")
    try:
        git(root, "rev-parse", "--verify", "--quiet", "HEAD^{commit}")
    except subprocess.CalledProcessError as error:
        raise ValueError("paired client repository has no commits") from error
    if git(root, "branch", "--show-current") != expected:
        raise ValueError("paired client is not on " + expected)
    if git(root, "remote", "get-url", "origin").removesuffix(".git") not in CLIENT_ORIGINS:
        raise ValueError("the configured client origin is not the registered Kritika repository")
    tools_dir = root / "tools"
    if not tools_dir.exists() or tools_dir.is_symlink() or not tools_dir.is_dir() or tools_dir.resolve(strict=True) != tools_dir:
        raise ValueError("client tools directory must be a canonical directory without symlinks")
    check_path_trust(tools_dir, "client tools directory")
    entry = tools_dir / "kritika_ctl.py"
    if not entry.exists() or entry.is_symlink() or entry.resolve(strict=True) != entry or not entry.is_file():
        raise ValueError("canonical client controller is unavailable")
    check_path_trust(entry, "client controller")
    return entry


def paired_root(server):
    server = Path(server)
    override = os.environ.get("KRITIKA_CLIENT_ROOT") or os.environ.get("P18_CLIENT_ROOT")
    if override:
        return _canonical_no_symlink(override, "client root override")
    modern = server.parent / "kritika123"
    if modern.is_symlink() or modern.is_dir():
        return _canonical_no_symlink(modern, "paired client root")
    return _canonical_no_symlink(server.parent / "client", "paired client root")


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
    # Use -sE + stripped PYTHON* hijack vars so sibling imports under the verified root/tools
    # directory keep working while PYTHONPATH, PYTHONSTARTUP and user-site are blocked.
    return subprocess.run(
        [sys.executable, "-sE", str(entry), *sys.argv[1:]],
        env=child_env(),
        check=False,
    ).returncode

if __name__ == "__main__":
    raise SystemExit(main())
