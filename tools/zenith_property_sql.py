"""【模块职责】用 SQLite 只读连接独立复查压测夹具的双录配对、库存 UID、余额和回滚后的事务数。
【上游入口与下游输出】仅接收测试工厂在该批次自行生成、干净关闭的 fixture.db；不接受命令行数据库路径。
【线程模型与不变量】不加载扩展、无落盘临时表、只读查询；WAL 未收齐时拒绝读取，不做恢复或补写。
【安全修改指南（供人类与轻量 AI 阅读）】夹具更换初值或资产时联动更新期望，不能只检查最后账户金额。
"""
from contextlib import closing
import hashlib
import re
import sqlite3

from zenith_property_data import require


PAIR_FAULTS = """
    SELECT count(*) FROM (
      SELECT tx_id, pair_no FROM economy_double_entry_journal
      GROUP BY tx_id, pair_no
      HAVING count(*) <> 2 OR sum(delta_amount) <> 0 OR count(DISTINCT asset_type) <> 1
        OR count(DISTINCT item_uid) <> 1 OR count(DISTINCT source_account) <> 1
        OR count(DISTINCT sink_account) <> 1 OR min(side) <> -1 OR max(side) <> 1
    )
"""
EMPTY_TX = """
    SELECT count(*) FROM economy_ledger_tx t
    WHERE NOT EXISTS (SELECT 1 FROM economy_double_entry_journal j WHERE j.tx_id=t.tx_id)
"""
UID = "coalesce(nullif((item_serial_hi << 32) | (item_serial & 4294967295),0),id)"
INITIAL_UIDS = sorted([0x100000001, 0x200000001, 0x400000005, 0x500000005, 0x600000005, 0x700000005])
BALANCES = """
    SELECT
      (SELECT sum(gold) FROM game_character WHERE id IN (1,2)) +
      (SELECT sum(balance) FROM economy_system_account WHERE asset='GOLD' AND account!='system:salvage'),
      (SELECT sum(dia) FROM game_character WHERE id IN (1,2)) +
      (SELECT sum(balance) FROM economy_system_account WHERE asset='DIA'),
      (SELECT sum(gold) FROM game_character WHERE id>=10) +
      (SELECT balance FROM economy_system_account WHERE account='system:salvage' AND asset='GOLD')
"""


def measure(connection, ledger):
    def value(query):
        return connection.execute(query).fetchone()[0]

    require(value("PRAGMA quick_check") == "ok", "fixture integrity")
    require(not connection.execute("PRAGMA foreign_key_check").fetchone(), "ledger foreign key")
    require(value(PAIR_FAULTS) == value(EMPTY_TX) == 0, "unbalanced ledger or empty transaction")
    require(value("SELECT count(*) FROM economy_auction_escrow") == 0, "open auction")
    require(value("SELECT count(*) FROM economy_cash_escrow") == 0, "open point exchange")
    pairs = value("SELECT count(*) FROM economy_double_entry_journal")
    headers = value("SELECT count(*) FROM economy_ledger_tx")
    require(pairs == ledger["journalRows"] and headers == ledger["headers"], "JVM and database differ")
    rounds = ledger["perAction"]
    target = (2_000_000_000, 2_000_000_000, (rounds + 99) // 100 * 1_000_000)
    require(connection.execute(BALANCES).fetchone() == target, "resource balance")
    rows = connection.execute(f"SELECT {UID} FROM character_inventory WHERE character_id IN (1,2)")
    primary = sorted(number for number, in rows)
    invalid = value(f"SELECT count(*) FROM (SELECT {UID} AS item FROM character_inventory "
                    "GROUP BY item HAVING item=0 OR count(*) <> 1)")
    changed = len(set(primary).symmetric_difference(INITIAL_UIDS))
    return dict(uid_drift=invalid + changed, journal_rows=pairs, headers=headers, primary=primary)


def signature(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def snapshot(evidence, folder, ledger):
    base = evidence.locate(folder) / "tmp-ZenithLedgerProperties"
    paths = list(base.glob("zenith-isolated-*/fixture.db"))
    require(len(paths) == 1, "ambiguous fixture")
    path = paths[0]
    require(path.resolve(strict=True) == path and path.is_relative_to(evidence.base), "unsafe fixture")
    require(re.fullmatch(r"zenith-isolated-[0-9]+", path.parent.name), "non-test file")
    require(path.is_file() and 0 < path.stat().st_size < 512 * 1024 ** 2, "fixture size")
    require(not list(path.parent.glob("fixture.db-*")), "unclosed fixture")
    before = signature(path)
    with closing(sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True)) as connection:
        connection.execute("PRAGMA trusted_schema=OFF")
        connection.execute("PRAGMA query_only=ON")
        connection.execute("PRAGMA temp_store=MEMORY")
        result = measure(connection, ledger)
    require(before == signature(path), "fixture changed")
    evidence.proof[path.relative_to(evidence.base).as_posix()] = before
    return result
