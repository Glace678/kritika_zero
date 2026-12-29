// 【职责】用全新 SQLite 核对拍卖可成交报价边界与跨页到期结算。
// 【输入输出】PhaseDEconomyRegression 创建隔离库，本类通过真实挂牌/竞买/到期入口处理。
// 【不变量】不改游戏报价与手续费；区分未售退件、得标寄件、卖方款项与未到期挂牌。
// 【验证】分别运行 --listing-buyout-limit、--listing-bid-limit、--listing-expiry-pages 和 --listing-wire-stack-limit。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

final class AuctionExpiryAndPriceRegression {
  static void run(Database db, String operation) throws Exception {
    Phase9Auction.installSchema(db);
    switch (operation) {
      case "--listing-buyout-limit" -> priceRange(db, true);
      case "--listing-bid-limit" -> priceRange(db, false);
      case "--listing-expiry-pages" -> expiryPages(db);
      case "--listing-wire-stack-limit" -> wireStackAndUnifiedLimit();
      default -> throw new IllegalArgumentException("Unknown listing regression");
    }
    System.out.println("PASS " + operation);
  }

  private static void priceRange(Database db, boolean buyout) throws Exception {
    long invalid = Integer.MAX_VALUE + 1L;
    try {
      long ask = buyout ? invalid : 0;
      long bid = buyout ? 1 : invalid;
      Phase9Auction.listItem(db, 1, 0, 0, 1, ask, bid, 1, 1000);
      throw new AssertionError("Unpayable auction price accepted an item into escrow");
    } catch (IllegalArgumentException expected) {
      require(count(db, "SELECT count(*) FROM auction_listings") == 0, "ordinary refusal changed listings");
      require(count(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1001") == 1,
          "ordinary refusal took the seller's item");
    }
    var edge = Phase9Auction.listItem(db, 1, 0, 0, 1, buyout ? Integer.MAX_VALUE : 0,
        buyout ? 1 : Integer.MAX_VALUE, 1, 1000);
    require((buyout ? edge.buyoutPrice() : edge.startBid()) == Integer.MAX_VALUE,
        "largest supported wallet price lost precision");
    Phase9Auction.cancelListing(db, 1, edge.listingId(), 1001);
  }

  private static void expiryPages(Database db) throws Exception {
    seedOwners(db);
    int winners = 0;
    for (int index = 0; index < 258; index++) {
      long seller = 100 + index / 30;
      int days = index == 257 ? 2 : 1;
      var row = Phase9Auction.listItem(db, seller, 0, index % 30, 1, 0, 1, days, 1000);
      if (index < 257 && index % 17 == 0) {
        Phase9Auction.placeBid(db, 2, row.listingId(), 80, 1100);
        winners++;
      }
    }
    var first = Phase9Auction.settleExpiredListings(db, 87400);
    require(first.wonSettled() == winners && first.expiredReturned() == 257 - winners,
        "lost or duplicated a listing across the 128-row boundary");
    require(first.totalFees() == 4L * winners, "wrong total fee");
    require(count(db, "SELECT count(*) FROM auction_listings WHERE status='ACTIVE'") == 1, "future listing lost");
    require(count(db, "SELECT count(*) FROM track2_mail") == 257 + winners, "wrong delivery count");
    require(count(db, "SELECT sum(net_proceeds) FROM auction_fee_ledger") == 76L * winners, "wrong seller funds");
    require(count(db, "SELECT count(*) FROM auction_bids WHERE status='WON'") == winners, "wrong winners");
    var repeated = Phase9Auction.settleExpiredListings(db, 87400);
    require(repeated.equals(new Phase9Auction.ExpiryReport(0, 0, 0)), "replayed expiry paid again");
    System.out.println("ordinary SQLite listings=258 due=257 winners=" + winners + " fees=" + first.totalFees());
  }

  private static void seedOwners(Database db) throws SQLException {
    String addOwner = "INSERT INTO game_character(id,name,gold,dia,level) VALUES(?,?,0,0,60)";
    String addItem = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
        + " VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)";
    try (Connection conn = db.open();
        var owner = conn.prepareStatement(addOwner);
        var item = conn.prepareStatement(addItem)) {
      for (int index = 0; index < 9; index++) {
        owner.setInt(1, 100 + index);
        owner.setString(2, "ExampleSeller" + index);
        owner.executeUpdate();
      }
      for (int index = 0; index < 258; index++) {
        item.setInt(1, 100 + index / 30);
        item.setInt(2, 1 + index % 30);
        item.setInt(3, index % 30);
        item.setInt(4, 50000 + index);
        item.executeUpdate();
      }
    }
  }

  static void wireStackAndUnifiedLimit() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-auction-wire-stack-");
    Path dbPath = dir.resolve("wire.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedWireMarket(db);
      Phase9Endgame.install(db);
      Phase9Auction.installSchema(db);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
      var alice = new Phase9Endgame(db, 1L, dir.toString(), clock);
      var bob = new Phase9Endgame(db, 2L, dir.toString(), clock);
      verifyWireStackBuyout(db, alice, bob);
      verifyUnifiedListingLimit(db, alice);
    }
  }

