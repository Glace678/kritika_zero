// 【职责】回归验证 Phase9Auction 全部 5 条离场路径在恢复背包或发邮前原子清零托管附魔 market_product_id。
// 【上下游】经 Phase9GameplayRouter(0x7373/0x3356/0x9E6C)、Phase9Auction、MailService 与 EnchantService 验证全链路。
// 【线程/不变量】独占临时 SQLite 库单线程固定时钟执行；在售期保持非零只读标记，离场取回后必为 0 且可重附魔与卸除。
// 【修改后的验证入口】构建 server.jar 后编译并执行 org.jfzr.hardening.L145AuctionEnchantUnbindTest。
package org.jfzr.hardening;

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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.SlotKey;

public final class L145AuctionEnchantUnbindTest {
  private static final long FIXED_EPOCH_SEC = 1_756_000_000L;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long SELLER_ID = 101L;
  private static final long BUYER_ID = 201L;
  private static final long ORPHAN_BIDDER_ID = 301L;
  private static int assertions;

  private L145AuctionEnchantUnbindTest() {}

  public static void main(String[] args) throws Exception {
    String prevEnabled = System.getProperty(Phase9Auction.AUCTION_ENABLED_PROP);
    System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "true");
    Path root = Files.createTempDirectory("l145-auction-enchant-unbind-");
    try {
      verifyBuyoutUnbinds(root.resolve("buyout.db"));
      verifyDirectCancelUnbinds(root.resolve("cancel-direct.db"));
      verifyBagFullCancelMailUnbinds(root.resolve("cancel-mail.db"));
      verifyUnbidExpiredMailUnbinds(root.resolve("expired-unbid.db"));
      verifyWonExpiredMailUnbinds(root.resolve("expired-won.db"));
      verifyOrphanBidderExpiredMailUnbinds(root.resolve("expired-orphan-bid.db"));
      System.out.println("PASS L145AuctionEnchantUnbindTest assertions=" + assertions);
    } finally {
      restoreProp(Phase9Auction.AUCTION_ENABLED_PROP, prevEnabled);
      deleteTree(root);
    }
  }

  private static void verifyBuyoutUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      long listingId = listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90001L);
      long displayedId = -FULL_LISTING_OFFSET - listingId;
      Phase9Endgame buyer = newGame(db, BUYER_ID, dbPath.getParent());
      Packet reply =
          Phase9GameplayRouter.dispatch(buyer, wirePacket(0x3356, displayedId, 1), null, (int) BUYER_ID, 2L);
      check(statusOf(reply) == 0L, "一口价成交必须返回 status=0");
      long restoredInvId =
          scalar(db, "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Equip_Blade_01'", BUYER_ID);
      assertUnboundAndMutable(db, BUYER_ID, restoredInvId, "一口价成交");
    }
  }

  private static void verifyDirectCancelUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      long listingId = listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90002L);
      long displayedId = -FULL_LISTING_OFFSET - listingId;
      Phase9Endgame seller = newGame(db, SELLER_ID, dbPath.getParent());
      Packet reply =
          Phase9GameplayRouter.dispatch(seller, wirePacket(0x9E6C, displayedId), null, (int) SELLER_ID, 2L);
      check(statusOf(reply) == 0L, "直接撤单必须返回 status=0");
      long restoredInvId =
          scalar(db, "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Equip_Blade_01'", SELLER_ID);
      assertUnboundAndMutable(db, SELLER_ID, restoredInvId, "直接撤单");
    }
  }

  private static void verifyBagFullCancelMailUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      long listingId = listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90003L);
      for (int slot = 0; slot < 32; slot++) {
        insertEquipItem(db, SELLER_ID, slot, 95000L + slot, "Equip_Filler_01", 11);
      }
      long displayedId = -FULL_LISTING_OFFSET - listingId;
      Phase9Endgame seller = newGame(db, SELLER_ID, dbPath.getParent());
      Packet reply =
          Phase9GameplayRouter.dispatch(seller, wirePacket(0x9E6C, displayedId), null, (int) SELLER_ID, 2L);
      check(statusOf(reply) == 0L, "背包满撤单回退邮件必须返回 status=0");
      exec(db, "DELETE FROM character_inventory WHERE character_id=? AND tab=0 AND slot_index=31", SELLER_ID);
      long restoredInvId = claimSingleAuctionMailAndFindBlade(db, SELLER_ID, "背包满撤单领邮");
      assertUnboundAndMutable(db, SELLER_ID, restoredInvId, "背包满撤单领邮");
    }
  }

  private static void verifyUnbidExpiredMailUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90004L);
      var report = Phase9Auction.settleExpiredListings(db, FIXED_EPOCH_SEC + 86_410L);
      check(report.expiredReturned() == 1 && report.wonSettled() == 0, "流拍过期应退回 1 笔挂单");
      long restoredInvId = claimSingleAuctionMailAndFindBlade(db, SELLER_ID, "流拍过期领邮");
      assertUnboundAndMutable(db, SELLER_ID, restoredInvId, "流拍过期领邮");
    }
  }

  private static void verifyWonExpiredMailUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      long listingId = listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90005L);
      Phase9Auction.placeBid(db, BUYER_ID, listingId, 1000L, FIXED_EPOCH_SEC + 10L);
      var report = Phase9Auction.settleExpiredListings(db, FIXED_EPOCH_SEC + 86_410L);
      check(report.wonSettled() == 1 && report.expiredReturned() == 0, "竞拍中标过期应成交 1 笔挂单");
      long restoredInvId = claimSingleAuctionMailAndFindBlade(db, BUYER_ID, "竞拍中标领邮");
      assertUnboundAndMutable(db, BUYER_ID, restoredInvId, "竞拍中标领邮");
    }
  }

  private static void verifyOrphanBidderExpiredMailUnbinds(Path dbPath) throws Exception {
    try (Database db = openDb(dbPath)) {
      long listingId = listEnchantedBladeOnline(db, dbPath.getParent(), 0, 90006L);
      Phase9Auction.placeBid(db, ORPHAN_BIDDER_ID, listingId, 1000L, FIXED_EPOCH_SEC + 10L);
      exec(db, "UPDATE game_character SET delete_at='2027-01-01 00:00:00' WHERE id=?", ORPHAN_BIDDER_ID);
      var report = Phase9Auction.settleExpiredListings(db, FIXED_EPOCH_SEC + 86_410L);
      check(report.expiredReturned() == 1 && report.wonSettled() == 0, "异常竞拍方流拍应退回 1 笔挂单");
      long restoredInvId = claimSingleAuctionMailAndFindBlade(db, SELLER_ID, "异常竞拍流拍领邮");
      assertUnboundAndMutable(db, SELLER_ID, restoredInvId, "异常竞拍流拍领邮");
    }
  }

  private static long listEnchantedBladeOnline(Database db, Path workDir, int slot, long serial)
      throws Exception {
    long bladeInvId = insertEquipItem(db, SELLER_ID, slot, serial, "Equip_Blade_01", 10);
    long scrollInvId = insertScrollItem(db, SELLER_ID, 0, serial + 100L, "Scroll_Atk_A", 20, 3);
    EnchantService enchantService = new EnchantService(db);
    enchantService.applyEnchant(SELLER_ID, bladeInvId, scrollInvId, 0, new Random(7));
    Phase9Endgame seller = newGame(db, SELLER_ID, workDir);
    Packet reply =
        Phase9GameplayRouter.dispatch(
            seller, wirePacket(0x7373, "Equip_Blade_01", 0, slot, 2000L, 0, 1), null, (int) SELLER_ID, 1L);
    check(reply.opcode() == 0x2887 && statusOf(reply) == 0L, "在线 0x7373 上架附魔装备必须成功");
    long listingId =
        scalar(db, "SELECT listing_id FROM auction_listings WHERE seller_id=? ORDER BY listing_id DESC LIMIT 1", SELLER_ID);
    long itemUid = scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=?", listingId);
    long expectedProductId = -FULL_LISTING_OFFSET - listingId;
    long escrowProductId =
        scalar(db, "SELECT market_product_id FROM economy_escrow_enchants WHERE item_uid=? AND slot_index=0", itemUid);
    check(escrowProductId == expectedProductId, "在售期 economy_escrow_enchants.market_product_id 必须保持非零负值");
    try (Connection conn = db.open()) {
      Map<Integer, String> marketEnchants = EnchantService.loadMarketEnchantIds(conn, expectedProductId);
      check("Scroll_Atk_A".equals(marketEnchants.get(0)), "在售期市场附魔展示查询必须可读");
    }
    return listingId;
  }

  private static long claimSingleAuctionMailAndFindBlade(Database db, long ownerId, String label)
      throws Exception {
    MailService mailService = new MailService(db);
    var mails = mailService.listDetailed(ownerId);
    long targetMailId = -1L;
    for (var detail : mails) {
      if (!detail.attachments().isEmpty() && !detail.message().claimed()) {
        targetMailId = detail.message().id();
        break;
      }
    }
    check(targetMailId > 0L, label + " 必须收到未领取的拍卖附件邮件");
    mailService.claim(ownerId, targetMailId);
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Equip_Blade_01'", ownerId);
  }

  private static void assertUnboundAndMutable(Database db, long ownerId, long invId, String label)
      throws Exception {
    check(invId > 0L, label + " 后背包内必须存在取回装备");
    long marketProductId =
        scalar(
            db,
            "SELECT market_product_id FROM character_item_enchants WHERE character_id=? AND inventory_id=? AND slot_index=0",
            ownerId, invId);
    check(marketProductId == 0L, label + " 取回后 character_item_enchants.market_product_id 必须为 0");

    long reEnchantScrollId = insertScrollItem(db, ownerId, 5, 99000L + invId, "Scroll_Atk_B", 21, 2);
    EnchantService enchantService = new EnchantService(db);
    var applied = enchantService.applyEnchant(ownerId, invId, reEnchantScrollId, 0, new Random(19));
    check("Scroll_Atk_B".equals(applied.entry().enchantId()), label + " 取回后必须允许正常重附魔");
    boolean removed = enchantService.removeEnchant(ownerId, invId, 0);
    check(removed, label + " 取回后必须允许正常卸除附魔");
    long remaining =
        scalar(db, "SELECT COUNT(*) FROM character_item_enchants WHERE character_id=? AND inventory_id=?", ownerId, invId);
    check(remaining == 0L, label + " 卸除附魔后附魔记录应为 0");
  }

  private static Database openDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    seedSchema(db);
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
      EnchantService.ensureSchema(conn);
    }
    return db;
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT NOT NULL DEFAULT 'ROLE')");
      st.execute("INSERT INTO inventory_tab_map(tab_value, code) VALUES(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,32,0)");
      st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100, EquipInfo_EquipPart TEXT DEFAULT '', UsableInfo_UseEffect TEXT DEFAULT '', EquipInfo_Identified TEXT DEFAULT 'true', UsableInfo_TargetLimitGrade TEXT DEFAULT '', UsableInfo_TargetLimitItemLevel TEXT DEFAULT '', UsableInfo_LimitLevel TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '')");
      st.execute("CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
      st.execute("CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
      st.execute("CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO account VALUES(1,'SellerAcc',0,0),(2,'BuyerAcc',0,0),(3,'BidderAcc',0,0)");
      st.execute("INSERT INTO game_character VALUES(101,1,'Seller',100000,0,65,NULL,'now'),(201,2,'Buyer',100000,0,65,NULL,'now'),(301,3,'OrphanBidder',100000,0,65,NULL,'now')");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount,EquipInfo_EquipPart,UsableInfo_UseEffect,EquipInfo_Identified,EquipInfo_Status_key,EquipInfo_Status_value) VALUES"
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1,'MAIN_WEAPON','','true','AttackPower','100.0'),"
          + "(11,'Equip_Filler_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1,'MAIN_WEAPON','','true','AttackPower','10.0'),"
          + "(20,'Scroll_Atk_A','NONE','CONSUME_TAB','',60,'RARE',99,'','ENCHANT','true','AttackPower','120.0'),"
          + "(21,'Scroll_Atk_B','NONE','CONSUME_TAB','',60,'RARE',99,'','ENCHANT','true','AttackPower','150.0')");
      st.execute("INSERT INTO EnchantInfo VALUES(1,'Scroll_Atk_A','MAIN_WEAPON'),(2,'Scroll_Atk_B','MAIN_WEAPON')");
      st.execute("INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),(2,'EnchantInfo','2','0','AttackPower','ADD','150.0')");
    }
  }

  private static long insertEquipItem(
      Database db, long ownerId, int slot, long serial, String itemId, int itemRowId) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,0,?,?,'RARE',100.0,1,0,0,0,'')",
        ownerId, SlotKey.of(slot), slot, serial, itemId, itemRowId);
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=? AND item_serial=?", ownerId, serial);
  }

  private static long insertScrollItem(
      Database db, long ownerId, int slot, long serial, String itemId, int itemRowId, int qty) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
            + "VALUES(?,?,?,?,0,?,?,'RARE',100.0,?,0,1,0,'')",
        ownerId, SlotKey.of(slot), slot, serial, itemId, itemRowId, qty);
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=? AND item_serial=?", ownerId, serial);
  }

  private static Phase9Endgame newGame(Database db, long charId, Path workDir) {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    return new Phase9Endgame(db, charId, workDir.toString(), clock);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape = Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header = new PacketWriter().u16(FrameCodec.HEADER_LEN + body.length).u16(FrameCodec.HASH_NETSTREAM).u16(opcode);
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

  private static long statusOf(Packet reply) {
    check(reply != null, "回包不能为空");
    return new PacketReader(reply.body()).u32();
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean ok, String message) {
    assertions++;
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
