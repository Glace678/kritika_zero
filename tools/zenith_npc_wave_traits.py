# 【模块职责】从原 XML 逐条独立读取 NPC 出场属性，再用正式 Java 出怪入口和帧回读交叉核查。
# 【上游入口与下游输出】资源根和编译包输入；输出独立 JVM 回执、源文件摘要和未知出怪数，不输出玩家资料。
# 【线程模型与不变量】顺序运行，不启动服务器或访问角色库；不同工序不共用生产 XML 的解析器。
# 【安全修改指南（供人类与轻量 AI 阅读）】静态波次下行不等于实际进图。类型、具名继承和未绑定默认值须分别对照。
import argparse
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
TEST = ROOT / "server-source/src/test/java/NpcSpawnTraitsRegression.java"
BASE = "Apple::Sdb::Npc"
NAMED = "Apple::Sdb::NamedNpc"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def scalar(node, name):
    item = node.find(name)
    if item is None:
        return "", ""
    return item.get("type", ""), item.get("value", "").strip()


def expected_life(row):
    values = set()
    for key in ("MaxHp", "MaxHP", "Hp"):
        kind, text = scalar(row, key)
        if kind in ("int64", "uint32", "int"):
            value = int(text, 10)
        elif kind == "float":
            value = int(float(text))
        else:
            continue
        if 0 < value < 2 ** 63:
            values.add(value)
    require(len(values) <= 1, "contradictory explicit life")
    return next(iter(values), 0)


def expected_base(row):
    kind, value = scalar(row, "Scale")
    parts = ["1", "1", "1"]
    if kind == "float3":
        require(value.startswith("(") and value.endswith(")"), "missing original scale bounds")
        parts = value[1:-1].split(",")
    require(len(parts) == 3, "invalid original scale extent")
    axes = [struct.pack(">f", float(s)).hex() for s in parts]
    return (*axes, str(expected_life(row)))


def manifest_hash(digests):
    raw = json.dumps(digests, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(raw).hexdigest()


def stage_inputs(resources):
    folder = resources / "Common/Database/Stage"
    files = {}
    directories = 0
    for path in sorted(folder.rglob("*")):
        require(not path.is_symlink(), "use original loose stage inputs")
        if path.is_dir():
            directories += 1
        elif path.suffix.lower() == ".xml":
            files[path.relative_to(folder).as_posix()] = digest(path)
    require(files and directories, "empty original stage tree")
    return dict(xml=len(files), directories=directories, manifest_sha256=manifest_hash(files))


def inspect(resources):
    npc = resources / "Common/Database/NpcList"
    bases, aliases, digests = {}, {}, {}
    counts = {"base_rows": 0, "named_rows": 0}
    for path in sorted(npc.rglob("*.xml")):
        require(not path.is_symlink(), "use original loose XML files")
        digests[path.relative_to(npc).as_posix()] = digest(path)
        root = ElementTree.parse(path).getroot()
        for row in root.iter("item"):
            kind = row.get("type", "")
            if kind not in (BASE, NAMED):
                continue
            key = scalar(row, "Id")[1]
            require(key and not any(ch in key for ch in "\t\r\n"), "invalid original identity")
            if kind == BASE:
                counts["base_rows"] += 1
                direct = expected_base(row)
                require(bases.setdefault(key, direct) == direct, "inconsistent base duplicate")
            else:
                counts["named_rows"] += 1
                source = scalar(row, "BaseNpcId")[1]
                require(aliases.setdefault(key, source) == source, "inconsistent named duplicate")
    require(digests and bases and aliases, "empty original NPC corpus")
    require(bases.keys().isdisjoint(aliases), "ambiguous base and named identity")
    result = bases.copy()
    for alias, key in aliases.items():
        require(key in bases, "named NPC has unresolved base")
        result[alias] = bases[key]
    counts.update(xml=len(digests), unique_bases=len(bases), unique_named=len(aliases))
    counts["source_manifest_sha256"] = manifest_hash(digests)
    return result, counts


def cli():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("resources", "jar", "work"):
        parser.add_argument("--" + key, type=Path, required=True)
    options = parser.parse_args()
    options.resources = options.resources.resolve(strict=True)
    options.jar = options.jar.resolve(strict=True)
    options.work = options.work.absolute()
    require(not options.work.is_relative_to(options.resources), "scratch must be separate from original resources")
    require(not options.work.is_relative_to(ROOT), "choose a fresh private scratch directory outside the repo")
    options.work.mkdir(mode=0o700, exist_ok=False)
    return options


def main():
    args = cli()
    rows, counts = inspect(args.resources)
    stages = stage_inputs(args.resources)
    oracle = args.work / "expected-private.tsv"
    with oracle.open("x", encoding="utf-8", newline="\n") as out:
        for key, value in sorted(rows.items()):
            out.write("\t".join((key, *value)) + "\n")
    classes = args.work / "tests"
    classes.mkdir()
    libs = os.pathsep.join((str(args.jar), str(ROOT / "app/lib/*")))
    subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp", libs, "-d", str(classes), str(TEST)],
                   check=True, cwd=args.work)
    java = ["java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
            "-Djava.io.tmpdir=" + str(args.work), "-cp", os.pathsep.join((str(classes), libs)),
            "NpcSpawnTraitsRegression"]
    jar_hash = digest(args.jar)
    results = []
    for number in range(3):
        output = args.work / f"v{number}.log"
        with output.open("xb") as log:
            subprocess.run([*java, str(args.resources), str(oracle)], check=True, cwd=args.work,
                           stdout=log, stderr=subprocess.STDOUT, timeout=150)
        lines = [line for line in output.read_text().splitlines() if line.startswith("NPC_CORPUS ")]
        require(len(lines) == 1, "missing original projection results")
        pid, ids, observed_stages, ambiguous, frames, unknown = map(int, lines[0].split()[1:])
        results.append(dict(pid=pid, ids=ids, stage_sources=observed_stages, ambiguous_records=ambiguous,
                            wave_frames=frames, unknown_npc_frames=unknown, log_sha256=digest(output)))
    require(digest(args.jar) == jar_hash and len({s["pid"] for s in results}) == 3, "run identity changed")
    require(all(s["ids"] == len(rows) and s["wave_frames"] for s in results), "empty projection")
    require(all(s["stage_sources"] == stages["xml"] for s in results), "incomplete stage scan")
    require(stage_inputs(args.resources) == stages and inspect(args.resources)[1] == counts, "source changed")
    report = dict(kind="offline Java wave projection, not live-room combat", source=counts, stages=stages,
                  rounds=results,
                  tested_jar_sha256=jar_hash, oracle_sha256=digest(oracle), formal_acceptance=False)
    (args.work / "receipt.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print(json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    main()
