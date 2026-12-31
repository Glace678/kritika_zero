// 【模块职责】绑定业务日的复活资源、特权和日刷新。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

final class DailyReviveStore {
  static long reviveStone(FeatureDb owner, long reviveStoneId) {
    return queryLong(owner, reviveStoneId, "SELECT revive_stone FROM game_character WHERE id=?");
  }

  private record LegacyDay(String day, long daily) {}

  private static LegacyDay readLegacyDay(Connection connection, long role) throws java.sql.SQLException {
    try (var query = connection.prepareStatement(
        "SELECT revive_daily_date, revive_stone_daily FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new LegacyDay(rows.getString(1), rows.getLong(2)) : null;
      }
    }
  }

  private static LocalDate parseDayOrNull(String raw) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    try {
      return LocalDate.parse(trimmed);
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static boolean shouldSkipRefresh(String requestedDay, String recordedDay) {
    LocalDate requested = parseDayOrNull(requestedDay);
    if (requested == null) {
      return true;
    }
    if (requested.toString().equals(recordedDay) || requestedDay.equals(recordedDay)) {
      return true;
    }
    LocalDate recorded = parseDayOrNull(recordedDay);
    return recorded != null && !requested.isAfter(recorded);
  }

  static long refreshDailyRevive(FeatureDb owner, long role, int grant, String day) {
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var previous = readLegacyDay(connection, role);
      if (previous == null) {
        return 0;
      }
      if (shouldSkipRefresh(day, previous.day())) {
        tx.commit();
        return previous.daily();
      }
      String normalizedDay = LocalDate.parse(day.trim()).toString();
      int amount = Math.max(0, grant);
      try (var update = connection.prepareStatement(
          "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
        update.setInt(1, amount);
        update.setString(2, normalizedDay);
        update.setLong(3, role);
        update.executeUpdate();
      }
      tx.commit();
      FeatureDb.log.info(
          "[revive] daily grant={} day={} character={}", amount, normalizedDay, role);
      return amount;
    } catch (SQLException failure) {
      FeatureDb.log.warn("[revive] daily refresh rolled back", failure);
      throw new IllegalStateException(
          "Failed to refresh game_character.revive_stone_daily for role=" + role, failure);
    }
  }

  static java.time.LocalDate latestReviveMarker(ResultSet rows)
      throws java.sql.SQLException {
    var legacy = DailyGrants.recordedDay(rows.getString(3));
    String raw = rows.getString(2);
    if (raw == null) {
      return legacy;
    }
    java.time.LocalDate marker;
    try {
      marker = java.time.LocalDate.parse(raw);
    } catch (java.time.format.DateTimeParseException oldInstallation) {
      return legacy;
    }
    return legacy != null && marker.isBefore(legacy) ? legacy : marker;
  }

  private record DailyAccount(long balance, java.time.LocalDate day) {}

  private static DailyAccount dailyAccount(Connection connection, long role) throws java.sql.SQLException {
    try (var query = connection.prepareStatement(
        "SELECT revive_stone_daily,revive_daily_date,daily_time FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new DailyAccount(rows.getLong(1), latestReviveMarker(rows)) : null;
      }
    }
  }

  static long dailyRevival(FeatureDb owner, long role, java.time.LocalDateTime stamp) {
    var day = DailyGrants.businessDay(stamp);
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var previous = dailyAccount(connection, role);
      if (previous == null) {
        return 0;
      }
      if (previous.day() != null && !previous.day().isBefore(day)) {
        tx.commit();
        return previous.balance();
      }
      try (var update = connection.prepareStatement(
          "UPDATE game_character SET revive_stone_daily=?,revive_daily_date=?,daily_time=? WHERE id=?")) {
        update.setLong(1, DailyGrants.DAILY_REVIVE);
        update.setString(2, day.toString());
        update.setString(3, stamp.withNano(0).format(DAILY_STAMP));
        update.setLong(4, role);
        if (update.executeUpdate() != 1) {
          throw new java.sql.SQLException("Missing character");
        }
      }
      tx.commit();
      return DailyGrants.DAILY_REVIVE;
    } catch (SQLException failure) {
      FeatureDb.log.warn("[daily] character grant rolled back", failure);
      throw new IllegalStateException(
          "Failed to grant daily revival for role=" + role, failure);
    }
  }

  private static final java.time.format.DateTimeFormatter DAILY_STAMP =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  static long reviveDaily(FeatureDb owner, long reviveDailyId) {
    return queryLong(owner,
        reviveDailyId, "SELECT revive_stone_daily FROM game_character WHERE id=?");
  }

  static long revivePcCafe(FeatureDb owner, long revivePcCafeId) {
    return queryLong(owner,
        revivePcCafeId, "SELECT revive_stone_pccafe FROM game_character WHERE id=?");
  }

  static long queryLong(FeatureDb owner, long queryLongId, String queryLongKey) {
    try (Connection connection = owner.db.open();
        PreparedStatement statement = connection.prepareStatement(queryLongKey); ) {
      statement.setLong(1, queryLongId);

      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    } catch (SQLException currentFailure) {
      FeatureDb.log.warn(
          "[revive] \u67e5\u8be2\u5931\u8d25 ({}): {}", queryLongKey, currentFailure.getMessage());
      throw new IllegalStateException(
          "Failed to query [" + queryLongKey + "] for id=" + queryLongId, currentFailure);
    }
  }

  private static long[] readStones(Connection connection, long role) throws java.sql.SQLException {
    try (var query = connection.prepareStatement(
        "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[2];
      }
    }
  }

