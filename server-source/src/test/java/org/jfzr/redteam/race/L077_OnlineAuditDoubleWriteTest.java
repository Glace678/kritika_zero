// 【职责】通过真实 Phase9GameplayRouter 复现基线 0x3356 买断硬拦截双写审计，并验证 L077_OnlineAuditDedupGuard 在三渠道及异常包装下精确落库 1 条。
// 【上下游】驱动 Phase9GameplayRouter、Phase9Auction、AuctionEscrow、WriteTxn 与 L077_OnlineAuditDedupGuard，在隔离临时 SQLite 上校验。
// 【线程与不变量】单线程独占临时库与系统属性恢复，不修改存量代码，结束时释放 GameContext 与 NpcClassifier 绑定。
// 【验证入口】以 LC_ALL=C.UTF-8 java -ea org.jfzr.redteam.race.L077_OnlineAuditDoubleWriteTest 运行。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L077_OnlineAuditDedupGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L077_OnlineAuditDoubleWriteTest {
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final int OP_BUY_PRODUCT = 0x3356;
  private static final String LEGACY_FALLBACK_PROP = "jfzr.ledger.legacyFallback";
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  private L077_OnlineAuditDoubleWriteTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l077-online-audit-double-write-");
    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    String prevLegacy = System.getProperty(LEGACY_FALLBACK_PROP);
    try {
      check(L077_OnlineAuditDedupGuard.selfTest(), "guard selfTest passes");
      testBaselineRouterDoubleWrite(tempDir);
      testGuardedAllChannelsAndWrapping(tempDir);
      System.out.println("L077_OnlineAuditDoubleWriteTest PASSED (" + assertions + " assertions)");
    } finally {
      restoreProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      restoreProperty(LEGACY_FALLBACK_PROP, prevLegacy);
      NpcClassifier.bindDatabase(null);
      deleteTempDir(tempDir);
    }
  }

  private static void testBaselineRouterDoubleWrite(Path root) throws Exception {
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    Path dbPath = root.resolve("baseline-router.db");
    ServerConfig cfg = buildConfig(root, dbPath, solo);
    try (Database db = new Database(dbPath.toString(), solo)) {
      seedSchema(db);
      var ctor = GameContext.class.getDeclaredConstructor(
          ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(
          cfg, db, WaveSpawner.prepareResourceRoot(root.toString()))) {
        Session aliceAlt = createTownSession(ctx, "s-alice-alt", "AccAlice", 102, 1002);
        Session bobMain = createTownSession(ctx, "s-bob", "AccBob", 201, 2001);
        long nowSec = System.currentTimeMillis() / 1000L;

        verifyBaselineBuyoutAndEscrowSameAccount(db, ctx, aliceAlt, nowSec);
        verifyBaselineAbnormalPriceDoubleWrite(db, ctx, bobMain, nowSec);
        verifyBaselineLegacyRouterBehavior(db, ctx, aliceAlt, bobMain, nowSec);
      } finally {
        NpcClassifier.bindDatabase(null);
      }
    }
  }

  private static void verifyBaselineBuyoutAndEscrowSameAccount(
      Database db, GameContext ctx, Session aliceAlt, long nowSec) throws Exception {
    var equipListing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5000L, 1000L, 1, nowSec);
    long equipOid = -FULL_LISTING_OFFSET - equipListing.listingId();
    long goldBefore = readGold(db, 102L);
    check(Phase9GameplayRouter.handle(ctx, aliceAlt, buyPacket(equipOid, 1)),
        "router accepts 0x3356 AUCTION_BUYOUT");
    check(readGold(db, 102L) == goldBefore, "baseline buyout rollback preserves buyer gold");
    check("ACTIVE".equals(Phase9Auction.getListing(db, equipListing.listingId()).status()),
        "baseline buyout rollback keeps listing ACTIVE");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_BUYOUT", equipListing.listingId()) == 2L,
        "baseline AUCTION_BUYOUT same-account reproduces auditRowCount=2");

    long matRow = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7201");
    long escrowOid;
    try (Connection conn = db.open()) {
      AuctionEscrow.register(conn, 101L, matRow, 5, 200L, nowSec + 3600L);
      escrowOid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
    }
    check(Phase9GameplayRouter.handle(ctx, aliceAlt, buyPacket(-escrowOid, 2)),
        "router accepts 0x3356 AUCTION_ESCROW");
    check(readGold(db, 102L) == goldBefore, "baseline escrow rollback preserves buyer gold");
    check(queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", escrowOid) == 5L,
        "baseline escrow rollback preserves qty=5");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_ESCROW", escrowOid) == 2L,
        "baseline AUCTION_ESCROW same-account reproduces auditRowCount=2");
  }

  private static void verifyBaselineAbnormalPriceDoubleWrite(
      Database db, GameContext ctx, Session bobMain, long nowSec) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      P12MarketAudit.auditAuctionDealPrice(
          conn, "AUCTION_BUYOUT", 1L, 101L, 201L, "Equip_Cold_01", 1000L, 1, nowSec, false);
      P12MarketAudit.auditAuctionDealPrice(
          conn, "AUCTION_ESCROW", 2L, 101L, 201L, "Material_Ore_01", 200L, 1, nowSec, false);
      return null;
    });
    var extremeEquip = Phase9Auction.listItem(db, 101L, 0, 1, 1, 100_000L, 100L, 1, nowSec);
    long matRow2 = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7202");
    long extremeEscrowOid;
    try (Connection conn = db.open()) {
      AuctionEscrow.register(conn, 101L, matRow2, 5, 20_000L, nowSec + 3600L);
      extremeEscrowOid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
    }
    long bobGold = readGold(db, 201L);
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try {
      check(Phase9GameplayRouter.handle(ctx, bobMain,
          buyPacket(-FULL_LISTING_OFFSET - extremeEquip.listingId(), 1)),
          "router accepts 0x3356 abnormal AUCTION_BUYOUT");
      check(readGold(db, 201L) == bobGold, "baseline abnormal buyout preserves bob gold");
      check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_BUYOUT", extremeEquip.listingId()) == 2L,
          "baseline AUCTION_BUYOUT abnormal price reproduces auditRowCount=2");

      check(Phase9GameplayRouter.handle(ctx, bobMain, buyPacket(-extremeEscrowOid, 1)),
          "router accepts 0x3356 abnormal AUCTION_ESCROW");
      check(readGold(db, 201L) == bobGold, "baseline abnormal escrow preserves bob gold");
      check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_ESCROW", extremeEscrowOid) == 2L,
          "baseline AUCTION_ESCROW abnormal price reproduces auditRowCount=2");
    } finally {
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void verifyBaselineLegacyRouterBehavior(
      Database db, GameContext ctx, Session aliceAlt, Session bobMain, long nowSec) throws Exception {
    exec(db, "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES"
        + "(9001,101,'Material_Ore_01',5,20000," + (nowSec + 3600L) + ")");
    System.setProperty(LEGACY_FALLBACK_PROP, "true");
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try {
      check(Phase9GameplayRouter.handle(ctx, aliceAlt, buyPacket(-9001L, 1)),
          "router accepts 0x3356 legacy same-account");
      check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_LEGACY_BUY", 9001L) == 1L
              && countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_LEGACY", 9001L) == 0L,
          "baseline settleLegacyBuy:L158-161 hits dead-branch bypass (AUCTION_LEGACY_BUY)");

      long bobGold = readGold(db, 201L);
      check(Phase9GameplayRouter.handle(ctx, bobMain, buyPacket(-9001L, 1)),
          "router accepts 0x3356 legacy abnormal price");
      check(readGold(db, 201L) == bobGold, "baseline legacy abnormal rollback preserves bob gold");
      check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=9001") == 5L,
          "baseline legacy abnormal rollback preserves qty=5");
      check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_LEGACY", 9001L) == 2L,
          "baseline AUCTION_LEGACY abnormal price reproduces auditRowCount=2");
    } finally {
      System.clearProperty(LEGACY_FALLBACK_PROP);
      System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    }
  }

  private static void testGuardedAllChannelsAndWrapping(Path root) throws Exception {
    Path dbPath = root.resolve("guarded-dedup.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSchema(db);
      long nowSec = 10_000L;
      TradeModels.runImmediate(db, conn -> {
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_BUYOUT", 1L, 101L, 201L, "Equip_Cold_01", 1000L, 1, nowSec, false);
        P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_ESCROW", 2L, 101L, 201L, "Material_Ore_01", 200L, 1, nowSec, false);
        return null;
      });
      System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
      try {
        verifyGuardedBuyoutChannel(db, nowSec);
        verifyGuardedEscrowChannel(db, nowSec);
        verifyGuardedLegacyChannel(db, nowSec);
        verifyGuardedBusinessRejectionUnwrap(db, nowSec);
      } finally {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      }
    }
  }

  private static void verifyGuardedBuyoutChannel(Database db, long nowSec) throws Exception {
    var sameListing = Phase9Auction.listItem(db, 101L, 0, 0, 1, 5000L, 1000L, 1, nowSec);
    long altGold = readGold(db, 102L);
    expectThrows(
        P12MarketAudit.SameAccountTradeException.class,
        () -> runGuardedWriteTxn(db, nowSec,
            conn -> invokeExecuteBuyout(conn, 102L, sameListing.listingId(), nowSec)),
        "guarded AUCTION_BUYOUT same-account throws");
    check(readGold(db, 102L) == altGold && "ACTIVE".equals(Phase9Auction.getListing(db, sameListing.listingId()).status()),
        "guarded AUCTION_BUYOUT same-account rolls back cleanly");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_BUYOUT", sameListing.listingId()) == 1L,
        "guarded AUCTION_BUYOUT same-account writes exactly 1 blocked=1 row");

    var highListing = Phase9Auction.listItem(db, 101L, 0, 1, 1, 100_000L, 100L, 1, nowSec);
    long bobGold = readGold(db, 201L);
    expectThrows(
        P12MarketAudit.AbnormalPriceBlockedException.class,
        () -> runGuardedWriteTxn(db, nowSec,
            conn -> invokeExecuteBuyout(conn, 201L, highListing.listingId(), nowSec)),
        "guarded AUCTION_BUYOUT abnormal price throws");
    check(readGold(db, 201L) == bobGold && "ACTIVE".equals(Phase9Auction.getListing(db, highListing.listingId()).status()),
        "guarded AUCTION_BUYOUT abnormal price rolls back cleanly");
    check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_BUYOUT", highListing.listingId()) == 1L,
        "guarded AUCTION_BUYOUT abnormal price writes exactly 1 blocked=1 row");
  }

  private static void invokeExecuteBuyout(Connection conn, long buyerId, long listingId, long nowSec)
      throws Exception {
    var m = Phase9Auction.class.getDeclaredMethod(
        "executeBuyout", Connection.class, long.class, long.class, long.class);
    m.setAccessible(true);
    try {
      m.invoke(null, conn, buyerId, listingId, nowSec);
    } catch (java.lang.reflect.InvocationTargetException ite) {
      Throwable cause = ite.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      throw new RuntimeException(cause);
    }
  }

  private static void verifyGuardedEscrowChannel(Database db, long nowSec) throws Exception {
    long matRow = queryLong(db, "SELECT id FROM character_inventory WHERE character_id=101 AND item_serial=7201");
    long escrowOid;
    try (Connection conn = db.open()) {
      AuctionEscrow.register(conn, 101L, matRow, 5, 20_000L, nowSec + 3600L);
      escrowOid = queryLong(db, "SELECT oid FROM p9_trades WHERE owner=101 ORDER BY oid DESC LIMIT 1");
    }
    long altGold = readGold(db, 102L);
    expectThrows(
        P12MarketAudit.SameAccountTradeException.class,
        () -> runGuardedWriteTxn(db, nowSec, conn -> AuctionEscrow.settle(conn, 102L, escrowOid, 1, nowSec, false)),
        "guarded AUCTION_ESCROW same-account throws");
    check(readGold(db, 102L) == altGold && queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", escrowOid) == 5L,
        "guarded AUCTION_ESCROW same-account rolls back cleanly");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_ESCROW", escrowOid) == 1L,
        "guarded AUCTION_ESCROW same-account writes exactly 1 blocked=1 row");

    long bobGold = readGold(db, 201L);
    expectThrows(
        P12MarketAudit.AbnormalPriceBlockedException.class,
        () -> runGuardedWriteTxn(db, nowSec, conn -> AuctionEscrow.settle(conn, 201L, escrowOid, 1, nowSec, false)),
        "guarded AUCTION_ESCROW abnormal price throws");
    check(readGold(db, 201L) == bobGold && queryLong(db, "SELECT qty FROM economy_auction_escrow WHERE oid=?", escrowOid) == 5L,
        "guarded AUCTION_ESCROW abnormal price rolls back cleanly");
    check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_ESCROW", escrowOid) == 1L,
        "guarded AUCTION_ESCROW abnormal price writes exactly 1 blocked=1 row");
  }

  private static void verifyGuardedLegacyChannel(Database db, long nowSec) throws Exception {
    exec(db, "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES(9101,101,'Material_Ore_01',5,20000,"
        + (nowSec + 3600L) + ")");
    expectThrows(
        P12MarketAudit.SameAccountTradeException.class,
        () -> runGuardedWriteTxn(db, nowSec, conn -> {
          if (P12MarketAudit.isSameAccount(conn, 101L, 102L)) {
            P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_LEGACY", 101L, 102L, 9101L);
            throw new P12MarketAudit.SameAccountTradeException("AUCTION_LEGACY", 9101L, 101L, 102L);
          }
        }),
        "guarded AUCTION_LEGACY same-account throws");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_LEGACY", 9101L) == 1L,
        "guarded AUCTION_LEGACY same-account writes exactly 1 blocked=1 row");

    expectThrows(
        P12MarketAudit.AbnormalPriceBlockedException.class,
        () -> runGuardedWriteTxn(db, nowSec, conn -> P12MarketAudit.auditAuctionDealPrice(
            conn, "AUCTION_LEGACY", 9101L, 101L, 201L, "Material_Ore_01", 20_000L, 1, nowSec, true)),
        "guarded AUCTION_LEGACY abnormal price throws");
    check(queryLong(db, "SELECT qty FROM p9_trades WHERE oid=9101") == 5L,
        "guarded AUCTION_LEGACY abnormal price preserves qty=5");
    check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_LEGACY", 9101L) == 1L,
        "guarded AUCTION_LEGACY abnormal price writes exactly 1 blocked=1 row");
  }

  private static void verifyGuardedBusinessRejectionUnwrap(Database db, long nowSec) throws Exception {
    var sameRoot = new P12MarketAudit.SameAccountTradeException("AUCTION_ESCROW", 8801L, 101L, 102L);
    var bizSame = new BusinessRejectionException("wrapped same-account");
    bizSame.initCause(sameRoot);
    expectThrows(
        IllegalArgumentException.class,
        () -> L077_OnlineAuditDedupGuard.executeWithDedupAudit(db, () -> {
          try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
            L077_OnlineAuditDedupGuard.registerRollbackAuditOnce(bizSame, nowSec);
            throw new IllegalArgumentException("Auction settlement refused", bizSame);
          }
        }, nowSec),
        "wrapped BusinessRejectionException(SameAccount) rethrows");
    check(countAudit(db, "SAME_ACCOUNT_BLOCK", "AUCTION_ESCROW", 8801L) == 1L,
        "BusinessRejectionException(SameAccount) deduplicates to exactly 1 row");

    var abnRoot = new P12MarketAudit.AbnormalPriceBlockedException(
        "AUCTION_BUYOUT", 8802L, 101L, 201L, "Equip_Cold_01", 100_000L, 1000L, 100.0);
    var bizAbn = new BusinessRejectionException("wrapped abnormal-price");
    bizAbn.initCause(abnRoot);
    expectThrows(
        BusinessRejectionException.class,
        () -> L077_OnlineAuditDedupGuard.executeWithDedupAudit(db, () -> {
          try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
            L077_OnlineAuditDedupGuard.registerRollbackAuditOnce(bizAbn, nowSec);
            throw bizAbn;
          }
        }, nowSec),
        "wrapped BusinessRejectionException(AbnormalPrice) rethrows");
    check(countAudit(db, "ABNORMAL_PRICE", "AUCTION_BUYOUT", 8802L) == 1L,
        "BusinessRejectionException(AbnormalPrice) deduplicates to exactly 1 row");
  }

  @FunctionalInterface
  private interface TxBody {
    void run(Connection conn) throws Exception;
  }

  private static void runGuardedWriteTxn(Database db, long nowSec, TxBody body) throws Exception {
    L077_OnlineAuditDedupGuard.executeWithDedupAudit(db, () -> {
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        try {
          body.run(conn);
          tx.commit();
        } catch (Exception blocked) {
          L077_OnlineAuditDedupGuard.registerRollbackAuditOnce(blocked, nowSec);
          throw blocked;
        }
      }
      return null;
    }, nowSec);
  }

  private static ServerConfig buildConfig(Path root, Path dbPath, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), root.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK", "127.0.0.1", "INFO",
        false, 0, false, false, "", false, 6, 8, 30, 15, false, "", solo);
  }

  private static Session createTownSession(
      GameContext ctx, String id, String account, int charId, int serial) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(serial);
    session.villageEntry(true);
    session.equipmentSnapshot(new EquipmentSnapshot(charId, List.of(), "equip-0", Map.of()));
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static Packet buyPacket(long displayedOid, int qty) {
    Phase9Wire.Shape shape = Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == OP_BUY_PRODUCT).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(displayedOid, qty)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(crcStep(crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8),
        stream), stream >>> 8), OP_BUY_PRODUCT), OP_BUY_PRODUCT >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_BUY_PRODUCT, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int v = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
        + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
    exec(db, "INSERT OR REPLACE INTO inventory_tab_map(tab_value, code) VALUES"
        + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
        + " durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
        + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + " option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
        + " InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60,"
        + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99,"
        + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db, "CREATE TABLE IF NOT EXISTS track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "CREATE TABLE IF NOT EXISTS p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL, item TEXT NOT NULL, qty INTEGER NOT NULL,"
        + " price INTEGER NOT NULL, expires INTEGER NOT NULL)");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(1,'AccAlice','x'),(2,'AccBob','x')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
        + "(101,1,0,'AliceMain',1,60,0,500000),"
        + "(102,1,1,'AliceAlt',1,60,0,500000),"
        + "(201,2,0,'BobMain',1,60,0,500000)");
    exec(db, "INSERT OR REPLACE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES"
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(11,'Equip_Cold_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1),"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
        + "(101,0,0,7101,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
        + "(101,1,1,7102,0,'Equip_Cold_01',11,'RARE',100.0,1,0,0),"
        + "(101,0,0,7201,0,'Material_Ore_01',13,'LOW',100.0,10,0,3),"
        + "(101,1,1,7202,0,'Material_Ore_01',13,'LOW',100.0,10,0,3)");
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    TradeModels.runImmediate(db, conn -> {
      P12MarketAudit.ensureAuditSchema(conn);
      return null;
    });
  }

  private static long readGold(Database db, long charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=?", charId);
  }

  private static long countAudit(Database db, String eventType, String channel, long refId)
      throws Exception {
    return queryLong(
        db,
        "SELECT COUNT(*) FROM p12_market_audit_log "
            + "WHERE event_type=? AND channel=? AND ref_id=? AND blocked=1",
        eventType,
        channel,
        refId);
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

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteTempDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> void expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught, caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L077_OnlineAuditDoubleWriteTest failed: " + label);
    }
  }
}
