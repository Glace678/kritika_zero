"""【模块职责】核对 P14 本地持久断点与两条已读回的特性分支；不执行回执内的命令。
【上游入口与下游输出】工作目录包含 server、client 及 P14_STATE.json；仅在核实后原子安装新快照。
【线程模型与不变量】调用方串行发布，状态只记录已核实引用；未提交修改保留并单独显示。
【安全修改指南（供人类与轻量 AI 阅读）】不得借检查修改工作树或 fetch/reset；远端变化应先排查。
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

BRANCHES = {side: "feat/p14-zenith-omega-" + side for side in ("server", "client")}
HEX40 = re.compile("[0-9a-f]{40}")


def require(condition, detail):
    if not condition:
        raise ValueError(detail)


def git(root, *values):
    result = subprocess.check_output(("git", "-C", str(root), *values), encoding="utf-8", timeout=15)
    return result.rstrip("\n")


def branch_state(work, record, side, branch):
    repo = work / side
    require(repo.resolve(strict=True) == repo and (repo / ".git").is_dir(), "unexpected checkout: " + side)
    require(record["branch"] == branch, "wrong feature branch: " + side)
    expected, tree = record["commit"], record["tree"]
    require(HEX40.fullmatch(expected) and HEX40.fullmatch(tree), "unknown commit format")
    require(expected == record["readback"], "missing remote readback: " + side)
    observed = git(repo, "rev-parse", "HEAD")
    remote = git(repo, "rev-parse", "refs/remotes/origin/" + branch)
    current = git(repo, "branch", "--show-current")
    actual_tree = git(repo, "rev-parse", "HEAD^{tree}")
    stable = (expected, expected, branch, tree) == (observed, remote, current, actual_tree)
    dirty = git(repo, "status", "--porcelain=v1", "--untracked-files=normal")
    return {"head": observed, "tracking": remote, "checkpoint": expected, "tree": actual_tree,
            "matches": stable, "uncommitted_entries": len(dirty.splitlines())}


def verify(work, record):
    point = record["hot_backup"]
    require(re.fullmatch(r"hot[0-9]+", point["id"]), "invalid checkpoint")
    require(set(point["branches"]) == BRANCHES.keys(), "need both Git branches")
    observations = {}
    for side, branch in BRANCHES.items():
        observations[side] = branch_state(work, point["branches"][side], side, branch)
    stable = all(row["matches"] for row in observations.values())
    return {"hot": point["id"], "branches": observations, "matches": stable,
            "formal": record["formal"], "next_exact_step": record.get("next_exact_step")}


def load(path):
    require(path.resolve(strict=True) == path and path.is_file(), "checkpoint unavailable")
    require(0 < path.stat().st_size <= 8 << 20, "checkpoint outside size cap")
    return json.loads(path.read_bytes())


def atomic_write(target, value):
    directory = target.parent
    require(not target.is_symlink(), "linked checkpoint path")
    fd, name = tempfile.mkstemp(prefix=".p14-state-", dir=directory)
    staging = Path(name)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as output:
            json.dump(value, output, ensure_ascii=False, allow_nan=False, indent=2)
            output.write("\n")
            output.flush()
            os.fsync(output.fileno())
        os.replace(staging, target)
        parent_fd = os.open(directory, os.O_RDONLY)
        try:
            os.fsync(parent_fd)
        finally:
            os.close(parent_fd)
    finally:
        staging.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).absolute().parent)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--status", action="store_true")
    modes.add_argument("--install", type=Path)
    args = parser.parse_args()
    root = args.root.absolute()
    require(root.resolve(strict=True) == root and root.is_dir(), "not a direct workspace")
    target = root / "P14_STATE.json"
    path = target
    if args.install is not None:
        path = args.install.absolute()
    record = load(path)
    result = verify(root, record)
    if args.install is not None:
        require(result["matches"], "at least one local branch differs")
        require(not any(v["uncommitted_entries"] for v in result["branches"].values()), "unpublished edits")
        atomic_write(target, record)
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    return int(not result["matches"])


if __name__ == "__main__":
    sys.exit(main())
