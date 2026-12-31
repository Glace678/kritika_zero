// 【模块职责】验证金钻交易所多次部分撮合、部分成交后撤单与过期清理终态保护闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12CashExchange 协议，核对角色钱包、托管、元数据与复式账本。
// 【线程模型与不变量】单测独占临时库，验证总金币与总点券零偏差守恒、复式借贷平衡、终态不被过期覆写。
// 【安全修改指南】以 java -ea org.jfzr.economy.zenith.LoopG11CashExchangeClosureRegression 运行，不改原版费率。

package org.jfzr.economy.zenith;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LoopG11CashExchangeClosureRegression {
  private static int assertions;

  private LoopG11CashExchangeClosureRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11CashExchangeClosureRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-ce-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, long accountId, String name) {
    Session s = new Session("g11-ce-online-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
    return s;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] out = new byte[payload.length + 3];
    System.arraycopy(payload, 0, out, 0, payload.length);
    out[payload.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + out.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crc16Step(0, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < out.length - 2; i++) {
      crc = crc16Step(crc, out[i]);
    }
    out[out.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    out[out.length - 1] = (byte) (crc & 0xFF);
    return out;
  }

  private static int crc16Step(int value, int input) {
    int x = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      x = ((x << 1) ^ ((x & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ x;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, actor, opcode, body);
    if (reply == null) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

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
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "GoldList item tag matches index " + i);
      check(reader.u16() == 36591, "GoldList item type16 == 36591 (GoldInfo)");
      long serial = reader.u64();
      String sellerId = readWideString(reader);
      long cash = reader.u32();
      long gold = reader.u32();
      check(reader.u16() == 52239 && reader.u16() == 24877, "GoldInfo Date struct_hdr == 52239:24877");
      long day = reader.u32();
      long time = reader.u32();
      float rate = Float.intBitsToFloat((int) reader.u32());
      items.add(new GoldInfoItem(serial, sellerId, cash, gold, day, time, rate));
    }
    check(reader.remaining() == 0, "GoldList reply has no trailing unread bytes");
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
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS track2_mail("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
        + " title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
        + " gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
        + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
        + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
        + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
        + " PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Seller',0,0),(2,'BuyerA',0,0),(3,'BuyerB',0,0),(4,'BuyerC',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'Seller',10000,500,NULL,'now'),"
        + "(202,2,'BuyerA',10000,500,NULL,'now'),"
        + "(203,3,'BuyerB',10000,500,NULL,'now'),"
        + "(204,4,'BuyerC',10000,500,NULL,'now')");
  }

  private static long totalGold(Database db) throws Exception {
    long players = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character");
    long escrow = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
    return players + escrow;
  }

  private static long totalDia(Database db) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");
  }

  private static void verifyMultiPartialFillsToCompletion(Database db, P12WaveStateDao dao) throws Exception {
    Session seller = makeSession(201, 1L, "Seller");
    Session buyerA = makeSession(202, 2L, "BuyerA");
    Session buyerB = makeSession(203, 3L, "BuyerB");
    Session buyerC = makeSession(204, 4L, "BuyerC");
    long goldStart = 40_000L;
    long diaStart = 2_000L;

    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(orderId > 0L, "register 1000 gold / 100 dia creates order");
    check(wallet(db, 201)[0] == 9000L, "seller escrowed 1000 gold");
    check("LISTED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "meta recorded LISTED atomically on register");

    // 1st partial buy: Buyer A buys 300 gold / 30 dia
    Map<String, Object> buy1 = dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(300).u32(30).toByteArray());
    check(((Number) buy1.get("Result")).intValue() == 0, "1st partial buy (300/30) succeeds");
    check(wallet(db, 202)[0] == 10300L && wallet(db, 202)[1] == 470L, "Buyer A wallet updated after 1st partial");
    check(wallet(db, 201)[1] == 530L, "Seller received 30 dia after 1st partial");
    check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", orderId) == 700L,
        "meta remaining_gold=700 after 1st partial");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "conservation holds after 1st partial");

    // 2nd partial buy: Buyer B buys 300 gold / 30 dia (previously failed with Duplicate settlement)
    Map<String, Object> buy2 = dispatch(db, buyerB, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(300).u32(30).toByteArray());
    check(((Number) buy2.get("Result")).intValue() == 0, "2nd partial buy (300/30) succeeds with unique ledger key");
    check(wallet(db, 203)[0] == 10300L && wallet(db, 203)[1] == 470L, "Buyer B wallet updated after 2nd partial");
    check(wallet(db, 201)[1] == 560L, "Seller received 60 dia cumulative after 2nd partial");
    check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", orderId) == 400L,
        "meta remaining_gold=400 after 2nd partial");
    check(queryLong(db, "SELECT gold FROM economy_cash_escrow WHERE order_id=?", orderId) == 400L,
        "escrow gold=400 after 2nd partial");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "conservation holds after 2nd partial");

    // 3rd buy: Buyer C clears remaining 400 gold / 40 dia
    Map<String, Object> buy3 = dispatch(db, buyerC, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(400).u32(40).toByteArray());
    check(((Number) buy3.get("Result")).intValue() == 0, "final buy (400/40) clears remaining order");
    check(wallet(db, 204)[0] == 10400L && wallet(db, 204)[1] == 460L, "Buyer C wallet updated after final buy");
    check(wallet(db, 201)[0] == 9000L && wallet(db, 201)[1] == 600L, "Seller final wallet exact (9000 gold, 600 dia)");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderId)),
        "order status is MATCHED after final buy");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "meta status is MATCHED after final buy");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
        "escrow cleared after final buy");
    check(totalGold(db) == goldStart && totalDia(db) == diaStart, "strict total gold & dia conservation after full fill");

    // Expired sweep must not overwrite MATCHED terminal meta
    long futureMs = System.currentTimeMillis() + 100_000_000L;
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0, "expire sweep skips MATCHED order");
    check("MATCHED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "MATCHED meta preserved after expire sweep");

    // Even if meta were stale LISTED/PARTIAL while order is already MATCHED, expire sweep must NOT overwrite it
    exec(db, "UPDATE p12_cash_exchange_meta SET status='PARTIAL', expires_at=1 WHERE order_id=" + orderId);
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0,
        "expire sweep returns 0 when order row already MATCHED");
    check("PARTIAL".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
        "expire sweep does NOT overwrite meta to EXPIRED when order update affects 0 rows");
    exec(db, "UPDATE p12_cash_exchange_meta SET status='MATCHED' WHERE order_id=" + orderId);
  }

  private static void verifyPartialThenCancelAndExpirySafety(Database db, P12WaveStateDao dao) throws Exception {
    Session seller = makeSession(201, 1L, "Seller");
    Session buyerA = makeSession(202, 2L, "BuyerA");
    long goldTotalBefore = totalGold(db);
    long diaTotalBefore = totalDia(db);

    // Register 1000/100 -> partial buy 300/30 -> cancel refunds exact 700
    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long order2 = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(((Number) dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order2).u32(300).u32(30).toByteArray()).get("Result")).intValue() == 0,
        "partial 300/30 before cancel succeeds");
    long sellerGoldBeforeCancel = wallet(db, 201)[0];
    Map<String, Object> cancel = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
        new PacketWriter().u64(order2).toByteArray());
    check(((Number) cancel.get("Result")).intValue() == 0, "cancel after partial succeeds");
    check(wallet(db, 201)[0] == sellerGoldBeforeCancel + 700L, "cancel refunds exact remaining 700 gold");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", order2)),
        "order2 status is CANCELLED");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order2)),
        "order2 meta status is CANCELLED");

    // Expire sweep must not overwrite CANCELLED order
    long futureMs = System.currentTimeMillis() + 100_000_000L;
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0, "expire sweep skips CANCELLED order");
    check("CANCELLED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order2)),
        "CANCELLED meta preserved after expire sweep");

    // Register 1000/100 -> partial buy 400/40 -> expire sweeps exact remaining 600 (not 1000)
    Map<String, Object> reg3 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
    long order3 = ((Number) reg3.get("CashExchangeSerial")).longValue();
    check(((Number) dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order3).u32(400).u32(40).toByteArray()).get("Result")).intValue() == 0,
        "partial 400/40 before expiry succeeds");
    // Simulate stale remaining_gold in meta to prove expiry re-reads authoritative escrow balance in tx
    exec(db, "UPDATE p12_cash_exchange_meta SET remaining_gold=1000 WHERE order_id=" + order3);
    long sellerGoldBeforeExpire = wallet(db, 201)[0];
    int swept = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
    check(swept == 1, "expired 1 partial stale order");
    check(wallet(db, 201)[0] == sellerGoldBeforeExpire + 600L,
        "expiry refunds authoritative 600 escrowed gold, ignoring stale meta remaining_gold");
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", order3)),
        "order3 status is EXPIRED");
    check("EXPIRED".equals(queryString(db, "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", order3)),
        "order3 meta status is EXPIRED");
    check(totalGold(db) == goldTotalBefore && totalDia(db) == diaTotalBefore,
        "strict total gold & dia conservation after cancel + partial expiry");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L, "all escrow rows settled");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
  }

  private static void verifyFallbackUnregisterRejectsMissingOrder() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-fallback-");
    Path dbPath = dir.resolve("fallback.db");
    Database db = new Database(dbPath.toString());
    try {
      Session seller = makeSession(301, 10L, "FallbackSeller");
      // Without game_character table, unregister enters fallback path
      Map<String, Object> miss = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
          new PacketWriter().u64(9999L).toByteArray());
      check(((Number) miss.get("Result")).intValue() == 1,
          "fallback unregister for missing order explicitly sets Result=1");
      // Fallback BuyGold for non-existent order must also return Result=1 (not 0)
      Map<String, Object> missBuy = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(9999L).u32(1000).u32(100).toByteArray());
      check(((Number) missBuy.get("Result")).intValue() == 1,
          "fallback BuyGold for missing order returns Result=1");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void assertLedgerBalanced(Database db, String label) throws Exception {
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L, label);
  }

  private static void verifyUnregisterOverflowFallsBackToMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-unreg-mail-");
    Path dbPath = dir.resolve("unreg-mail.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      Session seller = makeSession(201, 1L, "Seller");
      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "overflow-unregister order created");

      long nearCapGold = (long) Integer.MAX_VALUE - 10L;
      exec(db, "UPDATE game_character SET gold=" + nearCapGold + " WHERE id=201");

      Map<String, Object> cancel = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
          new PacketWriter().u64(orderId).toByteArray());
      check(((Number) cancel.get("Result")).intValue() == 0,
          "0x057A full-wallet unregister returns Result=0 via mail fallback");
      check(wallet(db, 201)[0] == nearCapGold, "seller wallet unchanged on full-wallet unregister");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
          "escrow cleared after full-wallet unregister");
      long mailId = queryLong(db,
          "SELECT id FROM track2_mail WHERE owner=201 AND gold=1000 ORDER BY id DESC LIMIT 1");
      check(mailId > 0L, "track2_mail created 1000-gold refund mail on unregister overflow");
      String mailAcct = "escrow:mail:201:" + mailId;
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account=? AND sink_account=? AND asset_type='GOLD' AND delta_amount=1000",
          "exchange:" + orderId, mailAcct) == 1L,
          "ledger recorded exchange:<orderId> -> escrow:mail:<sellerId>:<mailId> GOLD transfer");
      assertLedgerBalanced(db, "double-entry journal balanced after full-wallet unregister");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifySoftDeletedSellerForfeitAndBuyRejection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-softdel-");
    Path dbPath = dir.resolve("softdel.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "BuyerA");

      long sellerGoldInitial = wallet(db, 201)[0];
      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(orderId > 0L, "order created before seller soft-delete");

      long sellerGoldBefore = wallet(db, 201)[0];
      long[] buyerBefore = wallet(db, 202);
      exec(db, "UPDATE game_character SET delete_at='2026-01-01T00:00:00Z' WHERE id=201");

      // (b) Buyer attempting full or partial 0xCB21 against soft-deleted seller must be rejected
      Map<String, Object> partialBuy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(500).u32(50).toByteArray());
      check(((Number) partialBuy.get("Result")).intValue() == 1,
          "partial 0xCB21 against soft-deleted seller returns Result=1");
      Map<String, Object> fullBuy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(100).toByteArray());
      check(((Number) fullBuy.get("Result")).intValue() == 1,
          "full 0xCB21 against soft-deleted seller returns Result=1");
      long[] buyerAfter = wallet(db, 202);
      check(buyerAfter[0] == buyerBefore[0] && buyerAfter[1] == buyerBefore[1],
          "buyer wallet unchanged after soft-deleted seller buy rejection");

      // (a) Expiry sweep delivers CASH_EXCHANGE refund mail for soft-deleted grace-period seller
      long orphanBefore = queryLong(db,
          "SELECT COALESCE(balance, 0) FROM economy_system_account"
              + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
      long futureMs = System.currentTimeMillis() + 100_000_000L;
      int swept = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
      check(swept == 1, "expired soft-deleted seller order swept");
      check("EXPIRED".equals(queryString(db,
          "SELECT status FROM p12_cash_exchange_order WHERE order_id=?", orderId)),
          "soft-deleted seller order marked EXPIRED");
      check("EXPIRED".equals(queryString(db,
          "SELECT status FROM p12_cash_exchange_meta WHERE order_id=?", orderId)),
          "soft-deleted seller meta marked EXPIRED");
      check(wallet(db, 201)[0] == sellerGoldBefore, "soft-deleted seller gold frozen until mail claim");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 0L,
          "escrow cleared after soft-deleted seller expiry mail refund");
      long orphanAfterSoftDel = queryLong(db,
          "SELECT COALESCE(balance, 0) FROM economy_system_account"
              + " WHERE account='system:orphan_escrow' AND asset='GOLD'");
      check(orphanAfterSoftDel == orphanBefore,
          "system:orphan_escrow unchanged for soft-deleted seller expiry");
      check(queryLong(db,
          "SELECT COUNT(*) FROM track2_mail WHERE owner=201 AND gold=1000 AND claimed=0 AND deleted=0") == 1L,
          "track2_mail created 1 unclaimed 1000-gold refund mail for soft-deleted seller");
      long mailId = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
          "cash_exchange:expire:" + orderId);
      check(mailId > 0L, "p4_mail_delivery recorded idempotent cash_exchange:expire source_key");
      String mailAcct = "escrow:mail:201:" + mailId;
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account=? AND sink_account=? AND asset_type='GOLD' AND delta_amount=1000",
          "exchange:" + orderId, mailAcct) == 1L,
          "ledger recorded exchange:<orderId> -> escrow:mail:201:<mailId> GOLD transfer");
      assertLedgerBalanced(db, "double-entry journal balanced after soft-deleted seller expiry mail refund");

      // Restore character within grace period and claim refund mail -> zero gold lost
      exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=201");
      new MailService(db).claim(201L, mailId);
      check(wallet(db, 201)[0] == sellerGoldInitial,
          "restored seller wallet matches pre-escrow total after claiming refund mail");
      check(accountGoldNet(db, mailAcct) == 0L,
          "escrow:mail:201:<mailId> net zeroed after restored seller claims mail");
      assertLedgerBalanced(db, "double-entry journal balanced after restored seller claims refund mail");

      // (c) Hard-deleted seller (row removed from game_character) still triggers CashEscrow.forfeitOrphan
      Session hardDelSeller = makeSession(203, 3L, "BuyerB");
      Map<String, Object> regHard = dispatch(db, hardDelSeller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
      long hardOrderId = ((Number) regHard.get("CashExchangeSerial")).longValue();
      check(hardOrderId > 0L, "order created before seller hard-delete");
      exec(db, "DELETE FROM game_character WHERE id=203");
      int sweptHard = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
      check(sweptHard == 1, "expired hard-deleted seller order swept");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", hardOrderId) == 0L,
          "escrow cleared after hard-deleted seller orphan forfeiture");
      check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=203") == 0L,
          "no refund mail delivered for hard-deleted seller");
      check(queryLong(db,
          "SELECT balance FROM economy_system_account WHERE account='system:orphan_escrow' AND asset='GOLD'")
          == orphanBefore + 1000L, "system:orphan_escrow credited 1000 GOLD for hard-deleted seller");
      assertLedgerBalanced(db, "double-entry journal balanced after hard-deleted seller orphan forfeiture");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyExpiredFullBuyDirectTxRejection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-exp-buy-");
    Path dbPath = dir.resolve("exp-buy.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "BuyerA");

      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(1).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      long pastExpiry = System.currentTimeMillis() - 60_000L;
      exec(db, "UPDATE p12_cash_exchange_meta SET expires_at=" + pastExpiry + " WHERE order_id=" + orderId);

      long[] buyerBefore = wallet(db, 202);
      // Directly invoke P12CashExchange.buyFullOrderAtomic to test TOCTOU window without prior sweep
      Class<?> ceClass = Class.forName("org.jfzr.feature.P12CashExchange");
      Method buyFull = ceClass.getDeclaredMethod(
          "buyFullOrderAtomic",
          P12WaveStateDao.class, int.class, long.class, String.class, long.class, long.class, long.class);
      buyFull.setAccessible(true);
      Object outcome = buyFull.invoke(
          null, dao, 202, orderId, "buy_gold:" + orderId, 1000L, 100L, System.currentTimeMillis());
      check(outcome == P12StockSaveBridge.Outcome.REJECTED,
          "direct buyFullOrderAtomic rejects expired order in-tx");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow WHERE order_id=?", orderId) == 1L,
          "escrow preserved after expired full-buy tx rollback");

      // Dispatching 0xCB21 on expired order also returns Result=1
      Map<String, Object> res = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(100).toByteArray());
      check(((Number) res.get("Result")).intValue() == 1, "0xCB21 on expired order returns Result=1");
      long[] buyerAfter = wallet(db, 202);
      check(buyerAfter[0] == buyerBefore[0] && buyerAfter[1] == buyerBefore[1],
          "buyer wallet unchanged after expired order buy rejection");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifySellerDiaOverflowBuyFallsBackToMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-dia-mail-");
    Path dbPath = dir.resolve("dia-mail.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      Session seller = makeSession(201, 1L, "Seller");
      Session buyerA = makeSession(202, 2L, "BuyerA");
      Session buyerB = makeSession(203, 3L, "BuyerB");

      // Full buy when seller dia is Integer.MAX_VALUE - 10
      Map<String, Object> reg1 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long order1 = ((Number) reg1.get("CashExchangeSerial")).longValue();
      long nearCapDia = (long) Integer.MAX_VALUE - 10L;
      exec(db, "UPDATE game_character SET dia=" + nearCapDia + " WHERE id=201");

      long[] buyerABefore = wallet(db, 202);
      Map<String, Object> fullBuy = dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(order1).u32(1000).u32(100).toByteArray());
      check(((Number) fullBuy.get("Result")).intValue() == 0,
          "full 0xCB21 succeeds via mail fallback when seller dia near cap");
      long[] buyerAAfter = wallet(db, 202);
      check(buyerAAfter[0] == buyerABefore[0] + 1000L && buyerAAfter[1] == buyerABefore[1] - 100L,
          "buyerA received 1000 gold and paid 100 dia");
      check(wallet(db, 201)[1] == nearCapDia, "seller dia wallet unchanged when overflowed to mail");
      long fullMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=100 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(fullMailId > 0L, "mail_currency_meta recorded dia=100 CASH_EXCHANGE mail on full buy");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account='character:202' AND sink_account=? AND asset_type='DIA' AND delta_amount=100",
          "escrow:mail:201:" + fullMailId) == 1L,
          "full buy ledger recorded character:buyer -> escrow:mail:seller:mailId DIA transfer");

      // Partial buy when seller dia is Integer.MAX_VALUE - 10
      Map<String, Object> reg2 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long order2 = ((Number) reg2.get("CashExchangeSerial")).longValue();
      long[] buyerBBefore = wallet(db, 203);
      Map<String, Object> partialBuy = dispatch(db, buyerB, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(order2).u32(400).u32(40).toByteArray());
      check(((Number) partialBuy.get("Result")).intValue() == 0,
          "partial 0xCB21 succeeds via mail fallback when seller dia near cap");
      long[] buyerBAfter = wallet(db, 203);
      check(buyerBAfter[0] == buyerBBefore[0] + 400L && buyerBAfter[1] == buyerBBefore[1] - 40L,
          "buyerB received 400 gold and paid 40 dia");
      long partialMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=40 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(partialMailId > 0L, "mail_currency_meta recorded dia=40 CASH_EXCHANGE mail on partial buy");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account='character:203' AND sink_account=? AND asset_type='DIA' AND delta_amount=40",
          "escrow:mail:201:" + partialMailId) == 1L,
          "partial buy ledger recorded character:buyer -> escrow:mail:seller:mailId DIA transfer");
      assertLedgerBalanced(db, "double-entry journal balanced after seller dia mail fallback");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyListDateBoundsAndClamping() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-list-stats-");
    Path dbPath = dir.resolve("list-stats.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      exec(db, "UPDATE game_character SET gold = 100000 WHERE id IN (201, 202)");
      Session seller = makeSession(201, 1L, "Seller");
      Session buyerA = makeSession(202, 2L, "BuyerA");

      // 1. Empty book returns 0.0f rates on 0xE583, 0xB13B, and 0xC843
      GoldListReply emptyAll = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      check(emptyAll.result() == 0 && emptyAll.totalPage() == 1 && emptyAll.items().isEmpty(),
          "empty 0xE583 returns TotalPage=1 and empty GoldList");
      check(emptyAll.minRate() == 0.0F && emptyAll.maxRate() == 0.0F && emptyAll.totalGoldCount() == 0,
          "empty 0xE583 returns 0.0f rates and 0 total gold");
      MyGoldListReply emptyMine = decodeMyGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
      check(emptyMine.result() == 0 && emptyMine.items().isEmpty()
          && emptyMine.minRate() == 0.0F && emptyMine.maxRate() == 0.0F && emptyMine.avgRate() == 0.0F,
          "empty 0xB13B returns 0.0f rates and empty GoldList");
      Map<String, Object> emptyBuyInfo = dispatch(
          db, seller, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
      check(((Number) emptyBuyInfo.get("Rate")).floatValue() == 0.0F
          && ((Number) emptyBuyInfo.get("AverageRate")).floatValue() == 0.0F
          && ((Number) emptyBuyInfo.get("Gold")).longValue() == 0L
          && ((Number) emptyBuyInfo.get("SalePrice")).longValue() == 0L,
          "empty 0xC843 returns 0.0f rates and zero totals");

      // 2. RegisterGold Day/Time populated and rawHours > 168 rejected without deduction
      long sellerGoldBefore = wallet(db, 201)[0];
      Map<String, Object> tooLong169 = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(500).u32(50).u32(169).toByteArray());
      check(((Number) tooLong169.get("Result")).intValue() == 1, "rawHours=169 rejected with Result=1");
      check(wallet(db, 201)[0] == sellerGoldBefore, "rawHours=169 does not deduct seller gold");
      Map<String, Object> tooLongMax = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(500).u32(50).u32(Integer.MAX_VALUE).toByteArray());
      check(((Number) tooLongMax.get("Result")).intValue() == 1, "rawHours=Integer.MAX_VALUE rejected");
      check(wallet(db, 201)[0] == sellerGoldBefore, "rawHours=Integer.MAX_VALUE does not deduct gold");

      Map<String, Object> regZeroHours = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(100).u32(0).toByteArray());
      check(((Number) regZeroHours.get("Result")).intValue() == 0, "rawHours=0 defaults to 24h and succeeds");
      long regDay = ((Number) regZeroHours.get("Day")).longValue();
      long regTime = ((Number) regZeroHours.get("Time")).longValue();
      check(regDay > 0L && regTime >= 0L, "0xBB33 populates Day > 0 and Time >= 0");
      long firstOrderId = ((Number) regZeroHours.get("CashExchangeSerial")).longValue();

      // 3. Register 11 more orders (10 more from Seller, 1 from BuyerA) -> 12 total orders
      for (int i = 1; i <= 10; i++) {
        Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
            new PacketWriter().u32(1000 + i * 100).u32(100).u32(168).toByteArray());
        check(((Number) reg.get("Result")).intValue() == 0, "seller order " + i + " (168h) succeeds");
      }
      Map<String, Object> buyerAReg = dispatch(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(5000).u32(100).u32(24).toByteArray());
      long buyerAOrderId = ((Number) buyerAReg.get("CashExchangeSerial")).longValue();
      check(((Number) buyerAReg.get("Result")).intValue() == 0 && buyerAOrderId > 0L,
          "BuyerA highest-rate order registered");

      // 4. Verify 0xE583 full-book list, GoldInfo encoding, trailer tolerance, and pagination
      GoldListReply page0 = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      check(page0.totalPage() == 2 && page0.items().size() == 10,
          "0xE583 page 0 returns TotalPage=2 and 10 items");
      GoldInfoItem top = page0.items().get(0);
      check(top.serial() == buyerAOrderId && "BuyerA".equals(top.sellerId())
          && top.gold() == 5000L && top.cash() == 100L && Math.abs(top.rate() - 50.0F) < 0.001F
          && top.day() > 0L && top.time() >= 0L,
          "0xE583 top GoldInfo matches serial, seller name, gold, cash, rate, and date");
      GoldListReply trailerFallback = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[] {1, 2, 3}));
      check(trailerFallback.items().size() == 10 && trailerFallback.items().get(0).serial() == buyerAOrderId,
          "0xE583 3-byte trailer falls back to page 0");
      GoldListReply page1 = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(page1.totalPage() == 2 && page1.items().size() == 2,
          "0xE583 page 1 returns remaining 2 items");
      check(page1.items().get(1).serial() == firstOrderId && "Seller".equals(page1.items().get(1).sellerId()),
          "0xE583 page 1 contains lowest-rate Seller order");
      GoldListReply pageClamped = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST,
              new PacketWriter().u32(99).toByteArray()));
      check(pageClamped.items().size() == 2 && pageClamped.items().get(1).serial() == firstOrderId,
          "0xE583 out-of-bounds page clamps to last page");

      // 5. Verify 0xB13B personal list encoding and pagination
      MyGoldListReply buyerAMine = decodeMyGoldListReply(
          dispatchRaw(db, buyerA, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST, new byte[0]));
      check(buyerAMine.items().size() == 1 && buyerAMine.items().get(0).serial() == buyerAOrderId
          && "BuyerA".equals(buyerAMine.items().get(0).sellerId())
          && buyerAMine.items().get(0).gold() == 5000L && buyerAMine.items().get(0).cash() == 100L,
          "0xB13B returns BuyerA's own active order with accurate fields");
      MyGoldListReply sellerMinePage1 = decodeMyGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_MY_LIST,
              new PacketWriter().u32(1).toByteArray()));
      check(sellerMinePage1.items().size() == 1, "0xB13B Seller page 1 returns 11th order");

      // 6. Verify 32-bit saturation clamping for TotalGoldCount (i32) and BuyInfo Gold/SalePrice (u32)
      long now = System.currentTimeMillis();
      long future = now + 86_400_000L;
      exec(db, "INSERT INTO p12_cash_exchange_order(order_id,character_id,gold_amount,exchange_rate,status,updated_at)"
          + " VALUES(9001,201,2000000000,1.0,'LISTED'," + now + "),"
          + "(9002,201,2000000000,1.0,'LISTED'," + now + "),"
          + "(9003,201,2000000000,1.0,'LISTED'," + now + ")");
      exec(db, "INSERT INTO p12_cash_exchange_meta(order_id,seller_id,initial_gold,remaining_gold,"
          + "initial_dia,remaining_dia,expires_at,status,updated_at)"
          + " VALUES(9001,201,2000000000,2000000000,2000000000,2000000000," + future + ",'LISTED'," + now + "),"
          + "(9002,201,2000000000,2000000000,2000000000,2000000000," + future + ",'LISTED'," + now + "),"
          + "(9003,201,2000000000,2000000000,2000000000,2000000000," + future + ",'LISTED'," + now + ")");
      GoldListReply clampedList = decodeGoldListReply(
          dispatchRaw(db, seller, P12EconomyService.OP_CASH_EXCHANGE_GOLD_LIST, new byte[0]));
      check(clampedList.totalGoldCount() == Integer.MAX_VALUE,
          "TotalGoldCount saturates at Integer.MAX_VALUE instead of wrapping negative");
      Map<String, Object> clampedBuyInfo = dispatch(
          db, seller, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
      check(((Number) clampedBuyInfo.get("Gold")).longValue() == 0xFFFFFFFFL
          && ((Number) clampedBuyInfo.get("SalePrice")).longValue() == 0xFFFFFFFFL,
          "0xC843 Gold and SalePrice saturate at 0xFFFFFFFFL");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static long accountGoldNet(Database db, String account) throws Exception {
    return queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount"
            + " WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal WHERE asset_type='GOLD' AND item_uid=0",
        account, account);
  }

  private static long accountDiaNet(Database db, String account) throws Exception {
    return queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount"
            + " WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal WHERE asset_type='DIA' AND item_uid=0",
        account, account);
  }

  private static void verifyExpiryMailEscrowSettlement() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-mail-escrow-");
    Path dbPath = dir.resolve("mail-escrow.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      exec(db, "CREATE TABLE IF NOT EXISTS track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
          + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
          + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
          + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
          + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
          + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
          + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      exec(db, "UPDATE game_character SET gold=20000 WHERE id=201");
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      MailService mail = new MailService(db);
      Session seller = makeSession(201, 1L, "Seller");
      long futureMs = System.currentTimeMillis() + 100_000_000L;

      // Case A: expired order overflows to mail -> seller makes room and claims -> escrow & seller ledger balanced
      Map<String, Object> regA = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(5000).u32(500).u32(1).toByteArray());
      long orderA = ((Number) regA.get("CashExchangeSerial")).longValue();
      check(orderA > 0L && wallet(db, 201)[0] == 15000L, "case A: seller escrowed 5000 gold");
      exec(db, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 1000) + " WHERE id=201");
      check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 1,
          "case A: expired order routed to mail on wallet overflow");
      long mailA = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
          "cash_exchange:expire:" + orderA);
      check(mailA > 0L, "case A: expiry mail delivered");
      check(accountGoldNet(db, "escrow:mail:201:" + mailA) == 5000L,
          "case A: mail escrow holds +5000 before claim");
      exec(db, "UPDATE game_character SET gold=15000 WHERE id=201");
      mail.claimDetailed(201L, mailA);
      long walletNetA = wallet(db, 201)[0] - 20000L;
      long ledgerNetA = accountGoldNet(db, "character:201");
      check(walletNetA == 0L && ledgerNetA == walletNetA,
          "case A: seller wallet net change equals character:201 ledger net change (0)");
      check(accountGoldNet(db, "escrow:mail:201:" + mailA) == 0L,
          "case A: escrow:mail:<seller>:<mailId> net zeroed after claim");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + mailA) == 1L,
          "case A: ordinary-mail:claim ledger tx recorded");

      // Case B: expired order overflows to mail -> unclaimed liquidation forfeits real escrow to orphan_escrow
      Map<String, Object> regB = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(5000).u32(500).u32(1).toByteArray());
      long orderB = ((Number) regB.get("CashExchangeSerial")).longValue();
      check(orderB > 0L, "case B: seller escrowed 5000 gold");
      exec(db, "UPDATE game_character SET gold=" + (Integer.MAX_VALUE - 1000) + " WHERE id=201");
      check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 1,
          "case B: expired order routed to mail on wallet overflow");
      long mailB = queryLong(db,
          "SELECT mail_id FROM p4_mail_delivery WHERE owner=201 AND source_key=?",
          "cash_exchange:expire:" + orderB);
      check(mailB > 0L && accountGoldNet(db, "escrow:mail:201:" + mailB) == 5000L,
          "case B: mail escrow holds +5000 before liquidation");
      long orphanBefore = accountGoldNet(db, "system:orphan_escrow");
      int liquidated = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 201L));
      check(liquidated == 1, "case B: liquidated 1 unclaimed exchange expiry mail");
      check(accountGoldNet(db, "escrow:mail:201:" + mailB) == 0L,
          "case B: escrow:mail:<seller>:<mailId> net zeroed after liquidation");
      check(accountGoldNet(db, "system:orphan_escrow") - orphanBefore == 5000L,
          "case B: system:orphan_escrow increased by +5000");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal WHERE source_account=?",
          "escrow:mail:orphan:201:" + mailB) == 0L,
          "case B: did not use mismatched escrow:mail:orphan account");

      // Case C: unbooked normal system gold mail claims without error and without escrow journal
      exec(db, "UPDATE game_character SET gold=10000 WHERE id=201");
      long journalBeforeC = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
      long sysMailId = mail.deliver(201L, "sys:reward:plain-1", "SystemReward", "Plain gold", 777, "", 0);
      mail.claimDetailed(201L, sysMailId);
      check(wallet(db, 201)[0] == 10777L, "case C: unbooked system mail credited wallet");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBeforeC,
          "case C: unbooked system mail wrote no spurious escrow settlement");

      // Case D: already-settled or untrusted-opcode escrow proof is rejected
      try (Connection conn = db.open()) {
        MailService.Message alreadyClaimed = new MailService.Message(
            mailA, "t", "c", 0L, 5000, "", 0, true, true);
        boolean rejectedSettled = false;
        try {
          OrdinaryMailJournal.bookedEscrow(conn, 201L, alreadyClaimed);
        } catch (SQLException expected) {
          rejectedSettled = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
        }
        check(rejectedSettled, "case D: already-settled system escrow rejected by bookedEscrow");
      }
      long badMailId = mail.deliver(201L, "sys:bad-escrow:1", "BadEscrow", "Untrusted opcode", 300, "", 0);
      TradeModels.runImmediate(db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x1234, "bad:escrow:" + badMailId);
        ledger.transfer("exchange:99999", "escrow:mail:201:" + badMailId, "GOLD", 0, 300, 0, 300);
        return null;
      });
      long walletBeforeBad = wallet(db, 201)[0];
      boolean rejectedBad = false;
      try {
        mail.claimDetailed(201L, badMailId);
      } catch (SQLException expected) {
        rejectedBad = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
      }
      check(rejectedBad, "case D: untrusted-opcode escrow proof blocks claim");
      check(wallet(db, 201)[0] == walletBeforeBad, "case D: blocked claim rolled back wallet");
      check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
          + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "all mail-escrow journal pairs strictly balanced");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyDiaMailEscrowSettlementAndAntiForgery() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-dia-escrow-");
    Path dbPath = dir.resolve("dia-escrow.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      exec(db, "UPDATE game_character SET gold=50000, dia=100 WHERE id=201");
      exec(db, "UPDATE game_character SET dia=5000 WHERE id=202");
      MailService mail = new MailService(db);
      Session seller = makeSession(201, 1L, "Seller");
      Session buyer = makeSession(202, 2L, "BuyerA");

      // 1) 0xCB21 卖家满钱包钻石转信领取：托管归零、角色 DIA 账本增量等于实表增量
      Map<String, Object> regClaim = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(500).u32(24).toByteArray());
      long orderClaim = ((Number) regClaim.get("CashExchangeSerial")).longValue();
      exec(db, "UPDATE game_character SET dia=" + ((long) Integer.MAX_VALUE - 10L) + " WHERE id=201");
      Map<String, Object> buyClaim = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderClaim).u32(1000).u32(500).toByteArray());
      check(((Number) buyClaim.get("Result")).intValue() == 0, "0xCB21 满钱包钻石转信成交成功");
      long diaMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=500 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(diaMailId > 0L && accountDiaNet(db, "escrow:mail:201:" + diaMailId) == 500L,
          "领取前 escrow:mail 持有 +500 DIA");
      exec(db, "UPDATE game_character SET dia=100 WHERE id=201");
      long sellerDiaNetBefore = accountDiaNet(db, "character:201");
      mail.claimDetailed(201L, diaMailId);
      check(wallet(db, 201)[1] == 600L, "领取 0xCB21 钻石邮件后实表 dia 增加 +500");
      check(accountDiaNet(db, "escrow:mail:201:" + diaMailId) == 0L,
          "领取 0xCB21 钻石邮件后 escrow:mail DIA 净额归零");
      check(accountDiaNet(db, "character:201") - sellerDiaNetBefore == 500L,
          "领取 0xCB21 钻石邮件后 character:201 DIA 账本增量等于 +500");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + diaMailId) == 1L,
          "领取 0xCB21 钻石邮件写入 ordinary-mail:claim 分录");

      // 已领取钻石邮件再次调用 bookedEscrow 必须因 hasOutboundSettlement 被拒绝
      try (Connection conn = db.open()) {
        MailService.Message claimedDiaMsg = new MailService.Message(
            diaMailId, "t", "c", 0L, 0, "", 0, true, true);
        boolean rejectedReplay = false;
        try {
          OrdinaryMailJournal.bookedEscrow(conn, 201L, claimedDiaMsg, 500L, List.of());
        } catch (SQLException expected) {
          rejectedReplay = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
        }
        check(rejectedReplay, "已领取 0xCB21 钻石邮件重放 bookedEscrow 被拒绝");
      }

      // 2) 0xCB21 未领钻石转信角色清理清算：托管归零并转入 system:orphan_escrow
      Map<String, Object> regLiq = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(300).u32(24).toByteArray());
      long orderLiq = ((Number) regLiq.get("CashExchangeSerial")).longValue();
      exec(db, "UPDATE game_character SET dia=" + ((long) Integer.MAX_VALUE - 10L) + " WHERE id=201");
      Map<String, Object> buyLiq = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderLiq).u32(1000).u32(300).toByteArray());
      check(((Number) buyLiq.get("Result")).intValue() == 0, "0xCB21 清算用例钻石转信成交成功");
      long liqMailId = queryLong(db,
          "SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id"
              + " WHERE m.owner=201 AND m.gold=0 AND c.dia=300 AND c.mail_kind='CASH_EXCHANGE'"
              + " ORDER BY m.id DESC LIMIT 1");
      check(liqMailId > 0L && accountDiaNet(db, "escrow:mail:201:" + liqMailId) == 300L,
          "清算前 escrow:mail 持有 +300 DIA");
      long orphanDiaBefore = accountDiaNet(db, "system:orphan_escrow");
      int liquidated = TradeModels.runImmediate(
          db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 201L));
      check(liquidated == 1, "清理 1 封未领 0xCB21 钻石邮件");
      check(accountDiaNet(db, "escrow:mail:201:" + liqMailId) == 0L,
          "清算后 escrow:mail DIA 净额归零");
      check(accountDiaNet(db, "system:orphan_escrow") - orphanDiaBefore == 300L,
          "清算后 system:orphan_escrow DIA 增加 +300");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal WHERE source_account=?",
          "escrow:mail:orphan:201:" + liqMailId) == 0L,
          "清算未写入错配的 escrow:mail:orphan 借方分录");

      // 3) 普通无托管系统 DIA 邮件仍可正常领取且不写多余分录
      exec(db, "UPDATE game_character SET dia=200 WHERE id=201");
      long journalBeforePlainDia = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
      long plainDiaMailId = TradeModels.runImmediate(db, conn -> MailService.deliverCurrencyMail(
          conn, 201L, "sys:reward:plain-dia-1", "系统点券奖励", "无托管点券奖励",
          0, 123L, 0L, "系统", "SYSTEM"));
      mail.claimDetailed(201L, plainDiaMailId);
      check(wallet(db, 201)[1] == 323L, "普通无托管系统 DIA 邮件正常入账 +123");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBeforePlainDia,
          "普通无托管系统 DIA 邮件不新增复式分录");

      // 4) 三元组防伪拦截：跨资产错配与自买自卖均拒绝并回滚实表与 claimed 状态
      assertForgedProofRejected(db, mail, 201L, "sys:forged:9e6c-gold", 400, 0L,
          0x9E6C, "auction:999", "GOLD", 400, "0x9E6C 写 GOLD 跨资产伪造被拦截");
      assertForgedProofRejected(db, mail, 201L, "sys:forged:cb21-gold", 400, 0L,
          0xCB21, "character:202", "GOLD", 400, "0xCB21 写 GOLD 跨资产伪造被拦截");
      assertForgedProofRejected(db, mail, 201L, "sys:forged:cb21-self", 0, 250L,
          0xCB21, "character:201", "DIA", 250, "0xCB21 自买自卖伪造被拦截");

      check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
          + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
          "DIA 托管与防伪用例结束后全库双录严格借贷配平");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void assertForgedProofRejected(
      Database db,
      MailService mail,
      long recipient,
      String sourceKey,
      int gold,
      long dia,
      int opcode,
      String sourceAccount,
      String asset,
      long amount,
      String label)
      throws Exception {
    long mailId = TradeModels.runImmediate(db, conn -> {
      long id = MailService.deliverCurrencyMail(
          conn, recipient, sourceKey, "Forged", "Forged proof", gold, dia, 0L, "系统", "SYSTEM");
      var ledger = new UnifiedGameLedgerRepository(conn, opcode, "forged:" + sourceKey + ":" + id);
      ledger.transfer(sourceAccount, "escrow:mail:" + recipient + ":" + id, asset, 0L, amount, 0L, amount);
      return id;
    });
    long[] walletBefore = wallet(db, (int) recipient);
    boolean rejected = false;
    try {
      mail.claimDetailed(recipient, mailId);
    } catch (SQLException expected) {
      rejected = "Invalid booked ordinary mail settlement".equals(expected.getMessage());
    }
    check(rejected, label);
    long[] walletAfter = wallet(db, (int) recipient);
    check(walletAfter[0] == walletBefore[0] && walletAfter[1] == walletBefore[1],
        label + "：实表钱包已回滚");
    check(queryLong(db, "SELECT claimed FROM track2_mail WHERE id=?", mailId) == 0L,
        label + "：track2_mail.claimed 已回滚为 0");
  }

  private static void verifyOnlineEnvelopeAndReplayProtection() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-g11-ce-replay-");
    Path dbPath = dir.resolve("ce-replay.db");
    Database db = new Database(dbPath.toString());
    EmbeddedChannel sellerCh = new EmbeddedChannel();
    EmbeddedChannel bobCh = new EmbeddedChannel();
    try {
      seedStockSchema(db);
      exec(db, "UPDATE game_character SET gold=10000, dia=500 WHERE id=201");
      exec(db, "UPDATE game_character SET gold=10000, dia=900 WHERE id=202");
      Session seller = makeOnlineSession(sellerCh, 201, 1L, "Seller");
      Session bob = makeOnlineSession(bobCh, 202, 2L, "Bob");

      // 1) 0xBB33 register with online envelope + replay rejection + incrementing seq pass
      byte[] regPayload = new PacketWriter().u32(1000).u32(100).u32(24).toByteArray();
      byte[] regSeq1 = wrapNativeEnvelope(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regPayload, 1);
      Map<String, Object> regOk = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regSeq1);
      long order1 = ((Number) regOk.get("CashExchangeSerial")).longValue();
      check(((Number) regOk.get("Result")).intValue() == 0 && order1 > 0L,
          "online 0xBB33 register seq=1 succeeds");
      check(wallet(db, 201)[0] == 9000L, "online 0xBB33 seq=1 escrows 1000 gold");

      // Replay identical 0xBB33 packet (seq=1) must be rejected with zero gold deducted and no 2nd order
      Map<String, Object> regReplay = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regSeq1);
      check(((Number) regReplay.get("Result")).intValue() != 0,
          "replayed online 0xBB33 seq=1 rejected");
      check(wallet(db, 201)[0] == 9000L, "replayed 0xBB33 deducts 0 extra gold");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cash_exchange_order") == 1L,
          "replayed 0xBB33 creates 0 extra orders");

      // 2) PROBE 4: 0xCB21 partial buy seq=7 succeeds once, replay seq=7 rejected, seq=8 succeeds
      byte[] buyPayload = new PacketWriter().u64(order1).u32(200).u32(20).toByteArray();
      byte[] buySeq7 = wrapNativeEnvelope(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyPayload, 7);
      Map<String, Object> buy1 = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buySeq7);
      check(((Number) buy1.get("Result")).intValue() == 0,
          "PROBE4 online 0xCB21 partial buy seq=7 succeeds");
      check(wallet(db, 202)[0] == 10200L && wallet(db, 202)[1] == 880L,
          "PROBE4 Bob wallet updated once (gold=10200, dia=880)");
      check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", order1) == 800L,
          "PROBE4 remaining_gold=800 after 1st partial buy");
      long journalAfterBuy1 = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");

      // Replay exact seq=7 partial buy packet -> must return non-0 and leave Bob DIA & remaining_gold intact
      Map<String, Object> buyReplay = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buySeq7);
      check(((Number) buyReplay.get("Result")).intValue() != 0,
          "PROBE4 replayed online 0xCB21 seq=7 rejected");
      check(wallet(db, 202)[0] == 10200L && wallet(db, 202)[1] == 880L,
          "PROBE4 replayed 0xCB21 leaves Bob DIA at 880 and gold at 10200");
      check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", order1) == 800L,
          "PROBE4 replayed 0xCB21 leaves remaining_gold at 800");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalAfterBuy1,
          "PROBE4 replayed 0xCB21 writes 0 ledger rows");

      // Incrementing seq=8 partial buy succeeds normally
      byte[] buySeq8 = wrapNativeEnvelope(P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buyPayload, 8);
      Map<String, Object> buy2 = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD, buySeq8);
      check(((Number) buy2.get("Result")).intValue() == 0,
          "online 0xCB21 partial buy with incremented seq=8 succeeds");
      check(wallet(db, 202)[0] == 10400L && wallet(db, 202)[1] == 860L,
          "incremented seq=8 updates Bob wallet (gold=10400, dia=860)");
      check(queryLong(db, "SELECT remaining_gold FROM p12_cash_exchange_meta WHERE order_id=?", order1) == 600L,
          "incremented seq=8 reduces remaining_gold to 600");

      // 3) Incrementing 0xBB33 seq=2 succeeds, and 0x057A unregister seq=3 succeeds once & rejects replay
      byte[] reg2Payload = new PacketWriter().u32(500).u32(50).u32(24).toByteArray();
      byte[] regSeq2 = wrapNativeEnvelope(P12EconomyService.OP_CASH_EXCHANGE_REGISTER, reg2Payload, 2);
      Map<String, Object> reg2Ok = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER, regSeq2);
      long order2 = ((Number) reg2Ok.get("CashExchangeSerial")).longValue();
      check(((Number) reg2Ok.get("Result")).intValue() == 0 && order2 > 0L,
          "online 0xBB33 register with incremented seq=2 succeeds");
      check(wallet(db, 201)[0] == 8500L, "online 0xBB33 seq=2 escrows 500 gold");

      byte[] unregPayload = new PacketWriter().u64(order2).toByteArray();
      byte[] unregSeq3 = wrapNativeEnvelope(P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, unregPayload, 3);
      Map<String, Object> unregOk = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, unregSeq3);
      check(((Number) unregOk.get("Result")).intValue() == 0,
          "online 0x057A unregister seq=3 succeeds");
      check(wallet(db, 201)[0] == 9000L, "online 0x057A seq=3 refunds 500 gold");

      Map<String, Object> unregReplay =
          dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER, unregSeq3);
      check(((Number) unregReplay.get("Result")).intValue() != 0,
          "replayed online 0x057A seq=3 rejected");
      check(wallet(db, 201)[0] == 9000L, "replayed 0x057A leaves seller gold unchanged");
      assertLedgerBalanced(db, "double-entry journal balanced after online replay protection checks");
    } finally {
      sellerCh.finishAndReleaseAll();
      bobCh.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    Path dir = Files.createTempDirectory("jfzr-loop-g11-ce-");
    Path dbPath = dir.resolve("g11-ce.db");
    Database db = new Database(dbPath.toString());
    try {
      seedStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyMultiPartialFillsToCompletion(db, dao);
      verifyPartialThenCancelAndExpirySafety(db, dao);
      verifyFallbackUnregisterRejectsMissingOrder();
      verifyListDateBoundsAndClamping();
      verifyUnregisterOverflowFallsBackToMail();
      verifySoftDeletedSellerForfeitAndBuyRejection();
      verifyExpiredFullBuyDirectTxRejection();
      verifySellerDiaOverflowBuyFallsBackToMail();
      verifyExpiryMailEscrowSettlement();
      verifyDiaMailEscrowSettlementAndAntiForgery();
      verifyOnlineEnvelopeAndReplayProtection();
      System.out.printf("{\"loopG11CashExchangeClosureAssertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
