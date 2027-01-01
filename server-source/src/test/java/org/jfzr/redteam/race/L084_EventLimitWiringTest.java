// 【模块职责】L084 活动本限次 32 线程回归套件：对比 c76e293b7 生产基线与 L084_EventLimitTxnGuard 胶囊保护效果。
// 【上游入口与下游输出】独立 main 入口驱动 P12WaveRouter(0x81A0)、L084_EventLimitTxnGuard 与 StageEntryResourceTxn，读写隔离临时 SQLite 库。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射；胶囊保护下主城防抖仅扣 1 次额度且 expired==0，0 额度标准进本事务必须原子回滚拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】维护窗口完成 1 行接线前后均可直接运行本类验收；严禁修改存量表数值或玩家库。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyOutcome;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.EntryVerifyStatus;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.ReserveOutcome;
import org.jfzr.redteam.guards.L084_EventLimitTxnGuard.ReserveStatus;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class L084_EventLimitWiringTest {
  private static final int THREADS = 32;
  private static final int DAILY_LIMIT = 2;
  private static final int WEEKLY_LIMIT = 6;
  private static final String TOWN_STAGE = "Village_01";
  private static final String EVENT_STAGE = "Event_L084_WiringVault";
  private static final String NORMAL_STAGE = "Normal_L084_Dungeon";
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L084_EventLimitWiringTest() {}

  private static void check(boolean condition, String label) {
    CHECKS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L084_EventLimitWiringTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l084-event-limit-wiring-");
    Path dbPath = tempDir.resolve("l084_wiring.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db, dao);

      probeProductionBaseline(db, dao);
      testGuardTown32ThreadBurstSingleDebit(db, dao);
      testGuardRejectsStandardEntryAfterQuotaExhausted(db, dao);
      testGuard32ThreadMultiAltDirectEntryAtomicCap(db, dao);
      testGuardActiveTicketNoDoubleChargeAndNormalBypass(db, dao);

      System.out.println(
          "PASS L084_EventLimitWiringTest checks=" + CHECKS.get() + " threads=" + THREADS);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void seedFixture(Database db, P12WaveStateDao dao) throws SQLException {
    dao.runAtomic(
        true,
        conn -> {
          StageEventLimitStore.ensureSchema(conn);
          return null;
        });
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, "
              + "origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT)");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(4001, 'l084_base_4001')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(4002, 'l084_guard_4002')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(4003, 'l084_alts_4003')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(4004, 'l084_flow_4004')");
      insertCharacter(st, 401, 4001L, 0);
      insertCharacter(st, 402, 4002L, 0);
      insertCharacter(st, 404, 4004L, 0);
      for (int i = 0; i < THREADS; i++) {
        insertCharacter(st, 501 + i, 4003L, i);
      }
    }
    StageEventLimitStore.configureStageLimitRule(
        dao, EVENT_STAGE, DAILY_LIMIT, WEEKLY_LIMIT, true, 10);
  }

  private static void insertCharacter(Statement st, int charId, long accountId, int slot)
      throws SQLException {
    st.executeUpdate(
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level) VALUES("
            + charId + ", " + accountId + ", " + slot + ", 'Hero" + charId + "', 70)");
  }

  /**
   * Probes live production 0x81A0 + unguarded StageEntryResourceTxn behavior on the current build.
   * Reports whether c76e293b7 is unwired (VULN-2 active) or already wired in maintenance window.
   */
  private static void probeProductionBaseline(Database db, P12WaveStateDao dao) throws Exception {
    Session townSession = makeTownSession(401, 4001L);
    byte[] body = RoleListBuilder.wstr(EVENT_STAGE);
    int okCount = runTown0x81A0Barrier(db, townSession, body);

    Instant now = Instant.now();
    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 4001L, now);
    int dailyUsed = snap.dailyUsed().getOrDefault(EVENT_STAGE, 0);
    int activeRows = countSessionsByState(db, 401, "ACTIVE");
    int expiredRows = countSessionsByState(db, 401, "EXPIRED");

    markSessionEnded(db, 401, now.toEpochMilli() + 1_000L);
    LocalDate day = DailyGrants.businessDay(now);
    StageEntryResourceTxn.Request req = buildDirectEntryRequest(401L, EVENT_STAGE, day);
    boolean decoupledEntryAllowed = tryDirectEntryUnguarded(db, req);

    String statusTag =
        (dailyUsed == 1 && expiredRows == 0 && !decoupledEntryAllowed) ? "WIRED" : "UNWIRED";
    System.out.println(
        "[BASELINE][" + statusTag + "] town32T_0x81A0 ok=" + okCount
            + " used=" + dailyUsed + "/" + DAILY_LIMIT
            + " active=" + activeRows + " expired=" + expiredRows
            + " decoupledEntryAllowed=" + decoupledEntryAllowed);

    check(dailyUsed >= 1 && dailyUsed <= DAILY_LIMIT,
        "baseline dailyUsed must stay within [1," + DAILY_LIMIT + "], got=" + dailyUsed);
    check(okCount >= 1, "baseline must produce at least 1 allowed 0x81A0 response");
  }

  private static int runTown0x81A0Barrier(Database db, Session townSession, byte[] body)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Boolean>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> dispatch0x81A0(db, townSession, body, barrier)));
      }
      int okCount = 0;
      for (Future<Boolean> future : futures) {
        if (Boolean.TRUE.equals(future.get(20, TimeUnit.SECONDS))) {
          okCount++;
        }
      }
      return okCount;
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean dispatch0x81A0(
      Database db, Session session, byte[] body, CyclicBarrier barrier) throws Exception {
    barrier.await(15, TimeUnit.SECONDS);
    List<Packet> sink = new ArrayList<>(1);
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12CombatStageService.OP_START_EVENT_STAGE, body), sink::add);
    check(handled && sink.size() == 1, "0x81A0 dispatch must emit exactly 1 reply");
    Map<String, Object> reply =
        P12BinaryWireCodec.decodeS2c(sink.get(0).opcode(), sink.get(0).body());
    return Boolean.TRUE.equals(reply.get("IsValidationPass"));
  }

  private static boolean tryDirectEntryUnguarded(
      Database db, StageEntryResourceTxn.Request req) {
    try {
      StageEntryResourceTxn.Outcome out =
          StageEntryResourceTxn.execute(
              db, null, req, (conn, recorded) -> StageEntryResourceTxn.recordEntryInTxn(conn, req));
      return out != null;
    } catch (SQLException rejected) {
      return false;
    }
  }

  /**
   * Requirement 1: 32-thread CyclicBarrier in town (Village_01) against L084_EventLimitTxnGuard
   * must reserve quota exactly once (ok=1 debit, 31 idempotent ticket reuses) with expired==0.
   */
  private static void testGuardTown32ThreadBurstSingleDebit(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant now = Instant.now();
    Session townSession = makeTownSession(402, 4002L);
    List<ReserveOutcome> outcomes = runGuardReserveBarrier(dao, 402, townSession, now);

    int allowed = 0;
    int reserved = 0;
    int reused = 0;
    for (ReserveOutcome outcome : outcomes) {
      if (outcome.allowed()) {
        allowed++;
      }
      if (outcome.status() == ReserveStatus.RESERVED) {
        reserved++;
      } else if (outcome.status() == ReserveStatus.REUSED_ACTIVE_TICKET) {
        reused++;
      }
    }

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 4002L, now);
    int dailyUsed = snap.dailyUsed().getOrDefault(EVENT_STAGE, 0);
    int weeklyUsed = snap.weeklyUsed().getOrDefault(EVENT_STAGE, 0);
    int activeRows = countSessionsByState(db, 402, "ACTIVE");
    int expiredRows = countSessionsByState(db, 402, "EXPIRED");

    System.out.println(
        "[GUARD][TOWN-32T] ok=" + reserved + " reused=" + reused
            + " used=" + dailyUsed + "/" + DAILY_LIMIT
            + " active=" + activeRows + " expired=" + expiredRows);

    check(allowed == THREADS, "all 32 idempotent town calls allowed, got=" + allowed);
    check(reserved == 1, "strictly 1 quota debit (ok=1), got=" + reserved);
    check(reused == THREADS - 1, "31 threads must reuse ACTIVE ticket, got=" + reused);
    check(dailyUsed == 1, "dailyUsed must equal 1, got=" + dailyUsed);
    check(weeklyUsed == 1, "weeklyUsed must equal 1, got=" + weeklyUsed);
    check(activeRows == 1, "active hunting sessions must equal 1, got=" + activeRows);
    check(expiredRows == 0, "expired hunting sessions must equal 0, got=" + expiredRows);
  }

  private static List<ReserveOutcome> runGuardReserveBarrier(
      P12WaveStateDao dao, int charId, Session townSession, Instant now) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<ReserveOutcome>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(15, TimeUnit.SECONDS);
                  return L084_EventLimitTxnGuard.checkAndReserveEventQuota(
                      dao, charId, townSession, EVENT_STAGE, now);
                }));
      }
      List<ReserveOutcome> results = new ArrayList<>(THREADS);
      for (Future<ReserveOutcome> future : futures) {
        results.add(future.get(20, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Requirement 2: After exhausting 2/2 daily quota and closing ACTIVE ticket, standard entry via
   * StageEntryResourceTxn guarded by L084_EventLimitTxnGuard must be atomically rejected.
   */
  private static void testGuardRejectsStandardEntryAfterQuotaExhausted(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.now();
    LocalDate day = DailyGrants.businessDay(now);
    Session townSession = makeTownSession(402, 4002L);

    markSessionEnded(db, 402, now.toEpochMilli() + 1_000L);
    ReserveOutcome second =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 402, townSession, EVENT_STAGE, now);
    check(second.allowed() && second.status() == ReserveStatus.RESERVED && second.dailyUsed() == 2,
        "second reservation must reach dailyUsed=2/2");
    markSessionEnded(db, 402, now.toEpochMilli() + 2_000L);

    ReserveOutcome third =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 402, townSession, EVENT_STAGE, now);
    check(!third.allowed() && third.status() == ReserveStatus.REJECTED_DAILY_LIMIT,
        "third 0x81A0 must be rejected by REJECTED_DAILY_LIMIT");

    int entriesBefore = countDungeonEntries(db, 402, EVENT_STAGE);
    StageEntryResourceTxn.Request req = buildDirectEntryRequest(402L, EVENT_STAGE, day);
    StageEntryResourceTxn.BeforeCommitHook wrapped =
        L084_EventLimitTxnGuard.wrapBeforeCommit(
            4002L, 402L, EVENT_STAGE, (conn, recorded) -> StageEntryResourceTxn.recordEntryInTxn(conn, req));
    boolean rejected = false;
    try {
      StageEntryResourceTxn.execute(db, null, req, wrapped);
    } catch (SQLException expected) {
      rejected = true;
    }

    int entriesAfter = countDungeonEntries(db, 402, EVENT_STAGE);
    int dailyUsedAfter =
        StageEventLimitStore.listAccountLimits(dao, 4002L, Instant.now())
            .dailyUsed()
            .getOrDefault(EVENT_STAGE, 0);

    System.out.println(
        "[GUARD][ZERO-QUOTA-ENTRY] rejected=" + rejected
            + " entryDelta=" + (entriesAfter - entriesBefore)
            + " dailyUsed=" + dailyUsedAfter + "/" + DAILY_LIMIT);

    check(rejected, "zero-quota standard entry must throw SQLException and roll back");
    check(entriesAfter == entriesBefore, "rolled-back entry must not write character_dungeon_entry");
    check(dailyUsedAfter == DAILY_LIMIT, "dailyUsed must stay at 2 after rejection");
  }

  /**
   * 32 distinct alts on account 4003 racing guarded StageEntryResourceTxn behind a CyclicBarrier
   * must allow strictly DAILY_LIMIT (2) entries and reject the remaining 30.
   */
  private static void testGuard32ThreadMultiAltDirectEntryAtomicCap(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.now();
    LocalDate day = DailyGrants.businessDay(now);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int charId = 501 + i;
        futures.add(
            pool.submit(() -> runGuardedDirectEntry(db, charId, day, now, barrier, succeeded, rejected)));
      }
      for (Future<?> future : futures) {
        future.get(25, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    int dailyUsed =
        StageEventLimitStore.listAccountLimits(dao, 4003L, now)
            .dailyUsed()
            .getOrDefault(EVENT_STAGE, 0);
    System.out.println(
        "[GUARD][MULTI-ALT-32T] succeeded=" + succeeded.get()
            + " rejected=" + rejected.get()
            + " dailyUsed=" + dailyUsed + "/" + DAILY_LIMIT);

    check(succeeded.get() == DAILY_LIMIT, "only 2 of 32 alts may enter, got=" + succeeded.get());
    check(rejected.get() == THREADS - DAILY_LIMIT, "30 alts must be rejected, got=" + rejected.get());
    check(dailyUsed == DAILY_LIMIT, "account 4003 dailyUsed must equal 2, got=" + dailyUsed);
  }

  private static void runGuardedDirectEntry(
      Database db,
      int charId,
      LocalDate day,
      Instant now,
      CyclicBarrier barrier,
      AtomicInteger succeeded,
      AtomicInteger rejected) {
    try {
      barrier.await(15, TimeUnit.SECONDS);
      StageEntryResourceTxn.Request req = buildDirectEntryRequest(charId, EVENT_STAGE, day);
      StageEntryResourceTxn.execute(
          db,
          null,
          req,
          (conn, recorded) -> {
            L084_EventLimitTxnGuard.verifyOrThrow(conn, 4003L, charId, EVENT_STAGE, now);
            StageEntryResourceTxn.recordEntryInTxn(conn, req);
          });
      succeeded.incrementAndGet();
    } catch (SQLException expected) {
      rejected.incrementAndGet();
    } catch (Exception unexpected) {
      throw new AssertionError("multi-alt direct entry failed for char=" + charId, unexpected);
    }
  }

  /**
   * Verifies 0x81A0 reserve followed by guarded StageEntryResourceTxn uses AUTHORIZED_ACTIVE_TICKET
   * without double-debiting, and unconfigured normal stages fast-path BYPASS_NO_RULE.
   */
  private static void testGuardActiveTicketNoDoubleChargeAndNormalBypass(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant now = Instant.now();
    LocalDate day = DailyGrants.businessDay(now);
    Session townSession = makeTownSession(404, 4004L);

    ReserveOutcome reserved =
        L084_EventLimitTxnGuard.checkAndReserveEventQuota(dao, 404, townSession, EVENT_STAGE, now);
    check(reserved.allowed() && reserved.dailyUsed() == 1, "initial reserve dailyUsed==1");

    EntryVerifyOutcome eventVerify = executeAndCaptureVerify(db, 4004L, 404L, EVENT_STAGE, day, now);
    check(eventVerify.status() == EntryVerifyStatus.AUTHORIZED_ACTIVE_TICKET
        && eventVerify.usedActiveTicket(), "entry after 0x81A0 must reuse ACTIVE ticket");

    int dailyUsed =
        StageEventLimitStore.listAccountLimits(dao, 4004L, now)
            .dailyUsed()
            .getOrDefault(EVENT_STAGE, 0);
    check(dailyUsed == 1, "ACTIVE ticket entry must not double-debit dailyUsed, got=" + dailyUsed);

    EntryVerifyOutcome normalVerify =
        executeAndCaptureVerify(db, 4004L, 404L, NORMAL_STAGE, day, now);
    check(normalVerify.allowed() && normalVerify.status() == EntryVerifyStatus.BYPASS_NO_RULE,
        "normal stage without rule must fast-path BYPASS_NO_RULE");
  }

  private static EntryVerifyOutcome executeAndCaptureVerify(
      Database db, long accountId, long charId, String stageId, LocalDate day, Instant now)
      throws SQLException {
    StageEntryResourceTxn.Request req = buildDirectEntryRequest(charId, stageId, day);
    EntryVerifyOutcome[] holder = new EntryVerifyOutcome[1];
    StageEntryResourceTxn.Outcome out =
        StageEntryResourceTxn.execute(
            db,
            null,
            req,
            (conn, recorded) -> {
              holder[0] = L084_EventLimitTxnGuard.verifyOrThrow(conn, accountId, charId, stageId, now);
              StageEntryResourceTxn.recordEntryInTxn(conn, req);
            });
    check(out != null && holder[0] != null, "guarded entry must succeed for stage=" + stageId);
    return holder[0];
  }

  private static Session makeTownSession(int charId, long accountId) {
    Session session = new Session("l084-wiring-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.currentStage(TOWN_STAGE);
    return session;
  }

  private static StageEntryResourceTxn.Request buildDirectEntryRequest(
      long characterId, String stageId, LocalDate day) {
    return new StageEntryResourceTxn.Request(
        characterId,
        stageId,
        "NORMAL",
        TOWN_STAGE,
        null,
        day,
        0,
        null,
        0,
        null,
        null,
        null,
        new ParallelMazeRules.EntryCheck(true, "ok", null, 0, 0, false));
  }

  private static void markSessionEnded(Database db, int characterId, long endedAt)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE g12_npc_hunting_session SET state = 'ENDED', ended_at = ? "
                    + "WHERE character_id = ?")) {
      ps.setLong(1, endedAt);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static int countSessionsByState(Database db, int characterId, String state)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM g12_npc_hunting_session WHERE character_id = ? AND state = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, state);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countDungeonEntries(Database db, int characterId, String stageId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id = ? AND stage_id = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
