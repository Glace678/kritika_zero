// 【模块职责】封装商城折扣券购买全套事务内目录风控校验、全服限量原子预留、会员拦截与点券同步结果模型。
// 【上游入口与下游输出】供 P12EntitlementTransactions 与 P12CashShop(OP_CASHSHOP_USE_COUPON) 单行接线调用，读写优惠券、目录、钱包、保管箱与返点账本。
// 【线程模型与不变量】在调用方单写事务(BEGIN IMMEDIATE)内执行；任一风控拒绝均抛 BusinessRejectionException 触发整单回滚，双账本与库存零漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽会员/等级/限量/限购/冷却校验或改动原版 5% 返点与折后价公式；修改后运行 build.py 与 L078_CouponCatalogRaceTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.balance.SoloCatalogPolicy;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.P12StockSaveBridge;

public final class L078_CouponCatalogGuard {
  private static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TS_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter TS_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final DateTimeFormatter TIME_SEC = DateTimeFormatter.ofPattern("H:mm:ss");
  private static final DateTimeFormatter TIME_MIN = DateTimeFormatter.ofPattern("H:mm");
  private static final int DEFAULT_REBATE_RATE_BPS = 500;
  private static final int BPS_DENOMINATOR = 10_000;
  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  public enum RejectCode {
    NONE,
    INVALID_REQUEST,
    TABLES_UNAVAILABLE,
    CHARACTER_NOT_FOUND,
    ACCOUNT_OWNERSHIP_MISMATCH,
    COUPON_UNAVAILABLE,
    COUPON_PRODUCT_MISMATCH,
    PRODUCT_UNAVAILABLE,
    MEMBERSHIP_COUPON_UNSUPPORTED,
    INVALID_ITEM_OFFER,
    CLASS_RESTRICTED,
    LEVEL_RESTRICTED,
    SALE_WINDOW_CLOSED,
    VIP_REQUIRED,
    PURCHASE_COOLDOWN_ACTIVE,
    PURCHASE_LIMIT_REACHED,
    OUT_OF_STOCK,
    INSUFFICIENT_CASH,
    STORAGE_FULL
  }

  public record CouponRedeemResult(
      boolean ok,
      int wireResultCode,
      RejectCode rejectCode,
      String detail,
      boolean syncCashWallet,
      long balanceAfter,
      long discountedPrice,
      long rebatePoints) {
    public static CouponRedeemResult accepted(long balanceAfter, long discountedPrice, long rebate) {
      return new CouponRedeemResult(true, 0, RejectCode.NONE, "OK", true, balanceAfter, discountedPrice, rebate);
    }

    public static CouponRedeemResult rejected(RejectCode code, String detail) {
      RejectCode safe = code == null ? RejectCode.INVALID_REQUEST : code;
      return new CouponRedeemResult(false, 1, safe, detail == null ? safe.name() : detail, false, 0L, 0L, 0L);
    }

    public boolean applyToOverrides(Map<String, Object> overrides) {
      if (overrides != null) {
        overrides.put("Result", wireResultCode);
        if (syncCashWallet) {
          overrides.put(P12StockSaveBridge.STOCK_CASH_SYNC_KEY, Boolean.TRUE);
        }
      }
      return ok;
    }
  }

  private record HeldCoupon(long allowedOid, int discountRate, long expiresAt, String status) {}

  private record BuyerIdentity(
      long accountId, int classId, boolean hasClassCol, int level, boolean hasLevelCol) {}

  private record CatalogProduct(
      String productId,
      long itemRowId,
      String itemId,
      String category,
      int itemCount,
      long pricePoint,
      long discountPrice,
      int onShelf,
      int purchaseLimit,
      int accountMaxQuantity,
      int usableClass,
      int minLevel,
      int maxLevel,
      int productType,
      int isCashUsable,
      int purchaseInterval,
      String salePeriodStart,
      String salePeriodEnd,
      int limitProductCount,
      boolean hasSoldCount,
      String limitWeek,
      String limitTime,
      int isBuyableVip) {}

