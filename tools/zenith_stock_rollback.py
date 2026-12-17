"""【模块职责】从原始三阶段清单、独立双向脚本与时钟样本重算原件保护和回滚结论。
【上游入口与下游输出】十锁提供已冻结的私有证据根与客户端；只读相对路径、字节数和摘要，不访问游戏。
【线程模型与不变量】每轮独立进程，安装必须且只能新增核准内容，回滚必须恢复全部文件，超时拒绝。
【安全修改指南（供人类与轻量 AI 阅读）】保留本地 22 项整体锚点和负对照；独立演练回执不能冒充真值。
"""
import hashlib
import json
from pathlib import PurePosixPath
import re
import unicodedata

# 业主给出的 22 项基线，统一为 bin32/ 下的真实文件名、长度、十六进制小写摘要后整体绑定。
STOCK_SHA = "d4c6705478e3b1f4a6aca19bec0762130c10d7aac6ceded699da9550b9b75266"
PLAYER = "kritika_test/ser/data/jfzr.db"
SCRIPTS = ("ONE_CLICK_INSTALL_WIN11.ps1", "ONE_CLICK_ROLLBACK_WIN11.ps1", "zenith-rehearsal.ps1")
DEVICES = re.compile(r"(con|prn|aux|nul|conin\$|conout\$|com[1-9¹²³]|lpt[1-9¹²³])", re.I)
HASH = re.compile("[0-9a-f]{64}")
MAX_NS = 1_000_000_000


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def seal(files):
    text = json.dumps(files, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(text.encode()).hexdigest()


def relative(name):
    require(name == unicodedata.normalize("NFC", name), "noncanonical path")
    for part in name.split("/"):
        require(part and not part.endswith((" ", ".")), "invalid component")
        require(not any(ord(c) < 32 or c in '<>:"\\|?*~' for c in part), "invalid filename")
        require(not DEVICES.fullmatch(part.split(".")[0].rstrip()), "reserved filename")
    return name.casefold()


def load_manifest(path):
    """逐行读取 sha256 TAB 十进制字节数 TAB 相对路径 LF，拒绝同名、大小写冲突及父路径文件。"""
    files = {}
    names = set()
    with path.open("rb") as raw:
        for line in raw:
            require(line.endswith(b"\n") and len(line) <= 4096, "manifest line")
            value, size, name = line[:-1].decode("utf-8").split("\t")
            require(HASH.fullmatch(value), "digest")
            require(re.fullmatch("0|[1-9][0-9]{0,17}", size), "size")
            key = relative(name)
            require(key not in names, "duplicate member")
            names.add(key)
            files[name] = {"size": int(size), "sha256": value}
    require(files, "empty manifest")
    for key in names:
        require(not any(str(parent) in names for parent in PurePosixPath(key).parents), "non-directory parent")
    return files


def actual_stock(before):
    binary = {k: v for k, v in before.items() if k.casefold().startswith("bin32/")}
    require(len(binary) == 22 and seal(binary) == STOCK_SHA, "original 22 are not the pinned set")
    require(PLAYER in before and before[PLAYER]["size"] > 0, "missing save observation")
    resources = [v for k, v in before.items() if k.startswith("Resource/")]
    require(any(item["size"] > 0 for item in resources), "no original resources")
    return len(resources)


def unchanged(before, installed, restored, payload):
    require(payload and all(k.startswith("ZenithTools/") for k in payload), "unapproved destination")
    require(all(v["size"] > 0 for v in payload.values()), "empty payload entry")
    require(not any(name.casefold().split("/")[0] == "zenithtools" for name in before), "occupied destination")
    require(before | payload == installed, "install differs from independent manifest")
    require(before == restored, "rollback residue or drift")


def clock(observation, seen):
    require(set(observation) == {"install_pid", "rollback_pid", "start_ns", "verified_ns"}, "trial fields")
    require(all(type(value) is int and value > 0 for value in observation.values()), "noninteger measurement")
    pair = {observation["install_pid"], observation["rollback_pid"]}
    require(len(pair) == 2 and not (pair & seen), "duplicate measurement")
    seen.update(pair)
    interval = observation["verified_ns"] - observation["start_ns"]
    require(0 < interval < MAX_NS, "rollback timeout")
    return interval


def proof_path(context, filename):
    evidence, _, proof, digest = context
    key = "rollback/" + filename
    path = evidence / key
    require(path.resolve(strict=True) == path and path.is_file(), "proof location")
    require(digest(path) == proof[key], "proof identity")
    return path


def verify_sources(context, reports):
    _, client, _, digest = context
    scripts = client / "tools/zenith_install_tests"
    require(set(reports) == set(SCRIPTS), "entry set")
    for name in SCRIPTS:
        require(reports[name] == digest(scripts / name), "entry mismatch")


def approval_limits(payload):
    require(0 < len(payload) <= 256, "unsupported file count")
    total = 0
    for name, record in payload.items():
        leaf = name.split("/")[-1]
        require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,93}", leaf), "unsupported file name")
        size = record["size"]
        require(type(size) is int and size > 0, "empty file")
        total += size
    require(total <= 16 * 1024 * 1024, "tool package too large")


def approved_members(context, payload):
    approval_limits(payload)
    _, client, _, digest = context
    for name, expected in payload.items():
        require(re.fullmatch(r"ZenithTools/(tools|config)/[A-Za-z0-9._-]+[.](py|json|lua|txt)", name),
                "the reviewed tool plan does not authorize this path")
        path = client / name.split("/", 1)[1]
        require(path.resolve(strict=True) == path and path.is_file(), "not a frozen input")
        require(path.stat().st_size == expected["size"], "size mismatch")
        require(digest(path) == expected["sha256"], "not the approved file")


def check_trial(context, trial, before, payload, seen):
    start = load_manifest(proof_path(context, trial + "-before.tsv"))
    require(start == before, "inconsistent original inventory")
    installed = load_manifest(proof_path(context, trial + "-installed.tsv"))
    restored = load_manifest(proof_path(context, trial + "-after.tsv"))
    unchanged(start, installed, restored, payload)
    trace = load_json(proof_path(context, trial + "-clock.json"))
    return clock(trace, seen)


def unique(items):
    require(len(dict(items)) == len(items), "duplicate JSON member")
    return dict(items)


def load_json(path):
    return json.loads(path.read_bytes(), object_pairs_hook=unique)


def verify(data, context):
    require(context is not None, "missing independent observations")
    require(set(data) == {"format", "source_type", "scripts", "system", "shell", "clock"}, "report layout")
    require(data["format"] == "p14-local-rollback-v1", "format")
    require(data["source_type"] == "owner-offline-copy", "synthetic data")
    require(data["system"] == "Windows 11" and data["shell"] == "5.1", "native test pending")
    require(data["clock"] == "monotonic-process-to-full-verification", "clock boundary")
    verify_sources(context, data["scripts"])
    before = load_manifest(proof_path(context, "owner-before.tsv"))
    total = actual_stock(before)
    payload = load_manifest(proof_path(context, "approved.tsv"))
    require(before == load_manifest(proof_path(context, "owner-after.tsv")), "original file changed")
    approved_members(context, payload)
    seen = set()
    values = [check_trial(context, str(i), before, payload, seen) for i in range(1, 4)]
    return dict(files=len(before), resources=total, installed=len(payload), rollback_ns=values)
