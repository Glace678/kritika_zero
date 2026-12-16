# 【模块职责】把源压缩包的所有普通成员与本地只读静态库、三轮字段回执和多语言名称表逐一绑定。
# 【上游入口与下游输出】需要独立提供原包 SHA-256、静态目录和三轮结果目录。只输出计数及摘要，不解包到磁盘。
# 【线程模型与不变量】单向流式读取；不接受同名项、链接、额外目录、缺件或未经声明的数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】归档成员一致不代表所有业务键有效；不得用自身即时摘要充当外部基准。

import argparse
import hashlib
import json
from pathlib import Path
import tarfile

from zenith_sdb_gate import need, safe_output, sha
from zenith_sdb_language import FILES, audit
from zenith_sdb_verify_repeats import verified_runs


BASE = "kritika_test/"
DATABASE = BASE + "resource/Common/Database/"
LIMIT = 1024 * 1024 * 1024
BLOCK = 256 * 1024


class LimitedStream:
    def __init__(self, reader, limit):
        self.source = reader
        self.left = limit

    def read(self, size):
        need(0 <= size <= BLOCK, "Unbounded archive read")
        data = self.source.read(size)
        self.left -= len(data)
        need(self.left >= 0, "Archive expansion exceeds the allowed size")
        return data


def digest_member(member, source):
    need(0 < member.size <= LIMIT // 2, "Archive member size invalid")
    remaining = member.size
    result = hashlib.sha256()
    while remaining:
        data = source.read(min(BLOCK, remaining))
        need(data and len(data) <= remaining, "Short archive member")
        result.update(data)
        remaining -= len(data)
    need(not source.read(1), "Member size mismatch")
    return member.size, result.hexdigest()


def members(reader, expected):
    files = {}
    seen_folder = False
    with tarfile.open(mode="r|", fileobj=reader, bufsize=10240) as source:
        for node in source:
            if node.isdir():
                need(not seen_folder and node.name == DATABASE + "Sdb" and not node.size,
                     "Unexpected directory record")
                seen_folder = True
                continue
            need(node.type in (tarfile.REGTYPE, tarfile.AREGTYPE) and not node.sparse, "Expected regular file")
            need(node.name in expected and node.name not in files, "Extra or duplicate archive file")
            stream = source.extractfile(node)
            need(stream is not None, "Unreadable archive member")
            with stream:
                files[node.name] = digest_member(node, stream)
    need(files.keys() == expected, "Missing archive member")
    return files


def compressed_files(path, fingerprint, expected):
    import zstandard
    need(path.is_file() and not path.is_symlink(), "Invalid static package")
    need(len(fingerprint) == 64 and all(c in "0123456789abcdef" for c in fingerprint), "Bad expected SHA")
    need(0 < path.stat().st_size < LIMIT, "Static package size")
    need(sha(path) == fingerprint, "Compressed SHA-256 mismatch")
    decoder = zstandard.ZstdDecompressor(max_window_size=32 << 20)
    with path.open("rb") as source, decoder.stream_reader(source, read_across_frames=True) as stream:
        bounded = LimitedStream(stream, LIMIT)
        result = members(bounded, expected)
        while block := bounded.read(BLOCK):
            need(not any(block), "Additional data after tar stream")
    need(sha(path) == fingerprint, "Compressed data changed during scan")
    return result


def checked_files(root, schemas, scans, files):
    need(scans.keys() == schemas.keys(), "Inventory and scan membership differ")
    loaded = 0
    for name, checks in schemas.items():
        size, digest = files[DATABASE + name]
        path = root / name
        need(path.is_file() and not path.is_symlink(), "Direct SDB input required")
        record = scans[name]
        need(size == checks["bytes"] == path.stat().st_size == record["source_file_bytes"],
             "Static file size differs")
        need(digest == checks["sha256"] == sha(path) == record["sha256"], "SDB content differs")
        loaded += size
    return loaded


def inventory(directory):
    path = directory / "inventory.json"
    data = json.loads(path.read_bytes())
    need(data["authority"] == "local_static_directory", "Wrong inventory authority")
    schemas = data["schemas"]
    need(len(schemas) == 138 and "Preload.db" in schemas, "Expected 138 static databases")
    for name in schemas:
        if name == "Preload.db":
            continue
        stem = name.removeprefix("Sdb/").removesuffix(".db")
        need(name == "Sdb/" + stem + ".db" and stem.isascii() and stem.isidentifier(), "Unknown SDB path")
    return schemas


def check_roots(root):
    need(tuple(root.parts[-3:]) == ("resource", "Common", "Database"), "Expected static source suffix")
    need(root.parents[2].name == "kritika_test", "Wrong localized root")
    for part in (root / "Sdb", root, root.parent, root.parents[1], root.parents[2]):
        need(part.is_dir() and not part.is_symlink(), "Indirect static source root")
    return root.parents[2]


def combine(data, languages, size, fingerprint, records):
    rows = sum(row["rows"] for row in languages.values())
    empty = sum(row["empty"] for row in languages.values())
    count = sum(row["tables"] for row in languages.values())
    return dict(archive_membership_proven=True, archive_sha256=fingerprint, member_count=len(records),
                regular_bytes=sum(v[0] for v in records.values()), static_bytes=size,
                sdb_files=data["files_read"], sdb_tables=data["tables_read"], sdb_rows=data["rows"],
                sdb_key_coverage=data["key_coverage"], command_roundtrip=data["command_roundtrip"],
                language_files=len(languages), language_tables=count, language_rows=rows, languages=languages,
                total_rows=data["rows"] + rows, total_tables=data["tables_read"] + count,
                total_empty_tables=empty + len(data["empty_tables"]),
                scope="Archived SQLite files and typed SQL round trips. Non-hash tables counted separately.",
                formal_acceptance=data["formal_acceptance"] and not data["key_coverage"]["pending_by_table"])


def check(args):
    local = check_roots(args.static_root)
    safe_output(local, args.output)
    schemas = inventory(args.runs)
    data, scans = verified_runs(args.runs)
    expected = {DATABASE + key for key in schemas} | {BASE + name for name in FILES}
    files = compressed_files(args.archive, args.archive_sha256, expected)
    size = checked_files(args.static_root, schemas, data["files"], files)
    auxiliary = {}
    for name in sorted(FILES):
        length, digest = files[BASE + name]
        path = local / name
        need(path.stat().st_size == length, "Language index length mismatch")
        auxiliary[name] = audit(path, digest)
    result = combine(data, auxiliary, size, args.archive_sha256, files)
    result["runs"] = [perf["sha256"] for _, perf in scans]
    result["checks"] = {name: sha(Path(__file__).with_name(name)) for name in
                        ("zenith_sdb_archive.py", "zenith_sdb_language.py", "zenith_sdb_verify_repeats.py")}
    return result


def main():
    cli = argparse.ArgumentParser(description="Read-only comparison to a trusted static package")
    cli.add_argument("--static-root", required=True, type=Path)
    cli.add_argument("--archive", required=True, type=Path)
    cli.add_argument("--archive-sha256", required=True)
    cli.add_argument("--runs", required=True, type=Path)
    cli.add_argument("--output", required=True, type=Path)
    cli.add_argument("--require-formal", action="store_true")
    args = cli.parse_args()
    report = check(args)
    with args.output.open("x", encoding="utf-8") as target:
        json.dump(report, target, indent=2, sort_keys=True)
        target.write("\n")
    if args.require_formal and not report["formal_acceptance"]:
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
