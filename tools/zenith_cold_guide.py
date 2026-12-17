"""【模块职责】从双仓源树重新检查核心导航头、领域入口、回归定位和两份跨仓维护手册。
【上游入口与下游输出】GV-05 接收两棵固定源码和变更索引，返回逐仓覆盖范围、字节摘要与领域数。
【线程模型与不变量】固定顺序只读。生产目录无条件纳入；额外纳入本轮变更源码。路径必须字节匹配。
【安全修改指南（供人类与轻量 AI 阅读）】移交新领域时同步修改两仓 SOP、目标文件和 test_zenith_guide.py。
"""
from collections import defaultdict
from hashlib import sha256
import re

from zenith_cold_audit import same
from zenith_cold_inputs import digest, require
from zenith_stock_rollback import relative


GUIDE = "docs/ARCHITECTURE_FOR_HUMANS_AND_JUNIOR_AI.md"
DOMAINS = (
    "gateway", "world.town", "world.stage", "combat.engine", "pvp.arena", "character.inventory",
    "economy.market", "social.community", "progression", "balance.design", "fairplay.authority", "admin.console",
)
PANELS = (
    "归档与地图", "预加载", "本地化", "角色与预览", "光学",
    "物理、动作与特效", "镜头与提示", "声音", "桌面、手柄与触控", "启动和管理",
)
ANCHORS = (
    "### 操作如何到达玩家", "### 两端同时改时", "### 冷编、复查与交付是三件事", "### 排障速查表",
)
CODE = re.compile(r"`([^`\n]+)`")
HEADING = re.compile(r'^\s*(?:#|//|/?\*+|<!--|""")?\s*【([^】]+)】(.+)$')


def chinese(text):
    return len(re.findall(r"[\u4e00-\u9fff]", text))


def header(lines, names):
    found = []
    notes = set()
    for line in lines[:25]:
        match = HEADING.fullmatch(line)
        if not match:
            continue
        label, body = match.groups()
        label = label.split("（", 1)[0]
        if label not in names:
            continue
        require(len(body.strip()) >= 8 and chinese(body) > 0, "empty or untranslated direction")
        found.append(label)
        notes.add(body.strip())
    require(tuple(found) == names and len(notes) == len(names), "missing, shared or unordered header")


def file_digest(root, name):
    relative(name)
    path = root / name
    require(path.resolve(strict=True) == path and path.is_file(), "unverified source")
    return digest(path)


def census(root, index):
    from zenith_interlock_inputs import HEADER, core_scan
    files = index["files"]
    require(GUIDE in files and same(index["count"], len(files)), "incomplete source index")
    for name, expected in files.items():
        require(file_digest(root, name) == expected, "modified since freeze: " + name)
    coverage = core_scan(root, files)
    require(not coverage["missing_headers"], "missing directions")
    record = sha256()
    for name in coverage["core"]:
        try:
            lines = (root / name).read_text(encoding="utf-8-sig").splitlines()
            header(lines, HEADER)
            record.update(name.encode("utf-8") + b"\0" + bytes.fromhex(file_digest(root, name)))
        except ValueError as error:
            raise ValueError(name + ": " + str(error)) from error
    return {
        "guide": files[GUIDE], "core": len(coverage["core"]),
        "indexed": len(files), "sha256": record.hexdigest(),
    }


def workflow(line):
    parts = [cell.strip() for cell in line.strip("|").split("|")]
    require(len(parts) == 3 and chinese(parts[1]) >= 10 and chinese(parts[2]) >= 10, "incomplete instructions")
    return parts


def navigation(text):
    lines = text.splitlines()
    require(all(lines.count(label) == 1 for label in ANCHORS), "missing or repeated guide section")
    require("→" in text and "git diff --check" in text and "--require-probes" in text, "no recovery steps")
    service = [workflow(line) for line in lines if re.match(r"^\| \d{2} ", line)]
    client = [workflow(line) for line in lines if line.startswith("| ") and "：" in line.split("|")[1]]
    expected = [f"{i:02} `{name}`" for i, name in enumerate(DOMAINS, 1)]
    require([parts[0] for parts in service] == expected, "business domains")
    require(tuple(parts[0].split("：")[0] for parts in client) == PANELS, "client areas")
    return service, client


def index_paths(root, pattern):
    lookup = defaultdict(list)
    for path in root.rglob(pattern):
        if ".git" not in path.parts and path.is_file():
            lookup[path.name].append(path)
    return lookup


def java_entry(root, classes, key):
    if key.endswith(".py"):
        return file_digest(root, key)
    if key == "buildRoutes":
        key = "handler/GameHandler.buildRoutes"
    target, _, method = key.partition(".")
    group = classes[target.split("/")[-1] + ".java"]
    require(len(group) == 1 and group[0].as_posix().endswith("/" + target + ".java"), "Java target: " + key)
    source = group[0]
    if method:
        require(method + "(" in source.read_text(encoding="utf-8"), "method: " + method)
    return file_digest(root, source.relative_to(root).as_posix())


def business_entries(root, sections):
    classes = index_paths(root, "*.java")
    total = 0
    for _, action, check in sections:
        require(CODE.search(action) and CODE.search(check), "missing production or test reference")
        for key in CODE.findall(action + " " + check):
            java_entry(root, classes, key)
            total += 1
    return total


def client_entry(root, lookup, key):
    if "/" in key:
        name = key.rstrip("/")
        relative(name)
        path = root / name
        require(path.resolve(strict=True) == path, "indirect client member")
        if key.endswith("/"):
            require(path.is_dir() and any(child.is_file() for child in path.rglob("*")), "empty client package")
            return
    else:
        require(len(lookup[key]) == 1, "client module: " + key)
        name = lookup[key][0].relative_to(root).as_posix()
    file_digest(root, name)


def client_entries(root, sections):
    lookup = index_paths(root, "*")
    total = 0
    for area, action, symptom in sections:
        require("/" in area and CODE.search(area), "missing client path")
        for key in CODE.findall(" ".join([area, action, symptom])):
            if "/" in key or "." in key:
                client_entry(root, lookup, key)
                total += 1
    return total


def checked_guides(roots, freeze):
    require(set(roots) == set(freeze) == {"server", "client"}, "need both projects")
    counts = {side: census(root, freeze[side]) for side, root in roots.items()}
    rows = {}
    for side, root in roots.items():
        rows[side] = navigation((root / GUIDE).read_text(encoding="utf-8"))
    require(same(rows["server"], rows["client"]), "stale advice in other project")
    business, client = rows["server"]
    return {
        "coverage": counts, "business_domains": len(business), "client_areas": len(client),
        "java_links": business_entries(roots["server"], business),
        "client_links": client_entries(roots["client"], client),
    }
