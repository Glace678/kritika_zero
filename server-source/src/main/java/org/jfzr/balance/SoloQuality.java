// 【模块职责】持久化单机模式开关并计算符合条件的账号会员视图。
// 【上游入口与下游输出】GameContext 激活；GatewayHandler、VipEffectsDao 读取 solo_runtime_policy 与同账号角色。
// 【线程模型与不变量】运行开关在数据库存储；会员投影不改底层会员状态，已删除角色不作资格证据。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更资格先核对账号、门槛与关闭档回归，不把投影当充值动作。

package org.jfzr.balance;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;

public final class SoloQuality {
  private SoloQuality() {}

  public static void activate(Database db) {
    try (var connection = db.open();
        var insertSoloRuntimePolicy =
            connection.prepareStatement(
                "INSERT INTO solo_runtime_policy(id,enabled) VALUES(1,?) ON CONFLICT(id) DO UPDATE SET enabled=excluded.enabled")) {
      insertSoloRuntimePolicy.setInt(1, db.solo().enabled() ? 1 : 0);
      insertSoloRuntimePolicy.executeUpdate();
      SoloProgressionPolicy.init(connection, db.solo().enabled());
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot apply local balance profile", sqlFailure);
    }
  }

  public static boolean active(Connection connection) throws SQLException {
    // Legacy probes may open a pre-migration DB directly.
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='solo_runtime_policy'")) {
      if (!rows.next()) {
        return false;
      }
    }
    try (var currentStatement = connection.createStatement();
        var currentRows =
            currentStatement.executeQuery("SELECT enabled FROM solo_runtime_policy WHERE id=1")) {
      return currentRows.next() && currentRows.getInt(1) == 1;
    }
  }

  public static String effectiveMembership(Database db, long acct, String actual) {
    if (!db.solo().enabled()) {
      return actual;
    }

    try (var connection = db.open()) {
      return effectiveMembership(connection, db.solo(), acct, actual);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read earned membership", sqlFailure);
    }
  }

  public static String effectiveMembership(
      Connection connection, SoloBalance rules, long account, String actual) throws SQLException {
    if (!rules.enabled()) {
      return actual;
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT 1 FROM game_character WHERE account_id=? AND level>=? AND delete_at IS NULL LIMIT 1")) {
      findGameCharacter.setLong(1, account);
      findGameCharacter.setInt(2, rules.membershipLevel());
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          return actual;
        }
      }
    }
    // A virtual entitlement, never overwrite a purchased expiry. Returning to vanilla restores it.
    var end = LocalDateTime.now().plusDays(31).withNano(0);
    var paid = FeaturePackets.parseExpire(actual);
    if (paid != null && paid.isAfter(end)) {
      return actual;
    }

    return end.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
  }
}
