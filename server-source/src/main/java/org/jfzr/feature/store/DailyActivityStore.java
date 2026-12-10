package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 每日签到/重置窗口、每日复活石配额与教程屏蔽策略领域存储（Store）。
 * <p>负责账号与角色级 06:00 跨日时间戳读写、每日免费复活石发放与消耗优先级结算、
 * 以及 UI 教程通知静默名单读取。
 */
public final class DailyActivityStore {
  private static final Logger log = LoggerFactory.getLogger(DailyActivityStore.class);
  private final Database database;

  /** 构造每日任务与签到补给领域 Store。 */
  public DailyActivityStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
  }

  /** 读取所有配置为静默不弹窗的 UI 教程 ID 列表。 */
  public List<String> suppressedTutorialNotices() {
    List<String> suppressedIds = new ArrayList<>();
    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement();
        ResultSet resultSet = statement.executeQuery(
            "SELECT tutorial_id FROM ui_tutorial_notice_policy WHERE suppress_notice=1 ORDER BY tutorial_id")) {
      while (resultSet.next()) {
        suppressedIds.add(resultSet.getString(1));
      }
      return suppressedIds;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read UI tutorial notice policy", failure);
    }
  }

  /** 查询角色持有的普通复活石数量。 */
  public long reviveStone(long characterId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT revive_stone FROM game_character WHERE id=?")) {
      statement.setLong(1, characterId);
      try (ResultSet resultSet = statement.executeQuery()) {
        return resultSet.next() ? resultSet.getLong(1) : 0L;
      }
    } catch (Exception failure) {
      log.warn("[revive] 读取失败: {}", failure.getMessage());
      return 0L;
    }
  }

  /** 按营业日刷新角色每日免费复活石额度（同日幂等）。 */
  public long refreshDailyRevive(long characterId, int dailyQuota, String businessDate) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      String previousDate;
      try (PreparedStatement query = connection.prepareStatement("SELECT revive_daily_date FROM game_character WHERE id=?")) {
        query.setLong(1, characterId);
        try (ResultSet resultSet = query.executeQuery()) {
          if (!resultSet.next()) {
            return 0L;
          }
          previousDate = resultSet.getString(1);
        }
      }
      if (businessDate != null && !businessDate.equals(previousDate)) {
        int clampedQuota = Math.max(0, dailyQuota);
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
          update.setInt(1, clampedQuota);
          update.setString(2, businessDate);
          update.setLong(3, characterId);
          update.executeUpdate();
        }
        log.info("[revive] ★每日复活石已发放 {} 个（{}）char={}", dailyQuota, businessDate, characterId);
        txn.commit();
        return (long) clampedQuota;
      }
      txn.commit();
      return this.reviveDaily(characterId);
    } catch (Exception failure) {
      log.warn("[revive] 每日刷新失败: {}", failure.getMessage());
      return 0L;
    }
  }

  /** 查询角色当前剩余的每日免费复活石数量。 */
  public long reviveDaily(long characterId) {
    return this.queryScalarLong(characterId, "SELECT revive_stone_daily FROM game_character WHERE id=?");
  }

  /** 查询角色特权网吧复活石数量。 */
  public long revivePcCafe(long characterId) {
    return this.queryScalarLong(characterId, "SELECT revive_stone_pccafe FROM game_character WHERE id=?");
  }

  /** 消耗一枚复活石（优先扣减每日免费复活石，不足时扣减普通复活石）。 */
  public long[] consumeRevive(long characterId) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      long dailyRemain;
      long normalRemain;
      try (PreparedStatement query = connection.prepareStatement(
          "SELECT revive_stone_daily, revive_stone FROM game_character WHERE id=?")) {
        query.setLong(1, characterId);
        try (ResultSet resultSet = query.executeQuery()) {
          if (!resultSet.next()) {
            return new long[]{0L, 0L};
          }
          dailyRemain = resultSet.getLong(1);
          normalRemain = resultSet.getLong(2);
        }
      }
      if (dailyRemain > 0L) {
        dailyRemain--;
      } else if (normalRemain > 0L) {
        normalRemain--;
      }
      try (PreparedStatement update = connection.prepareStatement(
          "UPDATE game_character SET revive_stone_daily=?, revive_stone=? WHERE id=?")) {
        update.setLong(1, dailyRemain);
        update.setLong(2, normalRemain);
        update.setLong(3, characterId);
        update.executeUpdate();
      }
      log.info("[revive] ★扣减后 每日={} 普通={}", dailyRemain, normalRemain);
      txn.commit();
      return new long[]{dailyRemain, normalRemain};
    } catch (Exception failure) {
      log.warn("[revive] 扣减失败: {}", failure.getMessage());
      return new long[]{0L, 0L};
    }
  }

  /** 按营业日刷新并返回角色每日免费复活石额度（与主干 {@code DailyGrants} 事务语义一致）。 */
  public long dailyRevival(
      long roleId,
      LocalDateTime stamp,
      LocalDate day,
      Function<String, LocalDate> legacyDayParser) {
    try (Connection connection = this.database.open(); WriteTxn txn = new WriteTxn(connection)) {
      long balance;
      LocalDate marker = null;
      try (PreparedStatement query = connection.prepareStatement(
          "SELECT revive_stone_daily,revive_daily_date,daily_time FROM game_character WHERE id=?")) {
        query.setLong(1, roleId);
        try (ResultSet rows = query.executeQuery()) {
          if (!rows.next()) {
            return 0L;
          }
          balance = rows.getLong(1);
          String rawDate = rows.getString(2);
          if (rawDate != null) {
            try {
              marker = LocalDate.parse(rawDate);
            } catch (DateTimeException ignored) {
              // Older installations may only have daily_time populated.
            }
          }
          LocalDate legacyDay = legacyDayParser.apply(rows.getString(3));
          if (legacyDay != null && (marker == null || marker.isBefore(legacyDay))) {
            marker = legacyDay;
          }
        }
      }
      if (marker == null || marker.isBefore(day)) {
        balance = DailyGrants.DAILY_REVIVE;
        try (PreparedStatement update = connection.prepareStatement(
            "UPDATE game_character SET revive_stone_daily=?,revive_daily_date=?,daily_time=? WHERE id=?")) {
          update.setLong(1, balance);
          update.setString(2, day.toString());
          update.setString(
              3, stamp.withNano(0).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          update.setLong(4, roleId);
          if (update.executeUpdate() != 1) {
            throw new SQLException("Missing character");
          }
        }
      }
      txn.commit();
      return balance;
    } catch (SQLException failure) {
      log.warn("[daily] character grant rolled back", failure);
      return 0L;
    }
  }

  private static String safeDailyTable(String tableName) {
    if ("account".equals(tableName) || "game_character".equals(tableName)) {
      return tableName;
    }
    throw new IllegalArgumentException("Unsupported daily_time table: " + tableName);
  }

  /** 读取目标表（{@code account} 或 {@code game_character}）记录的最近每日结算时间戳。 */
  public String dailyTime(String tableName, long recordId) {
    String verifiedTable = safeDailyTable(tableName);
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "SELECT daily_time FROM " + verifiedTable + " WHERE id=?")) {
      statement.setLong(1, recordId);
      try (ResultSet resultSet = statement.executeQuery()) {
        return resultSet.next() ? resultSet.getString(1) : null;
      }
    } catch (Exception failure) {
      log.warn("[daily] 读取 {} 失败: {}", verifiedTable, failure.getMessage());
      return null;
    }
  }

  /** 更新目标表（{@code account} 或 {@code game_character}）的每日结算时间戳。 */
  public void setDailyTime(String tableName, long recordId, String timestamp) {
    String verifiedTable = safeDailyTable(tableName);
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "UPDATE " + verifiedTable + " SET daily_time=? WHERE id=?")) {
      statement.setString(1, timestamp);
      statement.setLong(2, recordId);
      statement.executeUpdate();
    } catch (Exception failure) {
      log.warn("[daily] 写入 {} 失败: {}", verifiedTable, failure.getMessage());
    }
  }

  /** 直接写入角色每日复活石额度与营业日标记。 */
  public void setDailyRevive(long characterId, int dailyQuota, String businessDate) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "UPDATE game_character SET revive_stone_daily=?, revive_daily_date=? WHERE id=?")) {
      statement.setInt(1, Math.max(0, dailyQuota));
      statement.setString(2, businessDate);
      statement.setLong(3, characterId);
      statement.executeUpdate();
    } catch (Exception failure) {
      log.warn("[revive] 设置每日失败: {}", failure.getMessage());
    }
  }

  /** 反查指定角色所属的账号主键。 */
  public long accountIdOf(long characterId) {
    return this.queryScalarLong(characterId, "SELECT account_id FROM game_character WHERE id=?");
  }

  private long queryScalarLong(long recordId, String sql) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, recordId);
      try (ResultSet resultSet = statement.executeQuery()) {
        return resultSet.next() ? resultSet.getLong(1) : 0L;
      }
    } catch (Exception failure) {
      log.warn("[revive] 查询失败: {}", failure.getMessage());
      return 0L;
    }
  }
}
