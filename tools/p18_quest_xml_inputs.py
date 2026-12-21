#!/usr/bin/env python3
"""【模块职责】仅从指定的原版明文运行包准备 QuestList 和 Quest/ 的 22 份 XML。
【上游入口与下游输出】从独立提供的归档摘要开始，产生新私有目录及逐文件证据。
【线程模型与不变量】单线程流读；不提取其他成员，不访问游戏封包、凭据或玩家存档。
【安全修改指南】新版本须核实清单后明确扩展可读集合，不将镜像的未启用文件算作可接取任务。
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import tarfile
import tempfile

import zstandard

BASE = "Resource/Common/Database/"
FILES = (
    "CN_Quest",
    "Ep01QuestItem",
    "Ep02QuestItem",
    "Ep03QuestItem",
    "Ep04QuestItem",
    "Event_QuestItem",
    "Event_Quest_CN",
    "JP_Quest",
    "ProductionQuest",
    "ProductionQuestItem",
    "Quest",
    "QuestItem",
    "QuestRewardUniqueEquipment",
    "Quest_Avatar",
    "Quest_CN",
    "Quest_Force",
    "Quest_Guide",
    "Quest_Guide_CN",
    "Quest_Limit",
    "Quest_Mentoring_CN",
    "RaceQuestItem",
    "RegionQuestItem",
)
WANT = {"QuestList.xml"} | {"Quest/" + name + ".xml" for name in FILES}
LIMIT = 16 * 1024 * 1024


def file_sha(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def store_member(archive, member, target, files):
    name = member.name.removeprefix(BASE)
    if name not in WANT:
        return
    if name in files or not member.isfile() or not 0 < member.size <= LIMIT:
        raise ValueError("unexpected quest entry: " + name)
    data = archive.extractfile(member).read(member.size + 1)
    if len(data) != member.size or b"<!DOCTYPE" in data.upper().replace(b"\x00", b""):
        raise ValueError("not a standalone, complete quest XML: " + name)
    (target / name).write_bytes(data)
    files[name] = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def extract(source, target):
    files = {}
    logical = 0
    with (
        source.open("rb") as data,
        zstandard.ZstdDecompressor().stream_reader(data) as stream,
        tarfile.open(fileobj=stream, mode="r|") as archive,
    ):
        for member in archive:
            logical += max(member.size + 512, 512)
            if logical > 1024**3:
                raise ValueError("expected a small loose-resource archive")
            if member.name.startswith(BASE):
                store_member(archive, member, target, files)
    if set(files) != WANT:
        raise ValueError("missing quest members: " + ", ".join(sorted(WANT - files.keys())))
    return files


def prepare(source, digest, out):
    if not re.fullmatch("[a-f0-9]{64}", digest):
        raise ValueError("expected an independently supplied archive SHA-256")
    if not source.is_file() or source.is_symlink() or source.stat().st_size > 64 * 1024**2:
        raise ValueError("not a small direct input file")
    if file_sha(source) != digest or out.exists() or out.is_symlink():
        raise ValueError("incorrect input digest or output already exists")
    with tempfile.TemporaryDirectory(dir=out.parent) as staging:
        root = Path(staging) / "result"
        (root / "Database" / "Quest").mkdir(parents=True)
        files = extract(source, root / "Database")
        lines = [f"{k}\t{files[k]['bytes']}\t{files[k]['sha256']}\n" for k in sorted(files)]
        fingerprint = hashlib.sha256("".join(lines).encode("utf8")).hexdigest()
        report = {"input_sha256": digest, "xml_fingerprint": fingerprint, "files": files}
        (root / "P18_QUEST_SOURCE.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf8")
        root.rename(out)
        return {
            "xml_fingerprint": fingerprint,
            "files": len(files),
            "bytes": sum(x["bytes"] for x in files.values()),
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--archive", type=Path, required=True)
    parser.add_argument("--expect-archive-sha256", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(prepare(args.archive, args.expect_archive_sha256, args.output)))


if __name__ == "__main__":
    main()
