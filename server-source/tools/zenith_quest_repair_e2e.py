"""【模块职责】复跑旧任务元数据纠正及原版加载快照，明确保留已推进和来源不明的记录。
【上游入口与下游输出】冻结的两个服务器 JAR、原版资源、已核准无玩家库和全新证据目录。
【线程模型与不变量】隔离进程串行，没有真实账号、持久化跨目录写入或外部监听。
【安全修改指南】保留旧版预期缺包对照；本测试不能签收 50 类存档故障或 Windows 实机。
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

from zenith_quest_repair_projection import SOURCES, approved, build_projection, digest, need

BASELINE = "69afbf702f2976866cedfd716920421d50aefa9cad56422ced581df7fa5331e5"
TRIAL = "org.jfzr.data.QuestRepairPublicationTrial"
JVM = ("-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "-XX:-UsePerfData")
FORMULAS = (
    "Enhance", "GetBackAttackDamageRate", "GetCriticalDamageRate", "GetDamage", "GetDeltaPvpPoint",
    "GetDisassembleFee", "GetDisassembleOutputId", "GetPartyExp", "GetPrice", "HowMuchGold",
    "NpcStatus", "PlayerStatus", "PriceTable", "QuestScript", "RequiredValueTable", "ScoreFomula",
    "TutorialScript", "UpdateStatus", "VerifyHit",
)
OBSERVATION = re.compile(r"^normalActorsLoaded owner=(\d+) mechanism=(\w+) correction0B2E=(\d+) state1043=true$")
PASS = re.compile(r"^PASS repairedMetadataTypes=2 progressUnchanged=true grants=0 process=(\d+)$")


def space(output):
    need(shutil.disk_usage(output).free > (470 << 20), "not enough free space for a new isolated database")


def local_subset(original, target):
    for name in ("DBList.xml", "ItemDisassemblyInfo_CN.xml"):
        relative = Path("Common/Database") / name
        approved(original / relative, SOURCES[name])
        (target / relative).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original / relative, target / relative)
    path = Path("Common/Script/Formula")
    (target / path).mkdir(parents=True, exist_ok=False)
    for name in FORMULAS:
        relative = path / (name + ".lua")
        source = original / relative
        need(source.is_file() and source.resolve() == source, "missing original formula source")
        shutil.copyfile(source, target / relative)
        need(digest(source) == digest(target / relative), "original formula copy mismatch")


def capture(cmd, output, name):
    path = output / (name + ".log")
    with path.open("x", encoding="utf-8") as log:
        subprocess.run(cmd, cwd=output, stdin=subprocess.DEVNULL, stdout=log,
                       stderr=subprocess.STDOUT, timeout=120, check=True)
    return path


def inspect(log, fixed):
    text = log.read_text()
    need(not re.search(r"\sERROR\s|^Exception in thread", text, re.MULTILINE), "unexpected trial error")
    lines = text.splitlines()
    headers = [int(line[4:]) for line in lines if line.startswith("pid=")]
    passed = [int(match.group(1)) for line in lines if (match := PASS.fullmatch(line))]
    need(len(headers) == 1 and headers == passed, "missing independent process/result")
    seen = [match.groups() for line in lines if (match := OBSERVATION.fullmatch(line))]
    first = str(int(fixed))
    wanted = [("1", "stage", first), ("2", "type", first), ("3", "type", "0"),
              ("1", "stage", "0"), ("2", "type", "0")]
    need(seen == wanted, "changed original frame type/count/ownership")
    return {"pid": headers[0], "observed": seen, "log_sha256": digest(log), "new_grants": 0}


def compile_trial(cfg, classes):
    test = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/data/QuestRepairPublicationTrial.java"
    javac = cfg.java_home / "bin/javac"
    args = [javac, *("-J" + setting for setting in JVM), "--release", "21", "-encoding", "UTF-8"]
    cp = os.pathsep.join((str(cfg.jar), str(cfg.lib / "*")))
    capture([*args, "-cp", cp, "-d", classes, test], cfg.output, "compile")


def trial(cfg, label, classes, projection, subset, temporary):
    space(cfg.output)
    initial = label == "baseline"
    jar = cfg.baseline if initial else cfg.jar
    cp = os.pathsep.join((str(classes), str(jar), str(cfg.lib / "*")))
    props = (f"-Dfixture.reportRepair={str(not initial).lower()}", f"-Djava.io.tmpdir={temporary}",
             f"-Djfzr.log.dir={cfg.output / 'raw-runtime'}")
    with tempfile.TemporaryDirectory(prefix="guide-trial-", dir=cfg.output) as isolated:
        cmd = [cfg.java_home / "bin/java", *JVM, *props, "-cp", cp, TRIAL,
               projection, isolated, cfg.resource, subset]
        observed = inspect(capture(cmd, cfg.output, label), not initial)
        saved = Path(isolated) / "owned-guide.db"
        need(saved.is_file() and not any(saved.with_name(saved.name + suffix).exists()
                                         for suffix in ("-wal", "-shm", "-journal")), "database not fully closed")
        observed["closed_database_sha256"] = digest(saved)
    print(label, observed["pid"], observed["observed"], flush=True)
    return observed


def run(cfg):
    need(not any(cfg.output.is_relative_to(root) or root.is_relative_to(cfg.output)
                 for root in (cfg.resource, cfg.catalog)), "output overlaps input")
    cfg.output.mkdir()
    space(cfg.output)
    projection = build_projection(cfg.catalog, cfg.resource, cfg.output)
    if cfg.project_only:
        print("approved original projection:", digest(projection))
        return
    need(all(getattr(cfg, field) is not None for field in
             ("baseline", "jar", "jar_sha256", "lib", "java_home")), "missing exact runtime inputs")
    approved(cfg.baseline, BASELINE)
    approved(cfg.jar, cfg.jar_sha256)
    classes, subset, temporary = [cfg.output / part for part in ("classes", "isolated-resource", "jvm-tmp")]
    classes.mkdir()
    temporary.mkdir()
    local_subset(cfg.resource, subset)
    compile_trial(cfg, classes)
    records = {
        name: trial(cfg, name, classes, projection, subset, temporary)
        for name in ("baseline", "fixed-1", "fixed-2", "fixed-3")
    }
    need(len({item["pid"] for item in records.values()}) == 4, "reused process")
    summary = {"scope": "legitimate local stage-load application path; no external TCP or 50-case GV86",
               "baseline": BASELINE, "candidate": cfg.jar_sha256, "projected_sha256": digest(projection),
               "records": records}
    with (cfg.output / "summary.json").open("x", encoding="utf-8") as output:
        json.dump(summary, output, indent=2, sort_keys=True, allow_nan=False)
    print("replayed two original metadata shapes, three independent repaired runtimes; no grants")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("catalog", "resource", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("baseline", "jar", "lib", "java-home"):
        parser.add_argument("--" + name, type=Path)
    parser.add_argument("--jar-sha256")
    parser.add_argument("--project-only", action="store_true")
    cfg = parser.parse_args()
    for field, value in vars(cfg).items():
        if isinstance(value, Path):
            setattr(cfg, field, value.resolve())
    run(cfg)


if __name__ == "__main__":
    main()
