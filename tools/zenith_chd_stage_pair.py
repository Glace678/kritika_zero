# 【模块职责】固定 568 个原版关卡 XML，对照两个真实读取实现的索引查找和完整资源读取。
# 【上游入口与下游输出】从两个已核对的客户端检出和同一私有缓存启动独立进程，输出原始分轮计时。
# 【线程模型与不变量】只用有效摘要匹配的同一缓存；按固定种子交错采样，校验所有返回字节。
# 【安全修改指南】不要把子集暖缓存计时当完整资源路径的几十纳秒门槛或地图首屏收益。
"""Pair two unmodified production cache readers with the same private Stage XML cache."""

import argparse
from hashlib import file_digest, sha256
import json
import os
from pathlib import Path
import platform
import random
import statistics
import subprocess
import sys
from time import perf_counter_ns


EXPECTED_COUNT = 568
EXPECTED_BYTES = 42831979
LOOKUP_REPEATS = 32
READ_REPEATS = 5
ROUNDS = (58027, 34667, 89041, 27107)


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def sha(path):
    with path.open("rb") as source:
        return file_digest(source, "sha256").hexdigest()


def sources(root):
    entries = {}
    for path in sorted(root.rglob("*.xml")):
        require(path.resolve(strict=True) == path and path.is_file(), "expected regular contained source")
        key = "stage/" + path.relative_to(root).as_posix().lower()
        require(key not in entries, "conflicting canonical XML keys")
        entries[key] = path
    require(len(entries) == EXPECTED_COUNT, "wrong Stage XML count")
    require(sum(p.stat().st_size for p in entries.values()) == EXPECTED_BYTES, "wrong Stage XML bytes")
    return entries


def write_json(path, data):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(data, stream, ensure_ascii=True, sort_keys=True, indent=2)
        stream.write("\n")


def assets(paths):
    return {
        name: {"sha256": sha(paths[name]), "bytes": paths[name].stat().st_size}
        for name in paths
    }


def verify(cache, listing, missing):
    locations = set()
    for key, expected in listing.items():
        slot, row = cache.index.locate(key)
        data = cache.read(key)
        require(slot not in locations, "duplicate slot")
        require(row.decoded == len(data) == expected["bytes"], "wrong decoded length")
        require(sha256(data).hexdigest() == expected["sha256"], "decoded data differs from original")
        locations.add(slot)
    for method in (cache.index.locate, cache.read):
        for key in missing:
            try:
                method(key)
            except KeyError:
                continue
            raise RuntimeError("missing key was accepted")


def elapsed(method, keys):
    begin = perf_counter_ns()
    for key in keys:
        method(key)
    return perf_counter_ns() - begin


def times(cache, keys):
    return {
        "lookup_batch_ns": [elapsed(cache.index.locate, keys) for _ in range(LOOKUP_REPEATS)],
        "read_batch_ns": [elapsed(cache.read, keys) for _ in range(READ_REPEATS)],
    }


def module_proof(chd_hash, chd_pack, chd_perfect_hash):
    extension = getattr(chd_hash, "extension", None)
    native = None
    if extension is not None:
        native = sha(Path(extension.__file__))
    return {"backend": chd_hash.backend, "native_sha256": native,
            "pack_source_sha256": sha(Path(chd_pack.__file__)), "hash_source_sha256": sha(Path(chd_hash.__file__)),
            "index_source_sha256": sha(Path(chd_perfect_hash.__file__))}


def worker(args):
    from kritika_client_toolkit.fast_streaming import chd_hash, chd_pack, chd_perfect_hash

    backend = module_proof(chd_hash, chd_pack, chd_perfect_hash)
    listing = json.loads((args.out / "source-private.json").read_text(encoding="utf-8"))
    if args.prepare:
        paths = sources(args.stage)
        require(assets(paths) == listing, "source changed before packing")
        packed = chd_pack.stage_pack(paths, {}, args.out / "cache", args.mode)
        return {"pack": packed, "modules": backend}
    keys = sorted(listing)
    random.Random(args.seed).shuffle(keys)
    missing = [f"stage/__absent_{args.seed}_{n}.xml" for n in range(64)]
    start = perf_counter_ns()
    opening = chd_pack.ResourceCache(args.out / "cache")
    first_open = perf_counter_ns() - start
    with opening as cache:
        verify(cache, listing, missing)
        raw = times(cache, keys)
        verify(cache, listing, missing)
    raw["open_ns"] = [first_open]
    for _ in range(4):
        start = perf_counter_ns()
        with chd_pack.ResourceCache(args.out / "cache"):
            raw["open_ns"].append(perf_counter_ns() - start)
    return {"raw": raw, "pid": os.getpid(), "seed": args.seed, "modules": backend,
            "verified_xml": len(keys), "verified_misses_per_api": len(missing), "verification_sweeps": 2}


