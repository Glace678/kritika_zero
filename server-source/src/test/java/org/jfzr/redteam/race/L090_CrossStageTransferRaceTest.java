// 【模块职责】无头并发竞态回归测试：复现跨场景传送撤销态 30/30 脏写，并验证 L090_CrossStageGuard 在 32 线程顶号竞态下 0 覆写与 0 幽灵房间残留。
// 【上游入口与下游输出】基于隔离临时 SQLite 库、EmbeddedChannel 与真实 GameContext/GameHandler/CrossStageTransfer，验证防线胶囊与降级开关。
// 【线程模型与不变量】所有线程通过 CyclicBarrier 同步起跑；测试结束后释放通道、关闭上下文、恢复系统属性并删除临时目录。
// 【安全修改指南】调整跨场景传送或顶号解绑逻辑后复跑本测试，确保退出码 0 且撤销态跨场景落库覆写数为 0。
package org.jfzr.redteam.race;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.redteam.guards.L090_CrossStageGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L090_CrossStageTransferRaceTest {
  private static final int REPRO_ATTEMPTS = 30;
  private static final int CONCURRENT_THREADS = 32;
  private static final int RACE_ROUNDS = 12;
  private static final String ACCOUNT_NAME = "l090RaceUser";
  private static int checks;

  private L090_CrossStageTransferRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    String prevFlag = System.getProperty(L090_CrossStageGuard.GUARD_ENABLED_PROP);
    Path dir = Files.createTempDirectory("l090-cross-stage-race-");
    ServerConfig config = buildConfig(dir.resolve("test.db"), dir.toString());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Method useCrossStageLink = resolveUseCrossStageLink();
      Method detachRuntime = resolveDetachCharacterRuntime();

      int unguardedWrites = testUnguardedRevokedOverwrite30Of30(handler, ctx, db, useCrossStageLink);
      int guardedWrites = testGuardedRevokedZeroOverwrites(handler, ctx, db, useCrossStageLink);
      int[] raceStats = test32ThreadTakeoverAndCrossStageRace(
          handler, ctx, db, useCrossStageLink, detachRuntime);
      testActiveSessionContractAndRollbackSwitch(handler, ctx, db, useCrossStageLink);

      check(unguardedWrites == REPRO_ATTEMPTS,
          "未接入防线前应复现 30/30 次撤销态覆写，实际=" + unguardedWrites);
      check(guardedWrites == 0,
          "接入 L090_CrossStageGuard 后撤销态覆写应为 0，实际=" + guardedWrites);
      check(raceStats[0] == 0, "32 线程并发压测踢后覆写应为 0，实际=" + raceStats[0]);
      check(raceStats[1] == 0, "32 线程并发压测幽灵 StageRoom 残留应为 0，实际=" + raceStats[1]);
      System.out.println(
          "PASS L090_CrossStageTransferRaceTest checks=" + checks
              + " unguardedOverwrites=" + unguardedWrites + "/" + REPRO_ATTEMPTS
              + " guardedOverwrites=" + guardedWrites
              + " racePostKickOverwrites=" + raceStats[0]
              + " raceGhostRooms=" + raceStats[1]);
    } finally {
      restoreProperty(L090_CrossStageGuard.GUARD_ENABLED_PROP, prevFlag);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static int testUnguardedRevokedOverwrite30Of30(
      GameHandler handler, GameContext ctx, Database db, Method useCrossStageLink) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    int overwritten = 0;
    try {
      Session oldSession = newSelectedSession(ctx, oldCh, "l090-old-repro", 1L, 1001);
      Session newSession = newSelectedSession(ctx, newCh, "l090-new-repro", 1L, 1002);
      oldSession.revoke();
      check(oldSession.isRevoked() && !ctx.sessions().isActiveAccountOwner(oldSession),
          "前置条件：oldSession 已撤销且失去活跃所有权");
      check(ctx.sessions().isActiveAccountOwner(newSession), "前置条件：newSession 持有活跃所有权");

      var staleVillage = new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01");
      for (int i = 0; i < REPRO_ATTEMPTS; i++) {
        resetTransitionAndVillage(db, "VillageNewActive");
        oldSession.currentStage("StageA");
        oldSession.villageEntry(false);
        invokeCrossStage(useCrossStageLink, handler, oldSession, "StageA", "Sector01", "WarpGate01", staleVillage);
        String toStage = queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1");
        String village = queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1");
        if ("VillageOldStale".equals(toStage)
            && "VillageOldStale".equals(village)
            && "VillageOldStale".equals(oldSession.currentStage())) {
          overwritten++;
        }
        drainOpcodes(oldCh);
      }
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      return overwritten;
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static int testGuardedRevokedZeroOverwrites(
      GameHandler handler, GameContext ctx, Database db, Method useCrossStageLink) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    int overwritten = 0;
    try {
      Session oldSession = newSelectedSession(ctx, oldCh, "l090-old-guard", 1L, 1101);
      Session newSession = newSelectedSession(ctx, newCh, "l090-new-guard", 1L, 1102);
      oldSession.revoke();
      var staleVillage = new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01");
      for (int i = 0; i < REPRO_ATTEMPTS; i++) {
        resetTransitionAndVillage(db, "VillageNewActive");
        oldSession.currentStage("StageA");
        oldSession.villageEntry(false);
        StageRoom beforeRoom = oldSession.stageRoom();
        boolean executed = L090_CrossStageGuard.executeGuardedWarp(
            ctx.sessions(),
            oldSession,
            () -> invokeCrossStageUnchecked(
                useCrossStageLink, handler, oldSession, "StageA", "Sector01", "WarpGate01", staleVillage));
        check(!executed, "撤销态旧会话第 " + i + " 次调用应被防线拦截");
        check(oldSession.stageRoom() == beforeRoom, "被拦截后旧会话 StageRoom 引用不应被篡改");
        check("StageA".equals(oldSession.currentStage()), "被拦截后旧会话 currentStage 不应变化");
        String toStage = queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1");
        String village = queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1");
        if (toStage != null || !"VillageNewActive".equals(village)) {
          overwritten++;
        }
        check(drainOpcodes(oldCh).isEmpty(), "被拦截后不应下发任何跨场景协议包");
      }
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      return overwritten;
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static int[] test32ThreadTakeoverAndCrossStageRace(
      GameHandler handler,
      GameContext ctx,
      Database db,
      Method useCrossStageLink,
      Method detachRuntime) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    AtomicInteger postKickOverwrites = new AtomicInteger();
    AtomicInteger ghostRooms = new AtomicInteger();
    try {
      for (int round = 0; round < RACE_ROUNDS; round++) {
        runSingle32ThreadRaceRound(
            pool, handler, ctx, db, useCrossStageLink, detachRuntime, round, postKickOverwrites, ghostRooms);
      }
      return new int[] {postKickOverwrites.get(), ghostRooms.get()};
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void runSingle32ThreadRaceRound(
      ExecutorService pool,
      GameHandler handler,
      GameContext ctx,
      Database db,
      Method useCrossStageLink,
      Method detachRuntime,
      int round,
      AtomicInteger postKickOverwrites,
      AtomicInteger ghostRooms) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    Session oldSession = newSelectedSession(ctx, oldCh, "l090-race-old-" + round, 1L, 1200 + round * 2);
    oldSession.currentStage("StageA");
    oldSession.combatSector("Sector01");
    oldSession.villageEntry(false);
    resetTransitionAndVillage(db, "VillageNewActive");

    Session newSession = new Session("l090-race-new-" + round, newCh, Stage.GAME);
    newSession.account(ACCOUNT_NAME);
    newSession.accountId(1L);
    newSession.playerSerial(1201 + round * 2);
    newSession.selectCharacter(ctx.characters().findById(1L));
    ctx.sessions().add(newSession);

    var target = (round % 2 == 0)
        ? new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01")
        : new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);

    for (int i = 0; i < CONCURRENT_THREADS; i++) {
      boolean isTakeoverWorker = (i < CONCURRENT_THREADS / 2);
      futures.add(pool.submit(() -> {
        try {
          barrier.await(5, TimeUnit.SECONDS);
          if (isTakeoverWorker) {
            performTakeoverAndDetach(handler, ctx, oldSession, newSession, detachRuntime);
          } else {
            L090_CrossStageGuard.executeGuardedWarp(
                ctx.sessions(),
                oldSession,
                () -> invokeCrossStageUnchecked(
                    useCrossStageLink, handler, oldSession, "StageA", "Sector01", "WarpGate01", target));
          }
        } catch (Throwable ex) {
          failure.compareAndSet(null, ex);
        }
      }));
    }
    try {
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("32 线程并发压测出现异常 round=" + round, failure.get());
      }
      verifyPostRaceInvariants(handler, ctx, db, oldSession, newSession, useCrossStageLink,
          target, postKickOverwrites, ghostRooms, round);
    } finally {
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static void performTakeoverAndDetach(
      GameHandler handler, GameContext ctx, Session oldSession, Session newSession, Method detachRuntime)
      throws Exception {
    oldSession.revoke();
    ctx.sessions().claimAccountOwnership(newSession);
    detachRuntime.invoke(null, handler, oldSession, Boolean.FALSE);
  }

  private static void verifyPostRaceInvariants(
      GameHandler handler,
      GameContext ctx,
      Database db,
      Session oldSession,
      Session newSession,
      Method useCrossStageLink,
      StageInfoDao.Destination staleTarget,
      AtomicInteger postKickOverwrites,
      AtomicInteger ghostRooms,
      int round) throws Exception {
    check(oldSession.isRevoked(), "round=" + round + " oldSession 必须处于撤销态");
    check(ctx.sessions().isActiveAccountOwner(newSession), "round=" + round + " newSession 必须持有活跃所有权");
    if (oldSession.stageRoom().combat().sectorEntryGeneration() != 0L) {
      ghostRooms.incrementAndGet();
    }
    resetTransitionAndVillage(db, "VillageNewActive");
    boolean postKickExecuted = L090_CrossStageGuard.executeGuardedWarp(
        ctx.sessions(),
        oldSession,
        () -> invokeCrossStageUnchecked(
            useCrossStageLink, handler, oldSession, "StageA", "Sector01", "WarpGate01", staleTarget));
    String toStage = queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1");
    String village = queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1");
    if (postKickExecuted || toStage != null || !"VillageNewActive".equals(village)) {
      postKickOverwrites.incrementAndGet();
    }
    if (oldSession.stageRoom().combat().sectorEntryGeneration() != 0L) {
      ghostRooms.incrementAndGet();
    }
  }

  private static void testActiveSessionContractAndRollbackSwitch(
      GameHandler handler, GameContext ctx, Database db, Method useCrossStageLink) throws Exception {
    EmbeddedChannel activeCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    try {
      Session active = newSelectedSession(ctx, activeCh, "l090-active", 1L, 1401);
      active.currentStage("StageA");
      active.combatSector("Sector01");
      active.villageEntry(false);
      check(active.gate().open("l090-contract"), "前置条件：活跃会话开启 LoadingGate");

      var stageB = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      boolean dungeonOk = L090_CrossStageGuard.executeGuardedWarp(
          ctx.sessions(),
          active,
          () -> invokeCrossStageUnchecked(
              useCrossStageLink, handler, active, "StageA", "Sector01", "WarpGate01", stageB));
      List<Integer> dungeonOps = drainOpcodes(activeCh);
      check(dungeonOk, "活跃会话跨副本传送应正常放行");
      check("StageB".equals(active.currentStage()), "活跃会话应切换到 StageB");
      check(!active.gate().isOpen(), "跨场景传送后 LoadingGate 语义不变");
      check(dungeonOps.contains(36249) && dungeonOps.contains(60229),
          "活跃会话跨副本协议包顺序应保持完整: " + dungeonOps);

      var villageDest = new StageInfoDao.Destination("VillageNewActive", "Sector01", "WarpGate01");
      boolean villageOk = L090_CrossStageGuard.executeGuardedWarp(
          ctx.sessions(),
          active,
          () -> invokeCrossStageUnchecked(
              useCrossStageLink, handler, active, "StageB", "Sector01", "WarpGate01", villageDest));
      List<Integer> villageOps = drainOpcodes(activeCh);
      check(villageOk, "活跃会话回城跨场景传送应正常放行");
      check("VillageNewActive".equals(active.currentStage()) && active.villageEntry(),
          "活跃会话应切换到 VillageNewActive");
      check(villageOps.contains(42021) && villageOps.contains(60229),
          "活跃会话回城协议包顺序应保持完整: " + villageOps);

      Session revoked = new Session("l090-flag-off", revokedCh, Stage.GAME);
      revoked.account(ACCOUNT_NAME);
      revoked.revoke();
      AtomicInteger fallbackHits = new AtomicInteger();
      System.setProperty(L090_CrossStageGuard.GUARD_ENABLED_PROP, "false");
      try {
        check(!L090_CrossStageGuard.isGuardEnabled(), "开关设为 false 时应进入降级态");
        boolean bypassed = L090_CrossStageGuard.executeGuardedWarp(
            ctx.sessions(), revoked, fallbackHits::incrementAndGet);
        check(bypassed && fallbackHits.get() == 1, "降级开关应放行回调以支持一键回滚");
      } finally {
        System.clearProperty(L090_CrossStageGuard.GUARD_ENABLED_PROP);
      }
      check(L090_CrossStageGuard.isGuardEnabled(), "清理属性后应默认恢复启用防线");
      ctx.sessions().remove(active);
    } finally {
      activeCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
    }
  }

  private static Method resolveUseCrossStageLink() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method m = cls.getDeclaredMethod(
        "useCrossStageLink",
        GameHandler.class,
        Session.class,
        String.class,
        String.class,
        String.class,
        StageInfoDao.Destination.class);
    m.setAccessible(true);
    return m;
  }

  private static Method resolveDetachCharacterRuntime() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method m = cls.getDeclaredMethod("detachCharacterRuntime", GameHandler.class, Session.class, boolean.class);
    m.setAccessible(true);
    return m;
  }

  private static void invokeCrossStage(
      Method method,
      GameHandler handler,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination dest) throws Exception {
    method.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
  }

  private static void invokeCrossStageUnchecked(
      Method method,
      GameHandler handler,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination dest) {
    try {
      method.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
    } catch (ReflectiveOperationException ex) {
      throw new RuntimeException(ex);
    }
  }

  private static Session newSelectedSession(
      GameContext ctx, EmbeddedChannel channel, String id, long charId, int serial) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(ACCOUNT_NAME);
    session.accountId(1L);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(serial);
    var role = ctx.characters().findById(charId);
    check(role != null, "测试角色存在 charId=" + charId);
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void resetTransitionAndVillage(Database db, String village) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_warp_transition("
              + "character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,"
              + "from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,"
              + "to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)");
      st.execute("DELETE FROM character_warp_transition WHERE character_id=1");
      st.execute("UPDATE character_progress SET current_village='" + village + "' WHERE character_id=1");
    }
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      seedWorldRows(s);
    }
  }

  private static void seedWorldRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageNewActive'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageNewActive','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(4,'VillageOldStale','VILLAGE','Sector01','(5,6)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    for (int i = 1; i <= 4; i++) {
      s.execute("INSERT OR IGNORE INTO Sector VALUES(" + i + ",'StageInfo','" + i + "','0','Sector01','(0,0,0)','sector_" + i + "','false')");
    }
    for (int i = 1; i <= 2; i++) {
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(" + i + ",'Sector','" + i + "','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    }
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'" + ACCOUNT_NAME + "','x',0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL090',1,5,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageNewActive')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST'),('1','StageB','NORMAL',2,0,'TEST')");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          appendOpcodes(buf, opcodes);
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void appendOpcodes(ByteBuf buffer, List<Integer> opcodes) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      if (length < 6 || length > bytes.length - offset) {
        return;
      }
      opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
      offset += length;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
