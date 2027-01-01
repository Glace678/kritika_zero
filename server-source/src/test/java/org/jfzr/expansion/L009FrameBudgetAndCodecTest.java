/* 【模块职责】回归验证 L009 扩展包精确字节预算分片、安全 wstr 边界、三查预算回退与 IllegalArgumentException 显式错误回包。
 * 【上游入口与下游输出】创建独立临时 SQLite，测试 L009BlockListPartialPusher、L009FriendQueryHandler 与 L009FriendQueryCodec，并通过 FrameCodec.packetBuffer 实测成帧。
 * 【线程模型与不变量】单测独立临时库并在 finally 清理静态回调与临时文件，不触碰仓库持久化数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L009 分片、字节估算或异常回包逻辑后编译并运行本类 main 核验。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l009.L009BlockListPartialPusher;
import org.jfzr.expansion.l009.L009BlockListPartialPusher.DecodedBlockListChunk;
import org.jfzr.expansion.l009.L009FriendQueryCodec;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedBlockingEntry;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedBlockingList;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedFriendApplyInfos;
import org.jfzr.expansion.l009.L009FriendQueryCodec.DecodedFriendInfos;
import org.jfzr.expansion.l009.L009FriendQueryHandler;
import org.jfzr.expansion.l009.L009FriendQuotaAndFrameGuard;
import org.jfzr.expansion.l009.L009SocialPushBootstrap;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.social.community.FriendQueries.BlockingRecord;
import org.jfzr.social.community.FriendQueries.FriendApplyRecord;
import org.jfzr.social.community.FriendQueries.FriendRecord;

public final class L009FrameBudgetAndCodecTest {
  private static final byte[] EMPTY = new byte[0];
  private static final int MAX_FRAME = L009FriendQuotaAndFrameGuard.MAX_OUTBOUND_FRAME_BYTES;
  private static final int SAFE_BUDGET =
      L009FriendQuotaAndFrameGuard.DEFAULT_SAFE_FRAME_PAYLOAD_BYTES;

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;
  private final SessionManager sessions = new SessionManager();
  private final List<Packet> pushed = new CopyOnWriteArrayList<>();
  private final Session hero = makeSession(501, 9001L, "HeroAcct", "Town_01");

  private L009FrameBudgetAndCodecTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedBaseAccount();
    this.dao = new P12WaveStateDao(db);
    try (Connection conn = db.open()) {
      this.dao.ensureSchema(conn);
    }
    sessions.add(hero);
  }

  private void seedBaseAccount() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, "
              + "Id TEXT, ClassName TEXT)");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, ClassName) VALUES(1,10,'WARRIOR','剑魔')");
      st.execute("INSERT INTO account(id,login) VALUES(9001,'HeroAcct')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
              + "VALUES(501,9001,0,'HeroMain',10,70)");
    }
  }

  private static Session makeSession(int charId, long accountId, String login, String stage) {
    Session session = new Session("l009-budget-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.accountId(accountId);
    session.account(login);
    session.currentStage(stage);
    session.playerSerial(charId + 3000);
    return session;
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private void verifyFrameFits(Packet packet, String label) {
    int len = packet.body().length;
    check(len <= SAFE_BUDGET, label + " exceeds safe budget 60,000B: " + len);
    check(len <= MAX_FRAME, label + " exceeds hard limit 65,529B: " + len);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
    check(frame.length == len + FrameCodec.HEADER_LEN, label + " FrameCodec length mismatch");
  }

  private void testExactEstimatorsAndSafeWstr() {
    FriendRecord friend = new FriendRecord(601, 9101L, "PeerA", "剑魔", 65, "测试备注", 1_735_700_000_000L);
    OnlineCharacterPresence live =
        new OnlineCharacterPresence(601, "CH-01", "艾尔特里亚1线", "Town_01", 1001, true, 7);
    byte[] friendBytes = L009FriendQueryCodec.encodeFriendInfoItem(friend, Optional.of(live));
    check(
        L009FriendQueryCodec.estimateFriendInfoItemBytes(friend, Optional.of(live))
            == friendBytes.length,
        "FriendInfo item estimator mismatch");

    FriendApplyRecord apply = new FriendApplyRecord(1L, 9101L, 601, "PeerA", "剑魔", 65, 1_735_700_000_000L);
    byte[] applyBytes = L009FriendQueryCodec.encodeFriendApplyItem(apply);
    check(
        L009FriendQueryCodec.estimateFriendApplyItemBytes(apply) == applyBytes.length,
        "FriendApply item estimator mismatch");

    BlockingRecord block = new BlockingRecord(2L, 601, "PeerA", "剑魔", 65, "黑名单备注", 1_735_700_000_000L);
    byte[] blockBytes = L009FriendQueryCodec.encodeBlockingItem(block);
    check(
        L009FriendQueryCodec.estimateBlockingItemBytes(block) == blockBytes.length,
        "Blocking item estimator mismatch");

    Packet singleChunk = L009BlockListPartialPusher.encodeChunk("HeroAcct", "HeroMain", List.of(block));
    int expectedChunkBytes =
        L009BlockListPartialPusher.estimateChunkHeaderBytes("HeroAcct", "HeroMain")
            + L009BlockListPartialPusher.estimateMapEntryBytes(block);
    check(
        singleChunk.body().length == expectedChunkBytes,
        "0x3BF5 exact size mismatch: expected=" + expectedChunkBytes + " actual=" + singleChunk.body().length);

    String overflow = "x".repeat(65_535);
    expectIllegalArgument(
        () -> L009FriendQueryCodec.encodeBlockingItem(
            new BlockingRecord(3L, 602, "PeerB", "剑魔", 60, overflow, 0L)),
        "encodeBlockingItem must reject >65534 code unit wstr");
    expectIllegalArgument(
        () -> L009FriendQueryCodec.encodeFriendInfoItem(
            new FriendRecord(602, 9102L, overflow, "剑魔", 60, "", 0L), Optional.empty()),
        "encodeFriendInfoItem must reject >65534 code unit wstr");
    expectIllegalArgument(
        () -> L009FriendQueryCodec.encodeFriendApplyItem(
            new FriendApplyRecord(4L, 9102L, 602, overflow, "剑魔", 60, 0L)),
        "encodeFriendApplyItem must reject >65534 code unit wstr");
    expectIllegalArgument(
        () -> L009BlockListPartialPusher.encodeChunk(overflow, "HeroMain", List.of(block)),
        "0x3BF5 encodeChunk must reject >65534 AccountId");
  }

  private void testBlockListDynamicSlicing50And100LongMemos() {
    String memo600 = "&amp;".repeat(120);
    check(memo600.length() == 600, "600 code unit memo setup");
    verifyDynamicBlockListBatch(50, memo600);
    verifyDynamicBlockListBatch(100, memo600);

    // Dirty single entry with huge 40,000-unit memo must be truncated safely without crashing batch
    BlockingRecord dirty = new BlockingRecord(999L, 9999, "DirtyPeer", "剑魔", 50, "M".repeat(40_000), 1L);
    BlockingRecord clean = new BlockingRecord(1000L, 10000, "CleanPeer", "剑魔", 50, "ok", 2L);
    List<Packet> dirtyChunks =
        L009BlockListPartialPusher.encodeChunks("HeroAcct", "HeroMain", List.of(dirty, clean), 50);
    check(dirtyChunks.size() >= 1, "dirty entry batch must still emit valid chunks");
    Map<String, DecodedBlockingEntry> decodedDirty = new HashMap<>();
    for (Packet chunk : dirtyChunks) {
      verifyFrameFits(chunk, "0x3BF5 dirty fallback");
      decodedDirty.putAll(L009BlockListPartialPusher.decodeChunk(chunk.body()).entries());
    }
    check(decodedDirty.containsKey("DirtyPeer") && decodedDirty.containsKey("CleanPeer"),
        "dirty and clean entries must both be preserved");
    check(decodedDirty.get("DirtyPeer").memo().length() < 40_000,
        "dirty entry memo must be safely truncated");

    // Header exceeding MAX_OUTBOUND_FRAME_BYTES must fail fast with IllegalArgumentException
    expectIllegalArgument(
        () -> L009BlockListPartialPusher.encodeChunks(
            "A".repeat(20_000), "P".repeat(20_000), List.of(clean), 50),
        "0x3BF5 oversized header must throw IllegalArgumentException");
  }

  private void verifyDynamicBlockListBatch(int count, String memo600) {
    List<BlockingRecord> records = new ArrayList<>(count);
    for (int i = 1; i <= count; i++) {
      records.add(
          new BlockingRecord(
              i,
              2000 + i,
              String.format("LongBlk_%03d", i),
              "剑魔",
              60,
              memo600,
              1_735_700_000_000L + i));
    }
    List<Packet> chunks =
        L009BlockListPartialPusher.encodeChunks("HeroAcct", "HeroMain", records, 50);
    check(chunks.size() >= 2, count + " long-memo blocks must split into multiple chunks");
    Map<String, DecodedBlockingEntry> decodedAll = new HashMap<>();
    for (Packet chunk : chunks) {
      verifyFrameFits(chunk, "0x3BF5 long-memo batch=" + count);
      DecodedBlockListChunk decoded = L009BlockListPartialPusher.decodeChunk(chunk.body());
      decodedAll.putAll(decoded.entries());
    }
    check(decodedAll.size() == count, "lossless decode count mismatch for " + count);
    check(
        memo600.equals(decodedAll.get("LongBlk_001").memo())
            && memo600.equals(decodedAll.get(String.format("LongBlk_%03d", count)).memo()),
        "lossless 600-unit memo mismatch for " + count);
  }

  private void testThreeQueryBudgetProtection() throws Exception {
    String memo600 = "&amp;".repeat(120);
    seedFriendsAndBlocksAndApplies(memo600);

    // 1) 0xA6B6 -> 0x07F6: 100 friends with 600-unit memos -> smooth memo trimming preserves all 100
    Packet friendReply =
        L009FriendQueryHandler.query(
            dao, hero, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, EMPTY));
    verifyFrameFits(friendReply, "0x07F6 100 long-memo friends");
    DecodedFriendInfos decodedFriends = L009FriendQueryCodec.decodeFriendInfos(friendReply.body());
    check(decodedFriends.result() == 0, "0x07F6 result expected 0");
    check(decodedFriends.friends().size() == 100,
        "0x07F6 smooth memo trim should retain all 100 friends, actual=" + decodedFriends.friends().size());
    check(decodedFriends.friends().getFirst().memo().length() > 0
            && decodedFriends.friends().getFirst().memo().length() < 600,
        "0x07F6 memo should be smoothly trimmed");

    // 2) 0x1803 -> 0x54EF: oversized pending apply list -> budget-safe tail truncation
    Packet applyReply =
        L009FriendQueryHandler.query(
            dao, hero, new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_APPLY_INFOS, EMPTY));
    verifyFrameFits(applyReply, "0x54EF oversized apply list");
    DecodedFriendApplyInfos decodedApplies =
        L009FriendQueryCodec.decodeFriendApplyInfos(applyReply.body());
    check(decodedApplies.result() == 0, "0x54EF result expected 0");
    check(decodedApplies.sentRequests().size() > 0 && decodedApplies.sentRequests().size() < 700,
        "0x54EF should truncate tail within budget, actual=" + decodedApplies.sentRequests().size());

    // 3) 0x2427 -> 0x5D87 pure query(): budget-trimmed without 0x3BF5 side-effect push
    L009SocialPushBootstrap.install(
        sessions,
        (session, packet) -> pushed.add(packet),
        session -> new OnlineCharacterPresence(session.characterId(), "CH-01", "1线", "Town_01", 1, false, 0));
    pushed.clear();
    Packet pureBlockReply =
        L009FriendQueryHandler.query(
            dao, hero, new Packet(L009FriendQueryHandler.OP_REQ_BLOCKING_LIST, EMPTY));
    verifyFrameFits(pureBlockReply, "0x5D87 pure query");
    DecodedBlockingList pureDecoded = L009FriendQueryCodec.decodeBlockingList(pureBlockReply.body());
    check(pureDecoded.result() == 0 && pureDecoded.blockingLists().size() > 0
            && pureDecoded.blockingLists().size() < 100,
        "pure query 0x5D87 should return first slice within budget");
    check(pushed.isEmpty(), "pure query() must not emit 0x3BF5 overflow pushes");

    // 4) 0x2427 -> 0x5D87 via handle(): returns 0x5D87 first slice + pushes remaining via 0x3BF5
    pushed.clear();
    List<Packet> directReplies = new ArrayList<>();
    boolean handled =
        L009FriendQueryHandler.handle(
            dao,
            hero,
            new Packet(L009FriendQueryHandler.OP_REQ_BLOCKING_LIST, EMPTY),
            (s, p) -> directReplies.add(p));
    check(handled && directReplies.size() == 1, "handle(0x2427) expected 1 direct 0x5D87 reply");
    verifyFrameFits(directReplies.getFirst(), "0x5D87 handle reply");
    Map<String, String> combinedBlocks = new HashMap<>();
    DecodedBlockingList firstPart =
        L009FriendQueryCodec.decodeBlockingList(directReplies.getFirst().body());
    for (DecodedBlockingEntry entry : firstPart.blockingLists()) {
      combinedBlocks.put(entry.characterName(), entry.memo());
    }
    check(!pushed.isEmpty(), "handle(0x2427) should push supplemental 0x3BF5 chunks");
    for (Packet pushChunk : pushed) {
      check(pushChunk.opcode() == L009BlockListPartialPusher.OP_S2C_PARTIAL_LIST_BLOCK_REQUEST_INFO,
          "expected 0x3BF5 supplemental chunk");
      verifyFrameFits(pushChunk, "0x3BF5 supplemental chunk");
      DecodedBlockListChunk decoded = L009BlockListPartialPusher.decodeChunk(pushChunk.body());
      decoded.entries().forEach((k, v) -> combinedBlocks.put(k, v.memo()));
    }
    check(combinedBlocks.size() == 100,
        "0x5D87 + 0x3BF5 union must cover all 100 blocks, actual=" + combinedBlocks.size());
  }

  private void seedFriendsAndBlocksAndApplies(String memo600) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement insAcct = conn.prepareStatement("INSERT INTO account(id,login) VALUES(?,?)");
          PreparedStatement insChar = conn.prepareStatement(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(?,?,0,?,10,60)");
          PreparedStatement insRel = conn.prepareStatement(
              "INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
                  + "VALUES(?,?,?,?,?)")) {
        long now = 1_735_710_000_000L;
        for (int i = 1; i <= 100; i++) {
          String fName = String.format("FriendL_%03d", i);
          addPeer(insAcct, insChar, 3000 + i, 30_000L + i, "FAcct_" + i, fName);
          addRel(insRel, 501, fName, "FRIEND", memo600, now + i);
          addRel(insRel, 3000 + i, "HeroMain", "FRIEND", "", now + i);

          String bName = String.format("BlockL_%03d", i);
          addPeer(insAcct, insChar, 4000 + i, 40_000L + i, "BAcct_" + i, bName);
          addRel(insRel, 501, bName, "BLOCKED", memo600, now + 1000 + i);
        }
        for (int i = 1; i <= 700; i++) {
          String aName = String.format("PendingApplyTargetName_%04d", i);
          addPeer(insAcct, insChar, 5000 + i, 50_000L + i, "AAcct_" + i, aName);
          addRel(insRel, 501, aName, "FRIEND", "", now + 2000 + i);
        }
        insAcct.executeBatch();
        insChar.executeBatch();
        insRel.executeBatch();
        conn.commit();
      }
    }
  }

  private static void addPeer(
      PreparedStatement insAcct, PreparedStatement insChar,
      int charId, long acctId, String login, String name) throws Exception {
    insAcct.setLong(1, acctId);
    insAcct.setString(2, login);
    insAcct.addBatch();
    insChar.setInt(1, charId);
    insChar.setLong(2, acctId);
    insChar.setString(3, name);
    insChar.addBatch();
  }

  private static void addRel(
      PreparedStatement insRel, int charId, String target, String type, String memo, long ts)
      throws Exception {
    insRel.setInt(1, charId);
    insRel.setString(2, target);
    insRel.setString(3, type);
    insRel.setString(4, memo);
    insRel.setLong(5, ts);
    insRel.addBatch();
  }

  private void testHandleErrorReplyAndFallbackSafety() {
    // 1) Simulate FrameCodec IllegalArgumentException on first send -> must emit result=1 error reply
    int[][] pairs = {
      {L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, L009FriendQueryCodec.OP_S2C_FRIEND_INFOS},
      {L009FriendQueryHandler.OP_REQ_FRIEND_APPLY_INFOS, L009FriendQueryCodec.OP_S2C_FRIEND_APPLY_INFOS},
      {L009FriendQueryHandler.OP_REQ_BLOCKING_LIST, L009FriendQueryCodec.OP_S2C_BLOCKING_LIST}
    };
    for (int[] pair : pairs) {
      AtomicBoolean first = new AtomicBoolean(true);
      List<Packet> fallbackSent = new ArrayList<>();
      boolean handled =
          L009FriendQueryHandler.handle(
              dao,
              hero,
              new Packet(pair[0], EMPTY),
              (s, pkt) -> {
                if (first.compareAndSet(true, false)) {
                  throw new IllegalArgumentException("Invalid outbound frame");
                }
                fallbackSent.add(pkt);
              });
      check(handled && fallbackSent.size() == 1, "expected fallback error reply for op=0x" + Integer.toHexString(pair[0]));
      Packet errPkt = fallbackSent.getFirst();
      check(errPkt.opcode() == pair[1], "error reply opcode mismatch");
      verifyFrameFits(errPkt, "error reply op=0x" + Integer.toHexString(pair[1]));
      if (pair[1] == L009FriendQueryCodec.OP_S2C_FRIEND_INFOS) {
        DecodedFriendInfos dec = L009FriendQueryCodec.decodeFriendInfos(errPkt.body());
        check(dec.result() == 1 && dec.friends().isEmpty(), "0x07F6 error reply must have result=1 and empty list");
      } else if (pair[1] == L009FriendQueryCodec.OP_S2C_FRIEND_APPLY_INFOS) {
        DecodedFriendApplyInfos dec = L009FriendQueryCodec.decodeFriendApplyInfos(errPkt.body());
        check(dec.result() == 1 && dec.sentRequests().isEmpty() && dec.receivedRequests().isEmpty(),
            "0x54EF error reply must have result=1 and empty lists");
      } else {
        DecodedBlockingList dec = L009FriendQueryCodec.decodeBlockingList(errPkt.body());
        check(dec.result() == 1 && dec.blockingLists().isEmpty(),
            "0x5D87 error reply must have result=1 and empty list");
      }
    }

    // 2) Double send failure must not propagate uncaught exception
    boolean survived =
        L009FriendQueryHandler.handle(
            dao,
            hero,
            new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, EMPTY),
            (s, pkt) -> {
              throw new IllegalArgumentException("channel broken");
            });
    check(survived, "double failure during fallback error send must not throw uncaught exception");

    // 3) BusinessRejectionException (extra bytes) must still NOT emit an error reply
    List<Packet> rejectedReplies = new ArrayList<>();
    boolean rejectedHandled =
        L009FriendQueryHandler.handle(
            dao,
            hero,
            new Packet(L009FriendQueryHandler.OP_REQ_FRIEND_INFOS, new byte[] {1}),
            (s, pkt) -> rejectedReplies.add(pkt));
    check(rejectedHandled && rejectedReplies.isEmpty(),
        "BusinessRejectionException must preserve silent debug rejection");
  }

  private void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks.incrementAndGet();
      return;
    }
    throw new AssertionError(message);
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l009-frame-budget-test-");
    Database db = new Database(dir.resolve("l009-budget.db").toString());
    try {
      L009FrameBudgetAndCodecTest suite = new L009FrameBudgetAndCodecTest(db);
      suite.testExactEstimatorsAndSafeWstr();
      suite.testBlockListDynamicSlicing50And100LongMemos();
      suite.testThreeQueryBudgetProtection();
      suite.testHandleErrorReplyAndFallbackSafety();
      System.out.println("PASS: L009FrameBudgetAndCodecTest assertions=" + suite.checks.get());
    } finally {
      System.clearProperty("jfzr.l009.enabled");
      L009SocialPushBootstrap.uninstall();
      db.close();
      for (Path file :
          Set.of(
              dir.resolve("l009-budget.db"),
              dir.resolve("l009-budget.db-wal"),
              dir.resolve("l009-budget.db-shm"))) {
        Files.deleteIfExists(file);
      }
      Files.deleteIfExists(dir);
    }
  }
}
