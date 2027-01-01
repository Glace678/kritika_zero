// 【模块职责】验证 R4 加固后的 AuctionMarket.settleLegacyBuy 同账号拦截与 5% 手续费契约及金币库存守恒。
// 【上游入口与下游输出】在隔离临时 SQLite 中驱动 Phase9Endgame、Phase9GameplayRouter、AuctionMarket 与 Phase9Auction，并由 L123InvariantSentinel 验收。
// 【线程模型与不变量】单线程隔离库执行，系统属性在 try/finally 恢复并清理临时目录；严禁修改生产代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更拍卖税率或同账号拦截后，经 build.py 构建并运行 L123R4AuctionBoundaryContractTest 与 L123R4AlignedContractSuite。
package org.jfzr.contract;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.SlotKey;

public final class L123R4AuctionBoundaryContractTest {
  private static final int OP_AUCTION_REGISTER = 0x7373;
  private static final int OP_AUCTION_BUY = 0x3356;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long NOW_SEC = 1_800_000_000L;
  private static final String EQUIP_ITEM = "Equip_Blade_L123R4";
  private static final String MAT_ITEM = "Material_Ore_L123R4";

  private L123R4AuctionBoundaryContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    Path root = Files.createTempDirectory("l123-r4-auction-");
    Path dbPath = root.resolve("r4-auction.db");
    String prevLegacy = System.getProperty("jfzr.ledger.legacyFallback");
    String prevEnabled = System.getProperty("jfzr.p9.auction.enabled");
    String prevFee = System.getProperty("jfzr.p9.auction.feeBps");
    System.setProperty("jfzr.ledger.legacyFallback", "false");
    System.setProperty("jfzr.p9.auction.enabled", "true");
    System.setProperty("jfzr.p9.auction.feeBps", "500");
    try {
      try (Database db = openDb(dbPath)) {
        seedAuctionDb(db);
        verifyFullItemBuyoutAndTax(db, root);
        verifyUnifiedMaterialEscrowAndTax(db, root);
        verifyR4LegacyBuyHardening(db, root);
        L123InvariantSentinel.assertAll(db);
      }
      try (Database reopened = openDb(dbPath)) {
        verifyColdRestartConservation(reopened);
        L123InvariantSentinel.assertAll(reopened);
      }
    } finally {
      restoreProperty("jfzr.ledger.legacyFallback", prevLegacy);
      restoreProperty("jfzr.p9.auction.enabled", prevEnabled);
      restoreProperty("jfzr.p9.auction.feeBps", prevFee);
      deleteRecursively(root);
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.printf("PASS L123R4AuctionBoundaryContractTest elapsedMs=%d%n", elapsedMs);
  }

