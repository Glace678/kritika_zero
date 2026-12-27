/* 【模块职责】读取角色与背包容量并执行扩容购买。
 * 【上游入口与下游输出】FeatureHandler 调 purchase，InventoryCapacitySync 用 State 显示等级与格数。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内验证账号拥有者和请求标识，扣款与扩容记录同事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复请求、错误拥有者和余额不足的合成库验证。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;

public final class InventoryCapacityDao {
  private final Database db;

  public InventoryCapacityDao(Database inputDb) {
    this.db = inputDb;
  }

  public InventoryCapacityDao.State state(long stateId) {
    try (Connection connection = this.db.open()) {
      return state(connection, stateId);
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory expansion failed", failure);
    }
  }

  public int capacity(long capacityId, int capacityIndex) {
    try (Connection connection = this.db.open()) {
      return capacity(connection, capacityId, capacityIndex);
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory capacity failed", failure);
    }
  }

  public static InventoryCapacityDao.State state(Connection connection, long stateId)
      throws Exception {
    int level;
    int paidLevel;
    String lookup = "SELECT ch.level,COALESCE(e.paid_expand_level,0) FROM game_character ch"
        + " LEFT JOIN character_inventory_expansion e ON e.character_id=ch.id WHERE ch.id=?";
    try (var query = connection.prepareStatement(lookup)) {
      query.setLong(1, stateId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory character");
        }
        level = rows.getInt(1);
        paidLevel = rows.getInt(2);
      }
    }
    if (org.jfzr.balance.SoloQuality.active(connection)) {
      // These are native expansion IDs (56 / 64); never shrink an already purchased bag.
      paidLevel = Math.max(paidLevel, level >= 15 ? 1002 : 1001);
    }
    return resolveCapacity(connection, level, paidLevel);
  }

  private static State resolveCapacity(Connection connection, int level, int unlocked) throws Exception {
    int slots = 0;
    String sql = "SELECT ExpandLevel,SlotSize,CashInventoryNumber FROM InventoryExtendLevelInfo"
        + " WHERE src_file='GeneralInfo_CN.xml' ORDER BY CAST(SlotSize AS INTEGER)";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        int required = rows.getInt(1);
        int size = rows.getInt(2);
        int purchase = rows.getInt(3);
        if (purchase < 1 && required <= level) {
          unlocked = Math.max(unlocked, required);
        }
        boolean available = purchase < 1 ? required <= unlocked : purchase + 1000 <= unlocked;
        if (available) {
          slots = Math.max(slots, size);
        }
      }
    }
    if (slots < 1) {
      throw new IllegalStateException("Missing configured inventory capacity");
    }
    return new State(unlocked, slots);
  }

  public static int capacity(Connection connection, long characterId, int tab) throws Exception {
    String sql = "SELECT scope FROM inventory_tab_map WHERE tab_value=? AND code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !rows.getString(1).equals("ROLE")) {
          return FeatureConfig.INVENTORY_CAP;
        }
        return state(connection, characterId).slots();
      }
    }
  }

  public Purchase purchase(long role, long account, String requestKey) {
    if (requestKey == null || requestKey.isBlank()) {
      throw new IllegalArgumentException("Expansion request identity is required");
    }
    try (var connection = db.open(); var transaction = connection.createStatement()) {
      transaction.execute("PRAGMA busy_timeout=5000");
      transaction.execute("BEGIN IMMEDIATE");
      try {
        var result = purchaseExpansion(connection, role, account, requestKey);
        transaction.execute(result.changed() ? "COMMIT" : "ROLLBACK");
        return result;
      } catch (Exception failure) {
        TransactionRollback.statement(transaction, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Inventory expansion purchase failed", failure);
    }
  }

  public static record Purchase(
      String code, boolean changed, InventoryCapacityDao.State state, int cash, int productType) {
    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record State(int wireLevel, int slots) {}

  private record Offer(int level, long productId, int price, int type, boolean available) {}

  private static int readExpansionCash(Connection connection, long role, long account) throws Exception {
    String sql = "SELECT a.cash_point FROM game_character ch JOIN account a ON a.id=ch.account_id"
        + " WHERE ch.id=? AND a.id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, role);
      query.setLong(2, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Expansion account ownership mismatch");
        }
        return rows.getInt(1);
      }
    }
  }

  private static Integer recordedProduct(Connection connection, long role, String key) throws Exception {
    String sql = "SELECT p.product_type FROM inventory_expansion_request r"
        + " JOIN inventory_expansion_product e ON e.expand_level=r.expand_level"
        + " JOIN direct_purchase_product p ON p.oid_product=e.oid_product"
        + " WHERE r.character_id=? AND r.request_key=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, role);
      query.setString(2, key);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static Offer nextOffer(Connection connection, int level) throws Exception {
    String sql = "SELECT e.expand_level,e.oid_product,"
        + "CASE WHEN p.discount_price>0 THEN p.discount_price ELSE p.price END,"
        + "p.product_type,p.enabled,p.is_cash_usable FROM inventory_expansion_product e"
        + " LEFT JOIN direct_purchase_product p ON p.oid_product=e.oid_product"
        + " WHERE e.expand_level>? ORDER BY e.expand_level LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, level);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        boolean available = rows.getObject(3) != null && rows.getInt(5) == 1 && rows.getInt(6) == 1;
        return new Offer(rows.getInt(1), rows.getLong(2), rows.getInt(3), rows.getInt(4), available);
      }
    }
  }

  private static Purchase purchaseExpansion(Connection connection, long role, long account, String key)
      throws Exception {
    int cash = readExpansionCash(connection, role, account);
    State before = state(connection, role);
    Integer recorded = recordedProduct(connection, role, key);
    if (recorded != null) {
      return new Purchase("OK", false, before, cash, recorded);
    }
    var offer = nextOffer(connection, before.wireLevel());
    if (offer == null) {
      return new Purchase("MAXIMUM", false, before, cash, 0);
    }
    if (!offer.available()) {
      return new Purchase("UNAVAILABLE", false, before, cash, 0);
    }
    if (cash < offer.price()) {
      return new Purchase("NO_CASH", false, before, cash, offer.type());
    }
    payAndUnlock(connection, role, account, offer);
    writePurchaseReceipts(connection, role, key, offer);
    return new Purchase("OK", true, state(connection, role), cash - offer.price(), offer.type());
  }

  private static void payAndUnlock(Connection connection, long role, long account, Offer offer) throws Exception {
    String debit = "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";
    try (var charge = connection.prepareStatement(debit)) {
      charge.setInt(1, offer.price());
      charge.setLong(2, account);
      charge.setInt(3, offer.price());
      if (charge.executeUpdate() != 1) {
        throw new IllegalStateException("Expansion cash changed during purchase");
      }
    }
    String grant = "INSERT INTO character_inventory_expansion(character_id,paid_expand_level) VALUES(?,?)"
        + " ON CONFLICT(character_id) DO UPDATE SET paid_expand_level="
        + "MAX(paid_expand_level,excluded.paid_expand_level),updated_at=CURRENT_TIMESTAMP";
    try (var expansion = connection.prepareStatement(grant)) {
      expansion.setLong(1, role);
      expansion.setInt(2, offer.level());
      if (expansion.executeUpdate() != 1) {
        throw new IllegalStateException("Inventory expansion level was not saved");
      }
    }
  }

  private static void writePurchaseReceipts(Connection connection, long role, String key, Offer offer)
      throws Exception {
    String sale = "INSERT INTO inventory_expansion_purchase(character_id,expand_level,oid_product,cash_price)"
        + " VALUES(?,?,?,?)";
    try (var entry = connection.prepareStatement(sale)) {
      entry.setLong(1, role);
      entry.setInt(2, offer.level());
      entry.setLong(3, offer.productId());
      entry.setInt(4, offer.price());
      if (entry.executeUpdate() != 1) {
        throw new IllegalStateException("Inventory expansion purchase was not recorded");
      }
    }
    try (var request = connection.prepareStatement("INSERT INTO inventory_expansion_request VALUES(?,?,?)")) {
      request.setLong(1, role);
      request.setString(2, key);
      request.setInt(3, offer.level());
      if (request.executeUpdate() != 1) {
        throw new IllegalStateException("Inventory expansion request was not recorded");
      }
    }
  }
}