  private L078_CouponCatalogGuard() {}

  public static void ensureSchemas(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        conn -> {
          createCouponAndLedgerTables(conn);
          return null;
        });
    SCHEMA_READY.put(db, Boolean.TRUE);
  }

  public static CouponRedeemResult useDiscountCouponAtomic(
      P12WaveStateDao stateDao, int characterId, long couponId, long targetOidProduct) {
    return useDiscountCouponAtomic(stateDao, characterId, couponId, targetOidProduct, null);
  }

  public static CouponRedeemResult useDiscountCouponAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      long couponId,
      long targetOidProduct,
      String expectedAccount) {
    if (stateDao == null
        || characterId <= 0
        || couponId <= 0L
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return CouponRedeemResult.rejected(RejectCode.INVALID_REQUEST, "Invalid coupon request");
    }
    ensureSchemas(stateDao);
    long nowMs = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          conn -> useDiscountCouponInTx(conn, characterId, couponId, targetOidProduct, expectedAccount, nowMs));
    } catch (BusinessRejectionException rejected) {
      return parseRejection(rejected.getMessage());
    }
  }

  public static CouponRedeemResult useDiscountCouponInTx(
      Connection conn,
      int characterId,
      long couponId,
      long targetOidProduct,
      String expectedAccount,
      long nowMs)
      throws SQLException {
    requireEconomyTables(conn);
    HeldCoupon coupon = loadAndValidateCoupon(conn, characterId, couponId, targetOidProduct, nowMs);
    long effectiveOid = targetOidProduct > 0L ? targetOidProduct : coupon.allowedOid();
    BuyerIdentity buyer = resolveBuyer(conn, characterId);
    verifyAccountOwnership(conn, buyer.accountId(), expectedAccount);
    CatalogProduct product = loadCatalogProduct(conn, effectiveOid);
    LocalDateTime nowDt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), SHOP_ZONE).toLocalDateTime();
    validateCatalogRules(conn, buyer, characterId, product, nowDt);
    validatePurchaseLimits(conn, buyer.accountId(), characterId, product);
    reserveGlobalStock(conn, product);
    long catalogPrice = resolveEffectivePrice(product.pricePoint(), product.discountPrice());
    long discountedPrice = Math.max(1L, (catalogPrice * (100L - coupon.discountRate())) / 100L);
    return settleAndDeliver(conn, buyer, characterId, couponId, effectiveOid, product, discountedPrice, nowMs, nowDt);
  }

  private static void requireEconomyTables(Connection conn) throws SQLException {
    boolean ready =
        TradeModels.tableExists(conn, "account")
            && TradeModels.tableExists(conn, "game_character")
            && TradeModels.tableExists(conn, "cash_product")
            && TradeModels.tableExists(conn, "character_cash_storage")
            && TradeModels.tableExists(conn, "p12_cashshop_coupon");
    if (!ready) {
      throw reject(RejectCode.TABLES_UNAVAILABLE, "Economy tables unavailable");
    }
  }

  private static HeldCoupon loadAndValidateCoupon(
      Connection conn, int characterId, long couponId, long targetOid, long nowMs) throws SQLException {
    String sql =
        "SELECT target_oid_product, discount_rate, expires_at, status FROM p12_cashshop_coupon"
            + " WHERE coupon_id = ? AND character_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, couponId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw reject(RejectCode.COUPON_UNAVAILABLE, "Discount coupon not found");
        }
        HeldCoupon coupon = new HeldCoupon(rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getString(4));
        return verifyCouponEligibility(coupon, targetOid, nowMs);
      }
    }
  }

  private static HeldCoupon verifyCouponEligibility(HeldCoupon coupon, long targetOid, long nowMs) {
    if (!"AVAILABLE".equals(coupon.status())
        || (coupon.expiresAt() > 0L && coupon.expiresAt() <= nowMs)
        || coupon.discountRate() < 0
        || coupon.discountRate() > 100) {
      throw reject(RejectCode.COUPON_UNAVAILABLE, "Discount coupon unavailable or expired");
    }
    if (coupon.allowedOid() > 0L && targetOid > 0L && coupon.allowedOid() != targetOid) {
      throw reject(RejectCode.COUPON_PRODUCT_MISMATCH, "Discount coupon not applicable to product");
    }
    long effectiveOid = targetOid > 0L ? targetOid : coupon.allowedOid();
    if (effectiveOid <= 0L) {
      throw reject(RejectCode.INVALID_REQUEST, "Discount coupon requires target product");
    }
    return coupon;
  }

  private static BuyerIdentity resolveBuyer(Connection conn, int characterId) throws SQLException {
    Set<String> cols = loadColumns(conn, "game_character");
    boolean hasClass = cols.contains("class_id");
    boolean hasLevel = cols.contains("level");
    String classExpr = hasClass ? "COALESCE(class_id, 0)" : "0";
    String levelExpr = hasLevel ? "COALESCE(level, 0)" : "0";
    String deleteClause = cols.contains("delete_at") ? " AND delete_at IS NULL" : "";
    String sql = "SELECT account_id, " + classExpr + ", " + levelExpr + " FROM game_character WHERE id = ?" + deleteClause;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw reject(RejectCode.CHARACTER_NOT_FOUND, "Character not found");
        }
        return new BuyerIdentity(rows.getLong(1), rows.getInt(2), hasClass, rows.getInt(3), hasLevel);
      }
    }
  }

  private static void verifyAccountOwnership(Connection conn, long accountId, String expectedAccount)
      throws SQLException {
    if (expectedAccount == null || expectedAccount.isBlank()) {
      return;
    }
    try (PreparedStatement stmt = conn.prepareStatement("SELECT login FROM account WHERE id = ? LIMIT 1")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || !expectedAccount.equals(rows.getString(1))) {
          throw reject(RejectCode.ACCOUNT_OWNERSHIP_MISMATCH, "Session account does not own character");
        }
      }
    }
  }

  private static CatalogProduct loadCatalogProduct(Connection conn, long oidProduct) throws SQLException {
    Set<String> cols = loadColumns(conn, "cash_product");
    String sql =
        "SELECT "
            + colOr(cols, "product_id", "''") + ", " + colOr(cols, "item_row_id", "0") + ", "
            + colOr(cols, "item_id", "''") + ", " + colOr(cols, "category", "''") + ", "
            + colOr(cols, "item_count", "1") + ", " + colOr(cols, "price_point", "0") + ", "
            + colOr(cols, "discount_price", "0") + ", " + colOr(cols, "on_shelf", "0") + ", "
            + colOr(cols, "purchase_limit", "0") + ", " + colOr(cols, "account_max_quantity", "0") + ", "
            + colOr(cols, "usable_class", "0") + ", " + colOr(cols, "min_level", "0") + ", "
            + colOr(cols, "max_level", "0") + ", " + colOr(cols, "product_type", "1") + ", "
            + colOr(cols, "is_cash_usable", "0") + ", " + colOr(cols, "purchase_interval", "0") + ", "
            + colOr(cols, "sale_period_start", "''") + ", " + colOr(cols, "sale_period_end", "''") + ", "
            + colOr(cols, "limit_product_count", "0") + ", " + colOr(cols, "limit_week", "''") + ", "
            + colOr(cols, "limit_time", "''") + ", " + colOr(cols, "is_buyable_vip", "0")
            + " FROM cash_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet r = stmt.executeQuery()) {
        if (!r.next()) {
          throw reject(RejectCode.PRODUCT_UNAVAILABLE, "Discount coupon target product unavailable");
        }
        return new CatalogProduct(
            r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getInt(5),
            r.getLong(6), r.getLong(7), r.getInt(8), r.getInt(9), r.getInt(10), r.getInt(11),
            r.getInt(12), r.getInt(13), r.getInt(14), r.getInt(15), r.getInt(16), r.getString(17),
            r.getString(18), r.getInt(19), cols.contains("sold_count"), r.getString(20),
            r.getString(21), r.getInt(22));
      }
    }
  }

  private static void validateCatalogRules(
      Connection conn, BuyerIdentity buyer, int characterId, CatalogProduct p, LocalDateTime nowDt)
      throws SQLException {
    if ("MEMBERSHIP".equalsIgnoreCase(p.category())) {
      throw reject(RejectCode.MEMBERSHIP_COUPON_UNSUPPORTED, "Membership product cannot use discount coupon");
    }
    if (p.onShelf() != 1 || p.isCashUsable() != 1 || resolveEffectivePrice(p.pricePoint(), p.discountPrice()) <= 0L) {
      throw reject(RejectCode.PRODUCT_UNAVAILABLE, "Discount coupon target product unavailable");
    }
    if (p.productType() != 1 || p.itemRowId() <= 0L || p.itemCount() < 1 || p.itemCount() > 9999) {
      throw reject(RejectCode.INVALID_ITEM_OFFER, "Non-item product cannot be delivered to cash storage");
    }
    if (p.usableClass() != 0 && (!buyer.hasClassCol() || buyer.classId() != p.usableClass())) {
      throw reject(RejectCode.CLASS_RESTRICTED, "Class restriction mismatch");
    }
    validateLevelAndSchedule(conn, buyer, characterId, p, nowDt);
  }

  private static void validateLevelAndSchedule(
      Connection conn, BuyerIdentity buyer, int characterId, CatalogProduct p, LocalDateTime nowDt)
      throws SQLException {
    if ((p.minLevel() > 0 && (!buyer.hasLevelCol() || buyer.level() < p.minLevel()))
        || (p.maxLevel() > 0 && (!buyer.hasLevelCol() || buyer.level() > p.maxLevel()))) {
      throw reject(RejectCode.LEVEL_RESTRICTED, "Character level restriction mismatch");
    }
    if (!withinSalePeriod(p.salePeriodStart(), p.salePeriodEnd(), nowDt)
        || !withinLimitWeek(p.limitWeek(), nowDt.getDayOfWeek())
        || !withinLimitTime(p.limitTime(), nowDt.toLocalTime())) {
      throw reject(RejectCode.SALE_WINDOW_CLOSED, "Outside sale window");
    }
    if (p.isBuyableVip() != 0 && !hasActiveVip(conn, buyer.accountId(), nowDt)) {
      throw reject(RejectCode.VIP_REQUIRED, "VIP membership required");
    }
    if (p.purchaseInterval() != 0
        && !isCooldownCleared(conn, buyer.accountId(), characterId, p.productId(), p.purchaseInterval(), nowDt)) {
      throw reject(RejectCode.PURCHASE_COOLDOWN_ACTIVE, "Purchase cooldown active");
    }
  }

  private static void validatePurchaseLimits(
      Connection conn, long accountId, int characterId, CatalogProduct p) throws SQLException {
    if (p.purchaseLimit() < 0 || p.accountMaxQuantity() < 0) {
      throw reject(RejectCode.PURCHASE_LIMIT_REACHED, "Invalid purchase limit configuration");
    }
    if (p.purchaseLimit() == 0 && p.accountMaxQuantity() == 0) {
      return;
    }
    if (!TradeModels.tableExists(conn, "cash_purchase_log")) {
      throw reject(RejectCode.PURCHASE_LIMIT_REACHED, "Purchase log unavailable for limit check");
    }
    String sql =
        "SELECT (SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=? AND product_id=? AND result='OK'),"
            + " (SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=? AND product_id=? AND result='OK')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, p.productId());
      stmt.setLong(3, accountId);
      stmt.setString(4, p.productId());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()
            || (p.purchaseLimit() > 0 && rows.getInt(1) >= p.purchaseLimit())
            || (p.accountMaxQuantity() > 0 && rows.getInt(2) >= p.accountMaxQuantity())) {
          throw reject(RejectCode.PURCHASE_LIMIT_REACHED, "Purchase limit reached");
        }
      }
    }
  }

  private static void reserveGlobalStock(Connection conn, CatalogProduct p) throws SQLException {
    if (p.limitProductCount() < 0) {
      throw reject(RejectCode.OUT_OF_STOCK, "Invalid global stock limit");
    }
    if (p.limitProductCount() > 0 && !p.hasSoldCount()) {
      throw reject(RejectCode.OUT_OF_STOCK, "Global stock tracking column unavailable");
    }
    if (!p.hasSoldCount()) {
      return;
    }
    String sql =
        "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
            + " WHERE product_id = ?"
            + " AND (COALESCE(limit_product_count, 0) = 0 OR COALESCE(sold_count, 0) < limit_product_count)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, p.productId());
      if (stmt.executeUpdate() != 1) {
        throw reject(RejectCode.OUT_OF_STOCK, "Product sold out");
      }
    }
  }

  private static CouponRedeemResult settleAndDeliver(
      Connection conn,
      BuyerIdentity buyer,
      int characterId,
      long couponId,
      long effectiveOid,
      CatalogProduct p,
      long discountedPrice,
      long nowMs,
      LocalDateTime nowDt)
      throws SQLException {
    long balanceAfter = debitAccountCash(conn, buyer.accountId(), discountedPrice);
    recordDoubleEntryLedger(conn, buyer.accountId(), discountedPrice, balanceAfter);
    consumeCoupon(conn, characterId, couponId, effectiveOid, nowMs);
    String rewardItemId = p.itemId() != null && !p.itemId().isBlank() ? p.itemId() : p.productId();
    long purchaseLogId = logCashPurchase(conn, buyer.accountId(), characterId, p.productId(), discountedPrice, balanceAfter, nowDt);
    grantCashStorage(conn, characterId, buyer.level(), p.itemRowId(), rewardItemId, p.productId(), p.itemCount(), purchaseLogId);
    long rebatePoints = recordRebate(conn, purchaseLogId, buyer.accountId(), characterId, effectiveOid, discountedPrice, nowMs);
    return CouponRedeemResult.accepted(balanceAfter, discountedPrice, rebatePoints);
  }

  private static long debitAccountCash(Connection conn, long accountId, long cost) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?")) {
      stmt.setLong(1, cost);
      stmt.setLong(2, accountId);
      stmt.setLong(3, cost);
      if (stmt.executeUpdate() != 1) {
        throw reject(RejectCode.INSUFFICIENT_CASH, "Insufficient cash balance");
      }
    }
    try (PreparedStatement stmt = conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void recordDoubleEntryLedger(
      Connection conn, long accountId, long discountedPrice, long balanceAfter) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || !TradeModels.tableExists(conn, "economy_cash_ledger_tx")) {
      return;
    }
    CashPointJournal.consume(
        conn, P12EconomyService.OP_CASHSHOP_USE_COUPON, null, accountId, "p12_cashshop",
        discountedPrice, 0L, balanceAfter, 0L);
    if (TradeModels.tableExists(conn, "economy_ledger_tx")) {
      new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_CASHSHOP_USE_COUPON, null)
          .consumeAccount(accountId, "p12_cashshop", "CASH_POINT", discountedPrice, balanceAfter);
    }
  }

  private static void consumeCoupon(
      Connection conn, int characterId, long couponId, long effectiveOid, long nowMs) throws SQLException {
    String sql =
        "UPDATE p12_cashshop_coupon SET status = 'USED', used_at = ?, used_oid_product = ?"
            + " WHERE coupon_id = ? AND character_id = ? AND status = 'AVAILABLE'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, nowMs);
      stmt.setLong(2, effectiveOid);
      stmt.setLong(3, couponId);
      stmt.setInt(4, characterId);
      if (stmt.executeUpdate() != 1) {
        throw reject(RejectCode.COUPON_UNAVAILABLE, "Discount coupon already consumed");
      }
    }
  }

  private static void grantCashStorage(
      Connection conn,
      int characterId,
      int level,
      long itemRowId,
      String itemId,
      String productId,
      int quantity,
      long purchaseLogId)
      throws SQLException {
    int cap = SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, Math.max(1, level));
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'")) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next() && rows.getInt(1) >= cap) {
          throw reject(RejectCode.STORAGE_FULL, "Cash storage full");
        }
      }
    }
    int slot = nextPurchaseSlot(conn, characterId);
    Set<String> cols = loadColumns(conn, "character_cash_storage");
    boolean hasLogCol = cols.contains("purchase_log_id");
    String sql =
        hasLogCol
            ? "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count,purchase_log_id)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?,?)"
            : "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, itemRowId);
      stmt.setString(3, itemId);
      stmt.setString(4, productId);
      stmt.setInt(5, slot);
      stmt.setInt(6, quantity);
      if (hasLogCol) {
        stmt.setLong(7, purchaseLogId);
      }
      stmt.executeUpdate();
    }
  }

  private static int nextPurchaseSlot(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT slot_index FROM character_cash_storage WHERE character_id=? AND status='STORED'"
            + " AND UPPER(COALESCE(tab,'PURCHASE'))='PURCHASE' ORDER BY slot_index ASC";
    int free = 0;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          int occupied = rows.getInt(1);
          if (occupied > free) {
            return free;
          }
          if (occupied == free) {
            free++;
          }
        }
      }
    }
    return free;
  }

  private static long logCashPurchase(
      Connection conn,
      long accountId,
      int characterId,
      String productId,
      long price,
      long balanceAfter,
      LocalDateTime nowDt)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "cash_purchase_log")) {
      return 0L;
    }
    Set<String> cols = loadColumns(conn, "cash_purchase_log");
    boolean hasAt = cols.contains("at");
    String sql =
        hasAt
            ? "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result,at) VALUES(?,?,?,?,?,'OK',?)"
            : "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result) VALUES(?,?,?,?,?,'OK')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setLong(4, price);
      stmt.setLong(5, balanceAfter);
      if (hasAt) {
        stmt.setString(6, nowDt.format(TS_SEC));
      }
      stmt.executeUpdate();
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long recordRebate(
      Connection conn,
      long purchaseLogId,
      long accountId,
      int characterId,
      long oidProduct,
      long spentPoints,
      long nowMs)
      throws SQLException {
    long rebate = computeRebatePoints(spentPoints);
    if (purchaseLogId <= 0L || accountId <= 0L || rebate <= 0L) {
      return 0L;
    }
    String sql =
        "INSERT OR IGNORE INTO p12_cashshop_point_ledger("
            + "purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,status,created_at,claimed_at)"
            + " VALUES(?,?,?,?,?,?,'PENDING',?,0)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setLong(4, Math.max(0L, oidProduct));
      stmt.setLong(5, spentPoints);
      stmt.setLong(6, rebate);
      stmt.setLong(7, nowMs);
      return stmt.executeUpdate() == 1 ? rebate : 0L;
    }
  }

  private static boolean isCooldownCleared(
      Connection conn, long accountId, int characterId, String productId, int intervalDays, LocalDateTime nowDt)
      throws SQLException {
    if (intervalDays < 0 || !TradeModels.tableExists(conn, "cash_purchase_log")) {
      return false;
    }
    Set<String> cols = loadColumns(conn, "cash_purchase_log");
    String tsCol = null;
    if (cols.contains("at")) {
      tsCol = "at";
    } else if (cols.contains("created_at")) {
      tsCol = "created_at";
    } else if (cols.contains("purchased_at")) {
      tsCol = "purchased_at";
    }
    if (tsCol == null) {
      return false;
    }
    String sql =
        "SELECT " + tsCol + " FROM cash_purchase_log WHERE (character_id=? OR account_id=?) AND product_id=?"
            + " AND result='OK' ORDER BY " + tsCol + " DESC, rowid DESC LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setLong(2, accountId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return true;
        }
        LocalDateTime lastAt = parsePurchaseTimestamp(rows.getString(1));
        return lastAt != null && !nowDt.isBefore(lastAt.plusDays(intervalDays));
      }
    }
  }

  private static boolean hasActiveVip(Connection conn, long accountId, LocalDateTime nowDt) throws SQLException {
    if (!TradeModels.tableExists(conn, "account_vip")) {
      return false;
    }
    Set<String> cols = loadColumns(conn, "account_vip");
    String memCol = cols.contains("membership_expire") ? "membership_expire" : "''";
    String nobleCol = cols.contains("noble_ticket_expire") ? "noble_ticket_expire" : "''";
    try (PreparedStatement stmt = conn.prepareStatement("SELECT " + memCol + ", " + nobleCol + " FROM account_vip WHERE account_id=?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() && (isUnexpired(rows.getString(1), nowDt) || isUnexpired(rows.getString(2), nowDt));
      }
    }
  }

  private static boolean isUnexpired(String raw, LocalDateTime nowDt) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    try {
      LocalDateTime exp = FeaturePackets.parseExpire(raw);
      return exp != null && exp.isAfter(nowDt);
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }

  private static boolean withinSalePeriod(String startRaw, String endRaw, LocalDateTime nowDt) {
    if (startRaw != null && !startRaw.isBlank()) {
      LocalDateTime start = parseBoundary(startRaw, false);
      if (start == null || nowDt.isBefore(start)) {
        return false;
      }
    }
    if (endRaw != null && !endRaw.isBlank()) {
      LocalDateTime end = parseBoundary(endRaw, true);
      if (end == null || nowDt.isAfter(end)) {
        return false;
      }
    }
    return true;
  }

  private static boolean withinLimitWeek(String raw, DayOfWeek current) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    EnumSet<DayOfWeek> allowed = EnumSet.noneOf(DayOfWeek.class);
    for (String token : raw.trim().split("[,;|/\\s]+")) {
      DayOfWeek parsed = parseDay(token);
      if (parsed == null) {
        return false;
      }
      allowed.add(parsed);
    }
    return allowed.contains(current);
  }

  private static boolean withinLimitTime(String raw, LocalTime nowTime) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    for (String window : raw.trim().split("[,;]+")) {
      int sep = window.indexOf('-');
      if (sep <= 0 || sep >= window.length() - 1) {
        return false;
      }
      LocalTime start = parseClock(window.substring(0, sep));
      LocalTime end = parseClock(window.substring(sep + 1));
      if (start == null || end == null) {
        return false;
      }
      if (!start.isAfter(end) && !nowTime.isBefore(start) && !nowTime.isAfter(end)) {
        return true;
      }
      if (start.isAfter(end) && (!nowTime.isBefore(start) || !nowTime.isAfter(end))) {
        return true;
      }
    }
    return false;
  }

  private static LocalDateTime parsePurchaseTimestamp(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String v = raw.trim();
    if (v.chars().allMatch(Character::isDigit)) {
      long num = Long.parseLong(v);
      Instant inst = num > 10_000_000_000L ? Instant.ofEpochMilli(num) : Instant.ofEpochSecond(num);
      return LocalDateTime.ofInstant(inst, SHOP_ZONE);
    }
    if (v.indexOf('T') >= 0) {
      try {
        return OffsetDateTime.parse(v).atZoneSameInstant(SHOP_ZONE).toLocalDateTime();
      } catch (DateTimeParseException ignored) {
        return parseBoundary(v, false);
      }
    }
    return parseBoundary(v, false);
  }

  private static LocalDateTime parseBoundary(String raw, boolean endOfDay) {
    String v = raw.trim();
    try {
      if (v.length() == 10) {
        LocalDate date = LocalDate.parse(v);
        return endOfDay ? date.atTime(23, 59, 59) : date.atStartOfDay();
      }
      if (v.indexOf('T') >= 0) {
        return LocalDateTime.parse(v);
      }
      return v.length() == 16 ? LocalDateTime.parse(v, TS_MIN) : LocalDateTime.parse(v, TS_SEC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static LocalTime parseClock(String raw) {
    String v = raw.trim();
    if ("24:00".equals(v) || "24:00:00".equals(v)) {
      return LocalTime.MAX;
    }
    try {
      return v.chars().filter(c -> c == ':').count() == 2
          ? LocalTime.parse(v, TIME_SEC)
          : LocalTime.parse(v, TIME_MIN);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static DayOfWeek parseDay(String raw) {
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "1", "MON", "MONDAY" -> DayOfWeek.MONDAY;
      case "2", "TUE", "TUES", "TUESDAY" -> DayOfWeek.TUESDAY;
      case "3", "WED", "WEDNESDAY" -> DayOfWeek.WEDNESDAY;
      case "4", "THU", "THUR", "THURS", "THURSDAY" -> DayOfWeek.THURSDAY;
      case "5", "FRI", "FRIDAY" -> DayOfWeek.FRIDAY;
      case "6", "SAT", "SATURDAY" -> DayOfWeek.SATURDAY;
      case "0", "7", "SUN", "SUNDAY" -> DayOfWeek.SUNDAY;
      default -> null;
    };
  }

  private static long resolveEffectivePrice(long pricePoint, long discountPrice) {
    if (pricePoint <= 0L || discountPrice < 0L || discountPrice > pricePoint) {
      return 0L;
    }
    return discountPrice > 0L ? discountPrice : pricePoint;
  }

  private static long computeRebatePoints(long spentPoints) {
    int rateBps = Math.max(0, Math.min(BPS_DENOMINATOR, Integer.getInteger("jfzr.cashshop.rebateRateBps", DEFAULT_REBATE_RATE_BPS)));
    if (spentPoints <= 0L || rateBps <= 0) {
      return 0L;
    }
    return (spentPoints * rateBps) / BPS_DENOMINATOR;
  }

  private static void createCouponAndLedgerTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon ("
              + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " target_oid_product INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
              + " expires_at INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'AVAILABLE',"
              + " used_at INTEGER NOT NULL DEFAULT 0, used_oid_product INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_ledger ("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT, purchase_log_id INTEGER NOT NULL UNIQUE,"
              + " account_id INTEGER NOT NULL, character_id INTEGER NOT NULL, oid_product INTEGER NOT NULL DEFAULT 0,"
              + " spent_points INTEGER NOT NULL, rebate_points INTEGER NOT NULL,"
              + " status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, claimed_at INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static Set<String> loadColumns(Connection conn, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static String colOr(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  private static BusinessRejectionException reject(RejectCode code, String detail) {
    return new BusinessRejectionException(code.name() + "|" + detail);
  }

  private static CouponRedeemResult parseRejection(String message) {
    if (message != null) {
      int sep = message.indexOf('|');
      if (sep > 0) {
        try {
          return CouponRedeemResult.rejected(RejectCode.valueOf(message.substring(0, sep)), message.substring(sep + 1));
        } catch (IllegalArgumentException ignored) {
          return CouponRedeemResult.rejected(RejectCode.INVALID_REQUEST, message);
        }
      }
    }
    return CouponRedeemResult.rejected(RejectCode.INVALID_REQUEST, message);
  }
}
