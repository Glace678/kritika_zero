"""【模块职责】从服务端检出目录调用已配对的客户端运维命令实现，不复制八个子命令。
【上游入口与下游输出】同级 kritika123/（或旧 client/）及显式配对路径指向客户端仓；原样转交 CLI 参数和退出值。
【线程模型与不变量】只接受已登记的同阶段双仓特性分支和同一 GitHub 项目；不下载依赖、不猜测别的工作区。
【安全修改指南】绝不回落到历史安装器或执行任意发现的脚本；非配对检出应明确失败。
"""

import os
import re
from pathlib import Path
import subprocess
import sys

PAIR = {
    "feat/p18-aether-immersion-server": "feat/p18-aether-immersion-client",
    "feat/p21-wincloud-server": "feat/p21-wincloud-client",
    "feat/p22-wincloud-server": "feat/p22-wincloud-client",
    "feat/p23-astra-ultimate-perf": "feat/p23-astra-ultimate-client",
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
        raise ValueError("paired client is not on " + expected if expected
                         else "paired client must be detached")
    if git(root, "remote", "get-url", "origin").removesuffix(".git") not in CLIENT_ORIGINS:
        raise ValueError("the configured client origin is not the registered Kritika repository")
    entry = root / "tools" / "kritika_ctl.py"
    if not entry.exists() or entry.is_symlink() or entry.resolve(strict=True) != entry or not entry.is_file():
        raise ValueError("canonical client controller is unavailable")
    check_path_trust(entry, "client controller")
    return entry


def paired_root(server):
    override = os.environ.get("KRITIKA_CLIENT_ROOT") or os.environ.get("P18_CLIENT_ROOT")
    if override:
        candidate = Path(os.path.abspath(override))
        resolved = candidate.resolve(strict=True)
        if candidate != resolved:
            raise ValueError("client root override must not contain symlink components")
        return resolved
    modern = server.parent / "kritika123"
    if modern.is_dir():
        return modern.resolve(strict=True)
    return (server.parent / "client").resolve(strict=True)


def explicit_detached_heads(words):
    flag = "--phase22-detached-heads"
    if not words or words[0] not in ("lint-all", "verify-all") or words.count(flag) != 1:
        raise ValueError("detached Phase 22 requires lint-all or verify-all and explicit paired SHAs")
    offset = words.index(flag)
    frozen = words[offset + 1:offset + 3]
    if len(frozen) != 2 or any(not re.fullmatch("[0-9a-f]{40}", sha) for sha in frozen):
        raise ValueError("invalid explicit Phase 22 commit pair")
    return frozen


def paired_entry(server, words):
    branch = git(server, "branch", "--show-current")
    if branch in PAIR:
        return checked_entry(paired_root(server), PAIR[branch])
    if branch:
        raise ValueError("not a registered paired server feature branch")
    server_sha, client_sha = explicit_detached_heads(words)
    client = paired_root(server)
    server_origins = {origin.replace("kritika123", "kritika_zero") for origin in CLIENT_ORIGINS}
    if git(server, "remote", "get-url", "origin").removesuffix(".git") not in server_origins:
        raise ValueError("the configured server origin is not the registered Kritika repository")
    entry = checked_entry(client, "")
    if git(server, "rev-parse", "HEAD") != server_sha or git(client, "rev-parse", "HEAD") != client_sha:
        raise ValueError("explicit detached pair does not match the actual HEADs")
    # The paired client controller remains authoritative for Phase 21 ancestry,
    # published Phase 22 feature refs and clean native verification.
    return entry


def main():
    server = Path(__file__).resolve().parents[1]
    words = sys.argv[1:]
    try:
        entry = paired_entry(server, words)
    except (OSError, ValueError, subprocess.CalledProcessError) as problem:
        print(str(problem), file=sys.stderr)
        return 1
    # On Windows execv starts another process and exits before its output/status arrives.
    return subprocess.run([sys.executable, str(entry), *words], check=False).returncode

if __name__ == "__main__":
    raise SystemExit(main())
