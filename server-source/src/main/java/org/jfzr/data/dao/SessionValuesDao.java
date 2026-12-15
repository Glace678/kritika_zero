/*
 * 【模块职责】汇总角色体力和账号会话状态，并处理染色点购买。
 * 【上游入口与下游输出】RoleBusinessFrames 与 LoginBusinessFrames 读取展示，DyePointService 传购买请求。
 * 【线程模型与不变量】按业务日维护体力，购买入口 BEGIN IMMEDIATE 内绑定账号键与产品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟账号验证跨日、未知商品和余额不足，不接触真实凭据或余额。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;

public final class SessionValuesDao {
  private final Database db;

  public SessionValuesDao(Database inputDb) {
    this.db = inputDb;
  }

  public SessionValuesDao.Fatigue fatigue(long fatigueId, VipEffectsDao.Active active) {
    return this.fatigue(fatigueId, active, DailyGrants.businessDay());
  }

  public SessionValuesDao.Fatigue fatigue(
      long fatigueId, VipEffectsDao.Active active, LocalDate localDate) {
    try (Connection connection = this.db.open()) {
      SessionValuesDao.Fatigue currentFatigue;

      try (PreparedStatement insertCharacterFatigue =
          connection.prepareStatement(
              "INSERT INTO character_fatigue(character_id,business_day) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET business_day=excluded.business_day,base_spent=0,membership_spent=0 WHERE character_fatigue.business_day<>excluded.business_day")) {
        insertCharacterFatigue.setLong(1, fatigueId);
        insertCharacterFatigue.setString(2, localDate.toString());
        insertCharacterFatigue.executeUpdate();
      }

      try (PreparedStatement findCharacterFatigue =
          connection.prepareStatement(
              "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1")) {
        findCharacterFatigue.setLong(1, fatigueId);

        try (ResultSet rows = findCharacterFatigue.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing fatigue rule");
          }

          int number = rows.getInt(1);
          int currentNumber = rows.getInt(2);
          int localNumber = rows.getInt(3);
          int number2 = readVipBonusFatigue(active, connection);

          if (this.db.solo().enabled()) {
            currentNumber = 0;
            localNumber = 0;
          }
          currentFatigue =
              new SessionValuesDao.Fatigue(
                  Math.max(0, number - currentNumber),
                  number2 < 0 ? -1 : Math.max(0, number2 - localNumber),
                  number,
                  number2,
                  Math.addExact(currentNumber, localNumber));
        }
      }

      return currentFatigue;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read character fatigue failed", sqlFailure);
    }
  }

  private int readVipBonusFatigue(VipEffectsDao.Active active, Connection connection)
      throws SQLException {
    int number2 = -1;
    if (active.membership()) {
      try (PreparedStatement findVipFatigueRule =
          connection.prepareStatement(
              "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?")) {
        findVipFatigueRule.setInt(1, active.level());

        try (ResultSet currentRows = findVipFatigueRule.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Missing VIP fatigue rule");
          }

          number2 = currentRows.getInt(1);
        }
      }
    }
    return number2;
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

  public int dyePoints(long dyePointsId) {
    try {
      int number;
      try (Connection connection = this.db.open()) {
        number = dyePoints(connection, dyePointsId);
      }

      return number;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read dye points failed", sqlFailure);
    }
  }

  private static int dyePoints(Connection connection, long dyePointsId) throws SQLException {
    int number;
    try (PreparedStatement findAccountDyePoint =
        connection.prepareStatement("SELECT points FROM account_dye_point WHERE account_id=?")) {
      findAccountDyePoint.setLong(1, dyePointsId);

      try (ResultSet rows = findAccountDyePoint.executeQuery()) {
        number = rows.next() ? rows.getInt(1) : 0;
      }
    }

    return number;
  }

  public SessionValuesDao.DyePurchase buyDye(long buyDyeId, long inputBuyDyeId) {
    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {

      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      return buyDyeInTransaction(connection, statement, buyDyeId, inputBuyDyeId);

    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Purchase dye points failed", sqlFailure);
    }
  }

  private void debitDyeCurrency(Connection connection, int localNumber, long buyDyeId, int addExact)
      throws SQLException {
    try (PreparedStatement updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?")) {
      updateAccount.setInt(1, localNumber);
      updateAccount.setLong(2, buyDyeId);
      updateAccount.setInt(3, localNumber);
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase cash changed");
      }
    }

    try (PreparedStatement insertAccountDyePoint =
        connection.prepareStatement(
            "INSERT INTO account_dye_point VALUES(?,?) ON CONFLICT(account_id) DO UPDATE SET points=excluded.points")) {
      insertAccountDyePoint.setLong(1, buyDyeId);
      insertAccountDyePoint.setInt(2, addExact);
      insertAccountDyePoint.executeUpdate();
    }
  }

  public static record DyePurchase(boolean success, int before, int after, int price, int cash) {}

  public static record Fatigue(
      int base, int membership, int baseMax, int membershipMax, int spent) {}

  private static int readDyeAccountCash(Connection connection, long buyDyeId) throws SQLException {
    int number;
    try (PreparedStatement findAccount =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      findAccount.setLong(1, buyDyeId);

      try (ResultSet rows = findAccount.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown purchase account");
        }

        number = rows.getInt(1);
      }
    }

    return number;
  }

  private SessionValuesDao.DyePurchase buyDyeInTransaction(
      Connection connection, Statement statement, long buyDyeId, long inputBuyDyeId)
      throws SQLException {
    try {
      int currentDyePoints = dyePoints(connection, buyDyeId);

      int number = readDyeAccountCash(connection, buyDyeId);
      int currentNumber;
      int localNumber;
      try (PreparedStatement findDyePointProduct =
          connection.prepareStatement(
              "SELECT d.points,CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END FROM dye_point_product d JOIN direct_purchase_product p ON p.oid_product=d.oid_product WHERE d.oid_product=? AND p.enabled=1 AND p.is_cash_usable=1")) {
        findDyePointProduct.setLong(1, inputBuyDyeId);

        try (ResultSet currentRows = findDyePointProduct.executeQuery()) {
          if (!currentRows.next()) {
            statement.execute("ROLLBACK");
            return new SessionValuesDao.DyePurchase(
                false, currentDyePoints, currentDyePoints, 0, number);
          }

          currentNumber = currentRows.getInt(1);
          localNumber = currentRows.getInt(2);
        }
      }

      if (localNumber >= 0
          && currentNumber > 0
          && number >= localNumber
          && (long) currentDyePoints + (long) currentNumber <= 2147483647L) {
        int addExact = Math.addExact(currentDyePoints, currentNumber);

        debitDyeCurrency(connection, localNumber, buyDyeId, addExact);

        try (PreparedStatement insertDyePointPurchase =
            connection.prepareStatement(
                "INSERT INTO dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points) VALUES(?,?,?,?,?,?)")) {
          insertDyePointPurchase.setLong(1, buyDyeId);
          insertDyePointPurchase.setLong(2, inputBuyDyeId);
          insertDyePointPurchase.setInt(3, localNumber);
          insertDyePointPurchase.setInt(4, currentNumber);
          insertDyePointPurchase.setInt(5, currentDyePoints);
          insertDyePointPurchase.setInt(6, addExact);
          insertDyePointPurchase.executeUpdate();
        }

        statement.execute("COMMIT");
        return new SessionValuesDao.DyePurchase(
            true, currentDyePoints, addExact, localNumber, number - localNumber);
      }

      statement.execute("ROLLBACK");
      return new SessionValuesDao.DyePurchase(false, currentDyePoints, currentDyePoints, 0, number);
    } catch (Exception failure) {
      statement.execute("ROLLBACK");
      throw failure;
    }
  }
}
