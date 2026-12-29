// 【模块职责】同一 SQLite 事务内扣款、双录记账、权益入账、偏好落盘与购买流水。
// 【上游入口与下游输出】P12CashShop 与 P12EconomyService 分派，保持公开签名、货币口径与单写事务。
// 【线程模型与不变量】不创建额外线程或连接；所有扣款、限购、偏好与双录账本在同一事务提交或回滚。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;

final class P12EntitlementTransactions {
  private static final long DAY_MS = 86_400_000L;
  private static final Map<Database, Boolean> QUOTA_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private P12EntitlementTransactions() {}

  record EntitlementOffer(
      String productId, long price, boolean cashCurrency, int purchaseLimit, int accountLimit) {
    EntitlementOffer(String productId, long price, boolean cashCurrency) {
      this(productId, price, cashCurrency, 0, 0);
    }
  }

  record QuotaRule(String quotaKey, int defaultMaxCount, boolean rejectWhileActive) {}

  record QuotaState(String quotaKey, int usedCount, int maxCount, long expiresAt) {}

  record BuyableStatus(boolean buyable, long remainDays) {}

  record EntitlementPurchase(int quantity, int progressedValue) {}

  record PreferenceWrite(String key, String fixedValue, int baseValue, int minDelta) {
    static PreferenceWrite fixed(String key, String value) {
      return new PreferenceWrite(key, value, 0, 0);
    }

    static PreferenceWrite fromProgress(String key, int baseValue, int minDelta) {
      return new PreferenceWrite(key, null, baseValue, minDelta);
    }

    String resolveValue(int progressedValue) {
      if (fixedValue != null) {
        return fixedValue;
      }
      int resolved =
          baseValue > 0 ? baseValue + progressedValue : Math.max(minDelta, progressedValue);
      return Integer.toString(resolved);
    }
  }


