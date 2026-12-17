# 【模块职责】用真实服务端技能目录驱动客户端离线对账，不通过在线账号或真实玩家库构造测试。
# 【上游入口与下游输出】传入两个源码根、编译目录、素材与封存静态种子；生成仅供本地复验的 TSV 和 JSON。
# 【线程模型与不变量】每次使用新进程、隔离临时目录；仅允许静态种子的已核验摘要，归档差异保留退出码 3。
# 【安全修改指南（供人类与轻量 AI 阅读）】重编后核实原版与单机施法；事件过渡、实际动画与职业配平另验。
"""Read the production contact directory and compare three independent static sources.

Exit 3 means the inputs disagree. Use a new output folder; the TSV lists skill
identifiers and must not be committed or redistributed with the game.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from zenith_crest_panel import validate_static_seed, digest


def require(condition, message):
    if not condition:
        raise ValueError("skill observations: " + message)


def projection(args, work):
    source = Path(__file__).resolve().parents[1] / "src" / "test" / "java"
    relative = Path("org/jfzr/combat/ZenithSkillCatalogRegression.java")
    inputs = [work, args.classes, args.server / "server-source/src/main/resources", args.server / "app/lib/*"]
    classpath = os.pathsep.join(str(path) for path in inputs)
    java = ["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8", "-cp", classpath]
    subprocess.run(java + ["-d", work, source / relative], cwd=work, check=True, timeout=120)
    output = args.output / "contacts.tsv"
    command = ["java", "-Xms256m", "-Xmx768m", "-ea", "-cp", classpath,
               "org.jfzr.combat.ZenithSkillCatalogRegression", args.resources, work, output]
    result = subprocess.run(command, cwd=work, check=True, stdout=subprocess.PIPE, timeout=120)
    matches = re.findall(rb"^PASS catalog=(\d+) controls=(\d+) pid=(\d+)\r?$", result.stdout, re.MULTILINE)
    require(len(matches) == 1, "missing export")
    count, cases, process = (int(item) for item in matches[0])
    return count, cases, process, output


def compare(args, output):
    script = args.client / "tools" / "zenith_skill_parity.py"
    command = [sys.executable, "-IB", script, "--resources", args.resources,
               "--static-seed", args.seed, "--observed", output]
    audit = subprocess.run(command, cwd=args.output, stdout=subprocess.PIPE, timeout=120)
    require(audit.returncode in (0, 3), "client verifier failed")
    summary = json.loads(audit.stdout)
    matched = summary["matching_default_fields_and_actions"]
    require(matched == (audit.returncode == 0), "strict status")
    require(summary["java_directory_digest"] == digest(output), "directory fingerprint")
    return summary, audit.returncode


def run(args):
    validate_static_seed(args.seed, args.sha256)
    require((args.classes / "org/jfzr/combat/SkillCast.class").is_file(), "compile the server first")
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="skill-check-", dir=args.output) as directory:
        count, cases, pid, observed = projection(args, Path(directory))
    summary, code = compare(args, observed)
    validate_static_seed(args.seed, args.sha256)
    require(summary["java_contacts"] == count, "wrong projection")
    summary.update({"java_controls": cases, "java_pid": pid, "strict_exit": code})
    encoded = json.dumps(summary, indent=2, sort_keys=True) + "\n"
    with (args.output / "summary.json").open("x", encoding="utf-8", newline="\n") as output:
        output.write(encoded)
    print(encoded, end="")
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "classes", "client", "resources", "seed", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    for field in ("server", "classes", "client", "resources", "seed", "output"):
        setattr(args, field, getattr(args, field).absolute())
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
