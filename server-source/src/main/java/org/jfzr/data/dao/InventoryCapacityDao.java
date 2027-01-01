/* 【模块职责】读取角色与背包容量并执行扩容购买。
 * 【上游入口与下游输出】FeatureHandler 调 purchase，InventoryCapacitySync 用 State 显示等级与格数。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内验证账号拥有者和请求标识，扣款与扩容记录同事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用重复请求、错误拥有者和余额不足的合成库验证。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.protocol.RoleProtocolDefaults;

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
    if (tab < 0) {
      return 0;
    }
    String sql = "SELECT scope FROM inventory_tab_map WHERE tab_value=?"
        + " AND code IS NOT NULL AND TRIM(code)<>'' AND UPPER(TRIM(code))<>'PENDING' LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, tab);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        String scope = rows.getString(1);
        if (scope == null || scope.isBlank()) {
          return 0;
        }
        if ("ROLE".equalsIgnoreCase(scope.trim())) {
          return state(connection, characterId).slots();
        }
        return Math.max(0, FeatureConfig.INVENTORY_CAP);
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

  private record Offer(int level, long productId, int type, boolean available, DirectPolicy policy) {
    int price() {
      return policy.effectivePrice();
    }
  }

  record DirectPolicy(
      int price, int discountPrice, int effectivePrice, int usableClass, long salePeriodMicros,
      String limitWeek, String limitTime, int isBuyableVip, int accountMaxQuantity,
      int purchaseInterval, int limitProductCount, int soldCount, boolean hasSoldCountColumn) {}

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
    Set<String> cols = tableColumns(connection, "direct_purchase_product");
    String sql = "SELECT e.expand_level,e.oid_product,p.price,p.discount_price,p.product_type,"
        + "p.enabled,p.is_cash_usable," + policySelectColumns(cols)
        + " FROM inventory_expansion_product e"
        + " LEFT JOIN direct_purchase_product p ON p.oid_product=e.oid_product"
        + " WHERE e.expand_level>? ORDER BY e.expand_level LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, level);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        boolean hasProduct = rows.getObject(3) != null;
        int price = hasProduct ? rows.getInt(3) : 0;
        int discountPrice = hasProduct ? rows.getInt(4) : 0;
        DirectPolicy policy = hasProduct
            ? readDirectPolicy(rows, 8, price, discountPrice, cols.contains("sold_count"))
            : null;
        boolean available = hasProduct && rows.getInt(6) == 1 && rows.getInt(7) == 1
            && policy.effectivePrice() > 0;
        return new Offer(rows.getInt(1), rows.getLong(2), rows.getInt(5), available, policy);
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
    if (!offer.available()
        || !isDirectPolicyAllowed(connection, offer.policy(), account, role, offer.productId(), true)) {
      return new Purchase("UNAVAILABLE", false, before, cash, 0);
    }
    if (cash < offer.price()) {
      return new Purchase("NO_CASH", false, before, cash, offer.type());
    }
    if (!reserveDirectStock(connection, offer.productId(), offer.policy())) {
      return new Purchase("UNAVAILABLE", false, before, cash, 0);
    }
    payAndUnlock(connection, role, account, key, offer, cash - offer.price());
    writePurchaseReceipts(connection, role, key, offer);
    return new Purchase("OK", true, state(connection, role), cash - offer.price(), offer.type());
  }

  private static void payAndUnlock(
      Connection connection, long role, long account, String key, Offer offer, int cashAfter)
      throws Exception {
    String debit = "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";
    try (var charge = connection.prepareStatement(debit)) {
      charge.setInt(1, offer.price());
      charge.setLong(2, account);
      charge.setInt(3, offer.price());
      if (charge.executeUpdate() != 1) {
        throw new IllegalStateException("Expansion cash changed during purchase");
      }
    }
    org.jfzr.economy.zenith.CashPointJournal.consume(
        connection, 0x0591, "inventory-expand:" + role + ":" + key, account, "inventory_expand",
        offer.price(), 0L, cashAfter, 0L);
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

  static int resolveEffectivePrice(int price, int discountPrice) {
    if (price <= 0 || discountPrice < 0 || discountPrice > price) {
      return 0;
    }
    return discountPrice > 0 ? discountPrice : price;
  }

  static Set<String> tableColumns(Connection connection, String table) throws SQLException {
    Set<String> columns = new HashSet<>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        columns.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return columns;
  }

  static String policySelectColumns(Set<String> cols) {
    return selectCol(cols, "usable_class", "0") + ","
        + selectCol(cols, "sale_period_micros", "0") + ","
        + selectCol(cols, "limit_week", "''") + ","
        + selectCol(cols, "limit_time", "''") + ","
        + selectCol(cols, "is_buyable_vip", "0") + ","
        + selectCol(cols, "account_max_quantity", "0") + ","
        + selectCol(cols, "purchase_interval", "0") + ","
        + selectCol(cols, "limit_product_count", "0") + ","
        + selectCol(cols, "sold_count", "0");
  }

  private static String selectCol(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "p." + name : fallback;
  }

  static DirectPolicy readDirectPolicy(
      ResultSet rows, int firstIndex, int price, int discountPrice, boolean hasSoldCount)
      throws SQLException {
    return new DirectPolicy(
        price,
        discountPrice,
        resolveEffectivePrice(price, discountPrice),
        rows.getInt(firstIndex),
        rows.getLong(firstIndex + 1),
        rows.getString(firstIndex + 2),
        rows.getString(firstIndex + 3),
        rows.getInt(firstIndex + 4),
        rows.getInt(firstIndex + 5),
        rows.getInt(firstIndex + 6),
        rows.getInt(firstIndex + 7),
        rows.getInt(firstIndex + 8),
        hasSoldCount);
  }

  static boolean isDirectPolicyAllowed(
      Connection connection,
      DirectPolicy policy,
      long accountId,
      long characterId,
      long oidProduct,
      boolean expansion)
      throws SQLException {
    if (policy == null || policy.effectivePrice() <= 0 || policy.purchaseInterval() != 0
        || policy.accountMaxQuantity() < 0 || policy.limitProductCount() < 0) {
      return false;
    }
    if (policy.limitProductCount() > 0
        && (!policy.hasSoldCountColumn() || policy.soldCount() >= policy.limitProductCount())) {
      return false;
    }
    LocalDateTime now = LocalDateTime.now();
    if (policy.salePeriodMicros() < 0
        || (policy.salePeriodMicros() > 0
            && policy.salePeriodMicros() < RoleProtocolDefaults.micros(now))) {
      return false;
    }
    if (!SessionValuesDao.withinLimitWeek(policy.limitWeek(), now.getDayOfWeek())
        || !SessionValuesDao.withinLimitTime(policy.limitTime(), now.toLocalTime())) {
      return false;
    }
    if (policy.isBuyableVip() != 0 && !hasActiveVip(connection, accountId, now)) {
      return false;
    }
    if (policy.usableClass() != 0
        && !matchesUsableClass(connection, accountId, characterId, policy.usableClass())) {
      return false;
    }
    return policy.accountMaxQuantity() == 0
        || withinAccountLimit(connection, accountId, oidProduct, policy.accountMaxQuantity(), expansion);
  }

  static boolean reserveDirectStock(Connection connection, long oidProduct, DirectPolicy policy)
      throws SQLException {
    if (policy.limitProductCount() <= 0) {
      return true;
    }
    if (!policy.hasSoldCountColumn()) {
      return false;
    }
    String sql = "UPDATE direct_purchase_product SET sold_count=COALESCE(sold_count,0)+1"
        + " WHERE oid_product=? AND COALESCE(sold_count,0)<limit_product_count";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, oidProduct);
      return update.executeUpdate() == 1;
    }
  }

  private static boolean hasActiveVip(Connection connection, long accountId, LocalDateTime now)
      throws SQLException {
    Set<String> cols = tableColumns(connection, "account_vip");
    boolean hasMembership = cols.contains("membership_expire");
    boolean hasNoble = cols.contains("noble_ticket_expire");
    if (!hasMembership && !hasNoble) {
      return false;
    }
    String membershipExpr = hasMembership ? "membership_expire" : "''";
    String nobleExpr = hasNoble ? "noble_ticket_expire" : "''";
    String sql =
        "SELECT " + membershipExpr + "," + nobleExpr + " FROM account_vip WHERE account_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return isUnexpired(rows.getString(1), now) || isUnexpired(rows.getString(2), now);
      }
    }
  }

  private static boolean isUnexpired(String raw, LocalDateTime now) {
    if (raw == null || raw.isBlank() || now == null) {
      return false;
    }
    try {
      LocalDateTime expiry = FeaturePackets.parseExpire(raw);
      return expiry != null && expiry.isAfter(now);
    } catch (DateTimeParseException invalidExpiry) {
      return false;
    }
  }

  private static boolean matchesUsableClass(
      Connection connection, long accountId, long characterId, int usableClass) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    Set<String> cols = tableColumns(connection, "game_character");
    if (!cols.contains("class_id")) {
      return false;
    }
    String sql = "SELECT class_id FROM game_character WHERE id=? AND account_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setLong(2, accountId);
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == usableClass;
      }
    }
  }

  private static boolean withinAccountLimit(
      Connection connection, long accountId, long oidProduct, int accountMax, boolean expansion)
      throws SQLException {
    String sql = expansion
        ? "SELECT COUNT(*) FROM inventory_expansion_purchase p"
            + " JOIN game_character ch ON ch.id=p.character_id"
            + " WHERE ch.account_id=? AND p.oid_product=?"
        : "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=? AND oid_product=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      query.setLong(2, oidProduct);
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) < accountMax;
      }
    }
  }
}
