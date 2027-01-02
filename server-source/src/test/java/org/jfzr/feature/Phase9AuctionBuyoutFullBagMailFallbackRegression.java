// 【模块职责】端到端回归验证 0x3356 拍卖行一口价购买完整装备时的满包邮件兜底、UID 冲突避让与未满包直入背包。
// 【上下游】通过 Phase9Wire 编码原生二进制报文，经 Phase9GameplayRouter 与 Phase9Auction 执行并校验 SQLite 状态与邮件领取。
// 【线程模型与不变量】仅使用临时 SQLite 库与固定时钟；满包一口价须原子完成扣款、打款、挂单 SOLD、手续费入账与系统邮件投递。
// 【修改后的验证入口】执行 python3 server-source/build.py --build-dir /tmp/kz-build 并运行 org.jfzr.feature.Phase9AuctionBuyoutFullBagMailFallbackRegression。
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
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class Phase9AuctionBuyoutFullBagMailFallbackRegression {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static final long LISTING_FULL_BAG = 5001L;
  private static final long LISTING_UID_COLLISION = 5002L;
  private static final long LISTING_DIRECT_BAG = 5003L;
  private static int assertions;

  private Phase9AuctionBuyoutFullBagMailFallbackRegression() {}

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

  private static String text(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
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

  private static long displayedOid(long listingId) {
    return -AuctionMarket.FULL_LISTING_OFFSET - listingId;
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open()) {
      AuctionListingStore.ensureSchema(conn);
      MailService.ensureSchema(conn);
      WearPreferences.schema(conn);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerEquip',1,70,5000),(2,2,0,'BuyerEquip',2,70,20000)");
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
            + " tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER DEFAULT 0,"
            + " option_choice TEXT, expire_time TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, BindType TEXT DEFAULT 'NONE',"
            + " InventoryTab TEXT DEFAULT 'EQUIPMENT_TAB', MarketCategory TEXT DEFAULT '010100',"
            + " ItemLevel INTEGER DEFAULT 70, Grade TEXT DEFAULT 'LEGEND',"
            + " MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
            + " EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "INSERT INTO ItemInfo(Id,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES "
            + "('Equip_Blocker','EQUIPMENT_TAB','010100',70,'MIDDLE',1),"
            + "('Equip_Sword','EQUIPMENT_TAB','010100',70,'LEGEND',1),"
            + "('Equip_Helm','EQUIPMENT_TAB','010200',70,'LEGEND',1),"
            + "('Equip_Ring','EQUIPMENT_TAB','010300',70,'RARE',1)");
    seedListings(db);
  }

  private static void seedListings(Database db) throws Exception {
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO auction_listings("
            + "listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,category,grade,"
            + "durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
            + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,status,created_at,expires_at) VALUES "
            + "(" + LISTING_FULL_BAG
            + ",1,91001,91001,'Equip_Sword',2,'010100','LEGEND',95.0,70,1,12,'ATK+10',0,0,"
            + "1000,0,0,0,500,'ACTIVE'," + FIXED_EPOCH_SEC + "," + expires + "),"
            + "(" + LISTING_UID_COLLISION
            + ",1,91002,91002,'Equip_Helm',3,'010200','LEGEND',100.0,70,1,10,'DEF+8',0,0,"
            + "1200,0,0,0,500,'ACTIVE'," + FIXED_EPOCH_SEC + "," + expires + "),"
            + "(" + LISTING_DIRECT_BAG
            + ",1,91003,91003,'Equip_Ring',4,'010300','RARE',100.0,70,1,9,'CRIT+5',0,0,"
            + "800,0,0,0,500,'ACTIVE'," + FIXED_EPOCH_SEC + "," + expires + ")");
  }

  private static void verifyFullBagBuyoutMailFallbackAndClaim(Database db, Phase9Endgame buyer)
      throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES (2,0,0,8101,'Equip_Blocker',1,1,0,0),(2,1,1,8102,'Equip_Blocker',1,1,0,0)");
    long buyerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    long sellerGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");

    Packet reply =
        Phase9GameplayRouter.dispatch(
            buyer, wirePacket(0x3356, displayedOid(LISTING_FULL_BAG), 1), null, 2, 10L);
    check(reply != null && reply.opcode() == 0x5380, "满包一口价应返回 0x5380");
    check(new PacketReader(reply.body()).u32() == 0L, "满包一口价应降级邮件投递并返回 status=0");

    long fee = Phase9Auction.calculateFee(1000L, 500);
    long net = 1000L - fee;
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == buyerGoldBefore - 1000L,
        "满包一口价应正确扣除买家金币");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore + net,
        "满包一口价应正确结算卖家净收益");
    check(
        "SOLD".equals(text(db, "SELECT status FROM auction_listings WHERE listing_id=?", LISTING_FULL_BAG)),
        "满包一口价后挂单状态应为 SOLD");
    check(
        scalar(db, "SELECT count(*) FROM auction_fee_ledger WHERE listing_id=? AND fee_amount=?", LISTING_FULL_BAG, fee)
            == 1L,
        "满包一口价应记录手续费账本");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_id='Equip_Sword'") == 0L,
        "满包时物品不应写入已满背包");

    long mailId =
        scalar(
            db,
            "SELECT mail_id FROM p4_mail_delivery WHERE owner=2 AND source_key=?",
            "auction:buyout-item:" + LISTING_FULL_BAG);
    check(mailId > 0L, "满包一口价应写入幂等邮件投递回执");
    check(
        "拍卖购买到货".equals(text(db, "SELECT title FROM track2_mail WHERE id=? AND owner=2", mailId)),
        "系统邮件标题应为拍卖购买到货");
    check(
        scalar(
                db,
                "SELECT count(*) FROM mail_attachments WHERE mail_id=? AND item_id='Equip_Sword' "
                    + "AND enhance_level=12 AND grade='LEGEND' AND state='HELD'",
                mailId)
            == 1L,
        "mail_attachments 应包含完整装备 HELD 附件");

    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND slot_index=1");
    new MailService(db).claim(2L, mailId);
    check(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_id='Equip_Sword' AND enhance_level=12")
            == 1L,
        "清空一格后应能从系统邮件成功领取完整装备入包");
    check(
        "CLAIMED".equals(text(db, "SELECT state FROM mail_attachments WHERE mail_id=?", mailId)),
        "领取后邮件附件状态应变为 CLAIMED");
  }

  private static void verifyFullBagUidCollisionReallocation(Database db, Phase9Endgame buyer)
      throws Exception {
    try (Connection conn = db.open()) {
      org.jfzr.economy.TradeModels.EscrowedItemSpec colliding =
          new org.jfzr.economy.TradeModels.EscrowedItemSpec(
              91002L, 91002L, "Equip_Helm", 3L, "LEGEND", 100.0, 1, 10, "DEF+8", 0, 0);
      MailService.deliverEscrowedItem(
          conn, 1L, "test:collide:91002", "占位邮件", "冲突测试", 0, 0L, 0L, "系统", "AUCTION", colliding);
    }

    Packet reply =
        Phase9GameplayRouter.dispatch(
            buyer, wirePacket(0x3356, displayedOid(LISTING_UID_COLLISION), 1), null, 2, 11L);
    check(reply != null && reply.opcode() == 0x5380, "UID 冲突满包一口价应返回 0x5380");
    check(new PacketReader(reply.body()).u32() == 0L, "UID 冲突满包一口价应自动重分配 UID 并返回 status=0");

    long reallocatedUid =
        scalar(db, "SELECT item_uid FROM auction_listings WHERE listing_id=?", LISTING_UID_COLLISION);
    check(reallocatedUid > 0L && reallocatedUid != 91002L, "冲突的邮件附件 UID 应被重新分配");
    long mailId =
        scalar(
            db,
            "SELECT mail_id FROM p4_mail_delivery WHERE owner=2 AND source_key=?",
            "auction:buyout-item:" + LISTING_UID_COLLISION);
    check(
        scalar(
                db,
                "SELECT count(*) FROM mail_attachments WHERE mail_id=? AND item_uid=? AND item_id='Equip_Helm' AND state='HELD'",
                mailId,
                reallocatedUid)
            == 1L,
        "重分配后的 UID 应成功写入买家 HELD 邮件附件");
  }

  private static void verifyNonFullBagDirectInsert(Database db, Phase9Endgame buyer)
      throws Exception {
    exec(db, "DELETE FROM character_inventory WHERE character_id=2 AND slot_index=0");
    Packet reply =
        Phase9GameplayRouter.dispatch(
            buyer, wirePacket(0x3356, displayedOid(LISTING_DIRECT_BAG), 1), null, 2, 12L);
    check(reply != null && reply.opcode() == 0x5380, "未满包一口价应返回 0x5380");
    check(new PacketReader(reply.body()).u32() == 0L, "未满包一口价应返回 status=0");
    check(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_id='Equip_Ring' AND enhance_level=9")
            == 1L,
        "未满包一口价应直接写入 character_inventory");
    check(
        scalar(
                db,
                "SELECT count(*) FROM p4_mail_delivery WHERE owner=2 AND source_key=?",
                "auction:buyout-item:" + LISTING_DIRECT_BAG)
            == 0L,
        "未满包一口价不应触发系统邮件兜底");
  }

  public static void main(String[] args) throws Exception {
    String prevAuctionEnabled = System.getProperty(Phase9Auction.AUCTION_ENABLED_PROP);
    System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "true");
    Path dir = Files.createTempDirectory("p9-auction-buyout-fullbag-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("auction.db").toString(), SoloBalance.from(props))) {
      seed(db);
      Phase9Endgame buyer = new Phase9Endgame(db, 2L, dir.toString(), clock);
      verifyFullBagBuyoutMailFallbackAndClaim(db, buyer);
      verifyFullBagUidCollisionReallocation(db, buyer);
      verifyNonFullBagDirectInsert(db, buyer);
      System.out.println(
          "PASS: Phase9AuctionBuyoutFullBagMailFallbackRegression assertions=" + assertions);
    } finally {
      if (prevAuctionEnabled == null) {
        System.clearProperty(Phase9Auction.AUCTION_ENABLED_PROP);
      } else {
        System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, prevAuctionEnabled);
      }
    }
  }
}
