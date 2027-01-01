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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.CashCatalogQueries.CatalogProductRow;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;
import org.jfzr.feature.P12EntitlementCatalogGuard.PeriodPackageSpec;

final class P12EntitlementTransactions {
  private static final long DAY_MS = 86_400_000L;
  private static final int INTRUSION_SHELF_SLOTS = 6;
  private static final int INTRUSION_CANDIDATE_POOL_LIMIT = 64;
  private static final DateTimeFormatter LOG_TS_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  static final int CONSTRAINT_OK = 0;
  static final int CONSTRAINT_NOT_FOUND = 1;
  static final int CONSTRAINT_OFF_SHELF = 2;
  static final int CONSTRAINT_CLASS_MISMATCH = 3;
  static final int CONSTRAINT_LEVEL_MISMATCH = 4;
  static final int CONSTRAINT_VIP_REQUIRED = 5;
  static final int CONSTRAINT_OUTSIDE_SALE_WINDOW = 6;
  static final int CONSTRAINT_COOLDOWN_ACTIVE = 7;
  static final int CONSTRAINT_SOLD_OUT = 8;
  static final int CONSTRAINT_LIMIT_REACHED = 9;
  static final int CONSTRAINT_ALREADY_OWNED = 10;
  static final int UNLIMITED_REMAIN_QUANTITY = 9999;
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
    int quantity = upsertEntitlementInTx(connection, characterId, "entitlement_2184", 0L);
    upsertDailyQuotaInTx(
        connection, characterId, quotaRule.quotaKey(), nextRenewalIndex, maxCount, cycleExpiresAt, now);
    setProgressionInTx(connection, characterId, "intrusion_shop_renew", nextRenewalIndex, now);
    replaceIntrusionShelfInTx(connection, characterId, nextRenewalIndex, candidates, now);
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
    return new EntitlementPurchase(
        quantity, nextRenewalIndex, cycleExpiresAt, offer.base().cashCurrency());
  }

  private static long settleIntrusionRenewPayment(
      Connection connection, BuyerIdentity buyer, int characterId, CatalogOffer offer)
      throws SQLException {
    if (offer.base().price() <= 0L) {
      return readAccountCashPoint(connection, buyer.accountId());
    }
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    recordGoldLedgerInTx(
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

  private static void upsertDailyQuotaInTx(
      Connection connection,
      int characterId,
      String quotaKey,
      int usedCount,
      int maxCount,
      long expiresAt,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count,"
            + " last_purchased_at, expires_at, updated_at) VALUES(?, ?, ?, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, quota_key) DO UPDATE SET"
            + " used_count = excluded.used_count,"
            + " max_count = CASE WHEN excluded.max_count > 0 THEN excluded.max_count ELSE max_count END,"
            + " last_purchased_at = excluded.last_purchased_at,"
            + " expires_at = excluded.expires_at,"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      stmt.setInt(3, Math.max(0, usedCount));
      stmt.setInt(4, Math.max(0, maxCount));
      stmt.setLong(5, now);
      stmt.setLong(6, Math.max(0L, expiresAt));
      stmt.setLong(7, now);
      stmt.executeUpdate();
    }
  }

  private static void setProgressionInTx(
      Connection connection, int characterId, String stateKey, int levelValue, long now)
      throws SQLException {
    String upsert =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, ?, 'EXP', ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " level_value = excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      stmt.setInt(3, levelValue);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
  }

  private static void replaceIntrusionShelfInTx(
      Connection connection,
      int characterId,
      int renewalRound,
      List<CashCatalogQueries.IntrusionCandidate> candidates,
      long now)
      throws SQLException {
    List<String> previousProductIds = readIntrusionShelfProductIds(connection, characterId);
    List<CashCatalogQueries.IntrusionCandidate> selected =
        selectDistinctIntrusionShelf(candidates, previousProductIds, characterId, renewalRound, now);
    try (PreparedStatement del =
        connection.prepareStatement("DELETE FROM p12_intrusion_shop_shelf WHERE character_id = ?")) {
      del.setInt(1, characterId);
      del.executeUpdate();
    }
    String insert =
        "INSERT INTO p12_intrusion_shop_shelf(character_id, renewal_round, slot_index,"
            + " oid_product, product_id, price_point, updated_at) VALUES(?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ins = connection.prepareStatement(insert)) {
      for (int slot = 0; slot < selected.size(); slot++) {
        CashCatalogQueries.IntrusionCandidate item = selected.get(slot);
        ins.setInt(1, characterId);
        ins.setInt(2, renewalRound);
        ins.setInt(3, slot);
        ins.setLong(4, item.oidProduct());
        ins.setString(5, item.productId());
        ins.setInt(6, item.pricePoint());
        ins.setLong(7, now);
        ins.addBatch();
      }
      ins.executeBatch();
    }
  }

  private static List<String> readIntrusionShelfProductIds(Connection connection, int characterId)
      throws SQLException {
    var ids = new ArrayList<String>();
    String sql =
        "SELECT product_id FROM p12_intrusion_shop_shelf WHERE character_id = ? ORDER BY slot_index";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getString(1));
        }
      }
    }
    return ids;
  }

  private static List<CashCatalogQueries.IntrusionCandidate> selectDistinctIntrusionShelf(
      List<CashCatalogQueries.IntrusionCandidate> candidates,
      List<String> previousProductIds,
      int characterId,
      int renewalRound,
      long now) {
    int slotCount = Math.min(INTRUSION_SHELF_SLOTS, candidates.size());
    var pool = new ArrayList<>(candidates);
    long seed = now ^ ((long) characterId << 32) ^ (renewalRound * 0x9E3779B97F4A7C15L);
    Collections.shuffle(pool, new Random(seed));
    var selected = new ArrayList<>(pool.subList(0, slotCount));
    if (previousProductIds.isEmpty()) {
      return selected;
    }
    if (pool.size() > slotCount && sameProductSet(selected, previousProductIds)) {
      Collections.rotate(pool, slotCount);
      return new ArrayList<>(pool.subList(0, slotCount));
    }
    if (slotCount > 1 && sameProductOrder(selected, previousProductIds)) {
      Collections.rotate(selected, 1);
    }
    return selected;
  }

  private static boolean sameProductSet(
      List<CashCatalogQueries.IntrusionCandidate> selected, List<String> previousProductIds) {
    if (selected.size() != previousProductIds.size()) {
      return false;
    }
    var currentSet = new HashSet<String>(selected.size());
    for (CashCatalogQueries.IntrusionCandidate item : selected) {
      currentSet.add(item.productId());
    }
    return currentSet.equals(new HashSet<>(previousProductIds));
  }

  private static boolean sameProductOrder(
      List<CashCatalogQueries.IntrusionCandidate> selected, List<String> previousProductIds) {
    if (selected.size() != previousProductIds.size()) {
      return false;
    }
    for (int i = 0; i < selected.size(); i++) {
      if (!selected.get(i).productId().equals(previousProductIds.get(i))) {
        return false;
      }
    }
    return true;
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
            evaluateBuyableInTx(connection, characterId, requestedOpcode, oidProduct, defaultRule, now));
  }

  static List<PrecheckResult> checkPurchaseConstraintsBatch(
      P12WaveStateDao stateDao, int characterId, List<Long> oidProducts) {
    if (stateDao == null || characterId <= 0 || oidProducts == null || oidProducts.isEmpty()) {
      return null;
    }
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        false, connection -> evaluateBatchInTx(connection, characterId, oidProducts, now));
  }

  private static List<PrecheckResult> evaluateBatchInTx(
      Connection connection, int characterId, List<Long> oidProducts, long now)
      throws SQLException {
    List<PrecheckResult> results = new ArrayList<>(oidProducts.size());
    if (!TradeModels.tableExists(connection, "game_character")) {
      for (long oid : oidProducts) {
        results.add(new PrecheckResult(oid, false, CONSTRAINT_NOT_FOUND, 0L, 0));
      }
      return results;
    }
    try (PrecheckSession session = PrecheckSession.open(connection, characterId, now)) {
      if (session.buyer == null) {
        for (long oid : oidProducts) {
          results.add(new PrecheckResult(oid, false, CONSTRAINT_NOT_FOUND, 0L, 0));
        }
        return results;
      }
      for (long oid : oidProducts) {
        results.add(evaluateOidInSession(session, characterId, oid));
      }
      return results;
    }
  }

  private static BuyableStatus evaluateBuyableInTx(
      Connection connection,
      int characterId,
      int requestedOpcode,
      long oidProduct,
      QuotaRule defaultRule,
      long now)
      throws SQLException {
    if ((!TradeModels.tableExists(connection, "cash_product")
            && !TradeModels.tableExists(connection, "direct_purchase_product"))
        || !TradeModels.tableExists(connection, "game_character")) {
      return new BuyableStatus(false, 0L);
    }
    try (PrecheckSession session = PrecheckSession.open(connection, characterId, now)) {
      if (session.buyer == null) {
        return new BuyableStatus(false, 0L);
      }
      PrecheckResult result =
          requestedOpcode > 0 || oidProduct <= 0L
              ? evaluateExplicitOrDefaultInSession(
                  session, characterId, requestedOpcode, oidProduct, defaultRule)
              : evaluateOidInSession(session, characterId, oidProduct);
      return new BuyableStatus(result.buyable(), result.remainDays());
    }
  }

  private static PrecheckResult evaluateExplicitOrDefaultInSession(
      PrecheckSession session,
      int characterId,
      int requestedOpcode,
      long oidProduct,
      QuotaRule defaultRule)
      throws SQLException {
    BuyableTarget target =
        resolveBuyableTarget(session.connection, requestedOpcode, oidProduct, defaultRule);
    if (target == null) {
      return new PrecheckResult(oidProduct, false, CONSTRAINT_NOT_FOUND, 0L, 0);
    }
    return evaluateEntitlementTargetInSession(session, characterId, target);
  }

  private static PrecheckResult evaluateOidInSession(
      PrecheckSession session, int characterId, long oidProduct) throws SQLException {
    if (oidProduct <= 0L) {
      return new PrecheckResult(oidProduct, false, CONSTRAINT_NOT_FOUND, 0L, 0);
    }
    CatalogProductRow cashRow = session.findCashProduct(oidProduct);
    if (cashRow != null) {
      int inferred = inferOpcodeFromProduct(cashRow.productId(), cashRow.category());
      if (inferred > 0) {
        BuyableTarget target =
            new BuyableTarget(
                inferred,
                oidProduct,
                P12CashShop.quotaRuleForOpcode(inferred),
                P12CashShop.entitlementKeyForOpcode(session.connection, inferred, oidProduct));
        return evaluateCatalogRowInSession(session, characterId, cashRow, target);
      }
      return evaluateCatalogRowInSession(session, characterId, cashRow, null);
    }
    CatalogProductRow directRow = session.findDirectProduct(oidProduct);
    if (directRow != null) {
      int inferred = P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oidProduct);
      BuyableTarget target = inferred > 0
          ? new BuyableTarget(
              inferred,
              oidProduct,
              inferred == P12EconomyService.OP_CASHSHOP_PERIOD_PKG
                  ? P12CashShop.periodPackageQuotaRule(oidProduct)
                  : P12CashShop.quotaRuleForOpcode(inferred),
              P12CashShop.entitlementKeyForOpcode(session.connection, inferred, oidProduct))
          : null;
      return evaluateCatalogRowInSession(session, characterId, directRow, target);
    }
    BuyableTarget legacy = resolveTargetByOid(session.connection, oidProduct);
    if (legacy != null) {
      return evaluateEntitlementTargetInSession(session, characterId, legacy);
    }
    return new PrecheckResult(oidProduct, false, CONSTRAINT_NOT_FOUND, 0L, 0);
  }

  private static PrecheckResult evaluateEntitlementTargetInSession(
      PrecheckSession session, int characterId, BuyableTarget target) throws SQLException {
    if (!session.hasCashProduct && !session.hasDirectProduct) {
      return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_NOT_FOUND, 0L, 0);
    }
    QuotaRule rule = target.quotaRule();
    boolean isIntrusion = target.opcode() == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
    CatalogOffer offer;
    if (isIntrusion) {
      String quotaKey = rule != null ? rule.quotaKey() : "intrusion_shop_renew";
      QuotaState rawState = readQuotaRowIfExists(session, characterId, quotaKey);
      int effectiveUsed =
          rawState.expiresAt() > 0L && rawState.expiresAt() <= session.nowMillis ? 0 : rawState.usedCount();
      offer = P12EntitlementCatalogGuard.lookupIntrusionRenewOffer(session.connection, effectiveUsed + 1);
      if (offer == null) {
        long remainDays = rawState.expiresAt() > session.nowMillis
            ? Math.max(1L, (rawState.expiresAt() - session.nowMillis + DAY_MS - 1L) / DAY_MS) : 0L;
        return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, remainDays, 0);
      }
    } else {
      offer =
          P12EntitlementCatalogGuard.lookupEntitlementOffer(
              session.connection, characterId, target.opcode(), target.oidProduct());
      if (offer == null || offer.base().price() <= 0L) {
        return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_NOT_FOUND, 0L, 0);
      }
    }
    CatalogProductRow row = catalogRowFromOffer(session, target.oidProduct(), offer);
    return evaluateCatalogRowInSession(session, characterId, row, target);
  }

  private static CatalogProductRow catalogRowFromOffer(
      PrecheckSession session, long oidProduct, CatalogOffer offer) throws SQLException {
    int sold = 0;
    int limit = offer.limitProductCount();
    if (offer.hasSoldCount() && offer.hasLimitProductCount()) {
      int[] stock = readGlobalStock(session.connection, offer);
      sold = stock[0];
      limit = stock[1];
    }
    return new CatalogProductRow(
        offer.directPurchase() ? "direct_purchase_product" : "cash_product",
        oidProduct > 0L ? oidProduct : offer.oidProduct(),
        offer.base().productId(),
        offer.category(),
        offer.base().price(),
        true,
        offer.base().cashCurrency(),
        !offer.base().cashCurrency(),
        offer.usableClass(),
        offer.minLevel(),
        offer.maxLevel(),
        offer.isBuyableVip(),
        offer.salePeriodStart(),
        offer.salePeriodEnd(),
        offer.salePeriodMicros(),
        offer.limitWeek(),
        offer.limitTime(),
        offer.purchaseLimit(),
        offer.accountMaxQuantity(),
        offer.purchaseInterval(),
        limit,
        sold,
        offer.hasSoldCount(),
        offer.hasLimitProductCount());
  }

  private static PrecheckResult evaluateCatalogRowInSession(
      PrecheckSession session, int characterId, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    QuotaRule rule = entitlement != null ? entitlement.quotaRule() : null;
    long quotaRemainDays = 0L;
    QuotaState quotaState = null;
    if (rule != null) {
      quotaState = readQuotaRowIfExists(session, characterId, rule.quotaKey());
      quotaRemainDays = computeRemainDays(quotaState.expiresAt(), session.nowMillis);
    }
    if (row.limitProductCount() < 0
        || (row.limitProductCount() > 0 && !row.hasSoldCount())) {
      return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_SOLD_OUT, quotaRemainDays, 0);
    }
    int baseFailure = checkBasicAvailability(session, row);
    if (baseFailure != CONSTRAINT_OK) {
      return new PrecheckResult(row.oidProduct(), false, baseFailure, quotaRemainDays, 0);
    }
    CashShopCatalogPolicy.CooldownResult cooldown =
        CashShopCatalogPolicy.evaluatePurchaseCooldown(
            session.connection,
            session.buyer.accountId(),
            characterId,
            row.logProductKey(),
            row.purchaseInterval(),
            session.nowDateTime,
            session.logCols);
    if (!cooldown.allowed()) {
      long remainDays = Math.max(quotaRemainDays, cooldown.remainDays());
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_COOLDOWN_ACTIVE, remainDays, 0);
    }
    if (entitlement != null
        && P12EntitlementCatalogGuard.isOneTimeEntitlement(entitlement.opcode())
        && P12EntitlementCatalogGuard.hasEntitlementRow(
            session.connection, characterId, entitlement.entitlementKey())) {
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_ALREADY_OWNED, quotaRemainDays, 0);
    }
    if (rule != null && rule.rejectWhileActive() && quotaState.expiresAt() > session.nowMillis) {
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_ALREADY_OWNED, quotaRemainDays, 0);
    }
    int stepUpFailure = checkVipStepUpTransition(session, row, entitlement);
    if (stepUpFailure != CONSTRAINT_OK) {
      return new PrecheckResult(row.oidProduct(), false, stepUpFailure, quotaRemainDays, 0);
    }
    return evaluateStockAndLimitsInSession(
        session, characterId, row, entitlement, quotaState, quotaRemainDays);
  }

  private static int checkVipStepUpTransition(
      PrecheckSession session, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    if (entitlement == null
        || entitlement.opcode() != P12EconomyService.OP_CASHSHOP_VIP_STEP_UP) {
      return CONSTRAINT_OK;
    }
    var spec = P12EntitlementCatalogGuard.directSpecFor(entitlement.opcode(), row.oidProduct());
    if (spec == null || spec.targetVipStep() <= 0) {
      return CONSTRAINT_NOT_FOUND;
    }
    if (!TradeModels.tableExists(session.connection, "account_vip")) {
      return CONSTRAINT_VIP_REQUIRED;
    }
    int currentStep = readAccountVipStep(session.connection, session.buyer.accountId());
    if (currentStep >= spec.targetVipStep()) {
      return CONSTRAINT_ALREADY_OWNED;
    }
    return currentStep == spec.targetVipStep() - 1 ? CONSTRAINT_OK : CONSTRAINT_VIP_REQUIRED;
  }

  private static int readAccountVipStep(Connection connection, long accountId) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT vip_step FROM account_vip WHERE account_id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  private static int checkBasicAvailability(PrecheckSession session, CatalogProductRow row)
      throws SQLException {
    boolean priceAllowed =
        row.effectivePrice() > 0L
            || P12EntitlementCatalogGuard.isOfficialFreeDirectOffer(
                row.sourceTable(), row.oidProduct(), row.effectivePrice());
    if (!row.onShelf() || !priceAllowed || (!row.cashUsable() && !row.goldUsable())) {
      return CONSTRAINT_OFF_SHELF;
    }
    if (row.usableClass() != 0
        && (!session.buyer.hasClassColumn() || session.buyer.classId() != row.usableClass())) {
      return CONSTRAINT_CLASS_MISMATCH;
    }
    if (!CashShopCatalogPolicy.withinLevelRange(
        session.buyer.level(), session.buyer.hasLevelColumn(), row.minLevel(), row.maxLevel())) {
      return CONSTRAINT_LEVEL_MISMATCH;
    }
    if (row.isBuyableVip() != 0 && !session.isVipActive()) {
      return CONSTRAINT_VIP_REQUIRED;
    }
    boolean windowOk =
        CashShopCatalogPolicy.withinSalePeriod(
                row.salePeriodStart(), row.salePeriodEnd(), session.nowDateTime)
            && (!"direct_purchase_product".equals(row.sourceTable())
                || CashShopCatalogPolicy.withinSalePeriodMicros(
                    row.salePeriodMicros(), session.nowDateTime));
    if (!windowOk
        || !CashShopCatalogPolicy.withinLimitWeek(row.limitWeek(), session.nowDateTime.getDayOfWeek())
        || !CashShopCatalogPolicy.withinLimitTime(row.limitTime(), session.nowDateTime.toLocalTime())) {
      return CONSTRAINT_OUTSIDE_SALE_WINDOW;
    }
    return CONSTRAINT_OK;
  }

  private static PrecheckResult evaluateStockAndLimitsInSession(
      PrecheckSession session,
      int characterId,
      CatalogProductRow row,
      BuyableTarget entitlement,
      QuotaState quotaState,
      long quotaRemainDays)
      throws SQLException {
    int remainQty = UNLIMITED_REMAIN_QUANTITY;
    if (row.hasSoldCount() && row.hasLimitProductCount() && row.limitProductCount() > 0) {
      int stockRemain = row.limitProductCount() - row.soldCount();
      if (stockRemain <= 0) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_SOLD_OUT, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, stockRemain);
    }
    int opcode = entitlement != null ? entitlement.opcode() : 0;
    int charLimit = P12EntitlementCatalogGuard.defaultCharLimitForOpcode(opcode, row.purchaseLimit());
    if (charLimit > 0) {
      int bought = readCharacterBoughtCount(session, characterId, row, entitlement);
      if (bought >= charLimit) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, charLimit - bought);
    }
    if (row.accountMaxQuantity() > 0) {
      if (!session.hasPurchaseLog) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      int acctBought =
          P12EntitlementCatalogGuard.countPurchaseLog(
              session.connection, "account_id", session.buyer.accountId(), row.logProductKey());
      if (acctBought >= row.accountMaxQuantity()) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, row.accountMaxQuantity() - acctBought);
    }
    QuotaRule rule = entitlement != null ? entitlement.quotaRule() : null;
    if (opcode == P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT) {
      int defaultMax = rule != null ? rule.defaultMaxCount() : 8;
      int accountSlotLimit = effectiveMaxCount(defaultMax, row.accountMaxQuantity());
      int accountUsed = countAccountPlayerSlotsInTx(session.connection, session.buyer.accountId());
      if (accountSlotLimit > 0 && accountUsed >= accountSlotLimit) {
        return new PrecheckResult(
            row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      if (accountSlotLimit > 0) {
        remainQty = Math.min(remainQty, accountSlotLimit - accountUsed);
      }
    }
    if (rule != null) {
      boolean isIntrusion = opcode == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
      int effectiveUsed =
          isIntrusion && quotaState.expiresAt() > 0L && quotaState.expiresAt() <= session.nowMillis
              ? 0
              : quotaState.usedCount();
      if (isIntrusion
          && row.oidProduct() == P12EntitlementCatalogGuard.INTRUSION_RENEW_FREE_OID
          && effectiveUsed > 0) {
        return new PrecheckResult(
            row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      int maxCount = effectiveMaxCount(rule.defaultMaxCount(), row.purchaseLimit());
      if (maxCount > 0) {
        int quotaRemain = maxCount - effectiveUsed;
        if (quotaRemain <= 0) {
          return new PrecheckResult(
              row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
        }
        remainQty = Math.min(remainQty, quotaRemain);
      }
    }
    if (entitlement != null && P12EntitlementCatalogGuard.isOneTimeEntitlement(opcode)) {
      remainQty = Math.min(remainQty, 1);
    }
    return new PrecheckResult(row.oidProduct(), true, CONSTRAINT_OK, quotaRemainDays, remainQty);
  }

  private static int readCharacterBoughtCount(
      PrecheckSession session, int characterId, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    if (session.hasPurchaseLog) {
      return P12EntitlementCatalogGuard.countPurchaseLog(
          session.connection, "character_id", characterId, row.logProductKey());
    }
    if (entitlement != null) {
      return P12EntitlementCatalogGuard.readEntitlementQty(
          session.connection, characterId, entitlement.entitlementKey());
    }
    return 0;
  }

  private static long computeRemainDays(long expiresAt, long now) {
    if (expiresAt <= now) {
      return 0L;
    }
    return Math.max(1L, (expiresAt - now + DAY_MS - 1L) / DAY_MS);
  }

  private static int[] readGlobalStock(Connection connection, CatalogOffer offer) throws SQLException {
    String table = offer.directPurchase() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.directPurchase() ? "oid_product" : "product_id";
    String sql =
        "SELECT COALESCE(sold_count, 0), COALESCE(limit_product_count, 0)"
            + " FROM " + table + " WHERE " + keyCol + " = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.directPurchase()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new int[] {rows.getInt(1), rows.getInt(2)} : new int[] {0, 0};
      }
    }
  }

  private static QuotaState readQuotaRowIfExists(
      PrecheckSession session, int characterId, String quotaKey) throws SQLException {
    if (!session.hasQuotaTable) {
      return new QuotaState(quotaKey, 0, 0, 0L);
    }
    return readQuotaRow(session.connection, characterId, quotaKey);
  }

  private static final class PrecheckSession implements AutoCloseable {
    final Connection connection;
    final BuyerIdentity buyer;
    final long nowMillis;
    final LocalDateTime nowDateTime;
    final boolean hasCashProduct;
    final Set<String> cashCols;
    final PreparedStatement cashByOidStmt;
    final boolean hasDirectProduct;
    final Set<String> directCols;
    final PreparedStatement directByOidStmt;
    final boolean hasPurchaseLog;
    final Set<String> logCols;
    final boolean hasQuotaTable;
    private Boolean vipActive;

    private PrecheckSession(
        Connection connection,
        BuyerIdentity buyer,
        long nowMillis,
        LocalDateTime nowDateTime,
        boolean hasCashProduct,
        Set<String> cashCols,
        PreparedStatement cashByOidStmt,
        boolean hasDirectProduct,
        Set<String> directCols,
        PreparedStatement directByOidStmt,
        boolean hasPurchaseLog,
        Set<String> logCols,
        boolean hasQuotaTable) {
      this.connection = connection;
      this.buyer = buyer;
      this.nowMillis = nowMillis;
      this.nowDateTime = nowDateTime;
      this.hasCashProduct = hasCashProduct;
      this.cashCols = cashCols;
      this.cashByOidStmt = cashByOidStmt;
      this.hasDirectProduct = hasDirectProduct;
      this.directCols = directCols;
      this.directByOidStmt = directByOidStmt;
      this.hasPurchaseLog = hasPurchaseLog;
      this.logCols = logCols;
      this.hasQuotaTable = hasQuotaTable;
    }

    static PrecheckSession open(Connection connection, int characterId, long nowMillis)
        throws SQLException {
      BuyerIdentity buyer;
      try {
        buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
      } catch (BusinessRejectionException missing) {
        return new PrecheckSession(
            connection, null, nowMillis, DailyGrants.now(),
            false, Set.of(), null, false, Set.of(), null, false, Set.of(), false);
      }
      boolean hasCash = TradeModels.tableExists(connection, "cash_product");
      Set<String> cashCols = hasCash ? CashCatalogQueries.loadTableColumns(connection, "cash_product") : Set.of();
      PreparedStatement cashStmt =
          hasCash && cashCols.contains("oid_product")
              ? connection.prepareStatement(CashCatalogQueries.buildCashProductByOidSql(cashCols))
              : null;
      boolean hasDirect = TradeModels.tableExists(connection, "direct_purchase_product");
      Set<String> directCols =
          hasDirect ? CashCatalogQueries.loadTableColumns(connection, "direct_purchase_product") : Set.of();
      PreparedStatement directStmt =
          hasDirect && directCols.contains("oid_product")
              ? connection.prepareStatement(CashCatalogQueries.buildDirectPurchaseByOidSql(directCols))
              : null;
      boolean hasLog = TradeModels.tableExists(connection, "cash_purchase_log");
      Set<String> logCols = hasLog ? CashCatalogQueries.loadTableColumns(connection, "cash_purchase_log") : Set.of();
      boolean hasQuota = TradeModels.tableExists(connection, "p12_cashshop_quota");
      return new PrecheckSession(
          connection, buyer, nowMillis, DailyGrants.now(),
          hasCash, cashCols, cashStmt, hasDirect, directCols, directStmt, hasLog, logCols, hasQuota);
    }

    CatalogProductRow findCashProduct(long oidProduct) throws SQLException {
      if (cashByOidStmt == null) {
        return null;
      }
      return CashCatalogQueries.queryCashProductByOid(cashByOidStmt, cashCols, oidProduct);
    }

    CatalogProductRow findDirectProduct(long oidProduct) throws SQLException {
      if (directByOidStmt == null) {
        return null;
      }
      return CashCatalogQueries.queryDirectPurchaseByOid(directByOidStmt, directCols, oidProduct);
    }

    boolean isVipActive() throws SQLException {
      if (vipActive == null) {
        vipActive =
            TradeModels.tableExists(connection, "account_vip")
                && CashShopCatalogPolicy.hasActiveVip(connection, buyer.accountId(), nowDateTime);
      }
      return vipActive;
    }

    @Override
    public void close() throws SQLException {
      SQLException firstError = null;
      if (cashByOidStmt != null) {
        try {
          cashByOidStmt.close();
        } catch (SQLException ex) {
          firstError = ex;
        }
      }
      if (directByOidStmt != null) {
        try {
          directByOidStmt.close();
        } catch (SQLException ex) {
          if (firstError == null) {
            firstError = ex;
          } else {
            firstError.addSuppressed(ex);
          }
        }
      }
      if (firstError != null) {
        throw firstError;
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
          P12CashShop.entitlementKeyForOpcode(connection, requestedOpcode, oidProduct));
    }
    if (oidProduct <= 0L) {
      int opcode = P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
      QuotaRule rule = defaultRule != null ? defaultRule : P12CashShop.quotaRuleForOpcode(opcode);
      return new BuyableTarget(
          opcode, 0L, rule, P12CashShop.entitlementKeyForOpcode(connection, opcode, 0L));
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
          P12CashShop.entitlementKeyForOpcode(connection, op, oidProduct));
    }
    int directOpcode = P12EntitlementCatalogGuard.inferOpcodeFromDirectOid(oidProduct);
    if (directOpcode > 0 && TradeModels.tableExists(connection, "direct_purchase_product")) {
      return new BuyableTarget(
          directOpcode,
          oidProduct,
          P12CashShop.quotaRuleForOpcode(directOpcode),
          P12CashShop.entitlementKeyForOpcode(connection, directOpcode, oidProduct));
    }
    if (TradeModels.tableExists(connection, "cash_product")) {
      boolean hasCategory = hasTableColumn(connection, "cash_product", "category");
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
                P12CashShop.entitlementKeyForOpcode(connection, inferred, oidProduct));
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
          P12CashShop.entitlementKeyForOpcode(connection, asOpcode, 0L));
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

  private static boolean hasTableColumn(Connection connection, String tableName, String columnName)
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
    int delta = readProgressionLevelInTx(connection, characterId, "soul_capacity_delta");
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
    upsertPreferenceInTx(
        connection, characterId, "soul_capacity_block_expiration", Long.toString(blockExpiration));
    syncOptionalSoulCapacityColumnsInTx(connection, characterId, baseCapacity, finalCapacity);
  }

  private static int readProgressionLevelInTx(
      Connection connection, int characterId, String stateKey) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void syncOptionalSoulCapacityColumnsInTx(
      Connection connection, int characterId, int baseCapacity, int finalCapacity)
      throws SQLException {
    if (hasTableColumn(connection, "game_character", "soul_capacity")) {
      String sql =
          "UPDATE game_character SET soul_capacity = MAX(COALESCE(soul_capacity, ?), ?) WHERE id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, baseCapacity);
        stmt.setInt(2, finalCapacity);
        stmt.setInt(3, characterId);
        stmt.executeUpdate();
      }
    }
    if (TradeModels.tableExists(connection, "character_inventory_expansion")
        && hasTableColumn(connection, "character_inventory_expansion", "soul_capacity")) {
      String sql =
          "UPDATE character_inventory_expansion"
              + " SET soul_capacity = MAX(COALESCE(soul_capacity, ?), ?) WHERE character_id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, baseCapacity);
        stmt.setInt(2, finalCapacity);
        stmt.setInt(3, characterId);
        stmt.executeUpdate();
      }
    }
  }

  private static long resolveEffectiveExpiresAt(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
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
    if (opcode == P12EconomyService.OP_CASHSHOP_VIP_BOOST) {
      long accountVipBoostExpMs = P12CashShop.readAccountVipBoostExpireMs(connection, accountId);
      existing = Math.max(existing, accountVipBoostExpMs);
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
    enforceQuotaInTx(connection, characterId, offer, quotaRule, now);
    long customPackageOid = offer.fromDirectCatalog() ? offer.oidProduct() : oidProduct;
    List<CashShopStore.CustomPackageItem> customPackageItems =
        requireCustomPackageItemsInTx(connection, opcode, offer, customPackageOid);
    P12EntitlementCatalogGuard.consumeGlobalStockInTx(connection, offer);
    long balanceAfter = deductCurrency(connection, buyer.accountId(), characterId, offer.base());
    recordGoldLedgerInTx(connection, buyer.accountId(), characterId, opcode, offer.base(), balanceAfter);
    long effectiveExpiresAt =
        resolveEffectiveExpiresAt(
            connection,
            buyer.accountId(),
            characterId,
            opcode,
            entitlementKey,
            quotaRule,
            expiresAt,
            durationMs,
            now);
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

  private static int countAccountPlayerSlotsInTx(Connection connection, long accountId)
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

  private static void recordGoldLedgerInTx(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
      EntitlementOffer offer,
      long balanceAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, null);
    if (offer.cashCurrency()) {
      org.jfzr.economy.zenith.CashPointJournal.consume(
          connection, opcode, null, accountId, "p12_cashshop", offer.price(), 0L, balanceAfter, 0L);
      ledger.consumeAccount(accountId, "p12_cashshop", "CASH_POINT", offer.price(), balanceAfter);
      return;
    }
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
    String purchaseId = characterId + ":" + oidProduct + ":" + now + ":" + System.nanoTime();
    expireOldPeriodSchedulesInTx(connection, buyer.accountId(), characterId, oidProduct, purchaseId);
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

  private static void expireOldPeriodSchedulesInTx(
      Connection connection, long accountId, int characterId, long oidProduct, String newPurchaseId)
      throws SQLException {
    String sql =
        "UPDATE p12_period_package_schedule SET claimed_at = -1"
            + " WHERE account_id = ? AND character_id = ? AND oid_product = ?"
            + " AND purchase_id <> ? AND claimed_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, oidProduct);
      stmt.setString(4, newPurchaseId);
      stmt.executeUpdate();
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
            "SELECT s.id, s.oid_product, s.period_index, s.reward_spec"
                + " FROM p12_period_package_schedule s"
                + " WHERE s.account_id = ? AND s.character_id = ? AND s.claimed_at IS NULL"
                + " AND s.unlock_day <= ?"
                + " AND s.purchase_id = ("
                + "   SELECT s2.purchase_id FROM p12_period_package_schedule s2"
                + "   WHERE s2.account_id = s.account_id"
                + "     AND s2.character_id = s.character_id"
                + "     AND s2.oid_product = s.oid_product"
                + "   ORDER BY s2.created_at DESC, s2.id DESC LIMIT 1"
                + " )");
    if (oidProduct > 0L) {
      sql.append(" AND s.oid_product = ?");
    }
    if (requestedPeriod > 0) {
      sql.append(" AND s.period_index = ?");
    }
    sql.append(" ORDER BY s.period_index ASC, s.id ASC LIMIT 1");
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

  private static long logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long cashPointAfter)
      throws SQLException {
    return logCashPurchaseInTx(
        connection, accountId, characterId, productId, price, cashPointAfter, price, 0L);
  }

  private static long logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long cashPointAfter,
      long paidCashPoint,
      long paidBoundCashPoint)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return 0L;
    }
    Set<String> cols = CashCatalogQueries.loadTableColumns(connection, "cash_purchase_log");
    boolean hasSplit = cols.contains("paid_cash_point") && cols.contains("paid_bound_cash_point");
    boolean hasAt = cols.contains("at");
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result"
            + (hasSplit ? ", paid_cash_point, paid_bound_cash_point" : "")
            + (hasAt ? ", at" : "")
            + ") VALUES(?, ?, ?, ?, ?, 'OK'"
            + (hasSplit ? ", ?, ?" : "")
            + (hasAt ? ", ?" : "")
            + ")";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      int idx = 1;
      stmt.setLong(idx++, accountId);
      stmt.setInt(idx++, characterId);
      stmt.setString(idx++, productId);
      stmt.setLong(idx++, price);
      stmt.setLong(idx++, cashPointAfter);
      if (hasSplit) {
        stmt.setLong(idx++, paidCashPoint);
        stmt.setLong(idx++, paidBoundCashPoint);
      }
      if (hasAt) {
        stmt.setString(idx, DailyGrants.now().format(LOG_TS_FORMAT));
      }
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
              + "claimed_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
      if (!hasTableColumn(connection, "p12_cashshop_point_ledger", "updated_at")) {
        st.execute(
            "ALTER TABLE p12_cashshop_point_ledger"
                + " ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0");
      }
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
            + " FROM p12_cashshop_point_ledger WHERE account_id = ? AND status <> 'VOIDED'";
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
          int statusCode = pointLedgerStatusCode(rows.getString(6));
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
          int statusCode = pointLedgerStatusCode(rows.getString(5));
          long ts = statusCode == STATUS_CLAIMED && rows.getLong(7) > 0L ? rows.getLong(7) : rows.getLong(6);
          target.add(
              new PointListRow(
                  rows.getLong(1),
                  rows.getLong(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  statusCode,
                  ts,
                  0L));
        }
      }
    }
  }

  private static int pointLedgerStatusCode(String status) {
    if ("CLAIMED".equalsIgnoreCase(status)) {
      return STATUS_CLAIMED;
    }
    if ("VOIDED".equalsIgnoreCase(status)) {
      return STATUS_VOIDED;
    }
    return STATUS_PENDING;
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
    boolean hasUpdatedAt = hasTableColumn(connection, "p12_cashshop_point_ledger", "updated_at");
    String sql =
        hasUpdatedAt
            ? "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?, updated_at = ?"
                + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'"
            : "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?"
                + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (PendingLedgerTarget target : targets) {
        int idx = 1;
        stmt.setLong(idx++, now);
        if (hasUpdatedAt) {
          stmt.setLong(idx++, now);
        }
        stmt.setLong(idx++, target.ledgerId());
        stmt.setLong(idx, accountId);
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
      P12WaveStateDao stateDao,
      int characterId,
      long couponId,
      long targetOidProduct,
      long expectedAccountId,
      String expectedAccount) {
    if (stateDao == null
        || characterId <= 0
        || couponId <= 0L
        || expectedAccountId <= 0L
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return false;
    }
    ensureCouponSchema(stateDao);
    ensurePointLedgerSchema(stateDao);
    CashShopStore.ensureOrderBindingSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              useDiscountCouponInTx(
                  connection,
                  characterId,
                  couponId,
                  targetOidProduct,
                  expectedAccountId,
                  expectedAccount,
                  now));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private record HeldCouponRow(long allowedOid, int discountRate, long expiresAt, String status) {}

  private record CouponTargetOffer(
      CashShopCatalogPolicy.Offer offer, boolean hasSoldCount, boolean hasLimitProductCount) {}

  private static HeldCouponRow loadHeldCouponInTx(
      Connection connection, int characterId, long couponId) throws SQLException {
    String sql =
        "SELECT target_oid_product, discount_rate, expires_at, status FROM p12_cashshop_coupon"
            + " WHERE coupon_id = ? AND character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, couponId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Discount coupon not found");
        }
        return new HeldCouponRow(
            rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getString(4));
      }
    }
  }

  private static CouponTargetOffer loadCouponTargetOfferInTx(
      Connection connection, long oidProduct) throws SQLException {
    Set<String> cols = CashCatalogQueries.loadTableColumns(connection, "cash_product");
    if (!cols.contains("oid_product")) {
      return null;
    }
    String sql = buildCouponOfferSelect(cols);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        CashShopCatalogPolicy.Offer offer = readCouponPolicyOffer(rows, oidProduct);
        return new CouponTargetOffer(
            offer, cols.contains("sold_count"), cols.contains("limit_product_count"));
      }
    }
  }

  private static String buildCouponOfferSelect(Set<String> cols) {
    return "SELECT "
        + couponCol(cols, "product_id", "''") + " AS product_id, "
        + couponCol(cols, "item_row_id", "0") + " AS item_row_id, "
        + couponCol(cols, "item_id", "''") + " AS item_id, "
        + couponCol(cols, "category", "''") + " AS category, "
        + couponCol(cols, "item_count", "1") + " AS item_count, "
        + couponCol(cols, "price_point", "0") + " AS price_point, "
        + couponCol(cols, "discount_price", "0") + " AS discount_price, "
        + couponCol(cols, "on_shelf", "0") + " AS on_shelf, "
        + couponCol(cols, "purchase_limit", "0") + " AS purchase_limit, "
        + couponCol(cols, "account_max_quantity", "0") + " AS account_max_quantity, "
        + couponCol(cols, "usable_class", "0") + " AS usable_class, "
        + couponCol(cols, "min_level", "0") + " AS min_level, "
        + couponCol(cols, "max_level", "0") + " AS max_level, "
        + couponCol(cols, "product_type", "1") + " AS product_type, "
        + couponCol(cols, "is_cash_usable", "0") + " AS is_cash_usable, "
        + couponCol(cols, "purchase_interval", "0") + " AS purchase_interval, "
        + couponCol(cols, "sale_period_start", "''") + " AS sale_period_start, "
        + couponCol(cols, "sale_period_end", "''") + " AS sale_period_end, "
        + couponCol(cols, "limit_product_count", "0") + " AS limit_product_count, "
        + couponCol(cols, "sold_count", "0") + " AS sold_count, "
        + couponCol(cols, "limit_week", "''") + " AS limit_week, "
        + couponCol(cols, "limit_time", "''") + " AS limit_time, "
        + couponCol(cols, "is_buyable_vip", "0") + " AS is_buyable_vip, "
        + couponCol(cols, "memo", "''") + " AS memo"
        + " FROM cash_product WHERE oid_product = ? LIMIT 1";
  }

  private static String couponCol(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  private static CashShopCatalogPolicy.Offer readCouponPolicyOffer(
      ResultSet rows, long effectiveOid) throws SQLException {
    int pricePoint = rows.getInt("price_point");
    int discountPrice = rows.getInt("discount_price");
    long rawItemRowId = rows.getLong("item_row_id");
    long itemRowId = rawItemRowId > 0L ? rawItemRowId : effectiveOid;
    return new CashShopCatalogPolicy.Offer(
        rows.getString("product_id"),
        itemRowId,
        rows.getString("item_id"),
        "MEMBERSHIP".equalsIgnoreCase(rows.getString("category")),
        rows.getInt("item_count"),
        pricePoint,
        discountPrice,
        CashShopCatalogPolicy.effectivePrice(pricePoint, discountPrice),
        rows.getInt("on_shelf"),
        rows.getInt("purchase_limit"),
        rows.getInt("account_max_quantity"),
        rows.getInt("usable_class"),
        rows.getInt("min_level"),
        rows.getInt("max_level"),
        rows.getInt("product_type"),
        rows.getInt("is_cash_usable"),
        rows.getInt("purchase_interval"),
        rows.getString("sale_period_start"),
        rows.getString("sale_period_end"),
        rows.getInt("limit_product_count"),
        rows.getInt("sold_count"),
        rows.getString("limit_week"),
        rows.getString("limit_time"),
        rows.getInt("is_buyable_vip"),
        rows.getString("memo"),
        false);
  }

  private static boolean withinGlobalStockLimit(
      CashShopCatalogPolicy.Offer offer, boolean hasSoldCount) {
    if (offer.limitProductCount() < 0) {
      return false;
    }
    if (offer.limitProductCount() > 0) {
      return hasSoldCount && offer.soldCount() < offer.limitProductCount();
    }
    return true;
  }

  private static void validateCouponOfferInTx(
      Connection connection,
      BuyerIdentity buyer,
      int characterId,
      CouponTargetOffer target)
      throws SQLException {
    if (target == null || target.offer() == null) {
      throw new BusinessRejectionException("Discount coupon target product unavailable");
    }
    CashShopCatalogPolicy.Offer offer = target.offer();
    if (offer.usableClass() != 0 && !buyer.hasClassColumn()) {
      throw new BusinessRejectionException("Character class unavailable");
    }
    if (!CashShopCatalogPolicy.withinLevelRange(
        buyer.level(), buyer.hasLevelColumn(), offer.minLevel(), offer.maxLevel())) {
      throw new BusinessRejectionException("Character level restriction mismatch");
    }
    if (!CashShopCatalogPolicy.isOfferAvailable(
        connection,
        offer,
        buyer.accountId(),
        characterId,
        buyer.classId(),
        buyer.level(),
        true,
        DailyGrants.now())) {
      throw new BusinessRejectionException("Discount coupon target product unavailable");
    }
    if (!CashShopCatalogPolicy.withinPurchaseLimits(
        connection,
        buyer.accountId(),
        characterId,
        offer.productId(),
        offer.purchaseLimit(),
        offer.accountMaxQuantity())) {
      throw new BusinessRejectionException("Purchase limit reached");
    }
    if (!withinGlobalStockLimit(offer, target.hasSoldCount())) {
      throw new BusinessRejectionException("Product sold out");
    }
  }

  private static void reserveCouponGlobalStockInTx(
      Connection connection,
      String productId,
      boolean hasSoldCount,
      boolean hasLimitProductCount)
      throws SQLException {
    if (!hasSoldCount) {
      return;
    }
    String sql =
        hasLimitProductCount
            ? "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
                + " WHERE product_id = ?"
                + " AND (COALESCE(limit_product_count, 0) <= 0"
                + " OR COALESCE(sold_count, 0) < limit_product_count)"
            : "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
                + " WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static boolean useDiscountCouponInTx(
      Connection connection,
      int characterId,
      long couponId,
      long targetOidProduct,
      long expectedAccountId,
      String expectedAccount,
      long now)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "character_cash_storage")
        || !TradeModels.tableExists(connection, "cash_purchase_log")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    HeldCouponRow coupon = loadHeldCouponInTx(connection, characterId, couponId);
    if (!"AVAILABLE".equals(coupon.status())
        || (coupon.expiresAt() > 0L && coupon.expiresAt() <= now)
        || coupon.discountRate() < 0
        || coupon.discountRate() > 100) {
      throw new BusinessRejectionException("Discount coupon unavailable or expired");
    }
    if (coupon.allowedOid() > 0L
        && targetOidProduct > 0L
        && coupon.allowedOid() != targetOidProduct) {
      throw new BusinessRejectionException("Discount coupon not applicable to product");
    }
    long effectiveOid = targetOidProduct > 0L ? targetOidProduct : coupon.allowedOid();
    if (effectiveOid <= 0L) {
      throw new BusinessRejectionException("Discount coupon requires target product");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    if (expectedAccountId <= 0L || buyer.accountId() != expectedAccountId) {
      throw new BusinessRejectionException("Session account does not own character");
    }
    verifySessionAccountOwnershipInTx(connection, buyer.accountId(), expectedAccount);
    CouponTargetOffer target = loadCouponTargetOfferInTx(connection, effectiveOid);
    validateCouponOfferInTx(connection, buyer, characterId, target);
    CashShopCatalogPolicy.Offer offer = target.offer();
    long catalogPrice =
        CashShopCatalogPolicy.resolveEffectivePrice(offer.pricePoint(), offer.discountPrice());
    if (catalogPrice <= 0L) {
      throw new BusinessRejectionException("Invalid discount coupon target price");
    }
    long discountedPrice = Math.max(1L, (catalogPrice * (100L - coupon.discountRate())) / 100L);
    reserveCouponGlobalStockInTx(
        connection, offer.productId(), target.hasSoldCount(), target.hasLimitProductCount());
    settleAndDeliverDiscountCouponInTx(
        connection, buyer.accountId(), characterId, couponId, effectiveOid, offer, discountedPrice, now);
    return true;
  }

  private static void settleAndDeliverDiscountCouponInTx(
      Connection connection,
      long accountId,
      int characterId,
      long couponId,
      long effectiveOid,
      CashShopCatalogPolicy.Offer offer,
      long discountedPrice,
      long now)
      throws SQLException {
    EntitlementOffer debitOffer = new EntitlementOffer(offer.productId(), discountedPrice, true);
    long balanceAfter = deductCurrency(connection, accountId, characterId, debitOffer);
    recordGoldLedgerInTx(
        connection,
        accountId,
        characterId,
        P12EconomyService.OP_CASHSHOP_USE_COUPON,
        debitOffer,
        balanceAfter);
    markCouponUsedInTx(connection, characterId, couponId, effectiveOid, now);
    long purchaseLogId =
        logCashPurchaseInTx(
            connection,
            accountId,
            characterId,
            offer.productId(),
            discountedPrice,
            balanceAfter,
            discountedPrice,
            0L);
    if (purchaseLogId <= 0L) {
      throw new BusinessRejectionException("Failed to record cash purchase log");
    }
    String rewardItemId =
        offer.itemId() != null && !offer.itemId().isBlank()
            ? offer.itemId()
            : offer.productId();
    long storageId =
        CashShopStore.grantStorageRewardInTx(
            connection,
            characterId,
            offer.itemRowId(),
            rewardItemId,
            offer.productId(),
            Math.max(1, offer.units()),
            purchaseLogId);
    if (storageId > 0L && discountedPrice <= Integer.MAX_VALUE) {
      CashShopStore.recordPurchaseOrderMetaInTx(
          connection,
          storageId,
          purchaseLogId,
          accountId,
          characterId,
          offer.productId(),
          (int) discountedPrice,
          (int) discountedPrice,
          0);
    }
    if (discountedPrice > 0L) {
      recordPointRebateInTx(
          connection, purchaseLogId, accountId, characterId, effectiveOid, discountedPrice, now);
    }
  }

  private static void markCouponUsedInTx(
      Connection connection, int characterId, long couponId, long effectiveOid, long now)
      throws SQLException {
    String updateSql =
        "UPDATE p12_cashshop_coupon SET status = 'USED', used_at = ?, used_oid_product = ?"
            + " WHERE coupon_id = ? AND character_id = ? AND status = 'AVAILABLE'";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, effectiveOid);
      stmt.setLong(3, couponId);
      stmt.setInt(4, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Discount coupon already consumed");
      }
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
    recordGoldLedgerInTx(
        connection,
        buyer.accountId(),
        characterId,
        P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
        offer.base(),
        cashAfter);
    logCashPurchaseInTx(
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
