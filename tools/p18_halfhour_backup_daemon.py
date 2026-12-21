#!/usr/bin/env python3
"""【模块职责】将两个 Phase 18 特性分支、工作日志和已核验凭据组成私有恢复检查点。
【上游入口与下游输出】命令行进入 prepare / finish 或原生 Drive 传输；便携包可以从固定基线恢复。
【线程模型与不变量】备份互斥，未完成事务可续传；只允许两条指定特性分支，不更改其他分支。
【安全修改指南】只在三份原始字节回读正确后完成；保留 24 个快照，过期文件可恢复地移入回收站。
"""

import argparse
import contextlib
import datetime as dt
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess as sp
import tempfile
import time

import p18_backup_evidence
from p18_checkpoint_sources import TYPES

BASE = {
    "server": "0aabe0998a99464988816b4735070836d23e06c5",
    "client": "baf830a6d78d61e7dc578cee14247126fbe04c6c",
}
REPO = {"server": "kritika_zero", "client": "kritika123"}
STEM = "feat/p18-aether-immersion-"
GROUP = "kritika_zero_shards/p18_halfhour_backups"
STATE = "P18_STATE.json"
PENDING = ".p18_pending.json"
NAME = re.compile(r"p18_ckpt_\d{8}_\d{4}\.tar\.zst")


def now():
    return dt.datetime.now(dt.timezone.utc)


def run(*args, cwd=None):
    return sp.check_output(args, cwd=cwd).decode().strip()


def git(root, side, *args):
    return run("git", "-c", "gc.auto=0", *args, cwd=root / side)


def dump(path, data):
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, sort_keys=True, indent=2) + "\n")
    os.replace(tmp, path)


def load(path):
    return json.loads(path.read_text())


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def ensure(value, message):
    if not value:
        raise SystemExit(message)


@contextlib.contextmanager
def lock(root):
    with (root / ".p18_backup.lock").open("a+") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise SystemExit("A checkpoint is already running")
        yield


def origin(root, side):
    url = git(root, side, "remote", "get-url", "--push", "origin")
    valid = {
        f"https://github.com/Glace678/{REPO[side]}.git",
        f"https://github.com/Glace678/{REPO[side]}",
    }
    ensure(url in valid, "Unexpected origin; no write allowed")
    branch = STEM + side
    ensure(git(root, side, "branch", "--show-current") == branch, "Wrong branch; no write allowed")
    return branch


def heads(root, push=False):
    result = {}
    for side, base in BASE.items():
        branch = origin(root, side)
        ensure(
            not git(root, side, "status", "--porcelain"),
            f"{side} dirty: review and commit intended changes before snapshot",
        )
        git(root, side, "merge-base", "--is-ancestor", base, "HEAD")
        head = git(root, side, "rev-parse", "HEAD")
        if push:
            git(root, side, "push", "origin", f"HEAD:refs/heads/{branch}")
        remote = git(root, side, "ls-remote", "--heads", "origin", f"refs/heads/{branch}").split()
        ensure(remote == [head, f"refs/heads/{branch}"], f"{side} remote ref has not been verified")
        result[side] = head
    return result


def bundle(root, side, head, temp):
    if head == BASE[side]:
        return
    target = temp / (side + ".bundle")
    git(root, side, "bundle", "create", str(target), STEM + side, "^" + BASE[side])
    git(root, side, "bundle", "verify", str(target))


def recovery_inputs(root, side, head):
    base = BASE[side]
    names = git(root, side, "diff", "--no-renames", "--name-only", "-z", base, head).split("\0")
    tracked = set(git(root, side, "ls-tree", "-rz", "--name-only", base).split("\0"))
    paths = sorted({name for name in names if name in tracked and Path(name).suffix in TYPES})
    return {"tree": git(root, side, "rev-parse", head + "^{tree}").strip(), "base_engineering_paths": paths}


def initial_state():
    return {
        "project": "KRITIKA-P18-AETHER-FAITHFUL-3A-30-PILLARS",
        "wave": 0,
        "pillars": {str(i): "pending" for i in range(1, 31)},
        "last_verified_backup_utc": None,
        "next": "Complete Wave 0 before starting production pillars.",
    }


def archive_files(root, dest, name, state, parsed):
    with tempfile.TemporaryDirectory(dir=dest) as tmpdir:
        tmp = Path(tmpdir)
        dump(tmp / STATE, state)
        log = root / "WORKLOG.md"
        ensure(log.is_file(), "WORKLOG.md is required")
        (tmp / "WORKLOG.md").write_bytes(log.read_bytes())
        p18_backup_evidence.stage(root, tmp)
        for side in BASE:
            bundle(root, side, parsed[side], tmp)
        files = sorted(p.name for p in tmp.iterdir())
        sp.run(
            [
                "tar",
                "-I",
                "zstd -q -T2 -3",
                "-cf",
                str(dest / (name + ".partial")),
                "-C",
                str(tmp),
                "--",
                *files,
            ],
            check=True,
        )
        os.replace(dest / (name + ".partial"), dest / name)


