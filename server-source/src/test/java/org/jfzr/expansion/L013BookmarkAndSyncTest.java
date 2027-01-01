// 【模块职责】验证 L013 0x12A6 收藏风控与 0x9FB5/0xA78D 登录同步编码器的端到端行为与二进制往返一致性。
// 【上下游】直接测试 L013BookmarkGuardHandler、L013SyncItemCollectionCodec 与 L013PartialCrestSnapshotBuilder。
// 【线程模型与不变量】仅使用临时目录与隔离 SQLite 库；不修改生产库或存量共享源码。
// 【修改后的验证入口】执行 python3 server-source/build.py 后编译并运行本类 main 方法。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013BookmarkGuardHandler;
import org.jfzr.expansion.l013.L013BookmarkGuardHandler.Outcome;
import org.jfzr.expansion.l013.L013BookmarkGuardHandler.RejectReason;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder;
import org.jfzr.expansion.l013.L013PartialCrestSnapshotBuilder.CrestInfo;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec;
import org.jfzr.expansion.l013.L013SyncItemCollectionCodec.ItemCollectionEntry;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L013BookmarkAndSyncTest {
  private static int assertions;

  private static final class MutableClock extends Clock {
    private long epochMillis = 1_730_000_000_000L;

    void advanceMillis(long delta) {
      epochMillis += delta;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(epochMillis);
    }
  }

  private L013BookmarkAndSyncTest() {}

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013 assertion failed: " + label);
    }
    assertions++;
  }

  private static void prepareCatalog(Path root) throws Exception {
    Path sdb = Files.createDirectories(root.resolve("Common/Database"));
    StringBuilder petXml = new StringBuilder("<allm><Collections>");
    for (int i = 1; i <= 130; i++) {
      petXml
          .append("<item><Id value=\"Pet_")
          .append(i)
          .append("\"/><TargetItemIds><item value=\"Item_Pet_")
          .append(i)
          .append("\"/></TargetItemIds></item>");
    }
    petXml.append("<item><Id value=\"SharedId\"/></item>");
    petXml.append("</Collections></allm>");
    Files.writeString(sdb.resolve("PetCollectionInfo_CN.xml"), petXml.toString());

    String transformXml =
        "<allm><Collections>"
            + "<item><Id value=\"SharedId\"/></item>"
            + "<item><Id value=\"Transform_Alpha\"/></item>"
            + "</Collections></allm>";
    Files.writeString(sdb.resolve("TransformCollectionInfo_CN.xml"), transformXml);
  }

  private static Database openTestDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, 'l013_acc', 'x')");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(101, 1, 0, 'HeroOne', 1, 70, 0)");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(102, 1, 1, 'HeroAlt', 2, 65, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER, category TEXT, collection_id TEXT,"
              + " PRIMARY KEY(account_id, category, collection_id))");
    }
    return db;
  }

  private static void testFictionalIdAndCategoryIsolation(Database db, String root)
      throws Exception {
    MutableClock clock = new MutableClock();
    L013BookmarkGuardHandler handler = new L013BookmarkGuardHandler(50, 100, 1000L, clock);

    // P06: Fictional ID must be rejected
    Outcome fake = handler.mark(db, 1L, root, "NoSuchCollection_999", true);
    check(!fake.accepted() && fake.reason() == RejectReason.UNKNOWN_COLLECTION_ID, "reject fake");
    check(L013BookmarkGuardHandler.listBookmarks(db, 1L).isEmpty(), "fake does not write DB");

    // Packet-level rejection returns 0x16D2 with status=1
    byte[] c2sFake =
        new PacketWriter().bytes(RoleListBuilder.wstr("NoSuchCollection_999")).u8(1).toByteArray();
    Packet reply = handler.handlePacket(db, 1L, root, c2sFake);
    check(reply.opcode() == 0x16D2, "reply opcode 0x16D2");
    PacketReader rr = new PacketReader(reply.body());
    check(rr.u32() == 1L, "fake packet status=1");
    check(rr.u8() == 1, "fake packet isBookMark=1");
    check(rr.u32() == OpcodeHash.hash("NoSuchCollection_999"), "fake packet hash");
    check(rr.remaining() == 0, "fake packet exact length");

    // Cross-category collision: unqualified SharedId is ambiguous and rejected
    Outcome ambig = handler.mark(db, 1L, root, "SharedId", true);
    check(
        !ambig.accepted() && ambig.reason() == RejectReason.AMBIGUOUS_COLLECTION_ID,
        "reject ambiguous id");

    // Explicit category keys coexist cleanly without collision
    Outcome petShared =
        handler.mark(db, 1L, root, CollectionPassiveService.Category.PET, "SharedId", true);
    Outcome transformShared =
        handler.mark(db, 1L, root, CollectionPassiveService.Category.TRANSFORM, "SharedId", true);
    check(petShared.accepted() && "PET:SharedId".equals(petShared.storageKey()), "PET:SharedId");
    check(
        transformShared.accepted() && "TRANSFORM:SharedId".equals(transformShared.storageKey()),
        "TRANSFORM:SharedId");
    check(
        L013BookmarkGuardHandler.listBookmarks(db, 1L)
            .equals(List.of("PET:SharedId", "TRANSFORM:SharedId")),
        "both category keys persisted");

    // Clean up both
    check(
        handler
            .mark(db, 1L, root, CollectionPassiveService.Category.PET, "SharedId", false)
            .accepted(),
        "unmark PET:SharedId");
    check(
        handler
            .mark(db, 1L, root, CollectionPassiveService.Category.TRANSFORM, "SharedId", false)
            .accepted(),
        "unmark TRANSFORM:SharedId");
    check(L013BookmarkGuardHandler.listBookmarks(db, 1L).isEmpty(), "cleaned up");
  }

  private static void testCap50AndUnmarkRelease(Database db, String root) throws Exception {
    MutableClock clock = new MutableClock();
    L013BookmarkGuardHandler handler = new L013BookmarkGuardHandler(50, 500, 1000L, clock);

    // P07: Attempt 125 valid bookmarks -> only first 50 succeed, 51..125 rejected
    for (int i = 1; i <= 125; i++) {
      Outcome out = handler.mark(db, 1L, root, "Pet_" + i, true);
      if (i <= 50) {
        check(out.accepted() && out.activeCount() == i, "accept bookmark #" + i);
      } else {
        check(
            !out.accepted()
                && out.reason() == RejectReason.BOOKMARK_LIMIT_EXCEEDED
                && out.activeCount() == 50,
            "reject overflow bookmark #" + i);
      }
    }

    List<String> persisted = L013BookmarkGuardHandler.listBookmarks(db, 1L);
    check(persisted.size() == 50, "strictly capped at 50 rows");
    check(persisted.contains("PET:Pet_1") && persisted.contains("PET:Pet_50"), "original 50 kept");
    check(!persisted.contains("PET:Pet_51"), "51st not stored");

    // Idempotent re-mark at cap succeeds without consuming extra slot
    Outcome remark = handler.mark(db, 1L, root, "Pet_1", true);
    check(remark.accepted() && remark.activeCount() == 50, "idempotent remark at cap");

    // Unmark releases slot idempotently (double unmark also succeeds)
    Outcome unmark1 = handler.mark(db, 1L, root, "Pet_1", false);
    Outcome unmark2 = handler.mark(db, 1L, root, "Pet_1", false);
    check(unmark1.accepted() && unmark1.activeCount() == 49, "unmark frees slot");
    check(unmark2.accepted() && unmark2.activeCount() == 49, "double unmark idempotent");

    // Now 51st can take the freed slot, and 52nd is again rejected
    Outcome slotTaken = handler.mark(db, 1L, root, "Pet_51", true);
    Outcome overflowAgain = handler.mark(db, 1L, root, "Pet_52", true);
    check(slotTaken.accepted() && slotTaken.activeCount() == 50, "freed slot reused");
    check(
        !overflowAgain.accepted() && overflowAgain.reason() == RejectReason.BOOKMARK_LIMIT_EXCEEDED,
        "cap enforced again after reuse");
  }

  private static void testRateLimitSlidingWindow(Database db, String root) throws Exception {
    MutableClock clock = new MutableClock();
    L013BookmarkGuardHandler handler = new L013BookmarkGuardHandler(50, 3, 1000L, clock);

    // First 3 requests within 1000ms allowed
    check(handler.mark(db, 1L, root, "Pet_51", false).accepted(), "rate req 1");
    clock.advanceMillis(200L);
    check(handler.mark(db, 1L, root, "Pet_50", false).accepted(), "rate req 2");
    clock.advanceMillis(200L);
    check(handler.mark(db, 1L, root, "Pet_49", false).accepted(), "rate req 3");

    // 4th request at t=400ms rejected by sliding window
    Outcome throttled = handler.mark(db, 1L, root, "Pet_48", false);
    check(!throttled.accepted() && throttled.reason() == RejectReason.RATE_LIMITED, "rate limited");

    // Advance past t=1000ms so req 1 expires
    clock.advanceMillis(700L);
    Outcome recovered = handler.mark(db, 1L, root, "Pet_48", false);
    check(recovered.accepted(), "rate window recovered after expiry");
  }

  private static void seedCollectionAndCrestState(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement psCol =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                    + " VALUES(?,?,?)");
        PreparedStatement psTrait =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO p9_traits(owner,k,v) VALUES(?,?,?)")) {
      // Registered collections: Pet_2 (also bookmarked), Pet_100 (registered only), Crest_Alpha
      psCol.setLong(1, 1L);
      psCol.setString(2, "PET");
      psCol.setString(3, "Pet_2");
      psCol.executeUpdate();

      psCol.setLong(1, 1L);
      psCol.setString(2, "PET");
      psCol.setString(3, "Pet_100");
      psCol.executeUpdate();

      psCol.setLong(1, 1L);
      psCol.setString(2, "CREST");
      psCol.setString(3, "Crest_Alpha");
      psCol.executeUpdate();

      // Character 101 traits: Crest_Alpha unlocked+enhanced+grown, Crest_Beta unlocked+enhanced
      psTrait.setLong(1, 101L);
      psTrait.setString(2, "crest:Crest_Alpha");
      psTrait.setInt(3, 1);
      psTrait.executeUpdate();

      psTrait.setLong(1, 101L);
      psTrait.setString(2, "enhance:Crest_Alpha");
      psTrait.setInt(3, 7);
      psTrait.executeUpdate();

      psTrait.setLong(1, 101L);
      psTrait.setString(2, "growth:Crest_Alpha");
      psTrait.setInt(3, 3);
      psTrait.executeUpdate();

      psTrait.setLong(1, 101L);
      psTrait.setString(2, "crest:Crest_Beta");
      psTrait.setInt(3, 1);
      psTrait.executeUpdate();

      psTrait.setLong(1, 101L);
      psTrait.setString(2, "enhance:Crest_Beta");
      psTrait.setInt(3, 4);
      psTrait.executeUpdate();
    }
  }

  private static void testSync0x9FB5AndChunking(Database db) throws Exception {
    Packet packet = L013SyncItemCollectionCodec.buildPacket(db, 1L);
    check(packet.opcode() == 0x9FB5, "0x9FB5 opcode");
    check(
        packet.bodyLength() <= L013SyncItemCollectionCodec.DEFAULT_MAX_PACKET_BYTES,
        "0x9FB5 bounded size");

    List<ItemCollectionEntry> decoded = L013SyncItemCollectionCodec.decode(packet);
    // Re-encode must be 0-byte deviation identical
    Packet reencoded = L013SyncItemCollectionCodec.encode(decoded);
    check(Arrays.equals(packet.body(), reencoded.body()), "0x9FB5 0-byte roundtrip");

    // Verify registered+bookmarked (PET:Pet_2), registered-only (PET:Pet_100), bookmarked-only (PET:Pet_3)
    ItemCollectionEntry pet2 = findCollection(decoded, "PET:Pet_2");
    ItemCollectionEntry pet100 = findCollection(decoded, "PET:Pet_100");
    ItemCollectionEntry pet3 = findCollection(decoded, "PET:Pet_3");
    check(pet2 != null && pet2.registered() && pet2.bookmarked(), "Pet_2 registered+bookmarked");
    check(pet100 != null && pet100.registered() && !pet100.bookmarked(), "Pet_100 registered only");
    check(pet3 != null && !pet3.registered() && pet3.bookmarked(), "Pet_3 bookmarked only");

    // Tight packet size cap forces chunking; every chunk <= 512 bytes, union == full list
    List<Packet> chunks = L013SyncItemCollectionCodec.buildPackets(db, 1L, 512);
    check(chunks.size() > 1, "chunked into multiple packets under 512B limit");
    List<ItemCollectionEntry> reassembled = new ArrayList<>();
    for (Packet chunk : chunks) {
      check(chunk.bodyLength() <= 512, "each 0x9FB5 chunk <= 512 bytes");
      reassembled.addAll(L013SyncItemCollectionCodec.decode(chunk));
    }
    check(reassembled.equals(decoded), "chunked reassembly matches full snapshot");
  }

  private static void testPartialCrest0xA78D(Database db) throws Exception {
    // P08: 0xA78D must contain non-empty CrestInfos with enhance/growth state
    Packet packet =
        L013PartialCrestSnapshotBuilder.buildPacket(db, 1L, 101L, "l013_acc", "HeroOne");
    check(packet.opcode() == 0xA78D, "0xA78D opcode");
    check(
        packet.bodyLength() <= L013PartialCrestSnapshotBuilder.DEFAULT_MAX_PACKET_BYTES,
        "0xA78D bounded size");

    L013PartialCrestSnapshotBuilder.Snapshot decoded =
        L013PartialCrestSnapshotBuilder.decode(packet);
    check("l013_acc".equals(decoded.accountId()), "0xA78D AccountId");
    check("HeroOne".equals(decoded.playerId()), "0xA78D PlayerId");
    check(decoded.crestInfos().size() == 2, "0xA78D non-empty CrestInfos size=2");

    CrestInfo alpha = decoded.crestInfos().get(0);
    CrestInfo beta = decoded.crestInfos().get(1);
    check(
        "Crest_Alpha".equals(alpha.crestId())
            && alpha.unlockCount() == 1
            && alpha.enhanceLevel() == 7
            && alpha.growthStage() == 3,
        "Crest_Alpha state");
    check(
        "Crest_Beta".equals(beta.crestId())
            && beta.unlockCount() == 1
            && beta.enhanceLevel() == 4
            && beta.growthStage() == 0,
        "Crest_Beta state");

    // 0-byte deviation roundtrip
    Packet reencoded = L013PartialCrestSnapshotBuilder.encode(decoded);
    check(Arrays.equals(packet.body(), reencoded.body()), "0xA78D 0-byte roundtrip");

    // Packet size bound enforcement
    boolean rejectedOversize = false;
    try {
      L013PartialCrestSnapshotBuilder.encode(decoded, 40);
    } catch (IllegalArgumentException expected) {
      rejectedOversize = true;
    }
    check(rejectedOversize, "0xA78D rejects packet exceeding maxPacketBytes");
  }

  private static void testCrossLoginAndCharacterSwitch(Path dbPath) throws Exception {
    // Re-open fresh Database handle to simulate re-login and character switch (101 -> 102)
    try (Database reloginDb =
        new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      Packet syncAfterRelogin = L013SyncItemCollectionCodec.buildPacket(reloginDb, 1L);
      List<ItemCollectionEntry> items = L013SyncItemCollectionCodec.decode(syncAfterRelogin);
      Set<String> bookmarkedKeys = new HashSet<>();
      for (ItemCollectionEntry entry : items) {
        if (entry.bookmarked()) {
          bookmarkedKeys.add(entry.storageKey());
        }
      }
      check(bookmarkedKeys.size() == 46, "all 46 remaining bookmarks survive relogin");
      check(findCollection(items, "PET:Pet_100") != null, "registered collection survives relogin");

      // Alt character 102 on same account still sees account-wide Crest_Alpha from p4_account_collection
      Packet altCrestPacket =
          L013PartialCrestSnapshotBuilder.buildPacket(reloginDb, 1L, 102L, "l013_acc", "HeroAlt");
      L013PartialCrestSnapshotBuilder.Snapshot altSnap =
          L013PartialCrestSnapshotBuilder.decode(altCrestPacket);
      check("HeroAlt".equals(altSnap.playerId()), "alt character name");
      check(
          altSnap.crestInfos().size() == 1
              && "Crest_Alpha".equals(altSnap.crestInfos().get(0).crestId()),
          "alt character receives account-unlocked Crest_Alpha");
    }
  }

  private static ItemCollectionEntry findCollection(
      List<ItemCollectionEntry> list, String storageKey) {
    for (ItemCollectionEntry entry : list) {
      if (entry.storageKey().equals(storageKey)) {
        return entry;
      }
    }
    return null;
  }

  private static void testConcurrentMarkWithWriteTxn(Database db, String root) throws Exception {
    L013BookmarkGuardHandler handler =
        new L013BookmarkGuardHandler(50, 1000, 1000L, Clock.systemUTC());
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      // 1) 8 线程跨账号并发 mark()，验证 WriteTxn BEGIN IMMEDIATE 无 SQLITE_BUSY
      CyclicBarrier crossBarrier = new CyclicBarrier(threads);
      AtomicInteger crossAccepted = new AtomicInteger();
      AtomicInteger crossBusyErrors = new AtomicInteger();
      List<Future<?>> crossFutures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final long accId = 1001L + i;
        final String itemId = "Pet_" + (i + 1);
        crossFutures.add(
            pool.submit(
                () -> {
                  try {
                    crossBarrier.await(5, TimeUnit.SECONDS);
                    Outcome out = handler.mark(db, accId, root, itemId, true);
                    if (out.accepted()) {
                      crossAccepted.incrementAndGet();
                    }
                  } catch (SQLException ex) {
                    if (ex.getMessage() != null && ex.getMessage().contains("SQLITE_BUSY")) {
                      crossBusyErrors.incrementAndGet();
                    }
                    throw new RuntimeException(ex);
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : crossFutures) {
        f.get(15, TimeUnit.SECONDS);
      }
      check(
          crossAccepted.get() == threads && crossBusyErrors.get() == 0,
          "8-thread cross-account mark accepted=8 busyErrors=0");

      // 2) 单账号 8 线程并发写入 80 个收藏，验证严格 <= 50 且 busyErrors=0
      CyclicBarrier capBarrier = new CyclicBarrier(threads);
      AtomicInteger capAccepted = new AtomicInteger();
      AtomicInteger capRejected = new AtomicInteger();
      AtomicInteger capBusyErrors = new AtomicInteger();
      List<Future<?>> capFutures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final int start = t * 10 + 1;
        capFutures.add(
            pool.submit(
                () -> {
                  try {
                    capBarrier.await(5, TimeUnit.SECONDS);
                    for (int k = 0; k < 10; k++) {
                      Outcome out = handler.mark(db, 2001L, root, "Pet_" + (start + k), true);
                      if (out.accepted()) {
                        capAccepted.incrementAndGet();
                      } else if (out.reason() == RejectReason.BOOKMARK_LIMIT_EXCEEDED) {
                        capRejected.incrementAndGet();
                      }
                    }
                  } catch (SQLException ex) {
                    if (ex.getMessage() != null && ex.getMessage().contains("SQLITE_BUSY")) {
                      capBusyErrors.incrementAndGet();
                    }
                    throw new RuntimeException(ex);
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : capFutures) {
        f.get(15, TimeUnit.SECONDS);
      }
      int persisted = L013BookmarkGuardHandler.listBookmarks(db, 2001L).size();
      check(capBusyErrors.get() == 0, "single-account concurrent cap busyErrors=0");
      check(capAccepted.get() == 50 && capRejected.get() == 30, "concurrent cap 50/30 split");
      check(persisted == 50, "single-account concurrent persisted <= 50 (exact 50)");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testRateWindowExpiredBucketCleanup(Database db, String root)
      throws Exception {
    MutableClock clock = new MutableClock();
    L013BookmarkGuardHandler handler = new L013BookmarkGuardHandler(50, 10, 1000L, clock);
    int totalAccounts = L013BookmarkGuardHandler.RATE_WINDOW_PRUNE_THRESHOLD + 100;
    for (int i = 0; i < totalAccounts; i++) {
      handler.mark(db, 10_000L + i, root, "NoSuchCollection_Prune", true);
    }
    check(
        handler.trackedRateWindowCount() == totalAccounts,
        "rateWindows tracks active accounts before expiry");

    // 推进时钟使全部历史窗口过期，再次请求触发惰性清理并移除空桶
    clock.advanceMillis(1001L);
    handler.mark(db, 99_999L, root, "NoSuchCollection_Prune", true);
    check(
        handler.trackedRateWindowCount() == 1,
        "expired empty buckets pruned from rateWindows leaving only active account");
  }

  private static void testMalformedPacketReturnsErrorReply(Database db, String root)
      throws Exception {
    L013BookmarkGuardHandler handler = new L013BookmarkGuardHandler();
    byte[][] malformedPayloads =
        new byte[][] {
          new byte[] {0x05, 0x00, 0x41},
          new byte[0],
          RoleListBuilder.wstr("Pet_1")
        };
    for (int i = 0; i < malformedPayloads.length; i++) {
      Packet reply = handler.handlePacket(db, 1L, root, malformedPayloads[i]);
      check(reply.opcode() == 0x16D2, "malformed[" + i + "] opcode 0x16D2");
      PacketReader rr = new PacketReader(reply.body());
      check(rr.u32() == 1L, "malformed[" + i + "] status=1");
      check(rr.u8() == 0, "malformed[" + i + "] isBookMark=0");
      check(rr.u32() == OpcodeHash.hash(""), "malformed[" + i + "] empty hash");
      check(rr.remaining() == 0, "malformed[" + i + "] exact length");
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l013-test-");
    Path dbPath = tempDir.resolve("l013.db");
    prepareCatalog(tempDir);
    String root = tempDir.toString();
    Database db = openTestDb(dbPath);

    testFictionalIdAndCategoryIsolation(db, root);
    testCap50AndUnmarkRelease(db, root);
    testRateLimitSlidingWindow(db, root);
    testConcurrentMarkWithWriteTxn(db, root);
    testRateWindowExpiredBucketCleanup(db, root);
    testMalformedPacketReturnsErrorReply(db, root);
    seedCollectionAndCrestState(db);
    testSync0x9FB5AndChunking(db);
    testPartialCrest0xA78D(db);
    testCrossLoginAndCharacterSwitch(dbPath);

    System.out.println("L013BookmarkAndSyncTest PASSED (" + assertions + " assertions)");
  }
}
