// 【模块职责】绑定业务日的复活资源、特权和日刷新。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

final class DailyReviveStore {
  static long reviveStone(FeatureDb owner, long reviveStoneId) {
    try {
      long identifier;
      try (Connection connection = owner.db.open();
          PreparedStatement findGameCharacter =
              connection.prepareStatement("SELECT revive_stone FROM game_character WHERE id=?"); ) {
        findGameCharacter.setLong(1, reviveStoneId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[revive] \u8bfb\u53d6\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  static long refreshDailyRevive(FeatureDb owner,
      long refreshDailyReviveId, int refreshDailyReviveIndex, String refreshDailyReviveKey) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      Object value = null;

      try (PreparedStatement findGameCharacter =
          connection.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, refreshDailyReviveId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return 0L;
          }

          value = rows.getString(1);
        }
      }

      if (refreshDailyReviveKey != null && !refreshDailyReviveKey.equals(value)) {
        try (PreparedStatement updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
          updateGameCharacter.setInt(1, Math.max(0, refreshDailyReviveIndex));
          updateGameCharacter.setString(2, refreshDailyReviveKey);
          updateGameCharacter.setLong(3, refreshDailyReviveId);
          updateGameCharacter.executeUpdate();
        }

        FeatureDb.log.info(
            "[revive] \u2605\u6bcf\u65e5\u590d\u6d3b\u77f3\u5df2\u53d1\u653e {}"
                + " \u4e2a\uff08{}\uff09char={}",
            new Object[] {refreshDailyReviveIndex, refreshDailyReviveKey, refreshDailyReviveId});
        tx.commit();
        return (long) Math.max(0, refreshDailyReviveIndex);
      }

      tx.commit();
      return reviveDaily(owner, refreshDailyReviveId);
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[revive] \u6bcf\u65e5\u5237\u65b0\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  static java.time.LocalDate latestReviveMarker(ResultSet rows)
      throws java.sql.SQLException {
    java.time.LocalDate marker = null;
    String raw = rows.getString(2);
    if (raw != null) {
      try {
        marker = java.time.LocalDate.parse(raw);
      } catch (java.time.DateTimeException ignored) {
        /* old installations may only have daily_time */
      }
    }

    var legacy = DailyGrants.recordedDay(rows.getString(3));
    if (legacy != null && (marker == null || marker.isBefore(legacy))) {
      marker = legacy;
    }
    return marker;
  }

  static long dailyRevival(FeatureDb owner, long role, java.time.LocalDateTime stamp) {
    var day = DailyGrants.businessDay(stamp);
    try (var connection = owner.db.open();
        var tx = new WriteTxn(connection)) {
      long balance;
      java.time.LocalDate marker = null;
      try (var findGameCharacter =
          connection.prepareStatement(
              "SELECT revive_stone_daily,revive_daily_date,daily_time FROM game_character WHERE"
                  + " id=?")) {
        findGameCharacter.setLong(1, role);
        try (var rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return 0;
          }

          balance = rows.getLong(1);
          marker = latestReviveMarker(rows);
        }
      }
      if (marker == null || marker.isBefore(day)) {
        balance = DailyGrants.DAILY_REVIVE;
        try (var updateGameCharacter =
            connection.prepareStatement(
                "UPDATE game_character SET revive_stone_daily=?,revive_daily_date=?,daily_time=?"
                    + " WHERE id=?")) {
          updateGameCharacter.setLong(1, balance);
          updateGameCharacter.setString(2, day.toString());
          updateGameCharacter.setString(
              3,
              stamp
                  .withNano(0)
                  .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          updateGameCharacter.setLong(4, role);
          if (updateGameCharacter.executeUpdate() != 1) {
            throw new java.sql.SQLException("Missing character");
          }
        }
      }
      tx.commit();
      return balance;
    } catch (java.sql.SQLException ex) {
      FeatureDb.log.warn("[daily] character grant rolled back", ex);
      return 0;
    }
  }

  static long reviveDaily(FeatureDb owner, long reviveDailyId) {
    return queryLong(owner,
        reviveDailyId, "SELECT revive_stone_daily FROM game_character WHERE id=?");
  }

  static long revivePcCafe(FeatureDb owner, long revivePcCafeId) {
    return queryLong(owner,
        revivePcCafeId, "SELECT revive_stone_pccafe FROM game_character WHERE id=?");
  }

  static long queryLong(FeatureDb owner, long queryLongId, String queryLongKey) {
    try {
      long identifier;
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(queryLongKey); ) {
        statement.setLong(1, queryLongId);

        try (ResultSet rows = statement.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : 0L;
        }
      }

      return identifier;
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[revive] \u67e5\u8be2\u5931\u8d25: {}", currentFailure.getMessage());
      return 0L;
    }
  }

  static long[] consumeRevive(FeatureDb owner, long consumeReviveId) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      long identifier = 0L;
      long currentIdentifier = 0L;

      try (PreparedStatement findGameCharacter =
          connection.prepareStatement(
              "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
        findGameCharacter.setLong(1, consumeReviveId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return new long[] {0L, 0L};
          }

          identifier = rows.getLong(1);
          currentIdentifier = rows.getLong(2);
        }
      }

      if (identifier > 0L) {
        identifier--;
      } else if (currentIdentifier > 0L) {
        currentIdentifier--;
      }

      try (PreparedStatement updateGameCharacter =
          connection.prepareStatement(
              "UPDATE game_character SET revive_stone_daily=?, revive_stone=? WHERE id=?")) {
        updateGameCharacter.setLong(1, identifier);
        updateGameCharacter.setLong(2, currentIdentifier);
        updateGameCharacter.setLong(3, consumeReviveId);
        updateGameCharacter.executeUpdate();
      }

      FeatureDb.log.info(
          "[revive] \u2605\u6263\u51cf\u540e \u6bcf\u65e5={} \u666e\u901a={}",
          identifier,
          currentIdentifier);
      tx.commit();
      return new long[] {identifier, currentIdentifier};
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[revive] \u6263\u51cf\u5931\u8d25: {}", currentFailure.getMessage());
      return new long[] {0L, 0L};
    }
  }

  static String nobleTicket(FeatureDb owner, long nobleTicketId) {
    try {
      String text;
      try (Connection connection = owner.db.open();
          PreparedStatement findAccountVip =
              connection.prepareStatement(
                  "SELECT noble_ticket_expire FROM account_vip WHERE account_id=?"); ) {
        findAccountVip.setLong(1, nobleTicketId);

        try (ResultSet rows = findAccountVip.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[vip] \u8bfb\u53d6\u52a0\u901f\u5238\u5931\u8d25: {}", currentFailure.getMessage());
      return null;
    }
  }

  static String dailyTime(FeatureDb owner, String dailyTimeKey, long dailyTimeId) {
    String text = "id";

    try {
      String currentText;
      try (Connection connection = owner.db.open();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT daily_time FROM " + dailyTimeKey + " WHERE " + text + "=?"); ) {
        statement.setLong(1, dailyTimeId);

        try (ResultSet rows = statement.executeQuery()) {
          currentText = rows.next() ? rows.getString(1) : null;
        }
      }

      return currentText;
    } catch (Exception currentFailure) {
      FeatureDb.log.warn(
          "[daily] \u8bfb\u53d6 {} \u5931\u8d25: {}", dailyTimeKey, currentFailure.getMessage());
      return null;
    }
  }

  static void setDailyTime(FeatureDb owner,
      String setDailyTimeKey, long setDailyTimeId, String inputSetDailyTimeKey) {
    String text = "id";

    try (Connection connection = owner.db.open();
        PreparedStatement statement =
            connection.prepareStatement(
                "UPDATE " + setDailyTimeKey + " SET daily_time=? WHERE " + text + "=?"); ) {
      statement.setString(1, inputSetDailyTimeKey);
      statement.setLong(2, setDailyTimeId);
      statement.executeUpdate();
    } catch (Exception currentFailure) {
      FeatureDb.log.warn(
          "[daily] \u5199\u5165 {} \u5931\u8d25: {}", setDailyTimeKey, currentFailure.getMessage());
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
    } catch (Exception currentFailure) {
      FeatureDb.log.warn("[revive] \u8bbe\u7f6e\u6bcf\u65e5\u5931\u8d25: {}", currentFailure.getMessage());
    }
  }

  static long accountIdOf(FeatureDb owner, long accountIdOfId) {
    return queryLong(owner, accountIdOfId, "SELECT account_id FROM game_character WHERE id=?");
  }
}
