// 【模块职责】L100 实弹回归测试：验证 HUNTING_SOFT_REJECTS 5,000 角色断线归零、30 分钟 TTL/容量驱逐及正常活动本结算不变量。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中驱动真实在线 Session + 0x81A0/0xEB76 路由链与 L100_HuntingSoftRejectLeakGuard。
// 【线程模型与不变量】覆盖单线程 5,000 角色实弹泄漏回收与 16 线程并发断线/清扫/软拒绝交错，严格隔离临时目录并恢复测试时钟。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L100_HuntingSoftRejectLeakGuard 或 StageEventLimitStore 后执行本测试确认零回归。

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L100_HuntingSoftRejectLeakGuard;
import org.jfzr.session.Session;

public final class L100_HuntingSoftRejectLeakTest {
  private static final String EVENT_STAGE = "Event_L100_Hunt";
  private static final int LEAK_CHARACTER_COUNT = 5_000;
  private static final int TTL_BATCH_SIZE = 64;
  private static final int CONCURRENT_THREADS = 16;
  private static final int CONCURRENT_CHARS = 64;
  private static int assertions;

  private L100_HuntingSoftRejectLeakTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    Path tempDir = Files.createTempDirectory("l100-hunting-soft-reject-");
    Path dbPath = tempDir.resolve("l100_hunting.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initSchemaAndRule(dao);
      seedAllCharacters(db);

      scenario1Disconnect5000SoftRejectReclaim(db);
      scenario2TtlExpiryAndCapEviction(db);
      scenario3NormalThreeSoftRejectFailAndValidClear(db, dao);
      scenario4ConcurrentDisconnectPruneAndSoftReject(db);

      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
      System.out.println(
          "PASS L100_HuntingSoftRejectLeakTest assertions="
              + assertions
              + " trackedAfterAll="
              + L100_HuntingSoftRejectLeakGuard.currentTrackedCount()
              + " elapsedMs="
              + elapsedMs);
    } finally {
      StageEventLimitStore.resetClock();
      deleteRecursive(tempDir);
    }
  }

  private static void scenario1Disconnect5000SoftRejectReclaim(Database db) {
    Instant t0 = Instant.parse("2026-06-01T08:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == 0,
        "scenario1 starts with clean HUNTING_SOFT_REJECTS");

    byte[] startPayload = RoleListBuilder.wstr(EVENT_STAGE);
    byte[] endClearPayload = new PacketWriter().u32(0).toByteArray();
    for (int charId = 1; charId <= LEAK_CHARACTER_COUNT; charId++) {
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = makeOnlineSession(charId, 10_000L + charId, channel, "Village_01");
        Map<String, Object> startReply =
            dispatchOnline(db, session, P12CombatStageService.OP_START_EVENT_STAGE, startPayload, 1);
        check(
            Boolean.TRUE.equals(startReply.get("IsValidationPass")),
            "char=" + charId + " 0x81A0 start accepted");
        Map<String, Object> endReply =
            dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 2);
        check(asInt(endReply, "EndType") == 1, "char=" + charId + " 0xEB76 soft rejected");
      } finally {
        StageLobbyStateStore.forgetSession(charId);
        channel.finishAndReleaseAll();
      }
    }

    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == LEAK_CHARACTER_COUNT,
        "5000 characters retained in HUNTING_SOFT_REJECTS before guard cleanup");

    int evicted = 0;
    for (int charId = 1; charId <= LEAK_CHARACTER_COUNT; charId++) {
      if (L100_HuntingSoftRejectLeakGuard.onCharacterDisconnect(charId)) {
        evicted++;
      }
    }
    check(evicted == LEAK_CHARACTER_COUNT, "guard evicted all 5000 disconnected characters");
    check(
        !L100_HuntingSoftRejectLeakGuard.onCharacterDisconnect(1),
        "second disconnect cleanup is idempotent");
    check(
        !L100_HuntingSoftRejectLeakGuard.onCharacterDisconnect(0)
            && !L100_HuntingSoftRejectLeakGuard.onSessionDisconnect(null),
        "invalid characterId and null session are safely ignored");
    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == 0,
        "HUNTING_SOFT_REJECTS strictly 0 after 5000 disconnects");
  }

  private static void scenario2TtlExpiryAndCapEviction(Database db) {
    Instant t0 = Instant.parse("2026-06-02T08:00:00Z");
    int oldBase = 10_001;
    int newBase = 10_065;

    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    triggerSoftRejectBatch(db, oldBase, TTL_BATCH_SIZE);

    Instant tPlus10Min = t0.plusSeconds(10 * 60);
    StageEventLimitStore.useClock(Clock.fixed(tPlus10Min, ZoneOffset.UTC));
    triggerSoftRejectBatch(db, newBase, TTL_BATCH_SIZE);

    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == TTL_BATCH_SIZE * 2,
        "128 entries tracked across two start timestamps");

    long tPlus29MinMs = t0.plusSeconds(29 * 60).toEpochMilli();
    int removedBeforeTtl =
        L100_HuntingSoftRejectLeakGuard.pruneExpiredAndEnforceCap(
            tPlus29MinMs, L100_HuntingSoftRejectLeakGuard.DEFAULT_MAX_ENTRIES);
    check(removedBeforeTtl == 0, "no entries evicted before 30-minute TTL");

    int removedByCap =
        L100_HuntingSoftRejectLeakGuard.pruneExpiredAndEnforceCap(tPlus29MinMs, TTL_BATCH_SIZE);
    check(removedByCap == TTL_BATCH_SIZE, "cap enforcement evicted 64 oldest entries");
    check(
        !L100_HuntingSoftRejectLeakGuard.isTracked(oldBase)
            && L100_HuntingSoftRejectLeakGuard.isTracked(newBase),
        "oldest t0 batch evicted while newer t+10m batch retained");

    long pastNewBatchTtlMs =
        tPlus10Min.toEpochMilli() + StageEventLimitStore.HUNTING_SESSION_TTL_MS + 1L;
    int removedByTtl =
        L100_HuntingSoftRejectLeakGuard.pruneExpiredAndEnforceCap(pastNewBatchTtlMs);
    check(removedByTtl == TTL_BATCH_SIZE, "TTL sweep evicted 100% of expired entries");
    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == 0,
        "HUNTING_SOFT_REJECTS strictly 0 after TTL sweep");
  }

  private static void scenario3NormalThreeSoftRejectFailAndValidClear(
      Database db, P12WaveStateDao dao) throws SQLException {
    Instant t0 = Instant.parse("2026-06-03T08:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    byte[] startPayload = RoleListBuilder.wstr(EVENT_STAGE);
    byte[] endClearPayload = new PacketWriter().u32(0).toByteArray();

    verifyThreeSoftRejectsFailSession(db, dao, 20_001, 30_001L, startPayload, endClearPayload);
    verifyLegitimateClearGrantsReward(db, dao, 20_002, 30_002L, t0, startPayload, endClearPayload);
  }

  private static void verifyThreeSoftRejectsFailSession(
      Database db,
      P12WaveStateDao dao,
      int charId,
      long accountId,
      byte[] startPayload,
      byte[] endClearPayload) throws SQLException {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeOnlineSession(charId, accountId, channel, "Village_01");
      Map<String, Object> startReply =
          dispatchOnline(db, session, P12CombatStageService.OP_START_EVENT_STAGE, startPayload, 1);
      check(Boolean.TRUE.equals(startReply.get("IsValidationPass")), "charA 0x81A0 accepted");

      for (int attempt = 1; attempt <= StageEventLimitStore.MAX_ONLINE_SOFT_REJECTS; attempt++) {
        Map<String, Object> rejectReply =
            dispatchOnline(
                db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, attempt + 1);
        check(asInt(rejectReply, "EndType") == 1, "charA soft reject attempt=" + attempt);
        check(L100_HuntingSoftRejectLeakGuard.isTracked(charId), "charA tracked at attempt=" + attempt);
        check("ACTIVE".equals(querySessionState(db, charId)), "charA stays ACTIVE at attempt=" + attempt);
      }

      Map<String, Object> thirdReply =
          dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 4);
      check(asInt(thirdReply, "EndType") == 1, "charA 3rd soft reject returns EndType=1");
      check("FAILED".equals(querySessionState(db, charId)), "charA archived as FAILED on 3rd reject");
      check(!L100_HuntingSoftRejectLeakGuard.isTracked(charId), "charA removed from map on FAILED");
      check(dao.loadProgressionLevel(charId, "npc_hunting_clears", 0) == 0, "charA clears remain 0");
      check(countRewardLedgerRows(db, charId) == 0, "charA has no reward ledger row");
    } finally {
      StageLobbyStateStore.forgetSession(charId);
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLegitimateClearGrantsReward(
      Database db,
      P12WaveStateDao dao,
      int charId,
      long accountId,
      Instant t0,
      byte[] startPayload,
      byte[] endClearPayload) throws SQLException {
    long goldBefore = queryCharacterGold(db, charId);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeOnlineSession(charId, accountId, channel, EVENT_STAGE);
      Map<String, Object> startReply =
          dispatchOnline(db, session, P12CombatStageService.OP_START_EVENT_STAGE, startPayload, 1);
      check(Boolean.TRUE.equals(startReply.get("IsValidationPass")), "charB 0x81A0 accepted");

      StageEventLimitStore.useClock(Clock.fixed(t0.plusMillis(1_000L), ZoneOffset.UTC));
      Map<String, Object> earlyReply =
          dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 2);
      check(asInt(earlyReply, "EndType") == 1, "charB premature clear soft rejected");
      check(L100_HuntingSoftRejectLeakGuard.isTracked(charId), "charB tracked after 1 soft reject");

      StageEventLimitStore.useClock(
          Clock.fixed(
              t0.plusMillis(StageEventLimitStore.MIN_ONLINE_CLEAR_DURATION_MS + 1_000L),
              ZoneOffset.UTC));
      Map<String, Object> clearReply =
          dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 3);
      check(asInt(clearReply, "EndType") == 0, "charB legitimate clear returns EndType=0");
      check("ENDED".equals(querySessionState(db, charId)), "charB session archived as ENDED");
      check(!L100_HuntingSoftRejectLeakGuard.isTracked(charId), "charB removed from map on clear");
      check(dao.loadProgressionLevel(charId, "npc_hunting_clears", 0) == 1, "charB clears == 1");
      check(countRewardLedgerRows(db, charId) == 1, "charB reward ledger recorded once");
      check(
          queryCharacterGold(db, charId) == goldBefore + StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD,
          "charB gold increased by BASE_HUNTING_CLEAR_GOLD");
    } finally {
      StageLobbyStateStore.forgetSession(charId);
      channel.finishAndReleaseAll();
    }
  }

  private static void scenario4ConcurrentDisconnectPruneAndSoftReject(Database db)
      throws Exception {
    Instant t0 = Instant.parse("2026-06-04T08:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    int baseCharId = 30_001;
    byte[] startPayload = RoleListBuilder.wstr(EVENT_STAGE);
    byte[] endClearPayload = new PacketWriter().u32(0).toByteArray();

    for (int i = 0; i < CONCURRENT_CHARS; i++) {
      int charId = baseCharId + i;
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = makeOnlineSession(charId, 40_000L + i, channel, "Village_01");
        Map<String, Object> reply =
            dispatchOnline(db, session, P12CombatStageService.OP_START_EVENT_STAGE, startPayload, 1);
        check(Boolean.TRUE.equals(reply.get("IsValidationPass")), "concurrent char start accepted");
      } finally {
        StageLobbyStateStore.forgetSession(charId);
        channel.finishAndReleaseAll();
      }
    }

    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch ready = new CountDownLatch(CONCURRENT_THREADS);
    CountDownLatch fire = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
    try {
      for (int t = 0; t < CONCURRENT_THREADS; t++) {
        final int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  if (!fire.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("concurrent latch timeout");
                  }
                  runConcurrentWorker(db, workerId, baseCharId, t0.toEpochMilli(), endClearPayload);
                  return null;
                }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all concurrent workers ready");
      fire.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    for (int i = 0; i < CONCURRENT_CHARS; i++) {
      L100_HuntingSoftRejectLeakGuard.onCharacterDisconnect(baseCharId + i);
    }
    check(
        L100_HuntingSoftRejectLeakGuard.currentTrackedCount() == 0,
        "HUNTING_SOFT_REJECTS strictly 0 after concurrent stress cleanup");
  }

  private static void runConcurrentWorker(
      Database db, int workerId, int baseCharId, long baseNowMs, byte[] endClearPayload) {
    for (int i = 0; i < CONCURRENT_CHARS; i++) {
      int charId = baseCharId + ((i + workerId * 7) % CONCURRENT_CHARS);
      int mode = (workerId + i) % 3;
      if (mode == 0) {
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
          Session session = makeOnlineSession(charId, 40_000L + (charId - baseCharId), channel, "Village_01");
          dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 2);
        } finally {
          StageLobbyStateStore.forgetSession(charId);
          channel.finishAndReleaseAll();
        }
      } else if (mode == 1) {
        L100_HuntingSoftRejectLeakGuard.onCharacterDisconnect(charId);
      } else {
        L100_HuntingSoftRejectLeakGuard.pruneExpiredAndEnforceCap(baseNowMs + 60_000L, 16);
      }
    }
  }

  private static void triggerSoftRejectBatch(Database db, int startCharId, int count) {
    byte[] startPayload = RoleListBuilder.wstr(EVENT_STAGE);
    byte[] endClearPayload = new PacketWriter().u32(0).toByteArray();
    for (int i = 0; i < count; i++) {
      int charId = startCharId + i;
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = makeOnlineSession(charId, 20_000L + (charId - 10_000), channel, "Village_01");
        Map<String, Object> startReply =
            dispatchOnline(db, session, P12CombatStageService.OP_START_EVENT_STAGE, startPayload, 1);
        check(Boolean.TRUE.equals(startReply.get("IsValidationPass")), "batch 0x81A0 accepted");
        Map<String, Object> endReply =
            dispatchOnline(db, session, P12CombatStageService.OP_NPC_HUNTING_END, endClearPayload, 2);
        check(asInt(endReply, "EndType") == 1, "batch 0xEB76 soft rejected");
      } finally {
        StageLobbyStateStore.forgetSession(charId);
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void initSchemaAndRule(P12WaveStateDao dao) {
    dao.runAtomic(
        true,
        conn -> {
          StageEventLimitStore.ensureSchema(conn);
          return null;
        });
    StageEventLimitStore.configureStageLimitRule(dao, EVENT_STAGE, 10, 20, true, 1);
  }

  private static void seedAllCharacters(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement acctPs =
              conn.prepareStatement("INSERT OR REPLACE INTO account(id, login) VALUES(?, ?)");
          PreparedStatement charPs =
              conn.prepareStatement(
                  "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level, gold) "
                      + "VALUES(?, ?, 0, ?, 70, 1000)")) {
        seedRange(acctPs, charPs, 1, LEAK_CHARACTER_COUNT, 10_001L);
        seedRange(acctPs, charPs, 10_001, TTL_BATCH_SIZE * 2, 20_001L);
        seedRange(acctPs, charPs, 20_001, 2, 30_001L);
        seedRange(acctPs, charPs, 30_001, CONCURRENT_CHARS, 40_000L);
        acctPs.executeBatch();
        charPs.executeBatch();
        conn.commit();
      } catch (SQLException failure) {
        conn.rollback();
        throw failure;
      }
    }
  }

  private static void seedRange(
      PreparedStatement acctPs,
      PreparedStatement charPs,
      int startCharId,
      int count,
      long startAccountId) throws SQLException {
    for (int i = 0; i < count; i++) {
      int charId = startCharId + i;
      long accountId = startAccountId + i;
      acctPs.setLong(1, accountId);
      acctPs.setString(2, "l100_acct_" + accountId);
      acctPs.addBatch();
      charPs.setInt(1, charId);
      charPs.setLong(2, accountId);
      charPs.setString(3, "L100Hero_" + charId);
      charPs.addBatch();
    }
  }

  private static Session makeOnlineSession(
      int charId, long accountId, EmbeddedChannel channel, String currentStage) {
    Session session = new Session("l100-" + charId, channel, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account("l100_acct_" + accountId);
    session.currentStage(currentStage);
    return session;
  }

  private static Map<String, Object> dispatchOnline(
      Database db, Session session, int opcode, byte[] payload, int sequence) {
    byte[] wrapped = wrapNativeEnvelope(opcode, payload, sequence);
    List<Packet> sink = new ArrayList<>(1);
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, wrapped), sink::add);
    check(handled && sink.size() == 1, "dispatched single reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeS2c(sink.get(0).opcode(), sink.get(0).body());
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static String querySessionState(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT state FROM g12_npc_hunting_session WHERE character_id = ? LIMIT 1")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countRewardLedgerRows(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryCharacterGold(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int asInt(Map<String, Object> map, String key) {
    Object val = map.get(key);
    check(val instanceof Number, "numeric field " + key + " present");
    return ((Number) val).intValue();
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L100_HuntingSoftRejectLeakTest failed: " + label);
    }
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    }
  }
}
