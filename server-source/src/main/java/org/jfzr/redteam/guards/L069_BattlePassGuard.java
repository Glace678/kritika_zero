// 【模块职责】强制校验 0xE58D 战令购买 OID 白名单，阻断以非战令直购项绕过付费与皇家战令解锁。
// 【上游入口与下游输出】供 P12EntitlementCatalogGuard.parseDirectOffer 或 P12CashShop.purchaseBattlePass 1 行接入；只读 direct_purchase_product 与 cash_product。
// 【线程模型与不变量】无状态纯函数，复用调用方 SQLite 连接；对非战令 OID、未上架/禁用商品与缺失目录行一律 fail-closed 抛出 BusinessRejectionException。
// 【安全修改指南】修改白名单规则后运行 org.jfzr.redteam.fuzz.L069_CashShopGachaExploitFuzzTest 验证攻击阻断与 cash_product 回落正例。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.BattlePassRewardService.SeasonConfig;

/**
 * Red-team guard capsule for L069 (0xE58D OP_CASHSHOP_BUY_BATTLE_PASS OID substitution).
 *
 * <p>Enforces battle-pass-only OID, productId prefix, and category whitelist validation across both
 * {@code direct_purchase_product} and {@code cash_product}, preventing non-battle-pass direct
 * purchase offers (such as 100-cash-point intrusion renew {@code 104100802} or avatar expand
 * {@code 104000070}) from unlocking paid and royal battle pass tiers.
 */
public final class L069_BattlePassGuard {
  private static final String BATTLE_PASS_CATEGORY = "BATTLE_PASS";
  private static final String PREFIX_ENTITLEMENT_E58D = "entitlement_e58d";
  private static final String PREFIX_BATTLE_PASS = "battle_pass_";

  private record CatalogProbe(boolean found, boolean active, String productId, String category) {}

  private L069_BattlePassGuard() {}

  /**
   * Asserts that the requested battle pass product is whitelisted across direct and cash catalogs.
   *
   * @param connection active SQLite connection (may be null for metadata-only checks)
   * @param oidProduct requested product OID
   * @param productId optional pre-resolved product_id from caller
   * @param category optional pre-resolved category from caller
   * @throws BusinessRejectionException if the OID or catalog metadata is not a whitelisted battle
   *     pass SKU
   * @throws SQLException if catalog inspection fails
   */
  public static void assertBattlePassProductAllowed(
      Connection connection, long oidProduct, String productId, String category) throws SQLException {
    if (oidProduct <= 0L) {
      throw new BusinessRejectionException("Battle pass OID must be positive: " + oidProduct);
    }
    if (isReservedNonBattlePassDirectOid(oidProduct)) {
      throw new BusinessRejectionException(
          "Non-battle-pass direct purchase OID rejected for 0xE58D: " + oidProduct);
    }
    if (hasSuppliedMetadata(productId, category) && !matchesBattlePassWhitelist(productId, category)) {
      throw new BusinessRejectionException(
          "Product metadata not whitelisted for 0xE58D: oid=" + oidProduct);
    }
    if (connection == null) {
      if (!matchesBattlePassWhitelist(productId, category)) {
        throw new BusinessRejectionException(
            "Missing battle pass whitelist metadata for 0xE58D: oid=" + oidProduct);
      }
      return;
    }
    verifyCatalogAuthority(connection, oidProduct);
  }

