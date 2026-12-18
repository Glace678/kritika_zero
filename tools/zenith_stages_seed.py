# 【模块职责】记录本次关卡试验实际使用的匿名静态库身份，不推断整个游戏的资源覆盖率。
# 【上游入口与下游输出】房间和入图复核传入独立 static-only.db；输出摘要、长度与可观察导入行数。
# 【线程模型与不变量】只读且无 SQLite 边车；三个基础角色表须全空，查询不导出任何角色记录。
# 【安全修改指南（供人类与轻量 AI 阅读）】同名文件、同样的行数或全套校验样本不能证明完整性。
from contextlib import closing
import hashlib
from pathlib import Path
import sqlite3

HISTORICAL_SEED_SHA256 = "d13e909aef8f0268fdb70b418277a69def660258d987b052b2e43fc4dfe9a02a"
EMPTY_TABLES = ("account", "game_character", "character_quest")


def seed_uri(path):
    if path.name != "static-only.db" or not path.is_file() or path.resolve() != path.absolute():
        raise ValueError("use a canonical, isolated static-only.db seed")
    for suffix in ("-wal", "-shm", "-journal"):
        side_file = Path(str(path) + suffix)
        if side_file.exists() or side_file.is_symlink():
            raise ValueError("detached seed only")
    return path.resolve().as_uri() + "?mode=ro&immutable=1"


def source_stamp_count(db):
    known = db.execute("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='sdb_source_import_state'").fetchone()
    if known is None:
        return None
    return db.execute("SELECT COUNT(*) FROM sdb_source_import_state").fetchone()[0]


def inspect_seed(path):
    with closing(sqlite3.connect(seed_uri(path), uri=True)) as db:
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA query_only=ON")
        for table in EMPTY_TABLES:
            if db.execute("SELECT EXISTS(SELECT 1 FROM " + table + ")").fetchone() != (0,):
                raise ValueError("found nonempty player data")
        stamps = source_stamp_count(db)
    with path.open("rb") as data:
        digest = hashlib.file_digest(data, "sha256").hexdigest()
    return dict(sha256=digest, size_bytes=path.stat().st_size, recorded_import_rows=stamps,
                matches_historical_seed=digest == HISTORICAL_SEED_SHA256, retail_completeness="not_evaluated")
