/* 【模块职责】在经济写事务里建立私有账本版本、复式分录及托管表，不改变现有角色表。
 * 【上游入口与下游输出】UnifiedGameLedgerRepository 首次写入时调用；输出 economy_* 表与防篡改触发器。
 * 【线程模型与不变量】沿用 WAL 单写或 BEGIN IMMEDIATE；不缓存未提交 DDL，借贷互引在提交时检查。
 * 【安全修改指南（供人类与轻量 AI 阅读）】升级时新增版本迁移，运行 ZenithLedgerRegression 的首次回滚与篡改反例。
 */

package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

final class LedgerSchema {
  private static final int CURRENT_VERSION = 2;

  private static final String CREATE_TRANSACTION = """
      CREATE TABLE IF NOT EXISTS economy_ledger_tx (
        tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
        reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
        request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
      ) STRICT
      """;

  // 互引包含资产、双方、数量、方向及时间，不能用不同货币或另一笔交易凑平。
  private static String createJournalSql(String tableName) {
    return """
        CREATE TABLE IF NOT EXISTS %s (
          tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
          source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
          asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL,
          delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
          reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
          pair_no INTEGER NOT NULL CHECK(pair_no > 0),
          side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
          opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
          PRIMARY KEY(tx_id,pair_no,side),
          CHECK(length(trim(source_account))>0 AND length(trim(sink_account))>0
                AND source_account <> sink_account AND length(asset_type)>0),
          CHECK((asset_type IN ('GOLD','DIA','CASH_POINT','BOUND_CASH') AND item_uid=0)
                OR (asset_type GLOB 'ITEM:?*' AND item_uid<>0)),
          CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')
                OR (side>0 AND sink_account GLOB 'system:*')),
          FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)
            REFERENCES economy_ledger_tx(tx_id,timestamp_ms,reason_opcode),
          UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,item_uid,delta_amount),
          FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,item_uid,opposite)
            REFERENCES %s(
              tx_id,pair_no,source_account,sink_account,asset_type,item_uid,delta_amount)
            DEFERRABLE INITIALLY DEFERRED
        ) STRICT, WITHOUT ROWID
        """.formatted(tableName, tableName);
  }

  private static final String CREATE_AUCTION = """
      CREATE TABLE IF NOT EXISTS economy_auction_escrow (
        oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL UNIQUE,
        item_id TEXT NOT NULL, qty INTEGER NOT NULL CHECK(qty BETWEEN 1 AND 12),
        price INTEGER NOT NULL CHECK(price BETWEEN 1 AND 1000000), expires INTEGER NOT NULL,
        item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL,
        origin_uid INTEGER NOT NULL, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL
      ) STRICT
      """;

  private static final String CREATE_REPLAY_GUARD = """
      CREATE TABLE IF NOT EXISTS economy_write_replay_guard (
        character_id INTEGER NOT NULL,
        opcode INTEGER NOT NULL CHECK(opcode BETWEEN 1 AND 65535),
        seq INTEGER NOT NULL CHECK(seq BETWEEN 0 AND 255),
        payload_sha256 TEXT NOT NULL,
        created_at_ms INTEGER NOT NULL,
        expires_at_ms INTEGER NOT NULL,
        PRIMARY KEY(character_id, opcode, seq, payload_sha256)
      ) STRICT, WITHOUT ROWID
      """;

  private static final String CREATE_REPLAY_GUARD_EXPIRES_INDEX =
      "CREATE INDEX IF NOT EXISTS idx_economy_write_replay_guard_expires"
          + " ON economy_write_replay_guard(expires_at_ms)";

  private LedgerSchema() {}