  /** Returns true if {@link #assertBattlePassProductAllowed} permits the product. */
  public static boolean isBattlePassProductAllowed(
      Connection connection, long oidProduct, String productId, String category) throws SQLException {
    try {
      assertBattlePassProductAllowed(connection, oidProduct, productId, category);
      return true;
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  /** Checks whether productId or category matches the 0xE58D battle pass whitelist. */
  public static boolean matchesBattlePassWhitelist(String productId, String category) {
    String normalizedCat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if (BATTLE_PASS_CATEGORY.equals(normalizedCat)) {
      return true;
    }
    String normalizedPid = productId == null ? "" : productId.trim().toLowerCase(Locale.ROOT);
    if (normalizedPid.isEmpty() || "#direct#".equals(normalizedPid)) {
      return false;
    }
    return normalizedPid.startsWith(PREFIX_ENTITLEMENT_E58D)
        || normalizedPid.startsWith(PREFIX_BATTLE_PASS);
  }

  /** Returns true for known non-battle-pass direct_purchase_product OIDs (expansion/VIP/etc.). */
  public static boolean isReservedNonBattlePassDirectOid(long oid) {
    return isCapacityOrSlotOid(oid) || isVipOrContractOid(oid) || isUtilityOrPackageOid(oid);
  }

  private static boolean isCapacityOrSlotOid(long oid) {
    boolean bank = (oid >= 104000002L && oid <= 104000069L)
        || (oid >= 104000131L && oid <= 104000194L);
    boolean avatar = (oid >= 104000070L && oid <= 104000100L)
        || (oid >= 104000195L && oid <= 104000226L)
        || (oid >= 121008470L && oid <= 121008479L)
        || oid == 121008503L;
    boolean soul = oid >= 104000115L && oid <= 104000130L;
    return bank || avatar || soul || oid == 104100301L || oid == 121002365L || oid == 122000569L;
  }

  private static boolean isVipOrContractOid(long oid) {
    boolean vipBoost = oid >= 104100401L && oid <= 104100403L;
    boolean vipStepUp = (oid >= 104100501L && oid <= 104100504L) || oid == 121002688L;
    boolean contract = (oid >= 104100211L && oid <= 104100213L)
        || (oid >= 105000023L && oid <= 105000025L)
        || (oid >= 101101011L && oid <= 101101013L);
    return vipBoost || vipStepUp || contract;
  }

  private static boolean isUtilityOrPackageOid(long oid) {
    boolean intrusionOrGacha = (oid >= 104100800L && oid <= 104100810L)
        || oid == 104100901L
        || oid == 104100902L;
    boolean periodPkg = oid == 121008436L
        || oid == 121008440L
        || oid == 121008446L
        || oid == 121008689L
        || oid == 122000401L;
    boolean customPkg = oid == 121003953L
        || oid == 121003956L
        || oid == 122000932L
        || oid == 122000933L;
    return intrusionOrGacha || periodPkg || customPkg;
  }

  private static boolean hasSuppliedMetadata(String productId, String category) {
    boolean hasPid = productId != null && !productId.isBlank();
    boolean hasCat = category != null && !category.isBlank();
    return hasPid || hasCat;
  }

  private static void verifyCatalogAuthority(Connection connection, long oidProduct)
      throws SQLException {
    if (TradeModels.tableExists(connection, "direct_purchase_product")) {
      CatalogProbe direct = probeCatalogRow(connection, "direct_purchase_product", "enabled", oidProduct);
      if (direct.found()) {
        assertCatalogProbeAllowed("direct_purchase_product", oidProduct, direct);
        return;
      }
    }
    if (TradeModels.tableExists(connection, "cash_product")) {
      CatalogProbe cash = probeCatalogRow(connection, "cash_product", "on_shelf", oidProduct);
      if (cash.found()) {
        assertCatalogProbeAllowed("cash_product", oidProduct, cash);
        return;
      }
    }
    throw new BusinessRejectionException(
        "Battle pass OID not found in direct_purchase_product or cash_product: " + oidProduct);
  }

  private static void assertCatalogProbeAllowed(
      String tableName, long oidProduct, CatalogProbe probe) {
    if (!probe.active()) {
      throw new BusinessRejectionException(
          "Battle pass product disabled or off-shelf in " + tableName + ": " + oidProduct);
    }
    if (!matchesBattlePassWhitelist(probe.productId(), probe.category())) {
      throw new BusinessRejectionException(
          "Catalog row in " + tableName + " is not a whitelisted battle pass: oid=" + oidProduct);
    }
  }

  private static CatalogProbe probeCatalogRow(
      Connection connection, String tableName, String activeColumn, long oidProduct)
      throws SQLException {
    Set<String> cols = loadColumns(connection, tableName);
    if (!cols.contains("oid_product")) {
      return new CatalogProbe(false, false, "", "");
    }
    String pidExpr = cols.contains("product_id") ? "COALESCE(product_id, '')" : "''";
    String catExpr = cols.contains("category") ? "COALESCE(category, '')" : "''";
    String activeExpr = cols.contains(activeColumn) ? "COALESCE(" + activeColumn + ", 0)" : "1";
    String sql =
        "SELECT " + pidExpr + ", " + catExpr + ", " + activeExpr
            + " FROM " + tableName + " WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new CatalogProbe(false, false, "", "");
        }
        return new CatalogProbe(true, rows.getInt(3) == 1, rows.getString(1), rows.getString(2));
      }
    }
  }

  private static Set<String> loadColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  // --- PR #1356 active unexpired season guard ---
  public static final long SEASON_DURATION_SECONDS =
      BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS;

  

  /**
   * Resolves the current active and unexpired season, or throws {@link BusinessRejectionException}
   * during off-season or after the 30-day season expiry window.
   */
  public static SeasonConfig requireActiveUnexpiredSeason(Connection conn, long nowEpochSeconds)
      throws SQLException {
    SeasonConfig active = resolveActiveUnexpiredSeason(conn, nowEpochSeconds);
    if (active == null) {
      throw new BusinessRejectionException("No active unexpired battle pass season");
    }
    return active;
  }

  /**
   * Resolves the current active and unexpired season, preserving fresh-server default S1 only when
   * {@code battle_pass_season} is absent or empty.
   */
  public static SeasonConfig resolveActiveUnexpiredSeason(Connection conn, long nowEpochSeconds)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (nowEpochSeconds < 0L) {
      throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
    }
    if (!TradeModels.tableExists(conn, "battle_pass_season") || isSeasonTableEmpty(conn)) {
      return defaultSeason(nowEpochSeconds);
    }
    boolean hasWindowCols = hasSeasonWindowColumns(conn);
    String sql =
        hasWindowCols
            ? "SELECT season_id, max_step, max_grade, started_at, ends_at, updated_at "
                + "FROM battle_pass_season "
                + "WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1"
            : "SELECT season_id, max_step, max_grade, updated_at FROM battle_pass_season "
                + "WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      long startedAt = hasWindowCols ? rs.getLong(4) : 0L;
      long endsAt = hasWindowCols ? rs.getLong(5) : 0L;
      long updatedAt = hasWindowCols ? rs.getLong(6) : rs.getLong(4);
      return toUnexpiredSeason(
          rs.getString(1), rs.getInt(2), rs.getInt(3), startedAt, endsAt, updatedAt, nowEpochSeconds);
    }
  }

  private static boolean hasSeasonWindowColumns(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "battle_pass_season", "started_at")
        && TradeModels.columnExists(conn, "battle_pass_season", "ends_at");
  }

  private static boolean isSeasonTableEmpty(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM battle_pass_season");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 0;
    }
  }

  private static SeasonConfig toUnexpiredSeason(
      String seasonId,
      int rawMaxStep,
      int rawMaxGrade,
      long startedAt,
      long endsAt,
      long updatedAt,
      long nowEpochSeconds) {
    long startEpoch = startedAt > 0L ? startedAt : updatedAt;
    if (seasonId == null || seasonId.isBlank() || startEpoch <= 0L) {
      return null;
    }
    long endEpoch = resolveWindowEnd(startEpoch, endsAt);
    if (endEpoch <= startEpoch || endEpoch <= nowEpochSeconds) {
      return null;
    }
    int maxStep = Math.max(1, Math.min(rawMaxStep, BattlePassRewardService.MAX_STEP));
    int maxGrade =
        Math.max(
            BattlePassRewardService.FREE_GRADE,
            Math.min(rawMaxGrade, BattlePassRewardService.MAX_GRADE));
    return new SeasonConfig(seasonId.trim(), maxStep, maxGrade, startEpoch, endEpoch);
  }

  private static long resolveWindowEnd(long startEpoch, long endsAt) {
    if (endsAt > 0L) {
      return endsAt;
    }
    if (startEpoch > Long.MAX_VALUE - SEASON_DURATION_SECONDS) {
      return Long.MAX_VALUE;
    }
    return startEpoch + SEASON_DURATION_SECONDS;
  }

  private static SeasonConfig defaultSeason(long nowEpochSeconds) {
    long endEpoch =
        nowEpochSeconds > Long.MAX_VALUE - SEASON_DURATION_SECONDS
            ? Long.MAX_VALUE
            : nowEpochSeconds + SEASON_DURATION_SECONDS;
    return new SeasonConfig(
        BattlePassRewardService.DEFAULT_SEASON,
        BattlePassRewardService.MAX_STEP,
        BattlePassRewardService.MAX_GRADE,
        1L,
        endEpoch);
  }

}