  static void ensureQuotaSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(QUOTA_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement st = connection.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_cashshop_quota ("
                    + "character_id INTEGER NOT NULL,"
                    + "quota_key TEXT NOT NULL,"
                    + "used_count INTEGER NOT NULL DEFAULT 0,"
                    + "max_count INTEGER NOT NULL DEFAULT 0,"
                    + "last_purchased_at INTEGER NOT NULL DEFAULT 0,"
                    + "expires_at INTEGER NOT NULL DEFAULT 0,"
                    + "updated_at INTEGER NOT NULL,"
                    + "PRIMARY KEY (character_id, quota_key))");
          }
          return null;
        });
    QUOTA_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta) {
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, null, null);
  }

  static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      PreferenceWrite preference) {
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, preference, null);
  }

  static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      QuotaRule quotaRule) {
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, null, quotaRule);
  }

  static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      PreferenceWrite preference,
      QuotaRule quotaRule) {
    return purchaseEntitlementAtomic(
        stateDao,
        characterId,
        opcode,
        oidProduct,
        entitlementKey,
        expiresAt,
        progKey,
        progDelta,
        preference,
        quotaRule,
        null);
  }

  static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      PreferenceWrite preference,
      QuotaRule quotaRule,
      P12WaveStateDao.SqlWriteWork<Void> postHook) {
    if (stateDao == null
        || characterId <= 0
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return null;
    }
    ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              executePurchaseInTx(
                  connection,
                  characterId,
                  opcode,
                  oidProduct,
                  entitlementKey,
                  expiresAt,
                  progKey,
                  progDelta,
                  preference,
                  quotaRule,
                  now,
                  postHook));
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  static BuyableStatus checkBuyableStatus(
      P12WaveStateDao stateDao, int characterId, long oidProduct, QuotaRule defaultRule) {
    if (stateDao == null || characterId <= 0) {
      return new BuyableStatus(false, 0L);
    }
    ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        false,
        connection -> {
          if (!TradeModels.tableExists(connection, "cash_product")) {
            return new BuyableStatus(false, 0L);
          }
          EntitlementOffer offer =
              lookupEntitlementOffer(connection, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, oidProduct);
          if (offer == null) {
            return new BuyableStatus(false, 0L);
          }
          String quotaKey = defaultRule != null ? defaultRule.quotaKey() : offer.productId();
          int maxCount =
              effectiveMaxCount(
                  defaultRule != null ? defaultRule.defaultMaxCount() : 0, offer.purchaseLimit());
          QuotaState state = readQuotaRow(connection, characterId, quotaKey);
          long remainDays =
              state.expiresAt() > now ? Math.max(1L, (state.expiresAt() - now + DAY_MS - 1L) / DAY_MS) : 0L;
          boolean activeBlocked = defaultRule != null && defaultRule.rejectWhileActive() && state.expiresAt() > now;
          boolean countBlocked = maxCount > 0 && state.usedCount() >= maxCount;
          boolean buyable = !activeBlocked && !countBlocked;
          if (buyable && offer.accountLimit() > 0 && TradeModels.tableExists(connection, "game_character")) {
            long accountId = resolveAccountIdOrZero(connection, characterId);
            if (accountId > 0L && countAccountPurchases(connection, accountId, offer.productId()) >= offer.accountLimit()) {
              buyable = false;
            }
          }
          return new BuyableStatus(buyable, remainDays);
        });
  }

  static QuotaState loadQuotaState(P12WaveStateDao stateDao, int characterId, String quotaKey) {
    if (stateDao == null || characterId <= 0 || quotaKey == null || quotaKey.isBlank()) {
      return new QuotaState("", 0, 0, 0L);
    }
    ensureQuotaSchema(stateDao);
    return stateDao.runAtomic(false, connection -> readQuotaRow(connection, characterId, quotaKey));
  }

  private static void enforceQuotaInTx(
      Connection connection,
      long accountId,
      int characterId,
      EntitlementOffer offer,
      QuotaRule quotaRule,
      long now)
      throws SQLException {
    if (offer.accountLimit() > 0
        && countAccountPurchases(connection, accountId, offer.productId()) >= offer.accountLimit()) {
      throw new BusinessRejectionException("Account purchase limit reached");
    }
    if (quotaRule == null) {
      return;
    }
    QuotaState current = readQuotaRow(connection, characterId, quotaRule.quotaKey());
    int maxCount = effectiveMaxCount(quotaRule.defaultMaxCount(), offer.purchaseLimit());
    if (maxCount > 0 && current.usedCount() >= maxCount) {
      throw new BusinessRejectionException("Character quota limit reached");
    }
    if (quotaRule.rejectWhileActive() && current.expiresAt() > now) {
      throw new BusinessRejectionException("Period entitlement already active");
    }
  }

  private static int effectiveMaxCount(int defaultMax, int offerLimit) {
    if (defaultMax > 0 && offerLimit > 0) {
      return Math.min(defaultMax, offerLimit);
    }
    return Math.max(defaultMax, offerLimit);
  }

  private static QuotaState readQuotaRow(Connection connection, int characterId, String quotaKey)
      throws SQLException {
    String sql =
        "SELECT used_count, max_count, expires_at FROM p12_cashshop_quota"
            + " WHERE character_id = ? AND quota_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new QuotaState(quotaKey, 0, 0, 0L);
        }
        return new QuotaState(quotaKey, rows.getInt(1), rows.getInt(2), rows.getLong(3));
      }
    }
  }

  private static void upsertQuotaInTx(
      Connection connection,
      int characterId,
      String quotaKey,
      int maxCount,
      long expiresAt,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count,"
            + " last_purchased_at, expires_at, updated_at) VALUES(?, ?, 1, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, quota_key) DO UPDATE SET"
            + " used_count = used_count + 1,"
            + " max_count = CASE WHEN excluded.max_count > 0 THEN excluded.max_count ELSE max_count END,"
            + " last_purchased_at = excluded.last_purchased_at,"
            + " expires_at = MAX(expires_at, excluded.expires_at),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      stmt.setInt(3, Math.max(0, maxCount));
      stmt.setLong(4, now);
      stmt.setLong(5, Math.max(0L, expiresAt));
      stmt.setLong(6, now);
      stmt.executeUpdate();
    }
  }

  private static int countAccountPurchases(Connection connection, long accountId, String productId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return 0;
    }
    String sql =
        "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static boolean hasProductColumn(Connection connection, String columnName) throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(cash_product)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static EntitlementOffer lookupEntitlementOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    boolean byOid = oidProduct > 0L;
    boolean hasLimit = hasProductColumn(connection, "purchase_limit");
    boolean hasAcctLimit = hasProductColumn(connection, "account_max_quantity");
    String limitCols =
        (hasLimit ? ", COALESCE(purchase_limit, 0)" : ", 0")
            + (hasAcctLimit ? ", COALESCE(account_max_quantity, 0)" : ", 0");
    String where = byOid ? "WHERE oid_product = ? AND on_shelf = 1 LIMIT 1" : "WHERE product_id = ? AND on_shelf = 1 LIMIT 1";
    String sql =
        "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable"
            + limitCols
            + " FROM cash_product "
            + where;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (byOid) {
        stmt.setLong(1, oidProduct);
      } else {
        stmt.setString(1, "entitlement_" + Integer.toHexString(opcode));
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long basePrice = rows.getLong(2);
        long discount = rows.getLong(3);
        long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
        boolean cashUsable = rows.getInt(4) == 1;
        boolean goldUsable = rows.getInt(5) == 1;
        if (effective <= 0L || (!cashUsable && !goldUsable)) {
          return null;
        }
        return new EntitlementOffer(
            rows.getString(1), effective, cashUsable, Math.max(0, rows.getInt(6)), Math.max(0, rows.getInt(7)));
      }
    }
  }

  private static long resolveAccountIdOrZero(Connection connection, int characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static EntitlementPurchase executePurchaseInTx(
      Connection connection,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      PreferenceWrite preference,
      QuotaRule quotaRule,
      long now)
      throws SQLException {
    return executePurchaseInTx(
        connection,
        characterId,
        opcode,
        oidProduct,
        entitlementKey,
        expiresAt,
        progKey,
        progDelta,
        preference,
        quotaRule,
        now,
        null);
  }

  static EntitlementPurchase executePurchaseInTx(
      Connection connection,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta,
      PreferenceWrite preference,
      QuotaRule quotaRule,
      long now,
      P12WaveStateDao.SqlWriteWork<Void> postHook)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "account")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    CatalogOffer offer =
        P12EntitlementCatalogGuard.lookupEntitlementOffer(connection, opcode, oidProduct);
    if (offer == null || offer.base().price() <= 0L) {
      throw new BusinessRejectionException("Unconfigured cash shop entitlement");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    P12EntitlementCatalogGuard.validateOfferConstraints(
        connection, buyer, characterId, opcode, entitlementKey, offer);
    EntitlementOffer quotaOffer = lookupEntitlementOffer(connection, opcode, oidProduct);
    if (quotaOffer == null) {
      quotaOffer = offer.base();
    }
    enforceQuotaInTx(connection, buyer.accountId(), characterId, quotaOffer, quotaRule, now);
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    recordGoldLedgerInTx(connection, characterId, opcode, offer.base(), balanceAfter);
    int quantity = upsertEntitlementInTx(connection, characterId, entitlementKey, expiresAt);
    if (quotaRule != null) {
      int effectiveMax = effectiveMaxCount(quotaRule.defaultMaxCount(), quotaOffer.purchaseLimit());
      upsertQuotaInTx(connection, characterId, quotaRule.quotaKey(), effectiveMax, expiresAt, now);
    }
    int progressed =
        progKey == null ? 0 : incrementProgressionInTx(connection, characterId, progKey, progDelta);
    if (preference != null && preference.key() != null) {
      upsertPreferenceInTx(
          connection, characterId, preference.key(), preference.resolveValue(progressed));
    }
    if (postHook != null) {
      postHook.execute(connection);
    }
    long cashPointAfter =
        offer.base().cashCurrency()
            ? balanceAfter
            : readAccountCashPoint(connection, buyer.accountId());
    logCashPurchaseInTx(
        connection,
        buyer.accountId(),
        characterId,
        offer.base().productId(),
        offer.base().price(),
        cashPointAfter);
    return new EntitlementPurchase(quantity, progressed);
  }

  private static void recordGoldLedgerInTx(
      Connection connection, int characterId, int opcode, EntitlementOffer offer, long balanceAfter)
      throws SQLException {
    if (offer.cashCurrency() || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, null);
    ledger.consume(characterId, "p12_cashshop", "GOLD", 0L, offer.price(), balanceAfter);
  }

  static long deductCurrency(
      Connection connection, long accountId, int characterId, EntitlementOffer offer)
      throws SQLException {
    String updateSql =
        offer.cashCurrency()
            ? "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?"
            : "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    long ownerId = offer.cashCurrency() ? accountId : characterId;
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, offer.price());
      stmt.setLong(2, ownerId);
      stmt.setLong(3, offer.price());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient balance");
      }
    }
    String readSql =
        offer.cashCurrency()
            ? "SELECT cash_point FROM account WHERE id = ?"
            : "SELECT gold FROM game_character WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(readSql)) {
      stmt.setLong(1, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long readAccountCashPoint(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int upsertEntitlementInTx(
      Connection connection, int characterId, String productKey, long expiresAt)
      throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity, expires_at, updated_at)"
            + " VALUES(?, ?, 1, ?, ?) ON CONFLICT(character_id, product_key) DO UPDATE SET"
            + " quantity = quantity + 1, expires_at = MAX(expires_at, excluded.expires_at),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      stmt.setLong(3, Math.max(0L, expiresAt));
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?")) {
      lookup.setInt(1, characterId);
      lookup.setString(2, productKey);
      try (ResultSet rows = lookup.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  static int incrementProgressionInTx(
      Connection connection, int characterId, String stateKey, int delta) throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, ?, 'EXP', ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " level_value = level_value + excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      stmt.setInt(3, delta);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?")) {
      lookup.setInt(1, characterId);
      lookup.setString(2, stateKey);
      try (ResultSet rows = lookup.executeQuery()) {
        return rows.next() ? rows.getInt(1) : delta;
      }
    }
  }

  private static void upsertPreferenceInTx(
      Connection connection, int characterId, String prefKey, String prefValue) throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_player_preferences(character_id, pref_key, pref_value, updated_at)"
            + " VALUES(?, ?, ?, ?) ON CONFLICT(character_id, pref_key) DO UPDATE SET"
            + " pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, prefKey);
      stmt.setString(3, prefValue);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
  }

  private static void logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long cashPointAfter)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return;
    }
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point, cash_point_after, result)"
            + " VALUES(?, ?, ?, ?, ?, 'OK')";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setLong(4, price);
      stmt.setLong(5, cashPointAfter);
      stmt.executeUpdate();
    }
  }
}
