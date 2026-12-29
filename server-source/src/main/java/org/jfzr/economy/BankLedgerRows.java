// 【模块职责】读写银行账户、容量与分页物品行。
// 【上游入口与下游输出】BankService 在现有事务中传入连接，按角色、账户及分类查询。
// 【线程模型与不变量】不打开新连接，不独立提交；每次索引都带账户域。
// 【安全修改指南（供人类与轻量 AI 阅读）】改投影后核对个人和共享仓、空槽及扩容。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.BankState;
import static org.jfzr.economy.BankService.DEFAULT_CAPACITY;

final class BankLedgerRows {
  private BankLedgerRows() {}

  static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_account (
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),
                    capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
                    PRIMARY KEY (owner_id, category)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
                    slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
                    item_row_id INTEGER NOT NULL,
                    item_id TEXT NOT NULL,
                    stack_count INTEGER NOT NULL CHECK(stack_count > 0),
                    enhance_level INTEGER NOT NULL DEFAULT 0,
                    grade TEXT NOT NULL DEFAULT '',
                    durability REAL NOT NULL DEFAULT 0,
                    option_choice TEXT NOT NULL DEFAULT '',
                    UNIQUE (owner_id, category, page, slot)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item_status (
                    bank_item_id INTEGER NOT NULL REFERENCES p8_bank_item(id) ON DELETE CASCADE,
                    kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
                    status_key TEXT NOT NULL,
                    value REAL NOT NULL,
                    source TEXT NOT NULL,
                    PRIMARY KEY (bank_item_id, kind, status_key)
                )
                """);
    }
  }

  /** Category 0 = Personal character bank; Category 1 (or >0) = Shared account bank. */
  static long ownerKey(Connection connection, long characterId, int category)
      throws SQLException {
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }

    if (category == 0) {
      return characterId;
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL")) {
      findGameCharacter.setLong(1, characterId);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        return rows.getLong(1);
      }
    }
  }

  static BankState loadOrInit(Connection connection, long ownerId, int category)
      throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(?,?,0,?) ON CONFLICT(owner_id,category) DO NOTHING",
        ownerId,
        category,
        DEFAULT_CAPACITY);
    String summary = """
        SELECT a.gold, a.capacity,
               (SELECT COUNT(*) FROM p8_bank_item i
                WHERE i.owner_id=a.owner_id AND i.category=a.category)
        FROM p8_bank_account a WHERE a.owner_id=? AND a.category=?
        """;
    try (var query = connection.prepareStatement(summary)) {
      query.setLong(1, ownerId);
      query.setInt(2, category);
      try (var account = query.executeQuery()) {
        if (!account.next()) {
          throw new SQLException("Bank account initialization did not persist");
        }
        return new BankState(category, account.getLong(1), account.getInt(2), account.getInt(3));
      }
    }
  }

  static void storeGold(Connection connection, long owner, int category, long gold) throws SQLException {
    int changed = EconomyTransaction.change(connection,
        "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?", gold, owner, category);
    if (changed != 1) {
      throw new SQLException("Bank gold was not stored");
    }
  }

  static void storeCapacity(Connection connection, long owner, int category, int capacity)
      throws SQLException {
    int changed = EconomyTransaction.change(connection,
        "UPDATE p8_bank_account SET capacity=? WHERE owner_id=? AND category=?", capacity, owner, category);
    if (changed != 1) {
      throw new SQLException("Bank capacity was not stored");
    }
  }

  static List<BankItem> readPage(
      Connection connection, long ownerId, int category, int page) throws SQLException {
    var out = new ArrayList<BankItem>();
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? ORDER BY slot")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          out.add(row(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  static BankItem findSlot(
      Connection connection, long ownerId, int category, int page, int slot) throws SQLException {
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      findP.setInt(4, slot);
      try (var rows = findP.executeQuery()) {
        return rows.next() ? row(rows) : null;
      }
    }
  }

  static BankItem row(java.sql.ResultSet rows) throws SQLException {
    return new BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10));
  }

  static void compactSlot(Connection connection, long owner, int category, BankItem item, int nextSlot)
      throws SQLException {
    int moved = EconomyTransaction.change(
        connection,
        "UPDATE p8_bank_item SET slot=? WHERE id=? AND owner_id=? AND category=? AND page=? AND slot=?",
        nextSlot, item.id(), owner, category, item.page(), item.slot());
    if (moved != 1) {
      throw new SQLException("Warehouse rearrangement did not move exactly one item");
    }
  }
}
