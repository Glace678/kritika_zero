# 【模块职责】分别标记实际被测包、同目录现有源码及验证器；不把新源码误标成旧包的编译来源。
# 【上游入口与下游输出】关卡冷验与房间测试共用，输出可追溯的类摘要、测试源码摘要、实际命令版本。
# 【线程模型与不变量】逐文件读取，无外网、无登录、无写库；名称均为相对路径，不泄露机器目录。
# 【安全修改指南（供人类与轻量 AI 阅读）】调查包与源码差异时另做冷编译逐类比较，不能凭文件名判断同版。
from hashlib import sha256
import json
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "server-source/src/main/java"
TEST = ROOT / "server-source/src/test/java/org/jfzr/world/stage"
PREFIX = "org/jfzr/"
SCOPE = {
    "protocol/SdbSectorReader", "protocol/WaveSpawner", "protocol/WarpGateTable",
    "protocol/StageCombatState", "game/MonsterLootSync", "game/StageBusinessFrames",
    "game/StageSegmentSynthesizer", "data/dao/StageInfoDao", "session/StageRoom",
    "session/Session", "balance/RunMetrics", "handler/GameHandler", "combat/ChaosTower",
    "combat/NpcCombatStatsResolver", "combat/ToughnessCatalog", "combat/ToughnessEngine",
}


def digest(raw):
    return sha256(raw).hexdigest()


def relative(paths):
    return {path.relative_to(ROOT).as_posix(): digest(path.read_bytes()) for path in sorted(paths)}


def keyset(rows):
    raw = json.dumps(rows, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return digest(raw.encode("utf-8"))


def tests():
    return relative([*TEST.glob("*.java"), *(ROOT / "tools").glob("zenith_stages*.py"),
                     ROOT / "tools/zenith_records.py"])


def bind(jar, tools):
    if tools != tests():
        raise ValueError("Stage verifier changed during the test run")
    files = {}
    selected = set()
    with ZipFile(jar) as package:
        for name in sorted(package.namelist()):
            if not name.startswith(PREFIX) or not name.endswith(".class"):
                continue
            group = name[len(PREFIX):-6].partition("$")[0]
            if group not in SCOPE and not group.startswith("world/stage/"):
                continue
            if name in files or ".." in group or "\\" in group or group.startswith("/"):
                raise ValueError("Invalid class identity in stage package")
            files[name] = digest(package.read(name))
            source = SOURCE / PREFIX / (group + ".java")
            if source.is_file():
                selected.add(source)
    if not files:
        raise ValueError("Missing stage classes")
    workspace = relative(selected)
    return dict(tested_jar_sha256=digest(jar.read_bytes()), tested_classes=files,
                tested_classes_sha256=keyset(files), verifier_sources=tools, verifier_sha256=keyset(tools),
                workspace_sources_at_report=workspace, workspace_sha256=keyset(workspace),
                workspace_binding="current_source_only_not_a_compilation_claim")
