/* 【模块职责】计算当前有效会员状态及对应属性修正。
 * 【上游入口与下游输出】PlayerStatusCalculator、RoleBusinessFrames 和 SessionValuesDao 查询 Active。
 * 【线程模型与不变量】一调用复用连接读取有效期限和层级；过期时返回空效果，不修改权益。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖缺角色情形、过期与有效档，不能把已存 VIP 点数等同生效。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;

public final class VipEffectsDao {
  private final Database db;

  public VipEffectsDao(Database inputDb) {
    this.db = inputDb;
  }

  private static boolean hasTable(Connection connection, String table) throws Exception {
    try (PreparedStatement ps = connection.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public VipEffectsDao.Active activeForCharacter(long activeForCharacterId) {
    try (Connection connection = this.db.open()) {
      if (!hasTable(connection, "account_vip") || !hasTable(connection, "vip_level_rule")) {
        return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
      }
      try (PreparedStatement findVipLevelRule =
            connection.prepareStatement(
                "SELECT ch.account_id, a.membership_expire, COALESCE((SELECT r.level FROM vip_level_rule r WHERE r.min_point<=COALESCE(a.vip_point,0) ORDER BY r.min_point DESC LIMIT 1),1) FROM game_character ch LEFT JOIN account_vip a ON a.account_id=ch.account_id WHERE ch.id=?"); ) {
      VipEffectsDao.Active currentActive;

      findVipLevelRule.setLong(1, activeForCharacterId);

      try (ResultSet rows = findVipLevelRule.executeQuery()) {
        if (!rows.next()) {
          return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
        }

        String effectiveMembership =
            org.jfzr.balance.SoloQuality.effectiveMembership(
                connection, this.db.solo(), rows.getLong(1), rows.getString(2));
        LocalDateTime localDateTime = FeaturePackets.parseExpire(effectiveMembership);
        boolean enabled = localDateTime != null && localDateTime.isAfter(LocalDateTime.now());
        int number = rows.getInt(3);
        if (!enabled) {
          return new VipEffectsDao.Active(number, step(connection, number), false, Map.of());
        }

        LinkedHashMap orderedLookup = readActiveVipEffects(connection, number);

        currentActive =
            new VipEffectsDao.Active(
                number, step(connection, number), true, Map.copyOf(orderedLookup));
      }

      return currentActive;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Read active VIP effects failed for character " + activeForCharacterId, failure);
    }
  }

  private LinkedHashMap readActiveVipEffects(Connection connection, int number) throws Exception {
    if (!hasTable(connection, "vip_effect_status")) {
      return new LinkedHashMap<>();
    }
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try (PreparedStatement findVipEffectStatus =
        connection.prepareStatement(
            "SELECT e.status_key,e.status_value FROM vip_effect_status e JOIN vip_level_rule r ON r.tier=e.vip_step AND r.sub=e.step_level WHERE r.level=? ORDER BY e.status_key")) {
      findVipEffectStatus.setInt(1, number);

      try (ResultSet currentRows = findVipEffectStatus.executeQuery()) {
        while (currentRows.next()) {
          orderedLookup.put(currentRows.getString(1), currentRows.getDouble(2));
        }
      }
    }
    return orderedLookup;
  }

  public Set<String> allStatusKeys() {
    try (Connection connection = this.db.open()) {
      if (!hasTable(connection, "vip_effect_status")) {
        return Set.of();
      }
      TreeSet<String> sortedMembers = new TreeSet<>();
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT DISTINCT status_key FROM vip_effect_status ORDER BY status_key")) {
        while (rows.next()) {
          sortedMembers.add(rows.getString(1));
        }
      }
      return Set.copyOf(sortedMembers);
    } catch (Exception failure) {
      throw new IllegalStateException("Read VIP status keys failed", failure);
    }
  }

  private static String step(Connection connection, int stepIndex) throws Exception {
    String text;
    try (PreparedStatement findVipLevelRule =
        connection.prepareStatement("SELECT tier FROM vip_level_rule WHERE level=?")) {
      findVipLevelRule.setInt(1, stepIndex);

      try (ResultSet rows = findVipLevelRule.executeQuery()) {
        text = rows.next() ? rows.getString(1) : "BRONZE";
      }
    }

    return text;
  }

  public static record Active(
      int level, String step, boolean membership, Map<String, Double> statuses) {}
}
