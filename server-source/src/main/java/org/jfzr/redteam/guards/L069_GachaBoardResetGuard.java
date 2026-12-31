/* 【模块职责】为 0x8A88 抽卡棋盘商城付费重置提供事务内活动时间窗、直购目录、限量、上限守卫与点券复式账本补记。
 * 【上游入口与下游输出】供 P12EntitlementTransactions.resetGachaBoardInTx / refreshGachaBoardRowInTx 接线调用；读写 direct_purchase_product、p12_gacha_board 与 CashPointJournal。
 * 【线程模型与不变量】仅在调用方 runAtomic(true) 写事务连接上执行；禁止抬高 max_reset_count，任一前置校验失败即抛 BusinessRejectionException 回滚。
 * 【安全修改指南】修改守卫条件或账本写入后，需运行 python3 server-source/build.py 与 L069_CashShopGachaExploitFuzzTest、P12GachaBoardRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12GachaBoardService;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class L069_GachaBoardResetGuard {
  public static final long GACHA_RESET_TIER_1_OID = 104100901L;
  public static final long GACHA_RESET_TIER_2_OID = 104100902L;

  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter DT_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter DT_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final DateTimeFormatter TIME_SEC = DateTimeFormatter.ofPattern("H:mm:ss");
  private static final DateTimeFormatter TIME_MIN = DateTimeFormatter.ofPattern("H:mm");

  public record VerifiedCashReset(
      long accountId, long oidProduct, String productId, long effectivePrice,
      String eventId, int boardSize, int nextResetCount, int preservedMaxResetCount,
      long monotonicNowMillis) {}

  private record DirectSkuPolicy(
      String productId, long effectivePrice, String salePeriodStart, String salePeriodEnd,
      long salePeriodMicros, String limitWeek, String limitTime, int purchaseLimit,
      int accountMaxQuantity, int limitProductCount, boolean hasSoldCount,
      boolean hasLimitProductCount) {}

  private record BoardSnapshot(
      int boardSize, int openedMask, int grandPrizeMask, int resetCount, int maxResetCount) {}

  private L069_GachaBoardResetGuard() {}

  /** 1-line wiring entry for P12EntitlementTransactions.resetGachaBoardInTx. */
  public static VerifiedCashReset verifyCashResetAllowedInTx(
      Connection conn, int characterId, long oidProduct, String eventId, long rawNowMillis)
      throws SQLException {
    if (conn == null || characterId <= 0
        || (oidProduct != GACHA_RESET_TIER_1_OID && oidProduct != GACHA_RESET_TIER_2_OID)) {
      throw new BusinessRejectionException("Invalid gacha board cash reset parameters");
    }
    String safeEventId = (eventId == null || eventId.isBlank())
        ? P12GachaBoardService.DEFAULT_EVENT_ID : eventId.trim();
    long monotonicNow = P12EventConfigStore.monotonicNowMillis(rawNowMillis);
    String eventKey = P12GachaBoardService.eventConfigKey(safeEventId);
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventKey, monotonicNow)) {
      throw new BusinessRejectionException("Inactive or expired gacha event: " + safeEventId);
    }
    long accountId = resolveActiveAccountId(conn, characterId);
    DirectSkuPolicy sku = loadEnabledDirectResetSku(conn, oidProduct);
    LocalDateTime bizNow = LocalDateTime.ofInstant(Instant.ofEpochMilli(monotonicNow), BUSINESS_ZONE);
    validateSkuScheduleAndLimits(conn, accountId, characterId, sku, bizNow);
    consumeDirectGlobalStockInTx(conn, oidProduct, sku);
    BoardSnapshot board = loadAndValidateBoardInTx(conn, characterId, safeEventId);
    int preservedMax = computePreservedMaxResetCount(board.maxResetCount(), board.resetCount());
    return new VerifiedCashReset(
        accountId, oidProduct, sku.productId(), sku.effectivePrice(),
        safeEventId, board.boardSize(), board.resetCount() + 1, preservedMax, monotonicNow);
  }

  /** 1-line wiring entry for P12EntitlementTransactions.refreshGachaBoardRowInTx. */
  public static int computePreservedMaxResetCount(int persistedMaxResetCount, int currentResetCount) {
    if (persistedMaxResetCount <= 0 || currentResetCount < 0) {
      throw new BusinessRejectionException("Invalid gacha board reset bounds");
    }
    if (currentResetCount >= persistedMaxResetCount) {
      throw new BusinessRejectionException("Gacha board reset limit reached");
    }
    return persistedMaxResetCount;
  }

  /** Records the 0x8A88 cash debit into the immutable double-entry CashPointJournal. */
  public static void recordCashResetJournalInTx(
      Connection conn, long accountId, String requestKey, long cost, long cashAfter)
      throws SQLException {
    CashPointJournal.consume(
        conn, P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD, requestKey,
        accountId, "p12_cashshop", cost, 0L, cashAfter, 0L);
  }

  /** Executes a complete guarded 0x8A88 cash reset atomically on the given DAO. */
  public static boolean resetGachaBoardGuardedAtomic(
      P12WaveStateDao stateDao, int characterId, long oidProduct, String eventId, long rawNowMillis) {
    if (stateDao == null || characterId <= 0
        || (oidProduct != GACHA_RESET_TIER_1_OID && oidProduct != GACHA_RESET_TIER_2_OID)) {
      return false;
    }
    try {
      return Boolean.TRUE.equals(
          stateDao.runAtomic(
              true,
              conn -> executeGuardedCashResetInTx(conn, characterId, oidProduct, eventId, rawNowMillis)));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  /** Executes guard verification, cash debit, CashPointJournal write, and board refresh in one tx. */
  public static boolean executeGuardedCashResetInTx(
      Connection conn, int characterId, long oidProduct, String eventId, long rawNowMillis)
      throws SQLException {
    VerifiedCashReset verified =
        verifyCashResetAllowedInTx(conn, characterId, oidProduct, eventId, rawNowMillis);
    long cashAfter = deductCashInTx(conn, verified.accountId(), verified.effectivePrice());
    recordCashResetJournalInTx(
        conn, verified.accountId(), null, verified.effectivePrice(), cashAfter);
    logPurchaseIfPresent(conn, verified, characterId, cashAfter);
    refreshPreservedBoardInTx(conn, characterId, verified);
    return true;
  }

  private static long resolveActiveAccountId(Connection conn, int characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "account")
        || !TradeModels.tableExists(conn, "game_character")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return rows.getLong(1);
      }
    }
  }

  private static DirectSkuPolicy loadEnabledDirectResetSku(Connection conn, long oidProduct)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "direct_purchase_product")) {
      throw new BusinessRejectionException("Direct purchase catalog unavailable");
    }
    Set<String> cols = loadColumns(conn, "direct_purchase_product");
    String enabledFilter = cols.contains("enabled") ? " AND COALESCE(enabled, 0) = 1" : "";
    String sql = "SELECT " + colOrDefault(cols, "product_id", "''")
        + ", " + colOrDefault(cols, "price", "0")
        + ", " + colOrDefault(cols, "discount_price", "0")
        + ", " + colOrDefault(cols, "is_cash_usable", "0")
        + ", " + colOrDefault(cols, "sale_period_start", "''")
        + ", " + colOrDefault(cols, "sale_period_end", "''")
        + ", " + colOrDefault(cols, "sale_period_micros", "0")
        + ", " + colOrDefault(cols, "limit_week", "''")
        + ", " + colOrDefault(cols, "limit_time", "''")
        + ", " + colOrDefault(cols, "purchase_limit", "0")
        + ", " + colOrDefault(cols, "account_max_quantity", "0")
        + ", " + colOrDefault(cols, "limit_product_count", "0")
        + " FROM direct_purchase_product WHERE oid_product = ?" + enabledFilter + " LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Gacha reset SKU missing or disabled");
        }
        return parseDirectSku(rows, oidProduct, cols);
      }
    }
  }

  private static DirectSkuPolicy parseDirectSku(ResultSet rows, long oidProduct, Set<String> cols)
      throws SQLException {
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    long effective = 0L;
    if (basePrice > 0L && discount >= 0L && discount <= basePrice) {
      effective = discount > 0L ? discount : basePrice;
    }
    if (rows.getInt(4) != 1 || effective <= 0L) {
      throw new BusinessRejectionException("Gacha reset SKU price or currency invalid");
    }
    String rawId = rows.getString(1);
    String productId = (rawId == null || rawId.isBlank() || "#direct#".equals(rawId))
        ? "gacha_reset_" + oidProduct : rawId;
    return new DirectSkuPolicy(
        productId, effective, rows.getString(5), rows.getString(6), rows.getLong(7),
        rows.getString(8), rows.getString(9), rows.getInt(10), rows.getInt(11), rows.getInt(12),
        cols.contains("sold_count"), cols.contains("limit_product_count"));
  }

  private static void validateSkuScheduleAndLimits(
      Connection conn, long accountId, int characterId, DirectSkuPolicy sku, LocalDateTime now)
      throws SQLException {
    if (sku.salePeriodMicros() < 0L
        || (sku.salePeriodMicros() > 0L
            && sku.salePeriodMicros() < RoleProtocolDefaults.micros(now))) {
      throw new BusinessRejectionException("Outside SKU sale_period_micros window");
    }
    if (!withinSalePeriod(sku.salePeriodStart(), sku.salePeriodEnd(), now)
        || !withinLimitWeek(sku.limitWeek(), now.getDayOfWeek())
        || !withinLimitTime(sku.limitTime(), now.toLocalTime())) {
      throw new BusinessRejectionException("Outside SKU sale schedule");
    }
    if (sku.purchaseLimit() <= 0 && sku.accountMaxQuantity() <= 0) {
      return;
    }
    if (!TradeModels.tableExists(conn, "cash_purchase_log")) {
      throw new BusinessRejectionException("Purchase log unavailable for SKU limit");
    }
    if (sku.purchaseLimit() > 0
        && countOkPurchases(conn, "character_id", characterId, sku.productId()) >= sku.purchaseLimit()) {
      throw new BusinessRejectionException("Character purchase limit reached");
    }
    if (sku.accountMaxQuantity() > 0
        && countOkPurchases(conn, "account_id", accountId, sku.productId()) >= sku.accountMaxQuantity()) {
      throw new BusinessRejectionException("Account purchase limit reached");
    }
  }

  private static int countOkPurchases(
      Connection conn, String ownerCol, long ownerId, String productId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM cash_purchase_log WHERE "
        + ownerCol + " = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void consumeDirectGlobalStockInTx(
      Connection conn, long oidProduct, DirectSkuPolicy sku) throws SQLException {
    if (sku.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid global stock limit");
    }
    if (sku.limitProductCount() > 0 && !sku.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (!sku.hasSoldCount()) {
      return;
    }
    String sql = sku.hasLimitProductCount()
        ? "UPDATE direct_purchase_product SET sold_count = COALESCE(sold_count, 0) + 1"
            + " WHERE oid_product = ? AND (COALESCE(limit_product_count, 0) <= 0"
            + " OR COALESCE(sold_count, 0) < limit_product_count)"
        : "UPDATE direct_purchase_product SET sold_count = COALESCE(sold_count, 0) + 1"
            + " WHERE oid_product = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Gacha reset SKU sold out");
      }
    }
  }

  private static BoardSnapshot loadAndValidateBoardInTx(
      Connection conn, int characterId, String eventId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_gacha_board")) {
      throw new BusinessRejectionException("No gacha board state to reset");
    }
    String sql = "SELECT board_size, opened_mask, grand_prize_mask, reset_count, max_reset_count"
        + " FROM p12_gacha_board WHERE character_id = ? AND event_id = ?";
    BoardSnapshot board = null;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          board = new BoardSnapshot(
              rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4), rows.getInt(5));
        }
      }
    }
    if (board == null || board.boardSize() < 1 || board.boardSize() > 31) {
      throw new BusinessRejectionException("No valid gacha board state to reset");
    }
    computePreservedMaxResetCount(board.maxResetCount(), board.resetCount());
    int fullMask = board.boardSize() >= 31 ? 0x7FFFFFFF : (1 << board.boardSize()) - 1;
    boolean allOpened = (board.openedMask() & fullMask) == fullMask;
    boolean grandOpened = board.grandPrizeMask() != 0
        && (board.openedMask() & board.grandPrizeMask()) == board.grandPrizeMask();
    if (!allOpened && !grandOpened) {
      throw new BusinessRejectionException("Gacha board reset condition not met");
    }
    return board;
  }

  private static long deductCashInTx(Connection conn, long accountId, long price)
      throws SQLException {
    String sql = "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, price);
      stmt.setLong(2, accountId);
      stmt.setLong(3, price);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient cash balance");
      }
    }
    try (PreparedStatement stmt = conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void logPurchaseIfPresent(
      Connection conn, VerifiedCashReset verified, int characterId, long cashAfter)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "cash_purchase_log")) {
      return;
    }
    boolean hasAt = loadColumns(conn, "cash_purchase_log").contains("at");
    String sql = hasAt
        ? "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result, at) VALUES (?, ?, ?, ?, ?, 'OK', ?)"
        : "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result) VALUES (?, ?, ?, ?, ?, 'OK')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, verified.accountId());
      stmt.setInt(2, characterId);
      stmt.setString(3, verified.productId());
      stmt.setLong(4, verified.effectivePrice());
      stmt.setLong(5, cashAfter);
      if (hasAt) {
        LocalDateTime bizNow =
            LocalDateTime.ofInstant(Instant.ofEpochMilli(verified.monotonicNowMillis()), BUSINESS_ZONE);
        stmt.setString(6, bizNow.format(DT_SEC));
      }
      stmt.executeUpdate();
    }
  }

  private static void refreshPreservedBoardInTx(
      Connection conn, int characterId, VerifiedCashReset verified) throws SQLException {
    String sql = "UPDATE p12_gacha_board SET opened_mask = 0, reset_count = ?,"
        + " max_reset_count = ?, updated_at = ? WHERE character_id = ? AND event_id = ?"
        + " AND reset_count < max_reset_count AND max_reset_count = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, verified.nextResetCount());
      stmt.setInt(2, verified.preservedMaxResetCount());
      stmt.setLong(3, verified.monotonicNowMillis());
      stmt.setInt(4, characterId);
      stmt.setString(5, verified.eventId());
      stmt.setInt(6, verified.preservedMaxResetCount());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Gacha board reset state conflict");
      }
    }
  }

  private static boolean withinSalePeriod(String startRaw, String endRaw, LocalDateTime now) {
    if (startRaw != null && !startRaw.isBlank()) {
      LocalDateTime start = parseBoundaryTime(startRaw, false);
      if (start == null || now.isBefore(start)) {
        return false;
      }
    }
    if (endRaw != null && !endRaw.isBlank()) {
      LocalDateTime end = parseBoundaryTime(endRaw, true);
      if (end == null || now.isAfter(end)) {
        return false;
      }
    }
    return true;
  }

  private static LocalDateTime parseBoundaryTime(String raw, boolean endOfDay) {
    String value = raw.trim();
    try {
      if (value.length() == 10) {
        LocalDate date = LocalDate.parse(value);
        return endOfDay ? date.atTime(23, 59, 59) : date.atStartOfDay();
      }
      if (value.indexOf('T') >= 0) {
        return LocalDateTime.parse(value);
      }
      return LocalDateTime.parse(value, value.length() == 16 ? DT_MIN : DT_SEC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static boolean withinLimitWeek(String raw, DayOfWeek currentDay) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    EnumSet<DayOfWeek> allowed = EnumSet.noneOf(DayOfWeek.class);
    for (String token : raw.trim().split("[,;|/\\s]+")) {
      int dash = token.indexOf('-');
      DayOfWeek start = parseDayOfWeek(dash < 0 ? token : token.substring(0, dash));
      DayOfWeek end = dash < 0 ? start : parseDayOfWeek(token.substring(dash + 1));
      if (start == null || end == null) {
        return false;
      }
      DayOfWeek cursor = start;
      allowed.add(cursor);
      while (cursor != end) {
        cursor = cursor.plus(1);
        allowed.add(cursor);
      }
    }
    return allowed.contains(currentDay);
  }

  private static DayOfWeek parseDayOfWeek(String raw) {
    String key = raw.trim().toUpperCase(Locale.ROOT);
    return switch (key) {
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

  private static boolean withinLimitTime(String raw, LocalTime currentTime) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    boolean matched = false;
    for (String part : raw.trim().split("[,;]+")) {
      String window = part.trim();
      int sep = window.indexOf('-') >= 0 ? window.indexOf('-') : window.indexOf('~');
      if (sep <= 0 || sep >= window.length() - 1) {
        return false;
      }
      LocalTime start = parseClockTime(window.substring(0, sep));
      LocalTime end = parseClockTime(window.substring(sep + 1));
      if (start == null || end == null) {
        return false;
      }
      boolean inRange = !start.isAfter(end)
          ? !currentTime.isBefore(start) && !currentTime.isAfter(end)
          : !currentTime.isBefore(start) || !currentTime.isAfter(end);
      matched = matched || inRange;
    }
    return matched;
  }

  private static LocalTime parseClockTime(String raw) {
    String value = raw.trim();
    if ("24:00".equals(value) || "24:00:00".equals(value)) {
      return LocalTime.MAX;
    }
    try {
      boolean hasSec = value.chars().filter(ch -> ch == ':').count() == 2;
      return LocalTime.parse(value, hasSec ? TIME_SEC : TIME_MIN);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static String colOrDefault(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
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
}
