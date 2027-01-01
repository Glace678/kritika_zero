// 【模块职责】回归验证 L092 一口价事务外审计 100% 落盘与满包 0x3356 一口价零未捕获异常、零资产损坏。
// 【上游入口与下游输出】在隔离临时 SQLite 上覆盖 Phase9GameplayRouter、Phase9Auction、AuctionEscrow 与 L092_BuyoutAuditAndFullBagGuard。
// 【线程模型与不变量】每个用例独占临时库并在 finally 清理系统属性；断言事务回滚后审计持久留存且满包拒单不扣金币、不改拍品状态。
// 【安全修改指南】以 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 运行。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.P12MarketAudit.AbnormalPriceBlockedException;
import org.jfzr.feature.P12MarketAudit.SameAccountTradeException;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.AuditPersistResult;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.BuyoutFullBagException;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.BuyoutGuardResult;
import org.jfzr.util.SlotKey;

public final class L092_AuctionSniperBotWarfareTest_PR1259 {
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long BASE_EPOCH_SEC = 1_800_000_000L;
  private static int assertions;

  private L092_AuctionSniperBotWarfareTest_PR1259() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l092-auction-warfare-");
    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    try {
      testSameAccountWashInTxAuditPersisted(tmpDir);
      testHardBlockAbnormalPriceInTxAuditPersisted(tmpDir);
      testFullBag0x3356BuyoutZeroUncaughtAndZeroAssetCorruption(tmpDir);
      testFullBagMailFallbackParityWithExecuteCancel(tmpDir);
      testOutOfTxAuditNeverOverridesOriginalRejection(tmpDir);
      System.out.printf("PASS L092_AuctionSniperBotWarfareTest assertions=%d%n", assertions);
    } finally {
      restoreProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
    }
  }

  private static void testSameAccountWashInTxAuditPersisted(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("l092-same-account.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      insertEquip(db, 101L, 0, 81001L, "Equip_Blade_01");
      var listing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5_000L, 1_000L, 1, BASE_EPOCH_SEC);
      long displayedOid = -(FULL_LISTING_OFFSET + listing.listingId());

      long aliceMainGold0 = goldOf(db, 101L);
      long aliceAltGold0 = goldOf(db, 102L);

      // 1) Trunk wire 0x3356: rejected (status=1) and SAME_ACCOUNT_BLOCK audit persisted on rollback
      Phase9Endgame altGame = new EndgameFactory(db, tmpDir).forChar(102L);
      Packet reply =
          Phase9GameplayRouter.dispatch(altGame, wire0x3356(displayedOid, 1), null, 102, 1L);
      check(reply != null && replyStatus(reply) == 1L, "wire 0x3356 same-account returns status=1");
      check(
          queryLong(db, "SELECT count(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'")
              >= 1L,
          "trunk wire 0x3356 persists SAME_ACCOUNT_BLOCK audit row on rollback");
      long auditRowsBeforeGuard =
          queryLong(
              db,
              "SELECT count(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                  + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101"
                  + " AND buyer_id=102 AND blocked=1",
              listing.listingId());

      // 2) Guarded in-tx execution (conn.getAutoCommit() == false) + out-of-tx audit补记
      BuyoutGuardResult guarded =
          L092_BuyoutAuditAndFullBagGuard.executeBuyoutWithFullBagGuard(
              db,
              102L,
              listing.listingId(),
              () ->
                  runNonAutoCommitTx(
                      db,
                      conn -> {
                        check(!conn.getAutoCommit(), "SQLite write tx must have autoCommit=false");
                        P12MarketAudit.logSameAccountBlocked(
                            conn, "AUCTION_BUYOUT", 101L, 102L, listing.listingId());
                        throw new SameAccountTradeException(
                            "AUCTION_BUYOUT", listing.listingId(), 101L, 102L);
                      }));
      check(!guarded.succeeded() && guarded.status() == 1, "guarded same-account buyout rejected");
      check(
          L092_BuyoutAuditAndFullBagGuard.ERR_SAME_ACCOUNT_BLOCK.equals(guarded.errorCode()),
          "structured SAME_ACCOUNT_BLOCK errorCode");
      check(guarded.auditPersisted(), "out-of-tx audit persisted flag must be true");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=102 AND blocked=1",
                  listing.listingId())
              == auditRowsBeforeGuard + 1L,
          "SAME_ACCOUNT_BLOCK audit row 100% persisted after tx rollback");
      check(goldOf(db, 101L) == aliceMainGold0 && goldOf(db, 102L) == aliceAltGold0,
          "zero gold movement after same-account wash rejection");
      check("ACTIVE".equals(Phase9Auction.getListing(db, listing.listingId()).status()),
          "listing stays ACTIVE after same-account wash rejection");

      // 3) AuctionEscrow.settle in-tx SAME_ACCOUNT_WASH + router hook recordRejectedAuditOutOfTx
      long matRowId = insertMaterial(db, 101L, 0, 82001L, 3);
      TradeModels.runImmediate(
          db,
          conn -> {
            AuctionEscrow.register(conn, 101L, matRowId, 2, 500L, BASE_EPOCH_SEC + 86400L);
            return null;
          });
      long oid = queryLong(db, "SELECT oid FROM p9_trades");
      Throwable escrowBlocked = null;
      try {
        TradeModels.runImmediate(
            db, conn -> AuctionEscrow.settle(conn, 102L, oid, 2, BASE_EPOCH_SEC + 10L, false));
      } catch (IllegalArgumentException caught) {
        escrowBlocked = caught;
      }
      check(escrowBlocked instanceof SameAccountTradeException, "AuctionEscrow blocks same-account");
      AuditPersistResult escrowAudit =
          L092_BuyoutAuditAndFullBagGuard.recordRejectedAuditOutOfTx(db, escrowBlocked);
      check(escrowAudit.persisted(), "AuctionEscrow out-of-tx audit persisted");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
                      + " AND channel='AUCTION_ESCROW' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=102 AND blocked=1",
                  oid)
              == 1L,
          "AUCTION_ESCROW SAME_ACCOUNT_BLOCK audit row 100% persisted");
    }
  }

  private static void testHardBlockAbnormalPriceInTxAuditPersisted(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("l092-hard-block.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "5.0");

      // Establish reference unit price = 1000 via normal deal
      insertEquip(db, 101L, 0, 83001L, "Equip_Blade_01");
      var normalListing =
          Phase9Auction.listItem(db, 101L, 0, 0, 1, 1_000L, 500L, 1, BASE_EPOCH_SEC);
      Phase9Auction.buyout(db, 201L, normalListing.listingId(), BASE_EPOCH_SEC + 5L);

      // List 10x overpriced item (10000 vs ref 1000 -> ratio 10.0 >= 5.0 hard block)
      insertEquip(db, 101L, 1, 83002L, "Equip_Blade_01");
      var abnormalListing =
          Phase9Auction.listItem(db, 101L, 0, 1, 1, 10_000L, 1_000L, 1, BASE_EPOCH_SEC + 10L);
      long bobGold0 = goldOf(db, 201L);

      BuyoutGuardResult guarded =
          L092_BuyoutAuditAndFullBagGuard.executeBuyoutWithFullBagGuard(
              db,
              201L,
              abnormalListing.listingId(),
              () ->
                  runNonAutoCommitTx(
                      db,
                      conn -> {
                        check(!conn.getAutoCommit(), "SQLite write tx must have autoCommit=false");
                        P12MarketAudit.auditAuctionDealPrice(
                            conn,
                            "AUCTION_BUYOUT",
                            abnormalListing.listingId(),
                            101L,
                            201L,
                            "Equip_Blade_01",
                            10_000L,
                            1,
                            BASE_EPOCH_SEC + 20L,
                            true);
                        return null;
                      }));
      check(!guarded.succeeded() && guarded.status() == 1, "HARD_BLOCK buyout rejected");
      check(
          L092_BuyoutAuditAndFullBagGuard.ERR_ABNORMAL_PRICE_BLOCK.equals(guarded.errorCode()),
          "structured ABNORMAL_PRICE_BLOCK errorCode");
      check(guarded.auditPersisted(), "HARD_BLOCK out-of-tx audit persisted flag must be true");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
                      + " AND channel='AUCTION_BUYOUT' AND ref_id=? AND seller_id=101"
                      + " AND buyer_id=201 AND item_id='Equip_Blade_01'"
                      + " AND unit_price=10000 AND reference_price=1000 AND blocked=1",
                  abnormalListing.listingId())
              == 1L,
          "HARD_BLOCK ABNORMAL_PRICE audit row 100% persisted after tx rollback");
      check(goldOf(db, 201L) == bobGold0, "buyer gold untouched after HARD_BLOCK");
      check("ACTIVE".equals(Phase9Auction.getListing(db, abnormalListing.listingId()).status()),
          "listing stays ACTIVE after HARD_BLOCK");
    }
  }

  private static void testFullBag0x3356BuyoutZeroUncaughtAndZeroAssetCorruption(Path tmpDir)
      throws Exception {
    Path dbPath = tmpDir.resolve("l092-full-bag.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);

      insertEquip(db, 101L, 0, 84001L, "Equip_Blade_01");
      var listing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5_000L, 1_000L, 1, BASE_EPOCH_SEC);
      long displayedOid = -(FULL_LISTING_OFFSET + listing.listingId());

      // Fill buyer Bob's equipment tab (tab=0) to 100% capacity
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertEquip(db, 201L, slot, 85000L + slot, "Equip_Blade_01");
      }

      long aliceGold0 = goldOf(db, 101L);
      long bobGold0 = goldOf(db, 201L);

      // 1) Baseline reproduction: unwired 0x3356 leaks checked RewardInventory.Full
      Phase9Endgame bobGame = new EndgameFactory(db, tmpDir).forChar(201L);
      boolean baselineLeakedFull = false;
      try {
        Phase9GameplayRouter.dispatch(bobGame, wire0x3356(displayedOid, 1), null, 201, 2L);
      } catch (RewardInventory.Full leaked) {
        baselineLeakedFull = true;
      }
      check(baselineLeakedFull, "baseline unwired 0x3356 leaks uncaught RewardInventory.Full");
      check(goldOf(db, 101L) == aliceGold0 && goldOf(db, 201L) == bobGold0,
          "baseline rollback keeps gold intact");
      check("ACTIVE".equals(Phase9Auction.getListing(db, listing.listingId()).status()),
          "baseline rollback keeps listing ACTIVE");

      // 2) Guarded buyout wrapper: zero uncaught exception, structured full-bag error code
      BuyoutGuardResult guarded =
          L092_BuyoutAuditAndFullBagGuard.executeBuyoutWithFullBagGuard(
              db, 201L, listing.listingId(), BASE_EPOCH_SEC + 10L);
      check(!guarded.succeeded() && guarded.status() == 1, "guarded full-bag buyout returns status=1");
      check(
          L092_BuyoutAuditAndFullBagGuard.ERR_BUYOUT_FULL_BAG.equals(guarded.errorCode()),
          "guarded full-bag buyout returns INVENTORY_SLOTCOUNT_DEFICIENCY");
      check(guarded.settlement() == null, "guarded full-bag buyout produces no settlement");
      check(goldOf(db, 101L) == aliceGold0 && goldOf(db, 201L) == bobGold0,
          "guarded full-bag buyout leaves buyer and seller gold untouched");
      check("ACTIVE".equals(Phase9Auction.getListing(db, listing.listingId()).status()),
          "guarded full-bag buyout keeps listing ACTIVE");

      // 3) 1-line hook insertBuyoutItemOrRejectFullBag: converts RewardInventory.Full to
      //    unchecked BuyoutFullBagException (IllegalArgumentException) with full tx rollback
      EscrowedItemSpec spec =
          new EscrowedItemSpec(
              84001L, 84001L, "Equip_Blade_01", 10L, "RARE", 100.0, 1, 0, null, 0, 0);
      Throwable hookRejected = null;
      try {
        TradeModels.runImmediate(
            db,
            conn -> {
              TradeModels.adjustCharacterCurrency(conn, 201L, "gold", -5_000L);
              L092_BuyoutAuditAndFullBagGuard.insertBuyoutItemOrRejectFullBag(
                  conn, 201L, listing.listingId(), spec);
              return null;
            });
      } catch (IllegalArgumentException caught) {
        hookRejected = caught;
      }
      check(
          hookRejected instanceof BuyoutFullBagException,
          "1-line hook converts RewardInventory.Full to BuyoutFullBagException (IllegalArgumentException)");
      check(goldOf(db, 201L) == bobGold0, "1-line hook rolls back buyer gold deduction cleanly");
      check("ACTIVE".equals(Phase9Auction.getListing(db, listing.listingId()).status()),
          "1-line hook preserves listing ACTIVE state");
    }
  }

  private static void testFullBagMailFallbackParityWithExecuteCancel(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("l092-full-bag-mail.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertEquip(db, 201L, slot, 86000L + slot, "Equip_Blade_01");
      }
      EscrowedItemSpec spec =
          new EscrowedItemSpec(
              87001L, 87001L, "Equip_Blade_01", 10L, "RARE", 100.0, 1, 0, null, 0, 0);
      boolean deliveredByMail =
          TradeModels.runImmediate(
              db,
              conn ->
                  L092_BuyoutAuditAndFullBagGuard.insertBuyoutItemOrMailFallback(
                      conn, 201L, 999L, spec));
      check(deliveredByMail, "mail fallback returns true when buyer bag is full");
      check(
          queryLong(
                  db,
                  "SELECT count(*) FROM mail_attachments WHERE item_uid=87001 AND state='HELD'")
              == 1L,
          "mail fallback attaches escrowed item cleanly");
    }
  }

  private static void testOutOfTxAuditNeverOverridesOriginalRejection(Path tmpDir) throws Exception {
    SameAccountTradeException original =
        new SameAccountTradeException("AUCTION_BUYOUT", 777L, 101L, 102L);
    AuditPersistResult nullDbResult =
        L092_BuyoutAuditAndFullBagGuard.recordRejectedAuditOutOfTx(null, original);
    check(!nullDbResult.persisted(), "null db returns persisted=false without throwing");

    AuditPersistResult nonAuditResult =
        L092_BuyoutAuditAndFullBagGuard.recordRejectedAuditOutOfTx(
            null, new IllegalArgumentException("ordinary error"));
    check(!nonAuditResult.persisted() && nonAuditResult.attempts() == 0,
        "non-audit exception is a clean no-op");

    Path brokenDbPath = tmpDir.resolve("l092-broken-audit.db");
    try (Database brokenDb =
        new Database(brokenDbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(brokenDb, "CREATE TABLE p12_market_audit_log(incompatible_col TEXT)");
      AuditPersistResult failResult =
          L092_BuyoutAuditAndFullBagGuard.recordRejectedAuditOutOfTx(brokenDb, original);
      check(!failResult.persisted(), "broken audit schema fails safely without throwing");
      check(failResult.attempts() == 1, "non-busy schema error does not spin retries");
    }
  }

  private static Packet wire0x3356(long oid, int quantity) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == 0x3356)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(oid, quantity)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(0x3356);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(0x3356, body);
  }

  private static long replyStatus(Packet reply) {
    return new PacketReader(reply.body()).u32();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
        + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
    exec(db, "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
        + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
        + " durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
        + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + " option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
        + " InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60,"
        + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99,"
        + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db, "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "CREATE TABLE p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL, item TEXT NOT NULL, qty INTEGER NOT NULL,"
        + " price INTEGER NOT NULL, expires INTEGER NOT NULL)");
    exec(db, "INSERT INTO account VALUES(1,'AccAlice',5000,0),(2,'AccBob',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'AliceMain',100000,5000,60,NULL,'now'),"
        + "(102,1,'AliceAlt',100000,5000,60,NULL,'now'),"
        + "(201,2,'BobMain',100000,5000,60,NULL,'now')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    Phase9Endgame.install(db);
    TradeModels.runImmediate(
        db,
        conn -> {
          P12MarketAudit.ensureAuditSchema(conn);
          return null;
        });
  }

  private static void insertEquip(Database db, long charId, int slot, long uid, String itemId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
                    + " VALUES(?,?,?,?,?, ?,10,'RARE',100.0,1,0,0)")) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setString(6, itemId);
      ps.executeUpdate();
    }
  }

  private static long insertMaterial(Database db, long charId, int slot, long uid, int qty)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
                    + " VALUES(?,?,?,?,?, 'Material_Ore_01',13,'LOW',100.0,?,0,3) RETURNING id")) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      ps.setInt(6, qty);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long goldOf(Database db, long charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=?", charId);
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

  private static <T> T runNonAutoCommitTx(Database db, TradeModels.SqlWork<T> work)
      throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        T result = work.run(conn);
        conn.commit();
        return result;
      } catch (Exception failure) {
        conn.rollback();
        throw failure;
      }
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L092_AuctionSniperBotWarfareTest failed: " + label);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private record EndgameFactory(Database db, Path root) {
    Phase9Endgame forChar(long charId) {
      Clock fixed = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC + 5L), ZoneOffset.UTC);
      return new Phase9Endgame(db, charId, root.toString(), fixed);
    }
  }
}
