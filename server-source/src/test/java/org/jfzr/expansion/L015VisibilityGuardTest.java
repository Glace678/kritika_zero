// 【模块职责】验证 L015 显隐限流器、严格 0x78A0 校验器及单快照幂等提交管线的全部验收不变量。
// 【上游入口与下游输出】独立临时 SQLite 库与 EmbeddedChannel，覆盖 0x78A0/0x3F91 限流、幂等、重键拒收与帧序等价。
// 【线程模型与不变量】注入可控单调时钟实现确定性测试；所有用例使用隔离临时目录，不污染生产库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改限流阈值、校验规则或帧发布顺序后须重跑本测试确保全绿。

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015StrictVisibilityValidator;
import org.jfzr.expansion.l015.L015VisibilityCommitPipeline;
import org.jfzr.expansion.l015.L015VisibilityRateLimiter;
import org.jfzr.feature.WearPreferences;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L015VisibilityGuardTest {
  private static final int[] CRC_TABLE = crcTable();
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static int checks;

  private L015VisibilityGuardTest() {}

  public static void main(String[] args) throws Exception {
    testStrictValidatorRejectsDuplicatesAndBounds();
    testRateLimiterControlledClockIsolationAndEviction();
    testRateLimiterAccountKeyFallbackRollbackAndBoundaryEviction();
    testEndToEndPipelineGuardAndSingleSnapshot();
    System.out.println("PASS L015VisibilityGuardTest checks=" + checks);
  }

  private static void testStrictValidatorRejectsDuplicatesAndBounds() {
    // Legal single and multi-selector 0x78A0 packets decode cleanly
    Packet legal =
        equipmentVisibilityPacket(List.of(Map.entry(0, 1), Map.entry(16, 0)));
    Map<Integer, Boolean> decoded = L015StrictVisibilityValidator.decode(legal);
    require(
        decoded.size() == 2
            && Boolean.TRUE.equals(decoded.get(0))
            && Boolean.FALSE.equals(decoded.get(16)),
        "legal 0x78A0 multi-selector decoded");

    // Duplicate selector=0 in same valid CRC-16 packet must throw IllegalArgumentException
    Packet duplicateSelector =
        equipmentVisibilityPacket(List.of(Map.entry(0, 1), Map.entry(0, 0)));
    expectThrows(
        IllegalArgumentException.class,
        () -> L015StrictVisibilityValidator.decode(duplicateSelector),
        "duplicate selector=0 rejected");

    // Out-of-range selector (32) must be rejected
    Packet outOfRangeSelector = equipmentVisibilityPacket(List.of(Map.entry(32, 1)));
    expectThrows(
        IllegalArgumentException.class,
        () -> L015StrictVisibilityValidator.decode(outOfRangeSelector),
        "selector 32 out of bounds rejected");

    // Invalid boolean value (2) must be rejected
    Packet invalidBool = equipmentVisibilityPacket(List.of(Map.entry(0, 2)));
    expectThrows(
        IllegalArgumentException.class,
        () -> L015StrictVisibilityValidator.decode(invalidBool),
        "boolean byte 2 rejected");

    // Wrong opcode must be rejected
    Packet wrongOp = nativePacket(0x3F91, new PacketWriter().u32(0xCE8EC044L).u32(1).u32(0).u8(1).toByteArray());
    expectThrows(
        IllegalArgumentException.class,
        () -> L015StrictVisibilityValidator.decode(wrongOp),
        "wrong opcode rejected");

    // Corrupted CRC-16 trailer must be rejected
    byte[] badBody = legal.body().clone();
    badBody[badBody.length - 1] ^= 0x55;
    Packet badCrc = new Packet(0x78A0, badBody);
    expectThrows(
        IllegalArgumentException.class,
        () -> L015StrictVisibilityValidator.decode(badCrc),
        "corrupted CRC rejected");
  }

  private static void testRateLimiterControlledClockIsolationAndEviction() {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    L015VisibilityRateLimiter limiter = new L015VisibilityRateLimiter(5, 2.0, 3, clock::get);

    // Burst of 5 allowed at t=0, 6th..20th rejected
    int accepted = 0;
    for (int i = 0; i < 20; i++) {
      if (limiter.tryAcquire("s1|accA|101")) {
        accepted++;
      }
    }
    require(accepted == 5, "burst capacity 5 allowed");
    require(limiter.rejectedCount() == 15, "15 excess requests rejected");

    // Character switch on same session gets isolated quota
    require(limiter.tryAcquire("s1|accA|102"), "different characterId has isolated quota");

    // Advance 500ms -> +1 token at 2 tokens/sec
    clock.addAndGet(NANOS_PER_SECOND / 2);
    require(limiter.tryAcquire("s1|accA|101"), "refills 1 token after 500ms");
    require(!limiter.tryAcquire("s1|accA|101"), "no 2nd token yet after 500ms");

    // Advance 1000ms -> +2 tokens
    clock.addAndGet(NANOS_PER_SECOND);
    require(limiter.tryAcquire("s1|accA|101"), "1st refilled token after 1s");
    require(limiter.tryAcquire("s1|accA|101"), "2nd refilled token after 1s");
    require(!limiter.tryAcquire("s1|accA|101"), "3rd token blocked after 1s");

    // Bounded maxEntries=3 evicts oldest bucket when 4th distinct key arrives
    clock.addAndGet(1000L);
    require(limiter.tryAcquire("s2|accB|201"), "3rd bucket created");
    require(limiter.activeBucketCount() == 3, "bucket count at maxEntries=3");
    clock.addAndGet(1000L);
    require(limiter.tryAcquire("s3|accC|301"), "4th bucket evicts oldest");
    require(limiter.activeBucketCount() == 3, "bucket count remains bounded at 3");

    // Disconnect cleanup removes all entries for session s1
    int evicted = limiter.evictSession("s1");
    require(evicted >= 1, "evictSession removes buckets for disconnected session");
  }

  private static void testRateLimiterAccountKeyFallbackRollbackAndBoundaryEviction() {
    // 1. sessionKey priority: acctId > acct (normalized) > char > sid
    Session sAcctId = new Session("sess-1", null, Stage.GAME);
    sAcctId.account("  MixedCase_Acc ");
    sAcctId.accountId(42L);
    sAcctId.characterId(101);
    require(
        "acctId:42".equals(L015VisibilityRateLimiter.sessionKey(sAcctId)),
        "sessionKey prioritizes positive accountId");

    Session sReconnect = new Session("sess-2", null, Stage.GAME);
    sReconnect.account("mixedcase_acc");
    sReconnect.accountId(42L);
    sReconnect.characterId(102);
    require(
        L015VisibilityRateLimiter.sessionKey(sAcctId)
            .equals(L015VisibilityRateLimiter.sessionKey(sReconnect)),
        "same accountId across reconnect and character switch maps to identical key");

    Session sAcctName = new Session("sess-3", null, Stage.GAME);
    sAcctName.account("  MixedCase_Acc ");
    sAcctName.characterId(101);
    require(
        "acct:mixedcase_acc".equals(L015VisibilityRateLimiter.sessionKey(sAcctName)),
        "sessionKey falls back to normalized account name when accountId absent");

    Session sCharOnly = new Session("sess-4", null, Stage.GAME);
    sCharOnly.characterId(205);
    require(
        "char:205".equals(L015VisibilityRateLimiter.sessionKey(sCharOnly)),
        "sessionKey falls back to characterId when account info absent");

    Session sSidOnly = new Session("sess-5", null, Stage.GAME);
    require(
        "sid:sess-5".equals(L015VisibilityRateLimiter.sessionKey(sSidOnly)),
        "sessionKey falls back to sid when account and characterId absent");

    // 2. Clock rollback: 10s -> 5s -> 9s (4s elapsed at 1.0/s) recovers exhausted bucket
    AtomicLong rollbackClock = new AtomicLong(10L * NANOS_PER_SECOND);
    L015VisibilityRateLimiter rollbackLimiter =
        new L015VisibilityRateLimiter(5, 1.0, 16, rollbackClock::get);
    String acctKey = L015VisibilityRateLimiter.sessionKey(sAcctId);
    for (int i = 0; i < 5; i++) {
      require(rollbackLimiter.tryAcquire(acctKey), "burst request " + (i + 1) + " allowed");
    }
    require(!rollbackLimiter.tryAcquire(acctKey), "6th burst request rejected");

    rollbackClock.set(5L * NANOS_PER_SECOND);
    require(
        !rollbackLimiter.tryAcquire(acctKey),
        "clock rollback aligns baseline without granting free tokens");

    rollbackClock.set(9L * NANOS_PER_SECOND);
    require(
        rollbackLimiter.tryAcquire(acctKey),
        "exhausted bucket recovers after 4s post-rollback progression");

    // evictSession cleans sid fallback but preserves account-level bucket
    String sidKey = L015VisibilityRateLimiter.sessionKey(sSidOnly);
    require(rollbackLimiter.tryAcquire(sidKey), "sid fallback bucket created");
    require(rollbackLimiter.evictSession("sess-5") == 1, "evictSession removes sid fallback key");
    require(rollbackLimiter.evictSession("sess-1") == 0, "evictSession preserves acctId bucket");

    // 3. Constant Long.MAX_VALUE clock with maxEntries=2 stays strictly bounded
    L015VisibilityRateLimiter maxLongLimiter =
        new L015VisibilityRateLimiter(5, 1.0, 2, () -> Long.MAX_VALUE);
    require(maxLongLimiter.tryAcquire("acctId:1"), "Long.MAX_VALUE insert key 1");
    require(maxLongLimiter.tryAcquire("acctId:2"), "Long.MAX_VALUE insert key 2");
    require(maxLongLimiter.tryAcquire("acctId:3"), "Long.MAX_VALUE insert key 3");
    require(
        maxLongLimiter.activeBucketCount() <= 2,
        "activeBucketCount stays <= maxEntries under constant Long.MAX_VALUE clock");

    // 4. nanoTime signed wrap-around (Long.MAX_VALUE - 10 -> Long.MIN_VALUE + 5 -> +20)
    AtomicLong wrapClock = new AtomicLong(Long.MAX_VALUE - 10L);
    L015VisibilityRateLimiter wrapLimiter =
        new L015VisibilityRateLimiter(5, 1.0, 2, wrapClock::get);
    require(wrapLimiter.tryAcquire("acctId:old"), "wrap insert oldest key");
    wrapClock.set(Long.MIN_VALUE + 5L);
    require(wrapLimiter.tryAcquire("acctId:newer"), "wrap insert newer key across overflow");
    wrapClock.set(Long.MIN_VALUE + 20L);
    require(wrapLimiter.tryAcquire("acctId:newest"), "wrap insert 3rd key evicts oldest");
    require(wrapLimiter.activeBucketCount() <= 2, "wrap-around eviction keeps count <= 2");
    // Exhaust acctId:newer remaining 4 tokens; if it survived eviction, 5th call rejects
    for (int i = 0; i < 4; i++) {
      require(wrapLimiter.tryAcquire("acctId:newer"), "newer bucket survived wrap eviction");
    }
    require(
        !wrapLimiter.tryAcquire("acctId:newer"),
        "newer bucket kept exhausted state proving oldest bucket was evicted");
  }

  private static void testEndToEndPipelineGuardAndSingleSnapshot() throws Exception {
    Path tmpDir = Files.createTempDirectory("l015-vis-guard-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path dbPath = tmpDir.resolve("l015.db");
      Path resDir = Path.of("resource-minimal").toAbsolutePath();
      System.setProperty("jfzr.resourceRoot", resDir.toString());

      try (Database db = new Database(dbPath.toString())) {
        ServerConfig config = ServerConfig.load();
        db.applySchema();
        seedBaseTablesBeforeFeatureSchema(db);
        seedCharacterDb(db);
        org.jfzr.data.RoleProtocolMigration.apply(db, resDir.toString());
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, db)) {
          verifySingleSnapshotAndDuplicateReject(ctx, db);
          verifyRepeatedAndAlternating0x78A0(ctx, db);
          verifyRepeatedAndAlternating0x3F91(ctx, db);
          verifyAccountQuotaSharedAcrossCharacterSwitchAndReconnect(ctx);
        }
      }
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      deleteTree(tmpDir);
    }
  }

  private static void verifySingleSnapshotAndDuplicateReject(GameContext ctx, Database db)
      throws Exception {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    AtomicInteger broadcasts = new AtomicInteger();
    L015VisibilityRateLimiter limiter = new L015VisibilityRateLimiter(clock::get);
    L015VisibilityCommitPipeline pipeline =
        new L015VisibilityCommitPipeline(
            limiter, (c, s, snap, op) -> broadcasts.incrementAndGet());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSelectedSession(ctx, channel, "sess-single", "l015_acc", 10L, 101);

      // Duplicate selector=0 must be rejected without writing p4_hidden_equipment
      Packet dup = equipmentVisibilityPacket(List.of(Map.entry(0, 1), Map.entry(0, 0)));
      require(pipeline.handleEquipmentVisibility(ctx, session, dup), "duplicate handled silently");
      require(pipeline.invalidRejectCount() == 1, "duplicate counted as invalid reject");
      require(pipeline.writeCommitCount() == 0, "duplicate causes zero DB writes");
      require(pipeline.snapshotBuildCount() == 0, "duplicate causes zero snapshots");
      require(broadcasts.get() == 0, "duplicate causes zero broadcasts");
      require(
          WearPreferences.hidden(db, 101L).isEmpty(),
          "p4_hidden_equipment remains empty after duplicate selector reject");
      require(drainOutbound(channel).isEmpty(), "duplicate sends zero frames");

      // Advance clock so bucket is full, then send one legal 0x78A0
      clock.addAndGet(NANOS_PER_SECOND * 5);
      Packet legal = equipmentVisibilityPacket(List.of(Map.entry(0, 1)));
      require(pipeline.handleEquipmentVisibility(ctx, session, legal), "legal 0x78A0 handled");
      List<Packet> sent = drainOutbound(channel);
      List<Integer> opcodes = sent.stream().map(Packet::opcode).toList();
      require(
          pipeline.snapshotBuildCount() == 1,
          "single legal 0x78A0 builds RoleBusinessFrames.snapshot exactly once");
      require(pipeline.writeCommitCount() == 1, "single legal 0x78A0 commits once");
      require(broadcasts.get() == 1, "single legal 0x78A0 triggers 1 broadcast");
      require(
          opcodes.size() >= 5
              && opcodes.subList(0, 5).equals(List.of(15724, 56648, 48117, 16326, 8730)),
          "0x78A0 emits exact frame sequence 15724, 56648, 48117, 16326, 8730; got " + opcodes);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyRepeatedAndAlternating0x78A0(GameContext ctx, Database db)
      throws Exception {
    // Clear previous state for character 101
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute("DELETE FROM p4_hidden_equipment WHERE character_id=101");
    }

    AtomicLong clock = new AtomicLong(50_000_000_000L);
    AtomicInteger broadcasts = new AtomicInteger();
    L015VisibilityRateLimiter limiter = new L015VisibilityRateLimiter(clock::get);
    L015VisibilityCommitPipeline pipeline =
        new L015VisibilityCommitPipeline(
            limiter, (c, s, snap, op) -> broadcasts.incrementAndGet());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSelectedSession(ctx, channel, "sess-repeat", "l015_acc", 10L, 101);

      // Submit identical 0x78A0 20 times -> only 1 commit, 1 snapshot, 1 broadcast
      Packet same = equipmentVisibilityPacket(List.of(Map.entry(0, 1)));
      for (int i = 0; i < 20; i++) {
        pipeline.handleEquipmentVisibility(ctx, session, same);
      }
      drainOutbound(channel);
      require(pipeline.writeCommitCount() == 1, "20 identical 0x78A0 -> 1 write commit");
      require(pipeline.snapshotBuildCount() == 1, "20 identical 0x78A0 -> 1 snapshot build");
      require(broadcasts.get() == 1, "20 identical 0x78A0 -> 1 broadcast");
      require(pipeline.idempotentSkipCount() == 4, "burst slots 2..5 idempotently skipped");
      require(pipeline.rateLimitedCount() == 15, "requests 6..20 rate-limited");

      // Advance clock 5s to refill full burst (5 tokens), then alternate 20 times within 1s
      clock.addAndGet(NANOS_PER_SECOND * 5);
      long writesBefore = pipeline.writeCommitCount();
      long broadcastsBefore = broadcasts.get();
      long rateLimitedBefore = pipeline.rateLimitedCount();
      for (int i = 0; i < 20; i++) {
        int val = i % 2;
        pipeline.handleEquipmentVisibility(
            ctx, session, equipmentVisibilityPacket(List.of(Map.entry(0, val))));
        // 40ms step -> 20 * 40ms = 800ms < 1s; refills ~1.6 tokens -> total 5 + 1 = 6 allowed
        clock.addAndGet(40_000_000L);
      }
      drainOutbound(channel);
      long altWrites = pipeline.writeCommitCount() - writesBefore;
      long altBroadcasts = broadcasts.get() - broadcastsBefore;
      long altLimited = pipeline.rateLimitedCount() - rateLimitedBefore;
      require(altWrites == 6 && altBroadcasts == 6, "alternating burst + 1 refill allows 6 writes");
      require(altLimited == 14, "alternating excess 14 requests intercepted by rate limiter");

      // Advance clock 1s -> tokens refill and next toggle succeeds again
      clock.addAndGet(NANOS_PER_SECOND);
      long writesAfterWait = pipeline.writeCommitCount();
      // Current DB value for selector 0 after 6 alternating toggles (0,1,0,1,0,1) is 1 -> send 0
      pipeline.handleEquipmentVisibility(
          ctx, session, equipmentVisibilityPacket(List.of(Map.entry(0, 0))));
      require(
          pipeline.writeCommitCount() == writesAfterWait + 1,
          "request accepted again after clock advances and tokens refill");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyRepeatedAndAlternating0x3F91(GameContext ctx, Database db)
      throws Exception {
    AtomicLong clock = new AtomicLong(100_000_000_000L);
    AtomicInteger broadcasts = new AtomicInteger();
    L015VisibilityRateLimiter limiter = new L015VisibilityRateLimiter(clock::get);
    L015VisibilityCommitPipeline pipeline =
        new L015VisibilityCommitPipeline(
            limiter, (c, s, snap, op) -> broadcasts.incrementAndGet());

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSelectedSession(ctx, channel, "sess-avatar", "l015_acc", 10L, 101);

      Packet hideHead = avatarVisibilityPacket(Map.of(1, Map.of(1, false)));
      for (int i = 0; i < 20; i++) {
        pipeline.handleAvatarVisibility(ctx, session, hideHead);
      }
      List<Packet> sent = drainOutbound(channel);
      List<Integer> opcodes = sent.stream().map(Packet::opcode).toList();
      require(pipeline.writeCommitCount() == 1, "20 identical 0x3F91 -> 1 write commit");
      require(pipeline.snapshotBuildCount() == 1, "20 identical 0x3F91 -> 1 snapshot build");
      require(broadcasts.get() == 1, "20 identical 0x3F91 -> 1 broadcast");
      require(
          opcodes.size() >= 4
              && opcodes.subList(0, 4).equals(List.of(56648, 48117, 16326, 8730)),
          "0x3F91 emits 56648, 48117, 16326, 8730; got " + opcodes);

      // Advance clock so tokens refill, replay same 0x3F91 -> still 0 writes (pure idempotent skip)
      clock.addAndGet(NANOS_PER_SECOND * 5);
      pipeline.handleAvatarVisibility(ctx, session, hideHead);
      require(pipeline.writeCommitCount() == 1, "replayed 0x3F91 after refill still 0 writes");
      require(broadcasts.get() == 1, "replayed 0x3F91 after refill still 0 broadcasts");
      require(drainOutbound(channel).isEmpty(), "idempotent 0x3F91 sends zero packets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAccountQuotaSharedAcrossCharacterSwitchAndReconnect(GameContext ctx) {
    AtomicLong clock = new AtomicLong(200_000_000_000L);
    L015VisibilityRateLimiter limiter = new L015VisibilityRateLimiter(clock::get);
    L015VisibilityCommitPipeline pipeline = new L015VisibilityCommitPipeline(limiter, null);

    EmbeddedChannel channel1 = new EmbeddedChannel();
    EmbeddedChannel channel2 = new EmbeddedChannel();
    try {
      Session session1 = createSelectedSession(ctx, channel1, "sess-switch-1", "l015_acc", 10L, 101);
      // Exhaust all 5 burst tokens on character 101
      for (int i = 0; i < 6; i++) {
        pipeline.handleEquipmentVisibility(
            ctx, session1, equipmentVisibilityPacket(List.of(Map.entry(16, i % 2))));
      }
      require(pipeline.rateLimitedCount() == 1, "char 101 exhausted burst quota on 6th request");

      // Switch to character 102 on same session -> shares account bucket, must still be rate-limited
      session1.selectCharacter(ctx.characters().findById(102));
      session1.playerSerial(102);
      session1.villageEntry(true);
      long writesBeforeSwitch = pipeline.writeCommitCount();
      long limitedBeforeSwitch = pipeline.rateLimitedCount();
      pipeline.handleEquipmentVisibility(
          ctx, session1, equipmentVisibilityPacket(List.of(Map.entry(16, 1))));
      require(
          pipeline.writeCommitCount() == writesBeforeSwitch
              && pipeline.rateLimitedCount() == limitedBeforeSwitch + 1,
          "char 102 shares account quota and cannot bypass rate limit via character switch");

      // Disconnect session1 and reconnect with a brand-new Session for same account -> still blocked
      pipeline.onSessionDisconnect(session1);
      require(
          limiter.activeBucketCount() == 1,
          "disconnect does not drop account-level bucket to prevent reconnect bypass");

      Session session2 = createSelectedSession(ctx, channel2, "sess-switch-2", "l015_acc", 10L, 101);
      long writesBeforeReconnect = pipeline.writeCommitCount();
      long limitedBeforeReconnect = pipeline.rateLimitedCount();
      pipeline.handleEquipmentVisibility(
          ctx, session2, equipmentVisibilityPacket(List.of(Map.entry(16, 1))));
      require(
          pipeline.writeCommitCount() == writesBeforeReconnect
              && pipeline.rateLimitedCount() == limitedBeforeReconnect + 1,
          "reconnected session shares account bucket and cannot bypass rate limit");

      // After refill interval, reconnected session is allowed again
      clock.addAndGet(NANOS_PER_SECOND);
      pipeline.handleEquipmentVisibility(
          ctx, session2, equipmentVisibilityPacket(List.of(Map.entry(16, 1))));
      require(
          pipeline.writeCommitCount() == writesBeforeReconnect + 1,
          "reconnected session resumes normally after token refill");
    } finally {
      channel1.finishAndReleaseAll();
      channel2.finishAndReleaseAll();
    }
  }

  private static Session createSelectedSession(
      GameContext ctx,
      EmbeddedChannel channel,
      String sessionId,
      String account,
      long accountId,
      int characterId) {
    Session session = new Session(sessionId, channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.selectCharacter(ctx.characters().findById(characterId));
    session.playerSerial(characterId);
    session.villageEntry(true);
    session.combatPlayerHp(1000.0);
    return session;
  }

  private static void seedBaseTablesBeforeFeatureSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue("
              + "character_id INTEGER PRIMARY KEY,business_day TEXT,"
              + "base_spent INTEGER DEFAULT 0,membership_spent INTEGER DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY,base_max INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',"
              + "master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
              + "capacity INTEGER NOT NULL DEFAULT 50,novice INTEGER NOT NULL DEFAULT 0,"
              + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
              + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
              + "notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
              + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL DEFAULT 'MEMBER',"
              + "memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
              + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,"
              + "joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,"
              + "Id TEXT,BaseStatusId TEXT,EquipCategories TEXT DEFAULT '',"
              + "ActionListId TEXT DEFAULT 'Act_Warrior',"
              + "StageDefaultActionId TEXT DEFAULT 'Stand',"
              + "VillageDefaultActionId TEXT DEFAULT 'VillageStand',"
              + "DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,"
              + "StatusType TEXT,Range TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
              + "EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
              + "EquipInfo_Status_key TEXT DEFAULT '',EquipInfo_Status_value TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER,status_key TEXT,value INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "oid INTEGER PRIMARY KEY,character_id INTEGER,title_id TEXT,expire_time TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY,definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY,character_id INTEGER,item_id TEXT,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER DEFAULT 0,slot_index INTEGER DEFAULT 0,"
              + "slot_key INTEGER DEFAULT 0,expire_time TEXT DEFAULT '',item_row_id INTEGER DEFAULT 0,"
              + "item_serial INTEGER DEFAULT 0,item_serial_hi INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
              + "enhance_level INTEGER DEFAULT 0,option_choice TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER,kind TEXT,status_key TEXT,value REAL,source TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
              + "character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "selector INTEGER NOT NULL CHECK(selector BETWEEN 0 AND 31),"
              + "hidden INTEGER NOT NULL CHECK(hidden IN(0,1)),"
              + "PRIMARY KEY(character_id,selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
              + "character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "tab INTEGER NOT NULL CHECK(tab IN(1,2)),"
              + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 14),"
              + "visible INTEGER NOT NULL CHECK(visible IN(0,1)),"
              + "PRIMARY KEY(character_id,tab,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn("
              + "character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,"
              + "instance INTEGER NOT NULL,visible INTEGER NOT NULL DEFAULT 1,"
              + "PRIMARY KEY(character_id,tab,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER,membership_expire TEXT,vip_point INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status("
              + "status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule("
              + "level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title("
              + "character_id INTEGER NOT NULL,slot INTEGER NOT NULL,oid INTEGER NOT NULL,"
              + "PRIMARY KEY(character_id,slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER NOT NULL,category TEXT NOT NULL,collection_id TEXT NOT NULL,"
              + "PRIMARY KEY(account_id,category,collection_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_login_card("
              + "account_id INTEGER,card_id TEXT,count INTEGER,level INTEGER DEFAULT 0,"
              + "PRIMARY KEY(account_id,card_id))");
      st.execute("CREATE TABLE IF NOT EXISTS RandomCardInfo(Id TEXT,Grade TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY,Id TEXT,"
              + "IsCatalapisSkill TEXT DEFAULT 'false',OwnerClassType TEXT DEFAULT '',"
              + "UsableClassTypeList TEXT DEFAULT '',SkillDetailInfo_MinLevelToLearn TEXT DEFAULT '1')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map("
              + "slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,"
              + "slot_index INTEGER,tab_index INTEGER,enabled INTEGER)");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule("
              + "key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT DEFAULT ''");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression("
              + "character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER NOT NULL,tutorial_id TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
              + "tutorial_id TEXT PRIMARY KEY,suppress_notice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
              + "character_id INTEGER NOT NULL,equip_part TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,equip_part))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
              + "name TEXT PRIMARY KEY,wire_value INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY,required_rating REAL)");
    }
  }

  private static void seedCharacterDb(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id,ClassType,Id,BaseStatusId) VALUES(1,1,'WARRIOR','')");
      st.execute(
          "INSERT OR IGNORE INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
              + "(2,'MaxHp','Int64',''),(3,'AttackSpeed','Float','')");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),('critical_BaseProbability',1.0),"
              + "('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60,1800.0)");
      st.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES"
              + "(1,24,0,'GeneralInfo_CN.xml'),(1001,56,1,'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES(0,'ROLE','EQUIPMENT_TAB'),(4,'AVATAR','AVATAR_TAB')");
      st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES(1,70)");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule VALUES"
              + "('novice_leave_level','15','test'),('novice_join_level','1','test')");
      st.execute(
          "INSERT INTO account(id,login,password_hash) VALUES(10,'l015_acc','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
              + "VALUES(101,10,0,'L015HeroA',1,60,0,1000),"
              + "(102,10,1,'L015HeroB',1,60,0,1000)");
      st.execute(
          "INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(101,10),(102,10)");
    }
  }

  private static Packet equipmentVisibilityPacket(List<Map.Entry<Integer, Integer>> entries) {
    PacketWriter w = new PacketWriter();
    w.u32(0xCE8EC044L);
    w.u32(entries.size());
    for (Map.Entry<Integer, Integer> entry : entries) {
      w.u32(entry.getKey());
      w.u8(entry.getValue());
    }
    return nativePacket(0x78A0, w.toByteArray());
  }

  private static Packet avatarVisibilityPacket(Map<Integer, Map<Integer, Boolean>> tabs) {
    PacketWriter w = new PacketWriter();
    w.fieldTag("VisibleInfos").u16(52878).u32(tabs.size());
    int idx = 0;
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : tabs.entrySet()) {
      w.u32(tabEntry.getKey());
      Map<Integer, Boolean> slots = tabEntry.getValue();
      w.fieldTag("item_second_" + idx).u16(52878).u32(slots.size());
      for (Map.Entry<Integer, Boolean> slotEntry : slots.entrySet()) {
        w.u32(slotEntry.getKey());
        w.u8(slotEntry.getValue() ? 1 : 0);
      }
      idx++;
    }
    return nativePacket(0x3F91, w.toByteArray());
  }

  private static List<Packet> drainOutbound(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int[] crcTable() {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static int crcStep(int v, int b) {
    return ((v << 8) & 0xFFFF) ^ CRC_TABLE[(v >>> 8) ^ (b & 0xFF)];
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        checks++;
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for " + message + ", got " + thrown, thrown);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for " + message);
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
