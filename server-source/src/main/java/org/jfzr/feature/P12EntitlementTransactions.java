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
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;
import org.jfzr.feature.P12EntitlementCatalogGuard.PeriodPackageSpec;

final class P12EntitlementTransactions {
  private static final int INTRUSION_CANDIDATE_POOL_LIMIT = 64;

  static final DateTimeFormatter LOG_TS_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final int BPS_DENOMINATOR = 10_000;

  static final int DEFAULT_REBATE_RATE_BPS = 500;

  static final int MAX_POINT_REFUND_ROWS = 100;

  static final int MAX_POINT_LIST_ROWS = 100;

  static final int STATUS_PENDING = 0;

  static final int STATUS_CLAIMED = 1;

  static final int STATUS_CLAIM_PAYOUT = 2;

  static final int STATUS_VOIDED = 3;

  private static final Map<Database, Boolean> QUOTA_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final Map<Database, Boolean> POINT_LEDGER_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final Map<Database, Boolean> COUPON_SCHEMA_READY =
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

  record PrecheckResult(
      long oidProduct, boolean buyable, int reasonCode, long remainDays, int remainQuantity) {}

  record EntitlementPurchase(
      int quantity, int progressedValue, long expiresAt, boolean cashCurrency) {
    EntitlementPurchase(int quantity, int progressedValue) {
      this(quantity, progressedValue, 0L, true);
    }

    EntitlementPurchase(int quantity, int progressedValue, long expiresAt) {
      this(quantity, progressedValue, expiresAt, true);
    }
  }

