# 【模块职责】在已核对的只读原始弹表及空玩家投影上分别执行 Java 正式解析器与 Python 对照，拒绝部分成功。
# 【上游入口与下游输出】独立测试进程编译单个 JVM 观察器，保留两端统计和哈希，不导出原始记录。
# 【线程模型与不变量】输入封存，临时目录独立，新结果目录不可覆盖；只有完整字段序列一致才可记录前缀对账。
# 【安全修改指南（供人类与轻量 AI 阅读）】静态投影差异、未消费尾部仍保留红灯；不能将前缀一致当作完整战斗验收。
"""Compare independently decoded projectile prefixes. EXIT 3 means the full source agreement is still open."""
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
ARCHIVE = "9009a5e84a0811fed97c1dd72a47187ebefff9a35e42b13a0de19b48d3266763"


def require(value, message):
    if not value:
        raise ValueError(message)


def java(settings, archive):
    lib = settings.server / "app" / "lib"
    test = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/combat/ZenithProjectileArchive.java"
    with tempfile.TemporaryDirectory(dir=settings.output) as folder:
        parts = (Path(folder), settings.classes, lib / "*")
        require(all(os.pathsep not in str(p) for p in parts), "ambiguous classpath")
        cp = os.pathsep.join(map(str, parts))
        command = ["javac", "-J-Xms256m", "-J-Xmx768m", "--release", "21", "-encoding", "UTF-8", "-proc:none"]
        subprocess.run([*command, "-cp", cp, "-d", folder, test], check=True, cwd=folder, timeout=100)
        args = ["java", "-ea", "-Xms256m", "-Xmx768m", "-cp", cp, "org.jfzr.combat.ZenithProjectileArchive"]
        result = subprocess.run([*args, archive], check=True, cwd=folder, timeout=140, stdout=subprocess.PIPE)
    receipt = {}
    for line in result.stdout.decode("ascii").splitlines():
        key, value = line.strip().split("=", 1)
        require(key not in receipt, "duplicate Java result")
        receipt[key] = value if key == "sha256" else int(value)
    return receipt


def run(config):
    validate_static_seed(config.seed, SEED)
    folder = config.resources / "Common/Database/Sdb"
    if not folder.exists():
        folder = config.resources.parent / "kritika_test/resource/Common/Database/Sdb"
    archive = folder / "ProjectileList.db"
    require(digest(archive) == ARCHIVE and not archive.is_symlink(), "different archive")
    config.output.mkdir(mode=0o700, parents=True, exist_ok=False)
    source = java(config, archive)
    pid = source.pop("pid")
    command = [sys.executable, "-I", "-B", config.client / "tools/zenith_projectile_audit.py"]
    args = [*command, "--seed", config.seed, "--folder", folder]
    raw = subprocess.run(args, cwd=config.output, timeout=150, stdout=subprocess.PIPE, check=True)
    report = json.loads(raw.stdout)
    require(source == report["identity"] and pid > 0, "independent projectile fields differ")
    require(digest(archive) == ARCHIVE and digest(config.seed) == SEED, "mutated source")
    stats = report["comparison"]["counts"]
    full = report["opaque"] == 0 and stats.get("agree_on_present_fields", 0) == stats["source_rows"]
    report.update(archive_sha256=ARCHIVE, seed_sha256=SEED, java_pid=pid, prefix_equal=True,
                  gameplay_test=False, strict_exit=0 if full else 3)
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