  static long[] consumeRevive(FeatureDb owner, long role) {
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var stones = readStones(connection, role);
      if (stones[0] > 0) {
        stones[0]--;
      } else if (stones[1] > 0) {
        stones[1]--;
      } else {
        tx.commit();
        return stones;
      }
      try (var update = connection.prepareStatement(
          "UPDATE game_character SET revive_stone_daily=?, revive_stone=? WHERE id=?")) {
        update.setLong(1, stones[0]);
        update.setLong(2, stones[1]);
        update.setLong(3, role);
        update.executeUpdate();
      }
      tx.commit();
      FeatureDb.log.info("[revive] remaining daily={} regular={}", stones[0], stones[1]);
      return stones;
    } catch (SQLException failure) {
      FeatureDb.log.warn("[revive] spending rolled back", failure);
      throw new IllegalStateException(
          "Failed to consume revive stone for role=" + role, failure);
    }
  }

  static String nobleTicket(FeatureDb owner, long nobleTicketId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findAccountVip =
            connection.prepareStatement(
                "SELECT noble_ticket_expire FROM account_vip WHERE account_id=?"); ) {
      findAccountVip.setLong(1, nobleTicketId);

      try (ResultSet rows = findAccountVip.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException currentFailure) {
      FeatureDb.log.warn("[vip] \u8bfb\u53d6\u52a0\u901f\u5238\u5931\u8d25: {}", currentFailure.getMessage());
      throw new IllegalStateException(
          "Failed to query account_vip.noble_ticket_expire for account_id=" + nobleTicketId,
          currentFailure);
    }
  }

  private static final String SELECT_ACCOUNT_DAILY_TIME_SQL =
      "SELECT daily_time FROM account WHERE id=?";
  private static final String SELECT_CHARACTER_DAILY_TIME_SQL =
      "SELECT daily_time FROM game_character WHERE id=?";
  private static final String UPDATE_ACCOUNT_DAILY_TIME_SQL =
      "UPDATE account SET daily_time=? WHERE id=?";
  private static final String UPDATE_CHARACTER_DAILY_TIME_SQL =
      "UPDATE game_character SET daily_time=? WHERE id=?";

  private static String selectDailyTimeSql(String table) {
    if ("account".equals(table)) {
      return SELECT_ACCOUNT_DAILY_TIME_SQL;
    }
    if ("game_character".equals(table)) {
      return SELECT_CHARACTER_DAILY_TIME_SQL;
    }
    throw new IllegalArgumentException("Unsupported daily_time table: " + table);
  }

  private static String updateDailyTimeSql(String table) {
    if ("account".equals(table)) {
      return UPDATE_ACCOUNT_DAILY_TIME_SQL;
    }
    if ("game_character".equals(table)) {
      return UPDATE_CHARACTER_DAILY_TIME_SQL;
    }
    throw new IllegalArgumentException("Unsupported daily_time table: " + table);
  }

  static String dailyTime(Connection connection, String table, long id) throws SQLException {
    String sql = selectDailyTimeSql(table);
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, id);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  static String dailyTime(FeatureDb owner, String dailyTimeKey, long dailyTimeId) {
    try (Connection connection = owner.db.open()) {
      return dailyTime(connection, dailyTimeKey, dailyTimeId);
    } catch (SQLException currentFailure) {
      FeatureDb.log.warn(
          "[daily] \u8bfb\u53d6 {} \u5931\u8d25: {}", dailyTimeKey, currentFailure.getMessage());
      throw new IllegalStateException(
          "Failed to query " + dailyTimeKey + ".daily_time for id=" + dailyTimeId,
          currentFailure);
    }
  }

  static void setDailyTime(Connection connection, String table, long id, String time)
      throws SQLException {
    String sql = updateDailyTimeSql(table);
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, time);
      statement.setLong(2, id);
      statement.executeUpdate();
    }
  }

  static void setDailyTime(FeatureDb owner,
      String setDailyTimeKey, long setDailyTimeId, String inputSetDailyTimeKey) {
    try (Connection connection = owner.db.open()) {
      setDailyTime(connection, setDailyTimeKey, setDailyTimeId, inputSetDailyTimeKey);
    } catch (SQLException currentFailure) {
      FeatureDb.log.warn(
          "[daily] \u5199\u5165 {} \u5931\u8d25: {}", setDailyTimeKey, currentFailure.getMessage());
      throw new IllegalStateException(
          "Failed to update " + setDailyTimeKey + ".daily_time for id=" + setDailyTimeId,
          currentFailure);
    }
  }

  static void setDailyRevive(FeatureDb owner,
      long setDailyReviveId, int setDailyReviveIndex, String setDailyReviveKey) {
    try (Connection connection = owner.db.open();
        PreparedStatement updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE"
                    + " id=?"); ) {
      updateGameCharacter.setInt(1, Math.max(0, setDailyReviveIndex));
      updateGameCharacter.setString(2, setDailyReviveKey);
      updateGameCharacter.setLong(3, setDailyReviveId);
      updateGameCharacter.executeUpdate();
    } catch (SQLException currentFailure) {
      FeatureDb.log.warn("[revive] \u8bbe\u7f6e\u6bcf\u65e5\u5931\u8d25: {}", currentFailure.getMessage());
      throw new IllegalStateException(
          "Failed to update game_character.revive_stone_daily for id=" + setDailyReviveId,
          currentFailure);
    }
  }

  static long accountIdOf(FeatureDb owner, long accountIdOfId) {
    return queryLong(owner, accountIdOfId, "SELECT account_id FROM game_character WHERE id=?");
  }
}
