"""【模块职责】在全新的裸 Git 目录用固定基线元数据和私有 bundle 真正复建两个特性分支。
【上下游】已独立核验的压缩包和滚动清单、两个本地基线库；输出只读证据，不推送、不检出文件。
【不变量】无网络、无远端凭据或原版物件下载；先证明新头不在基线，后验新树与自有增量 blob。
【修改指南】它不是对所有基线二进制的冷备；原版素材需由权利人合法另存，不能凭元数据冒称恢复。
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
from time import monotonic
import zstandard
from p18_halfhour_backup_daemon import BASE, STEM
from p18_checkpoint_sources import BASELINE_28, TYPES, TREES_28

SHA = re.compile(r"^[0-9a-f]{40}$")
MUST = {"server.bundle", "client.bundle", "P18_STATE.json"}
OTHER = {"WORKLOG.md", "P18_EVIDENCE.tar", "P18_BACKUP_HISTORY.jsonl"}


def sum256(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("expected a regular local input")
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def git(repo, *argv, data=None, required=True):
    env = dict(
        os.environ,
        GIT_NO_LAZY_FETCH="1",
        GIT_TERMINAL_PROMPT="0",
        GIT_ALLOW_PROTOCOL="file",
        GIT_CONFIG_NOSYSTEM="1",
        GIT_CONFIG_GLOBAL=os.devnull,
    )
    cmd = ["git", "-c", "pack.threads=2", "-c", "index.threads=2", "-C", str(repo), *map(str, argv)]
    task = subprocess.run(cmd, input=data, capture_output=True, env=env, timeout=25)
    if required and task.returncode:
        raise ValueError("local git verification failed: " + task.stderr.decode(errors="replace")[-260:])
    return task


def archive_inputs(archive, out):
    seen = set()
    total = 0
    state = None
    with (
        archive.open("rb") as f,
        zstandard.ZstdDecompressor().stream_reader(f) as z,
        tarfile.open(fileobj=z, mode="r|") as t,
    ):
        for item in t:
            total += item.size
            if (
                not item.isreg()
                or item.name in seen
                or item.name not in MUST | OTHER
                or total > 192 * 1024**2
            ):
                raise ValueError("unexpected checkpoint member, repetition or size")
            seen.add(item.name)
            if item.name not in MUST:
                continue
            data = t.extractfile(item).read()
            if len(data) != item.size:
                raise ValueError("truncated checkpoint part")
            if item.name == "P18_STATE.json":
                state = json.loads(data)
            else:
                (out / item.name).write_bytes(data)
    if not MUST <= seen or state is None:
        raise ValueError("both feature bundles and state required")
    return state


def seed(source, target, base):
    listed = git(source, "rev-list", "--objects", "--filter=blob:none", base).stdout
    ids = [line.split(b" ", 1)[0] for line in listed.splitlines()]
    if not ids or any(not SHA.fullmatch(i.decode("ascii")) for i in ids):
        raise ValueError("invalid local Git metadata")
    packed = git(source, "pack-objects", "--stdout", data=b"\n".join(ids) + b"\n").stdout
    git(target, "init", "-q", "--bare")
    git(target, "index-pack", "--stdin", data=packed)
    git(target, "update-ref", "refs/p18/base", base)
    return len(ids), len(packed)


def seed_sources(source, target, base, plan):
    # The recovery input is only a baseline. Never query a future feature head.
    names = {os.fsencode(p) for p in plan}
    allowed = []
    for row in git(source, "ls-tree", "-rz", base).stdout.split(b"\0"):
        if not row:
            continue
        meta, name = row.split(b"\t", 1)
        if name not in names or Path(os.fsdecode(name)).suffix not in TYPES:
            continue
        mode, kind, ident = meta.split()
        if mode in {b"100644", b"100755"} and kind == b"blob":
            allowed.append(ident)
    if not allowed:
        return 0, 0
    payload = git(source, "pack-objects", "--stdout", data=b"\n".join(allowed) + b"\n").stdout
    git(target, "index-pack", "--stdin", data=payload)
    return len(allowed), len(payload)


def blobs(repo, commit):
    data = git(repo, "ls-tree", "-r", "-z", commit).stdout.split(b"\0")
    ids = set()
    for record in data:
        if not record:
            continue
        fields = record.split(b"\t", 1)[0].split()
        if len(fields) == 3 and fields[1] == b"blob":
            ids.add(fields[2])
    return ids


def verify_side(source, tmp, side, head, plan, expected_tree):
    base = BASE[side]
    branch = "refs/heads/" + STEM + side
    target = tmp / (side + "-verify.git")
    target.mkdir()
    n, packed = seed(source, target, base)
    sources, source_bytes = seed_sources(source, target, base, plan)
    if git(target, "cat-file", "-e", head + "^{commit}", required=False).returncode == 0:
        raise ValueError("feature head already present in the base-only test")
    bundle = tmp / (side + ".bundle")
    listing = git(target, "bundle", "list-heads", bundle).stdout.decode().strip().split()
    if listing != [head, branch]:
        raise ValueError("bundle ref differs from external feature manifest")
    git(target, "bundle", "verify", bundle)
    git(target, "bundle", "unbundle", bundle)
    git(target, "update-ref", branch, head)
    tree = git(target, "rev-parse", branch + "^{tree}").stdout.strip()
    if expected_tree and tree.decode() != expected_tree:
        raise ValueError("recovered Git tree differs")
    origin = git(target, "rev-list", "--objects", "--missing=print", base).stdout.splitlines()
    known = {line[1:] for line in origin if line.startswith(b"?")}
    changed = blobs(target, head) - (known | blobs(target, base))
    checks = git(
        target,
        "cat-file",
        "--batch-check=%(objecttype) %(objectsize)",
        data=b"\n".join(sorted(changed)) + b"\n",
    ).stdout
    details = [line.split() for line in checks.splitlines()]
    if len(details) != len(changed) or any(len(x) != 2 or x[0] != b"blob" for x in details):
        raise ValueError("one or more feature-only blobs are absent")
    return {
        "head": head,
        "tree": tree.decode(),
        "tree_matches_external": bool(expected_tree),
        "feature_head_required_in_source": False,
        "base": base,
        "base_metadata_objects": n,
        "base_metadata_pack_bytes": packed,
        "base_changed_source_inputs": sources,
        "base_source_pack_bytes": source_bytes,
        "feature_only_blobs_present": len(changed),
        "feature_only_bytes": sum(int(x[1]) for x in details),
        "head_absent_before_unbundle": True,
        "original_game_asset_bytes_fetched": 0,
    }


def verify(args):
    started = monotonic()
    if sum256(args.archive) != args.archive_sha256 or sum256(args.manifest) != args.manifest_sha256:
        raise ValueError("independent archive or manifest SHA-256 differs")
    ext = json.loads(args.manifest.read_bytes())
    if (
        ext["archive"] != args.archive.name
        or ext["archive_bytes"] != args.archive.stat().st_size
        or ext["archive_sha256"] != args.archive_sha256
    ):
        raise ValueError("raw archive does not match the independently trusted manifest")
    if (
        ext["bases"] != BASE
        or set(ext["heads"]) != set(BASE)
        or not all(SHA.fullmatch(s) for s in ext["heads"].values())
    ):
        raise ValueError("manifest base/feature identities differ")
    with tempfile.TemporaryDirectory(dir=args.output.parent) as folder:
        work = Path(folder)
        state = archive_inputs(args.archive, work)
        if state["heads"] != ext["heads"] or state["bases"] != BASE:
            raise ValueError("private and external state disagree")
        repos = {}
        for side in ("server", "client"):
            head = ext["heads"][side]
            plan = ext.get("recovery_inputs", {}).get(side, {})
            files = plan.get("base_engineering_paths", BASELINE_28[side])
            expected = plan.get("tree", TREES_28.get(head))
            repos[side] = verify_side(getattr(args, side), work, side, head, files, expected)
    result = {
        "archive": args.archive.name,
        "archive_sha256": args.archive_sha256,
        "manifest_sha256": args.manifest_sha256,
        "rehydrated_repositories": repos,
        "network": False,
        "checkout": False,
        "base_original_assets_verified": False,
        "wall_seconds": round(monotonic() - started, 3),
    }
    with args.output.open("x", encoding="utf8") as out:
        out.write(json.dumps(result, indent=2) + "\n")
    return result


def main():
    ap = argparse.ArgumentParser()
    for n in ("server", "client", "archive", "manifest", "output"):
        ap.add_argument("--" + n, type=Path, required=True)
    for n in ("archive-sha256", "manifest-sha256"):
        ap.add_argument("--" + n, required=True)
    print(json.dumps(verify(ap.parse_args())))


if __name__ == "__main__":
    main()
