# 【模块职责】在无玩家静态种子的全新私有副本上复测房间入站、触发、分批下行和重复拒绝。
# 【上游入口与下游输出】编译 StageRoomIntegrationRegression，输出自有处理器的无网络嵌入式回执。
# 【线程模型与不变量】不监听网络，不改种子；生产校验尾仅用于自有嵌入式频道，临时库运行后释放。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止用真实玩家库。只允许 static-only.db 且三张角色表均为空。
import argparse
from collections import defaultdict
from contextlib import closing
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile

from zenith_records import quantiles, timing
import zenith_stages_binding as binding
from zenith_stages_verify import JAVA_TEST, ROOT, digest, save
from zenith_stages_seed import inspect_seed

ENTRY = "org.jfzr.world.stage.StageRoomIntegrationRegression"


def create_fixture(source, target):
    if source.name != "static-only.db" or not source.is_file() or source.is_symlink() or target.exists():
        raise ValueError("Expected a static-only.db seed and a fresh target")
    uri = source.resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as seed:
        for table in ("account", "game_character", "character_quest"):
            if seed.execute("SELECT count(*) FROM " + table).fetchone() != (0,):
                raise ValueError("The static-only seed must have no player content")
        if shutil.disk_usage(target.parent).free < source.stat().st_size * 2:
            raise ValueError("Insufficient room for one temporary stage fixture and its journal")
        with closing(sqlite3.connect(target)) as fixture:
            seed.backup(fixture)
            fixture.execute("CREATE TABLE stage_isolated_fixture(allow_local INTEGER NOT NULL CHECK(allow_local=1))")
            fixture.execute("INSERT INTO stage_isolated_fixture VALUES (1)")
            fixture.commit()


def run(args, output, work):
    classes = work / "test-classes"
    classes.mkdir()
    target = work / "stage-integration.sqlite"
    create_fixture(args.seed, target)
    libs = os.pathsep.join((str(args.jar.resolve(strict=True)), str(ROOT / "app/lib/*")))
    compilation = ["javac", "--release", "21", "-encoding", "UTF-8", "-cp", libs, "-d", str(classes)]
    with (output / "compile.log").open("wb") as log:
        subprocess.run([*compilation, *map(str, sorted(JAVA_TEST.glob("*.java")))], cwd=work, check=True,
                       stdout=log, stderr=subprocess.STDOUT)
    resources = str(args.resources.resolve(strict=True))
    command = ["java", "-Xms64m", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-Djava.io.tmpdir=" + str(work),
               "-Djfzr.db.path=" + str(target),
               "-Djfzr.resource.root=" + resources, "-Djfzr.resourceRoot=" + resources,
               "-Djfzr.log.dir=" + str(output / "logs"), "-cp", os.pathsep.join((str(classes), libs)), ENTRY]
    path = output / "integration.log"
    with path.open("wb") as log:
        subprocess.run(command, cwd=work, check=True, stdout=log, stderr=subprocess.STDOUT)
    labels = ("SCRIPT_OBJECT ", "PORTAL ", "LOCATION ", "OPENING_BOSS ", "TWO_STEP ", "QUEST_GATE ",
              "TIME_GATE ", "EXECUTOR_COMPARISON ", "INDEXED_F704 stage=RgEx_Village04 ",
              "INDEXED_F704 stage=Ep01Stage01 ", "TOWER_PROJECTION ", "ROOM_INTEGRATION ")
    lines = path.read_text(encoding="utf-8").splitlines()
    summary = [line for line in lines if line.startswith(labels)]
    if len(summary) != len(labels) or "passed=true" not in summary[-1]:
        raise AssertionError("Incomplete stage room regression")
    if not all(line.startswith(tag) for line, tag in zip(summary, labels, strict=True)):
        raise AssertionError("Missing or repeated case in " + str(path))
    print("\n".join(summary), flush=True)
    return dispatch(lines), summary


def dispatch(lines):
    groups = defaultdict(list)
    processes = set()
    for line in lines:
        if line.startswith("LOCAL_DISPATCH "):
            _, pid, kind, raw = line.split()
            processes.add(int(pid))
            groups[kind].append(int(raw))
    expected = {"rejected", "published", "deferred_or_invalid", "loop_published", "unbound_published"}
    if any(len(groups[name]) != 16 for name in ("loop_published", "unbound_published")):
        raise ValueError("Paired opening profiles are incomplete")
    if len(processes) != 1 or set(groups) != expected:
        raise ValueError("Incomplete local dispatch observation")
    pid = processes.pop()
    return {name: dict(pid=pid, samples_ns=group, percentiles_ns=quantiles(group))
            for name, group in groups.items()}


def main():
    parser = argparse.ArgumentParser()
    for key in ("resources", "seed", "jar", "output"):
        parser.add_argument("--" + key, type=Path, required=True)
    parser.add_argument("--runs", type=int, default=3)
    args = parser.parse_args()
    if args.runs < 3:
        parser.error("At least three cold processes are required")
    seed = inspect_seed(args.seed)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    receipts = {}
    raw = defaultdict(list)
    tools = binding.tests()
    jar_hash = digest(args.jar)
    for index in range(args.runs):
        target = output / ("cold-%02d" % (index + 1))
        target.mkdir()
        with tempfile.TemporaryDirectory(prefix="private-room-", dir=target) as folder:
            samples, summary = run(args, target, Path(folder))
        if digest(args.jar) != jar_hash:
            raise ValueError("JAR changed during isolated room verification")
        receipts[target.name] = dict(summary=summary, log_sha256=digest(target / "integration.log"))
        for name, record in samples.items():
            raw[name].append(record)
    if digest(args.seed) != seed["sha256"]:
        raise ValueError("Isolated seed changed during the room verification")
    save(output / "binding.json", binding.bind(args.jar, tools))
    distributions = {name: timing(records) for name, records in raw.items()}
    if not all(result["passed"] for result in distributions.values()):
        raise ValueError("Incomplete independent dispatch trials")
    save(output / "raw_ns.json", raw)
    save(output / "room.json", dict(seed_evidence=seed, test_jar_sha256=jar_hash,
                                    channel="embedded", hp_input="synthetic",
                                    timing_scope="checked_request_through_local_drain", trials=receipts,
                                    binding_sha256=digest(output / "binding.json"), timing=distributions))


if __name__ == "__main__":
    main()
