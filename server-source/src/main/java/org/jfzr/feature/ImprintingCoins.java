// 【模块职责】管理印记币的余额读取、消费和发放。
// 【上游入口与下游输出】印记库存业务在同一事务里调用；既有公开入口仍返回实际余额。
// 【线程模型与不变量】无共享内存账本，保留原有合法范围、检查与回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常消费和充值比对前后 SQLite 行，不能修改价格或掉率。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;

final class ImprintingCoins {
  private ImprintingCoins() {}

  static int deductImprintingCoinsInTx(Connection connection, long owner, int cost)
      throws SQLException {
    if (cost <= 0) {
      throw new IllegalArgumentException("Imprinting coin deduct cost must be positive");
    }
    requireActiveOwner(connection, owner);
    ProgressionSchema.exec(
        connection,
        "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
        owner);
    int changed =
        ProgressionSchema.exec(
            connection,
            "UPDATE p8_imprinting_wallet SET coin_count=coin_count-? WHERE character_id=? AND coin_count>=?",
            cost,
            owner,
            cost);
    if (changed != 1) {
      throw new IllegalArgumentException("Insufficient imprinting coins");
    }
    return readImprintingCoins(connection, owner);
  }

  static int creditImprintingCoinsInTx(Connection connection, long owner, int delta)
      throws SQLException {
    if (delta <= 0) {
      throw new IllegalArgumentException("Imprinting coin credit delta must be positive");
    }
    requireActiveOwner(connection, owner);
    ProgressionSchema.exec(
        connection,
        "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
        owner);
    int maxBefore = Integer.MAX_VALUE - delta;
    int changed = ProgressionSchema.exec(
        connection,
        "UPDATE p8_imprinting_wallet SET coin_count=coin_count+? WHERE character_id=? AND coin_count<=?",
        delta,
        owner,
        maxBefore);
    if (changed != 1) {
      if (readImprintingCoinsLong(connection, owner) > maxBefore) {
        throw new IllegalArgumentException("Imprinting wallet credit exceeded int32 limit");
      }
      throw new SQLException("Imprinting wallet credit was not saved");
    }
    return readImprintingCoins(connection, owner);
  }

  private static void requireActiveOwner(Connection connection, long owner) throws SQLException {
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid imprinting owner");
    }
    Boolean hasDeleteAt = inspectCharacterDeleteAtColumn(connection);
    if (hasDeleteAt == null) {
      return;
    }
    String sql =
        hasDeleteAt
            ? "SELECT 1 FROM game_character WHERE id=? AND COALESCE(delete_at,'')='' LIMIT 1"
            : "SELECT 1 FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown imprinting owner");
        }
      }
    }
  }

  private static Boolean inspectCharacterDeleteAtColumn(Connection connection) throws SQLException {
    boolean tableExists = false;
    boolean hasDeleteAt = false;
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        tableExists = true;
        if ("delete_at".equalsIgnoreCase(rows.getString("name"))) {
          hasDeleteAt = true;
        }
      }
    }
    if (!tableExists) {
      return null;
    }
    return hasDeleteAt;
  }

  private static long readImprintingCoinsLong(Connection connection, long owner)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=?")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int readImprintingCoins(Connection connection, long owner) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=?")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static int updateImprintingCoins(Database db, long owner, int delta) throws Exception {
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid imprinting owner");
    }
    if (delta == Integer.MIN_VALUE) {
      throw new IllegalArgumentException("Invalid imprinting coin delta");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ProgressionSchema.ensureSchema(connection);
      requireActiveOwner(connection, owner);
      int coins;
      if (delta < 0) {
        coins = deductImprintingCoinsInTx(connection, owner, Math.negateExact(delta));
      } else if (delta > 0) {
        coins = creditImprintingCoinsInTx(connection, owner, delta);
      } else {
        ProgressionSchema.exec(
            connection,
            "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
            owner);
        coins = readImprintingCoins(connection, owner);
      }
      txn.commit();
      return coins;
    }
  }
}
