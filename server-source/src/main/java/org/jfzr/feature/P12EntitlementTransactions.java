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
import java.time.LocalDate;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;
import org.jfzr.feature.P12EntitlementCatalogGuard.PeriodPackageSpec;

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

  record EntitlementPurchase(int quantity, int progressedValue, long expiresAt) {
    EntitlementPurchase(int quantity, int progressedValue) {
      this(quantity, progressedValue, 0L);
    }
  }

  private record BuyableTarget(int opcode, long oidProduct, QuotaRule quotaRule, String entitlementKey) {}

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


  static final int CLAIM_OK = 0;
  static final int CLAIM_ERR_NOT_OWNED = 1;
  static final int CLAIM_ERR_NO_PENDING_PERIOD = 2;
  static final int CLAIM_ERR_EXPIRED = 3;
  static final int CLAIM_ERR_DELIVERY_FAILED = 4;

  private record PendingScheduleRow(long id, long oidProduct, int periodIndex, String rewardSpec) {}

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
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_period_package_schedule ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "purchase_id TEXT NOT NULL,"
                    + "account_id INTEGER NOT NULL,"
                    + "character_id INTEGER NOT NULL,"
                    + "oid_product INTEGER NOT NULL,"
                    + "period_index INTEGER NOT NULL,"
                    + "unlock_day TEXT NOT NULL,"
                    + "reward_spec TEXT NOT NULL,"
                    + "claimed_at INTEGER,"
                    + "created_at INTEGER NOT NULL,"
                    + "UNIQUE (purchase_id, period_index))");
            st.execute(
                "CREATE INDEX IF NOT EXISTS idx_p12_period_pkg_char_claim"
                    + " ON p12_period_package_schedule"
                    + " (character_id, oid_product, claimed_at, unlock_day)");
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

  static EntitlementPurchase purchaseDurationEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long durationMs,
      QuotaRule quotaRule) {
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, 0L, durationMs, null, 0, null, quotaRule, null);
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
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, 0L, progKey, progDelta, preference, quotaRule, null);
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
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, 0L, progKey, progDelta, preference, quotaRule, postHook);
  }

  private static EntitlementPurchase runPurchaseAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      long durationMs,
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
                  durationMs,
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
    return checkBuyableStatus(stateDao, characterId, 0, oidProduct, defaultRule);
  }

  static BuyableStatus checkBuyableStatus(
      P12WaveStateDao stateDao,
      int characterId,
      int requestedOpcode,
      long oidProduct,
      QuotaRule defaultRule) {
    if (stateDao == null || characterId <= 0) {
      return new BuyableStatus(false, 0L);
    }
    ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        false,
        connection ->
            evaluateBuyableInTx(connection, characterId, requestedOpcode, oidProduct, defaultRule, now));
  }

  private static BuyableStatus evaluateBuyableInTx(
      Connection connection,
      int characterId,
      int requestedOpcode,
      long oidProduct,
      QuotaRule defaultRule,
      long now)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return new BuyableStatus(false, 0L);
    }
    BuyableTarget target =
        resolveBuyableTarget(connection, requestedOpcode, oidProduct, defaultRule);
    if (target == null) {
      return new BuyableStatus(false, 0L);
    }
    CatalogOffer offer =
        P12EntitlementCatalogGuard.lookupEntitlementOffer(
            connection, target.opcode(), target.oidProduct());
    if (offer == null || offer.base().price() <= 0L) {
      return new BuyableStatus(false, 0L);
    }
    QuotaRule rule = target.quotaRule();
    String quotaKey = rule != null ? rule.quotaKey() : offer.base().productId();
    QuotaState state = readQuotaRow(connection, characterId, quotaKey);
    long remainDays =
        state.expiresAt() > now
            ? Math.max(1L, (state.expiresAt() - now + DAY_MS - 1L) / DAY_MS)
            : 0L;
    if (!passesCatalogGuardReadOnly(connection, characterId, target, offer)
        || !isGlobalStockAvailable(connection, offer)) {
      return new BuyableStatus(false, remainDays);
    }
    int defaultMax = rule != null ? rule.defaultMaxCount() : 0;
    int maxCount = effectiveMaxCount(defaultMax, offer.purchaseLimit());
    boolean activeBlocked = rule != null && rule.rejectWhileActive() && state.expiresAt() > now;
    boolean countBlocked = maxCount > 0 && state.usedCount() >= maxCount;
    return new BuyableStatus(!activeBlocked && !countBlocked, remainDays);
  }

  private static boolean passesCatalogGuardReadOnly(
      Connection connection, int characterId, BuyableTarget target, CatalogOffer offer)
      throws SQLException {
    try {
      BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
      P12EntitlementCatalogGuard.validateOfferConstraints(
          connection, buyer, characterId, target.opcode(), target.entitlementKey(), offer);
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static boolean isGlobalStockAvailable(Connection connection, CatalogOffer offer)
      throws SQLException {
    if (!offer.hasSoldCount() || !offer.hasLimitProductCount()) {
      return true;
    }
    String table = offer.fromDirectPurchase() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.fromDirectPurchase() ? "oid_product" : "product_id";
    String sql =
        "SELECT COALESCE(sold_count, 0), COALESCE(limit_product_count, 0)"
            + " FROM " + table + " WHERE " + keyCol + " = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.fromDirectPurchase()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        int sold = rows.getInt(1);
        int limit = rows.getInt(2);
        return limit <= 0 || sold < limit;
      }
    }
  }

  private static BuyableTarget resolveBuyableTarget(
      Connection connection, int requestedOpcode, long oidProduct, QuotaRule defaultRule)
      throws SQLException {
    if (requestedOpcode > 0) {
      QuotaRule rule =
          requestedOpcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG && oidProduct > 0L
              ? P12CashShop.periodPackageQuotaRule(oidProduct)
              : P12CashShop.quotaRuleForOpcode(requestedOpcode);
      if (rule == null && requestedOpcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG) {
        rule = defaultRule;
      }
      return new BuyableTarget(
          requestedOpcode,
          oidProduct,
          rule,
          P12CashShop.entitlementKeyForOpcode(requestedOpcode, oidProduct));
    }
    if (oidProduct <= 0L) {
      int opcode = P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
      QuotaRule rule = defaultRule != null ? defaultRule : P12CashShop.quotaRuleForOpcode(opcode);
      return new BuyableTarget(opcode, 0L, rule, P12CashShop.entitlementKeyForOpcode(opcode, 0L));
    }
    return resolveTargetByOid(connection, oidProduct);
  }

  private static BuyableTarget resolveTargetByOid(Connection connection, long oidProduct)
      throws SQLException {
    if (P12EntitlementCatalogGuard.isOfficialPeriodPackage(oidProduct)) {
      int op = P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
      return new BuyableTarget(
          op,
          oidProduct,
          P12CashShop.periodPackageQuotaRule(oidProduct),
          P12CashShop.entitlementKeyForOpcode(op, oidProduct));
    }
    if (TradeModels.tableExists(connection, "cash_product")) {
      boolean hasCategory = hasProductColumn(connection, "category");
      String sql =
          hasCategory
              ? "SELECT product_id, COALESCE(category, '') FROM cash_product"
                  + " WHERE oid_product = ? AND on_shelf = 1 LIMIT 1"
              : "SELECT product_id, '' FROM cash_product"
                  + " WHERE oid_product = ? AND on_shelf = 1 LIMIT 1";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setLong(1, oidProduct);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            int inferred = inferOpcodeFromProduct(rows.getString(1), rows.getString(2));
            if (inferred <= 0) {
              return null;
            }
            return new BuyableTarget(
                inferred,
                oidProduct,
                P12CashShop.quotaRuleForOpcode(inferred),
                P12CashShop.entitlementKeyForOpcode(inferred, oidProduct));
          }
        }
      }
    }
    int asOpcode = (int) oidProduct;
    if (oidProduct <= 0xFFFFL && P12CashShop.quotaRuleForOpcode(asOpcode) != null) {
      return new BuyableTarget(
          asOpcode,
          0L,
          P12CashShop.quotaRuleForOpcode(asOpcode),
          P12CashShop.entitlementKeyForOpcode(asOpcode, 0L));
    }
    return null;
  }

  private static int inferOpcodeFromProduct(String productId, String category) {
    String pid = productId == null ? "" : productId.trim().toLowerCase(Locale.ROOT);
    String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if ("BATTLE_PASS".equals(cat) || pid.startsWith("battle_pass_")) {
      return P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
    }
    if ("CUSTOM_PACKAGE".equals(cat) || pid.startsWith("custom_package_")) {
      return P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
    }
    if (!pid.startsWith("entitlement_")) {
      return 0;
    }
    try {
      return Integer.parseInt(pid.substring("entitlement_".length()), 16);
    } catch (NumberFormatException ignored) {
      return 0;
    }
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
      int characterId,
      CatalogOffer offer,
      QuotaRule quotaRule,
      long now)
      throws SQLException {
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

  private static long resolveEffectiveExpiresAt(
      Connection connection,
      int characterId,
      String entitlementKey,
      QuotaRule quotaRule,
      long expiresAt,
      long durationMs,
      long now)
      throws SQLException {
    if (durationMs <= 0L) {
      return expiresAt;
    }
    long existing = readEntitlementExpiresAt(connection, characterId, entitlementKey);
    if (quotaRule != null) {
      QuotaState quotaState = readQuotaRow(connection, characterId, quotaRule.quotaKey());
      existing = Math.max(existing, quotaState.expiresAt());
    }
    return Math.max(existing, now) + durationMs;
  }

  private static long readEntitlementExpiresAt(
      Connection connection, int characterId, String productKey) throws SQLException {
    String sql =
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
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
      long durationMs,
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
        durationMs,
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
      long durationMs,
      String progKey,
      int progDelta,
      PreferenceWrite preference,
      QuotaRule quotaRule,
      long now,
      P12WaveStateDao.SqlWriteWork<Void> postHook)
      throws SQLException {
    boolean catalogReady =
        opcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG
            ? TradeModels.tableExists(connection, "direct_purchase_product")
            : TradeModels.tableExists(connection, "cash_product");
    if (!catalogReady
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
    enforceQuotaInTx(connection, characterId, offer, quotaRule, now);
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    recordGoldLedgerInTx(connection, characterId, opcode, offer.base(), balanceAfter);
    long effectiveExpiresAt =
        resolveEffectiveExpiresAt(
            connection, characterId, entitlementKey, quotaRule, expiresAt, durationMs, now);
    int quantity = upsertEntitlementInTx(connection, characterId, entitlementKey, effectiveExpiresAt);
    if (quotaRule != null) {
      int effectiveMax = effectiveMaxCount(quotaRule.defaultMaxCount(), offer.purchaseLimit());
      upsertQuotaInTx(
          connection, characterId, quotaRule.quotaKey(), effectiveMax, effectiveExpiresAt, now);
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
    return new EntitlementPurchase(quantity, progressed, effectiveExpiresAt);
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

  static void insertPeriodPackageScheduleInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      PeriodPackageSpec spec,
      long now)
      throws SQLException {
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    String purchaseId = characterId + ":" + oidProduct + ":" + now;
    LocalDate startDay = DailyGrants.businessDay();
    String sql =
        "INSERT INTO p12_period_package_schedule"
            + "(purchase_id, account_id, character_id, oid_product, period_index,"
            + " unlock_day, reward_spec, claimed_at, created_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, NULL, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int period = 1; period <= spec.periodDays(); period++) {
        stmt.setString(1, purchaseId);
        stmt.setLong(2, buyer.accountId());
        stmt.setInt(3, characterId);
        stmt.setLong(4, oidProduct);
        stmt.setInt(5, period);
        stmt.setString(6, startDay.plusDays(period - 1L).toString());
        stmt.setString(7, spec.rewardSpec());
        stmt.setLong(8, now);
        stmt.executeUpdate();
      }
    }
  }

  static int claimPeriodPackageRewardAtomic(
      P12WaveStateDao stateDao, int characterId, long oidProduct, int requestedPeriod) {
    if (stateDao == null || characterId <= 0) {
      return CLAIM_ERR_NOT_OWNED;
    }
    ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    String today = DailyGrants.businessDay().toString();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              claimPeriodPackageRewardInTx(
                  connection, characterId, oidProduct, requestedPeriod, today, now));
    } catch (BusinessRejectionException rejected) {
      return CLAIM_ERR_DELIVERY_FAILED;
    }
  }

  private static int claimPeriodPackageRewardInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      int requestedPeriod,
      String today,
      long now)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return CLAIM_ERR_NOT_OWNED;
    }
    BuyerIdentity buyer;
    try {
      buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    } catch (BusinessRejectionException missing) {
      return CLAIM_ERR_NOT_OWNED;
    }
    if (!hasAnyScheduleRow(connection, buyer.accountId(), characterId, oidProduct)) {
      return CLAIM_ERR_NOT_OWNED;
    }
    PendingScheduleRow row =
        findNextClaimablePeriod(
            connection, buyer.accountId(), characterId, oidProduct, requestedPeriod, today);
    if (row == null) {
      return CLAIM_ERR_NO_PENDING_PERIOD;
    }
    long expiresAt =
        readEntitlementExpiresAt(connection, characterId, "period_package:" + row.oidProduct());
    if (expiresAt <= 0L || expiresAt <= now) {
      return CLAIM_ERR_EXPIRED;
    }
    if (!markPeriodClaimedInTx(connection, row.id(), buyer.accountId(), characterId, now)) {
      return CLAIM_ERR_NO_PENDING_PERIOD;
    }
    deliverPeriodRewardInTx(connection, characterId, row);
    return CLAIM_OK;
  }

  private static boolean hasAnyScheduleRow(
      Connection connection, long accountId, int characterId, long oidProduct) throws SQLException {
    String sql =
        oidProduct > 0L
            ? "SELECT 1 FROM p12_period_package_schedule"
                + " WHERE account_id = ? AND character_id = ? AND oid_product = ? LIMIT 1"
            : "SELECT 1 FROM p12_period_package_schedule"
                + " WHERE account_id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      if (oidProduct > 0L) {
        stmt.setLong(3, oidProduct);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static PendingScheduleRow findNextClaimablePeriod(
      Connection connection,
      long accountId,
      int characterId,
      long oidProduct,
      int requestedPeriod,
      String today)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT id, oid_product, period_index, reward_spec FROM p12_period_package_schedule"
                + " WHERE account_id = ? AND character_id = ? AND claimed_at IS NULL"
                + " AND unlock_day <= ?");
    if (oidProduct > 0L) {
      sql.append(" AND oid_product = ?");
    }
    if (requestedPeriod > 0) {
      sql.append(" AND period_index = ?");
    }
    sql.append(" ORDER BY period_index ASC, id ASC LIMIT 1");
    try (PreparedStatement stmt = connection.prepareStatement(sql.toString())) {
      int idx = 1;
      stmt.setLong(idx++, accountId);
      stmt.setInt(idx++, characterId);
      stmt.setString(idx++, today);
      if (oidProduct > 0L) {
        stmt.setLong(idx++, oidProduct);
      }
      if (requestedPeriod > 0) {
        stmt.setInt(idx, requestedPeriod);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PendingScheduleRow(
            rows.getLong(1), rows.getLong(2), rows.getInt(3), rows.getString(4));
      }
    }
  }

  private static boolean markPeriodClaimedInTx(
      Connection connection, long scheduleId, long accountId, int characterId, long now)
      throws SQLException {
    String sql =
        "UPDATE p12_period_package_schedule SET claimed_at = ?"
            + " WHERE id = ? AND account_id = ? AND character_id = ? AND claimed_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, scheduleId);
      stmt.setLong(3, accountId);
      stmt.setInt(4, characterId);
      return stmt.executeUpdate() == 1;
    }
  }

  private static void deliverPeriodRewardInTx(
      Connection connection, int characterId, PendingScheduleRow row) throws SQLException {
    String spec = row.rewardSpec() == null ? "" : row.rewardSpec().trim();
    String[] parts = spec.split(":");
    if (parts.length != 3 || !"CASH_STORAGE".equals(parts[0])) {
      throw new BusinessRejectionException("Unsupported period package reward spec");
    }
    int qty;
    try {
      qty = Integer.parseInt(parts[2]);
    } catch (NumberFormatException invalid) {
      throw new BusinessRejectionException("Invalid period package reward quantity");
    }
    CashShopStore.grantStorageRewardInTx(
        connection,
        characterId,
        row.oidProduct(),
        parts[1],
        "period_package:" + row.oidProduct(),
        qty);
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
