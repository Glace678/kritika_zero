# 【模块职责】制作经授权的本地静态 SDB 名单、摘要和列结构基准。
# 【上游入口与下游输出】从数据库目录的 Sdb 子目录与并列预载库输出 JSON，不包含表记录。
# 【线程模型与不变量】逐库只读、比对扫描前后摘要；本地名单不能证明归档全集。
# 【安全修改指南（供人类与轻量 AI 阅读）】拒绝额外表、缺少库和符号链接，不扫描玩家存档。
from argparse import ArgumentParser
from contextlib import closing
from pathlib import Path
import json

from zenith_sdb_gate import EXTRA, THREE, TWO, need, open_static, safe_output, sha


def freeze(path, names):
    with closing(open_static(path)) as db:
        before = sha(path)
        query = "SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name"
        tables = [name for name, in db.execute(query)]
        need(set(tables) == set(names), "Unexpected static table set")
        result = {}
        for name in tables:
            schema = tuple(db.execute("SELECT name,type,pk FROM pragma_table_info(?)", (name,)))
            need(schema == (THREE if name in EXTRA else TWO), "Unexpected static columns")
            result[name] = schema
        need(before == sha(path), "Static source changed while making inventory")
        return {"bytes": path.stat().st_size, "tables": result, "sha256": before}


def build(root):
    need(not (root / "Sdb").is_symlink(), "Static Sdb must not be a symlink")
    members = sorted((root / "Sdb").glob("*.db"))
    need(len(members) == 137, "Expected 137 ordinary Sdb members")
    result = {f.relative_to(root).as_posix(): freeze(f, [f.stem]) for f in members}
    names = ("ClassPreloadingList", "IdlePreloadingList", "StagePreloadingList")
    result["Preload.db"] = freeze(root / "Preload.db", names)
    return {"authority": "local_static_directory", "schemas": result,
            "archive_membership_proven": False}


def main():
    parser = ArgumentParser(description="Freeze the allowlisted 138 local static SDB paths")
    parser.add_argument("--static-root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    safe_output(args.static_root, args.output)
    data = build(args.static_root)
    with args.output.open("x", encoding="utf-8") as destination:
        json.dump(data, destination, sort_keys=True, indent=2)
        destination.write("\n")


if __name__ == "__main__":
    main()
