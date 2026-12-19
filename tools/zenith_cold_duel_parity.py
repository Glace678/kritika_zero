"""【模块职责】独立冷读四路生产双人时间轴，逐帧对账 EO-15。
【上游入口与下游输出】读取已封的同轮冷构建、固定输入和十二份完整帧，可挂接冷矩阵。
【线程模型与不变量】单线程只读，不执行回执内容，逐帧核对计数、席位和浮点域。
【安全修改指南（供人类与轻量 AI 阅读）】训练算子不是线上协议或真机。新见证须重审来源和三个编译约束。
"""
import argparse
from hashlib import sha256
import json
from math import isfinite
from pathlib import Path
from struct import Struct

from zenith_cold_inputs import digest, require
from zenith_stock_rollback import relative


ROOT = "physics/duel-parity/"
MODES = ("scalar", "sse2", "avx2", "java")
FLAGS = ("-ffp-contract=off", "-fno-fast-math", "-fno-associative-math")
HEADER = Struct("<4sQ9I")
ACTOR = Struct("<Q6d18I")
INPUT = Struct("<II")
METRICS = ("contacts", "friction", "casts", "scores", "evades", "stops", "escapes", "caps", "walls")
SIZE = 304
CLASS_FOLDER = "classes/org/jfzr/pvp/arena/"
PINNED = {
    "receipt.json": "4699f2f4cef52c8d06199495e690ad1df7797a061595465a3df160ef34f77490",
    "room-build.stdout": "15838cea9bf4ded6e5387cce2226ff641cdb2a545ec3aa20d8cb91aafbadc35d",
    "room-build.command.json": "c53f6f20138ea9f280a4a76af6338caaba0e359c43ce2c455fb24c75ea5aee2b",
    "server-build.command.json": "17da7dcd7510a719eb8d1ed89e9706e17bc6a9ff32c0fe65bdc98a09900005ea",
    "test-build.command.json": "83e69c3e3e1a76b21be62562740631a1831a23acc0ccda8d74b6bdf338879a19",
    "server-version.stderr": "8a710a5f14701a0b8dd97ae64ae9e2e7951078fe036190b0b59d37a51fb9ef7c",
    "trace-input.bin": "9ba6eb165f40d1ab531cefd4003017ef264bb7e7770ef07fecbce004ad79c6d7",
    "full-input.sha256": "8dc3dd21a3a71d3d289858db03ad1d458b36e2ba0a42f8e2a08183a9d5baf4d7",
    "room": "7d12e223fb37bb3904aba64f1ad5f78d7a339192ec8bc98f47daed2ddd24a1ff",
    "libkritika_physics_next.so": "4532d5a503f1679534b2fc902dd5b5c9ec8dd1cb3a62e541112e2ffe9b43b43f",
    "avx2-1.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "avx2-2.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "avx2-3.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "java-1.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "java-2.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "java-3.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "scalar-1.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "scalar-2.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "scalar-3.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "sse2-1.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "sse2-2.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "sse2-3.frames": "fbbe9fb3ccf29bbaaae64aa79d7fbce19dcf6a34b556c22e373d93466c515d8b",
    "avx2-1.ns": "4c42290e168e23fa83551b64318964b38d8fd3710430610fa7af62657b19dff8",
    "avx2-2.ns": "d19ed31aec7ed929c5bd488b29f79cb3a4e5182b94eed361ee2384fa89eccda5",
    "avx2-3.ns": "718d84f6822f08061c99742486220f5c54c03003b2f7d118abaae4c5ed0d50ae",
    "java-1.ns": "828720ba6b477f9a15aaed0930a5a755d0739ec48c20c233d98997d72e596b76",
    "java-2.ns": "894d5b286661727c0ba082a0d3275bf8330820f370d2c5beb870879115af0b35",
    "java-3.ns": "71fcfebffa33a14cf068feee395931f2c19a13040b50675ba394b1c45432030a",
    "scalar-1.ns": "6b235e493a352bc20044be16079fb5fe559d3510e15ba3abbd6f65e965ca3908",
    "scalar-2.ns": "1362ae77b2de4488774ead50e02158735651af9321affca64ca0bd18a17f92f5",
    "scalar-3.ns": "427b185b3dde0b78622fc38dd6c993eb201a430d319a107c7c1da83c65fb857b",
    "sse2-1.ns": "19e4276287fe18c7250cd5b04d0e2c0d8c576b32f0b6f741f5f456cbcb10c087",
    "sse2-2.ns": "cb0289d4a207467e704022ff7e019e5df8226583afd2062e1a6540c9d58f4db2",
    "sse2-3.ns": "f883a7854d43e3dee7c9edfdcf17f27769936be071034b3d9355f4d31628c077",
    "scalar-1.json": "b7d021860aff3684e5de2b80d33f91571f38fa88046b5c447020a87a88d476b3",
    "scalar-2.json": "ff572f1bcbf2aefd45906821df109003534ae261f70e1f1ed329839d381d0798",
    "scalar-3.json": "3f0560df570edcf36da3d41487ce7b44f1d5048c4d059681cd26b95da57d1532",
    "sse2-1.json": "caad31852e4355611b61941fe1cd9f6ed15e0f86e1ddd088b652e58b8ed2d6b7",
    "sse2-2.json": "bf1aeab44301c3792339e92bdc4bcf5f92bc579f227e2b1b29461c5a077939ce",
    "sse2-3.json": "60e06430a0feffab796c10d3801b9efb4e21c547c6d9521e840b760f86b9d321",
    "avx2-1.json": "8a681b1d8902792fdadb45adab3c5c22a67d8350f7a09fbcda0730eddcebd06a",
    "avx2-2.json": "4a80ab9e475ed6126348a0b07c6412cde002650a052e09ae810a88aa7e479fe4",
    "avx2-3.json": "2e3979d293a274fd6acf16d53ef5fdd0c315cb68fef9cda72590ab2bbefe2db9",
    "java-1.json": "f61c4425995a4a027b95d9c4c82e1f59230f6dc3fb1d2c101a2fbbf2d10d87ba",
    "java-2.json": "957f5b3d178ccc182bc1d792984fa02bd94dbf245b54dda718cd6c0cfcc33789",
    "java-3.json": "c5d49738e03bdedf1968098d3691184602b949979dc3feabdc3f574f9573f2cb",
    CLASS_FOLDER + "DuelFrame$Actor.class": "2b7813b0ed1907d225f8ccd1a1628a6dd5d2f0333cbabedd62ff0c2e23621c03",
    CLASS_FOLDER + "DuelFrame.class": "5b5e6d440309d7df5520964d0d8ca5981a2ddbbc704f5ec6a6c4898fab095382",
    CLASS_FOLDER + "DuelMotion.class": "b8bf60f987f75106338afc5e9f01597b5c0f7ffad8d782d725462e45aa59c00a",
    CLASS_FOLDER + "DuelReplay.class": "85d48711e3cfc7f62a7f14cb12d533ab74934b3bd520c3a5ed3b79b28fb4baa9",
    CLASS_FOLDER + "DuelTimeline.class": "1bcf1e78f6c6df9766984d70fbe34127c969ce8e2e52f9ad2803d817859409aa",
}
EVIDENCE = tuple(ROOT + name for name in PINNED)


