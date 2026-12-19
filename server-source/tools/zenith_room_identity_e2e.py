"""【模块职责】用两个冻结版本和真 Netty 本地通道核验身份帧不会再等待怪物战斗锁。
【上游入口与下游输出】输入原版无玩家目录、精确 JAR、JDK 21 与全新证据目录。
【线程模型与不变量】进程串行、角色新建且只写隔离库，不开启互联网监听。
【安全修改指南】旧版必须真的阻塞在 noteFrame；保持完整原版帧与旧房、异线程拒绝检查。
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

from zenith_verified_practice_replay import digest, need, project

BASELINE = "09b221d8761255cac1c1455bb2304d19aa579e7909180af28556f11b92340b1d"
WAVE_BODY = "87990a29b8b7595058ecba6c68429778a74c744427f029e4acd9856f7d4c3157"
WAVE_INPUT = "0270ea96441ed1d6ec25453ecc8578d24c97001950df5c3268c9cc45d848f4d1"
JVM = ("-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-XX:-UsePerfData")
ENTRY = "org.jfzr.data.RoomIdentityOwnerRegression"
LINE = re.compile(r"^ROOM_IDENTITY pid=(\d+) blocked=(true|false) "
                  r"wireBytes=4351 exact=true staleReject=(true|false)$")
TEST_CLASSES = (
    "org/jfzr/data/RoomIdentityOwnerRegression.java",
    "org/jfzr/data/NormalPracticeStageTrial.java",
    "StageRoomOwnerLaneRegression.java",
    "org/jfzr/world/stage/StageWaveOwnerLaneRegression.java",
    "ZenithIdentityRegression.java",
)


def fit(folder):
    need(shutil.disk_usage(folder).free > (470 << 20), "insufficient isolated disk space")


def run_logged(cfg, argv, label):
    path = cfg.output / (label + ".log")
    with path.open("x", encoding="utf-8") as log:
        subprocess.run(argv, cwd=cfg.output, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                       timeout=110, check=True)
    raw = path.read_text()
    need("Exception in thread" not in raw and "AssertionError" not in raw, "unexpected local room error")
    return raw, digest(path)


def classpath(cfg, jar, classes):
    return os.pathsep.join((str(classes), str(jar), str(cfg.lib / "*")))


def compile_tests(cfg, classes):
    tool = cfg.java_home / "bin/javac"
    opts = ["-J" + setting for setting in JVM]
    test = Path(__file__).resolve().parents[1] / "src/test/java"
    cmd = [tool, *opts, "--release", "21", "-encoding", "UTF-8", "-cp", classpath(cfg, cfg.jar, classes),
           "-d", classes, *[test / name for name in TEST_CLASSES]]
    run_logged(cfg, cmd, "compile")


def prefix(cfg, classes, jar):
    return [cfg.java_home / "bin/java", *JVM, "-ea", "-DexpectedGuard=true",
            "-Djava.io.tmpdir=" + str(cfg.output / "jvm-tmp"),
            "-Djfzr.log.dir=" + str(cfg.output / "jvm-logs"), "-cp", classpath(cfg, jar, classes)]


def sample(cfg, classes, projection, label, legacy):
    fit(cfg.output)
    jar = cfg.baseline if legacy else cfg.jar
    command = [*prefix(cfg, classes, jar), ENTRY, projection]
    with tempfile.TemporaryDirectory(prefix="owned-loop-", dir=cfg.output) as trial:
        args = [trial, cfg.resource]
        if legacy:
            args.append("legacy")
        raw, log_sha = run_logged(cfg, [*command, *args], label)
        db = Path(trial) / "test-only.db"
        need(all(not db.with_name(db.name + suffix).exists() for suffix in ("-wal", "-shm", "-journal")),
             "isolated database is not fully closed")
        data_sha = digest(db)
    seen = [item.groups() for line in raw.splitlines() if (item := LINE.fullmatch(line))]
    need(len(seen) == 1, "missing exact identity record")
    pid, blocked, rejected = seen[0]
    need(blocked == str(legacy).lower() and rejected == str(not legacy).lower(), "wrong monitor or owner check")
    data = {"pid": int(pid), "blocked": legacy, "old_and_off_lane_rejected": not legacy,
            "exact_generated_wire_bytes": 4351, "log_sha256": log_sha, "closed_fixture_sha256": data_sha}
    print(label, data, flush=True)
    return data


def regressions(cfg, classes):
    paths = Path(__file__).resolve().parents[1] / "src/test/fixtures"
    fixture = paths / "stage-wave-owner"
    need(digest(fixture / "Common/Database/NpcList/AuthoredStageObserver.xml") == WAVE_INPUT,
         "wrong controlled wave fixture")
    command = prefix(cfg, classes, cfg.jar)
    probes = (
        ("owner", "StageRoomOwnerLaneRegression", (), "PASS real LocalChannel owners/observer"),
        ("wave", "org.jfzr.world.stage.StageWaveOwnerLaneRegression", (fixture,), "wire_sha256=" + WAVE_BODY),
        ("detached", "ZenithIdentityRegression", (), "identity and missing data checks=30"),
    )
    records = {}
    for name, entry, args, marker in probes:
        raw, sha = run_logged(cfg, [*command, entry, *args], name)
        need(marker in raw, "dependent room boundary not verified")
        records[name] = {"log_sha256": sha, "matched": marker}
    return records


def run(cfg):
    need(digest(cfg.baseline) == BASELINE and digest(cfg.jar) == cfg.jar_sha256, "wrong frozen jar")
    need(not any(cfg.output.is_relative_to(root) or root.is_relative_to(cfg.output)
                 for root in (cfg.catalog, cfg.resource)), "output overlaps original input")
    cfg.output.mkdir()
    fit(cfg.output)
    classes, temp = cfg.output / "classes", cfg.output / "jvm-tmp"
    classes.mkdir()
    temp.mkdir()
    projection = cfg.output / "identity-projection.db"
    project(cfg.catalog, projection)
    compile_tests(cfg, classes)
    rows = {}
    for number in range(1, 4):
        for tag, legacy in (("legacy", True), ("new", False)):
            label = f"{tag}-{number}"
            rows[label] = sample(cfg, classes, projection, label, legacy)
    need(len({item["pid"] for item in rows.values()}) == 6, "not six independent JVMs")
    data = {"scope": "actual production-generated identity via Netty LocalChannel; not TCP or whole GV80",
            "candidate": cfg.jar_sha256, "baseline": BASELINE, "projection": digest(projection),
            "samples": rows, "dependent_regressions": regressions(cfg, classes)}
    with (cfg.output / "summary.json").open("x", encoding="utf-8") as output:
        json.dump(data, output, sort_keys=True, indent=2, allow_nan=False)
    print("authoritative live identity path passed; wave, ownership and detached probes unchanged")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("catalog", "resource", "output", "baseline", "jar", "lib", "java-home"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--jar-sha256", required=True)
    cfg = parser.parse_args()
    for field, value in vars(cfg).items():
        if isinstance(value, Path):
            setattr(cfg, field, value.resolve())
    run(cfg)


if __name__ == "__main__":
    main()
