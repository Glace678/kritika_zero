# 【模块职责】独立验证真实本地 Netty 房间、启动预验和可选作者物理的完整生命周期。
# 【上游入口与下游输出】使用固定哈希官方静态投影与干净 JAR；只写调用方指定新目录。
# 【线程模型与不变量】每例一个 JVM、真实独立事件循环；保留原始回执，关闭后仅删本次可重建小库。
# 【安全修改指南】禁止当作 TCP/Win11/原版关节验收；不要添加客户端报文捕获或真实玩家数据。
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import subprocess

from zenith_verified_practice_replay import PROJECTION, checked, digest, need

TRIAL = "org.jfzr.data.LiveAuthoredPracticeTrial"
NATIVE_SHA = "f11ac1bcb8e997be6fe546b210cccc800772d32228c3839b3179f20b11451526"
CASES = ("live-1", "live-2", "live-3", "disabled", "missing", "disconnect")


def compile_inputs(config):
    classes = config.output / "test-classes"
    optional = config.output / "optional-classes"
    classes.mkdir()
    optional.mkdir()
    app = os.pathsep.join(str(p) for p in (config.server_jar, config.lib / "*"))
    root = Path(__file__).resolve().parents[1]
    tests = root / "src/test/java/org/jfzr/data"
    preview = root / "optional/authored-scene/src/main/java"
    preview_sources = sorted(preview.rglob("*.java"))
    need(len(preview_sources) == 2, "missing separately compiled preview sources")
    tests_java = [tests / name for name in ("NormalPracticeCastTrial.java", "LiveAuthoredPracticeTrial.java")]
    javac = [config.java_home / "bin/javac", "-encoding", "UTF-8", "--release", "21", "-cp", app]
    checked([*javac, "-d", classes, *tests_java], config.output, "build-tests")
    checked([*javac, "--enable-preview", "-d", optional, *preview_sources], config.output, "build-preview")
    return os.pathsep.join((str(classes), app)), optional


def invoke(config, case, standard, optional):
    active = case != "disabled"
    assembled = case.startswith("live-") or case == "disconnect"
    args = [config.java_home / "bin/java", "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2"]
    cp = standard
    if assembled:
        args.extend(("--enable-preview", "--enable-native-access=ALL-UNNAMED"))
        cp = standard + os.pathsep + str(optional)
    args.extend(("-cp", cp, "-Djfzr.p14.verifiedPracticeEntry=true",
                 "-Djfzr.p14.verifiedPracticeDoubleSlash=true"))
    args.extend((f"-Djfzr.p14.practiceNativeSdb={config.sdb}",
                 f"-Djfzr.p14.authoredPracticeScene={str(active).lower()}",
                 f"-Djfzr.p14.authoredPracticeDeployment={config.deployment}"))
    own = config.output / ("owned-loop-" + case)
    own.mkdir()
    mode = case.split("-", 1)[0]
    command = [*args, TRIAL, config.projection, own, config.resource, mode]
    record = checked(command, config.output, case)
    proof = re.search(r"^pid=(\d+) mode=(\w+) cast=1 epoch=1 paid=12 mp=178 shards=(\d+)"
                      r" npc=0 dbUnchanged=true volumeError=([0-9.eE+-]+)$", record, re.MULTILINE)
    need(proof is not None and proof.group(2) == mode and " ERROR " not in record, "real room receipt absent")
    fragments = 20 if mode == "live" else 0
    need(int(proof.group(3)) == fragments and 0 <= float(proof.group(4)) < 1e-5, "invalid room fracture result")
    sequence = "contactSequence=[PROP, PROP, MISS, RIG] duplicateCastNoDebit=true"
    if mode == "live":
        need(sequence in record, "missing authentic practice contact sequence")
    else:
        need(sequence not in record, "unexpected contact sequence in a refused room")
    unavailable = "Authored practice scene disabled during preflight" in record
    if case == "missing":
        need(unavailable, "missing optional component not verified")
    if case == "disabled":
        need(not unavailable, "disabled startup probed provider unexpectedly")
    generated = own / "test-only.db"
    need(set(own.iterdir()) == {generated} and not generated.is_symlink(), "unexpected trial outputs")
    generated.unlink()
    own.rmdir()
    return proof.group(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("resource", "sdb", "projection", "server-jar", "lib", "deployment", "java-home", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--server-sha256", required=True)
    config = parser.parse_args()
    for key, value in vars(config).items():
        if isinstance(value, Path):
            setattr(config, key, value.resolve())
    need(digest(config.server_jar) == config.server_sha256, "pinned root JAR differs")
    need(digest(config.projection) == PROJECTION, "empty static projection differs")
    need(digest(config.deployment / "libkpu_authored_scene_v1.so") == NATIVE_SHA, "native library differs")
    need(not any(config.output.is_relative_to(path) for path in (config.resource, config.sdb, config.deployment)),
         "output overlaps original data or immutable deployment")
    config.output.mkdir()
    standard, optional = compile_inputs(config)
    identities = {invoke(config, case, standard, optional) for case in CASES}
    need(len(identities) == len(CASES), "expected distinct JVMs")
    print("PASS 3 paid native room outcomes, 3 absent/disconnected controls; no TCP/Win11 claim")


if __name__ == "__main__":
    main()
