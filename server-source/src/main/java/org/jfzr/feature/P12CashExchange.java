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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.CashEscrow;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EconomyService.CashExchangeOrderView;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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
  private static final long MAX_ORDER_HOURS = 168L;
  static final long DEFAULT_ORDER_DURATION_MS = DEFAULT_ORDER_HOURS * HOUR_MS;
  private static final int PAGE_SIZE = 10;
  private static final int GOLD_INFO_TYPE16 = 36591;
  private static final int DATE_TAG16 = 52239;
  private static final int DATE_TYPE16 = 24877;
  private static final long MAX_U32 = 0xFFFFFFFFL;
  private static final long PERIODIC_SWEEP_INTERVAL_MS = 5_000L;
  private static final long FAILURE_BACKOFF_BASE_MS = 1_000L;
  private static final long FAILURE_BACKOFF_MAX_MS = 60_000L;
  private static final int MAX_EXPIRE_ATTEMPTS_PER_SWEEP = 64;
  private static final Map<Database, Boolean> META_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Long> LAST_PERIODIC_SWEEP_MS = new WeakHashMap<>();
  private static final Map<Database, ConcurrentHashMap<Long, FailureState>> ORDER_FAILURE_BACKOFF =
      new WeakHashMap<>();

  private record FailureState(int failures, long retryAfterMillis) {}

  private record ActiveOrderSummary(
      int orderCount,
      long totalGold,
      float minRate,
      float maxRate,
      float avgRate,
      long totalRemainingDia) {
    static final ActiveOrderSummary EMPTY = new ActiveOrderSummary(0, 0L, 0.0F, 0.0F, 0.0F, 0L);
  }

  private record OrderListSnapshot(
      List<CashExchangeOrderView> activeOrders,
      ActiveOrderSummary summary,
      Map<Integer, String> sellerNames) {}

  private static final int MAX_BUY_INFO_BODY_BYTES = 8;
  private static final String ACTIVE_EXPIRY_PREDICATE =
      " AND (m.expires_at IS NULL OR m.expires_at <= 0 OR m.expires_at > ?)";

  private P12CashExchange() {}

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
      return handleOrderListQuery(
          stateDao,
          characterId,
          clientSession,
          packet,
          opcode == OP_CASH_EXCHANGE_GOLD_LIST,
          overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_REGISTER) {
      return handleCashExchangeRegister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_UNREGISTER) {
      return handleCashExchangeUnregister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_INFO) {
      return handleBuyInfoQuery(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_GOLD) {
      return handleCashExchangeBuyGold(stateDao, characterId, clientSession, packet, overrides);
    }
    return false;
  }

  private static boolean handleOrderListQuery(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      boolean all,
      Map<String, Object> overrides) {
    int requestedPage = readRequestedPage(clientSession, packet);
    expireStaleOrders(stateDao, System.currentTimeMillis());
    long nowMillis = System.currentTimeMillis();
    OrderListSnapshot snapshot =
        runReadSnapshot(
            stateDao,
            connection ->
                loadOrderListSnapshotInTx(connection, characterId, all, requestedPage, nowMillis));
    ActiveOrderSummary summary = snapshot.summary();
    int orderCount = summary.orderCount();
    int totalPage = Math.max(1, (orderCount + PAGE_SIZE - 1) / PAGE_SIZE);
    int page = Math.min(requestedPage, totalPage - 1);
    int fromIndex = page * PAGE_SIZE;
    List<CashExchangeOrderView> activeOrders = snapshot.activeOrders();
    int toIndex = Math.min(activeOrders.size(), fromIndex + PAGE_SIZE);
    List<CashExchangeOrderView> pageOrders =
        fromIndex < toIndex ? activeOrders.subList(fromIndex, toIndex) : List.of();
    overrides.put("MinExchangeRate", summary.minRate());
    overrides.put("MaxExchangeRate", summary.maxRate());
    overrides.put("AvgExchangeRate", summary.avgRate());
    overrides.put("TotalGoldCount", clampI32(summary.totalGold()));
    overrides.put("TotalPage", totalPage);
    overrides.put("GoldList", encodeGoldListPayload(snapshot.sellerNames(), pageOrders));
    return true;
  }

  private static OrderListSnapshot loadOrderListSnapshotInTx(
      Connection connection, int characterId, boolean all, int requestedPage, long nowMillis)
      throws SQLException {
    List<CashExchangeOrderView> activeOrders =
        queryActiveOrdersInTx(connection, characterId, all, nowMillis);
    ActiveOrderSummary summary = queryActiveSummaryInTx(connection, characterId, all, nowMillis);
    int totalPage = Math.max(1, (summary.orderCount() + PAGE_SIZE - 1) / PAGE_SIZE);
    int page = Math.min(requestedPage, totalPage - 1);
    int fromIndex = page * PAGE_SIZE;
    int toIndex = Math.min(activeOrders.size(), fromIndex + PAGE_SIZE);
    List<CashExchangeOrderView> pageOrders =
        fromIndex < toIndex ? activeOrders.subList(fromIndex, toIndex) : List.of();
    Map<Integer, String> sellerNames = loadSellerNamesInTx(connection, pageOrders);
    return new OrderListSnapshot(activeOrders, summary, sellerNames);
  }

  private static boolean handleBuyInfoQuery(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isValidBuyInfoPayload(clientSession, packet)) {
      overrides.put("Result", 1);
      return true;
    }
    expireStaleOrders(stateDao, System.currentTimeMillis());
    long nowMillis = System.currentTimeMillis();
    ActiveOrderSummary summary =
        runReadSnapshot(
            stateDao, connection -> queryActiveSummaryInTx(connection, characterId, true, nowMillis));
    overrides.put("SalePrice", clampU32(summary.totalRemainingDia()));
    overrides.put("Gold", clampU32(summary.totalGold()));
    overrides.put("Rate", summary.maxRate());
    overrides.put("AverageRate", summary.avgRate());
    return true;
  }

  private static boolean isValidBuyInfoPayload(Session clientSession, Packet packet) {
    if (packet == null || packet.bodyLength() == 0) {
      return true;
    }
    if (clientSession != null && clientSession.channel() == null) {
      return packet.bodyLength() <= MAX_BUY_INFO_BODY_BYTES;
    }
    return EconomyEnvelope.body(clientSession, packet, 0, MAX_BUY_INFO_BODY_BYTES) != null;
  }

  private static int readRequestedPage(Session clientSession, Packet packet) {
    if (packet == null || packet.body() == null || packet.bodyLength() < 4) {
      return 0;
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, 0, 64);
    if (body == null || body.length < 4) {
      return 0;
    }
    int rawPage = (int) new PacketReader(body).u32();
    return Math.max(0, rawPage);
  }

  private static ContainerPayload encodeGoldListPayload(
      Map<Integer, String> sellerNames, List<CashExchangeOrderView> pageOrders) {
    if (pageOrders.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(pageOrders.size());
    for (CashExchangeOrderView order : pageOrders) {
      String sellerName = sellerNames.getOrDefault(order.sellerId(), "");
      long[] dateTime = toDateDayTime(order.expiresAt());
      byte[] encoded =
          new PacketWriter()
              .u64(order.orderId())
              .bytes(RoleListBuilder.wstr(sellerName))
              .u32(clampU32(order.remainingDia()))
              .u32(clampU32(order.remainingGold()))
              .u16(DATE_TAG16)
              .u16(DATE_TYPE16)
              .u32(dateTime[0])
              .u32(dateTime[1])
              .f32(order.exchangeRate())
              .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, GOLD_INFO_TYPE16);
  }

  private static Map<Integer, String> loadSellerNamesInTx(
      Connection connection, List<CashExchangeOrderView> orders) throws SQLException {
    if (orders.isEmpty() || !TradeModels.tableExists(connection, "game_character")) {
      return Map.of();
    }
    Map<Integer, String> names = new HashMap<>();
    String sql = "SELECT name FROM game_character WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (CashExchangeOrderView order : orders) {
        int sellerId = order.sellerId();
        if (!names.containsKey(sellerId)) {
          names.put(sellerId, readSellerName(stmt, sellerId));
        }
      }
    }
    return names;
  }

  private static String readSellerName(PreparedStatement stmt, int sellerId) throws SQLException {
    stmt.setInt(1, sellerId);
    try (ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return "";
      }
      String name = rows.getString(1);
      return name == null ? "" : name;
    }
  }

  private static long[] toDateDayTime(long epochMillis) {
    if (epochMillis <= 0L) {
      return new long[] {0L, 0L};
    }
    ZonedDateTime utc = Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC);
    long day = utc.getYear() * 10_000L + utc.getMonthValue() * 100L + utc.getDayOfMonth();
    long time = utc.getHour() * 10_000L + utc.getMinute() * 100L + utc.getSecond();
    return new long[] {day, time};
  }

  private static int clampI32(long value) {
    return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, value));
  }

  private static long clampU32(long value) {
    return Math.min(MAX_U32, Math.max(0L, value));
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
    P12StockSaveBridge.Outcome outcome =
        unregisterOrderAtomic(stateDao, characterId, orderId, System.currentTimeMillis());
    if (outcome == P12StockSaveBridge.Outcome.REJECTED) {
      overrides.put("Result", 1);
    } else if (outcome == P12StockSaveBridge.Outcome.COMMITTED) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    overrides.put("OidCashExchange", orderId);
    return true;
  }

  private static P12StockSaveBridge.Outcome unregisterOrderAtomic(
      P12WaveStateDao stateDao, int characterId, long orderId, long nowMillis) {
    if (stateDao == null || characterId <= 0 || orderId <= 0L) {
      return P12StockSaveBridge.Outcome.REJECTED;
    }
    ensureMetaSchema(stateDao);
    try {
      return stateDao.runAtomic(
          true, connection -> executeUnregisterInTx(connection, characterId, orderId, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return P12StockSaveBridge.Outcome.REJECTED;
    }
  }

  private static P12StockSaveBridge.Outcome executeUnregisterInTx(
      Connection connection, int characterId, long orderId, long nowMillis) throws SQLException {
    if (P12StockSaveBridge.isEnabled() && TradeModels.tableExists(connection, "game_character")) {
      if (!hasActiveStockCharacter(connection, characterId)) {
        throw new BusinessRejectionException("Unknown stock owner");
      }
      long refundGold = StockLedgerRows.cancelListedOrderInTx(connection, orderId, characterId, nowMillis);
      if (refundGold <= 0L) {
        throw new BusinessRejectionException("Order not LISTED for seller");
      }
      var quote = CashEscrow.withdraw(connection, orderId, characterId, refundGold);
      refundEscrowedGoldInTx(
          connection,
          quote,
          characterId,
          refundGold,
          "cash_exchange:unregister:" + orderId,
          "点券挂单撤单退回",
          "您的点券交易所挂单已撤销，因钱包余额接近上限，剩余托管金币已随信退回。");
      markMetaTerminalInTx(connection, orderId, "CANCELLED", nowMillis);
      return P12StockSaveBridge.Outcome.COMMITTED;
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'CANCELLED', updated_at = ?"
            + " WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, nowMillis);
      stmt.setLong(2, orderId);
      stmt.setInt(3, characterId);
      if (stmt.executeUpdate() != 1) {
        return P12StockSaveBridge.Outcome.REJECTED;
      }
    }
    markMetaTerminalInTx(connection, orderId, "CANCELLED", nowMillis);
    return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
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
    long rawHours = reader.remaining() == 4 ? reader.u32() : DEFAULT_ORDER_HOURS;
    if (goldAmount <= 0 || salePrice <= 0 || rawHours < 0 || rawHours > MAX_ORDER_HOURS) {
      overrides.put("Result", 1);
      return true;
    }
    float rate = (float) ((double) goldAmount / salePrice);
    long now = System.currentTimeMillis();
    long hours = rawHours == 0 ? DEFAULT_ORDER_HOURS : rawHours;
    long expiresAt = now + hours * HOUR_MS;
    P12StockSaveBridge.StockActionResult stock =
        registerOrderAtomic(stateDao, characterId, goldAmount, salePrice, rate, expiresAt, now);
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    long orderId = stock.primaryId();
    String seller = clientSession.account() == null ? "" : clientSession.account();
    long[] dateTime = toDateDayTime(expiresAt);
    overrides.put("CashExchangeSerial", orderId);
    overrides.put("SellerId", seller);
    overrides.put("Gold", goldAmount);
    overrides.put("Cash", salePrice);
    overrides.put("Day", dateTime[0]);
    overrides.put("Time", dateTime[1]);
    overrides.put("ExchangeRate", rate);
    return true;
  }

  private static P12StockSaveBridge.StockActionResult registerOrderAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      long goldAmount,
      long salePrice,
      float rate,
      long expiresAt,
      long nowMillis) {
    if (stateDao == null || characterId <= 0 || !Float.isFinite(rate) || rate <= 0.0F) {
      return new P12StockSaveBridge.StockActionResult(P12StockSaveBridge.Outcome.REJECTED, 0L, 0L);
    }
    boolean stockEnabled = P12StockSaveBridge.isEnabled();
    if (stockEnabled && !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return new P12StockSaveBridge.StockActionResult(P12StockSaveBridge.Outcome.REJECTED, 0L, 0L);
    }
    ensureMetaSchema(stateDao);
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              executeRegisterInTx(
                  connection, stockEnabled, characterId, goldAmount, salePrice, rate, expiresAt, nowMillis));
    } catch (BusinessRejectionException rejected) {
      return new P12StockSaveBridge.StockActionResult(P12StockSaveBridge.Outcome.REJECTED, 0L, 0L);
    }
  }

  private static P12StockSaveBridge.StockActionResult executeRegisterInTx(
      Connection connection,
      boolean stockEnabled,
      int characterId,
      long goldAmount,
      long salePrice,
      float rate,
      long expiresAt,
      long nowMillis)
      throws SQLException {
    if (stockEnabled && TradeModels.tableExists(connection, "game_character")) {
      if (!hasActiveStockCharacter(connection, characterId)) {
        throw new BusinessRejectionException("Unknown stock owner");
      }
      long nextGold = StockLedgerRows.adjustCharacterWallet(connection, characterId, -goldAmount, 0L)[0];
      long orderId = StockLedgerRows.insertExchangeOrder(connection, characterId, goldAmount, rate, nowMillis);
      new CashEscrow(orderId, characterId, goldAmount, salePrice).register(connection, nextGold);
      recordOrderMetaInTx(connection, orderId, characterId, goldAmount, salePrice, expiresAt, nowMillis);
      return new P12StockSaveBridge.StockActionResult(P12StockSaveBridge.Outcome.COMMITTED, orderId, nextGold);
    }
    long orderId = StockLedgerRows.insertExchangeOrder(connection, characterId, goldAmount, rate, nowMillis);
    recordOrderMetaInTx(connection, orderId, characterId, goldAmount, salePrice, expiresAt, nowMillis);
    return new P12StockSaveBridge.StockActionResult(P12StockSaveBridge.Outcome.NOT_APPLICABLE, orderId, 0L);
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
    P12StockSaveBridge.Outcome full =
        buyFullOrderAtomic(stateDao, characterId, orderSerial, idemKey, goldAmount, cashAmount, now);
    if (full == P12StockSaveBridge.Outcome.COMMITTED) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    overrides.put("Result", full == P12StockSaveBridge.Outcome.NOT_APPLICABLE ? 0 : 1);
    return true;
  }

  private record SameAccountBlock(String channel, long orderId, long sellerId, long buyerId) {}

  private static P12StockSaveBridge.Outcome buyFullOrderAtomic(
      P12WaveStateDao stateDao,
      int buyerId,
      long orderId,
      String idemKey,
      long declaredGold,
      long declaredDiaCost,
      long nowMillis) {
    if (stateDao == null || buyerId <= 0 || orderId <= 0L) {
      return P12StockSaveBridge.Outcome.REJECTED;
    }
    ensureMetaSchema(stateDao);
    SameAccountBlock[] sameAccount = new SameAccountBlock[1];
    try {
      P12StockSaveBridge.Outcome outcome = stateDao.runAtomic(
          true,
          connection ->
              executeFullBuyInTx(
                  connection, buyerId, orderId, idemKey, declaredGold, declaredDiaCost, nowMillis, sameAccount));
      if (outcome == P12StockSaveBridge.Outcome.COMMITTED) {
        P12MarketAudit.clearArbitrageCache(stateDao.database());
      }
      return outcome;
    } catch (BusinessRejectionException rejected) {
      if (sameAccount[0] != null) {
        recordSameAccountRejection(stateDao, sameAccount[0]);
      }
      return P12StockSaveBridge.Outcome.REJECTED;
    }
  }

  private static void recordSameAccountRejection(
      P12WaveStateDao stateDao, SameAccountBlock blocked) {
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            P12MarketAudit.recordAuditEventInTx(
                conn, "SAME_ACCOUNT_BLOCK", blocked.channel(), blocked.orderId(),
                blocked.sellerId(), blocked.buyerId(), "", 0L, 0L, 0.0, true,
                "same-account cash exchange buy blocked", System.currentTimeMillis());
            return null;
          });
    } catch (RuntimeException ignored) {
      LOG.warn("[market-audit] Failed to persist cash exchange same-account audit: orderId={}",
          blocked.orderId());
    }
  }

  private static P12StockSaveBridge.Outcome executeFullBuyInTx(
      Connection connection,
      int buyerId,
      long orderId,
      String idemKey,
      long declaredGold,
      long declaredDiaCost,
      long nowMillis,
      SameAccountBlock[] sameAccount)
      throws SQLException {
    if (P12StockSaveBridge.isEnabled() && TradeModels.tableExists(connection, "game_character")) {
      if (!hasActiveStockCharacter(connection, buyerId)) {
        throw new BusinessRejectionException("Unknown stock owner");
      }
      if (!StockLedgerRows.claimIdemInTx(connection, buyerId, idemKey, "CashExchange.BuyGold", nowMillis)) {
        throw new BusinessRejectionException("Duplicate BuyGold idempotency key");
      }
      P12WaveStateDao.CashExchangeOrderRow order =
          StockLedgerRows.matchListedOrderInTx(connection, orderId, nowMillis);
      if (order == null) {
        throw new BusinessRejectionException("Exchange order unavailable");
      }
      var quote = CashEscrow.withdraw(connection, orderId, order.sellerCharacterId(), order.goldAmount());
      assertOrderNotExpiredInTx(connection, orderId, nowMillis);
      if (P12MarketAudit.isSameAccount(connection, quote.seller(), buyerId)) {
        P12MarketAudit.logSameAccountBlocked(connection, "CASH_EXCHANGE_FULL", quote.seller(), buyerId, orderId);
        sameAccount[0] = new SameAccountBlock("CASH_EXCHANGE_FULL", orderId, quote.seller(), buyerId);
        throw new BusinessRejectionException("Same-account cash exchange buy blocked");
      }
      if (buyerId == quote.seller() || declaredDiaCost != quote.dia() || declaredGold != quote.gold()) {
        throw new BusinessRejectionException("Order terms do not match the seller quote");
      }
      if (!hasActiveStockCharacter(connection, quote.seller())) {
        throw new BusinessRejectionException("Seller character unavailable");
      }
      long[] buyerBefore = StockLedgerRows.readCharacterWallet(connection, buyerId);
      long[] sellerBefore = StockLedgerRows.readCharacterWallet(connection, quote.seller());
      long[] buyer = StockLedgerRows.adjustCharacterWallet(connection, buyerId, quote.gold(), -quote.dia());
      long sellerCurrentDia = sellerBefore[1];
      if (quote.dia() <= (long) Integer.MAX_VALUE - sellerCurrentDia) {
        long[] seller = StockLedgerRows.adjustCharacterWallet(connection, quote.seller(), 0L, quote.dia());
        if (!P12MarketAudit.verifyCashExchangeConservation(
            sellerBefore[0], sellerBefore[1], buyerBefore[0], buyerBefore[1],
            seller[0], seller[1], buyer[0], buyer[1], -quote.gold(), 0L)) {
          throw new BusinessRejectionException("Cash exchange conservation check failed");
        }
        quote.match(connection, buyerId, buyer, seller);
      } else {
        if (!P12MarketAudit.verifyCashExchangeConservation(
            sellerBefore[0], sellerBefore[1], buyerBefore[0], buyerBefore[1],
            sellerBefore[0], sellerBefore[1], buyer[0], buyer[1], -quote.gold(), quote.dia())) {
          throw new BusinessRejectionException("Cash exchange conservation check failed");
        }
        settleBuySellerDiaToMailInTx(
            connection,
            orderId,
            buyerId,
            quote.seller(),
            quote.gold(),
            quote.dia(),
            0L,
            buyer,
            "settle:exchange:" + orderId,
            "cash_exchange:buy:" + orderId);
      }
      markMetaTerminalInTx(connection, orderId, "MATCHED", nowMillis);
      return P12StockSaveBridge.Outcome.COMMITTED;
    }
    if (!tryMatchFallbackOrderInTx(connection, orderId, nowMillis)) {
      throw new BusinessRejectionException("Order already matched or unavailable");
    }
    assertOrderNotExpiredInTx(connection, orderId, nowMillis);
    if (!StockLedgerRows.claimIdemInTx(connection, buyerId, idemKey, "CashExchange.BuyGold", nowMillis)) {
      throw new BusinessRejectionException("Duplicate BuyGold idempotency key");
    }
    markMetaTerminalInTx(connection, orderId, "MATCHED", nowMillis);
    return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
  }

  private static boolean tryMatchFallbackOrderInTx(
      Connection connection, long orderId, long nowMillis) throws SQLException {
    String status = null;
    try (PreparedStatement query =
        connection.prepareStatement("SELECT status FROM p12_cash_exchange_order WHERE order_id = ?")) {
      query.setLong(1, orderId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          status = rows.getString(1);
        }
      }
    }
    if (status == null) {
      return false;
    }
    if (!"LISTED".equals(status)) {
      return false;
    }
    String updateSql =
        "UPDATE p12_cash_exchange_order SET status = 'MATCHED', updated_at = ?"
            + " WHERE order_id = ? AND status = 'LISTED'";
    try (PreparedStatement update = connection.prepareStatement(updateSql)) {
      update.setLong(1, nowMillis);
      update.setLong(2, orderId);
      return update.executeUpdate() == 1;
    }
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
    SameAccountBlock[] sameAccount = new SameAccountBlock[1];
    try {
      P12StockSaveBridge.Outcome outcome = stateDao.runAtomic(
          true,
          connection -> executePartialBuyInTx(connection, buyerId, orderId, buyGold, buyDia, nowMillis, sameAccount));
      if (outcome == P12StockSaveBridge.Outcome.COMMITTED) {
        P12MarketAudit.clearArbitrageCache(stateDao.database());
      }
      return outcome;
    } catch (BusinessRejectionException rejected) {
      if (sameAccount[0] != null) {
        recordSameAccountRejection(stateDao, sameAccount[0]);
      }
      return P12StockSaveBridge.Outcome.REJECTED;
    }
  }

  private static P12StockSaveBridge.Outcome executePartialBuyInTx(
      Connection connection, int buyerId, long orderId, long buyGold, long buyDia, long nowMillis,
      SameAccountBlock[] sameAccount)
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
    if (P12MarketAudit.isSameAccount(connection, sellerId, buyerId)) {
      P12MarketAudit.logSameAccountBlocked(connection, "CASH_EXCHANGE_PARTIAL", sellerId, buyerId, orderId);
      sameAccount[0] = new SameAccountBlock("CASH_EXCHANGE_PARTIAL", orderId, sellerId, buyerId);
      throw new BusinessRejectionException("Same-account cash exchange buy blocked");
    }
    if (buyGold >= remGold || buyDia >= remDia) {
      return P12StockSaveBridge.Outcome.NOT_APPLICABLE;
    }
    if (!isExactRatio(buyGold, buyDia, remGold, remDia)) {
      throw new BusinessRejectionException("Invalid partial quote");
    }
    if (!hasActiveStockCharacter(connection, buyerId)) {
      throw new BusinessRejectionException("Unknown buyer");
    }
    if (!hasActiveStockCharacter(connection, sellerId)) {
      throw new BusinessRejectionException("Seller character unavailable");
    }
    applyPartialEscrowUpdate(connection, orderId, sellerId, remGold, remDia, buyGold, buyDia, nowMillis);
    long[] buyerBefore = StockLedgerRows.readCharacterWallet(connection, buyerId);
    long[] sellerBefore = StockLedgerRows.readCharacterWallet(connection, sellerId);
    long[] buyer = StockLedgerRows.adjustCharacterWallet(connection, buyerId, buyGold, -buyDia);
    String escrowAcct = "exchange:" + orderId;
    long nextRemGold = remGold - buyGold;
    String partialKey = "partial:" + escrowAcct + ":" + buyerId + ":" + remGold + ":" + nextRemGold;
    long sellerCurrentDia = sellerBefore[1];
    if (buyDia <= (long) Integer.MAX_VALUE - sellerCurrentDia) {
      long[] seller = StockLedgerRows.adjustCharacterWallet(connection, sellerId, 0L, buyDia);
      if (!P12MarketAudit.verifyCashExchangeConservation(
          sellerBefore[0], sellerBefore[1], buyerBefore[0], buyerBefore[1],
          seller[0], seller[1], buyer[0], buyer[1], -buyGold, 0L)) {
        throw new BusinessRejectionException("Cash exchange partial conservation check failed");
      }
      var journal = new UnifiedGameLedgerRepository(connection, OP_CASH_EXCHANGE_BUY_GOLD, partialKey);
      journal.transfer(
          escrowAcct, UnifiedGameLedgerRepository.player(buyerId), "GOLD", 0, buyGold, nextRemGold, buyer[0]);
      journal.transfer(
          UnifiedGameLedgerRepository.player(buyerId),
          UnifiedGameLedgerRepository.player(sellerId),
          "DIA",
          0,
          buyDia,
          buyer[1],
          seller[1]);
    } else {
      if (!P12MarketAudit.verifyCashExchangeConservation(
          sellerBefore[0], sellerBefore[1], buyerBefore[0], buyerBefore[1],
          sellerBefore[0], sellerBefore[1], buyer[0], buyer[1], -buyGold, buyDia)) {
        throw new BusinessRejectionException("Cash exchange partial conservation check failed");
      }
      settleBuySellerDiaToMailInTx(
          connection,
          orderId,
          buyerId,
          sellerId,
          buyGold,
          buyDia,
          nextRemGold,
          buyer,
          partialKey,
          "cash_exchange:buy_partial:" + orderId + ":" + buyerId + ":" + remGold + ":" + nextRemGold);
    }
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

  static int expireStaleOrdersIfDue(Database db, long nowMillis) {
    if (db == null || !tryAcquirePeriodicSweepSlot(db, nowMillis) || !hasCashExchangeTables(db)) {
      return 0;
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    return expireStaleOrders(dao, nowMillis);
  }

  private static boolean tryAcquirePeriodicSweepSlot(Database db, long nowMillis) {
    synchronized (LAST_PERIODIC_SWEEP_MS) {
      Long last = LAST_PERIODIC_SWEEP_MS.get(db);
      if (last != null && nowMillis >= last && nowMillis - last < PERIODIC_SWEEP_INTERVAL_MS) {
        return false;
      }
      LAST_PERIODIC_SWEEP_MS.put(db, nowMillis);
      return true;
    }
  }

  private static boolean hasCashExchangeTables(Database db) {
    try (Connection conn = db.open()) {
      return TradeModels.tableExists(conn, "p12_cash_exchange_meta")
          && TradeModels.tableExists(conn, "p12_cash_exchange_order");
    } catch (SQLException failure) {
      LOG.warn("Cash exchange periodic schema check failed: {}", failure.getMessage(), failure);
      return false;
    }
  }

  private static boolean isStockEscrowMode(Connection connection) throws SQLException {
    return P12StockSaveBridge.isEnabled()
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "economy_cash_escrow");
  }

  private static List<Long> queryExpiredCandidateOrderIds(Connection connection, long nowMillis)
      throws SQLException {
    List<Long> list = new ArrayList<>();
    String sql =
        isStockEscrowMode(connection)
            ? "SELECT m.order_id FROM p12_cash_exchange_meta m"
                + " JOIN p12_cash_exchange_order o ON o.order_id = m.order_id"
                + " JOIN economy_cash_escrow e ON e.order_id = m.order_id"
                + " WHERE o.status = 'LISTED' AND m.status IN ('LISTED','PARTIAL')"
                + " AND m.expires_at > 0 AND m.expires_at <= ? AND e.gold > 0"
                + " ORDER BY m.expires_at ASC, m.order_id ASC"
            : "SELECT m.order_id FROM p12_cash_exchange_meta m"
                + " JOIN p12_cash_exchange_order o ON o.order_id = m.order_id"
                + " WHERE o.status = 'LISTED' AND m.status IN ('LISTED','PARTIAL')"
                + " AND m.expires_at > 0 AND m.expires_at <= ?"
                + " ORDER BY m.expires_at ASC, m.order_id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, nowMillis);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          list.add(rows.getLong(1));
        }
      }
    }
    return list;
  }

  private static ConcurrentHashMap<Long, FailureState> failureMap(Database db) {
    synchronized (ORDER_FAILURE_BACKOFF) {
      return ORDER_FAILURE_BACKOFF.computeIfAbsent(db, ignored -> new ConcurrentHashMap<>());
    }
  }

  private static boolean isInFailureCooldown(Database db, long orderId, long nowMillis) {
    FailureState state = failureMap(db).get(orderId);
    return state != null && nowMillis >= 0L && nowMillis < state.retryAfterMillis();
  }

  private static int recordFailureCooldown(Database db, long orderId, long nowMillis) {
    FailureState updated =
        failureMap(db)
            .compute(
                orderId,
                (ignored, prev) -> {
                  int nextFailures = prev == null ? 1 : prev.failures() + 1;
                  long backoffMs =
                      Math.min(
                          FAILURE_BACKOFF_MAX_MS,
                          FAILURE_BACKOFF_BASE_MS << Math.min(6, nextFailures - 1));
                  long retryAfter =
                      nowMillis > Long.MAX_VALUE - backoffMs
                          ? Long.MAX_VALUE
                          : nowMillis + backoffMs;
                  return new FailureState(nextFailures, retryAfter);
                });
    return updated.failures();
  }

  private static void clearFailureCooldown(Database db, long orderId) {
    failureMap(db).remove(orderId);
  }

  static int expireStaleOrders(P12WaveStateDao stateDao, long nowMillis) {
    if (stateDao == null || stateDao.database() == null) {
      return 0;
    }
    ensureMetaSchema(stateDao);
    List<Long> candidateOrderIds =
        stateDao.runRead(connection -> queryExpiredCandidateOrderIds(connection, nowMillis));
    if (candidateOrderIds.isEmpty()) {
      return 0;
    }
    Database db = stateDao.database();
    int expired = 0;
    int attempts = 0;
    for (long orderId : candidateOrderIds) {
      if (attempts >= MAX_EXPIRE_ATTEMPTS_PER_SWEEP) {
        break;
      }
      if (isInFailureCooldown(db, orderId, nowMillis)) {
        continue;
      }
      attempts++;
      if (expireSingleOrderAtomic(stateDao, orderId, nowMillis)) {
        clearFailureCooldown(db, orderId);
        expired++;
      }
    }
    return expired;
  }

  private static boolean expireSingleOrderAtomic(
      P12WaveStateDao stateDao, long orderId, long nowMillis) {
    Database db = stateDao.database();
    try {
      return stateDao.runAtomic(
          true, connection -> executeExpireSingleOrderInTx(connection, orderId, nowMillis));
    } catch (BusinessRejectionException rejected) {
      int failures = recordFailureCooldown(db, orderId, nowMillis);
      LOG.warn(
          "Cash exchange order expiry rejected: orderId={}, failures={}, reason={}",
          orderId,
          failures,
          rejected.getMessage());
      return false;
    } catch (RuntimeException failure) {
      int failures = recordFailureCooldown(db, orderId, nowMillis);
      LOG.warn(
          "Cash exchange order expiry failed: orderId={}, failures={}, reason={}",
          orderId,
          failures,
          failure.getMessage(),
          failure);
      return false;
    }
  }

  private static boolean executeExpireSingleOrderInTx(
      Connection connection, long orderId, long nowMillis) throws SQLException {
    String selectSql =
        "SELECT o.character_id, o.gold_amount, o.status, m.status, m.expires_at"
            + " FROM p12_cash_exchange_order o"
            + " JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
            + " WHERE o.order_id = ?";
    int sellerId;
    long orderGold;
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setLong(1, orderId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        sellerId = rows.getInt(1);
        orderGold = rows.getLong(2);
        String orderStatus = rows.getString(3);
        String metaStatus = rows.getString(4);
        long expiresAt = rows.getLong(5);
        boolean activeMeta = "LISTED".equals(metaStatus) || "PARTIAL".equals(metaStatus);
        if (!"LISTED".equals(orderStatus) || !activeMeta || expiresAt <= 0L || expiresAt > nowMillis) {
          return false;
        }
      }
    }
    if (isStockEscrowMode(connection)) {
      long[] escrow = readEscrowRow(connection, orderId);
      if (escrow == null || escrow[1] <= 0L) {
        return false;
      }
    }
    String orderSql =
        "UPDATE p12_cash_exchange_order SET status = 'EXPIRED', updated_at = ?"
            + " WHERE order_id = ? AND character_id = ? AND status = 'LISTED'";
    try (PreparedStatement stmt = connection.prepareStatement(orderSql)) {
      stmt.setLong(1, nowMillis);
      stmt.setLong(2, orderId);
      stmt.setInt(3, sellerId);
      if (stmt.executeUpdate() != 1) {
        return false;
      }
    }
    refundExpiredEscrowInTx(connection, orderId, sellerId, orderGold);
    markMetaTerminalInTx(connection, orderId, "EXPIRED", nowMillis);
    return true;
  }

  private static void refundExpiredEscrowInTx(
      Connection connection, long orderId, int sellerId, long orderGold) throws SQLException {
    if (orderGold <= 0L
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "economy_cash_escrow")) {
      return;
    }
    long[] escrow = readEscrowRow(connection, orderId);
    if (escrow == null || escrow[1] <= 0L) {
      return;
    }
    long refundGold = escrow[1];
    if (!StockLedgerRows.hasStockCharacter(connection, sellerId)) {
      CashEscrow.forfeitOrphan(connection, orderId, sellerId, refundGold);
      return;
    }
    var quote = CashEscrow.withdraw(connection, orderId, sellerId, refundGold);
    if (!hasActiveStockCharacter(connection, sellerId)) {
      long mailId =
          MailService.deliverCurrencyMail(
              connection,
              sellerId,
              "cash_exchange:expire:" + orderId,
              "点券挂单到期退回",
              "您的点券交易所挂单已到期，剩余托管金币已随信退回，请恢复角色后及时查收。",
              Math.toIntExact(refundGold),
              0L,
              0L,
              "点券交易所",
              "CASH_EXCHANGE");
      quote.cancelToMail(connection, mailId);
      return;
    }
    refundEscrowedGoldInTx(
        connection,
        quote,
        sellerId,
        refundGold,
        "cash_exchange:expire:" + orderId,
        "点券挂单到期退回",
        "您的点券交易所挂单已到期，因钱包余额接近上限，剩余托管金币已随信退回。");
  }

  private static boolean hasActiveStockCharacter(Connection connection, int characterId)
      throws SQLException {
    String sql =
        TradeModels.columnExists(connection, "game_character", "delete_at")
            ? "SELECT 1 FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1"
            : "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void refundEscrowedGoldInTx(
      Connection connection,
      CashEscrow quote,
      int sellerId,
      long refundGold,
      String mailSourceKey,
      String mailTitle,
      String mailContent)
      throws SQLException {
    long currentGold = StockLedgerRows.readCharacterWallet(connection, sellerId)[0];
    if (refundGold <= (long) Integer.MAX_VALUE - currentGold) {
      long nextGold = StockLedgerRows.adjustCharacterWallet(connection, sellerId, refundGold, 0L)[0];
      quote.cancel(connection, nextGold);
      return;
    }
    long mailId =
        MailService.deliverCurrencyMail(
            connection,
            sellerId,
            mailSourceKey,
            mailTitle,
            mailContent,
            Math.toIntExact(refundGold),
            0L,
            0L,
            "点券交易所",
            "CASH_EXCHANGE");
    quote.cancelToMail(connection, mailId);
  }

  private static void settleBuySellerDiaToMailInTx(
      Connection connection,
      long orderId,
      int buyerId,
      int sellerId,
      long buyGold,
      long buyDia,
      long escrowGoldAfter,
      long[] buyerWallet,
      String ledgerKey,
      String mailSourceKey)
      throws SQLException {
    long mailId =
        MailService.deliverCurrencyMail(
            connection,
            sellerId,
            mailSourceKey,
            "点券挂单成交点券",
            "您的点券交易所挂单已成交，因点券余额接近上限，所得点券已随信发放。",
            0,
            buyDia,
            0L,
            "点券交易所",
            "CASH_EXCHANGE");
    if (mailId <= 0L) {
      throw new BusinessRejectionException("Invalid settlement mail id");
    }
    StockIdentity.assertWallet(connection, buyerId, buyerWallet[0], buyerWallet[1]);
    String escrowAcct = "exchange:" + orderId;
    var journal = new UnifiedGameLedgerRepository(connection, OP_CASH_EXCHANGE_BUY_GOLD, ledgerKey);
    journal.transfer(
        escrowAcct,
        UnifiedGameLedgerRepository.player(buyerId),
        "GOLD",
        0,
        buyGold,
        escrowGoldAfter,
        buyerWallet[0]);
    journal.transfer(
        UnifiedGameLedgerRepository.player(buyerId),
        "escrow:mail:" + sellerId + ":" + mailId,
        "DIA",
        0,
        buyDia,
        buyerWallet[1],
        buyDia);
  }

  private static <T> T runReadSnapshot(
      P12WaveStateDao stateDao, P12WaveStateDao.SqlWriteWork<T> work) {
    ensureMetaSchema(stateDao);
    return stateDao.runRead(
        connection -> {
          try (Statement tx = connection.createStatement()) {
            tx.execute("BEGIN DEFERRED");
            try {
              T result = work.execute(connection);
              tx.execute("COMMIT");
              return result;
            } catch (SQLException | RuntimeException | Error failure) {
              rollbackQuietly(tx, failure);
              throw failure;
            }
          }
        });
  }

  private static void rollbackQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackFailure) {
      primary.addSuppressed(rollbackFailure);
    }
  }

  static List<CashExchangeOrderView> listActiveOrders(
      P12WaveStateDao stateDao, int characterId, boolean all) {
    if (stateDao == null) {
      return List.of();
    }
    expireStaleOrders(stateDao, System.currentTimeMillis());
    long nowMillis = System.currentTimeMillis();
    return runReadSnapshot(
        stateDao, connection -> queryActiveOrdersInTx(connection, characterId, all, nowMillis));
  }

  private static List<CashExchangeOrderView> queryActiveOrdersInTx(
      Connection connection, int characterId, boolean all, long nowMillis) throws SQLException {
    String sql =
        all
            ? "SELECT o.order_id, o.character_id, o.gold_amount, COALESCE(m.remaining_dia, 0),"
                + " o.exchange_rate, COALESCE(m.expires_at, 0), COALESCE(m.status, o.status)"
                + " FROM p12_cash_exchange_order o"
                + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                + " WHERE o.status = 'LISTED'"
                + ACTIVE_EXPIRY_PREDICATE
                + " ORDER BY o.exchange_rate DESC, o.order_id ASC"
            : "SELECT o.order_id, o.character_id, o.gold_amount, COALESCE(m.remaining_dia, 0),"
                + " o.exchange_rate, COALESCE(m.expires_at, 0), COALESCE(m.status, o.status)"
                + " FROM p12_cash_exchange_order o"
                + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                + " WHERE o.character_id = ? AND o.status = 'LISTED'"
                + ACTIVE_EXPIRY_PREDICATE
                + " ORDER BY o.order_id ASC";
    List<CashExchangeOrderView> out = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (all) {
        stmt.setLong(1, nowMillis);
      } else {
        stmt.setInt(1, characterId);
        stmt.setLong(2, nowMillis);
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
  }

  private static ActiveOrderSummary queryActiveSummaryInTx(
      Connection connection, int characterId, boolean all, long nowMillis) throws SQLException {
    String sql =
        all
            ? "SELECT COUNT(*), COALESCE(SUM(o.gold_amount), 0), COALESCE(MIN(o.exchange_rate), 0.0),"
                + " COALESCE(MAX(o.exchange_rate), 0.0), COALESCE(AVG(o.exchange_rate), 0.0),"
                + " COALESCE(SUM(COALESCE(m.remaining_dia, 0)), 0)"
                + " FROM p12_cash_exchange_order o"
                + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                + " WHERE o.status = 'LISTED'"
                + ACTIVE_EXPIRY_PREDICATE
            : "SELECT COUNT(*), COALESCE(SUM(o.gold_amount), 0), COALESCE(MIN(o.exchange_rate), 0.0),"
                + " COALESCE(MAX(o.exchange_rate), 0.0), COALESCE(AVG(o.exchange_rate), 0.0),"
                + " COALESCE(SUM(COALESCE(m.remaining_dia, 0)), 0)"
                + " FROM p12_cash_exchange_order o"
                + " LEFT JOIN p12_cash_exchange_meta m ON m.order_id = o.order_id"
                + " WHERE o.character_id = ? AND o.status = 'LISTED'"
                + ACTIVE_EXPIRY_PREDICATE;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (all) {
        stmt.setLong(1, nowMillis);
      } else {
        stmt.setInt(1, characterId);
        stmt.setLong(2, nowMillis);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return ActiveOrderSummary.EMPTY;
        }
        int orderCount = Math.max(0, rows.getInt(1));
        if (orderCount == 0) {
          return ActiveOrderSummary.EMPTY;
        }
        return new ActiveOrderSummary(
            orderCount,
            rows.getLong(2),
            (float) rows.getDouble(3),
            (float) rows.getDouble(4),
            (float) rows.getDouble(5),
            rows.getLong(6));
      }
    }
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
    if (orderId <= 0L) {
      return;
    }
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
}