def prepare(root, push):
    p = root / PENDING
    if p.exists():
        tx = load(p)
        ensure(
            digest(root / "checkpoints" / tx["archive"]) == tx["sha256"],
            "Pending archive is damaged",
        )
        ensure(
            digest(root / "checkpoints" / tx["manifest"]) == tx["manifest_sha256"],
            "Pending manifest is damaged",
        )
        return tx
    parsed = heads(root, push)
    instant = now()
    slot = instant.strftime("%Y%m%d_%H%M")
    name = f"p18_ckpt_{slot}.tar.zst"
    dest = root / "checkpoints"
    dest.mkdir(exist_ok=True)
    ensure(
        not (dest / name).exists(),
        "Checkpoint exists in this minute; use its receipt or wait one minute",
    )
    state = initial_state() if not (root / STATE).exists() else load(root / STATE)
    state.update(heads=parsed, bases=BASE, snapshot_utc=instant.isoformat(), archive=name)
    state["recovery_inputs"] = {side: recovery_inputs(root, side, head) for side, head in parsed.items()}
    archive_files(root, dest, name, state, parsed)
    manifest = dest / f"p18_manifest_{slot}.json"
    state["archive_sha256"] = digest(dest / name)
    state["archive_bytes"] = (dest / name).stat().st_size
    dump(manifest, state)
    tx = {
        "archive": name,
        "sha256": state["archive_sha256"],
        "bytes": state["archive_bytes"],
        "manifest": manifest.name,
        "manifest_sha256": digest(manifest),
        "heads": parsed,
    }
    dump(p, tx)
    return tx


def finish(root, archive_hash, manifest_hash):
    tx = load(root / PENDING)
    ensure(
        (archive_hash, manifest_hash) == (tx["sha256"], tx["manifest_sha256"]),
        "Remote byte digest mismatch",
    )
    state = load(root / "checkpoints" / tx["manifest"])
    state["last_verified_backup_utc"] = now().isoformat()
    dump(root / STATE, state)
    receipt = {**tx, "verified_utc": state["last_verified_backup_utc"]}
    with (root / "checkpoints" / "receipts.jsonl").open("a") as f:
        f.write(json.dumps(receipt, sort_keys=True) + "\n")
    (root / PENDING).unlink()
    return receipt


def remote_digest(path):
    with sp.Popen(["rclone", "cat", path], stdout=sp.PIPE) as p:
        val = hashlib.file_digest(p.stdout, "sha256").hexdigest()
        ensure(p.wait() == 0, "Drive byte readback failed")
        return val


def native_once(root, remote):
    ensure(
        re.fullmatch("[A-Za-z0-9_-]+", remote), "Specify a configured rclone remote by name only"
    )
    kinds = [row.split() for row in run("rclone", "listremotes", "--long").splitlines()]
    ensure([remote + ":", "drive"] in kinds, "A configured Google Drive backend is required")
    tx = prepare(root, True)
    folder = remote + ":" + GROUP
    archive = folder + "/" + tx["archive"]
    manifest = folder + "/" + STATE
    for local, cloud in [
        (tx["archive"], archive),
        (tx["manifest"], manifest),
        (tx["manifest"], remote + ":kritika_zero_shards/P18_CHECKPOINT_STATE.json"),
    ]:
        run("rclone", "copyto", str(root / "checkpoints" / local), cloud)
    ah = remote_digest(archive)
    mh = remote_digest(manifest)
    ensure(
        remote_digest(remote + ":kritika_zero_shards/P18_CHECKPOINT_STATE.json") == mh,
        "Root pointer differs from manifest",
    )
    receipt = finish(root, ah, mh)
    names = sorted(
        n for n in run("rclone", "lsf", "--files-only", folder).splitlines() if NAME.fullmatch(n)
    )
    for n in names[:-24]:
        run("rclone", "--drive-use-trash=true", "deletefile", folder + "/" + n)
    return receipt


def command(root, args):
    with lock(root):
        if args.action == "prepare":
            return prepare(root, False)
        if args.action == "finish":
            return finish(root, args.archive_digest, args.manifest_digest)
        if args.action in {"run", "watch"}:
            return native_once(root, args.remote)
        if (root / PENDING).exists():
            return {"pending": load(root / PENDING)}
        return load(root / STATE) if (root / STATE).exists() else initial_state()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("action", choices=["prepare", "finish", "status", "run", "watch"])
    p.add_argument("--workspace", type=Path, default=Path(__file__).resolve().parents[2])
    p.add_argument("--remote", default="gdrive")
    p.add_argument("--archive-digest", default="")
    p.add_argument("--manifest-digest", default="")
    a = p.parse_args()
    root = a.workspace.resolve()
    while True:
        started = time.monotonic()
        print(json.dumps(command(root, a), ensure_ascii=False), flush=True)
        if a.action != "watch":
            break
        time.sleep(max(0, 1200 - (time.monotonic() - started)))


if __name__ == "__main__":
    main()
