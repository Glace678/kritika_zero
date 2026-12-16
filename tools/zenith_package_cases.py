# 【模块职责】抽取三个经原始规则校验的礼包用例并执行独立回归。
# 【上游入口与下游输出】用显式本地原表、编译结果和专用输出目录生成六份临时子树及运行日志。
# 【线程模型与不变量】串行冷进程；只创建新的输出树和合成库，绝不写原规则。
# 【安全修改指南（供人类与轻量 AI 阅读）】不提交提取出的 XML；更换原表须重新验证版本与 SHA。
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


INPUTS = (
    ("Item/Consume_Cont_CN.xml", "Apple::ItemInfo", "item",
     "71cc08d8e261d3df7dc35fb8d1d0752a746676874ef1f85c1380d7ec281b16f5"),
    ("Item/ItemPackageInfo_Cont_CN.xml", "Apple::Sdb::ItemPackageInfo", "rule",
     "b06aaf4620f73d91e0e695d8cbe427c5a225ddae3c57c2c19a0d1c39cbb5e3ad"),
    ("GeneralInfo_CN.xml", "", "",
     "388699b942472d00bb70eaac1642e60a4714e160ce301a46943daa8a644a627d"),
)
ITEMS = {
    "BindSelectBox_Bg": "direct",
    "CN_Box_GuildSiege1_Shoulder_S_Bind": "choice",
    "Box_DailyMission_ExtraEntrance": "expiry",
}


def local_path(path):
    path = path.absolute()
    if ".." in path.parts or any(part.is_symlink() for part in (path, *path.parents)):
        raise ValueError("Use explicit local paths without symbolic links or traversal")
    return path


def extract(database):
    fragments = {}
    for name, kind, suffix, digest in INPUTS:
        path = local_path(database / name)
        if not path.is_file() or path.stat().st_size > 6_000_000:
            raise ValueError("Missing or outsized source: " + name)
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError("Unverified source SHA-256: " + name)
        tree = ET.fromstring(data)
        if not kind:
            limit = tree.find(".//MaxOpenItemPackageStackCount")
            if limit is None or limit.get("value") != "10":
                raise ValueError("Unknown open limit")
            continue
        for item in tree.iter("item"):
            ident = item.find("Id")
            key = None if ident is None else ident.get("value")
            if item.get("type") != kind or key not in ITEMS:
                continue
            filename = f"{ITEMS[key]}-{suffix}.xml"
            if filename in fragments:
                raise ValueError("Duplicate canonical rule: " + filename)
            fragments[filename] = ET.tostring(item, encoding="utf-8")
    if len(fragments) != 6:
        raise ValueError("Incomplete canonical rule set")
    return fragments


def replay(out, classpath):
    for number in range(1, 4):
        db = out / f"run-{number}.sqlite"
        args = [
            "java", "-Xms64m", "-Xmx512m", "-XX:ActiveProcessorCount=1",
            "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={out}",
            f"-Djfzr.log.dir={out}", "-cp", classpath, "ConsumableSelectionReceipt", str(db), str(out),
        ]
        env = os.environ.copy()
        env.pop("JAVA_TOOL_OPTIONS", None)
        with (out / f"run-{number}.log").open("x", encoding="utf-8") as stream:
            subprocess.run(args, check=True, env=env, cwd=out, stdout=stream, stderr=subprocess.STDOUT)
        log = (out / f"run-{number}.log").read_text(encoding="utf-8")
        if sum(line.startswith("PASS ") for line in log.splitlines()) != 9:
            raise ValueError(f"Incomplete replay {number}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database-xml-root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--classpath", required=True,
                        help="Absolute compiled tests, production classes/JAR and libs")
    args = parser.parse_args()
    database = local_path(args.database_xml_root)
    out = local_path(args.out)
    if database.parts[-2:] != ("Common", "Database") or out.is_relative_to(database.parent.parent):
        raise ValueError("Use Common/Database as source and an unrelated new output directory")
    if not all(Path(entry).is_absolute() for entry in args.classpath.split(os.pathsep)):
        raise ValueError("Use absolute classpath entries")
    fragments = extract(database)
    out.mkdir(mode=0o700)
    for name, payload in fragments.items():
        with (out / name).open("xb") as stream:
            stream.write(payload)
    replay(out, args.classpath)
    hashes = {name: hashlib.sha256(data).hexdigest() for name, data in fragments.items()}
    print(json.dumps(hashes, sort_keys=True))


if __name__ == "__main__":
    main()
