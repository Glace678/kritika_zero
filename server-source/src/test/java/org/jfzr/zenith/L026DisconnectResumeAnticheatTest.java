/* 【模块职责】无尽裂隙 L026 断线续打反作弊回归测试，验证超时淘汰、策略/耗时/死亡持久化与并发互斥。
 * 【上游入口与下游输出】独立 main() 测试入口，使用隔离临时 SQLite 库调用 EndlessRiftSessionService 公开接口。
 * 【线程模型与不变量】覆盖单线程断线重连与 8 线程并发重连/结算，确保单会话实例与奖励严格仅发一次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅测试 EndlessRiftSessionService 契约，运行结束后自动清理临时目录。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

public final class L026DisconnectResumeAnticheatTest {
  private static final double EPSILON = 1e-12;
  private static final int GRID = 6;
  private static final int[] DIR_DR = {-1, 0, 1, 0};
  private static final int[] DIR_DC = {0, 1, 0, -1};

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l026-rift-anticheat-");
    try {
      String dbPath = tmpDir.resolve("l026_test.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedCharacters(db);
        testExpiredSessionEviction(db);
        testRemainingTimeExhaustionEviction(db);
        testPolicyDeathAndRemainingMsPreservation(db);
        testConcurrentResumeAndRewardClaim(db);
      }
      String legacyDbPath = tmpDir.resolve("l026_legacy.db").toString();
      try (Database legacyDb = new Database(legacyDbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        testLegacySchemaMigration(legacyDb);
      }
      System.out.println("PASS L026DisconnectResumeAnticheatTest: timeout=OK remainingMs=OK"
          + " policyPersistence=OK concurrency8x=OK legacyMigration=OK");
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + "name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 70,"
          + "gold INTEGER NOT NULL DEFAULT 10000)");
      st.execute("INSERT INTO game_character(id,account_id,name,level,gold) VALUES"
          + " (201,1,'TimeoutHero',70,10000),"
          + " (202,2,'ExhaustHero',70,10000),"
          + " (203,3,'PolicyHero',70,10000),"
          + " (204,4,'ConcurrentHero',70,10000)");
    }
  }

  private static void testExpiredSessionEviction(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    Packet enter = rift.handleEnter(db, 201L, 11111L, 4001L);
    check(new PacketReader(enter.body()).u32() == 0L, "Character 201 enter succeeded");
    rift.handleProgressFloor(db, 201L, 0, false);
    rift.disconnectSession(201L);

    long over15MinMs = EndlessRiftSessionService.RESUME_TIMEOUT_MS + 60_000L;
    shiftUpdatedAt(db, 201L, over15MinMs);

    Optional<EndlessRiftSessionService.RiftFloorState> expired = rift.resumeRun(db, 201L);
    check(expired.isEmpty(), "Session older than 15 minutes must not resume");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=201") == 0L,
        "Expired session must be marked active=0 in DB");
    check("EXITED".equals(queryString(db, "SELECT floor_phase FROM rift_sessions WHERE character_id=201")),
        "Expired session must be marked floor_phase=EXITED in DB");

    // Verify 30-day stale session also evicted cleanly
    rift.handleEnter(db, 201L, 22222L, 4001L);
    rift.disconnectSession(201L);
    shiftUpdatedAt(db, 201L, 30L * 24L * 60L * 60L * 1000L);
    check(rift.resumeRun(db, 201L).isEmpty(), "30-day stale session must not resume");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=201") == 0L,
        "30-day stale session must be marked active=0");
  }

  private static void testRemainingTimeExhaustionEviction(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    rift.handleEnter(db, 202L, 33333L, 4001L);
    rift.disconnectSession(202L);

    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE rift_sessions SET remaining_ms=?, updated_at=updated_at-? WHERE character_id=?")) {
      ps.setLong(1, 5_000L);
      ps.setLong(2, 10_000L);
      ps.setLong(3, 202L);
      ps.executeUpdate();
    }

    Optional<EndlessRiftSessionService.RiftFloorState> exhausted = rift.resumeRun(db, 202L);
    check(exhausted.isEmpty(), "Session with remaining_ms <= 0 after offline deduction must expire");
    check(queryLong(db, "SELECT active FROM rift_sessions WHERE character_id=202") == 0L,
        "Exhausted session must be marked active=0");
    check("EXITED".equals(queryString(db, "SELECT floor_phase FROM rift_sessions WHERE character_id=202")),
        "Exhausted session must be marked floor_phase=EXITED");
  }

  private static void testPolicyDeathAndRemainingMsPreservation(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    rift.handleEnter(db, 203L, 44444L, 4001L);

    // Observe skewed player dodge sequence so Boss FisherPolicy adapts away from uniform ln(3)
    int[] dodges = {0, 0, 2, 0, 1, 0, 0};
    for (int lane : dodges) {
      Packet prog = rift.handleProgressFloor(db, 203L, lane, false);
      check(new PacketReader(prog.body()).u32() == 0L, "Dodge progress succeeded");
    }
    check(rift.recordDeath(db, 203L) == 1, "First death recorded");
    check(rift.recordDeath(db, 203L) == 2, "Second death recorded");

    var before = rift.resumeRun(db, 203L).orElseThrow();
    double[] policyBefore = before.bossPolicy();
    double entropyBefore = before.bossEntropy();
    long remainingBefore = rift.remainingMs(203L);
    check(entropyBefore < Math.log(3.0) - 1e-4, "Boss policy entropy adapted below ln(3)");

    // Simulate 1-minute disconnect within the 15-minute resume window
    rift.disconnectSession(203L);
    long offlineMs = 60_000L;
    shiftUpdatedAt(db, 203L, offlineMs);

    var after = rift.resumeRun(db, 203L).orElseThrow();
    double[] policyAfter = after.bossPolicy();
    double entropyAfter = after.bossEntropy();
    long remainingAfter = rift.remainingMs(203L);

    check(policyAfter.length == policyBefore.length, "Restored policy length matches");
    for (int i = 0; i < policyBefore.length; i++) {
      check(Math.abs(policyAfter[i] - policyBefore[i]) < EPSILON,
          "Restored bossPolicy[" + i + "] must match pre-disconnect within 1e-12");
    }
    check(Math.abs(entropyAfter - entropyBefore) < EPSILON,
        "Restored bossEntropy must match pre-disconnect within 1e-12");
    check(rift.deathCount(203L) == 2, "Restored deathCount must equal 2");
    check(remainingAfter <= remainingBefore - offlineMs + 2_000L
        && remainingAfter >= remainingBefore - offlineMs - 5_000L,
        "Restored remainingMs must deduct offline duration: before=" + remainingBefore
            + " after=" + remainingAfter);
    long dbRemaining = queryLong(db, "SELECT remaining_ms FROM rift_sessions WHERE character_id=203");
    check(dbRemaining <= remainingBefore - offlineMs + 2_000L,
        "DB remaining_ms updated with offline deduction");
  }

  private static void testConcurrentResumeAndRewardClaim(Database db) throws Exception {
    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    rift.handleEnter(db, 204L, 55555L, 4001L);
    rift.handleProgressFloor(db, 204L, 1, false);
    moveToBossCell(rift, db, 204L);
    Packet clearResp = rift.handleProgressFloor(db, 204L, 1, true);
    check(new PacketReader(clearResp.body()).u32() == 0L, "Character 204 floor 1 clear succeeded");
    var expected = rift.resumeRun(db, 204L).orElseThrow();
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=204");

    // 8 threads concurrently resume after disconnect
    rift.disconnectSession(204L);
    int workers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      CountDownLatch resumeGate = new CountDownLatch(1);
      List<Future<Optional<EndlessRiftSessionService.RiftFloorState>>> resumeFutures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        resumeFutures.add(pool.submit(() -> {
          resumeGate.await();
          return rift.resumeRun(db, 204L);
        }));
      }
      resumeGate.countDown();
      for (var f : resumeFutures) {
        var state = f.get(15, TimeUnit.SECONDS).orElseThrow();
        check(state.floor() == expected.floor() && state.seed() == expected.seed(),
            "Concurrent resumeRun returned consistent floor/seed");
        check(Math.abs(state.bossEntropy() - expected.bossEntropy()) < EPSILON,
            "Concurrent resumeRun returned consistent bossEntropy");
      }

      // 8 threads concurrently claim floor 1 reward (starting from disconnected state to exercise lock + resume + claim)
      rift.disconnectSession(204L);
      CountDownLatch claimGate = new CountDownLatch(1);
      AtomicInteger code0 = new AtomicInteger();
      AtomicInteger code2 = new AtomicInteger();
      AtomicInteger other = new AtomicInteger();
      List<Future<?>> claimFutures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        claimFutures.add(pool.submit(() -> {
          try {
            claimGate.await();
            Packet resp = rift.handleClaimReward(db, 204L, 1);
            long status = new PacketReader(resp.body()).u32();
            if (status == 0L) {
              code0.incrementAndGet();
            } else if (status == 2L) {
              code2.incrementAndGet();
            } else {
              other.incrementAndGet();
            }
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            other.incrementAndGet();
          }
        }));
      }
      claimGate.countDown();
      for (var f : claimFutures) {
        f.get(15, TimeUnit.SECONDS);
      }
      check(code0.get() == 1, "Exactly 1 concurrent claim must return status 0, got " + code0.get());
      check(code2.get() == workers - 1,
          "Remaining 7 concurrent claims must return status 2, got " + code2.get());
      check(other.get() == 0, "Zero concurrent claims may fail with unexpected status, got " + other.get());
      long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=204");
      check(goldAfter == goldBefore + 100L,
          "game_character.gold must be credited strictly once (+100), got diff=" + (goldAfter - goldBefore));
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static void testLegacySchemaMigration(Database legacyDb) throws Exception {
    long now = System.currentTimeMillis();
    try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE rift_sessions ("
          + "character_id INTEGER PRIMARY KEY, seed INTEGER NOT NULL,"
          + "week_id INTEGER NOT NULL DEFAULT 0,"
          + "current_floor INTEGER NOT NULL, current_cell INTEGER NOT NULL,"
          + "max_cleared_floor INTEGER NOT NULL DEFAULT 0,"
          + "floor_phase TEXT NOT NULL DEFAULT 'EXPLORING',"
          + "pending_blessings TEXT NOT NULL DEFAULT '',"
          + "active INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL)");
      st.execute("INSERT INTO rift_sessions(character_id,seed,week_id,current_floor,current_cell,"
          + "max_cleared_floor,floor_phase,pending_blessings,active,updated_at) VALUES"
          + " (301,98765,4001,2,0,1,'EXPLORING','',1," + now + ")");
    }

    EndlessRiftSessionService.ensureSchema(legacyDb);
    Set<String> cols = new HashSet<>();
    try (Connection conn = legacyDb.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(rift_sessions)")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    check(cols.contains("started_at") && cols.contains("remaining_ms")
        && cols.contains("death_count") && cols.contains("boss_policy_csv")
        && cols.contains("dodge_history_csv"),
        "Legacy rift_sessions table must be migrated with all new columns: " + cols);

    EndlessRiftSessionService rift = new EndlessRiftSessionService();
    var resumed = rift.resumeRun(legacyDb, 301L).orElseThrow();
    check(resumed.floor() == 2 && resumed.seed() == 98765L,
        "Legacy active session resumes cleanly after ALTER TABLE migration");
  }

  private static void moveToBossCell(
      EndlessRiftSessionService rift, Database db, long characterId) {
    var state = rift.resumeRun(db, characterId).orElseThrow();
    List<Integer> path = findShortestDoorPath(state.doorMasks(), state.currentCell(), state.bossCell());
    check(!path.isEmpty(), "BFS must find a valid path to bossCell");
    for (int dir : path) {
      Packet step = rift.handlePacket(db, characterId,
          new Packet(EndlessRiftSessionService.OP_RIFT_MOVE, new PacketWriter().u32(dir).toByteArray()));
      check(new PacketReader(step.body()).u32() == 0L, "Legal BFS move must succeed: dir=" + dir);
    }
  }

  private static List<Integer> findShortestDoorPath(byte[] doorMasks, int start, int target) {
    int total = GRID * GRID;
    int[] prevCell = new int[total];
    int[] prevDir = new int[total];
    Arrays.fill(prevCell, -1);
    Arrays.fill(prevDir, -1);

    ArrayDeque<Integer> queue = new ArrayDeque<>();
    queue.add(start);
    prevCell[start] = start;

    while (!queue.isEmpty()) {
      int cur = queue.removeFirst();
      if (cur == target) {
        break;
      }
      int r = cur / GRID;
      int c = cur % GRID;
      for (int dir = 0; dir < 4; dir++) {
        if ((doorMasks[cur] & (1 << dir)) == 0) {
          continue;
        }
        int next = (r + DIR_DR[dir]) * GRID + (c + DIR_DC[dir]);
        if (prevCell[next] == -1) {
          prevCell[next] = cur;
          prevDir[next] = dir;
          queue.add(next);
        }
      }
    }

    if (prevCell[target] == -1) {
      return List.of();
    }
    List<Integer> dirs = new ArrayList<>();
    for (int cur = target; cur != start; cur = prevCell[cur]) {
      dirs.add(prevDir[cur]);
    }
    Collections.reverse(dirs);
    return dirs;
  }

  private static void shiftUpdatedAt(Database db, long characterId, long deltaMs) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE rift_sessions SET updated_at = updated_at - ? WHERE character_id = ?")) {
      ps.setLong(1, deltaMs);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for " + sql);
      return rs.getString(1);
    }
  }
}
