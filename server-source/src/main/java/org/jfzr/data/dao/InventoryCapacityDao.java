/*
 * 【模块职责】读取角色与背包容量并执行扩容购买。
 * 【上游入口与下游输出】FeatureHandler 调 purchase，InventoryCapacitySync 用 State 显示等级与格数。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内验证账号拥有者和请求标识，扣款与扩容记录同事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复请求、错误拥有者和余额不足的合成库验证。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;

public final class InventoryCapacityDao {
  private final Database db;

  public InventoryCapacityDao(Database inputDb) {
    this.db = inputDb;
  }

  public InventoryCapacityDao.State state(long stateId) {
    try {
      InventoryCapacityDao.State currentState;
      try (Connection connection = this.db.open()) {
        currentState = state(connection, stateId);
      }

      return currentState;
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory expansion failed", failure);
    }
  }

  public int capacity(long capacityId, int capacityIndex) {
    try {
      int number;
      try (Connection connection = this.db.open()) {
        number = capacity(connection, capacityId, capacityIndex);
      }

      return number;
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory capacity failed", failure);
    }
  }

  public static InventoryCapacityDao.State state(Connection connection, long stateId)
      throws Exception {
    int number = 0;

    int currentNumber;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.level,COALESCE(e.paid_expand_level,0) FROM game_character ch LEFT JOIN character_inventory_expansion e ON e.character_id=ch.id WHERE ch.id=?")) {
      findGameCharacter.setLong(1, stateId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory character");
        }

        currentNumber = rows.getInt(1);
        number = rows.getInt(2);
      }
    }

    if (org.jfzr.balance.SoloQuality.active(connection)) {
      // These are native expansion IDs (56 / 64); never shrink an already purchased bag.
      number = Math.max(number, currentNumber >= 15 ? 1002 : 1001);
    }
    int localNumber = 0;

    try (Statement statement = connection.createStatement();
        ResultSet currentRows =
            statement.executeQuery(
                "SELECT ExpandLevel,SlotSize,CashInventoryNumber FROM InventoryExtendLevelInfo WHERE src_file='GeneralInfo_CN.xml' ORDER BY CAST(SlotSize AS INTEGER)"); ) {
      while (currentRows.next()) {
        int number2 = currentRows.getInt(1);
        int number3 = currentRows.getInt(2);
        int number4 = currentRows.getInt(3);
        if (number4 < 1 && number2 <= currentNumber) {
          number = Math.max(number, number2);
        }

        if (number4 < 1 && number2 <= number || number4 > 0 && number4 + 1000 <= number) {
          localNumber = Math.max(localNumber, number3);
        }
      }
    }

    if (localNumber < 1) {
      throw new IllegalStateException("Missing configured inventory capacity");
    } else {
      return new InventoryCapacityDao.State(number, localNumber);
    }
  }

  public static int capacity(Connection connection, long capacityId, int capacityIndex)
      throws Exception {
    int number;
    try (PreparedStatement findInventoryTabMap =
        connection.prepareStatement(
            "SELECT scope FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'")) {
      findInventoryTabMap.setInt(1, capacityIndex);

      try (ResultSet rows = findInventoryTabMap.executeQuery()) {
        if (!rows.next()) {
          return FeatureConfig.INVENTORY_CAP;
        }

        number =
            rows.getString(1).equals("ROLE")
                ? state(connection, capacityId).slots()
                : FeatureConfig.INVENTORY_CAP;
      }
    }

    return number;
  }

  public InventoryCapacityDao.Purchase purchase(
      long purchaseId, long inputPurchaseId, String purchaseKey) {
    if (!(purchaseKey != null && !purchaseKey.isBlank())) {
      throw new IllegalArgumentException("Expansion request identity is required");
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      return purchaseExpansionInTransaction(
          connection, statement, purchaseId, inputPurchaseId, purchaseKey);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Inventory expansion purchase failed", currentFailure);
    }
  }

  public static record Purchase(
      String code, boolean changed, InventoryCapacityDao.State state, int cash, int productType) {
    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record State(int wireLevel, int slots) {}

  private static int readExpansionCash(Connection connection, long purchaseId, long inputPurchaseId)
      throws Exception {
    int number;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT a.cash_point FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE ch.id=? AND a.id=?")) {
      findGameCharacter.setLong(1, purchaseId);
      findGameCharacter.setLong(2, inputPurchaseId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Expansion account ownership mismatch");
        }

        number = rows.getInt(1);
      }
    }

    return number;
  }

  private static InventoryCapacityDao.Purchase findExistingExpansionPurchase(
      Connection connection,
      Statement statement,
      long purchaseId,
      String purchaseKey,
      InventoryCapacityDao.State currentState,
      int number)
      throws Exception {
    try (PreparedStatement findInventoryExpansionRequest =
        connection.prepareStatement(
            "SELECT p.product_type FROM inventory_expansion_request r JOIN inventory_expansion_product e ON e.expand_level=r.expand_level JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE r.character_id=? AND r.request_key=?")) {
      findInventoryExpansionRequest.setLong(1, purchaseId);
      findInventoryExpansionRequest.setString(2, purchaseKey);

      try (ResultSet currentRows = findInventoryExpansionRequest.executeQuery()) {
        if (currentRows.next()) {
          InventoryCapacityDao.Purchase currentPurchase =
              new InventoryCapacityDao.Purchase(
                  "OK", false, currentState, number, currentRows.getInt(1));
          statement.execute("ROLLBACK");
          return currentPurchase;
        }
      }
    }
    return null;
  }

  private static void chargeAndRecordExpansion(
      Connection connection,
      long purchaseId,
      long inputPurchaseId,
      String purchaseKey,
      int currentNumber,
      long identifier,
      int localNumber)
      throws Exception {
    try (PreparedStatement updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?")) {
      updateAccount.setInt(1, localNumber);
      updateAccount.setLong(2, inputPurchaseId);
      updateAccount.setInt(3, localNumber);
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException("Expansion cash changed during purchase");
      }
    }

    try (PreparedStatement insertCharacterInventoryExpansion =
        connection.prepareStatement(
            "INSERT INTO character_inventory_expansion(character_id,paid_expand_level) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET paid_expand_level=MAX(paid_expand_level,excluded.paid_expand_level),updated_at=CURRENT_TIMESTAMP")) {
      insertCharacterInventoryExpansion.setLong(1, purchaseId);
      insertCharacterInventoryExpansion.setInt(2, currentNumber);
      insertCharacterInventoryExpansion.executeUpdate();
    }

    try (PreparedStatement insertInventoryExpansionPurchase =
        connection.prepareStatement(
            "INSERT INTO inventory_expansion_purchase(character_id,expand_level,oid_product,cash_price) VALUES(?,?,?,?)")) {
      insertInventoryExpansionPurchase.setLong(1, purchaseId);
      insertInventoryExpansionPurchase.setInt(2, currentNumber);
      insertInventoryExpansionPurchase.setLong(3, identifier);
      insertInventoryExpansionPurchase.setInt(4, localNumber);
      insertInventoryExpansionPurchase.executeUpdate();
    }

    try (PreparedStatement insertInventoryExpansionRequest =
        connection.prepareStatement("INSERT INTO inventory_expansion_request VALUES(?,?,?)")) {
      insertInventoryExpansionRequest.setLong(1, purchaseId);
      insertInventoryExpansionRequest.setString(2, purchaseKey);
      insertInventoryExpansionRequest.setInt(3, currentNumber);
      insertInventoryExpansionRequest.executeUpdate();
    }
  }

  private static InventoryCapacityDao.Purchase purchaseExpansionInTransaction(
      Connection connection,
      Statement statement,
      long purchaseId,
      long inputPurchaseId,
      String purchaseKey)
      throws Exception {
    try {
      int number = readExpansionCash(connection, purchaseId, inputPurchaseId);
      InventoryCapacityDao.State currentState = state(connection, purchaseId);

      InventoryCapacityDao.Purchase currentPurchase =
          findExistingExpansionPurchase(
              connection, statement, purchaseId, purchaseKey, currentState, number);
      if (currentPurchase != null) {
        return currentPurchase;
      }

      int currentNumber;
      int localNumber;
      int number2;
      long identifier;
      try (PreparedStatement findInventoryExpansionProduct =
          connection.prepareStatement(
              "SELECT e.expand_level,e.oid_product,CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END,p.product_type,p.enabled,p.is_cash_usable FROM inventory_expansion_product e LEFT JOIN direct_purchase_product p ON p.oid_product=e.oid_product WHERE e.expand_level>? ORDER BY e.expand_level LIMIT 1")) {
        findInventoryExpansionProduct.setInt(1, currentState.wireLevel());

        try (ResultSet localRows = findInventoryExpansionProduct.executeQuery()) {
          if (!localRows.next()) {
            statement.execute("ROLLBACK");
            return new InventoryCapacityDao.Purchase("MAXIMUM", false, currentState, number, 0);
          }

          if (localRows.getObject(3) == null
              || localRows.getInt(5) != 1
              || localRows.getInt(6) != 1) {
            statement.execute("ROLLBACK");
            return new InventoryCapacityDao.Purchase("UNAVAILABLE", false, currentState, number, 0);
          }

          currentNumber = localRows.getInt(1);
          identifier = localRows.getLong(2);
          localNumber = localRows.getInt(3);
          number2 = localRows.getInt(4);
        }
      }

      if (number < localNumber) {
        statement.execute("ROLLBACK");
        return new InventoryCapacityDao.Purchase("NO_CASH", false, currentState, number, number2);
      } else {
        chargeAndRecordExpansion(
            connection,
            purchaseId,
            inputPurchaseId,
            purchaseKey,
            currentNumber,
            identifier,
            localNumber);
        InventoryCapacityDao.State localState = state(connection, purchaseId);
        statement.execute("COMMIT");
        return new InventoryCapacityDao.Purchase(
            "OK", true, localState, number - localNumber, number2);
      }
    } catch (Exception failure) {
      statement.execute("ROLLBACK");
      throw failure;
    }
  }
}
