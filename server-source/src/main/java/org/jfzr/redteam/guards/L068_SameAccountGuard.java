/* 【模块职责】提供零冲突 fail-closed 同账号跨角色拦截胶囊、点券桥接保护包装与 Legacy 拍卖计税审计守卫。
 * 【上游入口与下游输出】供 P12MarketAudit、P12StockSaveBridge、AuctionMarket 一行接线及红队实弹回归调用；读写 SQLite 事务内账本与审计表。
 * 【线程模型与不变量】无共享可变状态，全部校验与资金变更在调用方 SQLite 写事务内原子执行；任何归属不明或同号均 fail-closed 回滚，金币/点券严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L068_AuctionMarketExploitFuzzTest 核验全绿。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.Phase9Auction;

public final class L068_SameAccountGuard {
  public static final String CODE_OK = "OK";
  public static final String CODE_SELF_CHARACTER_BLOCKED = "SELF_CHARACTER_BLOCKED";
  public static final String CODE_SAME_ACCOUNT_BLOCKED = "SAME_ACCOUNT_BLOCKED";
  public static final String CODE_ACCOUNT_OWNERSHIP_UNVERIFIED = "ACCOUNT_OWNERSHIP_UNVERIFIED";
  public static final String CODE_ORDER_REJECTED = "ORDER_REJECTED";
  public static final String CODE_NOT_APPLICABLE = "NOT_APPLICABLE";

  public static final int LEGACY_FLOOR_FEE_BPS = 500;
  private static final int MAX_FEE_BPS = 5000;
  private static final long BPS_DENOMINATOR = 10_000L;
  private static final int MAX_LEGACY_QTY = 12;

  private L068_SameAccountGuard() {}

  public record GuardDecision(
      boolean allowed, String errorCode, String detail, String sellerAccountId, String buyerAccountId) {}

  public record GuardedBridgeResult(StockActionResult actionResult, String errorCode, String detail) {
    public boolean applied() {
      return actionResult != null && actionResult.applied();
    }

    public boolean rejected() {
      return actionResult != null && actionResult.rejected();
    }
  }

  public record LegacySettlementQuote(long grossCost, long fee, long netProceeds) {}

  public record LegacySettlementResult(
      long oid, long sellerId, long buyerId, String itemId, int quantity,
      long grossCost, long fee, long netProceeds) {}

  private record LegacyRow(long owner, String item, int qty, long unitPrice, long expires) {}

  public static boolean isSameAccountFailClosed(
      Connection conn, long sellerCharId, long buyerCharId) throws SQLException {
    return !evaluate(conn, sellerCharId, buyerCharId).allowed();
  }

  public static GuardDecision evaluate(Connection conn, long sellerCharId, long buyerCharId)
      throws SQLException {
    if (sellerCharId > 0L && sellerCharId == buyerCharId) {
      return blocked(CODE_SELF_CHARACTER_BLOCKED, "seller and buyer are the same character");
    }
    if (conn == null || sellerCharId <= 0L || buyerCharId <= 0L) {
      return blocked(CODE_ACCOUNT_OWNERSHIP_UNVERIFIED, "missing connection or invalid character id");
    }
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "account_id")) {
      return blocked(CODE_ACCOUNT_OWNERSHIP_UNVERIFIED, "game_character.account_id schema missing");
    }
    return evaluateOwnershipRows(conn, sellerCharId, buyerCharId);
  }

  private static GuardDecision evaluateOwnershipRows(
      Connection conn, long sellerCharId, long buyerCharId) throws SQLException {
    boolean sellerFound = false;
    boolean buyerFound = false;
    String sellerAcc = null;
    String buyerAcc = null;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT id, account_id FROM game_character WHERE id IN (?, ?)")) {
      ps.setLong(1, sellerCharId);
      ps.setLong(2, buyerCharId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long id = rs.getLong(1);
          String normalized = normalizeAccountId(rs.getObject(2));
          if (id == sellerCharId) {
            sellerFound = true;
            sellerAcc = normalized;
          }
          if (id == buyerCharId) {
            buyerFound = true;
            buyerAcc = normalized;
          }
        }
      }
    }
    return decideFromAccounts(sellerFound, buyerFound, sellerAcc, buyerAcc);
  }

  private static GuardDecision decideFromAccounts(
      boolean sellerFound, boolean buyerFound, String sellerAcc, String buyerAcc) {
    if (!sellerFound || !buyerFound) {
      return blocked(CODE_ACCOUNT_OWNERSHIP_UNVERIFIED, "character ownership record not found");
    }
    if (sellerAcc == null || buyerAcc == null) {
      return blocked(CODE_ACCOUNT_OWNERSHIP_UNVERIFIED, "account_id is null or blank");
    }
    if (sellerAcc.equals(buyerAcc)) {
      return new GuardDecision(
          false, CODE_SAME_ACCOUNT_BLOCKED, "same normalized account_id", sellerAcc, buyerAcc);
    }
    return new GuardDecision(true, CODE_OK, "distinct verified accounts", sellerAcc, buyerAcc);
  }

  private static String normalizeAccountId(Object raw) {
    if (raw == null) {
      return null;
    }
    if (raw instanceof Number num) {
      return normalizeNumericAccountId(num);
    }
    if (raw instanceof CharSequence cs) {
      String trimmed = cs.toString().trim();
      return trimmed.isEmpty() ? null : trimmed;
    }
    return null;
  }

  private static String normalizeNumericAccountId(Number num) {
    if (num instanceof Double d && (!Double.isFinite(d) || d != Math.rint(d))) {
      return null;
    }
    if (num instanceof Float f && (!Float.isFinite(f) || f != Math.rint(f))) {
      return null;
    }
    return Long.toString(num.longValue());
  }

  private static GuardDecision blocked(String code, String detail) {
    return new GuardDecision(false, code, detail, null, null);
  }

  public static void assertDistinctAccounts(
      Connection conn, String channel, long refId, long sellerCharId, long buyerCharId)
      throws SQLException {
    GuardDecision decision = evaluate(conn, sellerCharId, buyerCharId);
    if (decision.allowed()) {
      return;
    }
    String taggedChannel = channel + ":" + decision.errorCode();
    P12MarketAudit.logSameAccountBlocked(conn, taggedChannel, sellerCharId, buyerCharId, refId);
    throw new P12MarketAudit.SameAccountTradeException(taggedChannel, refId, sellerCharId, buyerCharId);
  }

  public static void assertBridgeBuyAllowedInTx(
      Connection conn, long orderId, int sellerId, int buyerId) throws SQLException {
    GuardDecision decision = evaluate(conn, sellerId, buyerId);
    if (decision.allowed()) {
      return;
    }
    P12MarketAudit.logSameAccountBlocked(
        conn, "CASH_EXCHANGE_BRIDGE:" + decision.errorCode(), sellerId, buyerId, orderId);
    throw new BusinessRejectionException(decision.errorCode() + ": " + decision.detail());
  }

  public static void syncCashExchangeMetaTerminalInTx(
      Connection conn, long orderId, String status, long nowMillis) throws SQLException {
    if (conn == null || orderId <= 0L || !TradeModels.tableExists(conn, "p12_cash_exchange_meta")) {
      return;
    }
    String sql = "UPDATE p12_cash_exchange_meta SET remaining_gold = 0, remaining_dia = 0,"
        + " status = ?, updated_at = ? WHERE order_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, status);
      ps.setLong(2, nowMillis);
      ps.setLong(3, orderId);
      ps.executeUpdate();
    }
  }

  public static GuardedBridgeResult buyQuotedGoldGuarded(
      P12WaveStateDao stateDao, int buyerId, long orderId, String idemKey, long declaredDiaCost) {
    return buyQuotedGoldGuarded(stateDao, buyerId, orderId, idemKey, -1L, declaredDiaCost);
  }

  public static GuardedBridgeResult buyQuotedGoldGuarded(
      P12WaveStateDao stateDao, int buyerId, long orderId, String idemKey,
      long declaredGold, long declaredDiaCost) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || buyerId <= 0 || orderId <= 0L) {
      return new GuardedBridgeResult(
          new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L),
          CODE_NOT_APPLICABLE, "bridge disabled or invalid arguments");
    }
    if (!P12EconomyService.enforceRuntimeArbitrageGuard(stateDao)) {
      return new GuardedBridgeResult(
          new StockActionResult(Outcome.REJECTED, 0L, 0L),
          CODE_ORDER_REJECTED, "runtime arbitrage guard rejected");
    }
    long nowMillis = System.currentTimeMillis();
    String[] blockCode = new String[] {CODE_ORDER_REJECTED};
    long[] blockedSeller = new long[] {0L};
    try {
      StockActionResult result = stateDao.runAtomic(true, conn -> executeBridgeBuyInTx(
          conn, buyerId, orderId, idemKey, declaredGold, declaredDiaCost, nowMillis,
          blockCode, blockedSeller));
      return new GuardedBridgeResult(result, result.applied() ? CODE_OK : CODE_NOT_APPLICABLE, "settled");
    } catch (BusinessRejectionException rejected) {
      recordBlockedBridgeAudit(stateDao, blockCode[0], orderId, blockedSeller[0], buyerId);
      return new GuardedBridgeResult(
          new StockActionResult(Outcome.REJECTED, 0L, 0L), blockCode[0], rejected.getMessage());
    }
  }

  private static void recordBlockedBridgeAudit(
      P12WaveStateDao stateDao, String code, long orderId, long sellerId, int buyerId) {
    if (CODE_SAME_ACCOUNT_BLOCKED.equals(code)
        || CODE_SELF_CHARACTER_BLOCKED.equals(code)
        || CODE_ACCOUNT_OWNERSHIP_UNVERIFIED.equals(code)) {
      P12MarketAudit.recordAuditEvent(
          stateDao.database(), "SAME_ACCOUNT_BLOCK", "CASH_EXCHANGE_BRIDGE", orderId,
          sellerId, buyerId, "", 0L, 0L, 0.0, true, code);
    }
  }

  private static StockActionResult executeBridgeBuyInTx(
      Connection conn, int buyerId, long orderId, String idemKey, long declaredGold,
      long declaredDiaCost, long nowMillis, String[] blockCode, long[] blockedSeller)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return new StockActionResult(Outcome.NOT_APPLICABLE, 0L, 0L);
    }
    if (!characterExists(conn, buyerId)) {
      throw new BusinessRejectionException("Unknown stock owner");
    }
    if (!claimBridgeIdemInTx(conn, buyerId, idemKey, nowMillis)) {
      throw new BusinessRejectionException("Duplicate BuyGold idempotency key");
    }
    assertOrderNotExpiredInTx(conn, orderId, nowMillis);
    P12WaveStateDao.CashExchangeOrderRow order = matchListedOrderInTx(conn, orderId, nowMillis);
    if (order == null) {
      throw new BusinessRejectionException("Exchange order unavailable");
    }
    CashEscrow quote = CashEscrow.withdraw(conn, orderId, order.sellerCharacterId(), order.goldAmount());
    GuardDecision decision = evaluate(conn, quote.seller(), buyerId);
    if (!decision.allowed()) {
      blockCode[0] = decision.errorCode();
      blockedSeller[0] = quote.seller();
      throw new BusinessRejectionException(decision.errorCode() + ": " + decision.detail());
    }
    if (declaredDiaCost != quote.dia() || (declaredGold != -1L && declaredGold != quote.gold())) {
      throw new BusinessRejectionException("Order terms do not match the seller quote");
    }
    long[] buyerAfter = adjustWalletCas(conn, buyerId, quote.gold(), -quote.dia());
    long[] sellerAfter = adjustWalletCas(conn, quote.seller(), 0L, quote.dia());
    quote.match(conn, buyerId, buyerAfter, sellerAfter);
    syncCashExchangeMetaTerminalInTx(conn, orderId, "MATCHED", nowMillis);
    return new StockActionResult(Outcome.COMMITTED, order.orderId(), order.goldAmount());
  }

  public static long calculateLegacyCeilFee(long grossCost, int configuredBps) {
    if (grossCost <= 0L) {
      return 0L;
    }
    int effectiveBps = Math.max(LEGACY_FLOOR_FEE_BPS, Math.min(MAX_FEE_BPS, configuredBps));
    long q = grossCost / BPS_DENOMINATOR;
    long r = grossCost % BPS_DENOMINATOR;
    long ceilRemainder = (r * effectiveBps + (BPS_DENOMINATOR - 1L)) / BPS_DENOMINATOR;
    long fee = Math.addExact(Math.multiplyExact(q, (long) effectiveBps), ceilRemainder);
    return Math.min(grossCost, Math.max(1L, fee));
  }

  public static LegacySettlementQuote prepareLegacyBuyInTx(
      Connection conn, long oid, long sellerId, long buyerId,
      String itemId, int qty, long unitPrice, long nowSec) throws SQLException {
    if (oid <= 0L || qty <= 0 || qty > MAX_LEGACY_QTY || unitPrice <= 0L
        || unitPrice > Integer.MAX_VALUE / qty) {
      throw new IllegalArgumentException("Invalid legacy auction buy parameters");
    }
    assertDistinctAccounts(conn, "AUCTION_LEGACY", oid, sellerId, buyerId);
    long grossCost = Math.multiplyExact(unitPrice, (long) qty);
    long fee = calculateLegacyCeilFee(grossCost, Phase9Auction.feeBps());
    long netProceeds = Math.subtractExact(grossCost, fee);
    P12MarketAudit.auditAuctionDealPrice(
        conn, "AUCTION_LEGACY", oid, sellerId, buyerId, itemId, grossCost, qty, nowSec, true);
    return new LegacySettlementQuote(grossCost, fee, netProceeds);
  }

  public static LegacySettlementResult settleLegacyBuyGuarded(
      Connection conn, long oid, long buyerId, int qty, long nowSec) throws SQLException {
    if (conn == null || oid <= 0L || buyerId <= 0L || qty <= 0 || qty > MAX_LEGACY_QTY) {
      throw new IllegalArgumentException("Invalid legacy auction settlement arguments");
    }
    LegacyRow row = loadLegacyRow(conn, oid);
    if (row == null || row.qty() < qty || row.expires() <= nowSec) {
      throw new IllegalArgumentException("Legacy listing unavailable or expired: " + oid);
    }
    LegacySettlementQuote quote = prepareLegacyBuyInTx(
        conn, oid, row.owner(), buyerId, row.item(), qty, row.unitPrice(), nowSec);
    decrementLegacyListing(conn, oid, row.owner(), qty, nowSec);
    applyLegacyGoldTransfer(conn, buyerId, row.owner(), quote);
    return new LegacySettlementResult(
        oid, row.owner(), buyerId, row.item(), qty, quote.grossCost(), quote.fee(), quote.netProceeds());
  }

  private static LegacyRow loadLegacyRow(Connection conn, long oid) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT owner, item, qty, price, expires FROM p9_trades WHERE oid = ?")) {
      ps.setLong(1, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new LegacyRow(
            rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getLong(5));
      }
    }
  }

  private static void decrementLegacyListing(
      Connection conn, long oid, long sellerId, int qty, long nowSec) throws SQLException {
    String sql = "UPDATE p9_trades SET qty = qty - ? WHERE oid = ? AND owner = ? AND qty >= ? AND expires > ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, qty);
      ps.setLong(2, oid);
      ps.setLong(3, sellerId);
      ps.setInt(4, qty);
      ps.setLong(5, nowSec);
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Legacy listing update conflict: " + oid);
      }
    }
  }

  private static void applyLegacyGoldTransfer(
      Connection conn, long buyerId, long sellerId, LegacySettlementQuote quote) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?")) {
      ps.setLong(1, quote.grossCost());
      ps.setLong(2, buyerId);
      ps.setLong(3, quote.grossCost());
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Buyer has insufficient gold");
      }
    }
    if (quote.netProceeds() <= 0L) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? <= 2147483647")) {
      ps.setLong(1, quote.netProceeds());
      ps.setLong(2, sellerId);
      ps.setLong(3, quote.netProceeds());
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Seller wallet ceiling exceeded");
      }
    }
  }

  private static boolean characterExists(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean claimBridgeIdemInTx(
      Connection conn, int characterId, String idemKey, long nowMillis) throws SQLException {
    if (idemKey == null || idemKey.isBlank()) {
      return false;
    }
    String sql = "INSERT OR IGNORE INTO p12_idempotency_ledger "
        + "(character_id, idem_key, operation, result_code, created_at) VALUES (?, ?, ?, 0, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, idemKey);
      ps.setString(3, "CashExchange.BuyGold");
      ps.setLong(4, nowMillis);
      return ps.executeUpdate() == 1;
    }
  }

  private static void assertOrderNotExpiredInTx(Connection conn, long orderId, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_cash_exchange_meta")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT expires_at, status FROM p12_cash_exchange_meta WHERE order_id = ?")) {
      ps.setLong(1, orderId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        long expiresAt = rs.getLong(1);
        if ("EXPIRED".equals(rs.getString(2)) || (expiresAt > 0L && nowMillis >= expiresAt)) {
          throw new BusinessRejectionException("Exchange order expired");
        }
      }
    }
  }

  private static P12WaveStateDao.CashExchangeOrderRow matchListedOrderInTx(
      Connection conn, long orderId, long nowMillis) throws SQLException {
    P12WaveStateDao.CashExchangeOrderRow row = null;
    try (PreparedStatement query = conn.prepareStatement(
        "SELECT order_id, character_id, gold_amount, exchange_rate "
            + "FROM p12_cash_exchange_order WHERE order_id = ? AND status = 'LISTED'")) {
      query.setLong(1, orderId);
      try (ResultSet rs = query.executeQuery()) {
        if (rs.next()) {
          row = new P12WaveStateDao.CashExchangeOrderRow(
              rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getFloat(4));
        }
      }
    }
    if (row == null) {
      return null;
    }
    try (PreparedStatement update = conn.prepareStatement(
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ? "
            + "WHERE order_id = ? AND status = 'LISTED'")) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      return update.executeUpdate() == 1 ? row : null;
    }
  }

  private static long[] adjustWalletCas(
      Connection conn, int characterId, long goldDelta, long diaDelta) throws SQLException {
    long[] current = readWallet(conn, characterId);
    long nextGold;
    long nextDia;
    try {
      nextGold = Math.addExact(current[0], goldDelta);
      nextDia = Math.addExact(current[1], diaDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE || nextDia < 0L || nextDia > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Insufficient funds or wallet ceiling exceeded");
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold = ?, dia = ?, updated_at = datetime('now') "
            + "WHERE id = ? AND gold = ? AND dia = ?")) {
      ps.setLong(1, nextGold);
      ps.setLong(2, nextDia);
      ps.setInt(3, characterId);
      ps.setLong(4, current[0]);
      ps.setLong(5, current[1]);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent wallet mutation detected");
      }
    }
    return new long[] {nextGold, nextDia};
  }

  private static long[] readWallet(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT gold, dia FROM game_character WHERE id = ? "
        + "AND typeof(gold) = 'integer' AND typeof(dia) = 'integer' "
        + "AND gold BETWEEN 0 AND 2147483647 AND dia BETWEEN 0 AND 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Unknown stock character: " + characterId);
        }
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }
}