  static void ensureReplayGuard(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      ensureReplayGuard(statement);
    }
  }

  private static void ensureReplayGuard(Statement statement) throws SQLException {
    statement.execute(CREATE_REPLAY_GUARD);
    statement.execute(CREATE_REPLAY_GUARD_EXPIRES_INDEX);
  }

  static void install(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      try (var rows = statement.executeQuery("PRAGMA foreign_keys")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new SQLException("Ledger requires SQLite foreign keys");
        }
      }
      statement.execute("""
          CREATE TABLE IF NOT EXISTS economy_ledger_version (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1), version INTEGER NOT NULL
          ) STRICT
          """);
      try (var rows = statement.executeQuery("SELECT version FROM economy_ledger_version WHERE singleton=1")) {
        if (rows.next()) {
          int version = rows.getInt(1);
          if (version == CURRENT_VERSION) {
            ensureReplayGuard(statement);
            return;
          }
          if (version == 1) {
            migrateV1ToV2(statement);
            ensureReplayGuard(statement);
            return;
          }
          throw new SQLException("Unsupported ledger version");
        }
      }
      statement.execute(CREATE_TRANSACTION);
      statement.execute(createJournalSql("economy_double_entry_journal"));
      installCustody(statement);
      ensureReplayGuard(statement);
      immutable(statement, "economy_double_entry_journal",
          "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      immutable(statement, "economy_ledger_tx",
          "tx_id=NEW.tx_id OR request_key=NEW.request_key");
      immutable(statement, "economy_uid_split", "child_uid=NEW.child_uid");
      statement.execute("INSERT INTO economy_ledger_version VALUES(1," + CURRENT_VERSION + ")");
    }
  }

  private static void migrateV1ToV2(Statement statement) throws SQLException {
    statement.execute("DROP TABLE IF EXISTS economy_double_entry_journal_v2");
    statement.execute(createJournalSql("economy_double_entry_journal_v2"));
    statement.execute("""
        INSERT INTO economy_double_entry_journal_v2(
          tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,
          delta_amount,reason_opcode,balance_after,pair_no,side)
        SELECT
          tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,
          delta_amount,reason_opcode,balance_after,pair_no,side
        FROM economy_double_entry_journal
        """);
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      statement.execute("DROP TRIGGER IF EXISTS economy_double_entry_journal_immutable_" + action);
    }
    statement.execute("DELETE FROM economy_double_entry_journal");
    statement.execute("DROP TABLE economy_double_entry_journal");
    statement.execute("ALTER TABLE economy_double_entry_journal_v2 RENAME TO economy_double_entry_journal");
    immutable(statement, "economy_double_entry_journal",
        "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
    try (var rows = statement.executeQuery("SELECT count(*) FROM pragma_foreign_key_check")) {
      if (!rows.next() || rows.getLong(1) != 0L) {
        throw new SQLException("Ledger v1->v2 migration foreign key check failed");
      }
    }
    statement.execute("UPDATE economy_ledger_version SET version=" + CURRENT_VERSION + " WHERE singleton=1");
  }

  private static void installCustody(Statement statement) throws SQLException {
    statement.execute(CREATE_AUCTION);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS economy_cash_escrow (
          order_id INTEGER PRIMARY KEY, seller INTEGER NOT NULL,
          gold INTEGER NOT NULL CHECK(gold BETWEEN 1 AND 2147483647),
          dia INTEGER NOT NULL CHECK(dia BETWEEN 1 AND 2147483647)
        ) STRICT
        """);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS economy_uid_split (
          child_uid INTEGER PRIMARY KEY, parent_uid INTEGER NOT NULL,
          tx_id INTEGER NOT NULL REFERENCES economy_ledger_tx(tx_id),
          units INTEGER NOT NULL CHECK(units>0), CHECK(child_uid<>parent_uid)
        ) STRICT
        """);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS economy_system_account (
          account TEXT NOT NULL, asset TEXT NOT NULL, balance INTEGER NOT NULL,
          PRIMARY KEY(account,asset)
        ) STRICT, WITHOUT ROWID
        """);
    statement.execute("""
        CREATE TABLE IF NOT EXISTS economy_enhance_pity (
          instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,
          item_uid INTEGER NOT NULL UNIQUE,
          level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),
          misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)
        ) STRICT
        """);
  }

  private static void immutable(Statement statement, String table, String duplicate) throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard = "";
      if (action.equals("INSERT")) {
        // SQLite REPLACE 默认不触发被替换行的 DELETE 触发器，需在 INSERT 前拦截它。
        guard = " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + duplicate + ")";
      }
      String name = table + "_immutable_" + action;
      statement.execute("CREATE TRIGGER IF NOT EXISTS " + name + " BEFORE " + action + " ON " + table
          + guard + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }
}
