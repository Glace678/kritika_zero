// 【模块职责】买卖挂牌、撤销与金币兑换。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EconomyService.CashExchangeOrderView;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_MY_LIST;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_REGISTER;
import static org.jfzr.feature.P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER;

final class P12CashExchange {
  private static final Logger LOG = LoggerFactory.getLogger(P12CashExchange.class);
  private static final long HOUR_MS = 3_600_000L;
  private static final long DEFAULT_ORDER_HOURS = 24L;
  static final long DEFAULT_ORDER_DURATION_MS = DEFAULT_ORDER_HOURS * HOUR_MS;
  private static final int PAGE_SIZE = 10;
  private static final Map<Database, Boolean> META_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private P12CashExchange() {}

  private record ExpiredCandidate(long orderId, int sellerId, long remainingGold) {}

  static void ensureMetaSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(META_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement st = connection.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_cash_exchange_meta ("
                    + "order_id INTEGER PRIMARY KEY,"
                    + "seller_id INTEGER NOT NULL,"
                    + "initial_gold INTEGER NOT NULL,"
                    + "remaining_gold INTEGER NOT NULL,"
                    + "initial_dia INTEGER NOT NULL,"
                    + "remaining_dia INTEGER NOT NULL,"
                    + "expires_at INTEGER NOT NULL,"
                    + "status TEXT NOT NULL,"
                    + "updated_at INTEGER NOT NULL)");
          }
          return null;
        });
    META_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static boolean handleCashExchange(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    boolean mutation = opcode == OP_CASH_EXCHANGE_REGISTER || opcode == OP_CASH_EXCHANGE_BUY_GOLD
        || opcode == OP_CASH_EXCHANGE_UNREGISTER;
    if (mutation && clientSession.channel() != null && P12StockSaveBridge.isEnabled()
        && !P12StockSaveBridge.hasStockOwner(stateDao, characterId)) {
      overrides.put("Result", 1);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_MY_LIST || opcode == OP_CASH_EXCHANGE_GOLD_LIST) {
      return handleOrderListQuery(stateDao, characterId, opcode == OP_CASH_EXCHANGE_GOLD_LIST, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_REGISTER) {
      return handleCashExchangeRegister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_UNREGISTER) {
      return handleCashExchangeUnregister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_INFO) {
      return handleBuyInfoQuery(stateDao, characterId, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_GOLD) {
      return handleCashExchangeBuyGold(stateDao, characterId, clientSession, packet, overrides);
    }
    return false;
  }

  private static boolean handleOrderListQuery(
      P12WaveStateDao stateDao, int characterId, boolean all, Map<String, Object> overrides) {
    expireStaleOrders(stateDao, System.currentTimeMillis());
    double[] stats = stateDao.loadCashExchangeSummary(characterId, all);
    int orderCount = (int) stats[0];
    overrides.put("MinExchangeRate", (float) stats[2]);
    overrides.put("MaxExchangeRate", (float) stats[3]);
    overrides.put("AvgExchangeRate", (float) stats[4]);
    overrides.put("TotalGoldCount", (long) stats[1]);
    overrides.put("TotalPage", Math.max(1, (orderCount + PAGE_SIZE - 1) / PAGE_SIZE));
    return true;
  }

  private static boolean handleBuyInfoQuery(
      P12WaveStateDao stateDao, int characterId, Map<String, Object> overrides) {
    expireStaleOrders(stateDao, System.currentTimeMillis());
    double[] stats = stateDao.loadCashExchangeSummary(characterId, true);
    long totalDia = queryActiveRemainingDia(stateDao);
    float bestRate = (float) stats[2];
    float avgRate = (float) stats[4];
    overrides.put("SalePrice", totalDia);
    overrides.put("Gold", (long) stats[1]);
    overrides.put("Rate", bestRate);
    overrides.put("AverageRate", avgRate);
    return true;
  }

  private static boolean handleCashExchangeUnregister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = EconomyEnvelope.body(clientSession, packet, 8, 8);
    long orderId = body == null ? 0L : new PacketReader(body).u64();
    if (orderId <= 0L) {
      overrides.put("Result", 1);
      return true;
    }
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.unregisterCashExchangeGoldAtomic(stateDao, characterId, orderId);
    if (stock.rejected()) {
      overrides.put("Result", 1);
    } else if (stock.applied()) {
      markMetaTerminal(stateDao, orderId, "CANCELLED");
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    } else {
      if (stateDao.updateCashExchangeStatus(orderId, characterId, "CANCELLED")) {
        markMetaTerminal(stateDao, orderId, "CANCELLED");
      }
    }
    overrides.put("OidCashExchange", orderId);
    return true;
  }

  private static boolean handleCashExchangeRegister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int length = clientSession.channel() == null && packet.bodyLength() == 8 ? 8 : 12;
    byte[] body = EconomyEnvelope.body(clientSession, packet, length, length);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long goldAmount = (int) reader.u32();
    long salePrice = (int) reader.u32();
    int rawHours = reader.remaining() == 4 ? (int) reader.u32() : (int) DEFAULT_ORDER_HOURS;
    if (goldAmount <= 0 || salePrice <= 0 || rawHours < 0) {
      overrides.put("Result", 1);
      return true;
    }
    float rate = (float) ((double) goldAmount / salePrice);
    long hours = rawHours == 0 ? DEFAULT_ORDER_HOURS : rawHours;
    long expiresAtMillis = System.currentTimeMillis() + hours * HOUR_MS;
    ensureMetaSchema(stateDao);
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.registerQuotedGoldAtomic(
            stateDao, characterId, goldAmount, salePrice, expiresAtMillis);
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    long orderId;
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      orderId = stock.primaryId();
    } else {
      orderId = stateDao.insertCashExchangeOrder(characterId, goldAmount, rate, "LISTED");
      recordOrderMeta(stateDao, orderId, characterId, goldAmount, salePrice, expiresAtMillis);
    }
    String seller = clientSession.account() == null ? "" : clientSession.account();
    overrides.put("CashExchangeSerial", orderId);
    overrides.put("SellerId", seller);
    overrides.put("Gold", goldAmount);
    overrides.put("Cash", salePrice);
    overrides.put("ExchangeRate", rate);
    return true;
  }

  private static boolean handleCashExchangeBuyGold(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = EconomyEnvelope.body(clientSession, packet, 16, 16);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long orderSerial = reader.u64();
    int goldAmount = (int) reader.u32();
    int cashAmount = (int) reader.u32();
    if (orderSerial <= 0 || goldAmount <= 0 || cashAmount <= 0) {
      overrides.put("Result", 1);
      return true;
    }
    if (!P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", 2);
      return true;
    }
    long now = System.currentTimeMillis();
    expireStaleOrders(stateDao, now);
    P12StockSaveBridge.Outcome partial =
        tryPartialBuyAtomic(stateDao, characterId, orderSerial, goldAmount, cashAmount, now);
    if (partial == P12StockSaveBridge.Outcome.COMMITTED) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    if (partial == P12StockSaveBridge.Outcome.REJECTED) {
      overrides.put("Result", 1);
      return true;
    }
    String idemKey = "buy_gold:" + orderSerial;
    var stock = P12StockSaveBridge.buyQuotedGoldAtomic(
        stateDao, characterId, orderSerial, idemKey, goldAmount, cashAmount);
    if (stock.applied()) {
      markMetaTerminal(stateDao, orderSerial, "MATCHED");
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (orderSerial > 0L && stateDao.tryMatchExistingCashExchangeOrder(orderSerial) < 0) {
      overrides.put("Result", 1);
      return true;
    }
    boolean claimed = stateDao.claimIdempotencyKey(characterId, idemKey, "CashExchange.BuyGold");
    if (claimed) {
      markMetaTerminal(stateDao, orderSerial, "MATCHED");
    }
    overrides.put("Result", claimed ? 0 : 1);
    return true;
  }

  private static P12StockSaveBridge.Outcome tryPartialBuyAtomic(
      P12WaveStateDao stateDao,
      int buyerId,
      long orderId,
      long buyGold,
      long buyDia,
      long nowMillis) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null || buyerId <= 0 || orderId <= 0L) {
      return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }
    ensureMetaSchema(stateDao);
    try {
      return stateDao.runAtomic(
          true,
          connection -> executePartialBuyInTx(connection, buyerId, orderId, buyGold, buyDia, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return P12StockSaveBridge.Outcome.REJECTED;
    }
  }

  private static P12StockSaveBridge.Outcome executePartialBuyInTx(
      Connection connection, int buyerId, long orderId, long buyGold, long buyDia, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "economy_cash_escrow")) {
      return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }
    long[] escrow = readEscrowRow(connection, orderId);
    if (escrow == null) {
      return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }
    assertOrderNotExpiredInTx(connection, orderId, nowMillis);
    int sellerId = (int) escrow[0];
    long remGold = escrow[1];
    long remDia = escrow[2];
    if (buyGold >= remGold || buyDia >= remDia) {
      return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }
    if (buyerId == sellerId || !isExactRatio(buyGold, buyDia, remGold, remDia)) {
      throw new BusinessRejectionException("Invalid partial quote");
    }
    if (!StockLedgerRows.hasStockCharacter(connection, buyerId)) {
      throw new BusinessRejectionException("Unknown buyer");
    }
    applyPartialEscrowUpdate(connection, orderId, sellerId, remGold, remDia, buyGold, buyDia, nowMillis);
    long[] buyer = StockLedgerRows.adjustCharacterWallet(connection, buyerId, buyGold, -buyDia);
    long[] seller = StockLedgerRows.adjustCharacterWallet(connection, sellerId, 0L, buyDia);
    String escrowAcct = "exchange:" + orderId;
    long nextRemGold = remGold - buyGold;
    String partialKey = "partial:" + escrowAcct + ":" + remGold + ":" + nextRemGold + ":" + buyerId;
    var journal = new UnifiedGameLedgerRepository(connection, OP_CASH_EXCHANGE_BUY_GOLD, partialKey);
    journal.transfer(escrowAcct, UnifiedGameLedgerRepository.player(buyerId), "GOLD", 0, buyGold, nextRemGold, buyer[0]);
    journal.transfer(UnifiedGameLedgerRepository.player(buyerId), UnifiedGameLedgerRepository.player(sellerId),
        "DIA", 0, buyDia, buyer[1], seller[1]);
    updatePartialMeta(connection, orderId, nextRemGold, remDia - buyDia, nowMillis);
    return P12StockSaveBridge.Outcome.COMMITTED;
  }

  static void assertOrderNotExpiredInTx(Connection connection, long orderId, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cash_exchange_meta")) {
      return;
    }
    String sql = "SELECT expires_at, status FROM p12_cash_exchange_meta WHERE order_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, orderId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        long expiresAt = rows.getLong(1);
        String status = rows.getString(2);
        boolean activeStatus = "LISTED".equals(status) || "PARTIAL".equals(status);
        if ((expiresAt > 0L && nowMillis >= expiresAt) || !activeStatus) {
          throw new BusinessRejectionException("Exchange order expired");
        }
      }
    }
  }

  private static boolean isExactRatio(long buyGold, long buyDia, long remGold, long remDia) {
    try {
      return Math.multiplyExact(buyGold, remDia) == Math.multiplyExact(remGold, buyDia);
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  private static long[] readEscrowRow(Connection connection, long orderId) throws SQLException {
    String sql = "SELECT seller, gold, dia FROM economy_cash_escrow WHERE order_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, orderId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new long[] {rows.getLong(1), rows.getLong(2), rows.getLong(3)};
      }
    }
  }

  private static void applyPartialEscrowUpdate(
      Connection connection,
      long orderId,
      int sellerId,
      long remGold,
      long remDia,
      long buyGold,
      long buyDia,
      long nowMillis)
      throws SQLException {
    String escrowSql =
        "UPDATE economy_cash_escrow SET gold = gold - ?, dia = dia - ?"
            + " WHERE order_id = ? AND seller = ? AND gold = ? AND dia = ?";
    try (PreparedStatement stmt = connection.prepareStatement(escrowSql)) {
      stmt.setLong(1, buyGold);
      stmt.setLong(2, buyDia);
      stmt.setLong(3, orderId);
      stmt.setInt(4, sellerId);
      stmt.setLong(5, remGold);
      stmt.setLong(6, remDia);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent escrow update");
      }
    }
    String orderSql =
        "UPDATE p12_cash_exchange_order SET gold_amount = gold_amount - ?, updated_at = ?"
            + " WHERE order_id = ? AND status = 'LISTED' AND gold_amount = ?";
    try (PreparedStatement stmt = connection.prepareStatement(orderSql)) {
      stmt.setLong(1, buyGold);
      stmt.setLong(2, nowMillis);
      stmt.setLong(3, orderId);
      stmt.setLong(4, remGold);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Order no longer LISTED");
      }
    }
  }

  static int expireStaleOrders(P12WaveStateDao stateDao, long nowMillis) {
    if (stateDao == null || stateDao.database() == null) {
      return 0;
    }
    ensureMetaSchema(stateDao);
    List<ExpiredCandidate> candidates =
        stateDao.runAtomic(
            false,
            connection -> {
              List<ExpiredCandidate> list = new ArrayList<>();
              String sql =
                  "SELECT order_id, seller_id, remaining_gold FROM p12_cash_exchange_meta"
                      + " WHERE status IN ('LISTED','PARTIAL') AND expires_at > 0 AND expires_at <= ?";
              try (PreparedStatement stmt = connection.prepareStatement(sql)) {
                stmt.setLong(1, nowMillis);
                try (ResultSet rows = stmt.executeQuery()) {
                  while (rows.next()) {
                    list.add(new ExpiredCandidate(rows.getLong(1), rows.getInt(2), rows.getLong(3)));
                  }
                }
              }
              return list;
            });
    int expired = 0;
    for (ExpiredCandidate candidate : candidates) {
      if (expireSingleOrderAtomic(stateDao, candidate, nowMillis)) {
        expired++;
      }
    }
    return expired;
  }

  private static boolean expireSingleOrderAtomic(
      P12WaveStateDao stateDao, ExpiredCandidate candidate, long nowMillis) {
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            String orderSql =
                "UPDATE p12_cash_exchange_order SET status = 'EXPIRED', updated_at = ?"
                    + " WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
            try (PreparedStatement stmt = connection.prepareStatement(orderSql)) {
              stmt.setLong(1, nowMillis);
              stmt.setLong(2, candidate.orderId());
              stmt.setInt(3, candidate.sellerId());
              if (stmt.executeUpdate() != 1) {
                markMetaTerminalInTx(connection, candidate.orderId(), "EXPIRED", nowMillis);
                return false;
              }
            }
            if (TradeModels.tableExists(connection, "game_character")
                && TradeModels.tableExists(connection, "economy_cash_escrow")
                && StockLedgerRows.hasStockCharacter(connection, candidate.sellerId())
                && candidate.remainingGold() > 0L) {
              refundExpiredEscrowInTx(connection, candidate);
            }
            markMetaTerminalInTx(connection, candidate.orderId(), "EXPIRED", nowMillis);
            return true;
          });
    } catch (BusinessRejectionException rejected) {
      LOG.warn(
          "Cash exchange order expiry rejected: orderId={}, sellerId={}, remainingGold={}, reason={}",
          candidate.orderId(),
          candidate.sellerId(),
          candidate.remainingGold(),
          rejected.getMessage());
      return false;
    }
  }

  private static void refundExpiredEscrowInTx(Connection connection, ExpiredCandidate candidate)
      throws SQLException {
    var quote =
        CashEscrow.withdraw(
            connection, candidate.orderId(), candidate.sellerId(), candidate.remainingGold());
    long currentGold = StockLedgerRows.readCharacterWallet(connection, candidate.sellerId())[0];
    if (candidate.remainingGold() <= (long) Integer.MAX_VALUE - currentGold) {
      long nextGold =
          StockLedgerRows.adjustCharacterWallet(
              connection, candidate.sellerId(), candidate.remainingGold(), 0L)[0];
      quote.cancel(connection, nextGold);
      return;
    }
    long mailId =
        MailService.deliverCurrencyMail(
            connection,
            candidate.sellerId(),
            "cash_exchange:expire:" + candidate.orderId(),
            "点券挂单到期退回",
            "您的点券交易所挂单已到期，因钱包余额接近上限，剩余托管金币已随信退回。",
            Math.toIntExact(candidate.remainingGold()),
            0L,
            0L,
            "点券交易所",
            "CASH_EXCHANGE");
    quote.cancelToMail(connection, mailId);
  }

  static List<CashExchangeOrderView> listActiveOrders(
      P12WaveStateDao stateDao, int characterId, boolean all) {
    if (stateDao == null) {
      return List.of();
    }
    expireStaleOrders(stateDao, System.currentTimeMillis());
    return stateDao.runAtomic(
        false,
        connection -> {
          String sql =
              all
                  ? "SELECT o.order_id, o.character_id, o.gold_amount, COALESCE(m.remaining_dia, 0),"
                      + " o.exchange_rate, COALESCE(m.expires_at, 0), COALESCE(m.status, o.status)"
                      + " FROM p12_cash_exchange_order o"
                      + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                      + " WHERE o.status = 'LISTED' ORDER BY o.exchange_rate DESC, o.order_id ASC"
                  : "SELECT o.order_id, o.character_id, o.gold_amount, COALESCE(m.remaining_dia, 0),"
                      + " o.exchange_rate, COALESCE(m.expires_at, 0), COALESCE(m.status, o.status)"
                      + " FROM p12_cash_exchange_order o"
                      + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                      + " WHERE o.character_id = ? AND o.status = 'LISTED' ORDER BY o.order_id ASC";
          List<CashExchangeOrderView> out = new ArrayList<>();
          try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            if (!all) {
              stmt.setInt(1, characterId);
            }
            try (ResultSet rows = stmt.executeQuery()) {
              while (rows.next()) {
                out.add(
                    new CashExchangeOrderView(
                        rows.getLong(1),
                        rows.getInt(2),
                        rows.getLong(3),
                        rows.getLong(4),
                        rows.getFloat(5),
                        rows.getLong(6),
                        rows.getString(7)));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  private static void recordOrderMeta(
      P12WaveStateDao stateDao, long orderId, int sellerId, long gold, long dia, long expiresAt) {
    if (orderId <= 0L) {
      return;
    }
    ensureMetaSchema(stateDao);
    long now = System.currentTimeMillis();
    stateDao.runAtomic(
        true,
        connection -> {
          recordOrderMetaInTx(connection, orderId, sellerId, gold, dia, expiresAt, now);
          return null;
        });
  }

  static void recordOrderMetaInTx(
      Connection connection,
      long orderId,
      int sellerId,
      long gold,
      long dia,
      long expiresAt,
      long now)
      throws SQLException {
    String sql =
        "INSERT OR REPLACE INTO p12_cash_exchange_meta"
            + "(order_id, seller_id, initial_gold, remaining_gold, initial_dia, remaining_dia,"
            + " expires_at, status, updated_at) VALUES(?, ?, ?, ?, ?, ?, ?, 'LISTED', ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, orderId);
      stmt.setInt(2, sellerId);
      stmt.setLong(3, gold);
      stmt.setLong(4, gold);
      stmt.setLong(5, dia);
      stmt.setLong(6, dia);
      stmt.setLong(7, expiresAt);
      stmt.setLong(8, now);
      stmt.executeUpdate();
    }
  }

  private static void updatePartialMeta(
      Connection connection, long orderId, long remGold, long remDia, long now) throws SQLException {
    String sql =
        "UPDATE p12_cash_exchange_meta SET remaining_gold = ?, remaining_dia = ?,"
            + " status = 'PARTIAL', updated_at = ? WHERE order_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, remGold);
      stmt.setLong(2, remDia);
      stmt.setLong(3, now);
      stmt.setLong(4, orderId);
      stmt.executeUpdate();
    }
  }

  private static void markMetaTerminal(P12WaveStateDao stateDao, long orderId, String status) {
    ensureMetaSchema(stateDao);
    long now = System.currentTimeMillis();
    stateDao.runAtomic(
        true,
        connection -> {
          markMetaTerminalInTx(connection, orderId, status, now);
          return null;
        });
  }

  private static void markMetaTerminalInTx(
      Connection connection, long orderId, String status, long now) throws SQLException {
    String sql =
        "UPDATE p12_cash_exchange_meta SET remaining_gold = 0, remaining_dia = 0,"
            + " status = ?, updated_at = ? WHERE order_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, status);
      stmt.setLong(2, now);
      stmt.setLong(3, orderId);
      stmt.executeUpdate();
    }
  }

  private static long queryActiveRemainingDia(P12WaveStateDao stateDao) {
    ensureMetaSchema(stateDao);
    return stateDao.runAtomic(
        false,
        connection -> {
          String sql =
              "SELECT COALESCE(SUM(m.remaining_dia), 0) FROM p12_cash_exchange_meta m"
                  + " JOIN p12_cash_exchange_order o ON o.order_id = m.order_id"
                  + " WHERE o.status = 'LISTED'";
          try (PreparedStatement stmt = connection.prepareStatement(sql);
              ResultSet rows = stmt.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0L;
          }
        });
  }
}
