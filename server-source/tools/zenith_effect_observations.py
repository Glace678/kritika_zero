# 【模块职责】核对原始 Buff、属性增量全表的 Java/Python 结构摘要及 XML 与空玩家静态投影差异。
# 【上游入口与下游输出】独立编译记录检查器，验证校验和后生成只含计数和摘要的报告。
# 【线程模型与不变量】每次输出到新目录，有限内存、只读输入；对账差异保留 EXIT 3。
# 【安全修改指南（供人类与轻量 AI 阅读）】结构过关不等于线上全效果已接入，不得隐藏版本差异或缺引用。
"""Cross-check native effect layouts. EXIT 3 means strict agreement remains unresolved."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from zenith_crest_panel import digest, validate_static_seed

SEED = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a"
SOURCES = {
    "BuffList": "75deb44e472150f8369a35bbecc602dc463398659598bb5ba9d1fbcdf7564cb1",
    "StatusDeltaInfo": "3407a44ed4720b724b408d23b0156651d2606d14951872e6f103923497b1235c",
}


def require(value, message):
    if not value:
        raise ValueError(message)


def java(settings, archive):
    lib = settings.server / "app" / "lib"
    test = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/combat/ZenithEffectArchive.java"
    with tempfile.TemporaryDirectory(dir=settings.output) as folder:
        parts = (Path(folder), settings.classes, lib / "*")
        require(all(os.pathsep not in str(p) for p in parts), "ambiguous classpath")
        cp = os.pathsep.join(map(str, parts))
        command = ["javac", "-J-Xms256m", "-J-Xmx768m", "--release", "21", "-encoding", "UTF-8", "-proc:none"]
        subprocess.run([*command, "-cp", cp, "-d", folder, test], check=True, cwd=folder, timeout=100)
        args = ["java", "-ea", "-Xms256m", "-Xmx768m", "-cp", cp, "org.jfzr.combat.ZenithEffectArchive"]
        result = subprocess.run([*args, archive], check=True, cwd=folder, timeout=140, stdout=subprocess.PIPE)
    receipt = {table: {} for table in SOURCES}
    for line in result.stdout.decode("ascii").splitlines():
        key, value = line.strip().split("=", 1)
        if key == "pid":
            require(key not in receipt, "duplicate Java identity")
            receipt[key] = int(value)
        else:
            table, field = key.split(".")
            require(table in SOURCES and field not in receipt[table], "duplicate result")
            receipt[table][field] = value if field == "sha256" else int(value)
    return receipt


def validate_sources(folder, seed):
    for name, expected in SOURCES.items():
        path = folder / (name + ".db")
        require(path.resolve() == path and digest(path) == expected, "different static effect archive")
    require(digest(seed) == SEED, "different static database")


def run(config):
    validate_static_seed(config.seed, SEED)
    folder = config.resources / "Common/Database/Sdb"
    if not folder.exists():
        folder = config.resources.parent / "kritika_test/resource/Common/Database/Sdb"
    validate_sources(folder, config.seed)
    config.output.mkdir(mode=0o700, parents=True, exist_ok=False)
    source = java(config, folder)
    pid = source.pop("pid")
    controls = {name: source[name].pop("controls") for name in SOURCES}
    command = [sys.executable, "-I", "-B", config.client / "tools/zenith_effect_audit.py"]
    args = [*command, "--seed", config.seed, "--folder", folder, "--base", config.resources / "Common/Database"]
    raw = subprocess.run(args, cwd=config.output, timeout=150, stdout=subprocess.PIPE, check=True)
    report = json.loads(raw.stdout)
    require(source == report["identity"] and pid > 0, "independent effect fields differ")
    validate_sources(folder, config.seed)
    reviews = [*report["xml"].values(), *report["projection"].values()]
    aligned = all(r["rows"] == r["categories"].get("equal_compared") and not r["unpaired_native"] for r in reviews)
    full = aligned and not report["links"]["missing_distinct"]
    require(all(controls[key] == 3 * source[key]["rows"] for key in SOURCES), "local controls")
    report.update(binary_sha256=SOURCES, seed_sha256=SEED, java_pid=pid, decoded_fields_equal=True,
                  rejected_local_controls=controls, gameplay_test=False, strict_exit=0 if full else 3)
    text = json.dumps(report, sort_keys=True, indent=2) + "\n"
    with (config.output / "summary.json").open("x", encoding="utf-8", newline="\n") as file:
        file.write(text)
    print(text, end="")
    return report["strict_exit"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("classes", "server", "client", "seed", "resources", "output"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    for name, path in vars(args).items():
        setattr(args, name, path.resolve(strict=name != "output"))
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
