// 【模块职责】回归验证 0xBDD4 共享进场互斥锁、统一 BeforeCommitHook 原子审计/活动限次与 LoadingGate 重开关闭。
// 【上游入口与下游输出】独立 main 入口驱动 P12WaveRouter、StageLifecycleRouter 与 GameHandler，核对跨协议互斥、原子回滚与门禁生命周期。
// 【线程模型与不变量】以 SQLite 写锁同步制造真实临界区驻留，验证 0xBDD4 与 0xD20F/0x16B4 严格互斥且结束后无锁泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageLobbyStateStore、StageLifecycleRouter 或 StageEventLimitStore 后必须复跑本回归。

package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageLifecycleRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RechallengeLockHookGateRegression {
  private static final String STAGE_FREE_EVENT = "EventFreeStage01";
  private static final String STAGE_PAID_EVENT = "EventPaidStage01";
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  private static final int OP_ACTORS_LOADED = 0x9033;
  private static int assertions;

  private RechallengeLockHookGateRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("RechallengeLockHookGateRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    try {
      verifyCrossProtocolEntryMutex();
      verifyBeforeCommitHookAuditAndEventLimits();
      verifyLoadingGateReopenAndClose();
      System.out.println("RECHALLENGE_LOCK_HOOK_GATE_REGRESSION OK (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownAllBatchEngines();
      StageLobbyStateStore.resetClock();
      StageEventLimitStore.resetClock();
    }
  }

  private static void verifyCrossProtocolEntryMutex() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-mutex-");
    Path dbPath = dir.resolve("mutex.db");
    Database db = new Database(dbPath.toString());
    EmbeddedChannel ch = new EmbeddedChannel();
    var pool = Executors.newSingleThreadExecutor();
    try {
      seedRuntimeTables(db, 601, 9601L, 70, 20);
      execSql(db, "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.fatigue_cost.Ep05Stage01', '2')");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hero = newOnlineSession("rech-mutex", ch, 601, 9601L, 5601, "Ep05Stage01");
      dao.upsertProgressionState(601, "stage_restart_ready", "READY", 1);

      // 1. 0xD20F/0x16B4 持有共享进场互斥锁时，0xBDD4 被立即拒绝且零扣费/零状态变更
      check(StageLifecycleRouter.tryAcquireEntry(hero), "acquire shared entry lock simulating 0xD20F/0x16B4");
      try {
        var roomBefore = hero.stageRoom();
        check(dispatchRechallengeResult(db, hero) == 1, "0xBDD4 rejected while 0xD20F/0x16B4 holds entry lock");
        check(StageLifecycleRouter.isEntryInProgress(hero), "rejected 0xBDD4 must not clear active entry lock");
        check(hero.stageRoom() == roomBefore, "rejected 0xBDD4 must not reset room");
        check(queryFatigueSpent(db, 601) == 0, "rejected 0xBDD4 deducts zero fatigue");
        check(countEntryRows(db, 601, "Ep05Stage01") == 0, "rejected 0xBDD4 writes zero audit rows");
      } finally {
        StageLifecycleRouter.clearEntryInProgress(hero);
      }

      // 2. 0xBDD4 持锁期间并发 0xD20F 被拒绝；0xBDD4 返回后锁释放，紧接 0xD20F 与下次 0xBDD4 均可通过
      try (Connection blocker = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
          Statement st = blocker.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        Future<Integer> inflight = pool.submit(() -> dispatchRechallengeResult(db, hero));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!StageLifecycleRouter.isEntryInProgress(hero) && System.nanoTime() < deadline) {
          Thread.sleep(5);
        }
        check(StageLifecycleRouter.isEntryInProgress(hero), "in-flight 0xBDD4 holds shared entry lock");
        check(!StageLifecycleRouter.tryAcquireEntry(hero), "concurrent 0xD20F/0x16B4 rejected while 0xBDD4 holds lock");
        st.execute("COMMIT");
        check(inflight.get(5, TimeUnit.SECONDS) == 0, "in-flight 0xBDD4 succeeds after write lock released");
      }
      check(!StageLifecycleRouter.isEntryInProgress(hero), "shared entry lock released in finally after 0xBDD4");
      check(StageLifecycleRouter.tryAcquireEntry(hero), "subsequent 0xD20F can acquire lock right after 0xBDD4");
      StageLifecycleRouter.clearEntryInProgress(hero);

      hero.gate().close(hero, null, "test-load-complete");
      dao.upsertProgressionState(601, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, hero) == 0, "next 0xBDD4 succeeds after previous lock released");
      check(queryFatigueSpent(db, 601) == 4, "two successful 0xBDD4 calls deduct 4 fatigue total");
      check(countEntryRows(db, 601, "Ep05Stage01") == 2, "two successful 0xBDD4 calls record 2 audit rows");
    } finally {
      pool.shutdownNow();
      StageLifecycleRouter.clearEntryInProgress(null);
      ch.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      deleteRecursive(dir);
    }
  }

  private static void verifyBeforeCommitHookAuditAndEventLimits() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-hook-");
    Database db = new Database(dir.resolve("hook.db").toString());
    EmbeddedChannel ch = new EmbeddedChannel();
    Instant fixedNow = Instant.parse("2026-12-30T10:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(fixedNow, ZoneOffset.UTC));
    try {
      seedRuntimeTables(db, 701, 9701L, 70, 20);
      execSql(db,
          "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.fatigue_cost." + STAGE_FREE_EVENT + "', '0')",
          "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.fatigue_cost." + STAGE_PAID_EVENT + "', '2')");
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. cost==0 && maxDaily==0 关卡不短路，写入 character_dungeon_entry 审计行
      Session freeHero = newOnlineSession("rech-free", ch, 701, 9701L, 5701, STAGE_FREE_EVENT);
      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, freeHero) == 0, "free stage (cost=0, maxDaily=0) 0xBDD4 succeeds");
      check(countEntryRows(db, 701, STAGE_FREE_EVENT) == 1,
          "free stage 0xBDD4 writes character_dungeon_entry audit row");
      check(queryFatigueSpent(db, 701) == 0, "free stage deducts 0 fatigue");

      // 2. 配置 g12_account_stage_limit_rule（日限 1、周限 2）：未超限原子递增，超限整笔回滚
      StageEventLimitStore.configureStageLimitRule(dao, STAGE_FREE_EVENT, 1, 2, true, 1);
      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, freeHero) == 0, "free event stage allowed within daily_limit=1");
      check(queryEventUsage(db, 9701L, STAGE_FREE_EVENT, "DAILY", StageEventLimitStore.dayKey(fixedNow)) == 1,
          "event daily usage incremented to 1");
      check(queryEventUsage(db, 9701L, STAGE_FREE_EVENT, "WEEKLY", StageEventLimitStore.weekKey(fixedNow)) == 1,
          "event weekly usage incremented to 1");
      check(countEntryRows(db, 701, STAGE_FREE_EVENT) == 2, "audit row written for event rechallenge");

      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      var roomAtLimit = freeHero.stageRoom();
      check(dispatchRechallengeResult(db, freeHero) == 1, "free event stage rejected once daily_limit=1 reached");
      check(freeHero.stageRoom() == roomAtLimit, "rejected free event stage preserves room");
      check(queryEventUsage(db, 9701L, STAGE_FREE_EVENT, "DAILY", StageEventLimitStore.dayKey(fixedNow)) == 1,
          "rejected free event stage keeps daily usage at 1");
      check(countEntryRows(db, 701, STAGE_FREE_EVENT) == 2,
          "rejected free event stage writes no extra audit row");

      // 3. 付费活动关卡超限时，先扣的疲劳与审计行全部回滚
      StageEventLimitStore.configureStageLimitRule(dao, STAGE_PAID_EVENT, 1, 1, true, 1);
      Session paidHero = newOnlineSession("rech-paid", ch, 701, 9701L, 5701, STAGE_PAID_EVENT);
      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, paidHero) == 0, "first paid event 0xBDD4 succeeds");
      check(queryFatigueSpent(db, 701) == 2, "first paid event 0xBDD4 deducts 2 fatigue");
      check(queryEventUsage(db, 9701L, STAGE_PAID_EVENT, "DAILY", StageEventLimitStore.dayKey(fixedNow)) == 1,
          "first paid event 0xBDD4 increments event usage to 1");

      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      var paidRoomBefore = paidHero.stageRoom();
      check(dispatchRechallengeResult(db, paidHero) == 1, "second paid event 0xBDD4 rejected at limit=1");
      check(paidHero.stageRoom() == paidRoomBefore, "rejected paid event preserves room");
      check(queryFatigueSpent(db, 701) == 2, "rejected paid event rolls back fatigue deduction");
      check(queryEventUsage(db, 9701L, STAGE_PAID_EVENT, "DAILY", StageEventLimitStore.dayKey(fixedNow)) == 1,
          "rejected paid event keeps event usage at 1");
      check(countEntryRows(db, 701, STAGE_PAID_EVENT) == 1,
          "rejected paid event rolls back character_dungeon_entry");

      // 4. BeforeCommitHook 内 SQL 异常不得被吞掉，必须导致整笔回滚（含疲劳与活动限次）
      StageEventLimitStore.configureStageLimitRule(dao, STAGE_PAID_EVENT, 5, 5, true, 1);
      execSql(db,
          "CREATE TRIGGER trg_abort_entry_audit BEFORE INSERT ON character_dungeon_entry "
              + "BEGIN SELECT RAISE(ABORT, 'simulated_audit_sql_error'); END");
      dao.upsertProgressionState(701, "stage_restart_ready", "READY", 1);
      check(dispatchRechallengeResult(db, paidHero) == 1,
          "SQL failure in BeforeCommitHook rejects 0xBDD4 without swallowing");
      check(queryFatigueSpent(db, 701) == 2,
          "SQL failure in BeforeCommitHook rolls back fatigue");
      check(queryEventUsage(db, 9701L, STAGE_PAID_EVENT, "DAILY", StageEventLimitStore.dayKey(fixedNow)) == 1,
          "SQL failure in BeforeCommitHook rolls back event limit increment");
    } finally {
      StageEventLimitStore.resetClock();
      ch.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      deleteRecursive(dir);
    }
  }

  private static void verifyLoadingGateReopenAndClose() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-rech-gate-");
    Path dbPath = dir.resolve("gate.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    try {
      ServerConfig config = new ServerConfig(
          "127.0.0.1", 39048, 39046, 39045,
          dbPath.toString(), resRoot.toString(),
          ServerConfig.FrameMode.DUMP, 4096,
          "TestWorld", "OK", "127.0.0.1", "WARN",
          false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
          new SoloBalance(true, 0, 0, 0, 1, 1, 0));
      Database db = new Database(dbPath.toString(), config.soloBalance());
      db.applySchema();
      seedRuntimeTables(db, 801, 9801L, 70, 20);
      execSql(db,
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
              + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')",
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType) VALUES(1, 'Ep05Stage01', 'STAGE')",
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')",
          "INSERT OR REPLACE INTO Sector(row_id, _parent_table, _parent_row_id, _ordinal, Id, StartingPosition, SectorPath) "
              + "VALUES(1, 'StageInfo', '1', '0', 'Sector01', '0,0,0', 's.sec')",
          "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)",
          "CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)",
          "CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)",
          "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)",
          "CREATE TABLE IF NOT EXISTS NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)",
          "CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY, zh TEXT)",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, DefaultQuest TEXT DEFAULT '')",
          "INSERT OR REPLACE INTO ClassInfo(row_id, ClassType, Id, DefaultQuest) VALUES(1, 10, 'Warrior', '')",
          "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.fatigue_cost.Ep05Stage01', '0')");
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = new GameContext(config, db, view)) {
        GameHandler handler = new GameHandler(ctx);
        EmbeddedChannel ch = new EmbeddedChannel();
        Session hero = newOnlineSession("rech-gate", ch, 801, 9801L, 5801, "Ep05Stage01");
        hero.dungeonRunId("old-run-801");
        ctx.sessions().claimAccountOwnership(hero);
        try {
          P12WaveStateDao dao = new P12WaveStateDao(db);
          // 旧门禁打开并挂起 1 帧 0xF704
          hero.gate().open("stale-old-run");
          check(hero.gate().intercept(0xF704, new byte[] {1, 2, 3, 4}), "old gate buffers 0xF704");
          check(hero.gate().bufferedFrames() == 1, "old gate holds 1 buffered frame before 0xBDD4");

          // 执行 0xBDD4（在事件循环中）
          dao.upsertProgressionState(801, "stage_restart_ready", "READY", 1);
          int[] result = {-1};
          ch.eventLoop().execute(() -> result[0] = dispatchRechallengeResult(db, hero));
          ch.runPendingTasks();
          check(result[0] == 0, "0xBDD4 succeeds and resets room");
          check(hero.gate().isOpen(), "0xBDD4 reopens LoadingGate for new run");
          check(hero.gate().bufferedFrames() == 0, "old gate buffered packets were discarded before reopen");
          check(hero.dungeonRunId() != null && !hero.dungeonRunId().equals("old-run-801"),
              "0xBDD4 rotates dungeonRunId");

          // 发送 0xFE97 关闭新局 LoadingGate
          ch.eventLoop().execute(() -> handler.onPacket(hero, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0])));
          ch.runPendingTasks();
          check(!hero.gate().isOpen(), "0xFE97 closes LoadingGate reopened by 0xBDD4");

          // 再次打开门禁并发送 0x9033 验证同样能关闭门禁（loadRound 已由 0xFE97 推进到 1）
          hero.gate().open("RequestRechallenge(0xBDD4)");
          check(hero.gate().isOpen(), "LoadingGate open before 0x9033");
          ch.eventLoop().execute(() -> handler.onPacket(hero, new Packet(OP_ACTORS_LOADED, new byte[0])));
          ch.runPendingTasks();
          check(!hero.gate().isOpen(), "0x9033 closes LoadingGate");
        } finally {
          ctx.sessions().releaseAccountOwnership(hero);
          ch.finishAndReleaseAll();
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      org.jfzr.protocol.NpcClassifier.bindSources("", null);
      deleteRecursive(dir);
    }
  }

  private static int dispatchRechallengeResult(Database db, Session session) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, session, new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]), sink::add);
    check(handled && sink.size() == 1, "single reply for 0xBDD4");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_RECHALLENGE), sink.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static Session newOnlineSession(
      String id, EmbeddedChannel ch, int charId, long accountId, int serial, String stage) {
    Session s = new Session(id, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(serial);
    s.account("Acc" + charId);
    s.currentStage(stage);
    s.combatSector("Sector01");
    s.dungeonDifficulty(1);
    s.villageEntry(false);
    return s;
  }

  private static void seedRuntimeTables(
      Database db, int charId, long accountId, int level, int baseMax) throws Exception {
    execSql(db,
        "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT, password_hash TEXT)",
        "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(" + accountId + ", 'u" + charId + "', 'x')",
        "CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER DEFAULT 0, "
            + "name TEXT, class_id INTEGER, level INTEGER, gold INTEGER DEFAULT 0)",
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
            + "VALUES(" + charId + ", " + accountId + ", 0, 'Hero" + charId + "', 10, " + level + ", 1000)",
        "CREATE TABLE IF NOT EXISTS fatigue_rule (id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)",
        "INSERT OR REPLACE INTO fatigue_rule VALUES(1, " + baseMax + ")",
        "CREATE TABLE IF NOT EXISTS character_fatigue ("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
            + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_dungeon_entry ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, "
            + "origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT NOT NULL)");
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryFatigueSpent(Database db, int charId) throws Exception {
    String today = DailyGrants.businessDay().toString();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT base_spent FROM character_fatigue WHERE character_id=? AND business_day=?")) {
      ps.setInt(1, charId);
      ps.setString(2, today);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countEntryRows(Database db, int charId, String stageId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=? AND stage_id=?")) {
      ps.setInt(1, charId);
      ps.setString(2, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryEventUsage(
      Database db, long accountId, String stageKey, String periodType, String periodKey)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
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

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp dir cleanup
        }
      });
    }
  }
}
