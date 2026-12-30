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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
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

final class P12EntitlementTransactions {
  private static final long DAY_MS = 86_400_000L;
  private static final int BPS_DENOMINATOR = 10_000;
  static final int DEFAULT_REBATE_RATE_BPS = 500;
  static final int MAX_POINT_REFUND_ROWS = 100;
  static final int MAX_POINT_LIST_ROWS = 100;
  static final int STATUS_PENDING = 0;
  static final int STATUS_CLAIMED = 1;
  static final int STATUS_CLAIM_PAYOUT = 2;
  private static final Map<Database, Boolean> QUOTA_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Boolean> POINT_LEDGER_SCHEMA_READY =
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

  record ChargedInfoRow(
      long accountId,
      long totalSpentPoints,
      long totalRebatePoints,
      long pendingRebatePoints,
      long claimedRebatePoints,
      int purchaseCount,
      long latestTimestamp) {}

  record PointRefundRow(
      long ledgerId,
      long purchaseLogId,
      long oidProduct,
      long spentPoints,
      long rebatePoints,
      int statusCode,
      long createdAt,
      long claimedAt) {}

  record PointRefundSnapshot(
      List<ChargedInfoRow> chargedInfos, List<PointRefundRow> pointRefunds) {}

  record PointListRow(
      long entryId,
      long oidProduct,
      long spentPoints,
      long rebatePoints,
      int statusCode,
      long timestamp,
      long balanceAfter) {}