  private static void verifyFullItemBuyoutAndTax(Database db, Path root) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);
    Phase9Endgame buyerB = new Phase9Endgame(db, 2L, root.toString(), clock, null);

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "blade", 0, 0, 10_000L, 0, 1) == 0,
        "full equipment listing must succeed");
    long listingId = scalar(db, "SELECT listing_id FROM auction_listings WHERE seller_id=1 AND status='ACTIVE'");
    long displayedId = -FULL_LISTING_OFFSET - listingId;
    require(dispatchMarket(altA, OP_AUCTION_BUY, displayedId, 1) != 0,
        "same-account alt full-item buyout must be blocked");
    require(dispatchMarket(buyerB, OP_AUCTION_BUY, displayedId, 1) == 0,
        "cross-account full-item buyout must succeed");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_009_500L,
        "seller A must receive 9500 net after 5% fee");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 990_000L,
        "buyer B must pay 10000 gross");
    require(scalar(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=?", listingId) == 500L,
        "auction_fee_ledger must record exact 500 fee");
  }

  private static void verifyUnifiedMaterialEscrowAndTax(Database db, Path root) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);
    Phase9Endgame buyerB = new Phase9Endgame(db, 2L, root.toString(), clock, null);

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "mat", 3, 0, 1_000L, 0, 2) == 0,
        "unified material listing must succeed");
    long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=1 AND qty=2");
    require(dispatchMarket(altA, OP_AUCTION_BUY, -oid, 2) != 0,
        "same-account unified material buyout must be blocked");
    require(dispatchMarket(buyerB, OP_AUCTION_BUY, -oid, 2) == 0,
        "cross-account unified material buyout must succeed");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_011_400L,
        "seller A must receive 1900 net for 2000 gross unified material");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 988_000L,
        "buyer B must pay 2000 gross");
    require(scalar(db, "SELECT balance FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 100L,
        "system:auction_fee must record 100 fee");
  }

  private static void verifyR4LegacyBuyHardening(Database db, Path root) throws Exception {
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW_SEC), ZoneOffset.UTC);
    Phase9Endgame sellerA = new Phase9Endgame(db, 1L, root.toString(), clock, null);
    Phase9Endgame altA = new Phase9Endgame(db, 4L, root.toString(), clock, null);
    Phase9Endgame buyerB = new Phase9Endgame(db, 2L, root.toString(), clock, null);

    require(dispatchMarket(sellerA, OP_AUCTION_REGISTER, "legacyMat", 3, 1, 1_000L, 0, 2) == 0,
        "legacy fallback 0x7373 material listing must succeed");
    long legacyOid = scalar(db, "SELECT max(oid) FROM p9_trades WHERE owner=1");
    require(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", legacyOid) == 0L,
        "legacy fallback must write pure p9_trades row without economy_auction_escrow");

    verifyLegacySameAccountBlocked(db, altA, legacyOid);
    verifyLegacyCrossAccountTaxAndConservation(db, buyerB, legacyOid);
  }

  private static void verifyLegacySameAccountBlocked(
      Database db, Phase9Endgame altA, long legacyOid) throws Exception {
    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long altGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=4");
    long altMatBefore = scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=4 AND item_id=?", MAT_ITEM);
    long qtyBefore = scalar(db, "SELECT qty FROM p9_trades WHERE oid=?", legacyOid);

    P12MarketAudit.SameAccountTradeException blocked = invokeLegacyBuyExpectSameAccount(db, altA, legacyOid, 1);
    require("AUCTION_LEGACY_BUY".equals(blocked.channel()),
        "expected AUCTION_LEGACY_BUY channel, got " + blocked.channel());
    require(blocked.sellerId() == 1L && blocked.buyerId() == 4L && blocked.refId() == legacyOid,
        "unexpected SameAccountTradeException metadata: seller=" + blocked.sellerId()
            + " buyer=" + blocked.buyerId() + " ref=" + blocked.refId());

    require(dispatchMarket(altA, OP_AUCTION_BUY, -legacyOid, 1) != 0,
        "router dispatch of same-account legacy buyout must return non-zero error");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore,
        "blocked legacy buyout must not credit seller gold");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=4") == altGoldBefore,
        "blocked legacy buyout must not debit buyer gold");
    require(scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=4 AND item_id=?", MAT_ITEM) == altMatBefore,
        "blocked legacy buyout must not deliver item to alt");
    require(scalar(db, "SELECT qty FROM p9_trades WHERE oid=?", legacyOid) == qtyBefore,
        "blocked legacy buyout must not decrement p9_trades.qty");
  }

  private static void verifyLegacyCrossAccountTaxAndConservation(
      Database db, Phase9Endgame buyerB, long legacyOid) throws Exception {
    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long buyerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long buyerMatBefore = scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id=?", MAT_ITEM);
    long qtyBefore = scalar(db, "SELECT qty FROM p9_trades WHERE oid=?", legacyOid);

    int buyQty = 1;
    long gross = 1_000L * buyQty;
    int feeBps = Phase9Auction.feeBps();
    long expectedFee = Phase9Auction.calculateFee(gross, feeBps);
    long expectedNet = gross - expectedFee;
    require(feeBps == 500 && expectedFee == 50L && expectedNet == 950L,
        "expected 5% fee on 1000 gross (feeBps=" + feeBps + ", fee=" + expectedFee + ")");

    require(dispatchMarket(buyerB, OP_AUCTION_BUY, -legacyOid, buyQty) == 0,
        "cross-account legacy buyout must succeed");
    long sellerGoldAfter = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long buyerGoldAfter = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long buyerMatAfter = scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id=?", MAT_ITEM);
    long qtyAfter = scalar(db, "SELECT qty FROM p9_trades WHERE oid=?", legacyOid);

    require(sellerGoldAfter == sellerGoldBefore + expectedNet,
        "seller A must receive gross - 5% fee (expected +" + expectedNet + ", got +" + (sellerGoldAfter - sellerGoldBefore) + ")");
    require(buyerGoldAfter == buyerGoldBefore - gross,
        "buyer B must pay exact gross (expected -" + gross + ", got " + (buyerGoldAfter - buyerGoldBefore) + ")");
    require((sellerGoldAfter - sellerGoldBefore) + (buyerGoldAfter - buyerGoldBefore) + expectedFee == 0L,
        "legacy buyout gold + fee conservation violated");
    require(buyerMatAfter == buyerMatBefore + buyQty && qtyAfter == qtyBefore - buyQty,
        "legacy buyout inventory & listing qty conservation violated");
  }

  private static void verifyColdRestartConservation(Database db) throws Exception {
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_012_350L,
        "cold restart: seller A gold must equal 1000000 + 9500 + 1900 + 950");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 987_000L,
        "cold restart: buyer B gold must equal 1000000 - 10000 - 2000 - 1000");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=4") == 1_000_000L,
        "cold restart: blocked alt A gold must remain unchanged");
    require(scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id=?", MAT_ITEM) == 3L,
        "cold restart: buyer B material stack must equal 3");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=81001") == 1L,
        "cold restart: buyer B full equipment must persist");
  }

  private static P12MarketAudit.SameAccountTradeException invokeLegacyBuyExpectSameAccount(
      Database db, Phase9Endgame actor, long legacyOid, int qty) throws Exception {
    var shape = Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == OP_AUCTION_BUY).findFirst().orElseThrow();
    Phase9Wire.Request req = new Phase9Wire.Request(shape, List.of(-legacyOid, qty));
    Class<?> marketClass = Class.forName("org.jfzr.feature.AuctionMarket");
    Constructor<?> ctor = marketClass.getDeclaredConstructor(Phase9Endgame.class);
    ctor.setAccessible(true);
    Method settleLegacyTrade = marketClass.getDeclaredMethod(
        "settleLegacyTrade", Connection.class, Phase9Wire.Request.class);
    settleLegacyTrade.setAccessible(true);

    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      Object market = ctor.newInstance(actor);
      try {
        settleLegacyTrade.invoke(market, conn, req);
        throw new AssertionError("expected SameAccountTradeException from AuctionMarket.settleLegacyTrade");
      } catch (InvocationTargetException wrapped) {
        if (wrapped.getCause() instanceof P12MarketAudit.SameAccountTradeException sameAccount) {
          return sameAccount;
        }
        throw new AssertionError("unexpected exception from settleLegacyTrade", wrapped.getCause());
      }
    }
  }

  private static int dispatchMarket(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(args)));
    Packet reply = Phase9GameplayRouter.dispatch(actor, signed(opcode, payload), null, 1, System.nanoTime());
    require(reply != null && reply.opcode() == shape.response(), "unexpected P9 market reply");
    return reply.body()[0];
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte b : frame) {
      crc ^= (b & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static Database openDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static void seedAuctionDb(Database db) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,name TEXT,account_id INTEGER NOT NULL,gold INTEGER NOT NULL,dia INTEGER NOT NULL,level INTEGER NOT NULL DEFAULT 60,delete_at TEXT,updated_at TEXT)");
      s.execute("INSERT INTO game_character(id,name,account_id,gold,dia,level) VALUES(1,'SellerA',101,1000000,0,60),(2,'BuyerB',102,1000000,0,60),(4,'SellerA_Alt',101,1000000,0,60)");
      s.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER REFERENCES game_character(id),slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER NOT NULL DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER,grade TEXT NOT NULL DEFAULT 'RARE',durability REAL NOT NULL DEFAULT 95.0,stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL DEFAULT 0,tab INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,expire_time TEXT,option_choice TEXT)");
      s.execute("CREATE UNIQUE INDEX occupied_l123r4 ON character_inventory(character_id,tab,slot_index) WHERE equipped=0");
      s.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT NOT NULL,InventoryTab TEXT,BindType TEXT DEFAULT 'NONE',MarketCategory TEXT DEFAULT '050200',ItemLevel INTEGER DEFAULT 60,Grade TEXT DEFAULT 'RARE',MaxStackCount INTEGER DEFAULT 9999,MaxPossessionLimit INTEGER DEFAULT 29997,EquipInfo_EquipPart TEXT,EnhanceInfo_Enable TEXT)");
      s.execute("INSERT INTO ItemInfo(row_id,Id,InventoryTab,MarketCategory,EquipInfo_EquipPart) VALUES(1,'" + EQUIP_ITEM + "','EQUIPMENT_TAB','010100','MAIN_WEAPON'),(2,'" + MAT_ITEM + "','MATERIAL_TAB','050200','')");
      s.execute("CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,milestone INTEGER NOT NULL,title TEXT NOT NULL,message TEXT NOT NULL,sent_at INTEGER NOT NULL,gold INTEGER NOT NULL CHECK(gold>=0),item TEXT NOT NULL,quantity INTEGER NOT NULL CHECK(quantity>=0),is_read INTEGER NOT NULL DEFAULT 0,claimed INTEGER NOT NULL DEFAULT 0,deleted INTEGER NOT NULL DEFAULT 0,UNIQUE(owner,milestone))");
      s.execute("CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,source_key TEXT NOT NULL,mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,PRIMARY KEY(owner,source_key))");
      s.execute("CREATE TABLE p4_character_level(character_id INTEGER PRIMARY KEY,level INTEGER NOT NULL)");
      s.execute("CREATE TABLE p12_cash_exchange_order(order_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,status TEXT NOT NULL,gold_amount INTEGER NOT NULL)");
    }
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    insertInv(db, 1L, 0, 0, 81001L, 1L, EQUIP_ITEM, 1);
    insertInv(db, 1L, 3, 0, 82001L, 2L, MAT_ITEM, 2);
    insertInv(db, 1L, 3, 1, 82002L, 2L, MAT_ITEM, 2);
  }

  private static void insertInv(
      Database db, long charId, int tab, int slot, long uid, long rowId, String itemId, int qty)
      throws Exception {
    String sql = "INSERT INTO character_inventory(character_id,tab,slot_index,slot_key,item_serial,item_serial_hi,item_id,item_row_id,stack_count) VALUES(?,?,?,?,?,?,?,?,?)";
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setInt(4, SlotKey.of(slot));
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.setString(7, itemId);
      ps.setLong(8, rowId);
      ps.setInt(9, qty);
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... params) throws Exception {
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError("R4 AUCTION CONTRACT VIOLATION: " + detail);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