  private static void verifyWireStackBuyout(
      Database db, Phase9Endgame alice, Phase9Endgame bob) throws Exception {
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 0, 400L, 0, 5) == 0,
        "multi-stack consumable listing rejected");
    long listingId = count(db, "SELECT listing_id FROM auction_listings WHERE item_id='Consume_Potion_01' AND status='ACTIVE'");
    long displayed = -1_000_000_000L - listingId;
    require(count(db, "SELECT stack_count FROM auction_listings WHERE listing_id=" + listingId) == 5,
        "escrowed stack count mismatch");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=0") == 0,
        "seller slot 0 stack not deducted");
    require(market(bob, 0x3356, displayed, 1) != 0, "partial buyout of multi-stack listing must be rejected");
    require(count(db, "SELECT count(*) FROM auction_listings WHERE listing_id=" + listingId + " AND status='ACTIVE'") == 1,
        "partial buyout mutated listing status");
    require(count(db, "SELECT gold FROM game_character WHERE id=1") == 5000
        && count(db, "SELECT gold FROM game_character WHERE id=2") == 5000,
        "partial buyout mutated wallets");
    require(market(bob, 0x3356, displayed, 5) == 0, "full-stack buyout of multi-stack listing rejected");
    long sellerDelta = count(db, "SELECT gold FROM game_character WHERE id=1") - 5000L;
    long buyerDelta = count(db, "SELECT gold FROM game_character WHERE id=2") - 5000L;
    long fee = count(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + listingId);
    require(buyerDelta == -400L && sellerDelta == 380L && fee == 20L && buyerDelta + sellerDelta + fee == 0L,
        "multi-stack buyout gold conservation failed");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=2 AND item_id='Consume_Potion_01'") == 5,
        "buyer did not receive full stack of 5");
    require(count(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE item_id='Consume_Potion_01'") == 25,
        "total consumable stack count not conserved");
    require(market(bob, 0x3356, displayed, 5) != 0, "duplicate full-stack buyout accepted");
  }

  private static void verifyUnifiedListingLimit(Database db, Phase9Endgame alice) throws Exception {
    for (int i = 0; i < 16; i++) {
      require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) == 0,
          "legacy material listing " + i + " failed");
    }
    for (int i = 0; i < 16; i++) {
      require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) == 0,
          "full auction listing " + i + " failed");
    }
    require(activeAcrossTables(db, 1L) == 32L, "expected 32 combined active listings");
    require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) != 0,
        "33rd legacy material listing accepted across tables");
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) != 0,
        "33rd full auction listing via wire accepted across tables");
    try {
      Phase9Auction.listItem(db, 1L, 1, 1, 1, 100L, 0L, 1, 1_800_000_000L);
      throw new AssertionError("33rd Phase9Auction.listItem accepted across tables");
    } catch (IllegalArgumentException expected) {
      require(activeAcrossTables(db, 1L) == 32L, "refused 33rd listing mutated active count");
    }
    require(count(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=0") == 4
        && count(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=1 AND slot_index=1") == 4,
        "refused 33rd listings deducted inventory");
    long legacyOid = count(db, "SELECT min(oid) FROM p9_trades WHERE owner=1 AND qty>0");
    require(market(alice, 0x9E6C, -legacyOid) == 0, "cancel legacy listing failed");
    require(activeAcrossTables(db, 1L) == 31L, "cancel did not drop combined active count to 31");
    require(market(alice, 0x7373, "Consume_Potion_01", 1, 1, 100L, 0, 1) == 0,
        "replacement listing after cancel failed");
    require(activeAcrossTables(db, 1L) == 32L, "combined active count did not return to 32");
    require(market(alice, 0x7373, "Material_Ore_01", 3, 0, 50L, 0, 1) != 0,
        "33rd listing after cancel/relist accepted");
  }

  private static long activeAcrossTables(Database db, long sellerId) throws SQLException {
    return count(db, "SELECT count(*) FROM p9_trades WHERE owner=" + sellerId + " AND qty>0")
        + count(db, "SELECT count(*) FROM auction_listings WHERE seller_id=" + sellerId + " AND status='ACTIVE'");
  }

  private static void seedWireMarket(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT DEFAULT 'SHARED')");
      st.execute("INSERT INTO inventory_tab_map(tab_value,code) VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'MIDDLE', MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,0,60),(2,'Bob',5000,0,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
          + "(12,'Consume_Potion_01','NONE','CONSUME_TAB','041100',1,'MIDDLE',99),"
          + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',1,'LOW',99)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
          + "(1,10,0,3001,0,'Consume_Potion_01',12,'MIDDLE',0.0,5,0,1,0,NULL),"
          + "(1,11,1,3002,0,'Consume_Potion_01',12,'MIDDLE',0.0,20,0,1,0,NULL),"
          + "(1,12,0,3003,0,'Material_Ore_01',13,'LOW',0.0,20,0,3,0,NULL)");
    }
  }

  private static int market(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream().filter(entry -> entry.opcode() == opcode).findFirst().orElseThrow();
    var payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(args)));
    Packet reply = Phase9GameplayRouter.dispatch(actor, signed(opcode, payload), null, 1, System.nanoTime());
    if (reply == null || reply.opcode() != shape.response()) {
      throw new AssertionError("P9 response mismatch for opcode " + Integer.toHexString(opcode));
    }
    return reply.body()[0];
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static long count(Database db, String sql) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery(sql)) {
      if (!rows.next()) {
        throw new SQLException("Expected one aggregate row");
      }
      return rows.getLong(1);
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
