# 【模块职责】只编译 0x0138 测试壳，使用已冻结的服务 JAR 重新执行正反例及事务回滚。
# 【上游入口与下游输出】输入独立核验的 JAR 摘要、空静态种子和资源根，输出类加载来源及任务收据。
# 【线程模型与不变量】单 JVM 串行，不启动网络；类路径不含任何松散生产类，所有游戏类必须来自同一 JAR。
# 【安全修改指南（供人类与轻量 AI 阅读）】执行 --help 查看参数；改动后检查来源不符、测试污染、缺关键类反例。

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import tempfile
from urllib.parse import urlsplit
from urllib.request import url2pathname
import zipfile

import zenith_quest_receipt as receipt
import zenith_quest_verify as verify


TEST = "world/quest/QuestCompletionRegression"
ROOT = "org/jfzr/"
REQUIRED = (set(receipt.PROOF_CLASSES) - {TEST}) | {
    "data/dao/QuestDao", "data/dao/CharacterProgressionDao", "game/GameContext",
    "launcher/ExperiencePolicy", "protocol/ActorInventoryNativeCodec", "protocol/NativeItemCodec",
    "protocol/ItemHash", "protocol/RoleListBuilder", "feature/BackpackSender", "data/Database",
}


def options():
    parser = argparse.ArgumentParser(description="Test the quest service against a verified server jar.")
    for name in ("jar", "resource", "seed", "work"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--jar-sha256", required=True, help="Previously established SHA-256 of the service jar")
    args = parser.parse_args()
    args.jar = args.jar.resolve(strict=True)
    args.seed = args.seed.resolve(strict=True)
    args.resource = args.resource.resolve(strict=True)
    args.work = args.work.resolve()
    if args.jar.suffix != ".jar" or verify.sha256(args.jar) != args.jar_sha256:
        parser.error("Frozen artifact mismatch")
    if args.seed.name != "static-only.db" or not (args.resource / "Common/Database/QuestList.xml").is_file():
        parser.error("Select the static-only.db seed and Resource directory")
    for base in (args.resource, args.jar.parent, verify.ROOT):
        if args.work.is_relative_to(base):
            parser.error("Choose a scratch directory separate from the inputs and source tree")
    args.work.mkdir(parents=True, exist_ok=True)
    if shutil.disk_usage(args.work).free <= args.seed.stat().st_size + 512 * 1024 * 1024:
        parser.error("Need room for one isolated database and journal")
    return args


def application_entries(archive):
    entries = {}
    for entry in archive.infolist():
        name = entry.filename
        if name.startswith("META-INF/versions/") and name.endswith(".class"):
            raise ValueError("Versioned class overrides require separate review")
        if not name.startswith(ROOT) or not name.endswith(".class"):
            continue
        key = name[len(ROOT):-len(".class")]
        if key in entries or ".." in key or "\\" in key or ":" in key or key.startswith("/"):
            raise ValueError("Ambiguous class identity")
        if key.split("$")[0] == TEST:
            raise ValueError("Test classes must not ship in the service JAR")
        entries[key] = hashlib.sha256(archive.read(entry)).hexdigest()
    if not REQUIRED.issubset(entries):
        raise ValueError("Missing business classes")
    return entries


def test_entries(classes):
    records = {}
    for path in classes.rglob("*.class"):
        key = path.relative_to(classes / ROOT).as_posix()[:-len(".class")]
        if key.split("$")[0] != TEST:
            raise ValueError("Loose production class in the test-only output: " + key)
        records[key] = verify.sha256(path)
    if TEST not in records:
        raise ValueError("Test class missing")
    return records


def origin(uri):
    parsed = urlsplit(uri)
    if parsed.scheme != "file" or parsed.netloc or parsed.query or parsed.fragment:
        raise ValueError("Nonlocal class source")
    return Path(url2pathname(parsed.path)).resolve(strict=True)


def verify_class_binding(
    log, classes, jar, application, loose, required, *, lambda_error, origin_error, missing_error
):
    loaded = set()
    for line in log.read_text(encoding="utf-8").splitlines():
        prefix, separator, uri = line.partition(" source: ")
        name = prefix.rsplit(" ", 1)[-1]
        if not separator or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            owner = host.split("$", 1)[0]
            if not {owner, host} <= loaded or uri != "org.jfzr." + owner.replace("/", "."):
                raise ValueError(lambda_error)
            continue
        source = origin(uri)
        if not ((key in loose and source == classes) or (key in application and source == jar)):
            raise ValueError(origin_error)
        loaded.add(key)
    if not required <= loaded:
        message = missing_error(loaded) if callable(missing_error) else missing_error
        raise ValueError(message)
    return {
        "classesLogSha256": verify.sha256(log),
        "test": loose,
        "business": {key: application[key] for key in sorted(loaded & set(application))},
    }


def load_report(log, jar, classes, application, tests):
    loaded = set()
    helpers = set()
    generated = 0
    with log.open(encoding="utf-8") as stream:
        for line in stream:
            prefix, delimiter, source = line.strip().partition(" source: ")
            if not delimiter:
                continue
            name = prefix.rsplit(" ", 1)[-1]
            if not name.startswith("org.jfzr."):
                continue
            key = name[len("org.jfzr."):].replace(".", "/")
            if "$$Lambda/" in key:
                host = key.split("$", 1)[0]
                if source != ("org.jfzr." + host.replace("/", ".")) or host not in (loaded | helpers):
                    raise ValueError("Unexpected JVM-generated lambda: " + name)
                generated += 1
                continue
            if key in tests and origin(source) == classes:
                helpers.add(key)
            elif key in application and origin(source) == jar:
                loaded.add(key)
            else:
                raise ValueError("Unverified class origin: " + key)
    if not REQUIRED <= loaded or TEST not in helpers:
        raise ValueError("Incomplete JVM class evidence: " + str(sorted(REQUIRED - loaded)))
    return {
        "sha256": verify.sha256(log),
        "generatedLambdas": generated,
        "application": {name: application[name] for name in sorted(loaded)},
        "test": {name: tests[name] for name in sorted(helpers)},
    }


def bind(work, jar):
    with zipfile.ZipFile(jar) as archive:
        application = application_entries(archive)
    classes = work / "classes"
    tests = test_entries(classes)
    sources = {}
    for name in ("completion", "rollback"):
        log = work / (name + "-classes.log")
        sources[name] = load_report(log, jar, classes, application, tests)
    hashes = {key: application[key] for key in receipt.PROOF_CLASSES if key != TEST}
    hashes[TEST] = tests[TEST]
    return {"sha256": verify.sha256(jar), "productionClasses": len(application), "loads": sources}, hashes


def experiment(args, work):
    classes = work / "classes"
    classes.mkdir()
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    sources = verify.TESTS / "QuestCompletionRegression.java"
    classpath = os.pathsep.join(str(item) for item in (args.jar, classes, *libraries))
    command = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), str(sources),
    ]
    evidence = {
        "ownedFiles": verify.audit(work), "sourceSha256": verify.sha256(sources),
        "staticOnlySha256": verify.sha256(args.seed),
        "libraries": {path.name: verify.sha256(path) for path in libraries},
    }
    evidence["build"] = verify.run(work, "compile", command)
    test_entries(classes)
    for name, extra in (("completion", []), ("rollback", ["--rollback"])):
        java = [
            verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={work}",
            f"-Djfzr.log.dir={work / 'logs'}", f"-Xlog:class+load=info:file={name}-classes.log:level,tags",
            "-cp", classpath, "org.jfzr.world.quest.QuestCompletionRegression", str(args.resource),
            str(args.seed), str(work), *extra,
        ]
        evidence[name] = verify.run(work, name, java)
    binding, hashes = bind(work, args.jar)
    if binding["sha256"] != args.jar_sha256 or evidence["sourceSha256"] != verify.sha256(sources):
        raise ValueError("Inputs changed while running")
    report = receipt.report(work, args.seed, hashes)
    report["frozenJar"] = binding
    verify.save(work / "quest-completion.json", report)
    evidence["completionSha256"] = verify.sha256(work / "quest-completion.json")
    evidence["jarSha256"] = args.jar_sha256
    evidence["formalAcceptance"] = False
    verify.save(work / "evidence.json", evidence)
    print("unitSha256", evidence["completionSha256"], "jarSha256", binding["sha256"])


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-frozen-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    experiment(args, work)


if __name__ == "__main__":
    main()
