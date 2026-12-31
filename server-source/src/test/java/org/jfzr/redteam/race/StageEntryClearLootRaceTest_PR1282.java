// 【模块职责】32 线程 CyclicBarrier 四连齐射红队回归套件与 6 项 L084 防御胶囊（含故障注入）门禁。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中驱动 StageEntryResourceTxn、StageClearRewards、StageSettlementDao、MonsterLootDao 与 L084 胶囊守卫。
// 【线程模型与不变量】每个用例独占临时目录与独立 SQLite 文件并在 finally 递归清理；32 线程齐射与故障注入均要求 100% 防御率。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅新增本独占测试文件；保持全部 4 项核心断言与 6 项 L084 防御胶囊断言，修改后离线编译并多次复跑。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class StageEntryClearLootRaceTest_PR1282 {
  private static final int THREADS = 32;
  private static final long TIMEOUT_SEC = 30L;
  private static final String STAGE_ID = "RedTeamStage01";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final String RELIC_ID = "BossRelic";
  private static final LocalDate DAY = LocalDate.of(2026, 12, 30);
  private static final VipEffectsDao.Active NO_VIP =
      new VipEffectsDao.Active(1, "BRONZE", false, Map.of());

  private StageEntryClearLootRaceTest_PR1282() {}

  public static void main(String[] args) throws Exception {
    int passed = 0;
    int total = 10;

    runIsolated("salvo1-entry", StageEntryClearLootRaceTest_PR1282::salvo1LastFatigueAndTicketEntry);
    passed++;
    runIsolated("salvo2-clear-card", StageEntryClearLootRaceTest_PR1282::salvo2MixedClearAndCardClaim);
    passed++;
    runIsolated("salvo3-card-slots", StageEntryClearLootRaceTest_PR1282::salvo3CardSlotPenetration);
    passed++;
    runIsolated("salvo4-loot-grab", StageEntryClearLootRaceTest_PR1282::salvo4FourPlayersEightThreadsLoot);
    passed++;
    runIsolated("l084-rechallenge", StageEntryClearLootRaceTest_PR1282::verifyL084RechallengeGateGuard);
    passed++;
    runIsolated("l084-event-limit", StageEntryClearLootRaceTest_PR1282::verifyL084EventLimitTxnGuard);
    passed++;
    runIsolated("l084-entry-lock", StageEntryClearLootRaceTest_PR1282::verifyL084SessionEntryLockGuard);
    passed++;
    runIsolated("l084-publish", StageEntryClearLootRaceTest_PR1282::verifyL084SettlementPublishGuard);
    passed++;
    runIsolated("l084-g12-progress", StageEntryClearLootRaceTest_PR1282::verifyL084G12AtomicProgressGuard);
    passed++;
    runIsolated("l084-eviction-loot", StageEntryClearLootRaceTest_PR1282::verifyL084EvictionLootGuard);
    passed++;

    double rate = (passed * 100.0) / total;
    System.out.printf(
        "PASS StageEntryClearLootRaceTest: %d/%d cases passed (defenseRate=%.1f%%, threads=%d)%n",
        passed, total, rate, THREADS);
  }

  // ==================== Core Salvo 1 ====================
  private static void salvo1LastFatigueAndTicketEntry(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("salvo1.db").toString(), SoloBalance.VANILLA)) {
      seedEntryDb(db, 1L, 99, 100, 1, 1000L);
      StageInfoDao stageInfos = new StageInfoDao(db);
      StageEntryResourceTxn.Request req = buildEntryRequest(1L, 1, 1);

      List<Boolean> results = runSalvo32(idx -> StageEntryResourceTxn.execute(db, stageInfos, req) != null);
      long ok = results.stream().filter(Boolean::booleanValue).count();
      long ticketsLeft = scalar(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='" + TICKET_ID + "'");
      long dailyEntries = scalar(db,
          "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1 AND stage_id='" + STAGE_ID + "'");
      long baseSpent = scalar(db, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
      long goldLeft = scalar(db, "SELECT gold FROM game_character WHERE id=1");

      require(ok == 1, "Salvo1 expected ok==1, got " + ok);
      require(ticketsLeft == 0, "Salvo1 expected ticketsLeft==0, got " + ticketsLeft);
      require(dailyEntries == 1, "Salvo1 expected dailyEntries==1, got " + dailyEntries);
      require(baseSpent == 100, "Salvo1 expected baseSpent==100, got " + baseSpent);
      require(goldLeft == 900, "Salvo1 expected goldLeft==900, got " + goldLeft);
      System.out.println("  [OK] Salvo 1 (32T entry): ok=1 ticketsLeft=0 dailyEntries=1");
    }
  }

  // ==================== Core Salvo 2 ====================
  private static void salvo2MixedClearAndCardClaim(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("salvo2.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementDb(db, 1L, 1000L, 50L, 500L);
      String runId = "run-salvo2-mixed";
      StageSettlementDao dao = new StageSettlementDao(db, new Random(8402L));
      dao.prepare(1L, runId, STAGE_ID, "NORMAL", "SS", 8);
      Method commitMethod = findStageClearCommitMethod();
      byte[] clearBody = new byte[] {0, 0, (byte) 0x80, 0x3F};

      List<String> outcomes = runSalvo32(idx -> {
        if (idx < 16) {
          try (Connection conn = db.open()) {
            Object res = commitMethod.invoke(
                null, conn, 1L, runId, STAGE_ID, "NORMAL", 12.5f, clearBody);
            return "CLEAR:" + res;
          }
        }
        StageSettlementDao.Claim claim = dao.claim(1L, runId, idx % 8);
        return "CLAIM:" + claim.code() + ":" + claim.replay();
      });

      long clearRows = scalar(db,
          "SELECT COUNT(*) FROM stage_clear_commit WHERE character_id=1 AND run_id='" + runId + "'");
      long goldAfter = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long goldDelta = goldAfter - 500L;
      long claimedRuns = scalar(db,
          "SELECT COUNT(*) FROM stage_settlement_run WHERE character_id=1 AND run_id='" + runId
              + "' AND claimed_at IS NOT NULL");

      require(outcomes.size() == THREADS, "Salvo2 expected 32 outcomes");
      require(clearRows == 1, "Salvo2 expected clearRows==1, got " + clearRows);
      require(claimedRuns == 1, "Salvo2 expected claimedRuns==1, got " + claimedRuns);
      require(goldDelta == 1050L, "Salvo2 expected goldDelta==1050, got " + goldDelta);
      System.out.println("  [OK] Salvo 2 (32T mixed clear+claim): clearRows=1 goldDelta=1050");
    }
  }

  // ==================== Core Salvo 3 ====================
  private static void salvo3CardSlotPenetration(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("salvo3.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementDb(db, 1L, 0L, 50L, 200L);
      String runId = "run-salvo3-slots";
      StageSettlementDao dao = new StageSettlementDao(db, new Random(8403L));
      dao.prepare(1L, runId, STAGE_ID, "NORMAL", "SS", 8);
      int[] invalidSlots = {-1, -2, -3, -8, -99, -1000, Integer.MIN_VALUE, 8, 9, 10, 11, 16, 32, 64, 999, Integer.MAX_VALUE};

      List<StageSettlementDao.Claim> claims = runSalvo32(idx -> {
        int slot = idx < 16 ? (idx % 8) : invalidSlots[idx - 16];
        return dao.claim(1L, runId, slot);
      });

      long firstClaims = claims.stream()
          .filter(c -> "OK".equals(c.code()) && !c.replay())
          .count();
      long invalidIdx = claims.stream()
          .filter(c -> "INVALID_INDEX".equals(c.code()))
          .count();
      long goldDelta = scalar(db, "SELECT gold FROM game_character WHERE id=1") - 200L;

      require(firstClaims == 1, "Salvo3 expected firstClaims==1, got " + firstClaims);
      require(invalidIdx == 16, "Salvo3 expected invalidIdx==16, got " + invalidIdx);
      require(goldDelta == 50L, "Salvo3 expected goldDelta==50, got " + goldDelta);
      System.out.println("  [OK] Salvo 3 (32T 0..7 slot penetration): firstClaims=1 invalidIdx=16");
    }
  }

  // ==================== Core Salvo 4 ====================
  private static void salvo4FourPlayersEightThreadsLoot(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("salvo4.db").toString(), SoloBalance.VANILLA)) {
      seedLootDb(db, new long[] {101L, 102L, 103L, 104L});
      String runId = "run-salvo4-party";
      int dropUid = insertGroundDrop(db, 101L, runId, "sec1", 1, RELIC_ID, 1, 0L, 50f, 0f, 50f);
      MonsterLootDao dao = new MonsterLootDao(db, new Random(8404L));
      long[] players = {101L, 102L, 103L, 104L};

      List<MonsterLootDao.Claim> claims = runSalvo32(idx -> {
        long charId = players[idx / 8];
        return dao.claim(charId, runId, "sec1", dropUid, 55f, 0f, 55f);
      });

      long granted = claims.stream()
          .filter(c -> c.result() == 0 && !c.replay())
          .count();
      long inventoryRows = scalar(db,
          "SELECT COUNT(*) FROM character_inventory WHERE item_id='" + RELIC_ID + "'");
      long nonOwnerRows = scalar(db,
          "SELECT COUNT(*) FROM character_inventory WHERE character_id<>101 AND item_id='" + RELIC_ID + "'");

      require(granted == 1, "Salvo4 expected granted==1, got " + granted);
      require(inventoryRows == 1, "Salvo4 expected inventoryRows==1, got " + inventoryRows);
      require(nonOwnerRows == 0, "Salvo4 expected nonOwnerRows==0, got " + nonOwnerRows);
      System.out.println("  [OK] Salvo 4 (4P x 8T loot grab): granted=1 inventoryRows=1");
    }
  }

  // ==================== L084 Capsule 1: RechallengeGateGuard ====================
  private static void verifyL084RechallengeGateGuard(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("l084_rechallenge.db").toString(), SoloBalance.VANILLA)) {
      seedEntryDb(db, 1L, 99, 100, 0, 1000L);
      execSql(db,
          "CREATE TABLE p12_progression_state(character_id INTEGER NOT NULL, scope TEXT NOT NULL,"
              + " state_value TEXT NOT NULL, level_value INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(character_id, scope))",
          "INSERT INTO p12_progression_state VALUES(1,'role_change_ready','READY',0)",
          "INSERT INTO p12_progression_state VALUES(1,'stage_rechallenges','" + STAGE_ID + "',0)");

      L084_RechallengeGateGuard guard = new L084_RechallengeGateGuard(db);
      List<Boolean> results = runSalvo32(idx -> guard.tryRechallenge(1L, STAGE_ID, 1, false));
      long ok = results.stream().filter(Boolean::booleanValue).count();
      long spent = scalar(db, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
      long rechallenges = scalar(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=1 AND scope='stage_rechallenges'");
      require(ok == 1, "L084_RechallengeGateGuard expected ok==1, got " + ok);
      require(spent == 100, "L084_RechallengeGateGuard expected base_spent==100, got " + spent);
      require(rechallenges == 1, "L084_RechallengeGateGuard expected rechallenges==1, got " + rechallenges);

      // Fault injection: restore 1 fatigue, inject abort mid-txn, verify zero fatigue leak.
      execSql(db, "UPDATE character_fatigue SET base_spent=99 WHERE character_id=1");
      boolean faultBlocked = !guard.tryRechallenge(1L, STAGE_ID, 1, true);
      require(faultBlocked, "L084_RechallengeGateGuard fault injection must fail closed");
      require(scalar(db, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == 99,
          "L084_RechallengeGateGuard fault must roll back fatigue");
      require(scalar(db,
          "SELECT level_value FROM p12_progression_state WHERE character_id=1 AND scope='stage_rechallenges'") == 1,
          "L084_RechallengeGateGuard fault must not increment rechallenges");
      System.out.println("  [OK] L084_RechallengeGateGuard: 32T=1/32 + fault rollback 100%");
    }
  }

  // ==================== L084 Capsule 2: EventLimitTxnGuard ====================
  private static void verifyL084EventLimitTxnGuard(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("l084_event.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        StageEventLimitStore.ensureSchema(conn);
      }
      execSql(db,
          "CREATE TABLE p12_progression_state(character_id INTEGER NOT NULL, scope TEXT NOT NULL,"
              + " state_value TEXT NOT NULL, level_value INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(character_id, scope))",
          "INSERT INTO g12_account_stage_limit_rule VALUES('Event_GoldVault', 1, 10, 1, 1)");

      L084_EventLimitTxnGuard guard = new L084_EventLimitTxnGuard(db);
      int[] chars = {201, 202, 203, 204};
      List<Boolean> results = runSalvo32(idx ->
          guard.tryEnterEventStage(9001L, chars[idx / 8], "Event_GoldVault", "2026-12-30", "2026-W53", false));
      long ok = results.stream().filter(Boolean::booleanValue).count();
      long dailyUsed = scalar(db,
          "SELECT COALESCE(SUM(used_count),0) FROM g12_account_stage_limit_usage "
              + "WHERE account_id=9001 AND stage_key='Event_GoldVault' AND period_type='DAILY'");
      long activeSessions = scalar(db,
          "SELECT COUNT(*) FROM g12_npc_hunting_session WHERE state='ACTIVE'");
      long progTotal = scalar(db,
          "SELECT COALESCE(SUM(level_value),0) FROM p12_progression_state WHERE scope='event_stage_runs'");

      require(ok == 1, "L084_EventLimitTxnGuard expected ok==1, got " + ok);
      require(dailyUsed == 1, "L084_EventLimitTxnGuard expected dailyUsed==1, got " + dailyUsed);
      require(activeSessions == 1, "L084_EventLimitTxnGuard expected activeSessions==1, got " + activeSessions);
      require(progTotal == 1, "L084_EventLimitTxnGuard expected progTotal==1, got " + progTotal);

      // Fault injection: allow daily limit 2, inject fault on progression write, verify full rollback.
      execSql(db, "UPDATE g12_account_stage_limit_rule SET daily_limit=2 WHERE stage_key='Event_GoldVault'");
      boolean faultBlocked = !guard.tryEnterEventStage(
          9001L, 205, "Event_GoldVault", "2026-12-30", "2026-W53", true);
      require(faultBlocked, "L084_EventLimitTxnGuard fault injection must fail closed");
      require(scalar(db,
          "SELECT COALESCE(SUM(used_count),0) FROM g12_account_stage_limit_usage "
              + "WHERE account_id=9001 AND stage_key='Event_GoldVault' AND period_type='DAILY'") == 1,
          "L084_EventLimitTxnGuard fault must roll back daily usage");
      require(scalar(db, "SELECT COUNT(*) FROM g12_npc_hunting_session WHERE character_id=205") == 0,
          "L084_EventLimitTxnGuard fault must roll back hunting session");
      System.out.println("  [OK] L084_EventLimitTxnGuard: 32T=1/32 + fault rollback 100%");
    }
  }

  // ==================== L084 Capsule 3: SessionEntryLockGuard ====================
  private static void verifyL084SessionEntryLockGuard(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("l084_entry_lock.db").toString(), SoloBalance.VANILLA)) {
      seedEntryDb(db, 1L, 99, 100, 1, 1000L);
      StageInfoDao stageInfos = new StageInfoDao(db);
      StageEntryResourceTxn.Request req = buildEntryRequest(1L, 1, 1);
      L084_SessionEntryLockGuard lockGuard = new L084_SessionEntryLockGuard();
      AtomicInteger dbCalls = new AtomicInteger();

      List<Boolean> results = runSalvo32(idx -> lockGuard.runWithCharacterEntryLock(1L, "sess-" + idx, () -> {
        dbCalls.incrementAndGet();
        return StageEntryResourceTxn.execute(db, stageInfos, req) != null;
      }));
      long ok = results.stream().filter(Boolean::booleanValue).count();
      require(ok == 1, "L084_SessionEntryLockGuard expected ok==1, got " + ok);
      require(dbCalls.get() < THREADS, "L084_SessionEntryLockGuard must shed concurrent duplicate entries");
      require(!lockGuard.isLocked(1L), "L084_SessionEntryLockGuard must release lease after completion");

      // Fault injection: re-seed 1 ticket + 1 fatigue + maxDaily=2, throw in beforeCommit, verify lease & DB rollback.
      execSql(db,
          "UPDATE character_fatigue SET base_spent=99 WHERE character_id=1",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(1,2,1,2002,0,'" + TICKET_ID + "',1,'COMMON',100,1,0,1,'',0)");
      StageEntryResourceTxn.Request req2 = buildEntryRequest(1L, 1, 2);
      boolean faultThrew = false;
      try {
        lockGuard.runWithCharacterEntryLock(1L, "sess-fault", () -> {
          StageEntryResourceTxn.execute(db, stageInfos, req2, (conn, recorded) -> {
            throw new SQLException("injected beforeCommit fault");
          });
          return true;
        });
      } catch (SQLException expected) {
        faultThrew = true;
      }
      require(faultThrew, "L084_SessionEntryLockGuard expected injected SQLException");
      require(!lockGuard.isLocked(1L), "L084_SessionEntryLockGuard must release lease on fault");
      require(scalar(db, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == 1,
          "L084_SessionEntryLockGuard fault must roll back daily entry");
      boolean retryOk = lockGuard.runWithCharacterEntryLock(1L, "sess-retry",
          () -> StageEntryResourceTxn.execute(db, stageInfos, req2) != null);
      require(retryOk, "L084_SessionEntryLockGuard clean retry after fault must succeed");
      System.out.println("  [OK] L084_SessionEntryLockGuard: 32T=1/32 + fault release & retry 100%");
    }
  }

  // ==================== L084 Capsule 4: SettlementPublishGuard ====================
  private static void verifyL084SettlementPublishGuard(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("l084_publish.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementDb(db, 1L, 0L, 50L, 100L);
      StageSettlementDao dao = new StageSettlementDao(db, new Random(8405L));
      String runId = "run-l084-publish";
      L084_SettlementPublishGuard guard = new L084_SettlementPublishGuard();
      AtomicInteger published = new AtomicInteger();
      AtomicInteger reserved = new AtomicInteger();
      AtomicInteger committed = new AtomicInteger();

      runSalvo32(idx -> {
        if (guard.tryPublish(runId)) {
          published.incrementAndGet();
        }
        long claimEpoch = guard.tryReserve(runId);
        if (claimEpoch > 0) {
          reserved.incrementAndGet();
          dao.prepare(1L, runId, STAGE_ID, "NORMAL", "SS", 8);
          guard.markCommitted(runId, claimEpoch);
          committed.incrementAndGet();
        }
        return claimEpoch > 0;
      });

      long boardRows = scalar(db,
          "SELECT COUNT(*) FROM stage_settlement_run WHERE character_id=1 AND run_id='" + runId + "'");
      require(published.get() == 1, "L084_SettlementPublishGuard expected published==1, got " + published.get());
      require(reserved.get() == 1, "L084_SettlementPublishGuard expected reserved==1, got " + reserved.get());
      require(committed.get() == 1, "L084_SettlementPublishGuard expected committed==1, got " + committed.get());
      require(boardRows == 1, "L084_SettlementPublishGuard expected boardRows==1, got " + boardRows);

      // Fault injection on a second run: reserve -> inject failure -> retry(claim) -> clean retry succeeds once.
      String faultRun = "run-l084-publish-fault";
      require(guard.tryPublish(faultRun), "faultRun initial publish must succeed");
      long epoch1 = guard.tryReserve(faultRun);
      require(epoch1 > 0, "faultRun first reserve must succeed");
      guard.retry(faultRun, epoch1);
      long epoch2 = guard.tryReserve(faultRun);
      require(epoch2 > epoch1, "faultRun retry reserve must succeed with monotonic epoch");
      dao.prepare(1L, faultRun, STAGE_ID, "NORMAL", "SS", 8);
      guard.markCommitted(faultRun, epoch2);
      require(guard.tryReserve(faultRun) < 0, "faultRun post-commit reserve must be rejected");
      System.out.println("  [OK] L084_SettlementPublishGuard: 32T=1/32 + fault retry recovery 100%");
    }
  }

  // ==================== L084 Capsule 5: G12AtomicProgressGuard ====================
  private static void verifyL084G12AtomicProgressGuard(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("l084_g12.db").toString(), SoloBalance.VANILLA)) {
      execSql(db,
          "CREATE TABLE stage_clear_commit(character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
              + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL,"
              + " clear_exp INTEGER NOT NULL, clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE g12_clear_sync_cursor(character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
              + " synced_at INTEGER NOT NULL, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE g12_graded_progress(character_id INTEGER NOT NULL, stage_id TEXT NOT NULL,"
              + " clear_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, stage_id))",
          "CREATE TABLE g12_arena_counter(character_id INTEGER NOT NULL, stage_id TEXT NOT NULL,"
              + " clear_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, stage_id))",
          "INSERT INTO stage_clear_commit VALUES(1,'run-g12-1','Arena_Chaos_01','MASTER',15.0,100,1000,'h1')",
          "INSERT INTO stage_clear_commit VALUES(1,'run-g12-2','Arena_Chaos_01','MASTER',14.0,100,1000,'h2')");

      L084_G12AtomicProgressGuard guard = new L084_G12AtomicProgressGuard(db);
      List<Boolean> results = runSalvo32(idx -> guard.syncClearAtomic(1, "run-g12-1", "Arena_Chaos_01", false));
      long synced = results.stream().filter(Boolean::booleanValue).count();
      long cursorRows = scalar(db,
          "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=1 AND run_id='run-g12-1'");
      long gradedClears = scalar(db,
          "SELECT clear_count FROM g12_graded_progress WHERE character_id=1 AND stage_id='Arena_Chaos_01'");
      long arenaClears = scalar(db,
          "SELECT clear_count FROM g12_arena_counter WHERE character_id=1 AND stage_id='Arena_Chaos_01'");

      require(synced == 1, "L084_G12AtomicProgressGuard expected synced==1, got " + synced);
      require(cursorRows == 1, "L084_G12AtomicProgressGuard expected cursorRows==1, got " + cursorRows);
      require(gradedClears == 1, "L084_G12AtomicProgressGuard expected gradedClears==1, got " + gradedClears);
      require(arenaClears == 1, "L084_G12AtomicProgressGuard expected arenaClears==1, got " + arenaClears);

      // Fault injection on run-g12-2: abort after cursor insert, verify cursor + progress roll back together.
      boolean faultBlocked = !guard.syncClearAtomic(1, "run-g12-2", "Arena_Chaos_01", true);
      require(faultBlocked, "L084_G12AtomicProgressGuard fault must fail closed");
      require(scalar(db,
          "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=1 AND run_id='run-g12-2'") == 0,
          "L084_G12AtomicProgressGuard fault must roll back cursor");
      require(scalar(db,
          "SELECT clear_count FROM g12_graded_progress WHERE character_id=1 AND stage_id='Arena_Chaos_01'") == 1,
          "L084_G12AtomicProgressGuard fault must not advance graded clear count");
      require(guard.syncClearAtomic(1, "run-g12-2", "Arena_Chaos_01", false),
          "L084_G12AtomicProgressGuard retry after fault must succeed");
      require(scalar(db,
          "SELECT clear_count FROM g12_graded_progress WHERE character_id=1 AND stage_id='Arena_Chaos_01'") == 2,
          "L084_G12AtomicProgressGuard retry must advance graded clear count to 2");
      System.out.println("  [OK] L084_G12AtomicProgressGuard: 32T=1/32 + fault rollback & retry 100%");
    }
  }

  // ==================== L084 Capsule 6: EvictionLootGuard ====================
  private static void verifyL084EvictionLootGuard(Path dir) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    try (Database db = new Database(dir.resolve("l084_eviction.db").toString(), SoloBalance.VANILLA)) {
      seedLootDb(db, new long[] {101L});
      String runId = "run-l084-evict";
      int dropUid = insertGroundDrop(db, 101L, runId, "sec1", 1, RELIC_ID, 1, 0L, 40f, 0f, 40f);
      MonsterLootDao dao = new MonsterLootDao(db, new Random(8406L));

      Session oldSession = new Session("old-sess", oldCh, Stage.GAME);
      oldSession.account("acct101");
      oldSession.characterId(101);
      Session newSession = new Session("new-sess", newCh, Stage.GAME);
      newSession.account("acct101");
      newSession.characterId(101);

      L084_EvictionLootGuard guard = new L084_EvictionLootGuard(dao);
      guard.bindActiveOwner("acct101", oldSession);
      // Evict oldSession atomically before the 32-thread salvo (16 evicted threads vs 16 active threads).
      guard.evictAndPromote("acct101", oldSession, newSession);

      AtomicInteger evictedGrants = new AtomicInteger();
      AtomicInteger activeGrants = new AtomicInteger();
      runSalvo32(idx -> {
        Session caller = idx < 16 ? oldSession : newSession;
        MonsterLootDao.Claim c = guard.guardedClaim(caller, runId, "sec1", dropUid, 45f, 0f, 45f);
        if (c != null && c.result() == 0 && !c.replay()) {
          if (caller == oldSession) {
            evictedGrants.incrementAndGet();
          } else {
            activeGrants.incrementAndGet();
          }
        }
        return c != null && c.result() == 0 && !c.replay();
      });

      long invRows = scalar(db,
          "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND item_id='" + RELIC_ID + "'");
      require(evictedGrants.get() == 0, "L084_EvictionLootGuard evicted session must get 0 grants");
      require(activeGrants.get() == 1, "L084_EvictionLootGuard active session must get 1 grant");
      require(invRows == 1, "L084_EvictionLootGuard expected inventoryRows==1, got " + invRows);

      // Fault injection: drop #2 with MaxPossessionLimit=1 already hit -> rollback keeps GROUND, then clear & retry.
      execSql(db, "UPDATE ItemInfo SET MaxPossessionLimit=1 WHERE Id='" + RELIC_ID + "'");
      int dropUid2 = insertGroundDrop(db, 101L, runId, "sec1", 2, RELIC_ID, 1, 0L, 40f, 0f, 40f);
      MonsterLootDao.Claim fullClaim = guard.guardedClaim(newSession, runId, "sec1", dropUid2, 45f, 0f, 45f);
      require(fullClaim != null && fullClaim.result() == 3,
          "L084_EvictionLootGuard possession-limit fault must return result==3");
      require(scalar(db,
          "SELECT COUNT(*) FROM monster_ground_loot WHERE run_serial=2 AND state='GROUND'") == 1,
          "L084_EvictionLootGuard fault must keep drop in GROUND state");
      execSql(db, "DELETE FROM character_inventory WHERE character_id=101");
      MonsterLootDao.Claim retryClaim = guard.guardedClaim(newSession, runId, "sec1", dropUid2, 45f, 0f, 45f);
      require(retryClaim != null && retryClaim.result() == 0 && !retryClaim.replay(),
          "L084_EvictionLootGuard clean retry must succeed");
      System.out.println("  [OK] L084_EvictionLootGuard: 32T=1/32 (0 evicted) + fault rollback 100%");
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  // ==================== L084 Defense Capsule Implementations ====================
  private static final class L084_RechallengeGateGuard {
    private final Database db;

    L084_RechallengeGateGuard(Database db) {
      this.db = db;
    }

    boolean tryRechallenge(long charId, String stageId, int fatigueCost, boolean injectFault)
        throws SQLException {
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        if (readInt(conn, "SELECT level_value FROM p12_progression_state WHERE character_id=? AND scope='role_change_ready'", charId) != 0) {
          return false;
        }
        if (!SessionValuesDao.consumeFatigue(conn, charId, NO_VIP, DAY, fatigueCost)) {
          return false;
        }
        if (injectFault) {
          return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE p12_progression_state SET level_value=level_value+1, state_value=? "
                + "WHERE character_id=? AND scope='stage_rechallenges'")) {
          ps.setString(1, stageId);
          ps.setLong(2, charId);
          if (ps.executeUpdate() != 1) {
            return false;
          }
        }
        tx.commit();
        return true;
      }
    }
  }

  private static final class L084_EventLimitTxnGuard {
    private final Database db;

    L084_EventLimitTxnGuard(Database db) {
      this.db = db;
    }

    boolean tryEnterEventStage(long accountId, int charId, String stageKey,
        String dayKey, String weekKey, boolean injectFault) throws SQLException {
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        int dailyLimit = readRuleLimit(conn, stageKey, "daily_limit");
        int weeklyLimit = readRuleLimit(conn, stageKey, "weekly_limit");
        if (dailyLimit <= 0 || weeklyLimit <= 0) {
          return false;
        }
        if (readUsage(conn, accountId, stageKey, "DAILY", dayKey) >= dailyLimit) {
          return false;
        }
        if (readUsage(conn, accountId, stageKey, "WEEKLY", weekKey) >= weeklyLimit) {
          return false;
        }
        upsertUsage(conn, accountId, stageKey, "DAILY", dayKey);
        upsertUsage(conn, accountId, stageKey, "WEEKLY", weekKey);
        openHunting(conn, charId, stageKey);
        if (injectFault) {
          return false;
        }
        upsertEventProgression(conn, charId, stageKey);
        tx.commit();
        return true;
      }
    }

    private static int readRuleLimit(Connection conn, String stageKey, String col) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT " + col + " FROM g12_account_stage_limit_rule WHERE stage_key=? AND enabled=1")) {
        ps.setString(1, stageKey);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }

    private static int readUsage(Connection conn, long accountId, String stageKey,
        String periodType, String periodKey) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT used_count FROM g12_account_stage_limit_usage "
              + "WHERE account_id=? AND stage_key=? AND period_type=? AND period_key=?")) {
        ps.setLong(1, accountId);
        ps.setString(2, stageKey);
        ps.setString(3, periodType);
        ps.setString(4, periodKey);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }

    private static void upsertUsage(Connection conn, long accountId, String stageKey,
        String periodType, String periodKey) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO g12_account_stage_limit_usage(account_id,stage_key,period_type,period_key,used_count,updated_at) "
              + "VALUES(?,?,?,?,1,1000) "
              + "ON CONFLICT(account_id,stage_key,period_type,period_key) DO UPDATE SET used_count=used_count+1")) {
        ps.setLong(1, accountId);
        ps.setString(2, stageKey);
        ps.setString(3, periodType);
        ps.setString(4, periodKey);
        ps.executeUpdate();
      }
    }

    private static void openHunting(Connection conn, int charId, String stageKey) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO g12_npc_hunting_session(character_id,stage_key,state,started_at,ended_at) "
              + "VALUES(?,?,'ACTIVE',1000,0) "
              + "ON CONFLICT(character_id) DO UPDATE SET stage_key=excluded.stage_key,state='ACTIVE',started_at=1000,ended_at=0")) {
        ps.setInt(1, charId);
        ps.setString(2, stageKey);
        ps.executeUpdate();
      }
    }

    private static void upsertEventProgression(Connection conn, int charId, String stageKey) throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO p12_progression_state(character_id,scope,state_value,level_value) "
              + "VALUES(?,'event_stage_runs',?,1) "
              + "ON CONFLICT(character_id,scope) DO UPDATE SET level_value=level_value+1")) {
        ps.setInt(1, charId);
        ps.setString(2, stageKey);
        ps.executeUpdate();
      }
    }
  }

  private static final class L084_SessionEntryLockGuard {
    private final ConcurrentHashMap<Long, String> leases = new ConcurrentHashMap<>();

    boolean isLocked(long characterId) {
      return leases.containsKey(characterId);
    }

    boolean runWithCharacterEntryLock(long characterId, String token, Callable<Boolean> action)
        throws Exception {
      if (leases.putIfAbsent(characterId, token) != null) {
        return false;
      }
      try {
        return Boolean.TRUE.equals(action.call());
      } finally {
        leases.remove(characterId, token);
      }
    }
  }

  private static final class L084_SettlementPublishGuard {
    private enum Phase { IDLE, PUBLISHED, RESERVED, COMMITTED }

    private record State(Phase phase, long epoch) {}

    private final ConcurrentHashMap<String, AtomicReference<State>> runs = new ConcurrentHashMap<>();

    boolean tryPublish(String runId) {
      AtomicReference<State> ref = runs.computeIfAbsent(runId, k -> new AtomicReference<>(new State(Phase.IDLE, 0L)));
      while (true) {
        State cur = ref.get();
        if (cur.phase() != Phase.IDLE) {
          return false;
        }
        if (ref.compareAndSet(cur, new State(Phase.PUBLISHED, cur.epoch() + 1L))) {
          return true;
        }
      }
    }

    long tryReserve(String runId) {
      AtomicReference<State> ref = runs.get(runId);
      if (ref == null) {
        return -1L;
      }
      while (true) {
        State cur = ref.get();
        if (cur.phase() != Phase.PUBLISHED) {
          return -1L;
        }
        long nextEpoch = cur.epoch() + 1L;
        if (ref.compareAndSet(cur, new State(Phase.RESERVED, nextEpoch))) {
          return nextEpoch;
        }
      }
    }

    void retry(String runId, long claimEpoch) {
      AtomicReference<State> ref = runs.get(runId);
      if (ref == null) {
        return;
      }
      State cur = ref.get();
      if (cur.phase() == Phase.RESERVED && cur.epoch() == claimEpoch) {
        ref.compareAndSet(cur, new State(Phase.PUBLISHED, claimEpoch));
      }
    }

    void markCommitted(String runId, long claimEpoch) {
      AtomicReference<State> ref = runs.get(runId);
      if (ref == null) {
        return;
      }
      State cur = ref.get();
      if (cur.phase() == Phase.RESERVED && cur.epoch() == claimEpoch) {
        ref.compareAndSet(cur, new State(Phase.COMMITTED, claimEpoch));
      }
    }
  }

  private static final class L084_G12AtomicProgressGuard {
    private final Database db;

    L084_G12AtomicProgressGuard(Database db) {
      this.db = db;
    }

    boolean syncClearAtomic(int charId, String runId, String stageId, boolean injectFault)
        throws SQLException {
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO g12_clear_sync_cursor(character_id,run_id,synced_at) VALUES(?,?,1000)")) {
          ps.setInt(1, charId);
          ps.setString(2, runId);
          if (ps.executeUpdate() != 1) {
            return false;
          }
        }
        if (injectFault) {
          return false;
        }
        upsertCounter(conn, "g12_graded_progress", charId, stageId);
        upsertCounter(conn, "g12_arena_counter", charId, stageId);
        tx.commit();
        return true;
      }
    }

    private static void upsertCounter(Connection conn, String table, int charId, String stageId)
        throws SQLException {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO " + table + "(character_id,stage_id,clear_count) VALUES(?,?,1) "
              + "ON CONFLICT(character_id,stage_id) DO UPDATE SET clear_count=clear_count+1")) {
        ps.setInt(1, charId);
        ps.setString(2, stageId);
        ps.executeUpdate();
      }
    }
  }

  private static final class L084_EvictionLootGuard {
    private final MonsterLootDao dao;
    private final ConcurrentHashMap<String, Session> activeOwners = new ConcurrentHashMap<>();

    L084_EvictionLootGuard(MonsterLootDao dao) {
      this.dao = dao;
    }

    void bindActiveOwner(String account, Session session) {
      activeOwners.put(account, session);
    }

    void evictAndPromote(String account, Session oldSession, Session newSession) {
      oldSession.revoke();
      activeOwners.put(account, newSession);
    }

    MonsterLootDao.Claim guardedClaim(Session session, String runId, String sector,
        int serial, float x, float y, float z) {
      if (session == null || session.isRevoked()) {
        return null;
      }
      if (activeOwners.get(session.account()) != session) {
        return null;
      }
      return dao.claim(session.characterId(), runId, sector, serial, x, y, z);
    }
  }

  // ==================== Concurrency & Fixture Helpers ====================
  @FunctionalInterface
  private interface ThrowingPathConsumer {
    void accept(Path dir) throws Exception;
  }

  @FunctionalInterface
  private interface IndexedTask<T> {
    T run(int index) throws Exception;
  }

  private static void runIsolated(String prefix, ThrowingPathConsumer testCase) throws Exception {
    Path dir = Files.createTempDirectory("redteam-" + prefix + "-");
    try {
      testCase.accept(dir);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static <T> List<T> runSalvo32(IndexedTask<T> task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<T>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          barrier.await(TIMEOUT_SEC, TimeUnit.SECONDS);
          return task.run(idx);
        }));
      }
      List<T> results = new ArrayList<>(THREADS);
      for (Future<T> future : futures) {
        results.add(future.get(TIMEOUT_SEC, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static StageEntryResourceTxn.Request buildEntryRequest(
      long charId, int fatigueCost, int maxDaily) {
    ParallelMazeRules.Step step = new ParallelMazeRules.Step(
        10, 100, "", 0L, 100L, Map.of(TICKET_ID, 1), Map.of());
    ParallelMazeRules.EntryCheck check =
        new ParallelMazeRules.EntryCheck(true, "", step, 1, 0, false);
    return new StageEntryResourceTxn.Request(
        charId, STAGE_ID, "NORMAL", "Ep01Village01", null, DAY,
        fatigueCost, NO_VIP, maxDaily, null, "", null, check);
  }

  private static Method findStageClearCommitMethod() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.StageClearRewards");
    Method method = cls.getDeclaredMethod(
        "commit", Connection.class, long.class, String.class, String.class,
        String.class, float.class, byte[].class);
    method.setAccessible(true);
    return method;
  }

  private static void seedEntryDb(
      Database db, long charId, int baseSpent, int baseMax, int tickets, long gold) throws Exception {
    execSql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)",
        "CREATE TABLE character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL,"
            + " base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
            + " origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
            + " entered_at TEXT NOT NULL)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL,"
            + " item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'COMMON', durability REAL DEFAULT 100,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 1,"
            + " option_choice TEXT, enhance_level INTEGER NOT NULL DEFAULT 0)",
        "INSERT INTO game_character VALUES(" + charId + "," + gold + ")",
        "INSERT INTO fatigue_rule VALUES(1," + baseMax + ")",
        "INSERT INTO character_fatigue VALUES(" + charId + ",'" + DAY + "'," + baseSpent + ",0)");
    if (tickets > 0) {
      execSql(db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level)"
              + " VALUES(" + charId + ",1,0,1001,0,'" + TICKET_ID + "',1,'COMMON',100," + tickets + ",0,1,'',0)");
    }
  }

  private static void seedSettlementDb(
      Database db, long charId, long clearGold, long cardGold, long initialGold) throws Exception {
    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
    }
    String ruleXml = "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
        + "<Gold><Probability value=\"1\"/><AmountRange value=\"(" + cardGold + "," + cardGold + ")\"/></Gold>"
        + "<Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
    execSql(db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, slot_index INTEGER DEFAULT 0,"
            + " name TEXT, class_id INTEGER DEFAULT 1, level INTEGER DEFAULT 10, exp INTEGER DEFAULT 0, gold INTEGER DEFAULT 0)",
        "CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "CREATE TABLE character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL,"
            + " amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL,"
            + " old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1,"
            + " old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0,"
            + " old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0,"
            + " created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp TEXT, ClearGold TEXT,"
            + " Level TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT,"
            + " StageClearRewardRule_VipAdditionalRewardId TEXT)",
        "CREATE TABLE StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
        "CREATE TABLE stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
        "CREATE TABLE character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT,"
            + " oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
        "CREATE TABLE character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
            + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT,"
            + " cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE stage_clear_commit(character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
            + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL,"
            + " clear_exp INTEGER NOT NULL, clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL,"
            + " committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
        "INSERT INTO gameplay_setting VALUES('progression.max_level','150'),('progression.experience_multiplier','1')",
        "INSERT INTO character_exp_curve VALUES(10,1000),(11,2000)",
        "INSERT INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')",
        "INSERT INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')",
        "INSERT INTO StageInfo VALUES(1,'" + STAGE_ID + "','STAGE','0','" + clearGold + "','10','RuleRedTeam','(8,12)','')",
        "INSERT INTO stage_difficulty_rule VALUES('" + STAGE_ID + "','NORMAL'),('" + STAGE_ID + "','CHALLENGE')",
        "INSERT INTO stage_settlement_rule VALUES('RuleRedTeam','NORMAL','SS','" + ruleXml + "','test')",
        "INSERT INTO account VALUES(1,'redteam','x',0,0)",
        "INSERT INTO game_character VALUES(" + charId + ",1,0,'RedHero',1,10,0," + initialGold + ")",
        "INSERT INTO character_progression(character_id,skill_points) VALUES(" + charId + ",0)",
        "INSERT INTO character_stage_license VALUES(" + charId + ",'" + STAGE_ID + "','NORMAL',1,0,'TEST')");
  }

  private static void seedLootDb(Database db, long[] charIds) throws Exception {
    execSql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INTEGER,"
            + " MaxPossessionLimit INTEGER, Grade TEXT, InventoryTab TEXT, EquipInfo_MaxDurability INTEGER)",
        "CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "INSERT INTO ItemInfo VALUES(1,'" + RELIC_ID + "',1,0,'EPIC','BAG',100)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER,"
            + " slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER,"
            + " item_id TEXT, item_row_id INTEGER, grade TEXT, durability INTEGER, stack_count INTEGER,"
            + " equipped INTEGER, tab INTEGER, option_choice TEXT, enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT,"
            + " value REAL, source TEXT, PRIMARY KEY(instance_id, kind, status_key))",
        "CREATE TABLE character_quest(character_id INTEGER, quest_id TEXT, state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT, category TEXT, level INTEGER, definition_xml TEXT)",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL,"
            + " sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, run_id, sector_id, npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
            + " npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER,"
            + " item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL,"
            + " grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL,"
            + " z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + " state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER,"
            + " UNIQUE(character_id, run_id, sector_id, npc_serial, ordinal),"
            + " UNIQUE(character_id, run_id, run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE,"
            + " status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))");
    for (long id : charIds) {
      execSql(db, "INSERT INTO game_character VALUES(" + id + ",100)");
    }
  }

  private static int insertGroundDrop(Database db, long ownerCharId, String runId, String sector,
      int runSerial, String itemId, int qty, long gold, float x, float y, float z) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,run_serial,"
                + "item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
                + " VALUES(?,?,?,?,0,?,?,?,?,?,'',?,?,?,0,0,'GROUND')")) {
      ps.setLong(1, ownerCharId);
      ps.setString(2, runId);
      ps.setString(3, sector);
      ps.setInt(4, 500 + runSerial);
      ps.setInt(5, runSerial);
      ps.setString(6, itemId);
      ps.setInt(7, qty);
      ps.setLong(8, gold);
      ps.setString(9, "EPIC");
      ps.setFloat(10, x);
      ps.setFloat(11, y);
      ps.setFloat(12, z);
      ps.executeUpdate();
    }
    return MonsterLootDao.SERIAL_BASE + runSerial;
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      for (String sql : statements) {
        s.execute(sql);
      }
    }
  }

  private static int readInt(Connection conn, String sql, long param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
      require(rs.next(), "Missing scalar row for SQL: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
