# 【模块职责】逐份验证文本普查的 XML 异常是否能由已冻结的真实 SdbImporter 解码和提交。
# 【上游入口与下游输出】读取已知回执与服务包摘要；每次只链接一个经过规范路径、只读权限和 SHA 校验的原件。
# 【线程模型与不变量】独立 JVM 串行用空库，关闭再开复验；不访问玩家数据库，不修改资源，不改变业务规则。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 --help 查看四个路径与两个摘要参数，实机需支持本地只读链接。

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import tempfile
import zipfile

import zenith_quest_frozen as frozen
from zenith_quest_receipt import parse_fields
from zenith_quest_text_xml import EXCEPTIONS
import zenith_quest_verify as verify


TEST = "world/quest/QuestRawXmlImportRegression"
REQUIRED = {
    "data/Database", "data/sdb/SdbImporter", "data/sdb/SdbImporter$RecordScanner",
    "data/sdb/SdbImporter$TableResult",
}


def options():
    parser = argparse.ArgumentParser(description="Isolate parser exceptions in a frozen service.")
    for name in ("resource", "jar", "reference", "work"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("reference-sha256", "jar-sha256"):
        parser.add_argument("--" + name, required=True)
    args = parser.parse_args()
    args.resource = args.resource.resolve(strict=True)
    args.jar = args.jar.resolve(strict=True)
    args.reference = args.reference.resolve(strict=True)
    args.work = args.work.resolve()
    if args.reference.name != "quest-text.json" or verify.sha256(args.reference) != args.reference_sha256:
        parser.error("Need a verified raw text inventory")
    if args.jar.suffix != ".jar" or verify.sha256(args.jar) != args.jar_sha256:
        parser.error("Need a verified service JAR")
    if any(args.work.is_relative_to(root) for root in (args.resource, args.jar.parent, verify.ROOT)):
        parser.error("Choose an isolated work path")
    args.work.mkdir(parents=True, exist_ok=True)
    return args


def manifest(args):
    report = json.loads(args.reference.read_text(encoding="utf-8"))
    if set(report["xml"]["failures"]) != EXCEPTIONS:
        raise ValueError("Unexpected XML exceptions")
    sources = {}
    root = args.resource / "Common/Database"
    for name in sorted(EXCEPTIONS):
        path = root / name
        if path.resolve(strict=True) != path or not path.is_file() or path.stat().st_mode & 0o222:
            raise ValueError("Accept only verified, read-only regular files")
        digest = verify.sha256(path)
        if digest != report["sources"]["xml/" + name]:
            raise ValueError("Unexpected source digest")
        sources[name] = digest
    return sources


def entry(fields):
    expected = {
        "xmlInput", "ok", "line", "column", "tables", "rows", "stamps", "secondRows", "reopened", "errorHex",
    }
    if set(fields) != expected or fields["reopened"] is not True or type(fields["ok"]) is not bool:
        raise ValueError("Invalid reuse evidence")
    for key in ("line", "column", "tables", "rows", "stamps", "secondRows"):
        if type(fields[key]) is not int or fields[key] < 0:
            raise ValueError("Missing or invalid count")
    if fields["secondRows"] != 0:
        raise ValueError("Repeated import wrote extra rows")
    error = fields.pop("errorHex")
    if fields["ok"]:
        if error != "none" or fields["stamps"] != 1 or fields["line"] or fields["column"]:
            raise ValueError("Invalid successful import")
    else:
        if fields["rows"] or fields["stamps"] or fields["tables"]:
            raise ValueError("Incomplete rollback")
        message = bytes.fromhex(error).decode("ascii")
        if not message.startswith("ParseError at [row,col]:"):
            raise ValueError("Review unexpected parser reason")
        fields["technicalError"] = message
    return fields


def results(log):
    rows = {}
    lines = log.read_text(encoding="utf-8").splitlines()
    for line in lines:
        if not line.startswith("xmlInput="):
            continue
        data = entry(parse_fields(line))
        name = data.pop("xmlInput")
        if name in rows:
            raise ValueError("Repeated XML receipt")
        rows[name] = data
    final, = [line for line in lines if line.startswith("xmlCases=")]
    if final != "xmlCases=12 transientDatabases=0 sourceWrites=0" or set(rows) != EXCEPTIONS:
        raise ValueError("Missing test cases")
    return rows


def origins(work, jar, application):
    location = work / "classes"
    root = location / frozen.ROOT
    tests = {p.relative_to(root).as_posix()[:-6]: verify.sha256(p) for p in root.rglob("*.class")}
    if TEST not in tests or any(key.split("$", 1)[0] != TEST for key in tests):
        raise ValueError("Unexpected loose classes")
    loaded = set()
    log = work / "xml-classes.log"
    for line in log.read_text(encoding="utf-8").splitlines():
        before, separator, uri = line.partition(" source: ")
        name = before.rsplit(" ", 1)[-1]
        if not separator or not name.startswith("org.jfzr."):
            continue
        key = name[len("org.jfzr."):].replace(".", "/")
        if "$$Lambda/" in key:
            host = key.split("$$Lambda/", 1)[0]
            outer = host.split("$", 1)[0]
            if not {outer, host} <= loaded or uri != "org.jfzr." + outer.replace("/", "."):
                raise ValueError("Unexpected generated class")
            continue
        origin = frozen.origin(uri)
        if not ((key in tests and origin == location) or (key in application and origin == jar)):
            raise ValueError("Unexpected class source")
        loaded.add(key)
    if TEST not in loaded or not REQUIRED <= loaded:
        raise ValueError("Incomplete XML import class evidence")
    return {
        "classesLogSha256": verify.sha256(log), "test": tests,
        "business": {name: application[name] for name in sorted(loaded & set(application))},
    }


def experiment(args, work, sources, test, libraries):
    classes = work / "classes"
    classes.mkdir()
    classpath = os.pathsep.join(str(item) for item in (args.jar, classes, *libraries))
    build = [
        verify.jdk("javac"), "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8",
        "-proc:none", "-cp", classpath, "-d", str(classes), str(test),
    ]
    execute = [
        verify.jdk("java"), "-Xmx512m", "-Dfile.encoding=UTF-8", "-Duser.language=en", "-Duser.country=US",
        f"-Djava.io.tmpdir={work}", f"-Djfzr.log.dir={work / 'logs'}",
        "-Xlog:class+load=info:file=xml-classes.log:level,tags", "-cp", classpath,
        "org.jfzr." + TEST.replace("/", "."), str(args.resource / "Common/Database"),
        str(work), str(args.jar), *(name + "=" + digest for name, digest in sources.items()),
    ]
    compile_result = verify.run(work, "compile", build)
    execute_result = verify.run(work, "xml", execute)
    if any(work.glob("xml-private-*")):
        raise ValueError("Unexpected residual scratch file")
    return {"compile": compile_result, "execute": execute_result}


def main():
    args = options()
    work = Path(tempfile.mkdtemp(prefix="quest-xml-", dir=args.work))
    print(f"Evidence: {work}", flush=True)
    with zipfile.ZipFile(args.jar) as archive:
        application = frozen.application_entries(archive)
    if any(key.split("$", 1)[0] == TEST for key in application):
        raise ValueError("Service includes probe")
    test = verify.TESTS / "QuestRawXmlImportRegression.java"
    sources = manifest(args)
    libraries = sorted((verify.ROOT / "app/lib").glob("*.jar"))
    hashes = {path: verify.sha256(path) for path in (test, args.jar, args.reference, *libraries)}
    data = {
        "scope": "Twelve original XML candidates, one clean database each; not a full database import.",
        "formalAcceptance": False, "auditFiles": verify.audit(work), "sources": sources,
        "inputs": {path.name: checksum for path, checksum in hashes.items()},
    }
    data.update(experiment(args, work, sources, test, libraries))
    if manifest(args) != sources or any(verify.sha256(path) != checksum for path, checksum in hashes.items()):
        raise ValueError("Changed inputs")
    data["binding"] = origins(work, args.jar, application)
    rows = results(work / "xml.log")
    data["cases"] = rows
    data["imported"] = sum(entry["ok"] for entry in rows.values())
    data["rejected"] = len(rows) - data["imported"]
    data["storedRows"] = sum(entry["rows"] for entry in rows.values())
    output = work / "quest-xml.json"
    verify.save(output, data)
    print("importSha256", verify.sha256(output), "imported", data["imported"], "rejected", data["rejected"])


if __name__ == "__main__":
    main()