def start_worker(args, variant, seed, prepare=False):
    root = args.old if variant == "old" else args.selected
    extra = ""
    if args.native:
        extra = os.pathsep + str(args.native)
    env = dict(os.environ, PYTHONPATH=str(root) + extra)
    argv = [sys.executable, "-B", str(Path(__file__).resolve()), *sys.argv[1:], "--worker", "--seed", str(seed)]
    if prepare:
        argv.append("--prepare")
    response = subprocess.run(argv, env=env, capture_output=True, encoding="utf-8",
                              check=False, timeout=300, cwd=args.out)
    last = response.stderr.strip().rpartition("\n")[2]
    require(response.returncode == 0, "cache worker failed: " + last)
    result = json.loads(response.stdout)
    result.update(variant=variant)
    return result


def summarize(runs):
    summary = {}
    batches = (("lookup_batch_ns", EXPECTED_COUNT), ("read_batch_ns", EXPECTED_COUNT), ("open_ns", 1))
    for label, per_batch in batches:
        # First-open is separately visible in raw arrays; repeated open uses same hot filesystem cache.
        values = []
        for run in runs:
            batch = run["raw"][label]
            if label == "open_ns":
                batch = batch[1:]
            values.append(statistics.median(batch) / per_batch)
        summary[label] = {"process_medians_ns": values, "median_ns": statistics.median(values),
                          "min_ns": min(values), "max_ns": max(values)}
    return summary


def artifact_sha(folder):
    return {key: sha(folder / key) for key in ("fast_vfs_chd.idx", "warmup.blk")}


def order(round_index):
    if round_index % 2:
        return ("selected", "old")
    return ("old", "selected")


def paired(args):
    require(not args.out.exists(), "output must not exist")
    args.out.mkdir(mode=0o700)
    listing = assets(sources(args.stage))
    manifest = args.out / "source-private.json"
    write_json(manifest, listing)
    packed = start_worker(args, "old", 0, prepare=True)
    frozen = artifact_sha(args.out / "cache")
    runs = []
    for index, seed in enumerate(ROUNDS):
        for variant in order(index):
            runs.append(start_worker(args, variant, seed))
    require(frozen == artifact_sha(args.out / "cache"), "cache was changed")
    require(listing == assets(sources(args.stage)), "source was changed")
    require(len({r["pid"] for r in runs}) == len(runs), "duplicated process identity")
    hashes = {r["modules"]["native_sha256"] for r in runs}
    require(len(hashes) == 1, "different checksum extensions")
    require(len({str(r["modules"]["backend"]) for r in runs}) == 1, "different checksum backends")
    if args.native:
        require(None not in hashes, "explicit native package not loaded")
    for variant in ("old", "selected"):
        used = [r["modules"] for r in runs if r["variant"] == variant]
        require(all(m == used[0] for m in used), "variant source changed during repeated sampling")
    totals = {v: summarize([r for r in runs if r["variant"] == v]) for v in ("old", "selected")}
    write_json(args.out / "receipt.json", {
        "scope": "private Stage XML subset, warm filesystem cache, completed sweep / items",
        "platform": platform.system(), "python": platform.python_version(),
        "source_manifest_sha256": sha(manifest), "source_count": EXPECTED_COUNT, "source_bytes": EXPECTED_BYTES,
        "artifacts": frozen, "pack": packed, "runs": runs, "summary": totals,
    })
    print(json.dumps(totals, sort_keys=True))


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("old", "selected", "stage", "out"):
        parser.add_argument("--" + key, required=True, type=Path)
    parser.add_argument("--native", type=Path)
    parser.add_argument("--mode", choices=("stored", "lz4"), default="lz4")
    parser.add_argument("--worker", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--prepare", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--seed", type=int, default=0, help=argparse.SUPPRESS)
    args = parser.parse_args()
    require(all(p.is_absolute() for p in (args.old, args.selected, args.stage, args.out)), "use absolute paths")
    if args.native:
        require(args.native.is_absolute(), "use absolute native package path")
    return args


if __name__ == "__main__":
    settings = arguments()
    if settings.worker:
        print(json.dumps(worker(settings)))
    else:
        paired(settings)
