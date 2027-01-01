/* 【模块职责】按副本运行与死亡序号扣减复活额度。
 * 【上游入口与下游输出】ReviveSync 调 claim 并使用 Receipt 更新展示。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内使用 solo_revive_history 防重，余额扣减和回执一起提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试重放和额度清零；没有新死亡序号不能重复获准。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeaturePackets;

/** An exact death ordinal can debit a character only once, including duplicate packets. */
public final class ReviveDao {
  private final Database db;

  public ReviveDao(Database database) {
    db = database;
  }

  public record Receipt(boolean allowed, int freeLeft, int daily, int owned) {}

  public Receipt claim(long id, String run, long death) {
    return claim(id, run, death, DailyGrants.businessDay());
  }

  public Receipt claim(long id, String run, long death, LocalDate businessDay) {
    if (id < 1 || run == null || run.isBlank() || death < 1) {
      return new Receipt(false, 0, 0, 0);
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        return executeClaim(connection, tx, id, run, death, businessDay);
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
      Connection connection,
      java.sql.Statement tx,
      long id,
      String run,
      long death,
      LocalDate businessDay)
      throws SQLException {
    int freeTotal = db.solo().enabled() ? 2 : 0;
    int freeUsed = countUsedAllowance(connection, id, run);
    refreshDailyQuotaIfStale(connection, id, businessDay);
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

  private static void refreshDailyQuotaIfStale(
      Connection connection, long id, LocalDate businessDay) throws SQLException {
    if (businessDay == null) {
      return;
    }
    Set<String> columns = tableColumns(connection, "game_character");
    if (!columns.contains("revive_daily_date")) {
      return;
    }
    LocalDate recordedDay = readRecordedReviveDay(connection, id, columns.contains("daily_time"));
    if (recordedDay == null || !recordedDay.isBefore(businessDay)) {
      return;
    }
    try (var update =
        connection.prepareStatement(
            "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
      update.setInt(1, DailyGrants.DAILY_REVIVE);
      update.setString(2, businessDay.toString());
      update.setLong(3, id);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Unknown revive owner");
      }
    }
  }

  private static Set<String> tableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (var query = connection.prepareStatement("SELECT name FROM pragma_table_info(?)")) {
      query.setString(1, tableName);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          cols.add(rows.getString(1));
        }
      }
    }
    return cols;
  }

  private static LocalDate readRecordedReviveDay(
      Connection connection, long id, boolean hasDailyTime) throws SQLException {
    String sql =
        hasDailyTime
            ? "SELECT revive_daily_date, daily_time FROM game_character WHERE id=?"
            : "SELECT revive_daily_date FROM game_character WHERE id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, id);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String dailyDateRaw = rows.getString(1);
        String dailyTimeRaw = hasDailyTime ? rows.getString(2) : null;
        return parseRecordedDay(dailyDateRaw, dailyTimeRaw);
      }
    }
  }

  private static LocalDate parseRecordedDay(String dailyDateRaw, String dailyTimeRaw) {
    LocalDate marker = parseLocalDateOrNull(dailyDateRaw);
    LocalDate legacy = parseDailyTimeBusinessDayOrNull(dailyTimeRaw);
    if (marker == null) {
      return legacy;
    }
    if (legacy != null && marker.isBefore(legacy)) {
      return legacy;
    }
    return marker;
  }

  private static LocalDate parseLocalDateOrNull(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return LocalDate.parse(raw.trim());
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static LocalDate parseDailyTimeBusinessDayOrNull(String raw) {
    try {
      LocalDateTime stamp = FeaturePackets.parseExpire(raw);
      return stamp == null ? null : DailyGrants.businessDay(stamp);
    } catch (DateTimeException ignored) {
      return null;
    }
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
