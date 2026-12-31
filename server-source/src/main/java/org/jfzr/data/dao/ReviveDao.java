/* 【模块职责】按副本运行与死亡序号扣减复活额度。
 * 【上游入口与下游输出】ReviveSync 调 claim 并使用 Receipt 更新展示。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内使用 solo_revive_history 防重，余额扣减和回执一起提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试重放和额度清零；没有新死亡序号不能重复获准。
 */

package org.jfzr.data.dao;

import java.sql.SQLException;
import org.jfzr.data.Database;

/** An exact death ordinal can debit a character only once, including duplicate packets. */
public final class ReviveDao {
  private final Database db;

  public ReviveDao(Database database) {
    db = database;
  }

  public record Receipt(boolean allowed, int freeLeft, int daily, int owned) {}

  public Receipt claim(long id, String run, long death) {
    if (id < 1 || run == null || run.isBlank() || death < 1) {
      return new Receipt(false, 0, 0, 0);
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        return executeClaim(connection, tx, id, run, death);
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Revive transaction failed", sqlFailure);
    }
  }

  private record Balances(int daily, int owned) {}

  private Receipt executeClaim(
      java.sql.Connection connection, java.sql.Statement tx, long id, String run, long death)
      throws SQLException {
    int freeTotal = db.solo().enabled() ? 2 : 0;
    int freeUsed = countUsedAllowance(connection, id, run);
    Balances balances = readBalances(connection, id);
    int daily = balances.daily(), owned = balances.owned();
    String source = selectReviveSource(freeUsed, freeTotal, daily, owned);

    if (source.isEmpty()) {
      tx.execute("ROLLBACK");
      return new Receipt(false, 0, daily, owned);
    }
    try (var insertSoloReviveHistory =
        connection.prepareStatement(
            ("INSERT OR IGNORE INTO solo_revive_history(character_id,run_id,death_ord"
                + "inal,source) VALUES(?,?,?,?)"))) {
      insertSoloReviveHistory.setLong(1, id);
      insertSoloReviveHistory.setString(2, run);
      insertSoloReviveHistory.setLong(3, death);
      insertSoloReviveHistory.setString(4, source);
      if (insertSoloReviveHistory.executeUpdate() != 1) {
        tx.execute("ROLLBACK");
        return new Receipt(false, Math.max(0, freeTotal - freeUsed), daily, owned);
      }
    }
    if (source.equals("RUN_ALLOWANCE")) {
      freeUsed++;
    } else {
      boolean d = source.equals("DAILY");
      consumeStone(connection, id, d);
      if (d) {
        daily--;
      } else {
        owned--;
      }
    }
    tx.execute("COMMIT");
    return new Receipt(true, Math.max(0, freeTotal - freeUsed), daily, owned);
  }

  private static int countUsedAllowance(java.sql.Connection connection, long id, String run)
      throws SQLException {
    try (var findSoloReviveHistory =
        connection.prepareStatement(
            "SELECT count(*) FROM solo_revive_history WHERE character_id=? AND run_id=? AND source='RUN_ALLOWANCE'")) {
      findSoloReviveHistory.setLong(1, id);
      findSoloReviveHistory.setString(2, run);
      try (var rows = findSoloReviveHistory.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Balances readBalances(java.sql.Connection connection, long id)
      throws SQLException {
    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT revive_stone_daily,revive_stone FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, id);
      try (var currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Unknown revive owner");
        }
        return new Balances(currentRows.getInt(1), currentRows.getInt(2));
      }
    }
  }

  private static String selectReviveSource(int freeUsed, int freeTotal, int daily, int owned) {
    if (freeUsed < freeTotal) {
      return "RUN_ALLOWANCE";
    }
    if (daily > 0) {
      return "DAILY";
    }
    if (owned > 0) {
      return "OWNED";
    }
    return "";
  }

  private static void consumeStone(java.sql.Connection connection, long id, boolean d)
      throws SQLException {
    String col = d ? "revive_stone_daily" : "revive_stone";
    try (var updateGameCharacter =
        connection.prepareStatement(
            "UPDATE game_character SET " + col + "=" + col + "-1 WHERE id=? AND " + col + ">0")) {
      updateGameCharacter.setLong(1, id);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Revive inventory changed");
      }
    }
  }
}