  @FunctionalInterface
  interface PurchasePostHook {
    void apply(Connection connection, long accountId, long effectiveExpiresAt) throws SQLException;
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
                "CREATE TABLE IF NOT EXISTS p12_intrusion_shop_shelf ("
                    + "character_id INTEGER NOT NULL,"
                    + "renewal_round INTEGER NOT NULL,"
                    + "slot_index INTEGER NOT NULL,"
                    + "oid_product INTEGER NOT NULL,"
                    + "product_id TEXT NOT NULL,"
                    + "price_point INTEGER NOT NULL,"
                    + "updated_at INTEGER NOT NULL,"
                    + "PRIMARY KEY (character_id, slot_index))");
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
        stateDao,
        characterId,
        opcode,
        oidProduct,
        entitlementKey,
        expiresAt,
        progKey,
        progDelta,
        (PreferenceWrite) null,
        (QuotaRule) null);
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
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, null, quotaRule, (PurchasePostHook) null, null);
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
      QuotaRule quotaRule,
      String expectedAccount) {
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, null, quotaRule, (PurchasePostHook) null, expectedAccount);
  }

  static EntitlementPurchase purchaseDurationEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long durationMs,
      QuotaRule quotaRule) {
    return purchaseDurationEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, durationMs, quotaRule, null, null);
  }

  static EntitlementPurchase purchaseDurationEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long durationMs,
      QuotaRule quotaRule,
      PurchasePostHook postHook) {
    return purchaseDurationEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, durationMs, quotaRule, postHook, null);
  }

  static EntitlementPurchase purchaseDurationEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long durationMs,
      QuotaRule quotaRule,
      PurchasePostHook postHook,
      String expectedAccount) {
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, 0L, durationMs, null, 0, null, quotaRule, postHook, expectedAccount);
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
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, 0L, progKey, progDelta, preference, quotaRule, null, null);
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
      String expectedAccount) {
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, 0L, progKey, progDelta, preference, quotaRule, null, expectedAccount);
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
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, preference, quotaRule, postHook, null);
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
      P12WaveStateDao.SqlWriteWork<Void> postHook,
      String expectedAccount) {
    PurchasePostHook adapted =
        postHook == null ? null : (conn, accountId, effectiveExpiresAt) -> postHook.execute(conn);
    return purchaseEntitlementAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, progKey, progDelta, preference, quotaRule, adapted, expectedAccount);
  }

  private static EntitlementPurchase purchaseEntitlementAtomic(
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
      PurchasePostHook postHook,
      String expectedAccount) {
    return runPurchaseAtomic(
        stateDao, characterId, opcode, oidProduct, entitlementKey, expiresAt, 0L, progKey, progDelta, preference, quotaRule, postHook, expectedAccount);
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
      PurchasePostHook postHook,
      String expectedAccount) {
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
                  postHook,
                  expectedAccount));
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  static EntitlementPurchase renewIntrusionShopAtomic(
      P12WaveStateDao stateDao, int characterId, QuotaRule quotaRule) {
    return renewIntrusionShopAtomic(stateDao, characterId, quotaRule, null);
  }

  static EntitlementPurchase renewIntrusionShopAtomic(
      P12WaveStateDao stateDao, int characterId, QuotaRule quotaRule, String expectedAccount) {
    if (stateDao == null
        || characterId <= 0
        || quotaRule == null
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return null;
    }
    ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              executeIntrusionRenewInTx(connection, characterId, quotaRule, now, expectedAccount));
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  private static EntitlementPurchase executeIntrusionRenewInTx(
      Connection connection,
      int characterId,
      QuotaRule quotaRule,
      long now,
      String expectedAccount)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "account")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    QuotaState current = readQuotaRow(connection, characterId, quotaRule.quotaKey());
    boolean expired = current.expiresAt() > 0L && current.expiresAt() <= now;
    int currentUsed = expired ? 0 : current.usedCount();
    int nextRenewalIndex = currentUsed + 1;
    if (quotaRule.defaultMaxCount() > 0 && currentUsed >= quotaRule.defaultMaxCount()) {
      throw new BusinessRejectionException("Character quota limit reached");
    }
    CatalogOffer offer =
        P12EntitlementCatalogGuard.lookupIntrusionRenewOffer(connection, nextRenewalIndex);
    if (offer == null) {
      throw new BusinessRejectionException("Unconfigured intrusion shop renew offer");
    }
    int maxCount = effectiveMaxCount(quotaRule.defaultMaxCount(), offer.purchaseLimit());
    if (maxCount > 0 && currentUsed >= maxCount) {
      throw new BusinessRejectionException("Character quota limit reached");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    verifySessionAccountOwnershipInTx(connection, buyer.accountId(), expectedAccount);
    P12EntitlementCatalogGuard.validateOfferConstraints(
        connection,
        buyer,
        characterId,
        P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION,
        "entitlement_2184",
        offer);
    List<CashCatalogQueries.IntrusionCandidate> candidates =
        CashCatalogQueries.listIntrusionCandidates(connection, INTRUSION_CANDIDATE_POOL_LIMIT);
    if (candidates.isEmpty()) {
      throw new BusinessRejectionException("No intrusion shop candidates available");
    }
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long balanceAfter = settleIntrusionRenewPayment(connection, buyer, characterId, offer);
    long cycleExpiresAt =
        !expired && current.expiresAt() > now ? current.expiresAt() : nextMidnightEpochMs(now);
    int quantity = CashEntitlementState.upsertEntitlementInTx(connection, characterId, "entitlement_2184", 0L);
    CashEntitlementState.upsertDailyQuotaInTx(
        connection, characterId, quotaRule.quotaKey(), nextRenewalIndex, maxCount, cycleExpiresAt, now);
    CashEntitlementState.setProgressionInTx(connection, characterId, "intrusion_shop_renew", nextRenewalIndex, now);
    CashIntrusionShelf.replaceIntrusionShelfInTx(connection, characterId, nextRenewalIndex, candidates, now);
    long cashPointAfter =
        offer.base().cashCurrency()
            ? balanceAfter
            : CashPurchaseJournal.readAccountCashPoint(connection, buyer.accountId());
    CashPurchaseJournal.logCashPurchaseInTx(
        connection,
        buyer.accountId(),
        characterId,
        offer.base().productId(),
        offer.base().price(),
        cashPointAfter);
    return new EntitlementPurchase(
        quantity, nextRenewalIndex, cycleExpiresAt, offer.base().cashCurrency());
  }

  private static long settleIntrusionRenewPayment(
      Connection connection, BuyerIdentity buyer, int characterId, CatalogOffer offer)
      throws SQLException {
    if (offer.base().price() <= 0L) {
      return CashPurchaseJournal.readAccountCashPoint(connection, buyer.accountId());
    }
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    CashPurchaseJournal.recordGoldLedgerInTx(
        connection,
        buyer.accountId(),
        characterId,
        P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION,
        offer.base(),
        balanceAfter);
    return balanceAfter;
  }

  static long nextMidnightEpochMs(long nowMs) {
    return Instant.ofEpochMilli(nowMs)
        .atZone(DailyGrants.ZONE)
        .toLocalDate()
        .plusDays(1)
        .atStartOfDay(DailyGrants.ZONE)
        .toInstant()
        .toEpochMilli();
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
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        false,
        connection ->
            CashPurchasePreview.single(connection, characterId, requestedOpcode, oidProduct, defaultRule, now));
  }

  static List<PrecheckResult> checkPurchaseConstraintsBatch(
      P12WaveStateDao stateDao, int characterId, List<Long> oidProducts) {
    if (stateDao == null || characterId <= 0 || oidProducts == null || oidProducts.isEmpty()) {
      return null;
    }
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        false, connection -> CashPurchasePreview.batch(connection, characterId, oidProducts, now));
  }

  static QuotaState loadQuotaState(P12WaveStateDao stateDao, int characterId, String quotaKey) {
    if (stateDao == null || characterId <= 0 || quotaKey == null || quotaKey.isBlank()) {
      return new QuotaState("", 0, 0, 0L);
    }
    ensureQuotaSchema(stateDao);
    return stateDao.runAtomic(false, connection -> readQuotaRow(connection, characterId, quotaKey));
  }

  static int effectiveMaxCount(int defaultMax, int offerLimit) {
    if (defaultMax > 0 && offerLimit > 0) {
      return Math.min(defaultMax, offerLimit);
    }
    return Math.max(defaultMax, offerLimit);
  }

  static QuotaState readQuotaRow(Connection connection, int characterId, String quotaKey)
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

  static boolean hasTableColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static void syncSoulCapacityInTx(
      Connection connection, int characterId, int baseCapacity, long blockExpiration)
      throws SQLException {
    int delta = CashEntitlementState.readProgressionLevelInTx(connection, characterId, "soul_capacity_delta");
    int finalCapacity = Math.max(baseCapacity, baseCapacity + delta);
    long now = System.currentTimeMillis();
    String upsertSync =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'soul_capacity', 'SYNC', ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value = 'SYNC', level_value = excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsertSync)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, finalCapacity);
      stmt.setLong(3, now);
      stmt.executeUpdate();
    }
    CashEntitlementState.upsertPreferenceInTx(
        connection, characterId, "soul_capacity_block_expiration", Long.toString(blockExpiration));
    CashEntitlementState.syncOptionalSoulCapacityColumnsInTx(connection, characterId, baseCapacity, finalCapacity);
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
      PurchasePostHook postHook)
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
        postHook,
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
      PurchasePostHook postHook,
      String expectedAccount)
      throws SQLException {
    if ((!TradeModels.tableExists(connection, "cash_product")
            && !TradeModels.tableExists(connection, "direct_purchase_product"))
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "account")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    CatalogOffer offer =
        P12EntitlementCatalogGuard.lookupEntitlementOffer(
            connection, characterId, opcode, oidProduct);
    if (offer == null || offer.base().price() <= 0L) {
      throw new BusinessRejectionException("Unconfigured cash shop entitlement");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    verifySessionAccountOwnershipInTx(connection, buyer.accountId(), expectedAccount);
    P12EntitlementCatalogGuard.validateOfferConstraints(
        connection, buyer, characterId, opcode, entitlementKey, offer);
    enforceAccountPlayerSlotLimitInTx(connection, buyer.accountId(), opcode, offer, quotaRule);
    CashEntitlementState.enforceQuotaInTx(connection, characterId, offer, quotaRule, now);
    long customPackageOid = offer.fromDirectCatalog() ? offer.oidProduct() : oidProduct;
    List<CashShopStore.CustomPackageItem> customPackageItems =
        requireCustomPackageItemsInTx(connection, opcode, offer, customPackageOid);
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    CashPurchaseJournal.recordGoldLedgerInTx(connection, buyer.accountId(), characterId, opcode, offer.base(), balanceAfter);
    long effectiveExpiresAt =
        CashEntitlementState.resolveEffectiveExpiresAt(
            connection,
            buyer.accountId(),
            characterId,
            opcode,
            entitlementKey,
            quotaRule,
            expiresAt,
            durationMs,
            now);
    int quantity = CashEntitlementState.upsertEntitlementInTx(connection, characterId, entitlementKey, effectiveExpiresAt);
    if (quotaRule != null) {
      int effectiveMax = effectiveMaxCount(quotaRule.defaultMaxCount(), offer.purchaseLimit());
      CashEntitlementState.upsertQuotaInTx(
          connection, characterId, quotaRule.quotaKey(), effectiveMax, effectiveExpiresAt, now);
    }
    int progressed =
        progKey == null ? 0 : incrementProgressionInTx(connection, characterId, progKey, progDelta);
    if (preference != null && preference.key() != null) {
      CashEntitlementState.upsertPreferenceInTx(
          connection, characterId, preference.key(), preference.resolveValue(progressed));
    }
    if (!customPackageItems.isEmpty()) {
      CashShopStore.grantCustomPackageItemsInTx(
          connection, characterId, customPackageOid, customPackageItems);
    }
    if (postHook != null) {
      postHook.apply(connection, buyer.accountId(), effectiveExpiresAt);
    }
    long cashPointAfter =
        offer.base().cashCurrency()
            ? balanceAfter
            : CashPurchaseJournal.readAccountCashPoint(connection, buyer.accountId());
    long purchaseLogId =
        CashPurchaseJournal.logCashPurchaseInTx(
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
    return new EntitlementPurchase(
        quantity, progressed, effectiveExpiresAt, offer.base().cashCurrency());
  }

  private static void verifySessionAccountOwnershipInTx(
      Connection connection, long accountId, String expectedAccount) throws SQLException {
    if (expectedAccount == null || expectedAccount.isBlank()) {
      return;
    }
    String sql = "SELECT login FROM account WHERE id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Buyer account not found");
        }
        String actualLogin = rows.getString(1);
        if (!expectedAccount.equals(actualLogin)) {
          throw new BusinessRejectionException("Session account does not own character");
        }
      }
    }
  }

  private static void enforceAccountPlayerSlotLimitInTx(
      Connection connection,
      long accountId,
      int opcode,
      CatalogOffer offer,
      QuotaRule quotaRule)
      throws SQLException {
    if (opcode != P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT) {
      return;
    }
    int defaultMax = quotaRule != null ? quotaRule.defaultMaxCount() : 8;
    int accountSlotLimit = effectiveMaxCount(defaultMax, offer.accountMaxQuantity());
    int accountUsed = countAccountPlayerSlotsInTx(connection, accountId);
    if (accountSlotLimit > 0 && accountUsed >= accountSlotLimit) {
      throw new BusinessRejectionException("Account player slot limit reached");
    }
  }

  static int countAccountPlayerSlotsInTx(Connection connection, long accountId)
      throws SQLException {
    if (accountId <= 0L
        || !TradeModels.tableExists(connection, "p12_cashshop_entitlement")
        || !TradeModels.tableExists(connection, "game_character")) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(SUM(e.quantity), 0) FROM p12_cashshop_entitlement e"
            + " JOIN game_character c ON c.id = e.character_id"
            + " WHERE c.account_id = ? AND e.product_key = 'premium_player_slot'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0, rows.getInt(1)) : 0;
      }
    }
  }

  private static List<CashShopStore.CustomPackageItem> requireCustomPackageItemsInTx(
      Connection connection, int opcode, CatalogOffer offer, long packageOid) throws SQLException {
    if (opcode != P12EconomyService.OP_CASHSHOP_BUY_CUSTOM) {
      return List.of();
    }
    boolean requirePackageTable =
        offer.fromDirectCatalog() || TradeModels.tableExists(connection, "direct_purchase_package");
    if (!requirePackageTable) {
      return List.of();
    }
    List<CashShopStore.CustomPackageItem> items =
        CashShopStore.loadCustomPackageItemsInTx(connection, packageOid);
    if (items.isEmpty()) {
      throw new BusinessRejectionException("Custom package has no configured items");
    }
    return items;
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

  static void insertPeriodPackageScheduleInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      PeriodPackageSpec spec,
      long now)
      throws SQLException {
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    String purchaseId = characterId + ":" + oidProduct + ":" + now + ":" + System.nanoTime();
    CashPeriodRewards.expireOldPeriodSchedulesInTx(connection, buyer.accountId(), characterId, oidProduct, purchaseId);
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
              CashPeriodRewards.claimPeriodPackageRewardInTx(
                  connection, characterId, oidProduct, requestedPeriod, today, now));
    } catch (BusinessRejectionException rejected) {
      return CLAIM_ERR_DELIVERY_FAILED;
    }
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
    return Math.addExact(
        Math.multiplyExact(spentPoints / BPS_DENOMINATOR, (long) rateBps),
        ((spentPoints % BPS_DENOMINATOR) * rateBps) / BPS_DENOMINATOR);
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
          CashPurchaseJournal.createPointLedgerTables(connection);
          return null;
        });
    POINT_LEDGER_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static void ensurePointLedgerSchema(Database db) {
    if (db == null || Boolean.TRUE.equals(POINT_LEDGER_SCHEMA_READY.get(db))) {
      return;
    }
    try (Connection connection = db.open()) {
      CashPurchaseJournal.createPointLedgerTables(connection);
      POINT_LEDGER_SCHEMA_READY.put(db, Boolean.TRUE);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize point ledger schema", failure);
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
        || !hasTableColumn(connection, "cash_product", "oid_product")) {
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
      CashPurchaseJournal.createPointLedgerTables(connection);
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
        false, connection -> CashPointHistory.queryPointRefundSnapshotReadOnly(connection, characterId));
  }

  static List<PointListRow> loadPointListEntries(
      P12WaveStateDao stateDao, int characterId, int offset, int limit) {
    if (stateDao == null || characterId <= 0) {
      return List.of();
    }
    int safeOffset = Math.max(0, offset);
    int safeLimit = Math.max(1, Math.min(MAX_POINT_LIST_ROWS, limit));
    return stateDao.runAtomic(
        false, connection -> CashPointHistory.queryPointListReadOnly(connection, characterId, safeOffset, safeLimit));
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
    long accountId = CashPointHistory.resolveAccountIdReadOnly(connection, characterId);
    if (accountId <= 0L) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, 0L);
    }
    long currentBalance = CashPurchaseJournal.readAccountCashPoint(connection, accountId);
    List<CashPurchaseJournal.PendingLedgerTarget> pending = CashPurchaseJournal.loadPendingLedgerTargets(connection, accountId, targetLedgerId);
    if (pending.isEmpty()) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, currentBalance);
    }
    long[] claimed = CashPurchaseJournal.markPendingRowsClaimedInTx(connection, accountId, pending, now);
    int claimedCount = (int) claimed[0];
    long claimedPoints = claimed[1];
    if (claimedCount <= 0 || claimedPoints <= 0L) {
      return new P12EconomyService.RebateClaimResult(false, 1, 0, 0L, currentBalance);
    }
    long balanceAfter = CashPurchaseJournal.creditAccountCashPointInTx(connection, accountId, claimedPoints);
    CashPurchaseJournal.insertClaimHistoryInTx(connection, accountId, characterId, claimedPoints, balanceAfter, claimedCount, now);
    CashShopStore.recordCashCreditJournalInTx(
        connection,
        P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
        null,
        accountId,
        "p12_cashshop_rebate",
        claimedPoints,
        0L,
        balanceAfter,
        0L);
    return new P12EconomyService.RebateClaimResult(true, 0, claimedCount, claimedPoints, balanceAfter);
  }

  static void ensureCouponSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(COUPON_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement st = connection.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon ("
                    + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "character_id INTEGER NOT NULL,"
                    + "target_oid_product INTEGER NOT NULL DEFAULT 0,"
                    + "discount_rate INTEGER NOT NULL DEFAULT 0,"
                    + "expires_at INTEGER NOT NULL DEFAULT 0,"
                    + "status TEXT NOT NULL DEFAULT 'AVAILABLE',"
                    + "used_at INTEGER NOT NULL DEFAULT 0,"
                    + "used_oid_product INTEGER NOT NULL DEFAULT 0)");
          }
          return null;
        });
    COUPON_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static boolean useDiscountCouponAtomic(
      P12WaveStateDao stateDao, int characterId, long couponId, long targetOidProduct) {
    if (stateDao == null
        || characterId <= 0
        || couponId <= 0L
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return false;
    }
    ensureCouponSchema(stateDao);
    ensurePointLedgerSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              CashDiscountCoupon.useDiscountCouponInTx(connection, characterId, couponId, targetOidProduct, now));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  static boolean resetGachaBoardAtomic(
      P12WaveStateDao stateDao, int characterId, long oidProduct, String eventId) {
    return resetGachaBoardAtomic(stateDao, characterId, oidProduct, eventId, null);
  }

  static boolean resetGachaBoardAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      long oidProduct,
      String eventId,
      String expectedAccount) {
    if (stateDao == null
        || characterId <= 0
        || oidProduct <= 0L
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return false;
    }
    P12GachaBoardService.ensureSchema(stateDao);
    String safeEventId =
        eventId == null || eventId.isBlank() ? P12GachaBoardService.DEFAULT_EVENT_ID : eventId.trim();
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              resetGachaBoardInTx(
                  connection, characterId, oidProduct, safeEventId, now, expectedAccount));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static boolean resetGachaBoardInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      String eventId,
      long now,
      String expectedAccount)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    CatalogOffer offer =
        P12EntitlementCatalogGuard.lookupDirectPurchaseGachaResetOffer(connection, oidProduct);
    if (offer == null || offer.base().price() <= 0L || !offer.base().cashCurrency()) {
      throw new BusinessRejectionException("Unknown or unconfigured gacha reset tier");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    verifySessionAccountOwnershipInTx(connection, buyer.accountId(), expectedAccount);
    P12EntitlementCatalogGuard.validateOfferConstraints(
        connection,
        buyer,
        characterId,
        P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        offer.base().productId(),
        offer);
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long cashAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    CashPurchaseJournal.recordGoldLedgerInTx(
        connection,
        buyer.accountId(),
        characterId,
        P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        offer.base(),
        cashAfter);
    CashPurchaseJournal.logCashPurchaseInTx(
        connection,
        buyer.accountId(),
        characterId,
        offer.base().productId(),
        offer.base().price(),
        cashAfter);
    incrementProgressionInTx(connection, characterId, "gacha_board_cash_reset", 1);
    refreshGachaBoardRowInTx(connection, characterId, eventId, now);
    return true;
  }

  private static void refreshGachaBoardRowInTx(
      Connection connection, int characterId, String eventId, long now) throws SQLException {
    int boardSize = P12GachaBoardService.DEFAULT_BOARD_SIZE;
    int resetCount = 0;
    int maxReset = P12GachaBoardService.DEFAULT_MAX_RESET_COUNT;
    String readSql =
        "SELECT board_size, reset_count, max_reset_count FROM p12_gacha_board"
            + " WHERE character_id = ? AND event_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(readSql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          boardSize = Math.max(1, rows.getInt(1));
          resetCount = rows.getInt(2);
          maxReset = Math.max(rows.getInt(3), resetCount + 1);
        }
      }
    }
    int nextReset = resetCount + 1;
    P12GachaBoardService.BoardState fresh =
        P12GachaBoardCodec.buildShuffledBoard(
            characterId, eventId, boardSize, nextReset, Math.max(maxReset, nextReset));
    String upsertSql =
        "INSERT INTO p12_gacha_board(character_id, event_id, board_size, opened_mask,"
            + " grand_prize_mask, reset_count, max_reset_count, cell_rewards_json, updated_at)"
            + " VALUES(?, ?, ?, 0, ?, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, event_id) DO UPDATE SET"
            + " opened_mask = 0, grand_prize_mask = excluded.grand_prize_mask,"
            + " reset_count = excluded.reset_count, max_reset_count = excluded.max_reset_count,"
            + " cell_rewards_json = excluded.cell_rewards_json, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsertSql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      stmt.setInt(3, fresh.boardSize());
      stmt.setInt(4, fresh.grandPrizeMask());
      stmt.setInt(5, fresh.resetCount());
      stmt.setInt(6, fresh.maxResetCount());
      stmt.setString(7, P12GachaBoardCodec.encodeCellsJson(fresh.cells()));
      stmt.setLong(8, now);
      stmt.executeUpdate();
    }
  }
}