  private record PendingLedgerTarget(long ledgerId, long rebatePoints) {}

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
    ensurePointLedgerSchema(stateDao);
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
    if (!TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "game_character")) {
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
    String sql =
        "SELECT COALESCE(sold_count, 0), COALESCE(limit_product_count, 0)"
            + " FROM cash_product WHERE product_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, offer.base().productId());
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
      QuotaRule rule = P12CashShop.quotaRuleForOpcode(requestedOpcode);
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
    long purchaseLogId =
        logCashPurchaseInTx(
            connection,
            buyer.accountId(),
            characterId,
            offer.base().productId(),
            offer.base().price(),
            cashPointAfter);
    if (purchaseLogId > 0L && offer.base().cashCurrency() && offer.base().price() > 0L) {
      long effectiveOid =
          oidProduct > 0L ? oidProduct : resolveOidProduct(connection, offer.base().productId());
      recordPointRebateInTx(
          connection,
          purchaseLogId,
          buyer.accountId(),
          characterId,
          effectiveOid,
          offer.base().price(),
          now);
    }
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

  private static long logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long cashPointAfter)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return 0L;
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
    return lastInsertRowId(connection);
  }

  static int rebateRateBps() {
    int configured = Integer.getInteger("jfzr.cashshop.rebateRateBps", DEFAULT_REBATE_RATE_BPS);
    return Math.max(0, Math.min(BPS_DENOMINATOR, configured));
  }

  static long computeRebatePoints(long spentPoints) {
    int rateBps = rebateRateBps();
    if (spentPoints <= 0L || rateBps <= 0) {
      return 0L;
    }
    return (spentPoints * rateBps) / BPS_DENOMINATOR;
  }

  static void ensurePointLedgerSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(POINT_LEDGER_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          createPointLedgerTables(connection);
          return null;
        });
    POINT_LEDGER_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static void ensurePointLedgerSchema(Database db) {
    if (db == null || Boolean.TRUE.equals(POINT_LEDGER_SCHEMA_READY.get(db))) {
      return;
    }
    try (Connection connection = db.open()) {
      createPointLedgerTables(connection);
      POINT_LEDGER_SCHEMA_READY.put(db, Boolean.TRUE);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize point ledger schema", failure);
    }
  }

  private static void createPointLedgerTables(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_ledger ("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "purchase_log_id INTEGER NOT NULL UNIQUE,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "oid_product INTEGER NOT NULL DEFAULT 0,"
              + "spent_points INTEGER NOT NULL,"
              + "rebate_points INTEGER NOT NULL,"
              + "status TEXT NOT NULL DEFAULT 'PENDING',"
              + "created_at INTEGER NOT NULL,"
              + "claimed_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_ledger_acct_status"
              + " ON p12_cashshop_point_ledger(account_id, status, created_at DESC, ledger_id DESC)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_history ("
              + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "event_type TEXT NOT NULL,"
              + "points INTEGER NOT NULL,"
              + "balance_after INTEGER NOT NULL DEFAULT 0,"
              + "ledger_count INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_history_acct_ts"
              + " ON p12_cashshop_point_history(account_id, created_at DESC, history_id DESC)");
    }
  }

  static long lastInsertRowId(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  static long resolveOidProduct(Connection connection, String productId) throws SQLException {
    if (productId == null
        || productId.isBlank()
        || !TradeModels.tableExists(connection, "cash_product")
        || !hasProductColumn(connection, "oid_product")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(oid_product, 0) FROM cash_product WHERE product_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  static void recordPointRebateInTx(
      Connection connection,
      long purchaseLogId,
      long accountId,
      int characterId,
      long oidProduct,
      long spentPoints,
      long now)
      throws SQLException {
    long rebatePoints = computeRebatePoints(spentPoints);
    if (purchaseLogId <= 0L || accountId <= 0L || rebatePoints <= 0L) {
      return;
    }
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      createPointLedgerTables(connection);
    }
    String sql =
        "INSERT INTO p12_cashshop_point_ledger("
            + "purchase_log_id, account_id, character_id, oid_product,"
            + " spent_points, rebate_points, status, created_at, claimed_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, 'PENDING', ?, 0)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setLong(4, Math.max(0L, oidProduct));
      stmt.setLong(5, spentPoints);
      stmt.setLong(6, rebatePoints);
      stmt.setLong(7, now);
      stmt.executeUpdate();
    }
  }

  static PointRefundSnapshot loadPointRefundSnapshot(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return new PointRefundSnapshot(List.of(), List.of());
    }
    return stateDao.runAtomic(
        false, connection -> queryPointRefundSnapshotReadOnly(connection, characterId));
  }

  private static PointRefundSnapshot queryPointRefundSnapshotReadOnly(
      Connection connection, int characterId) throws SQLException {
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return new PointRefundSnapshot(List.of(), List.of());
    }
    long[] logTotals = readPurchaseLogSummary(connection, accountId);
    long[] ledgerTotals = readLedgerSummary(connection, accountId);
    List<PointRefundRow> refunds = readPointRefundRows(connection, accountId, MAX_POINT_REFUND_ROWS);
    int purchaseCount = (int) Math.min(Integer.MAX_VALUE, Math.max(logTotals[0], ledgerTotals[0]));
    long totalSpent = Math.max(logTotals[1], ledgerTotals[1]);
    if (purchaseCount <= 0 && ledgerTotals[2] <= 0L) {
      return new PointRefundSnapshot(List.of(), refunds);
    }
    ChargedInfoRow summary =
        new ChargedInfoRow(
            accountId,
            totalSpent,
            ledgerTotals[2],
            ledgerTotals[3],
            ledgerTotals[4],
            purchaseCount,
            ledgerTotals[5]);
    return new PointRefundSnapshot(List.of(summary), refunds);
  }

  private static long resolveAccountIdReadOnly(Connection connection, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return 0L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static long[] readPurchaseLogSummary(Connection connection, long accountId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return new long[] {0L, 0L};
    }
    String sql =
        "SELECT COUNT(*), COALESCE(SUM(price_point), 0)"
            + " FROM cash_purchase_log WHERE account_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new long[] {rows.getLong(1), rows.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static long[] readLedgerSummary(Connection connection, long accountId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
    }
    String sql =
        "SELECT COUNT(*), COALESCE(SUM(spent_points), 0), COALESCE(SUM(rebate_points), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'PENDING' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(SUM(CASE WHEN status = 'CLAIMED' THEN rebate_points ELSE 0 END), 0),"
            + " COALESCE(MAX(created_at), 0)"
            + " FROM p12_cashshop_point_ledger WHERE account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new long[] {0L, 0L, 0L, 0L, 0L, 0L};
        }
        return new long[] {
          rows.getLong(1),
          rows.getLong(2),
          rows.getLong(3),
          rows.getLong(4),
          rows.getLong(5),
          rows.getLong(6)
        };
      }
    }
  }

  private static List<PointRefundRow> readPointRefundRows(
      Connection connection, long accountId, int limit) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger") || limit <= 0) {
      return List.of();
    }
    String sql =
        "SELECT ledger_id, purchase_log_id, oid_product, spent_points, rebate_points,"
            + " status, created_at, claimed_at FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? ORDER BY created_at DESC, ledger_id DESC LIMIT ?";
    List<PointRefundRow> rowsOut = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, limit);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          int statusCode = "CLAIMED".equalsIgnoreCase(rows.getString(6)) ? STATUS_CLAIMED : STATUS_PENDING;
          rowsOut.add(
              new PointRefundRow(
                  rows.getLong(1),
                  rows.getLong(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getLong(5),
                  statusCode,
                  rows.getLong(7),
                  rows.getLong(8)));
        }
      }
    }
    return List.copyOf(rowsOut);
  }

  static List<PointListRow> loadPointListEntries(
      P12WaveStateDao stateDao, int characterId, int offset, int limit) {
    if (stateDao == null || characterId <= 0) {
      return List.of();
    }
    int safeOffset = Math.max(0, offset);
    int safeLimit = Math.max(1, Math.min(MAX_POINT_LIST_ROWS, limit));
    return stateDao.runAtomic(
        false, connection -> queryPointListReadOnly(connection, characterId, safeOffset, safeLimit));
  }

  private static List<PointListRow> queryPointListReadOnly(
      Connection connection, int characterId, int offset, int limit) throws SQLException {
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return List.of();
    }
    int fetchCap = Math.min(MAX_POINT_LIST_ROWS * 2, offset + limit);
    List<PointListRow> combined = new ArrayList<>();
    appendClaimHistoryRows(connection, accountId, fetchCap, combined);
    appendLedgerPointRows(connection, accountId, fetchCap, combined);
    if (combined.isEmpty() || offset >= combined.size()) {
      return List.of();
    }
    combined.sort(
        Comparator.comparingLong(PointListRow::timestamp)
            .reversed()
            .thenComparing(Comparator.comparingInt(PointListRow::statusCode).reversed())
            .thenComparing(Comparator.comparingLong(PointListRow::entryId).reversed()));
    int end = Math.min(combined.size(), offset + limit);
    return List.copyOf(combined.subList(offset, end));
  }

  private static void appendClaimHistoryRows(
      Connection connection, long accountId, int limit, List<PointListRow> target)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_history")) {
      return;
    }
    String sql =
        "SELECT history_id, points, balance_after, created_at FROM p12_cashshop_point_history"
            + " WHERE account_id = ? ORDER BY created_at DESC, history_id DESC LIMIT ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, limit);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          target.add(
              new PointListRow(
                  rows.getLong(1),
                  0L,
                  0L,
                  rows.getLong(2),
                  STATUS_CLAIM_PAYOUT,
                  rows.getLong(4),
                  rows.getLong(3)));
        }
      }
    }
  }

  private static void appendLedgerPointRows(
      Connection connection, long accountId, int limit, List<PointListRow> target)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return;
    }
    String sql =
        "SELECT ledger_id, oid_product, spent_points, rebate_points, status, created_at, claimed_at"
            + " FROM p12_cashshop_point_ledger WHERE account_id = ?"
            + " ORDER BY created_at DESC, ledger_id DESC LIMIT ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, limit);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          boolean claimed = "CLAIMED".equalsIgnoreCase(rows.getString(5));
          long ts = claimed && rows.getLong(7) > 0L ? rows.getLong(7) : rows.getLong(6);
          target.add(
              new PointListRow(
                  rows.getLong(1),
                  rows.getLong(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  claimed ? STATUS_CLAIMED : STATUS_PENDING,
                  ts,
                  0L));
        }
      }
    }
  }

  static P12EconomyService.RebateClaimResult claimPendingRebatesAtomic(
      P12WaveStateDao stateDao, int characterId, long targetLedgerId) {
    if (stateDao == null || characterId <= 0) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, 0L);
    }
    ensurePointLedgerSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true, connection -> executeRebateClaimInTx(connection, characterId, targetLedgerId, now));
    } catch (BusinessRejectionException rejected) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, 0L);
    }
  }

  private static P12EconomyService.RebateClaimResult executeRebateClaimInTx(
      Connection connection, int characterId, long targetLedgerId, long now) throws SQLException {
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, 0L);
    }
    long accountId = resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, 0L);
    }
    long currentBalance = readAccountCashPoint(connection, accountId);
    List<PendingLedgerTarget> pending = loadPendingLedgerTargets(connection, accountId, targetLedgerId);
    if (pending.isEmpty()) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, currentBalance);
    }
    long[] claimed = markPendingRowsClaimedInTx(connection, accountId, pending, now);
    int claimedCount = (int) claimed[0];
    long claimedPoints = claimed[1];
    if (claimedCount <= 0 || claimedPoints <= 0L) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, currentBalance);
    }
    long balanceAfter = creditAccountCashPointInTx(connection, accountId, claimedPoints);
    insertClaimHistoryInTx(connection, accountId, characterId, claimedPoints, balanceAfter, claimedCount, now);
    return new P12EconomyService.RebateClaimResult(true, 0, claimedCount, claimedPoints, balanceAfter);
  }

  private static List<PendingLedgerTarget> loadPendingLedgerTargets(
      Connection connection, long accountId, long targetLedgerId) throws SQLException {
    String sql =
        targetLedgerId > 0L
            ? "SELECT ledger_id, rebate_points FROM p12_cashshop_point_ledger"
                + " WHERE account_id = ? AND status = 'PENDING' AND ledger_id = ?"
                + " ORDER BY ledger_id ASC"
            : "SELECT ledger_id, rebate_points FROM p12_cashshop_point_ledger"
                + " WHERE account_id = ? AND status = 'PENDING' ORDER BY ledger_id ASC";
    List<PendingLedgerTarget> out = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      if (targetLedgerId > 0L) {
        stmt.setLong(2, targetLedgerId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long pts = rows.getLong(2);
          if (pts > 0L) {
            out.add(new PendingLedgerTarget(rows.getLong(1), pts));
          }
        }
      }
    }
    return out;
  }

  private static long[] markPendingRowsClaimedInTx(
      Connection connection, long accountId, List<PendingLedgerTarget> targets, long now)
      throws SQLException {
    int count = 0;
    long totalPoints = 0L;
    String sql =
        "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?"
            + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (PendingLedgerTarget target : targets) {
        stmt.setLong(1, now);
        stmt.setLong(2, target.ledgerId());
        stmt.setLong(3, accountId);
        if (stmt.executeUpdate() == 1) {
          count++;
          totalPoints = Math.addExact(totalPoints, target.rebatePoints());
        }
      }
    }
    return new long[] {count, totalPoints};
  }

  private static long creditAccountCashPointInTx(
      Connection connection, long accountId, long deltaPoints) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("UPDATE account SET cash_point = cash_point + ? WHERE id = ?")) {
      stmt.setLong(1, deltaPoints);
      stmt.setLong(2, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account not found for rebate credit");
      }
    }
    return readAccountCashPoint(connection, accountId);
  }

  private static void insertClaimHistoryInTx(
      Connection connection,
      long accountId,
      int characterId,
      long claimedPoints,
      long balanceAfter,
      int ledgerCount,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_point_history("
            + "account_id, character_id, event_type, points, balance_after, ledger_count, created_at)"
            + " VALUES(?, ?, 'CLAIMED', ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, claimedPoints);
      stmt.setLong(4, balanceAfter);
      stmt.setInt(5, ledgerCount);
      stmt.setLong(6, now);
      stmt.executeUpdate();
    }
  }
}
