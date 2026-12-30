// 【模块职责】回归验证拍卖行禁用开关关闭时的路由收口、旧交易路径拦截与机器人市场隔离。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 Phase9GameplayRouter 与 Phase9WireTown 并断言回执、账目与统计。
// 【线程模型与不变量】使用 try/finally 恢复系统属性 jfzr.p9.auction.enabled，严禁污染同进程后续测试或正式库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更拍卖行开关校验或路由异常处理后运行 python3 server-source/build.py 与本回归类。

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
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9AuctionDisabledRegression {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private Phase9AuctionDisabledRegression() {}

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

  private static long statusAt(Packet reply, int offset) {
    PacketReader reader = new PacketReader(reply.body());
    if (offset > 0) {
      reader.bytes(offset);
    }
    return reader.u32();
  }

  private static int decode004FProductIds(Packet reply, java.util.List<Long> idsOut) {
    PacketReader reader = new PacketReader(reply.body());
    long status = reader.u32();
    check(status == 0L, "0x004F status must be 0, got " + status);
    reader.u32(); // TotalPage
    reader.u16();
    reader.u16();
    reader.u64(); // CurrentServerDate
    reader.u16();
    reader.u16();
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u16();
      reader.u16();
      long id = reader.u64();
      idsOut.add(id);
      skipWide(reader); // seller
      skipWide(reader); // category
      skipWide(reader); // item
      reader.u32();
      reader.u32();
      skipWide(reader); // item repeat
      reader.u32(); // stock
      reader.u32(); // durability f32
      reader.u32(); // grade
      reader.u32(); // enhance
      skipWide(reader);
      skipWide(reader);
      skipWide(reader);
      reader.u16();
      reader.u16();
      int enchantCount = (int) reader.u32();
      for (int e = 0; e < enchantCount; e++) {
        reader.u32();
        skipWide(reader);
      }
      skipWide(reader);
      reader.bytes(5);
      reader.u16();
      reader.u16();
      reader.u64(); // ExpirationTime
      reader.u64(); // price
      reader.u16();
      reader.u16();
      reader.u64(); // ExpireDate
      skipWide(reader);
      skipWide(reader);
      skipWide(reader);
      reader.u16();
      reader.u16();
      reader.u32(); // DyePartColors count (0)
      reader.u32();
      reader.u16();
      reader.u16();
      reader.u32(); // TalismanStatus count (0)
      reader.u16();
      reader.u16();
      reader.u32(); // StarEngraveInfo
      reader.u16();
      reader.u16();
      reader.u32(); // Pieces count (0)
    }
    return count;
  }

  private static void skipWide(PacketReader reader) {
    int units = reader.u16();
    reader.bytes(units * 2);
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerOne',1,70,1000),(2,2,0,'BuyerOne',2,70,5000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'SHARED')");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map(tab_value,code,scope) VALUES "
            + "(3,'MATERIAL_TAB','SHARED')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " grade TEXT DEFAULT 'Common', durability REAL DEFAULT 100,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " tab INTEGER NOT NULL DEFAULT 3, option_choice TEXT, expire_time TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, MarketCategory TEXT,"
            + " ItemLevel INTEGER, Grade TEXT, InventoryTab TEXT DEFAULT 'MATERIAL_TAB',"
            + " MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0,"
            + " EquipInfo_MaxDurability REAL DEFAULT 100)");
            + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
            + " Grade TEXT, BindType TEXT, InventoryTab TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) VALUES "
            + "(1,'mat_ore','Material',10,'LOW','NONE','MATERIAL_TAB'),"
            + "(2,'mat_gem','Material',20,'RARE','NONE','MATERIAL_TAB'),"
            + "(3,'bot_herb','Material',10,'LOW','NONE','MATERIAL_TAB'),"
            + "(4,'gear_blade','Weapon',70,'RARE','NONE','EQUIP_TAB')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,"
            + "item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
            + "(1,100,0,9001,'bot_herb',3,'LOW',100.0,4,0,3,0,NULL)");
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES "
            + "(1,1,'mat_ore',5,100,"
            + expires
            + "),(2,1,'mat_gem',3,250,"
            + expires
            + ")");
    exec(
        db,
        "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
            + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
            + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) VALUES "
            + "(1,88001,88001,'gear_blade',4,'Weapon','RARE',95.0,70,1,10,'AttackPower',0,0,"
            + "5000,0,0,0,500," + FIXED_EPOCH_SEC + "," + expires + ",'ACTIVE')");
    long epoch = FIXED_EPOCH_SEC / 1800L;
    exec(
        db,
        "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES "
            + "(101,"
            + epoch
            + ",'bot_herb',50,5)");
  }

  private static void verifyDisabledQueries(Database db, Phase9Endgame sellerGame)
      throws Exception {
    Packet r3894 = Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0x3894), null, 1, 10L);
    check(r3894 != null && r3894.opcode() == 0x930F && statusAt(r3894, 0) == 1L,
        "0x3894 returns 0x930F status=1 when auction disabled");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0x3894) == 1L,
        "0x3894 denied stat incremented");

    Packet p4498 =
        wirePacket(0x4498, 12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
    Packet r4498 = Phase9GameplayRouter.dispatch(sellerGame, p4498, null, 1, 11L);
    check(r4498 != null && r4498.opcode() == 0x004F && statusAt(r4498, 0) == 0L,
        "0x4498 returns 0x004F status=0 with bot market only when auction disabled");
    var disabledIds = new java.util.ArrayList<Long>();
    decode004FProductIds(r4498, disabledIds);
    check(disabledIds.contains(101L), "0x4498 includes positive bot market OID 101");
    check(disabledIds.stream().allMatch(id -> id > 0L),
        "0x4498 excludes all player listings (p9_trades and auction_listings) when auction disabled");

    Packet r5D37 =
        Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0x5D37, 3, 0), null, 1, 12L);
    check(r5D37 != null && r5D37.opcode() == 0x6D87 && statusAt(r5D37, 0) == 0L,
        "0x5D37 returns 0x6D87 status=0 using bot market stats when auction disabled");

    Packet rB1CA =
        Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0xB1CA, 1L), null, 1, 13L);
    check(rB1CA != null && rB1CA.opcode() == 0x2FAA && statusAt(rB1CA, 8) == 1L,
        "0xB1CA returns 0x2FAA status=1 when auction disabled");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0xB1CA) == 1L,
        "0xB1CA denied stat incremented");
    Packet rB1caBot =
        Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0xB1CA, 101), null, 1, 13L);
    check(rB1caBot != null && rB1caBot.opcode() == 0x2FAA && statusAt(rB1caBot, 8) == 0L,
        "0xB1CA positive bot market OID succeeds when auction disabled");

    Packet rB1caPlayer =
        Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0xB1CA, -1), null, 1, 13L);
    check(rB1caPlayer != null && rB1caPlayer.opcode() == 0x2FAA && statusAt(rB1caPlayer, 8) == 1L,
        "0xB1CA negative player listing OID returns status=1 when auction disabled");
  }

  private static void verifyDisabledTradesAndBotMarket(
      Database db, Phase9Endgame sellerGame, Phase9Endgame buyerGame) throws Exception {
    Packet p7373 = wirePacket(0x7373, "mat_ore", 1, 1, 100L, 1, 0);
    Packet r7373 = Phase9GameplayRouter.dispatch(sellerGame, p7373, null, 1, 14L);
    check(r7373 != null && r7373.opcode() == 0x2887 && statusAt(r7373, 0) == 1L,
        "0x7373 returns 0x2887 status=1 when auction disabled");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0x7373) == 1L,
        "0x7373 denied stat incremented");

    long buyerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    Packet r3356Neg =
        Phase9GameplayRouter.dispatch(buyerGame, wirePacket(0x3356, -1L, 2), null, 2, 15L);
    check(r3356Neg != null && r3356Neg.opcode() == 0x5380 && statusAt(r3356Neg, 0) == 1L,
        "legacy 0x3356 negative OID returns 0x5380 status=1 when auction disabled");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore,
        "buyer gold unchanged on disabled legacy buy");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore,
        "seller gold unchanged on disabled legacy buy");
    check(
        scalar(db, "SELECT qty FROM p9_trades WHERE oid=1") == 5L,
        "legacy p9_trades qty unchanged");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=2 AND op=?", 0x3356) == 1L,
        "legacy 0x3356 denied stat incremented");

    Packet r9E6C =
        Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0x9E6C, -2L), null, 1, 16L);
    check(r9E6C != null && r9E6C.opcode() == 0xE8AD && statusAt(r9E6C, 0) == 1L,
        "legacy 0x9E6C negative OID returns 0xE8AD status=1 when auction disabled");
    check(
        scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=2") == 1L,
        "legacy p9_trades row still exists after disabled cancel");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=1 AND op=?", 0x9E6C) == 1L,
        "legacy 0x9E6C denied stat incremented");

    boolean directThrew = false;
    var cancelShape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == 0x9E6C).findFirst().orElseThrow();
    try {
      sellerGame.write(
          conn ->
              Phase9WireTown.trade(
                  new Phase9Expansion(sellerGame),
                  conn,
                  new Phase9Wire.Request(cancelShape, List.of(-2L))));
    } catch (IllegalStateException ex) {
      directThrew = ex.getCause() == null;
    }
    check(directThrew, "direct Phase9WireTown.trade throws causeless IllegalStateException");

    Packet r3356Pos =
        Phase9GameplayRouter.dispatch(buyerGame, wirePacket(0x3356, 101L, 1), null, 2, 17L);
    check(r3356Pos != null && r3356Pos.opcode() == 0x5380 && statusAt(r3356Pos, 0) == 0L,
        "positive OID 0x3356 bot market buy still succeeds when auction disabled");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore - 50L,
        "buyer gold deducted for bot market buy");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=101") == 4L,
        "bot market stock decremented");
    check(
        scalar(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='bot_herb'")
            == 1L,
        "bot market buy delivers directly into character_inventory");
    check(
        buyerGame.count("bot_herb") == 0L,
        "bot market online buy does not leave item in p9_goods");
  }

  private static void verifyReenabledWorks(Phase9Endgame sellerGame) throws Exception {
    Packet r3894 = Phase9GameplayRouter.dispatch(sellerGame, wirePacket(0x3894), null, 1, 18L);
    check(r3894 != null && r3894.opcode() == 0x930F && statusAt(r3894, 0) == 0L,
        "0x3894 succeeds with status=0 after re-enabling auction");
    Packet p4498 = wirePacket(0x4498, 12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
    Packet r4498 = Phase9GameplayRouter.dispatch(sellerGame, p4498, null, 1, 19L);
    var reenabledIds = new java.util.ArrayList<Long>();
    decode004FProductIds(r4498, reenabledIds);
    check(reenabledIds.stream().anyMatch(id -> id < 0L),
        "0x4498 restores player listings after re-enabling auction");
    check(reenabledIds.stream().anyMatch(id -> id < -AuctionMarket.FULL_LISTING_OFFSET),
        "0x4498 restores full auction_listings after re-enabling auction");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-auction-disabled-reg-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    String previous = System.getProperty(Phase9Auction.AUCTION_ENABLED_PROP);
    try (Database db = new Database(dir.resolve("reg.db").toString(), SoloBalance.from(props))) {
      seed(db);
      Phase9Endgame sellerGame = new Phase9Endgame(db, 1L, dir.toString(), clock);
      Phase9Endgame buyerGame = new Phase9Endgame(db, 2L, dir.toString(), clock);
      System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "false");
      verifyDisabledQueries(db, sellerGame);
      verifyDisabledTradesAndBotMarket(db, sellerGame, buyerGame);
      System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "true");
      verifyReenabledWorks(sellerGame);
    } finally {
      if (previous == null) {
        System.clearProperty(Phase9Auction.AUCTION_ENABLED_PROP);
      } else {
        System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, previous);
      }
    }
    System.out.println("PASS: Phase9AuctionDisabledRegression assertions=" + assertions);
  }
}
