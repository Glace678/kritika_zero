// 【模块职责】隔离临时库与合成 RaidInfo_CN.xml，回归验证活动限次、团本周锁、零消耗快路径与跨图传送门事务门禁。
// 【上游入口与下游输出】独立 main 入口驱动 DungeonEntry、StageEventLimitStore（经 P12CombatStageService）与 CrossStageTransfer。
// 【线程模型与不变量】并发场景使用 CountDownLatch 对齐 8 线程争抢最后 1 次活动额度，结束后清理全部临时文件且无脏写。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用隔离临时库与合成资源，保留全部 6 组活动本与团本门禁断言。

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageEntryResourceTxn;

public final class DungeonEntryEventAndRaidGateRegression {
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_SOURCE = "TestStageSource";
  private static final String STAGE_EVENT_CASE = "EventStage_Case01";
  private static final String STAGE_EVENT_TICKET = "EventStage_Ticket01";
  private static final String STAGE_EVENT_ZERO = "EventStage_Zero01";
  private static final String STAGE_EVENT_CROSS = "EventStage_Cross01";
  private static final String STAGE_EVENT_RACE = "EventStage_Race01";
  private static final String STAGE_RAID = "RaidStage_01";
  private static final String RAID_REGION = "RgRd01";
  private static final String SECTOR = "Sector01";

  private static int checks;

  private DungeonEntryEventAndRaidGateRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    checks++;
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("dungeon-event-raid-gate-");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      try (GameContext soloCtx = openContext(tempRoot.resolve("solo.sqlite"), resRoot, true);
          GameContext multiCtx = openContext(tempRoot.resolve("multi.sqlite"), resRoot, false)) {
        testCase1DirectEventRejectAndRollback(soloCtx);
        testCase2Legit81A0ToD20FNoDoubleDeduct(soloCtx);
        testCase3ZeroCostFastPathCannotBypass(soloCtx);
        testCase4CrossStageWarpEventAndRaidGates(multiCtx);
        testCase5RaidDualWeeklyLockAndMembership(soloCtx, multiCtx);
        testCase6ConcurrentEventQuotaRace(soloCtx);
      }
      System.out.println("PASS DungeonEntryEventAndRaidGateRegression checks=" + checks);
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static GameContext openContext(Path dbPath, Path resRoot, boolean soloEnabled)
      throws Exception {
    prepareCatalogSchema(dbPath);
    SoloBalance balance = soloEnabled ? new SoloBalance(true, 0, 0, 0, 1, 1, 0) : SoloBalance.VANILLA;
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 39038, 39036, 39035,
            dbPath.toString(), resRoot.toString(),
            ServerConfig.FrameMode.DUMP, 4096,
            "TestWorld", "OK", "127.0.0.1", "WARN",
            false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
            balance);
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    prepareRuntimeTables(db);
    seedStaticCatalog(db);
    WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    GameContext ctx = new GameContext(config, db, view);
    seedCharacters(ctx);
    return ctx;
  }

  private static void testCase1DirectEventRejectAndRollback(GameContext ctx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    String canonicalKey = "eventstage_case01";
    // 1a. Disabled rule (case-insensitive match against EventStage_Case01)
    StageEventLimitStore.configureStageLimitRule(dao, canonicalKey, 2, 5, false, 1);
    assertAuthorizeRejectedNoDirtyWrite(ctx, 1, 1L, STAGE_EVENT_CASE, "disabled rule");

    // 1b. Level too low (char 1 is level 60, min_level = 70)
    StageEventLimitStore.configureStageLimitRule(dao, canonicalKey, 2, 5, true, 70);
    assertAuthorizeRejectedNoDirtyWrite(ctx, 1, 1L, STAGE_EVENT_CASE, "level too low");

    // 1c. Daily limit exhausted (daily=1, weekly=5)
    StageEventLimitStore.configureStageLimitRule(dao, canonicalKey, 1, 5, true, 50);
    int fatigueBefore = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
    int entriesBefore = queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1");
    var ch = new EmbeddedChannel();
    try {
      Session s = makeSession(1L, 1, STAGE_VILLAGE, true, ch);
      StageEntryResourceTxn.BeforeCommitHook hook =
          (conn, recorded) -> StageEntryResourceTxn.recordEntryInTxn(
              conn, 1L, STAGE_EVENT_CASE, "NORMAL", STAGE_VILLAGE, null);
      var stage = DungeonEntry.authorize(ctx, s, stageReq(STAGE_EVENT_CASE), null, hook, null);
      check(stage != null, "first direct event entry within daily limit must succeed");
    } finally {
      ch.finishAndReleaseAll();
    }
    check(
        queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == fatigueBefore + 1,
        "first direct event entry spends 1 fatigue");
    check(
        queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == entriesBefore + 1,
        "first direct event entry records 1 dungeon entry");
    check(
        queryUsage(ctx, 1L, canonicalKey, "DAILY", StageEventLimitStore.dayKey(Instant.now())) == 1,
        "first direct event entry increments canonical DAILY usage to 1");
    // Clear active session so second attempt tests quota exhaustion instead of ticket reuse
    execSql(ctx, "UPDATE g12_npc_hunting_session SET state='ENDED' WHERE character_id=1");
    assertAuthorizeRejectedNoDirtyWrite(ctx, 1, 1L, STAGE_EVENT_CASE, "daily limit exhausted");

    // 1d. Weekly limit exhausted (daily=5, weekly=1; weekly already at 1)
    StageEventLimitStore.configureStageLimitRule(dao, canonicalKey, 5, 1, true, 50);
    int dailyBeforeWeeklyReject =
        queryUsage(ctx, 1L, canonicalKey, "DAILY", StageEventLimitStore.dayKey(Instant.now()));
    assertAuthorizeRejectedNoDirtyWrite(ctx, 1, 1L, STAGE_EVENT_CASE, "weekly limit exhausted");
    check(
        queryUsage(ctx, 1L, canonicalKey, "DAILY", StageEventLimitStore.dayKey(Instant.now()))
            == dailyBeforeWeeklyReject,
        "weekly limit rejection must roll back daily usage increment");
  }

  private static void testCase2Legit81A0ToD20FNoDoubleDeduct(GameContext ctx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT_TICKET, 1, 3, true, 1);
    var ch = new EmbeddedChannel();
    try {
      Session s = makeSession(2L, 2, STAGE_VILLAGE, true, ch);
      Session eventSession = new Session("g12-2", null, null);
      eventSession.accountId(2L);
      eventSession.characterId(2);
      eventSession.playerSerial(1002);
      eventSession.account("u2");
      eventSession.currentStage(STAGE_VILLAGE);
      Map<String, Object> overrides = new LinkedHashMap<>();
      P12CombatStageService.handleWave1(
          dao,
          2,
          eventSession,
          "StageSystem",
          new Packet(P12CombatStageService.OP_START_EVENT_STAGE, RoleListBuilder.wstr(STAGE_EVENT_TICKET)),
          overrides);
      check(Boolean.TRUE.equals(overrides.get("IsValidationPass")), "0x81A0 pre-reservation must pass");
      String today = StageEventLimitStore.dayKey(Instant.now());
      String week = StageEventLimitStore.weekKey(Instant.now());
      check(queryUsage(ctx, 2L, STAGE_EVENT_TICKET, "DAILY", today) == 1, "0x81A0 sets daily usage to 1");
      check(queryUsage(ctx, 2L, STAGE_EVENT_TICKET, "WEEKLY", week) == 1, "0x81A0 sets weekly usage to 1");

      var stage = DungeonEntry.authorize(ctx, s, stageReq(STAGE_EVENT_TICKET));
      check(stage != null, "0xD20F after 0x81A0 must succeed even with daily_limit=1");
      check(queryUsage(ctx, 2L, STAGE_EVENT_TICKET, "DAILY", today) == 1,
          "0xD20F must reuse ACTIVE ticket without double-deducting daily usage");
      check(queryUsage(ctx, 2L, STAGE_EVENT_TICKET, "WEEKLY", week) == 1,
          "0xD20F must reuse ACTIVE ticket without double-deducting weekly usage");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testCase3ZeroCostFastPathCannotBypass(GameContext ctx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT_ZERO, 1, 5, true, 1);
    execSql(ctx, "UPDATE gameplay_setting SET value='0' WHERE key='dungeon_entry.default_fatigue_cost'");
    try {
      var ch = new EmbeddedChannel();
      try {
        Session s = makeSession(3L, 3, STAGE_VILLAGE, true, ch);
        var first = DungeonEntry.authorize(ctx, s, stageReq(STAGE_EVENT_ZERO));
        check(first != null, "zero-cost event stage first entry must succeed");
        check(
            queryUsage(ctx, 3L, STAGE_EVENT_ZERO, "DAILY", StageEventLimitStore.dayKey(Instant.now())) == 1,
            "zero-cost event stage must still enter txn and increment usage");
        execSql(ctx, "UPDATE g12_npc_hunting_session SET state='ENDED' WHERE character_id=3");
        var second = DungeonEntry.authorize(ctx, s, stageReq(STAGE_EVENT_ZERO));
        check(second == null && drainOpcodes(ch).contains(1293),
            "zero-cost event stage second entry must be blocked");

        // Zero-cost locked raid stage must also be blocked
        String wk = RaidInstanceService.weekKey(Instant.now());
        execSql(
            ctx,
            "INSERT INTO raid_weekly_lockout(character_id, region_id, week_key, clear_count, last_raid_serial, cleared_at) "
                + "VALUES(3, '" + RAID_REGION + "', '" + wk + "', 1, 100, " + System.currentTimeMillis() + ")");
        var raidAttempt = DungeonEntry.authorize(ctx, s, stageReq(STAGE_RAID));
        check(raidAttempt == null && drainOpcodes(ch).contains(1293),
            "zero-cost weekly-locked raid stage must be blocked");
      } finally {
        ch.finishAndReleaseAll();
      }
    } finally {
      execSql(ctx, "UPDATE gameplay_setting SET value='1' WHERE key='dungeon_entry.default_fatigue_cost'");
    }
  }

  private static void testCase4CrossStageWarpEventAndRaidGates(GameContext multiCtx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(multiCtx.database());
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT_CROSS, 1, 5, true, 1);
    String today = StageEventLimitStore.dayKey(Instant.now());
    String week = StageEventLimitStore.weekKey(Instant.now());
    long nowMs = System.currentTimeMillis();
    execSql(
        multiCtx,
        "INSERT INTO g12_account_stage_limit_usage(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES(4, '" + STAGE_EVENT_CROSS + "', 'DAILY', '" + today + "', 1, " + nowMs + ")",
        "INSERT INTO g12_account_stage_limit_usage(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES(4, '" + STAGE_EVENT_CROSS + "', 'WEEKLY', '" + week + "', 1, " + nowMs + ")");

    GameHandler handler = new GameHandler(multiCtx);
    Method useCrossStageLink =
        Class.forName("org.jfzr.handler.CrossStageTransfer")
            .getDeclaredMethod(
                "useCrossStageLink",
                GameHandler.class,
                Session.class,
                String.class,
                String.class,
                String.class,
                StageInfoDao.Destination.class);
    useCrossStageLink.setAccessible(true);
    var ch = new EmbeddedChannel();
    try {
      Session s = makeSession(4L, 4, STAGE_SOURCE, false, ch);
      multiCtx.sessions().claimAccountOwnership(s);
      // 4a. Exhausted event stage via CrossStageTransfer.useCrossStageLink (0xD753)
      var eventDest = new StageInfoDao.Destination(STAGE_EVENT_CROSS, SECTOR, "WarpFromSEvent");
      useCrossStageLink.invoke(null, handler, s, STAGE_SOURCE, SECTOR, "WarpToEvent", eventDest);
      check(drainOpcodes(ch).contains(1293), "0xD753 exhausted event must emit 1293");
      check(STAGE_SOURCE.equals(s.currentStage()), "0xD753 exhausted event keeps currentStage");
      check(queryInt(multiCtx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=4") == 0,
          "0xD753 exhausted event writes 0 warp transitions");

      // 4b. Weekly-locked raid stage via CrossStageTransfer.useCrossStageLink (0xD753)
      String raidWk = RaidInstanceService.weekKey(Instant.now());
      execSql(
          multiCtx,
          "INSERT INTO raid_weekly_lockout(character_id, region_id, week_key, clear_count, last_raid_serial, cleared_at) "
              + "VALUES(4, '" + RAID_REGION + "', '" + raidWk + "', 1, 101, " + nowMs + ")");
      var raidDest = new StageInfoDao.Destination(STAGE_RAID, SECTOR, "WarpFromSRaid");
      useCrossStageLink.invoke(null, handler, s, STAGE_SOURCE, SECTOR, "WarpToRaid", raidDest);
      check(drainOpcodes(ch).contains(1293), "0xD753 weekly-locked raid must emit 1293");
      check(STAGE_SOURCE.equals(s.currentStage()), "0xD753 weekly-locked raid keeps currentStage");
      check(queryInt(multiCtx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=4") == 0,
          "0xD753 weekly-locked raid writes 0 warp transitions");

      // 4c. Unlocked multiplayer raid without IN_PROGRESS membership via CrossStageTransfer.useCrossStageLink (0xD753)
      execSql(multiCtx, "DELETE FROM raid_weekly_lockout WHERE character_id=4");
      useCrossStageLink.invoke(null, handler, s, STAGE_SOURCE, SECTOR, "WarpToRaid", raidDest);
      check(drainOpcodes(ch).contains(1293), "0xD753 non-member multi raid must emit 1293");
      check(STAGE_SOURCE.equals(s.currentStage()), "0xD753 non-member multi raid keeps currentStage");
      check(queryInt(multiCtx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=4") == 0,
          "0xD753 non-member multi raid writes 0 warp transitions");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testCase5RaidDualWeeklyLockAndMembership(
      GameContext soloCtx, GameContext multiCtx) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.now());
    long nowMs = System.currentTimeMillis();
    // 5a. raid_weekly_lockout blocks both solo and multiplayer
    String insertMultiLock =
        "INSERT INTO raid_weekly_lockout(character_id, region_id, week_key, clear_count, last_raid_serial, cleared_at) "
            + "VALUES(5, '" + RAID_REGION + "', '" + wk + "', 1, 200, " + nowMs + ")";
    execSql(soloCtx, insertMultiLock);
    execSql(multiCtx, insertMultiLock);
    assertAuthorizeRejectedNoDirtyWrite(soloCtx, 5, 5L, STAGE_RAID, "solo blocked by raid_weekly_lockout");
    assertAuthorizeRejectedNoDirtyWrite(multiCtx, 5, 5L, STAGE_RAID, "multi blocked by raid_weekly_lockout");

    // 5b. p9_solo_raid_weekly_lock blocks both solo and multiplayer
    execSql(soloCtx, "DELETE FROM raid_weekly_lockout WHERE character_id=5");
    execSql(multiCtx, "DELETE FROM raid_weekly_lockout WHERE character_id=5");
    String insertSoloLock =
        "INSERT INTO p9_solo_raid_weekly_lock(character_id, region_id, week_key, cleared_at) "
            + "VALUES(5, '" + RAID_REGION + "', '" + wk + "', " + (nowMs / 1000L) + ")";
    execSql(soloCtx, insertSoloLock);
    execSql(multiCtx, insertSoloLock);
    assertAuthorizeRejectedNoDirtyWrite(soloCtx, 5, 5L, STAGE_RAID, "solo blocked by p9_solo_raid_weekly_lock");
    assertAuthorizeRejectedNoDirtyWrite(multiCtx, 5, 5L, STAGE_RAID, "multi blocked by p9_solo_raid_weekly_lock");

    // 5c. Clear locks: multi requires IN_PROGRESS membership; solo allows without raid_instance
    execSql(soloCtx, "DELETE FROM p9_solo_raid_weekly_lock WHERE character_id=5");
    execSql(multiCtx, "DELETE FROM p9_solo_raid_weekly_lock WHERE character_id=5");
    assertAuthorizeRejectedNoDirtyWrite(multiCtx, 5, 5L, STAGE_RAID, "multi without raid_instance rejected");

    execSql(
        multiCtx,
        "INSERT INTO raid_instance(raid_serial, title, region_id, leader_id, leader_account_id, state, created_at, updated_at) "
            + "VALUES(301, 'TestRaid', '" + RAID_REGION + "', 5, 5, 'RECRUITING', " + nowMs + ", " + nowMs + ")",
        "INSERT INTO raid_member(raid_serial, character_id, account_id, player_name, class_type, level, joined_at) "
            + "VALUES(301, 5, 5, 'Hero5', 10, 60, " + nowMs + ")");
    assertAuthorizeRejectedNoDirtyWrite(multiCtx, 5, 5L, STAGE_RAID, "multi RECRUITING raid rejected");

    execSql(multiCtx, "UPDATE raid_instance SET state='IN_PROGRESS' WHERE raid_serial=301");
    var multiCh = new EmbeddedChannel();
    var soloCh = new EmbeddedChannel();
    try {
      Session multiSession = makeSession(5L, 5, STAGE_VILLAGE, true, multiCh);
      check(DungeonEntry.authorize(multiCtx, multiSession, stageReq(STAGE_RAID)) != null,
          "multi IN_PROGRESS raid member must be allowed");
      Session soloSession = makeSession(5L, 5, STAGE_VILLAGE, true, soloCh);
      check(DungeonEntry.authorize(soloCtx, soloSession, stageReq(STAGE_RAID)) != null,
          "unlocked solo raid must be allowed without raid_instance");
    } finally {
      multiCh.finishAndReleaseAll();
      soloCh.finishAndReleaseAll();
    }
  }

  private static void testCase6ConcurrentEventQuotaRace(GameContext ctx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_EVENT_RACE, 2, 5, true, 1);
    String today = StageEventLimitStore.dayKey(Instant.now());
    String week = StageEventLimitStore.weekKey(Instant.now());
    long nowMs = System.currentTimeMillis();
    runDistinctCharAccountRace(ctx, today, week, nowMs);
  }

  private static void runDistinctCharAccountRace(
      GameContext ctx, String today, String week, long nowMs) throws Exception {
    execSql(
        ctx,
        "INSERT INTO account(id, login, password_hash) VALUES(700, 'race_acct', 'h')",
        "INSERT INTO g12_account_stage_limit_usage(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES(700, '" + STAGE_EVENT_RACE + "', 'DAILY', '" + today + "', 1, " + nowMs + ")",
        "INSERT INTO g12_account_stage_limit_usage(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES(700, '" + STAGE_EVENT_RACE + "', 'WEEKLY', '" + week + "', 1, " + nowMs + ")");
    String businessDay = DailyGrants.businessDay().toString();
    int threads = 8;
    for (int i = 0; i < threads; i++) {
      int charId = 701 + i;
      execSql(
          ctx,
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES(" + charId + ", 700, " + i + ", 'RaceHero" + i + "', 10, 60, 0)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent) "
              + "VALUES(" + charId + ", '" + businessDay + "', 0, 0)");
      ctx.stageLicenses().refresh(charId);
    }

    var ready = new CountDownLatch(threads);
    var go = new CountDownLatch(1);
    var ok = new AtomicInteger();
    var denied = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        int charId = 701 + i;
        futures.add(pool.submit(() -> {
          var ch = new EmbeddedChannel();
          try {
            Session s = makeSession(700L, charId, STAGE_VILLAGE, true, ch);
            StageEntryResourceTxn.BeforeCommitHook hook =
                (conn, recorded) -> StageEntryResourceTxn.recordEntryInTxn(
                    conn, charId, STAGE_EVENT_RACE, "NORMAL", STAGE_VILLAGE, null);
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            var stage = DungeonEntry.authorize(ctx, s, stageReq(STAGE_EVENT_RACE), null, hook, null);
            if (stage != null) {
              ok.incrementAndGet();
            } else if (drainOpcodes(ch).contains(1293)) {
              denied.incrementAndGet();
            }
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
          } finally {
            ch.finishAndReleaseAll();
          }
        }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "8 race workers must become ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    }
    check(ok.get() == 1 && denied.get() == 7,
        "expected exactly 1 success and 7 rejects across 8 threads, got " + ok.get() + "/" + denied.get());
    check(queryUsage(ctx, 700L, STAGE_EVENT_RACE, "DAILY", today) == 2,
        "DAILY used_count must equal daily_limit=2");
    check(queryUsage(ctx, 700L, STAGE_EVENT_RACE, "WEEKLY", week) == 2,
        "WEEKLY used_count must equal 2");
    int totalFatigue = queryInt(
        ctx, "SELECT SUM(base_spent) FROM character_fatigue WHERE character_id BETWEEN 701 AND 708");
    int totalEntries = queryInt(
        ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id BETWEEN 701 AND 708");
    check(totalFatigue == 1, "total fatigue spent across 8 racers must be 1, got " + totalFatigue);
    check(totalEntries == 1, "total dungeon entries across 8 racers must be 1, got " + totalEntries);
  }

  private static void assertAuthorizeRejectedNoDirtyWrite(
      GameContext ctx, int charId, long accountId, String stageId, String label) throws Exception {
    int fatigueBefore = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=" + charId);
    int entriesBefore = queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=" + charId);
    var ch = new EmbeddedChannel();
    try {
      Session s = makeSession(accountId, charId, STAGE_VILLAGE, true, ch);
      StageEntryResourceTxn.BeforeCommitHook hook =
          (conn, recorded) -> StageEntryResourceTxn.recordEntryInTxn(
              conn, charId, stageId, "NORMAL", STAGE_VILLAGE, null);
      var stage = DungeonEntry.authorize(ctx, s, stageReq(stageId), null, hook, null);
      check(stage == null, label + ": authorize must return null");
      check(drainOpcodes(ch).contains(1293), label + ": must send 1293 failure packet");
    } finally {
      ch.finishAndReleaseAll();
    }
    check(
        queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=" + charId) == fatigueBefore,
        label + ": fatigue must not change");
    check(
        queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=" + charId) == entriesBefore,
        label + ": character_dungeon_entry must not change");
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 1.0 + avgMultikill * 1.0; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(dbDir.resolve("RaidInfo_CN.xml"), minimalRaidInfoXml());
  }

  private static String minimalRaidInfoXml() {
    return """
        <allm><RaidInfo><RegionInfos>
          <item>
            <key value="RgRd01"/>
            <value>
              <MaxMemberSize value="8"/>
              <StepInfos>
                <item>
                  <key value="1"/>
                  <value>
                    <ClearLimitSeconds value="1800"/>
                    <StageInfos>
                      <item><key value="RaidStage_01"/></item>
                    </StageInfos>
                  </value>
                </item>
              </StepInfos>
            </value>
          </item>
        </RegionInfos></RaidInfo></allm>
        """;
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT,"
              + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
              + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorCenterPosition TEXT DEFAULT '(0,0,0)',"
              + " SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_warp_transition(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL, gate_id TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL, to_gate TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress("
              + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL,"
              + " period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, mode, content_id, period))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_instance ("
              + "raid_serial INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, "
              + "region_id TEXT NOT NULL, leader_id INTEGER NOT NULL, leader_account_id INTEGER NOT NULL, "
              + "state TEXT NOT NULL, current_phase INTEGER NOT NULL DEFAULT 0, "
              + "max_phases INTEGER NOT NULL DEFAULT 3, is_recruit INTEGER NOT NULL DEFAULT 1, "
              + "progress_point INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_member ("
              + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
              + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
              + "party_index INTEGER NOT NULL DEFAULT 0, is_ready INTEGER NOT NULL DEFAULT 0, "
              + "in_waiting_village INTEGER NOT NULL DEFAULT 0, member_state INTEGER NOT NULL DEFAULT 1, "
              + "damage_dealt INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL, "
              + "PRIMARY KEY (raid_serial, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
      StageEventLimitStore.ensureSchema(conn);
    }
  }

  private static void seedStaticCatalog(Database db) throws Exception {
    execSqlDb(
        db,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,"
            + "OpenAllDifficultiesByLevelUp,Level,IsStageLevelByPlayer,EnterLevelRange,"
            + "MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES"
            + " (1,'" + STAGE_VILLAGE + "','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'" + STAGE_EVENT_CASE + "','STAGE','1','true','10','false','(1,99)','0','false','e1.xml'),"
            + " (3,'" + STAGE_EVENT_TICKET + "','STAGE','1','true','10','false','(1,99)','0','false','e2.xml'),"
            + " (4,'" + STAGE_EVENT_ZERO + "','STAGE','1','true','10','false','(1,99)','0','false','e3.xml'),"
            + " (5,'" + STAGE_EVENT_CROSS + "','STAGE','1','true','10','false','(1,99)','0','false','e4.xml'),"
            + " (6,'" + STAGE_EVENT_RACE + "','STAGE','1','true','10','false','(1,99)','0','false','e5.xml'),"
            + " (7,'" + STAGE_RAID + "','STAGE','1','true','10','false','(1,99)','0','false','r1.xml'),"
            + " (8,'" + STAGE_SOURCE + "','STAGE','1','true','10','false','(1,99)','0','false','s1.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','(0,0,0)','v.sec'),"
            + " (2,'StageInfo','2','0','Sector01','(0,0,0)','e1.sec'),"
            + " (3,'StageInfo','3','0','Sector01','(0,0,0)','e2.sec'),"
            + " (4,'StageInfo','4','0','Sector01','(0,0,0)','e3.sec'),"
            + " (5,'StageInfo','5','0','Sector01','(0,0,0)','e4.sec'),"
            + " (6,'StageInfo','6','0','Sector01','(0,0,0)','e5.sec'),"
            + " (7,'StageInfo','7','0','Sector01','(0,0,0)','r1.sec'),"
            + " (8,'StageInfo','8','0','Sector01','(0,0,0)','s1.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (4,'Sector','5','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (5,'Sector','6','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (6,'Sector','7','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (7,'Sector','8','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy')",
        "INSERT INTO WarpGateLinkInfo(row_id, Id) VALUES(1, 'Link_S_to_Event'),(2, 'Link_S_to_Raid')",
        "INSERT INTO WarpGate(row_id,_parent_table,_parent_row_id,Id,Position,Direction,StageId,SectorId,WarpGateId) VALUES"
            + " (1,'WarpGateLinkInfo','1',NULL,NULL,NULL,'" + STAGE_SOURCE + "','Sector01','WarpToEvent'),"
            + " (2,'WarpGateLinkInfo','1',NULL,NULL,NULL,'" + STAGE_EVENT_CROSS + "','Sector01','WarpFromSEvent'),"
            + " (3,'WarpGateLinkInfo','2',NULL,NULL,NULL,'" + STAGE_SOURCE + "','Sector01','WarpToRaid'),"
            + " (4,'WarpGateLinkInfo','2',NULL,NULL,NULL,'" + STAGE_RAID + "','Sector01','WarpFromSRaid'),"
            + " (5,'Sector','5','WarpFromSEvent','(1,2)','(0,0,1)',NULL,NULL,NULL),"
            + " (6,'Sector','7','WarpFromSRaid','(1,2)','(0,0,1)',NULL,NULL,NULL)",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
  }

  private static void seedCharacters(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 6; id++) {
      execSql(
          ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + "," + id + ",0,'Hero" + id + "',10,60,0)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
              + " VALUES(" + id + ",'" + today + "',0,0)");
      ctx.stageLicenses().refresh(id);
    }
  }

  private static Session makeSession(
      long accountId, int charId, String stage, boolean village, EmbeddedChannel channel) {
    Session s = new Session("test-" + charId, channel, Stage.GAME);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.account("u" + accountId);
    s.currentStage(stage);
    s.combatSector(SECTOR);
    s.dungeonDifficulty(1);
    s.villageEntry(village);
    return s;
  }

  private static StartStagePacket.Result stageReq(String stageId) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, false, false, true, false, 0, 0);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            opcodes.add(buf.getUnsignedShortLE(4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static int queryUsage(
      GameContext ctx, long accountId, String stageKey, String periodType, String periodKey)
      throws Exception {
    String sql =
        "SELECT used_count FROM g12_account_stage_limit_usage "
            + "WHERE account_id=? AND stage_key=? AND period_type=? AND period_key=?";
    try (Connection conn = ctx.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageKey);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    execSqlDb(ctx.database(), statements);
  }

  private static void execSqlDb(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp directory cleanup.
        }
      });
    }
  }
}
