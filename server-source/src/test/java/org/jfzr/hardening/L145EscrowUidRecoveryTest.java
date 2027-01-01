// 【职责】验证停服重启后全托管表 UID 扫描防冲突，以及 1000 笔混合拍卖到期/满包取消与邮件 UID 碰撞自动避让。
// 【输入输出】使用隔离临时 SQLite 库调用 StockInventoryTransactions、Phase9Auction 与 MailService。
// 【不变量】重启后新分配 UID 严格大于全部托管表最大值且 < SPLIT_UID_FLOOR；1000 笔挂单终态 0 孤儿、0 丢件、0 双发、元数据完整。
// 【验证】编译后运行 org.jfzr.hardening.L145EscrowUidRecoveryTest，全部断言通过即 PASS。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;

public final class L145EscrowUidRecoveryTest {
  private static final long SPLIT_UID_FLOOR = 0x6000000000000000L;
  private static final long BASE_SEC = 1_800_000_000L;
  private static final int SELLER_COUNT = 40;
  private static final int LISTINGS_PER_SELLER = 25;
  private static final int TOTAL_LISTINGS = SELLER_COUNT * LISTINGS_PER_SELLER;
  private static final long ACTIVE_BIDDER_ID = 500L;
  private static final long INACTIVE_BIDDER_ID = 501L;
  private static final long BYSTANDER_ID = 502L;

  private record TrackedListing(
      long listingId,
      long sellerId,
      long recipientId,
      long initialUid,
      String expectedSourceKey,
      String kind,
      boolean collided,
      boolean hasMetadata) {}