def verify_sources(roots, receipt):
    for name, expected in receipt["source"].items():
        parts = Path(name).parts
        matches = [index for index, part in enumerate(parts) if part in ("client", "server")]
        require(len(matches) == 1, "wrong frozen source name")
        index = matches[0]
        item = Path(*parts[index + 1:]).as_posix()
        relative(item)
        require(digest(roots[parts[index]] / item) == expected, "duel source changed: " + item)


def check_build(files, receipt):
    line = files["room-build.stdout"].read_text()
    native = json.loads(files["test-build.command.json"].read_bytes())
    java = json.loads(files["server-build.command.json"].read_bytes())
    require(all(flag in native["command"] and flag in line.split() for flag in FLAGS), "unsafe float flags")
    require(native["exit"] == java["exit"] == 0, "failed duel build")
    command = java["command"]
    require(command[command.index("--release") + 1] == "21", "wrong Java target")
    require('openjdk version "21.' in files["server-version.stderr"].read_text(), "wrong JVM")
    require(digest(files["libkritika_physics_next.so"]) == receipt["library_sha"], "different duel binary")


def scan_inputs(raw):
    require(len(raw) == 8016, "wrong duel trace length")
    owners = Struct("<QQ").unpack_from(raw)
    require(owners[0] > 0 and owners[1] > 0 and owners[0] != owners[1], "wrong duel seats")
    words = list(INPUT.iter_unpack(raw[16:]))
    skills = 0
    for pair in words:
        for word in pair:
            require((word & 3) != 3 and (word & 12) != 12, "invalid input axes")
            require(((word >> 8) & 2047) <= 2000 and word >> 19 <= 100, "invalid input sample")
            skills += int(bool(word & 16))
    require(skills > 0, "no skill inputs")
    return owners


