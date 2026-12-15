# 【模块职责】独立复核冻结包世界领主管路引用、注册范围、严格请求边界以及原生空包。
# 【上游入口与下游输出】只读已验 JAR；编译独立测试，生成三冷 codec 样本与哈希，不启动游戏和数据库。
# 【线程模型与不变量】单进程串行；旧回复按已闭合格式逐字节复算，不构造玩家、奖励、命中或实时活动。
# 【安全修改指南（供人类与轻量 AI 阅读）】结构和编码证明不是登录、实际游戏 dispatch 或客户端 UI 验收。
import argparse
from collections import defaultdict
import os
from pathlib import Path
import subprocess

from zenith_worldboss_verify import SERVER, TEST, GATE_DIGEST, command, expected_body_hashes
from zenith_worldboss_verify import log_line, require, save, sha, span, tested_classes


def bindings(jar, out):
    target = ["org.jfzr.feature.P4ReadOnlyQueries", "org.jfzr.handler.GameHandler",
              "org.jfzr.world.zenithboss.WorldBossQueries"]
    bytecode = out / "binding.javap"
    with bytecode.open("xb") as log:
        subprocess.run(["javap", "-private", "-c", "-classpath", str(jar), *target], stdout=log,
                       stderr=subprocess.STDOUT, cwd=out, check=True)
    text = bytecode.read_text(encoding="utf-8")
    queries, router, worker = text.split("Compiled from ")[1:]
    for signature in ("feature/WearSync.selected", "protocol/NativeRequestEnvelope.payload",
                      "zenithboss/WorldBossQueries.info", "zenithboss/WorldBossQueries.reward",
                      "Invalid WorldBoss IsSync flag"):
        require(signature in queries, "Frozen read route no longer enforces " + signature)
    require("feature/P4FeatureRouter.register" in router, "GameHandler dropped P4 registration")
    for signature in ("worldBossRewardEmpty", "worldBossInfoEmpty", "java/lang/Thread.ofVirtual"):
        require(signature in worker, "Frozen catalog initializes differently")
    return sha(bytecode)


def parse(trial, out, log):
    values = defaultdict(list)
    registrations = {}
    tokens = expected_body_hashes()
    malformed = 0
    for line in out.read_text().splitlines():
        key, *fields = line.split("\t")
        if key == "binding":
            registrations[fields[0]] = fields[1:]
        elif key == "envelopes":
            malformed = int(fields[0])
        else:
            metric = "sync" if key == "reward" else key
            require(fields[1] == tokens[metric], "Independent absent value bytes changed")
            values[key].append(int(fields[0]))
    require(registrations == {k: ["social.queries", "SOLO"] for k in ("c356", "4bb9", "a135")},
            "Frozen route registration drift")
    require(set(values) == {"info", "reward"} and all(len(rows) == 16 for rows in values.values()),
            "Missing pure codec sample")
    r = log_line(log, "BOSS_CODEC ")
    require(r["native_registration"] == "true" and r["runtime_session"] == "false", "Wrong measurement scope")
    require(malformed == int(r["malformed_envelopes"]) == 4, "Incomplete strict envelope negative cases")
    return dict(trial=trial.name, pid=int(r["pid"]), raw_ns=dict(values), malformed=malformed,
                recording_sha256=sha(out), log_sha256=sha(log), scope="registered_and_encoded_not_dispatched")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    jar, out = args.jar.resolve(strict=True), args.output.resolve()
    require(sha(jar) == GATE_DIGEST, "Unexpected frozen candidate")
    require(out.parent == SERVER.parent / "runs/worldboss", "Not the dedicated work directory")
    out.mkdir()
    code = [TEST / "WorldBossCatalogRegression.java", TEST / "WorldBossWireRegression.java"]
    shared = ["zenith_worldboss_verify.py", "zenith_records.py"]
    tools = [*code, Path(__file__), *(SERVER / "tools" / name for name in shared)]
    verifier = {p.resolve().relative_to(SERVER).as_posix(): sha(p) for p in tools}
    logs = bindings(jar, out)
    classes = out / "test"
    classes.mkdir()
    dependencies = os.pathsep.join((str(jar), str(SERVER / "app/lib/*")))
    compile_log = out / "compile.log"
    with compile_log.open("xb") as stream:
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp", dependencies,
                        "-d", str(classes), *map(str, code)], stdout=stream, stderr=subprocess.STDOUT,
                       cwd=out, check=True)
    cp = os.pathsep.join((str(classes), dependencies))
    trials = []
    for i in range(1, 4):
        folder = out / ("cold-%02d" % i)
        folder.mkdir()
        route = folder / "codec.tsv"
        log = folder / "codec.log"
        with log.open("xb") as stream:
            subprocess.run([*command(folder, cp, "WorldBossWireRegression"), str(route)], cwd=folder,
                           stdout=stream, stderr=subprocess.STDOUT, check=True)
        trials.append(parse(folder, route, log))
    observed = {p.resolve().relative_to(SERVER).as_posix(): sha(p) for p in tools}
    require(verifier == observed, "Verifier changed")
    raw, summaries = {}, {}
    for tag in ("info", "reward"):
        raw[tag], summaries[tag] = span(trials, tag)
    sample_sha = save(out / "raw_ns.json", raw)
    data = dict(jar_sha256=sha(jar), tested_classes=tested_classes(jar), observed_verifier_source=verifier,
                scope="exact frozen registration and native codec, no production session dispatch",
                register_and_codec=True, no_database=True, active_event=False, reward_grant=False,
                full_acceptance=False, bytecode_sha256=logs, build_log_sha256=sha(compile_log),
                trials=trials, timing=summaries, raw_ns_sha256=sample_sha,
                missing=["native query through live selected role", "actual client UI", "combat", "reward"])
    print("boss-static-wire", save(out / "wire-receipt.json", data))


if __name__ == "__main__":
    main()