  private L145EscrowUidRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    scenarioRestartUidScanAcrossAllEscrowTables();
    scenarioExtendedRecoveryTablesAndSerialSeqSync();
    scenarioMissingEscrowTablesSkippedSafely();
    scenarioThousandListingsMixedExpiryCancelCollisionAndReplay();
    System.out.println("PASS L145EscrowUidRecoveryTest");
  }

  private static void scenarioRestartUidScanAcrossAllEscrowTables() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-uid-restart-");
    try (Database db = openFullFixture(dir, "uid-restart.db")) {
      Set<Long> occupied = new HashSet<>();
      try (Connection conn = db.open()) {
        insertInventoryItem(conn, 1L, 0, 1001L, "Equip_Blade_01", 10L);
        occupied.add(1001L);

        // 1) auction_listings 持有最大 UID
        seedAuctionListingUid(conn, 1L, 800_000L);
        occupied.add(800_000L);
        resetUidSequence();
        long afterAuction = invokeAllocateUid(conn);
        require(afterAuction == 800_001L, "expected > auction_listings max 800000, got " + afterAuction);

        // 2) mail_attachments 持有最大 UID
        seedHeldMailAttachment(conn, BYSTANDER_ID, 900_000L, 10_001L);
        occupied.add(900_000L);
        resetUidSequence();
        long afterMail = invokeAllocateUid(conn);
        require(afterMail == 900_001L, "expected > mail_attachments max 900000, got " + afterMail);

        // 3) trade_escrow_items 持有最大 UID
        seedTradeEscrowUid(conn, 1L, 1_000_000L);
        occupied.add(1_000_000L);
        resetUidSequence();
        long afterTrade = invokeAllocateUid(conn);
        require(afterTrade == 1_000_001L, "expected > trade_escrow_items max 1000000, got " + afterTrade);

        // 4) economy_auction_escrow 持有最大 UID，并注入 >= SPLIT_UID_FLOOR 的高位值验证上界过滤
        seedMaterialEscrowUid(conn, 1L, 1_050_000L);
        seedHeldMailAttachment(conn, BYSTANDER_ID, SPLIT_UID_FLOOR + 77L, 10_002L);
        occupied.add(1_050_000L);
        occupied.add(SPLIT_UID_FLOOR + 77L);
        resetUidSequence();

        // 停服重启后连续分配 1000 个新 UID，验证 0% 碰撞、严格递增、受 < SPLIT_UID_FLOOR 约束
        long prev = 1_050_000L;
        for (int i = 0; i < 1000; i++) {
          long allocated = invokeAllocateUid(conn);
          require(allocated > prev && allocated < SPLIT_UID_FLOOR,
              "allocated UID out of bounds at step " + i + ": " + allocated);
          require(!occupied.contains(allocated), "UID collided with held escrow UID: " + allocated);
          occupied.add(allocated);
          prev = allocated;
        }
      }
      System.out.println("PASS scenarioRestartUidScanAcrossAllEscrowTables (1000 allocs, 0 collisions)");
    }
  }

  private static void scenarioExtendedRecoveryTablesAndSerialSeqSync() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-extended-uid-scan-");
    try (Database db = openFullFixture(dir, "extended-uid-scan.db")) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS p14_salvage_recovery ("
            + "ticket INTEGER PRIMARY KEY AUTOINCREMENT, uid INTEGER NOT NULL UNIQUE, "
            + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS track2_merchant_sale ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, vendor TEXT NOT NULL, "
            + "sold_for INTEGER NOT NULL, original_instance INTEGER NOT NULL, was_full INTEGER NOT NULL, "
            + "original_tab INTEGER NOT NULL, original_slot INTEGER NOT NULL, item_id TEXT NOT NULL, "
            + "item_row_id INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL, "
            + "grade TEXT, durability REAL, enhance_level INTEGER NOT NULL, amount INTEGER NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS economy_escrow_given_name ("
            + "item_uid INTEGER PRIMARY KEY, given_name TEXT NOT NULL, updated_at INTEGER NOT NULL) STRICT");
        InventorySerialAllocator.ensureSchema(conn);

        insertInventoryItem(conn, 1L, 0, 1001L, "Equip_Blade_01", 10L);

        // 1) p14_salvage_recovery 持有更高 item_serial（并注入 >= SPLIT_UID_FLOOR 验证上界过滤）
        st.execute("INSERT INTO p14_salvage_recovery(uid,character_id,item_serial,item_serial_hi) "
            + "VALUES(1200000,1,1200000,0)");
        long highSentinel = SPLIT_UID_FLOOR + 99L;
        st.execute("INSERT INTO p14_salvage_recovery(uid,character_id,item_serial,item_serial_hi) "
            + "VALUES(" + highSentinel + ",1," + (highSentinel & 0xFFFFFFFFL) + ","
            + ((highSentinel >>> 32) & 0xFFFFFFFFL) + ")");
        resetUidSequence();
        long afterSalvage = invokeAllocateUid(conn);
        require(afterSalvage == 1_200_001L,
            "expected > p14_salvage_recovery max 1200000, got " + afterSalvage);
        require(readSerialSeq(conn) >= afterSalvage + 1L,
            "item_serial_seq must advance past salvage allocation: " + readSerialSeq(conn));

        // 2) track2_merchant_sale(was_full=1 与 was_full=0) 持有更高序列号
        st.execute("INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,"
            + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,"
            + "enhance_level,amount) VALUES(1,'VendorA',100,1,1,0,0,'Equip_Blade_01',10,1300000,0,"
            + "'RARE',100.0,0,1)");
        resetUidSequence();
        long afterMerchantFull = invokeAllocateUid(conn);
        require(afterMerchantFull == 1_300_001L,
            "expected > track2_merchant_sale(was_full=1) max 1300000, got " + afterMerchantFull);
        require(readSerialSeq(conn) >= afterMerchantFull + 1L,
            "item_serial_seq must advance past merchant was_full=1 allocation");

        st.execute("INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,"
            + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,durability,"
            + "enhance_level,amount) VALUES(1,'VendorA',100,2,0,0,1,'Equip_Blade_01',10,1350000,0,"
            + "'RARE',100.0,0,1)");
        resetUidSequence();
        long afterMerchantUnsettled = invokeAllocateUid(conn);
        require(afterMerchantUnsettled == 1_350_001L,
            "expected > track2_merchant_sale(was_full=0) max 1350000, got " + afterMerchantUnsettled);

        // 3) economy_escrow_given_name 持有更高 item_uid
        st.execute("INSERT INTO economy_escrow_given_name(item_uid,given_name,updated_at) "
            + "VALUES(1400000,'BladeOfDawn'," + BASE_SEC + ")");
        resetUidSequence();
        long afterGivenName = invokeAllocateUid(conn);
        require(afterGivenName == 1_400_001L,
            "expected > economy_escrow_given_name max 1400000, got " + afterGivenName);
        require(readSerialSeq(conn) >= afterGivenName + 1L,
            "item_serial_seq must advance past economy_escrow_given_name allocation");

        // 4) item_serial_seq 预置更高水位：返回值严格大于它，且同步推进；跨模块分配器零碰撞
        st.execute("UPDATE item_serial_seq SET next_serial=1500000 WHERE id=1");
        resetUidSequence();
        long afterSeq = invokeAllocateUid(conn);
        require(afterSeq == 1_500_001L,
            "expected > item_serial_seq watermark 1500000, got " + afterSeq);
        long syncedSeq = readSerialSeq(conn);
        require(syncedSeq == 1_500_002L,
            "expected item_serial_seq synced to 1500002, got " + syncedSeq);

        long otherAllocatorSerial = InventorySerialAllocator.nextLowSerial(conn);
        require(otherAllocatorSerial > afterSeq,
            "InventorySerialAllocator must not collide with StockInventoryTransactions UID: "
                + otherAllocatorSerial + " vs " + afterSeq);

        // 5) 64 位高位 item_serial_hi 扫描验证
        long high64Uid = (2L << 32) | 777L;
        st.execute("INSERT INTO p14_salvage_recovery(uid,character_id,item_serial,item_serial_hi) "
            + "VALUES(" + high64Uid + ",1,777,2)");
        resetUidSequence();
        long afterHigh64 = invokeAllocateUid(conn);
        require(afterHigh64 == high64Uid + 1L,
            "expected > 64-bit p14_salvage_recovery UID " + high64Uid + ", got " + afterHigh64);
        require(readSerialSeq(conn) == afterHigh64 + 1L,
            "item_serial_seq must advance monotonically for 64-bit UID");
      }
      System.out.println("PASS scenarioExtendedRecoveryTablesAndSerialSeqSync");
    }
  }

  private static void scenarioMissingEscrowTablesSkippedSafely() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-minimal-");
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.from(props));
        Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0)");
      insertInventoryItem(conn, 1L, 0, 4200L, "Equip_Blade_01", 10L);
      resetUidSequence();
      long next = invokeAllocateUid(conn);
      require(next == 4201L, "expected 4201 when optional escrow tables are absent, got " + next);
      System.out.println("PASS scenarioMissingEscrowTablesSkippedSafely");
    }
  }

  private static void scenarioThousandListingsMixedExpiryCancelCollisionAndReplay() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-1000-listings-");
    try (Database db = openFullFixture(dir, "thousand.db")) {
      seedScenarioCharacters(db);
      List<TrackedListing> tracked = createThousandMixedListings(db);
      require(tracked.size() == TOTAL_LISTINGS, "expected 1000 tracked listings");

      // 软删除异常竞拍方，使其竞拍的挂单在到期时进入流拍退回卖家分支
      exec(db, "UPDATE game_character SET delete_at='2026-01-01' WHERE id=" + INACTIVE_BIDDER_ID);

      // 满包取消 250 笔挂单（其中部分存在 mail_attachments HELD UID 碰撞与附魔/保底元数据）
      int cancelledCount = 0;
      for (TrackedListing item : tracked) {
        if ("CANCEL".equals(item.kind())) {
          fillSellerEquipmentBag(db, item.sellerId(), 900_000_000L + item.listingId() * 100L);
          Phase9Auction.Listing cancelled =
              Phase9Auction.cancelListing(db, item.sellerId(), item.listingId(), BASE_SEC + 500L);
          require("CANCELLED".equals(cancelled.status()), "expected CANCELLED for " + item.listingId());
          cancelledCount++;
        }
      }
      require(cancelledCount == 250, "expected 250 full-bag cancelled listings");

      // 第一批到期（1 天到期，包含前一半挂单）+ 模拟中途重启并重放
      long midTick = BASE_SEC + 86_400L + 10L;
      Phase9Auction.ExpiryReport wave1 = Phase9Auction.settleExpiredListings(db, midTick);
      resetUidSequence();
      Phase9Auction.ExpiryReport wave1Replay = Phase9Auction.settleExpiredListings(db, midTick);
      require(wave1Replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0L)),
          "mid-run replay must not duplicate deliveries: " + wave1Replay);

      // 第二批到期（2 天到期，处理剩余全部过期挂单）+ 重启重放
      long finalTick = BASE_SEC + 2 * 86_400L + 10L;
      Phase9Auction.ExpiryReport wave2 = Phase9Auction.settleExpiredListings(db, finalTick);
      resetUidSequence();
      Phase9Auction.ExpiryReport wave2Replay = Phase9Auction.settleExpiredListings(db, finalTick);
      require(wave2Replay.equals(new Phase9Auction.ExpiryReport(0, 0, 0L)),
          "final replay must be strictly idempotent: " + wave2Replay);

      int totalReturned = wave1.expiredReturned() + wave2.expiredReturned();
      int totalWon = wave1.wonSettled() + wave2.wonSettled();
      require(totalReturned == 500 && totalWon == 250,
          "expected 500 returned (250 unbid + 250 abnormal bidder) and 250 won, got returned="
              + totalReturned + " won=" + totalWon);

      verifyZeroOrphansDeliveriesAndMetadata(db, tracked);
      System.out.println("PASS scenarioThousandListingsMixedExpiryCancelCollisionAndReplay"
          + " (total=1000, orphans=0, returned=" + totalReturned + ", won=" + totalWon
          + ", fullBagCancelled=" + cancelledCount + ")");
    }
  }

  private static List<TrackedListing> createThousandMixedListings(Database db) throws Exception {
    List<TrackedListing> tracked = new ArrayList<>(TOTAL_LISTINGS);
    long serialCursor = 20_000L;
    long mailMilestoneCursor = 500_000L;
    for (int s = 0; s < SELLER_COUNT; s++) {
      long sellerId = 100L + s;
      for (int i = 0; i < LISTINGS_PER_SELLER; i++) {
        int globalIdx = s * LISTINGS_PER_SELLER + i;
        String kind = classifyListingKind(globalIdx);
        int durationDays = (globalIdx % 2 == 0) ? 1 : 2;
        boolean collided = (globalIdx % 5 == 0);
        boolean withMetadata = collided && (globalIdx % 10 == 0);
        long itemUid = serialCursor++;
        long rowId = seedListedEquipment(db, sellerId, i, itemUid, withMetadata);
        require(rowId > 0L, "failed to seed equipment row");

        long startBid = "UNBID".equals(kind) || "CANCEL".equals(kind) ? 100L : 200L;
        long buyout = "CANCEL".equals(kind) ? 5000L : 0L;
        Phase9Auction.Listing listed =
            Phase9Auction.listItem(db, sellerId, 0, i, 1, buyout, startBid, durationDays, BASE_SEC);
        if ("WON".equals(kind)) {
          Phase9Auction.placeBid(db, ACTIVE_BIDDER_ID, listed.listingId(), 250L, BASE_SEC + 100L);
        } else if ("ABNORMAL_BID".equals(kind)) {
          Phase9Auction.placeBid(db, INACTIVE_BIDDER_ID, listed.listingId(), 250L, BASE_SEC + 100L);
        }
        if (collided) {
          try (Connection conn = db.open()) {
            seedHeldMailAttachment(conn, BYSTANDER_ID, listed.itemUid(), mailMilestoneCursor++);
          }
        }
        long recipientId = "WON".equals(kind) ? ACTIVE_BIDDER_ID : sellerId;
        String sourceKey = expectedSourceKey(kind, listed.listingId());
        tracked.add(new TrackedListing(
            listed.listingId(), sellerId, recipientId, listed.itemUid(),
            sourceKey, kind, collided, withMetadata));
      }
    }
    return tracked;
  }

  private static String classifyListingKind(int globalIdx) {
    return switch (globalIdx % 4) {
      case 0 -> "UNBID";
      case 1 -> "WON";
      case 2 -> "ABNORMAL_BID";
      default -> "CANCEL";
    };
  }

  private static String expectedSourceKey(String kind, long listingId) {
    return switch (kind) {
      case "WON" -> "auction:win:" + listingId;
      case "CANCEL" -> "auction:cancel:" + listingId;
      default -> "auction:expire:" + listingId;
    };
  }

  private static void verifyZeroOrphansDeliveriesAndMetadata(
      Database db, List<TrackedListing> tracked) throws Exception {
    require(scalar(db, "SELECT count(*) FROM auction_listings WHERE status='ACTIVE'") == 0L,
        "orphan ACTIVE listings must be strictly 0");
    require(scalar(db, "SELECT count(*) FROM auction_listings WHERE status='EXPIRED'") == 500L,
        "expected 500 EXPIRED listings");
    require(scalar(db, "SELECT count(*) FROM auction_listings WHERE status='SOLD'") == 250L,
        "expected 250 SOLD listings");
    require(scalar(db, "SELECT count(*) FROM auction_listings WHERE status='CANCELLED'") == 250L,
        "expected 250 CANCELLED listings");

    Map<Long, Long> listingFinalUid = loadListingUids(db);
    Map<String, Long> deliveryMailIds = loadDeliveryMailIds(db);
    int collidedVerified = 0;
    int metadataVerified = 0;
    MailService mailService = new MailService(db);

    for (TrackedListing item : tracked) {
      String deliveryKey = item.recipientId() + "|" + item.expectedSourceKey();
      Long mailId = deliveryMailIds.get(deliveryKey);
      require(mailId != null, "missing idempotent delivery for " + deliveryKey);
      long finalUid = listingFinalUid.get(item.listingId());
      if (item.collided()) {
        require(finalUid != item.initialUid(),
            "colliding listing UID must be reallocated: listingId=" + item.listingId());
        require(scalar(db, "SELECT count(*) FROM mail_attachments WHERE mail_id=" + mailId
            + " AND item_uid=" + finalUid + " AND state='HELD'") == 1L,
            "mail_attachments must hold reallocated UID for listing " + item.listingId());
        require(scalar(db, "SELECT count(*) FROM mail_attachments WHERE item_uid=" + item.initialUid()
            + " AND state='HELD'") == 1L,
            "pre-existing bystander mail attachment must remain intact");
        collidedVerified++;
      }
      if (item.hasMetadata()) {
        // 清空目标收件人背包 0 号槽并领取邮件，验证附魔与双保底元数据随新 UID 完整恢复
        clearFirstSlotIfFull(db, item.recipientId());
        var claim = mailService.claimDetailed(item.recipientId(), mailId);
        require(claim.grants().size() == 1, "expected 1 restored item on mail claim");
        long restoredRowId = claim.grants().getFirst().item().id();
        require(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id="
            + restoredRowId + " AND enchant_id='ENCH_L145_" + item.initialUid() + "'") == 1L,
            "enchant metadata lost after UID reallocation for listing " + item.listingId());
        require(scalar(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id="
            + restoredRowId + " AND character_id=" + item.recipientId()) == 4L,
            "solo_enhance_blessing pity lost for listing " + item.listingId());
        require(scalar(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id="
            + restoredRowId + " AND item_uid=" + finalUid) == 7L,
            "economy_enhance_pity lost for listing " + item.listingId());
        metadataVerified++;
      }
    }
    require(collidedVerified == 200, "expected 200 collided listings verified, got " + collidedVerified);
    require(metadataVerified == 100, "expected 100 metadata listings verified, got " + metadataVerified);
    // 验证未产生重复投递：每个挂单精确对应 1 条 p4_mail_delivery 物品投递记录
    require(scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE source_key LIKE 'auction:expire:%' "
        + "OR source_key LIKE 'auction:win:%' OR source_key LIKE 'auction:cancel:%'") == TOTAL_LISTINGS,
        "item mail delivery count must equal 1000 with zero duplicates");
  }

  private static void seedScenarioCharacters(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "INSERT OR IGNORE INTO game_character(id,name,gold,dia,level) VALUES(?,?,?,?,60)")) {
      for (int s = 0; s < SELLER_COUNT; s++) {
        stmt.setLong(1, 100L + s);
        stmt.setString(2, "Seller_" + s);
        stmt.setLong(3, 100_000L);
        stmt.setLong(4, 0L);
        stmt.executeUpdate();
      }
      stmt.setLong(1, ACTIVE_BIDDER_ID);
      stmt.setString(2, "ActiveBidder");
      stmt.setLong(3, 500_000_000L);
      stmt.setLong(4, 0L);
      stmt.executeUpdate();

      stmt.setLong(1, INACTIVE_BIDDER_ID);
      stmt.setString(2, "InactiveBidder");
      stmt.setLong(3, 500_000_000L);
      stmt.setLong(4, 0L);
      stmt.executeUpdate();

      stmt.setLong(1, BYSTANDER_ID);
      stmt.setString(2, "Bystander");
      stmt.setLong(3, 10_000L);
      stmt.setLong(4, 0L);
      stmt.executeUpdate();
    }
  }

  private static long seedListedEquipment(
      Database db, long ownerId, int slot, long uid, boolean withMetadata) throws SQLException {
    try (Connection conn = db.open()) {
      long rowId = insertInventoryItem(conn, ownerId, slot, uid, "Equip_Blade_01", 10L);
      if (withMetadata) {
        try (PreparedStatement ench = conn.prepareStatement(
            "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
                + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
                + "market_product_id,applied_at) VALUES(?,?,0,?,'Scroll_Atk','RARE','ATK','PLUS',42.5,0.0,0,?)")) {
          ench.setLong(1, ownerId);
          ench.setLong(2, rowId);
          ench.setString(3, "ENCH_L145_" + uid);
          ench.setLong(4, BASE_SEC);
          ench.executeUpdate();
        }
        try (PreparedStatement solo = conn.prepareStatement(
            "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,4)")) {
          solo.setLong(1, rowId);
          solo.setLong(2, ownerId);
          solo.executeUpdate();
        }
        try (PreparedStatement pity = conn.prepareStatement(
            "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,9,7)")) {
          pity.setLong(1, rowId);
          pity.setLong(2, uid);
          pity.executeUpdate();
        }
      }
      return rowId;
    }
  }

  private static void fillSellerEquipmentBag(Database db, long sellerId, long baseSerial)
      throws SQLException {
    try (Connection conn = db.open()) {
      Set<Integer> used = new HashSet<>();
      try (PreparedStatement q = conn.prepareStatement(
          "SELECT slot_index FROM character_inventory WHERE character_id=? AND tab=0 AND equipped=0")) {
        q.setLong(1, sellerId);
        try (ResultSet rs = q.executeQuery()) {
          while (rs.next()) {
            used.add(rs.getInt(1));
          }
        }
      }
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        if (!used.contains(slot)) {
          insertInventoryItem(conn, sellerId, slot, baseSerial + slot, "Equip_Blade_01", 10L);
        }
      }
    }
  }

  private static void clearFirstSlotIfFull(Database db, long ownerId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement del = conn.prepareStatement(
            "DELETE FROM character_inventory WHERE id IN ("
                + "SELECT id FROM character_inventory WHERE character_id=? AND tab=0 AND equipped=0 LIMIT 1)")) {
      del.setLong(1, ownerId);
      del.executeUpdate();
    }
  }

  private static Database openFullFixture(Path dir, String fileName) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    Database db = new Database(dir.resolve(fileName).toString(), SoloBalance.from(props));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, "
          + "scope TEXT DEFAULT 'SHARED')");
      st.execute("INSERT INTO inventory_tab_map(tab_value,code) VALUES "
          + "(0,'EQUIPMENT_TAB'),(3,'MATERIAL_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'LOW', MaxStackCount INTEGER DEFAULT 99, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, "
          + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, "
          + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, "
          + "quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, "
          + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
          + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("CREATE TABLE solo_enhance_blessing ("
          + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity ("
          + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
          + "item_uid INTEGER NOT NULL UNIQUE,"
          + "level INTEGER NOT NULL CHECK(level BETWEEN 0 AND 20),"
          + "misses INTEGER NOT NULL CHECK(misses BETWEEN 0 AND 100)) STRICT");
      st.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow ("
          + "oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL UNIQUE,"
          + "item_id TEXT NOT NULL, qty INTEGER NOT NULL CHECK(qty BETWEEN 1 AND 12),"
          + "price INTEGER NOT NULL CHECK(price BETWEEN 1 AND 1000000), expires INTEGER NOT NULL,"
          + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL,"
          + "origin_uid INTEGER NOT NULL, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL) STRICT");
      st.execute("CREATE TABLE IF NOT EXISTS trade_sessions ("
          + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL,"
          + "target_name TEXT NOT NULL, status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL,"
          + "version INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + "offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS trade_escrow_items ("
          + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "trade_id TEXT NOT NULL REFERENCES trade_sessions(trade_id),"
          + "owner_id INTEGER NOT NULL, item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL,"
          + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL,"
          + "durability REAL NOT NULL, stack_count INTEGER NOT NULL CHECK(stack_count>0),"
          + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT,"
          + "tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL,"
          + "state TEXT NOT NULL CHECK(state IN ('HELD','SETTLED','RETURNED')),"
          + "UNIQUE(trade_id,item_uid))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice',50000,0,60),(502,'Bystander',10000,0,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES "
          + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010100',60,'RARE',1)");
      MailService.ensureSchema(conn);
      EnchantService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static long insertInventoryItem(
      Connection conn, long ownerId, int slot, long uid, String itemId, long itemRowId)
      throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level) VALUES(?,?,?,?,?,?,?,'RARE',100.0,1,0,0,7) RETURNING id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      stmt.setInt(3, slot);
      stmt.setLong(4, uid & 0xFFFFFFFFL);
      stmt.setLong(5, (uid >>> 32) & 0xFFFFFFFFL);
      stmt.setString(6, itemId);
      stmt.setLong(7, itemRowId);
      try (ResultSet rs = stmt.executeQuery()) {
        require(rs.next(), "failed to insert inventory item");
        return rs.getLong(1);
      }
    }
  }

  private static void seedAuctionListingUid(Connection conn, long sellerId, long uid)
      throws SQLException {
    String sql = "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,"
        + "category,grade,durability,item_level,stack_count,enhance_level,tab,origin_slot,"
        + "buyout_price,start_bid,created_at,expires_at,status) "
        + "VALUES(?,?,?,'Equip_Blade_01',10,'010100','RARE',100.0,60,1,7,0,0,500,100,?,?,'ACTIVE')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, sellerId);
      stmt.setLong(2, uid);
      stmt.setLong(3, uid);
      stmt.setLong(4, BASE_SEC);
      stmt.setLong(5, BASE_SEC + 86_400L);
      stmt.executeUpdate();
    }
  }

  private static void seedHeldMailAttachment(
      Connection conn, long ownerId, long uid, long milestone) throws SQLException {
    long mailId;
    try (PreparedStatement mail = conn.prepareStatement(
        "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
            + "VALUES(?,?,'PreExisting','PreExisting',?,0,'Equip_Blade_01',1) RETURNING id")) {
      mail.setLong(1, ownerId);
      mail.setLong(2, milestone);
      mail.setLong(3, BASE_SEC);
      try (ResultSet rs = mail.executeQuery()) {
        require(rs.next(), "failed to insert mail");
        mailId = rs.getLong(1);
      }
    }
    try (PreparedStatement att = conn.prepareStatement(
        "INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
            + "durability,stack_count,enhance_level,tab,origin_slot,state) "
            + "VALUES(?,?,?,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'HELD')")) {
      att.setLong(1, mailId);
      att.setLong(2, uid);
      att.setLong(3, uid);
      att.executeUpdate();
    }
  }

  private static void seedTradeEscrowUid(Connection conn, long ownerId, long uid)
      throws SQLException {
    try (PreparedStatement sess = conn.prepareStatement(
        "INSERT OR IGNORE INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,"
            + "status,first_confirmer_id,version,created_at,updated_at) "
            + "VALUES('trade-seed',?,502,'Bystander','OPEN',0,1,?,?)")) {
      sess.setLong(1, ownerId);
      sess.setLong(2, BASE_SEC);
      sess.setLong(3, BASE_SEC);
      sess.executeUpdate();
    }
    try (PreparedStatement esc = conn.prepareStatement(
        "INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
            + "grade,durability,stack_count,enhance_level,tab,origin_slot,state) "
            + "VALUES('trade-seed',?,?,?,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'HELD')")) {
      esc.setLong(1, ownerId);
      esc.setLong(2, uid);
      esc.setLong(3, uid);
      esc.executeUpdate();
    }
  }

  private static void seedMaterialEscrowUid(Connection conn, long sellerId, long uid)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "INSERT INTO economy_auction_escrow("
            + "oid,seller,item_uid,item_id,qty,price,expires,item_row_id,grade,durability,"
            + "origin_uid,tab,origin_slot) "
            + "VALUES(999,?,?,'Equip_Blade_01',1,500,?,10,'RARE',100.0,?,0,0)")) {
      stmt.setLong(1, sellerId);
      stmt.setLong(2, uid);
      stmt.setLong(3, BASE_SEC + 86_400L);
      stmt.setLong(4, uid);
      stmt.executeUpdate();
    }
  }

  private static long readSerialSeq(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
      require(rs.next(), "item_serial_seq row missing");
      return rs.getLong(1);
    }
  }

  private static void resetUidSequence() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Field seqField = cls.getDeclaredField("UID_SEQUENCE");
    seqField.setAccessible(true);
    AtomicLong seq = (AtomicLong) seqField.get(null);
    seq.set(0L);
  }

  private static long invokeAllocateUid(Connection conn) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Method allocate = cls.getDeclaredMethod("allocateInventoryUidInTx", Connection.class);
    allocate.setAccessible(true);
    return (Long) allocate.invoke(null, conn);
  }

  private static Map<Long, Long> loadListingUids(Database db) throws SQLException {
    Map<Long, Long> map = new HashMap<>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT listing_id, item_uid FROM auction_listings")) {
      while (rs.next()) {
        map.put(rs.getLong(1), rs.getLong(2));
      }
    }
    return map;
  }

  private static Map<String, Long> loadDeliveryMailIds(Database db) throws SQLException {
    Map<String, Long> map = new HashMap<>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT owner, source_key, mail_id FROM p4_mail_delivery")) {
      while (rs.next()) {
        map.put(rs.getLong(1) + "|" + rs.getString(2), rs.getLong(3));
      }
    }
    return map;
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "scalar query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