def scan_frames(raw, owners):
    require(len(raw) == 1000 * SIZE, "incomplete duel state sequence")
    prior = (0,) * len(METRICS)
    hashes = []
    for tick in range(1, 1001):
        at = (tick - 1) * SIZE
        marker, observed, *counts = HEADER.unpack_from(raw, at)
        require(marker == b"DUL1" and tick == observed, "wrong duel frame index")
        require(all(a >= b for a, b in zip(counts, prior)), "duel counters regressed")
        prior = counts
        for seat, uid in enumerate(owners):
            fields = ACTOR.unpack_from(raw, at + HEADER.size + ACTOR.size * seat)
            require(fields[0] == uid and all(map(isfinite, fields[1:7])), "invalid actor state")
        hashes.append(sha256(raw[at:at + SIZE]).hexdigest())
    require(len(set(hashes)) == 1000, "duplicate duel frame")
    require(all(prior[index] > 0 for index in (0, 1, 2, 5)), "missing physical event coverage")
    return hashes, dict(zip(METRICS, prior))


def frame_parity(base, observed):
    if observed != base:
        different = next(index for index, (a, b) in enumerate(zip(base, observed)) if a != b)
        raise ValueError(f"duel frame mismatch at {different // SIZE + 1}")


def process(files, mode, index, pids):
    tag = f"{mode}-{index}"
    item = json.loads(files[tag + ".json"].read_bytes())
    argv = item["argv"]
    pid, *timings = map(int, files[tag + ".ns"].read_text().split())
    require(pid == item["pid"] and pid > 0 and pid not in pids and item["exit"] == 0, "wrong replay PID")
    require(len(timings) == 1000 and min(timings) > 0, "incomplete replay timings")
    require(any(Path(value).name == "input.bin" for value in argv), "different invocation input")
    if mode == "java":
        require("org.jfzr.pvp.arena.DuelReplay" in argv and "-cp" in argv, "wrong Java replay entry")
    else:
        require(Path(argv[0]).name == "room" and argv[-1] == str(MODES.index(mode)), "wrong native entry")
    pids.add(pid)
    return files[tag + ".frames"].read_bytes()


def verify(roots, files):
    require(set(files) == set(PINNED), "incomplete duel witness")
    for name, expected in PINNED.items():
        path = files[name]
        require(path.is_file() and path.stat().st_size < 2 << 20, "invalid duel evidence file")
        require(digest(path) == expected, "wrong duel evidence: " + name)
    receipt = json.loads(files["receipt.json"].read_bytes())
    verify_sources(roots, receipt)
    check_build(files, receipt)
    owners = scan_inputs(files["trace-input.bin"].read_bytes())
    baseline = files["scalar-1.frames"].read_bytes()
    pids = set()
    for mode in MODES:
        for trial in range(1, 4):
            raw = process(files, mode, trial, pids)
            hashes, coverage = scan_frames(raw, owners)
            frame_parity(baseline, raw)
            require(hashes == receipt["frames"], "different frame sequence")
    require(len(pids) == 12, "missing independent duel processes")
    return {"frames": 1000, "processes": 12, "backends": list(MODES), "counts": coverage,
            "sha256": sha256(baseline).hexdigest(), "scope": "offline practice on Linux x86_64"}


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    result = verify(context.roots, files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during duel proof")
    return result


def main():
    cli = argparse.ArgumentParser(description="Recompute fixed EO-15 duel parity")
    for name in ("server", "client", "witness"):
        cli.add_argument(name, type=Path)
    args = cli.parse_args()
    roots = {"server": args.server, "client": args.client}
    files = {name: args.witness / name for name in PINNED}
    print(json.dumps(verify(roots, files), sort_keys=True))


if __name__ == "__main__":
    main()
