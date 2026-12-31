// 【模块职责】验证金钻交易所查询接口（0xE583/0xB13B/0xC843）与成交过期判定口径一致。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 P12WaveRouter 与 P12EconomyService，核对列表、行情摘要与托管守恒。
// 【线程模型与不变量】单测独占临时库，验证超批 64 条集中过期与失败退避冷却期均零泄露，且兼容历史无元表行与 PARTIAL 订单。
// 【安全修改指南】以 java -ea org.jfzr.feature.P12CashExchangeExpiryQueryConsistencyRegression 运行。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12CashExchangeExpiryQueryConsistencyRegression {
  private static int assertions;

  private P12CashExchangeExpiryQueryConsistencyRegression() {}

  private record GoldInfoItem(
      long serial, String sellerId, long cash, long gold, long day, long time, float rate) {}

  private record GoldListReply(
      int result,
      int totalPage,
      float maxRate,
      float minRate,
      int totalGoldCount,
      List<GoldInfoItem> items) {}

  private record MyGoldListReply(
      int result, float maxRate, float minRate, float avgRate, List<GoldInfoItem> items) {}

  private record ActiveFixture(long listedOrderId, long partialOrderId) {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError(
          "P12CashExchangeExpiryQueryConsistencyRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("ce-qcons-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static Map<String, Object> dispatchDecoded(
      Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, actor, opcode, body);
    if (reply == null) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static List<GoldInfoItem> readGoldListArray(PacketReader reader) {
    check(reader.u16() == 20800, "GoldList array tag16 == 20800");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "GoldList array type16 == 14652");
    int count = (int) reader.u32();
    List<GoldInfoItem> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "GoldList item tag #" + i);
      check(reader.u16() == 36591, "GoldList item type16 == 36591");
      long serial = reader.u64();
      String sellerId = readWideString(reader);
      long cash = reader.u32();
      long gold = reader.u32();
      check(reader.u16() == 52239 && reader.u16() == 24877, "GoldInfo Date header");
      long day = reader.u32();
      long time = reader.u32();
      float rate = Float.intBitsToFloat((int) reader.u32());
      items.add(new GoldInfoItem(serial, sellerId, cash, gold, day, time, rate));
    }
    check(reader.remaining() == 0, "GoldList reply fully consumed");
    return items;
  }

  private static GoldListReply decodeGoldListReply(Packet reply) {
    check(reply != null && reply.opcode() == 2032, "0xE583 replies with S2C 2032");
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    int totalPage = (int) reader.u32();
    float maxRate = Float.intBitsToFloat((int) reader.u32());
    float minRate = Float.intBitsToFloat((int) reader.u32());
    int totalGoldCount = (int) reader.u32();
    List<GoldInfoItem> items = readGoldListArray(reader);
    return new GoldListReply(result, totalPage, maxRate, minRate, totalGoldCount, items);
  }

  private static MyGoldListReply decodeMyGoldListReply(Packet reply) {
    check(reply != null && reply.opcode() == 28948, "0xB13B replies with S2C 28948");
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    float maxRate = Float.intBitsToFloat((int) reader.u32());
    float minRate = Float.intBitsToFloat((int) reader.u32());
    float avgRate = Float.intBitsToFloat((int) reader.u32());
    List<GoldInfoItem> items = readGoldListArray(reader);
    return new MyGoldListReply(result, maxRate, minRate, avgRate, items);
  }

  private static void seedStockSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE track2_mail("
            + " id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
            + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(
        db,
        "CREATE TABLE p4_mail_delivery("
            + " owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Seller',0,0),(2,'Buyer',0,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(201,1,'Seller',100000,1000,NULL,'now'),"
            + "(202,2,'Buyer',100000,5000,NULL,'now')");
  }

  private static ActiveFixture seedBulkExpiredAndTwoActiveOrders(
      Database db, P12WaveStateDao dao, Session buyer) throws Exception {
    long now = System.currentTimeMillis();
    long activeExpiresAt = now + 3_600_000L;
    var listedRes = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 400L, 20L, activeExpiresAt);
    var partialRes = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 600L, 60L, activeExpiresAt);
    check(listedRes.applied() && partialRes.applied(), "2 active orders registered");

    byte[] partialBuyBody =
        new PacketWriter().u64(partialRes.primaryId()).u32(200).u32(20).toByteArray();
    Map<String, Object> buyReply =
        dispatchDecoded(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, partialBuyBody);
    check(((Number) buyReply.get("Result")).intValue() == 0, "partial fill succeeded");

    long expiredAt = System.currentTimeMillis() - 60_000L;
    for (int i = 0; i < 70; i++) {
      var res = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 100L, 10L, expiredAt + i);
      check(res.applied(), "expired order #" + i + " registered");
    }
    return new ActiveFixture(listedRes.primaryId(), partialRes.primaryId());
  }

  private static void assertDoubleEntryBalanced(Database db, String context) throws Exception {
    long unbalanced =
        queryLong(
            db,
            "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
                + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)");
    check(unbalanced == 0L, context + ": double-entry journal balanced");
  }

  private static void verifyBulkExpiryOverflowOnFirstQuery(int firstOpcode) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-ce-qcons-bulk-");
    Path dbPath = dir.resolve("bulk.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "Buyer");
      ActiveFixture fixture = seedBulkExpiredAndTwoActiveOrders(db, dao, buyer);
      Set<Long> expectedIds = Set.of(fixture.listedOrderId(), fixture.partialOrderId());

      if (firstOpcode == P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST) {
        GoldListReply reply =
            decodeGoldListReply(dispatchRaw(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
        assertGoldListMatchesTwoActive(reply, expectedIds, "bulk-first-0xE583");
      } else if (firstOpcode == P12EconomyService.OP_CASH_EXCHANGE_MY_LIST) {
        MyGoldListReply reply =
            decodeMyGoldListReply(dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
        assertMyListMatchesTwoActive(reply, expectedIds, "bulk-first-0xB13B");
      } else {
        Map<String, Object> buyInfo =
            dispatchDecoded(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
        assertBuyInfoMatchesTwoActive(buyInfo, "bulk-first-0xC843");
      }

      // Single query must preserve MAX_EXPIRE_ATTEMPTS_PER_SWEEP = 64 (70 - 64 = 6 remain LISTED).
      long remainingListedInDb =
          queryLong(db, "SELECT COUNT(*) FROM p12_cash_exchange_order WHERE status = 'LISTED'");
      check(remainingListedInDb == 8L, "first query left 6 expired + 2 active LISTED in DB");

      // Subsequent queries drain remaining 6 expired orders and stay 100% consistent.
      GoldListReply listReply =
          decodeGoldListReply(dispatchRaw(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      assertGoldListMatchesTwoActive(listReply, expectedIds, "bulk-followup-0xE583");
      MyGoldListReply myReply =
          decodeMyGoldListReply(dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
      assertMyListMatchesTwoActive(myReply, expectedIds, "bulk-followup-0xB13B");
      Map<String, Object> buyInfo =
          dispatchDecoded(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
      assertBuyInfoMatchesTwoActive(buyInfo, "bulk-followup-0xC843");

      long afterDrainListed =
          queryLong(db, "SELECT COUNT(*) FROM p12_cash_exchange_order WHERE status = 'LISTED'");
      check(afterDrainListed == 2L, "remaining 6 expired orders safely swept on followup query");
      assertDoubleEntryBalanced(db, "bulk-" + Integer.toHexString(firstOpcode));
    } finally {
      cleanupDb(db, dir, dbPath);
    }
  }

  private static void assertGoldListMatchesTwoActive(
      GoldListReply reply, Set<Long> expectedIds, String label) {
    check(reply.result() == 0, label + ": Result == 0");
    check(reply.totalPage() == 1, label + ": TotalPage == 1");
    check(reply.totalGoldCount() == 800, label + ": TotalGoldCount == 800");
    check(Math.abs(reply.minRate() - 10.0F) < 1e-4F, label + ": MinRate == 10.0");
    check(Math.abs(reply.maxRate() - 20.0F) < 1e-4F, label + ": MaxRate == 20.0");
    check(reply.items().size() == 2, label + ": GoldList count == 2");
    Set<Long> actualIds = reply.items().stream().map(GoldInfoItem::serial).collect(Collectors.toSet());
    check(actualIds.equals(expectedIds), label + ": GoldList serials match 2 active orders");
  }

  private static void assertMyListMatchesTwoActive(
      MyGoldListReply reply, Set<Long> expectedIds, String label) {
    check(reply.result() == 0, label + ": Result == 0");
    check(Math.abs(reply.minRate() - 10.0F) < 1e-4F, label + ": MinRate == 10.0");
    check(Math.abs(reply.maxRate() - 20.0F) < 1e-4F, label + ": MaxRate == 20.0");
    check(Math.abs(reply.avgRate() - 15.0F) < 1e-4F, label + ": AvgRate == 15.0");
    check(reply.items().size() == 2, label + ": MyList count == 2");
    Set<Long> actualIds = reply.items().stream().map(GoldInfoItem::serial).collect(Collectors.toSet());
    check(actualIds.equals(expectedIds), label + ": MyList serials match 2 active orders");
  }

  private static void assertBuyInfoMatchesTwoActive(Map<String, Object> buyInfo, String label) {
    check(Long.valueOf(60L).equals(((Number) buyInfo.get("SalePrice")).longValue()), label + ": SalePrice == 60");
    check(Long.valueOf(800L).equals(((Number) buyInfo.get("Gold")).longValue()), label + ": Gold == 800");
    float rate = ((Number) buyInfo.get("Rate")).floatValue();
    float avgRate = ((Number) buyInfo.get("AverageRate")).floatValue();
    check(Math.abs(rate - 10.0F) < 1e-4F, label + ": Rate == 10.0");
    check(Math.abs(avgRate - 15.0F) < 1e-4F, label + ": AverageRate == 15.0");
  }

  private static void verifyFailureBackoffCooldownMasked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-ce-qcons-backoff-");
    Path dbPath = dir.resolve("backoff.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "Buyer");
      long now = System.currentTimeMillis();

      var poisoned = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 500L, 50L, now - 60_000L);
      var healthy = P12StockSaveBridge.registerQuotedGoldAtomic(dao, 201, 300L, 15L, now + 3_600_000L);
      check(poisoned.applied() && healthy.applied(), "backoff fixture orders registered");
      long poisonedId = poisoned.primaryId();
      long healthyId = healthy.primaryId();

      exec(
          db,
          "CREATE TRIGGER poison_ce_order BEFORE UPDATE ON p12_cash_exchange_order"
              + " WHEN NEW.order_id = "
              + poisonedId
              + " AND NEW.status = 'EXPIRED'"
              + " BEGIN SELECT RAISE(ABORT, 'simulated backoff failure'); END");

      check(P12EconomyService.expireCashExchangeOrders(dao, now) == 0, "poisoned order enters backoff");

      GoldListReply listReply =
          decodeGoldListReply(dispatchRaw(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      check(listReply.items().size() == 1, "backoff: 0xE583 hides poisoned expired order");
      check(listReply.items().get(0).serial() == healthyId, "backoff: 0xE583 shows only healthy order");
      check(listReply.totalGoldCount() == 300, "backoff: TotalGoldCount excludes poisoned order");
      check(Math.abs(listReply.minRate() - 20.0F) < 1e-4F, "backoff: MinRate excludes poisoned order");
      check(Math.abs(listReply.maxRate() - 20.0F) < 1e-4F, "backoff: MaxRate excludes poisoned order");

      MyGoldListReply myReply =
          decodeMyGoldListReply(dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
      check(myReply.items().size() == 1 && myReply.items().get(0).serial() == healthyId,
          "backoff: 0xB13B hides poisoned expired order");
      check(Math.abs(myReply.avgRate() - 20.0F) < 1e-4F, "backoff: 0xB13B AvgRate excludes poisoned order");

      Map<String, Object> buyInfo =
          dispatchDecoded(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
      check(((Number) buyInfo.get("Gold")).longValue() == 300L, "backoff: 0xC843 Gold == 300");
      check(((Number) buyInfo.get("SalePrice")).longValue() == 15L, "backoff: 0xC843 SalePrice == 15");
      check(Math.abs(((Number) buyInfo.get("Rate")).floatValue() - 20.0F) < 1e-4F,
          "backoff: 0xC843 Rate == 20.0");
      check(Math.abs(((Number) buyInfo.get("AverageRate")).floatValue() - 20.0F) < 1e-4F,
          "backoff: 0xC843 AverageRate == 20.0");

      exec(db, "DROP TRIGGER poison_ce_order");
      check(
          P12EconomyService.expireCashExchangeOrders(dao, now + 5_000L) == 1,
          "backoff: poisoned order expires cleanly after cooldown");
      assertDoubleEntryBalanced(db, "backoff");
    } finally {
      cleanupDb(db, dir, dbPath);
    }
  }

  private static void verifyLegacyWithoutMetaAndTerminalMetaExcluded() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-ce-qcons-legacy-");
    Path dbPath = dir.resolve("legacy.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "Buyer");
      long now = System.currentTimeMillis();

      P12CashExchange.ensureMetaSchema(dao);
      long legacyId = dao.insertCashExchangeOrder(201, 250L, 12.5F, "LISTED");
      long staleMetaId = dao.insertCashExchangeOrder(201, 999L, 5.0F, "LISTED");
      exec(
          db,
          "INSERT INTO p12_cash_exchange_meta(order_id,seller_id,initial_gold,remaining_gold,"
              + "initial_dia,remaining_dia,expires_at,status,updated_at) VALUES("
              + staleMetaId
              + ",201,999,999,99,99,"
              + (now + 3_600_000L)
              + ",'EXPIRED',"
              + now
              + ")");

      List<P12EconomyService.CashExchangeOrderView> active =
          P12EconomyService.listActiveCashExchangeOrders(dao, 201, true);
      check(active.size() == 1 && active.get(0).orderId() == legacyId,
          "legacy row without meta visible and non-active meta row excluded");

      GoldListReply listReply =
          decodeGoldListReply(dispatchRaw(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      check(listReply.items().size() == 1 && listReply.items().get(0).serial() == legacyId,
          "0xE583 shows legacy row and hides EXPIRED meta row");
      check(listReply.totalGoldCount() == 250, "0xE583 TotalGoldCount == 250");

      MyGoldListReply myReply =
          decodeMyGoldListReply(dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
      check(myReply.items().size() == 1 && myReply.items().get(0).serial() == legacyId,
          "0xB13B shows legacy row and hides EXPIRED meta row");

      Map<String, Object> buyInfo =
          dispatchDecoded(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
      check(((Number) buyInfo.get("Gold")).longValue() == 250L, "0xC843 Gold == 250");
      check(((Number) buyInfo.get("SalePrice")).longValue() == 0L, "0xC843 SalePrice == 0 for legacy row");
      check(Math.abs(((Number) buyInfo.get("Rate")).floatValue() - 12.5F) < 1e-4F,
          "0xC843 Rate == 12.5");
    } finally {
      cleanupDb(db, dir, dbPath);
    }
  }

  private static void cleanupDb(Database db, Path dir, Path dbPath) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      verifyBulkExpiryOverflowOnFirstQuery(P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST);
      verifyBulkExpiryOverflowOnFirstQuery(P12EconomyService.OP_CASH_EXCHANGE_MY_LIST);
      verifyBulkExpiryOverflowOnFirstQuery(P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO);
      verifyFailureBackoffCooldownMasked();
      verifyLegacyWithoutMetaAndTerminalMetaExcluded();
      System.out.println(
          "{\"cashExchangeExpiryQueryConsistencyAssertions\":"
              + assertions
              + ",\"status\":\"PASS\"}");
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
    }
  }
}
