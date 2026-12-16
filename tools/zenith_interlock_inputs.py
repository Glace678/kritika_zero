# 【模块职责】从同一冻结源码的回归产物生成可复核十锁输入；缺少实测的类别不填充。
# 【上游入口与下游输出】命令行读取双仓源、回归快照和原生编译物，输出只含诊断的独立哈希与回执。
# 【线程模型与不变量】只在新目录排他写入；复算分支源树、门禁逐文件结果与 PE 导入，不把工具自测当真机。
# 【安全修改指南（供人类与轻量 AI 阅读）】扩充度量须留下原始样本并固定到相同版本，先跑 test_zenith_gates.py 再重建回执。

import argparse
import json
from pathlib import Path

from zenith_anti_shortcut_gatekeeper import digest, fingerprint, read_json
from zenith_checkpoint import require, verify_lint
from zenith_source_audit import LANGUAGES, PRODUCTION
from zenith_hot_profiles import profile
from zenith_ktssr_profile import profile as ktssr_profile
from zenith_village_profile import profile as village_profile
from zenith_wal_profile import profile as wal_profile
from zenith_windows_imports import inspect


HEADER = ("模块职责", "上游入口与下游输出", "线程模型与不变量", "安全修改指南")
SOURCE = set(LANGUAGES) | {".hlsl", ".glsl", ".py", ".kt", ".html", ".css", ".ps1", ".c", ".fx"}


def flush(path, data):
    with path.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(data, stream, ensure_ascii=False, sort_keys=True, indent=2, allow_nan=False)
        stream.write("\n")


def core_scan(root, changes):
    paths = []
    missing = []
    for path in sorted(root.rglob("*")):
        rel = path.relative_to(root).as_posix()
        if path.suffix.lower() not in SOURCE or ".git" in path.parts or not path.is_file():
            continue
        if rel not in changes and not any(rel.startswith(prefix + "/") for prefix in PRODUCTION):
            continue
        if path.is_symlink():
            raise ValueError("unexpected source link: " + rel)
        rows = path.read_text(encoding="utf-8-sig").splitlines()[:25]
        paths.append(rel)
        if not all(any(tag in line for line in rows) for tag in HEADER):
            missing.append(rel)
    require(paths and set(missing) <= set(paths), "source census")
    return dict(core=paths, missing_headers=missing)


def side_report(snapshot, side, proof):
    data = verify_lint(snapshot, side)
    proof[side + "-units.log"] = (snapshot / (side + "-units.log")).read_text(encoding="utf-8")
    report = read_json(snapshot / (side + "-lint.json"))
    proof[side + "-lint.json"] = report
    unit = dict(after=report["after"], exit=report["exit"], violations=report["violations"])
    unit.update(tests=data["tests"], failed=report["exit"])
    files = read_json(snapshot / "freeze.json")[side]["files"]
    for name, expected in files.items():
        path = (snapshot / side / name).resolve()
        require(path.is_relative_to(snapshot / side) and digest(path) == expected, "changed source")
    return dict(**unit, **core_scan(snapshot / side, files))


def build_index(root, name, source, data, proof):
    names = {}
    directory = root / name
    directory.mkdir()
    for key, value in proof.items():
        path = directory / key
        flush(path, value)
        names[path.relative_to(root).as_posix()] = digest(path)
    flush(root / (name + ".json"), dict(source=source, proof=names, data=data))


def compatibility(snapshot):
    launcher = snapshot / "pe/KritikaLauncher.exe"
    gm = snapshot / "pe/KritikaGM.exe"
    bridge = snapshot / "cold/zenith_physics.dll"
    builds = dict(launcher=inspect(launcher, True), gm=inspect(gm, True), bridge=inspect(bridge, False))
    check = read_json(snapshot / "cold/receipt.json")
    require(check["bridge"]["sha256"] == builds["bridge"]["sha256"], "bridge build")
    return builds


def create(snapshot, recheck, out, inventory=None, jar=None, software_ktssr=False, village=False):
    sources = {s: fingerprint(snapshot / s) for s in ("server", "client")}
    replay = read_json(recheck / "checkpoint.json")
    require(sources == replay["source"], "unrelated check")
    out.mkdir(parents=True)
    proof = {"checkpoint.json": replay, "freeze.json": read_json(snapshot / "freeze.json")}
    data = {side: side_report(snapshot, side, proof) for side in sources}
    data["pe32"] = compatibility(snapshot)
    proof["inspections.json"] = data["pe32"]
    build_index(out, "readability", sources, data, proof)
    runs = read_json(snapshot / "cold/timings.json")
    cold = read_json(snapshot / "cold/receipt.json")
    require(digest(snapshot / "cold/timings.json") == cold["cold_runs"], "timer records")
    timing_proof = {"timings.json": dict(runs), "cold.json": cold}
    if inventory is not None:
        extra, raw = profile(snapshot / "client", out.resolve() / "profiles", inventory.resolve(strict=True))
        require(not (extra.keys() & runs.keys()), "would overwrite a timing")
        runs.update(extra)
        timing_proof.update(raw)
    if jar is not None:
        extra, raw = wal_profile(snapshot / "server", out.resolve() / "wal", jar.resolve(strict=True), replay)
        require(not (extra.keys() & runs.keys()), "would overwrite WAL timing")
        runs.update(extra)
        timing_proof.update(raw)
    if village:
        require(jar is not None, "village tests require the exact verified JAR")
        venue = out.resolve() / "village"
        extra, raw = village_profile(snapshot / "server", venue, jar.resolve(strict=True), replay)
        require(not (extra.keys() & runs.keys()), "would overwrite AOI timing")
        runs.update(extra)
        timing_proof.update(raw)
    if software_ktssr:
        extra, raw = ktssr_profile(snapshot / "client", out.resolve() / "ktssr")
        require(not (extra.keys() & runs.keys()), "would overwrite KTSSR timing")
        runs.update(extra)
        timing_proof.update(raw)
    build_index(out, "timings", sources, runs, timing_proof)
    require(sources == {s: fingerprint(snapshot / s) for s in sources}, "snapshot changed")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--snapshot", type=Path, required=True)
    parser.add_argument("--recheck", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--inventory", type=Path,
                        help="Build and run trusted local CHD and mixer sources against a private inventory.")
    parser.add_argument("--jar", type=Path, help="Run three private write/checkpoint trials on the pinned JAR.")
    parser.add_argument("--software-ktssr", action="store_true",
                        help="Render 720p and 1080p inputs at 4K with EGL software; not GPU performance.")
    parser.add_argument("--village", action="store_true",
                        help="Test village frames and contention with the pinned JAR and an empty database.")
    args = parser.parse_args()
    create(args.snapshot.resolve(), args.recheck, args.output, args.inventory, args.jar,
           args.software_ktssr, args.village)


if __name__ == "__main__":
    main()
