// 【模块职责】端到端二进制回归验证 0x4498 -> 0xB1CA(64位正/负OID) -> 0x3356/0x9E6C 直发背包与满包原子回滚。
// 【上下游】在独立临时 SQLite 库中经 Phase9Wire 与 Phase9GameplayRouter 派发原生二进制报文并校验入包与回滚。
// 【线程模型与不变量】仅使用临时库与固定时钟；不修改正式库，满包时金币、库存、订单与挂牌均须原子回滚。
// 【修改后的验证入口】运行 python3 server-source/build.py 并执行 org.jfzr.feature.Phase9MarketDirectBuyAndOid64Regression。
package org.jfzr.feature;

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
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9MarketDirectBuyAndOid64Regression {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static final long LARGE_LISTING_ID = 3_000_000_001L;
  private static final long LARGE_NEG_OID = -AuctionMarket.FULL_LISTING_OFFSET - LARGE_LISTING_ID;
  private static int assertions;

  private Phase9MarketDirectBuyAndOid64Regression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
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

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return signed(opcode, payload);
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      AuctionListingStore.ensureSchema(conn);
      MailService.ensureSchema(conn);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerOne',1,70,5000),(2,2,0,'BuyerOne',2,70,5000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'ROLE')");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES "
            + "(0,'EQUIPMENT_TAB','ROLE'),(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','ROLE')");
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
            + "VALUES ('GeneralInfo_CN.xml',1,2,0)");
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
            + " MaxStackCount INTEGER DEFAULT 10, MaxPossessionLimit INTEGER DEFAULT 0,"
            + " EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "INSERT INTO ItemInfo(Id,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
            + "('Material_Ore','MATERIAL_TAB','050200',10,'MIDDLE',10),"
            + "('Material_Blocker','MATERIAL_TAB','050200',10,'MIDDLE',1),"
            + "('Avatar_Coat','AVATAR_TAB','060100',20,'RARE',1)");
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO auction_listings("
            + "listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,"
            + "durability,item_level,stack_count,enhance_level,tab,origin_slot,buyout_price,"
            + "start_bid,current_bid,current_bidder_id,status,created_at,expires_at) VALUES ("
            + LARGE_LISTING_ID
            + ",1,90001,90001,'Avatar_Coat',3,'060100','RARE',100.0,20,1,0,4,0,888,0,0,0,'ACTIVE',"
            + FIXED_EPOCH_SEC
            + ","
            + expires
            + ")");
  }

  private static void verifyListAnd64BitBuyInfo(Phase9Endgame buyer) throws Exception {
    Packet p4498 = wirePacket(0x4498, 24, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
    Packet r4498 = Phase9GameplayRouter.dispatch(buyer, p4498, null, 2, 1L);
    check(r4498 != null && r4498.opcode() == 0x004F, "0x4498 returns 0x004F");
    PacketReader listReader = new PacketReader(r4498.body());
    check(listReader.u32() == 0L, "0x4498 status=0");
    check(listReader.u32() >= 1L, "0x4498 pages>=1");

    var botOffer =
        buyer.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();

    // 4-byte legacy 0xB1CA payload must be rejected now that format is 64-bit "L"
    boolean rejectedShort = false;
    try {
      Phase9Wire.parse(0xB1CA, new PacketWriter().u32(botOffer.id()).toByteArray());
    } catch (IllegalArgumentException expected) {
      rejectedShort = true;
    }
    check(rejectedShort, "0xB1CA rejects legacy 4-byte int32 payload");

    // Positive 64-bit bot market OID
    Packet rPos = Phase9GameplayRouter.dispatch(buyer, wirePacket(0xB1CA, botOffer.id()), null, 2, 2L);
    check(rPos != null && rPos.opcode() == 0x2FAA, "0xB1CA positive OID returns 0x2FAA");
    PacketReader posReader = new PacketReader(rPos.body());
    check(posReader.u64() == botOffer.id(), "0x2FAA echoes exact positive 64-bit OidMarket");
    check(posReader.u32() == 0L, "0x2FAA positive OID status=0");

    // Large negative 64-bit auction_listings OID (outside signed int32 range)
    check(LARGE_NEG_OID < Integer.MIN_VALUE, "negative test OID exceeds int32 range");
    Packet rNeg = Phase9GameplayRouter.dispatch(buyer, wirePacket(0xB1CA, LARGE_NEG_OID), null, 2, 3L);
    check(rNeg != null && rNeg.opcode() == 0x2FAA, "0xB1CA large negative OID returns 0x2FAA");
    PacketReader negReader = new PacketReader(rNeg.body());
    check(negReader.u64() == LARGE_NEG_OID, "0x2FAA echoes exact negative 64-bit OidMarket");
    check(negReader.u32() == 0L, "0x2FAA large negative OID status=0");
  }

  private static void verifyBotBuyDirectAndFullBagRollback(Database db, Phase9Endgame buyer)
      throws Exception {
    var botOffer =
        buyer.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long stockBefore = scalar(db, "SELECT stock FROM p9_market WHERE oid=?", botOffer.id());

    Packet rBuy =
        Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, botOffer.id(), 2), null, 2, 4L);
    check(rBuy != null && rBuy.opcode() == 0x5380, "0x3356 returns 0x5380");
    check(new PacketReader(rBuy.body()).u32() == 0L, "0x3356 bot buy status=0");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBefore - botOffer.price() * 2L,
        "0x3356 deducts exact gold");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=?", botOffer.id()) == stockBefore - 2L,
        "0x3356 decrements bot market stock");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Material_Ore'")
            == 2L,
        "0x3356 delivers directly to character_inventory");
    check(buyer.count("Material_Ore") == 0L, "0x3356 does not write p9_goods");

    // Fill buyer MATERIAL_TAB capacity (2 slots: slot 0 already has 2 Material_Ore; occupy slot 1 with blocker)
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES (2,1,1,777,'Material_Blocker',2,1,0,3)");
    long goldBeforeFull = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long stockBeforeFull = scalar(db, "SELECT stock FROM p9_market WHERE oid=?", botOffer.id());
    long ordersBeforeFull = scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=2");

    // Buying 9 Material_Ore needs 8 to top up slot 0 (maxStack=10) + 1 new slot -> bag full -> mail fallback!
    Packet rFull =
        Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, botOffer.id(), 9), null, 2, 5L);
    check(rFull != null && rFull.opcode() == 0x5380, "0x3356 full-bag returns 0x5380");
    check(new PacketReader(rFull.body()).u32() == 0L, "0x3356 full-bag succeeds via system mail fallback");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBeforeFull - botOffer.price() * 9L,
        "0x3356 full-bag deducts exact gold");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=?", botOffer.id()) == stockBeforeFull - 9L,
        "0x3356 full-bag decrements market stock");
    check(
        scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=2") == ordersBeforeFull + 1L,
        "0x3356 full-bag records deterministic p9_orders");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Material_Ore'")
            == 2L,
        "0x3356 full-bag rolls back partial stack top-up before mail delivery");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id "
                    + "WHERE m.owner=2 AND a.item_id='Material_Ore' AND a.state='HELD'")
            == 9L,
        "0x3356 full-bag delivers 9 Material_Ore to held mail attachment");
    check(buyer.count("Material_Ore") == 0L, "0x3356 full-bag does not touch p9_goods");
  }

  private static void verifyNonStockTradeDirectAndFullBagRollback(
      Database db, Phase9Endgame seller, Phase9Endgame buyer) throws Exception {
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      verifyNonStockTradeInner(db, seller, buyer);
    } finally {
      if (prevFallback == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
      }
    }
  }

  private static void verifyNonStockTradeInner(
      Database db, Phase9Endgame seller, Phase9Endgame buyer) throws Exception {
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES "
            + "(55,1,'Material_Ore',15,100," + expires + "),"
            + "(56,1,'Material_Ore',4,100," + expires + ")");
    long buyerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long buyerMailBefore =
        scalar(
            db,
            "SELECT coalesce(sum(stack_count),0) FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id "
                + "WHERE m.owner=2 AND a.item_id='Material_Ore' AND a.state='HELD'");

    // Buyer bag has 2/10 on slot 0 and blocker on slot 1 -> buying 9 overflows slot 0 -> mail fallback
    Packet rFullBuy =
        Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -55L, 9), null, 2, 6L);
    check(rFullBuy != null && rFullBuy.opcode() == 0x5380, "non-stock 0x3356 full-bag returns 0x5380");
    check(new PacketReader(rFullBuy.body()).u32() == 0L, "non-stock 0x3356 full-bag falls back to mail");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore - 900L,
        "non-stock full-bag deducts buyer gold");
    long expectedLegacyNet = 900L - Phase9Auction.calculateFee(900L, Phase9Auction.feeBps());
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1")
            == sellerGoldBefore + expectedLegacyNet,
        "non-stock full-bag credits seller net gold after fee");
    check(
        scalar(db, "SELECT qty FROM p9_trades WHERE oid=55") == 6L,
        "non-stock full-bag decrements p9_trades qty");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id "
                    + "WHERE m.owner=2 AND a.item_id='Material_Ore' AND a.state='HELD'")
            == buyerMailBefore + 9L,
        "non-stock full-bag delivers 9 Material_Ore to held mail attachment");

    // Buying 3 fits into slot 0 (2 + 3 = 5 <= 10) -> succeeds directly into inventory
    Packet rBuyOk =
        Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, -55L, 3), null, 2, 7L);
    check(rBuyOk != null && rBuyOk.opcode() == 0x5380 && new PacketReader(rBuyOk.body()).u32() == 0L,
        "non-stock 0x3356 buy succeeds directly to inventory");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Material_Ore'")
            == 5L,
        "non-stock 0x3356 adds directly to buyer inventory");
    check(buyer.count("Material_Ore") == 0L, "non-stock 0x3356 does not write p9_goods");

    // Seller fills both MATERIAL_TAB slots -> cancel 0x9E6C falls back safely to mail without p9_goods
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES (1,0,0,801,'Material_Blocker',2,1,0,3),(1,1,1,802,'Material_Blocker',2,1,0,3)");
    Packet rCancelFull =
        Phase9GameplayRouter.dispatch(seller, wirePacket(0x9E6C, -55L), null, 1, 8L);
    check(
        rCancelFull != null
            && rCancelFull.opcode() == 0xE8AD
            && new PacketReader(rCancelFull.body()).u32() == 0L,
        "non-stock 0x9E6C full-bag returns status=0 via mail fallback");
    check(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=55") == 0L, "oid=55 removed on cancel");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM mail_attachments a JOIN track2_mail m ON m.id=a.mail_id "
                    + "WHERE m.owner=1 AND a.item_id='Material_Ore' AND a.state='HELD'")
            == 3L,
        "non-stock 0x9E6C full-bag delivers 3 Material_Ore to seller mail");

    // Free one slot for seller -> cancel 0x9E6C (-56L, qty 4) succeeds directly into inventory
    exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND slot_index=1");
    Packet rCancelOk =
        Phase9GameplayRouter.dispatch(seller, wirePacket(0x9E6C, -56L), null, 1, 9L);
    check(
        rCancelOk != null
            && rCancelOk.opcode() == 0xE8AD
            && new PacketReader(rCancelOk.body()).u32() == 0L,
        "non-stock 0x9E6C succeeds directly to seller inventory");
    check(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=56") == 0L, "p9_trades removed");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_Ore'")
            == 4L,
        "non-stock 0x9E6C returns items directly to seller inventory");
    check(seller.count("Material_Ore") == 0L, "non-stock 0x9E6C does not write p9_goods");

    // Unified delivery: Phase9Endgame.buy() also delivers directly into character_inventory (no p9_goods)
    var botOffer =
        seller.market().stream()
            .filter(o -> "Material_Ore".equals(o.item()))
            .findFirst()
            .orElseThrow();
    seller.buy(botOffer.id(), 1, UUID.randomUUID());
    check(seller.count("Material_Ore") == 0L, "buy() no longer leaves items in p9_goods");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='Material_Ore'")
            == 5L,
        "buy() delivers directly into character_inventory");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-market-direct-oid64-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("market.db").toString(), SoloBalance.from(props))) {
      seed(db);
      Phase9Endgame seller = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyer = new Phase9Endgame(db, 2L, dir.toString(), clock);
      verifyListAnd64BitBuyInfo(buyer);
      verifyBotBuyDirectAndFullBagRollback(db, buyer);
      verifyNonStockTradeDirectAndFullBagRollback(db, seller, buyer);
      System.out.println(
          "PASS: Phase9MarketDirectBuyAndOid64Regression assertions=" + assertions);
    }
  }
}
