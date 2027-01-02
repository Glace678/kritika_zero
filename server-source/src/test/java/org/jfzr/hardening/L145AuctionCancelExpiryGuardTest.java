// 【职责】回归验证拍卖撤单时间戳透传与 L077_AuctionCancelExpiryGuard 过期互斥守卫。
// 【上下游】独立 main 入口；在临时 SQLite 上覆盖 Phase9Auction.cancelListing、AuctionMarket.settleDisplayedListing 与 0x9E6C 路由。
// 【线程与不变量】独占临时库与系统属性清理；维持 nowSec < expiresAt 正常撤单，nowSec >= expiresAt 严格拒绝且挂单仅走 EXPIRED 结算。
// 【验证入口】编译后运行 org.jfzr.hardening.L145AuctionCancelExpiryGuardTest 与 AuctionBidCancelRaceTest。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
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
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L145AuctionCancelExpiryGuardTest {
  private static final long BASE_EPOCH_SEC = 1_740_000_000L;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long SELLER_ID = 101L;
  private static final long OTHER_PLAYER_ID = 201L;
  private static int assertions;

  private L145AuctionCancelExpiryGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l145-auction-cancel-expiry-");
    String prevEnabled = System.getProperty(Phase9Auction.AUCTION_ENABLED_PROP);
    System.setProperty(Phase9Auction.AUCTION_ENABLED_PROP, "true");
    try {
      verifyOfflineCancelExpiryBoundaries(root.resolve("offline.db"));
      verifyOnlineCancelExpiryBoundaries(root.resolve("online.db"));
      verifyNonCancelableStatesRejected(root.resolve("states.db"));
      System.out.println("PASS L145AuctionCancelExpiryGuardTest assertions=" + assertions);
    } finally {
      restoreProp(Phase9Auction.AUCTION_ENABLED_PROP, prevEnabled);
      deleteTree(root);
    }
  }

  private static void verifyOfflineCancelExpiryBoundaries(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile)) {
      seedBlade(db, SELLER_ID, 0, 8101L);
      seedBlade(db, SELLER_ID, 1, 8102L);
      seedBlade(db, SELLER_ID, 2, 8103L);

      // 1. nowSec < expiresAt：离线 cancelListing 正常撤单并归还物品。
      var active = Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      var cancelled =
          Phase9Auction.cancelListing(db, SELLER_ID, active.listingId(), active.expiresAt() - 1L);
      check("CANCELLED".equals(cancelled.status()), "离线未过期挂单应成功撤单");
      check(inventoryCountBySerial(db, SELLER_ID, 8101L) == 1L, "正常撤单后物品应回到卖家背包");

      // 2. nowSec == expiresAt：离线 cancelListing 必须拒绝，保持 ACTIVE 直至过期扫盘结算。
      var exact = Phase9Auction.listItem(db, SELLER_ID, 0, 1, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      expectIllegalArgument(
          () -> Phase9Auction.cancelListing(db, SELLER_ID, exact.listingId(), exact.expiresAt()),
          "离线 nowSec == expiresAt 撤单必须抛出 IllegalArgumentException");
      assertStillActiveAndUnreturned(db, exact.listingId(), SELLER_ID, 8102L);

      // 3. nowSec > expiresAt：离线 cancelListing 必须拒绝，保持 ACTIVE 直至过期扫盘结算。
      var past = Phase9Auction.listItem(db, SELLER_ID, 0, 2, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      expectIllegalArgument(
          () ->
              Phase9Auction.cancelListing(db, SELLER_ID, past.listingId(), past.expiresAt() + 60L),
          "离线 nowSec > expiresAt 撤单必须抛出 IllegalArgumentException");
      assertStillActiveAndUnreturned(db, past.listingId(), SELLER_ID, 8103L);

      // 4. settleExpiredListings 正常将两条过期挂单结算为 EXPIRED 并投递到期退回邮件。
      var report = Phase9Auction.settleExpiredListings(db, exact.expiresAt());
      check(report.expiredReturned() == 2 && report.wonSettled() == 0, "两条过期挂单应全部按 EXPIRED 退回");
      assertSettledExpired(db, exact.listingId(), SELLER_ID);
      assertSettledExpired(db, past.listingId(), SELLER_ID);
    }
  }

  private static void verifyOnlineCancelExpiryBoundaries(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile)) {
      String rootDir = dbFile.getParent().toString();
      seedBlade(db, SELLER_ID, 0, 8201L);
      seedBlade(db, SELLER_ID, 1, 8202L);
      seedBlade(db, SELLER_ID, 2, 8203L);

      // 1. now < expiresAt：在线 0x9E6C 正常撤单成功。
      var active = Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      long activeDisplayId = -FULL_LISTING_OFFSET - active.listingId();
      Phase9Endgame beforeExpiryGame =
          new Phase9Endgame(db, SELLER_ID, rootDir, fixedClock(active.expiresAt() - 1L));
      Packet okReply =
          Phase9GameplayRouter.dispatch(
              beforeExpiryGame, wirePacket(0x9E6C, activeDisplayId), null, (int) SELLER_ID, 1L);
      check(statusOf(okReply) == 0L, "在线未过期 0x9E6C 撤单应返回 status=0");
      check(
          "CANCELLED".equals(Phase9Auction.getListing(db, active.listingId()).status()),
          "在线未过期撤单后挂单状态应为 CANCELLED");
      check(inventoryCountBySerial(db, SELLER_ID, 8201L) == 1L, "在线正常撤单后物品应回到卖家背包");

      // 2. now == expiresAt：AuctionMarket.settleDisplayedListing 与 0x9E6C 路由均拒绝。
      var exact = Phase9Auction.listItem(db, SELLER_ID, 0, 1, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      verifyOnlineExpiredRejection(db, rootDir, exact, exact.expiresAt(), 8202L, 2L, "now == expiresAt");

      // 3. now > expiresAt：AuctionMarket.settleDisplayedListing 与 0x9E6C 路由均拒绝。
      var past = Phase9Auction.listItem(db, SELLER_ID, 0, 2, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      verifyOnlineExpiredRejection(
          db, rootDir, past, past.expiresAt() + 120L, 8203L, 3L, "now > expiresAt");

      // 4. 过期扫盘正常将在线被拒的两条挂单结算为 EXPIRED。
      var report = Phase9Auction.settleExpiredListings(db, exact.expiresAt());
      check(report.expiredReturned() == 2 && report.wonSettled() == 0, "在线被拒的过期挂单应由扫盘结算为 EXPIRED");
      assertSettledExpired(db, exact.listingId(), SELLER_ID);
      assertSettledExpired(db, past.listingId(), SELLER_ID);
    }
  }

  private static void verifyOnlineExpiredRejection(
      Database db,
      String rootDir,
      Phase9Auction.Listing listing,
      long nowSec,
      long serial,
      long seq,
      String label)
      throws Exception {
    long displayId = -FULL_LISTING_OFFSET - listing.listingId();
    Phase9Endgame game = new Phase9Endgame(db, SELLER_ID, rootDir, fixedClock(nowSec));
    expectIllegalArgument(
        () -> invokeSettleDisplayedListing(db, game, displayId),
        "AuctionMarket.settleDisplayedListing 在 " + label + " 必须抛出 IllegalArgumentException");
    assertStillActiveAndUnreturned(db, listing.listingId(), SELLER_ID, serial);

    Packet reply =
        Phase9GameplayRouter.dispatch(
            game, wirePacket(0x9E6C, displayId), null, (int) SELLER_ID, seq);
    check(statusOf(reply) == 1L, "在线 0x9E6C 路由在 " + label + " 必须返回 status=1");
    assertStillActiveAndUnreturned(db, listing.listingId(), SELLER_ID, serial);
  }

  private static void verifyNonCancelableStatesRejected(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile)) {
      seedBlade(db, SELLER_ID, 0, 8301L);
      seedBlade(db, SELLER_ID, 1, 8302L);

      // 已被竞价（current_bidder_id != 0）的未过期挂单不可撤单。
      var bidded = Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      Phase9Auction.placeBid(db, OTHER_PLAYER_ID, bidded.listingId(), 500L, BASE_EPOCH_SEC + 10L);
      expectIllegalArgument(
          () -> Phase9Auction.cancelListing(db, SELLER_ID, bidded.listingId(), BASE_EPOCH_SEC + 20L),
          "已有竞价的挂单必须拒绝撤单");
      check("ACTIVE".equals(Phase9Auction.getListing(db, bidded.listingId()).status()), "有竞价挂单应保持 ACTIVE");

      // 非卖家不可撤单；已被买断（status == SOLD）不可撤单。
      var sold = Phase9Auction.listItem(db, SELLER_ID, 0, 1, 1, 2000L, 500L, 1, BASE_EPOCH_SEC);
      expectIllegalArgument(
          () ->
              Phase9Auction.cancelListing(db, OTHER_PLAYER_ID, sold.listingId(), BASE_EPOCH_SEC + 20L),
          "非卖家尝试撤单必须抛出 IllegalArgumentException");
      Phase9Auction.buyout(db, OTHER_PLAYER_ID, sold.listingId(), BASE_EPOCH_SEC + 30L);
      expectIllegalArgument(
          () -> Phase9Auction.cancelListing(db, SELLER_ID, sold.listingId(), BASE_EPOCH_SEC + 40L),
          "已买断挂单撤单必须抛出 IllegalArgumentException");
      check("SOLD".equals(Phase9Auction.getListing(db, sold.listingId()).status()), "已买断挂单状态应保持 SOLD");
    }
  }

  private static Integer invokeSettleDisplayedListing(
      Database db, Phase9Endgame game, long displayId) throws Exception {
    Class<?> marketClass = Class.forName("org.jfzr.feature.AuctionMarket");
    Constructor<?> ctor = marketClass.getDeclaredConstructor(Phase9Endgame.class);
    ctor.setAccessible(true);
    Object market = ctor.newInstance(game);
    Method method =
        marketClass.getDeclaredMethod("settleDisplayedListing", Connection.class, Phase9Wire.Request.class);
    method.setAccessible(true);
    Phase9Wire.Request request = new Phase9Wire.Request(shapeOf(0x9E6C), List.of(displayId));
    try (Connection conn = db.open()) {
      return (Integer) method.invoke(market, conn, request);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw wrapped;
    }
  }

  private static void assertStillActiveAndUnreturned(
      Database db, long listingId, long sellerId, long serial) throws Exception {
    check(
        "ACTIVE".equals(Phase9Auction.getListing(db, listingId).status()),
        "撤单被拒后挂单必须保持 ACTIVE: listingId=" + listingId);
    check(
        inventoryCountBySerial(db, sellerId, serial) == 0L,
        "撤单被拒后物品不得退回卖家背包: serial=" + serial);
    check(
        scalar(
                db,
                "SELECT COUNT(*) FROM p4_mail_delivery WHERE owner=? AND source_key=?",
                sellerId,
                "auction:cancel:" + listingId)
            == 0L,
        "撤单被拒后不得发送撤单退回邮件: listingId=" + listingId);
  }

  private static void assertSettledExpired(Database db, long listingId, long sellerId)
      throws Exception {
    check(
        "EXPIRED".equals(Phase9Auction.getListing(db, listingId).status()),
        "扫盘后挂单状态应为 EXPIRED: listingId=" + listingId);
    check(
        scalar(
                db,
                "SELECT COUNT(*) FROM p4_mail_delivery WHERE owner=? AND source_key=?",
                sellerId,
                "auction:expire:" + listingId)
            == 1L,
        "扫盘后应投递 1 封到期退回邮件: listingId=" + listingId);
  }

  private static Database openSeededDb(Path dbFile) throws Exception {
    Database db = new Database(dbFile.toString(), SoloBalance.from(new Properties()));
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT,"
            + " scope TEXT NOT NULL DEFAULT 'ACCOUNT')");
    exec(
        db,
        "INSERT INTO inventory_tab_map(tab_value, code) VALUES"
            + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
            + " durability REAL NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
            + " tab INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + " option_choice TEXT, expire_time TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
            + " InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60,"
            + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 99,"
            + " MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
            + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(
        db,
        "CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    seedAccountsAndCatalog(db);
    Phase9Endgame.install(db);
    return db;
  }

  private static void seedAccountsAndCatalog(Database db) throws Exception {
    exec(db, "INSERT INTO account VALUES(1,'AccSeller',5000,0),(2,'AccBuyer',5000,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(101,1,'SellerMain',100000,5000,60,NULL,'now'),"
            + "(201,2,'BuyerMain',100000,5000,60,NULL,'now')");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount)"
            + " VALUES(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
  }

  private static void seedBlade(Database db, long charId, int slot, long serial) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES("
            + charId + "," + slot + "," + slot + "," + serial
            + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
  }

  private static long inventoryCountBySerial(Database db, long charId, long serial)
      throws Exception {
    return scalar(
        db,
        "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND item_serial=?",
        charId,
        serial);
  }

  private static Clock fixedClock(long epochSec) {
    return Clock.fixed(Instant.ofEpochSecond(epochSec), ZoneOffset.UTC);
  }

  private static Phase9Wire.Shape shapeOf(int opcode) {
    return Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == opcode)
        .findFirst()
        .orElseThrow();
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shapeOf(opcode), List.of(fields)));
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

  private static long statusOf(Packet reply) {
    return new PacketReader(reply.body()).u32();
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

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingAction action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(message + "，但抛出非预期异常: " + unexpected, unexpected);
    }
    throw new AssertionError("FAIL: " + message);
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
