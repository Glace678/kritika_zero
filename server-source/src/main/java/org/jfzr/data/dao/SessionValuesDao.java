/* 【模块职责】汇总角色体力和账号会话状态，并处理染色点购买。
 * 【上游入口与下游输出】RoleBusinessFrames 与 LoginBusinessFrames 读取展示，DyePointService 传购买请求。
 * 【线程模型与不变量】按业务日维护体力，购买入口 BEGIN IMMEDIATE 内绑定账号键与产品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟账号验证跨日、未知商品和余额不足，不接触真实凭据或余额。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;

public final class SessionValuesDao {
  private final Database db;

  public SessionValuesDao(Database inputDb) {
    this.db = inputDb;
  }

  public SessionValuesDao.Fatigue fatigue(long fatigueId, VipEffectsDao.Active active) {
    return this.fatigue(fatigueId, active, DailyGrants.businessDay());
  }

  public Fatigue fatigue(long character, VipEffectsDao.Active active, LocalDate day) {
    try (var connection = db.open()) {
      resetFatigueDay(connection, character, day);
      return readFatigue(connection, character, active);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character fatigue failed", failure);
    }
  }

  public static boolean consumeFatigue(
      Connection connection, long character, VipEffectsDao.Active active, LocalDate day, int cost)
      throws SQLException {
    if (cost <= 0) {
      return true;
    }
    resetFatigueDay(connection, character, day);
    int baseMax;
    int baseSpent;
    int memberSpent;
    String querySql =
        "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
            + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(querySql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        baseMax = rows.getInt(1);
        baseSpent = rows.getInt(2);
        memberSpent = rows.getInt(3);
      }
    }
    int memberMax = readVipBonusFatigue(active, connection);
    int baseAvail = Math.max(0, baseMax - baseSpent);
    int memberAvail = memberMax < 0 ? 0 : Math.max(0, memberMax - memberSpent);
    if ((long) baseAvail + memberAvail < cost) {
      return false;
    }
    int baseDelta = Math.min(baseAvail, cost);
    int memberDelta = cost - baseDelta;
    return applyFatigueSpend(
        connection, character, day, baseDelta, memberDelta, baseMax, memberMax);
  }

  private static boolean applyFatigueSpend(
      Connection connection,
      long character,
      LocalDate day,
      int baseDelta,
      int memberDelta,
      int baseMax,
      int memberMax)
      throws SQLException {
    String sql =
        "UPDATE character_fatigue SET base_spent=base_spent+?,membership_spent=membership_spent+? "
            + "WHERE character_id=? AND business_day=? AND base_spent+?<=? "
            + "AND (?=0 OR membership_spent+?<=?)";
    try (var update = connection.prepareStatement(sql)) {
      update.setInt(1, baseDelta);
      update.setInt(2, memberDelta);
      update.setLong(3, character);
      update.setString(4, day.toString());
      update.setInt(5, baseDelta);
      update.setInt(6, baseMax);
      update.setInt(7, memberDelta);
      update.setInt(8, memberDelta);
      update.setInt(9, Math.max(0, memberMax));
      return update.executeUpdate() == 1;
    }
  }

  private static void resetFatigueDay(Connection connection, long character, LocalDate day) throws SQLException {
    // A request started before midnight can arrive after the new day has already spent fatigue.
    String sql = """
        INSERT INTO character_fatigue(character_id,business_day) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET business_day=excluded.business_day,base_spent=0,membership_spent=0
        WHERE character_fatigue.business_day<excluded.business_day
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, day.toString());
      update.executeUpdate();
    }
  }

  private Fatigue readFatigue(Connection connection, long character, VipEffectsDao.Active active)
      throws SQLException {
    String sql = "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
        + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        int baseMax = rows.getInt(1);
        int baseSpent = rows.getInt(2);
        int memberSpent = rows.getInt(3);
        int memberMax = readVipBonusFatigue(active, connection);
        if (db.solo().enabled()) {
          baseSpent = 0;
          memberSpent = 0;
        }
        int member = memberMax < 0 ? -1 : Math.max(0, memberMax - memberSpent);
        return new Fatigue(Math.max(0, baseMax - baseSpent), member, baseMax, memberMax,
            Math.addExact(baseSpent, memberSpent));
      }
    }
  }

  private static int readVipBonusFatigue(VipEffectsDao.Active active, Connection connection) throws SQLException {
    if (!active.membership()) {
      return -1;
    }
    String sql = "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r "
        + "ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, active.level());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing VIP fatigue rule");
        }
        return rows.getInt(1);
      }
    }
  }

  public int secondPasswordState(long secondPasswordStateId) {
    try {
      int number;
      try (Connection connection = this.db.open();
          PreparedStatement findAccountSecondaryPasswordState =
              connection.prepareStatement(
                  "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?"); ) {
        findAccountSecondaryPasswordState.setLong(1, secondPasswordStateId);

        try (ResultSet rows = findAccountSecondaryPasswordState.executeQuery()) {
          number = rows.next() && rows.getInt(1) != 0 ? 0 : 3;
        }
      }

      return number;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read account secondary-password state failed", sqlFailure);
    }
  }

  public static void ensureSecurityOption(Connection connection, long ensureSecurityOptionId)
      throws SQLException {
    try (PreparedStatement updateAccountProtocolOption =
        connection.prepareStatement(
            "UPDATE account_protocol_option SET json_value=json_insert(json_value,'$.OP[#]',json_object('Name','SecondPassword_NotUse','Value','true')),updated_at=CURRENT_TIMESTAMP WHERE account_id=? AND NOT EXISTS(SELECT 1 FROM account_secondary_password_state s WHERE s.account_id=? AND s.is_configured=1) AND NOT EXISTS(SELECT 1 FROM json_each(account_protocol_option.json_value,'$.OP') WHERE json_extract(value,'$.Name')='SecondPassword_NotUse')")) {
      updateAccountProtocolOption.setLong(1, ensureSecurityOptionId);
      updateAccountProtocolOption.setLong(2, ensureSecurityOptionId);
      updateAccountProtocolOption.executeUpdate();
    }
  }

  public int dyePoints(long account) {
    try (var connection = db.open()) {
      return dyePoints(connection, account);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read dye points failed", failure);
    }
  }

  private static int dyePoints(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT points FROM account_dye_point WHERE account_id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  public DyePurchase buyDye(long account, long product) {
    try (var connection = db.open(); var write = WriteTxn.withFiveSecondWait(connection)) {
      int before = dyePoints(connection, account);
      int cash = readDyeAccountCash(connection, account);
      var offer = dyeOffer(connection, product);
      if (offer == null || offer.price < 0 || offer.points <= 0 || cash < offer.price
          || (long) before + offer.points > Integer.MAX_VALUE) {
        return new DyePurchase(false, before, before, 0, cash);
      }
      int after = Math.addExact(before, offer.points);
      debitDyeCurrency(connection, account, offer.price, after);
      recordDyePurchase(connection, account, product, offer, before, after);
      write.commit();
      return new DyePurchase(true, before, after, offer.price, cash - offer.price);
    } catch (SQLException failure) {
      throw new IllegalStateException("Purchase dye points failed", failure);
    }
  }

  private static int readDyeAccountCash(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown purchase account");
        }
        return rows.getInt(1);
      }
    }
  }

  private record DyeOffer(int points, int price) {}

  private static DyeOffer dyeOffer(Connection connection, long product) throws SQLException {
    String sql = """
        SELECT d.points,CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END
        FROM dye_point_product d JOIN direct_purchase_product p ON p.oid_product=d.oid_product
        WHERE d.oid_product=? AND p.enabled=1 AND p.is_cash_usable=1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, product);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new DyeOffer(rows.getInt(1), rows.getInt(2)) : null;
      }
    }
  }

  private static void debitDyeCurrency(Connection connection, long account, int price, int after)
      throws SQLException {
    String debit = "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";
    try (var update = connection.prepareStatement(debit)) {
      update.setInt(1, price);
      update.setLong(2, account);
      update.setInt(3, price);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase cash changed");
      }
    }
    String credit = "INSERT INTO account_dye_point VALUES(?,?) "
        + "ON CONFLICT(account_id) DO UPDATE SET points=excluded.points";
    try (var update = connection.prepareStatement(credit)) {
      update.setLong(1, account);
      update.setInt(2, after);
      update.executeUpdate();
    }
  }

  private static void recordDyePurchase(Connection connection, long account, long product,
      DyeOffer offer, int before, int after) throws SQLException {
    String sql = "INSERT INTO dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points)"
        + " VALUES(?,?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, account);
      insert.setLong(2, product);
      insert.setInt(3, offer.price);
      insert.setInt(4, offer.points);
      insert.setInt(5, before);
      insert.setInt(6, after);
      insert.executeUpdate();
    }
  }

  public record DyePurchase(boolean success, int before, int after, int price, int cash) {}

  public record Fatigue(int base, int membership, int baseMax, int membershipMax, int spent) {}
}
