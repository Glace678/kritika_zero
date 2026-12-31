// 【模块职责】回归验证 p9_trades 回退路径的手续费扣除、同账号拦截、异常高价硬拦截与到期时间溢出保护。
// 【上游入口与下游输出】在隔离临时 SQLite 上经 Phase9GameplayRouter 与 AuctionMarket 回退路径执行买卖与挂牌并校验回滚。
// 【线程模型与不变量】单测独占临时库并恢复系统属性，不触碰正式存档；拒绝路径必须保证金币、库存与挂单零变更。
// 【修改后的验证入口】编译 server-source 后运行 java -ea org.jfzr.hardening.L145AuctionLegacyFallbackTest。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import org.jfzr.economy.MailService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L145AuctionLegacyFallbackTest {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private L145AuctionLegacyFallbackTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L145AuctionLegacyFallbackTest failed: " + label);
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
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static Phase9Wire.Request wireRequest(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(fields));
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    return signed(opcode, Phase9Wire.encode(wireRequest(opcode, fields)));
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(1,'alice',''),(2,'bob','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(101,1,0,'AliceMain',1,70,50000),"
            + "(102,1,1,'AliceAlt',2,70,50000),"
            + "(201,2,0,'BobMain',3,70,500000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'ROLE')");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES "
            + "(0,'EQUIPMENT_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
            + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo(src_file,ExpandLevel,SlotSize,CashInventoryNumber) "
            + "VALUES ('GeneralInfo_CN.xml',1,8,0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " grade TEXT DEFAULT 'MIDDLE', durability REAL DEFAULT 100,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " tab INTEGER NOT NULL DEFAULT 3, enhance_level INTEGER DEFAULT 0,"
            + " option_choice TEXT, expire_time TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, BindType TEXT DEFAULT 'NONE',"
            + " InventoryTab TEXT DEFAULT 'MATERIAL_TAB', MarketCategory TEXT DEFAULT '050200',"
            + " ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'MIDDLE',"
            + " MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0,"
            + " EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "INSERT INTO ItemInfo(Id,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
            + "('Material_Ore','MATERIAL_TAB','050200',10,'MIDDLE',99)");
  }

  private static Object newAuctionMarket(Phase9Endgame game, Long overrideNow) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.AuctionMarket");
    Constructor<?> ctor = cls.getDeclaredConstructor(Phase9Endgame.class);
    ctor.setAccessible(true);
    Object market = ctor.newInstance(game);
    if (overrideNow != null) {
      Field nowField = cls.getDeclaredField("now");
      nowField.setAccessible(true);
      nowField.setLong(market, overrideNow);
    }
    return market;
  }

  private static int invokeMarket(
      Object market, String methodName, Connection conn, Phase9Wire.Request request)
      throws Exception {
    Method method =
        market.getClass().getDeclaredMethod(methodName, Connection.class, Phase9Wire.Request.class);
    method.setAccessible(true);
    try {
      return (int) method.invoke(market, conn, request);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw wrapped;
    }
  }

  private static void verifyLegacyFeeDeduction(Database db, Phase9Endgame buyer) throws Exception {
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES "
            + "(10,101,'Material_Ore',10,1000," + expires + ")");
    long sellerBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");
    long buyerBefore = scalar(db, "SELECT gold FROM game_character WHERE id=201");

    Packet reply = Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -10L, 4), null, 201, 1L);
    check(reply != null && reply.opcode() == 0x5380, "legacy buy returns 0x5380");
    check(new PacketReader(reply.body()).u32() == 0L, "legacy buy succeeds with status=0");

    long cost = 4_000L;
    long fee = Phase9Auction.calculateFee(cost, Phase9Auction.feeBps());
    long net = Math.subtractExact(cost, fee);
    check(fee == 200L && net == 3_800L, "default 5% fee calculated on 4000 gold");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=201") == buyerBefore - cost,
        "buyer pays full gross cost");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=101") == sellerBefore + net,
        "seller receives net proceeds after fee");
    check(scalar(db, "SELECT qty FROM p9_trades WHERE oid=10") == 6L, "p9_trades qty decremented");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p12_market_deal_history "
                    + "WHERE channel='AUCTION_LEGACY_BUY' AND ref_id=10 AND item_id='Material_Ore'")
            == 1L,
        "legacy buy recorded in p12_market_deal_history");
  }

  private static void verifySameAccountBlocked(Database db, Phase9Endgame aliceAlt)
      throws Exception {
    long sellerBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");
    long altBefore = scalar(db, "SELECT gold FROM game_character WHERE id=102");
    long qtyBefore = scalar(db, "SELECT qty FROM p9_trades WHERE oid=10");

    // 1. Wire dispatch returns error status=1 and leaves DB untouched
    Packet reply =
        Phase9GameplayRouter.dispatch(aliceAlt, wirePacket(0x3356, -10L, 1), null, 102, 2L);
    check(reply != null && reply.opcode() == 0x5380, "same-account legacy buy returns 0x5380");
    check(new PacketReader(reply.body()).u32() == 1L, "same-account legacy buy rejected (status=1)");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=101") == sellerBefore
            && scalar(db, "SELECT gold FROM game_character WHERE id=102") == altBefore,
        "zero gold movement on same-account legacy buy rejection");
    check(
        scalar(db, "SELECT qty FROM p9_trades WHERE oid=10") == qtyBefore,
        "p9_trades qty unchanged on same-account rejection");

    // 2. Direct call throws P12MarketAudit.SameAccountTradeException
    Object market = newAuctionMarket(aliceAlt, null);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      expectThrows(
          P12MarketAudit.SameAccountTradeException.class,
          () -> invokeMarket(market, "settleLegacyTrade", conn, wireRequest(0x3356, -10L, 1)),
          "same-account legacy buy throws SameAccountTradeException");
      conn.rollback();
    }
  }

  private static void verifyAbnormalPriceHardBlock(Database db, Phase9Endgame buyer)
      throws Exception {
    long expires = FIXED_EPOCH_SEC + 3600L;
    // Reference deal history already has Material_Ore @ 1000. List an overpriced lot @ 50000 (50x).
    exec(
        db,
        "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES "
            + "(11,101,'Material_Ore',5,50000," + expires + ")");
    long sellerBefore = scalar(db, "SELECT gold FROM game_character WHERE id=101");
    long buyerBefore = scalar(db, "SELECT gold FROM game_character WHERE id=201");

    String prevHardBlock = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try {
      // 1. Wire dispatch rejects overpriced buy with status=1 and zero state mutation
      Packet reply =
          Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -11L, 1), null, 201, 3L);
      check(reply != null && reply.opcode() == 0x5380, "abnormal-price legacy buy returns 0x5380");
      check(
          new PacketReader(reply.body()).u32() == 1L,
          "abnormal-price legacy buy hard-blocked (status=1)");
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=101") == sellerBefore
              && scalar(db, "SELECT gold FROM game_character WHERE id=201") == buyerBefore,
          "zero gold movement on abnormal-price hard-block");
      check(
          scalar(db, "SELECT qty FROM p9_trades WHERE oid=11") == 5L,
          "p9_trades qty unchanged on abnormal-price hard-block");

      // 2. Direct call throws P12MarketAudit.AbnormalPriceBlockedException
      Object market = newAuctionMarket(buyer, null);
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        expectThrows(
            P12MarketAudit.AbnormalPriceBlockedException.class,
            () -> invokeMarket(market, "settleLegacyTrade", conn, wireRequest(0x3356, -11L, 1)),
            "abnormal-price legacy buy throws AbnormalPriceBlockedException");
        conn.rollback();
      }
    } finally {
      if (prevHardBlock == null) {
        System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
      } else {
        System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHardBlock);
      }
    }
  }

  private static void verifyRegisterExpiresOverflow(Database db, Phase9Endgame seller)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
            + "VALUES (101,0,0,7001,0,'Material_Ore',1,'MIDDLE',100.0,5,0,3)");
    long tradesBefore = scalar(db, "SELECT count(*) FROM p9_trades");
    Object overflowMarket = newAuctionMarket(seller, Long.MAX_VALUE - 10L);
    Phase9Wire.Request regReq = wireRequest(0x7373, 0, 3, 0, 100L, 0, 2);
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      expectThrows(
          ArithmeticException.class,
          () -> invokeMarket(overflowMarket, "register", conn, regReq),
          "legacy register with huge now triggers ArithmeticException");
      conn.rollback();
    }
    check(
        scalar(db, "SELECT count(*) FROM p9_trades") == tradesBefore,
        "overflowed register does not insert into p9_trades");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory "
                    + "WHERE character_id=101 AND tab=3 AND slot_index=0")
            == 5L,
        "overflowed register preserves seller inventory stack");
  }

  public static void main(String[] args) throws Exception {
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    String prevFeeBps = System.getProperty(Phase9Auction.AUCTION_FEE_BPS_PROP);
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    System.clearProperty(Phase9Auction.AUCTION_FEE_BPS_PROP);
    Path dir = Files.createTempDirectory("l145-auction-legacy-fallback-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.from(props))) {
      seed(db);
      Phase9Endgame aliceMain = new Phase9Endgame(db, 101L, dir.toString(), clock);
      Phase9Endgame aliceAlt = new Phase9Endgame(db, 102L, dir.toString(), clock);
      Phase9Endgame bobMain = new Phase9Endgame(db, 201L, dir.toString(), clock);

      verifyLegacyFeeDeduction(db, bobMain);
      verifySameAccountBlocked(db, aliceAlt);
      verifyAbnormalPriceHardBlock(db, bobMain);
      verifyRegisterExpiresOverflow(db, aliceMain);
      System.out.println("PASS: L145AuctionLegacyFallbackTest assertions=" + assertions);
    } finally {
      if (prevFallback == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
      }
      if (prevFeeBps == null) {
        System.clearProperty(Phase9Auction.AUCTION_FEE_BPS_PROP);
      } else {
        System.setProperty(Phase9Auction.AUCTION_FEE_BPS_PROP, prevFeeBps);
      }
    }
  }
}
