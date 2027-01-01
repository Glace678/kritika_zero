// 【模块职责】适配 R4 WarpGate 契约的跨场景所有权与解绑锁并发竞态回归测试，验证未关闭通道非活跃所有者拦截、32 线程顶号零脏写与帧序回归。
// 【上游入口与下游输出】在隔离 SQLite 测试固件中预置 StageInfo、Sector 与 WarpGate 记录，驱动 CrossStageTransfer 与 L090_CrossStageOwnerLockGuard。
// 【线程模型与不变量】32 线程通过 CyclicBarrier 同步压测；校验 ENTRY_IN_PROGRESS 在拦截/失败时的 finally 释放，并在结束后清理通道、上下文与临时目录。
// 【安全修改指南】调整 CrossStageTransfer、StageLifecycleRouter 或 L090_CrossStageOwnerLockGuard 后复跑本测试，确保退出码 0 且各项违例指标为 0。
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
import java.util.Comparator;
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
import org.jfzr.redteam.guards.L090_CrossStageOwnerLockGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L090_CrossStageWarpGateRaceTest {
  private static final int REPRO_ATTEMPTS = 30;
  private static final int CONCURRENT_THREADS = 32;
  private static final int RACE_ROUNDS = 12;
  private static final String ACCOUNT_NAME = "l090WarpGateUser";
  private static int checks;

  private record Handles(
      Method useCrossStageLink,
      Method executeCrossStageLink,
      Method detachRuntime,
      Method tryAcquireEntry,
      Method isEntryInProgress,
      Method clearEntryInProgress) {}

  private L090_CrossStageWarpGateRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    String prevFlag = System.getProperty(L090_CrossStageOwnerLockGuard.GUARD_ENABLED_PROP);
    Path dir = Files.createTempDirectory("l090-warpgate-race-");
    ServerConfig config = buildConfig(dir.resolve("test.db"), dir.toString());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Handles handles = resolveHandles();

      int unguardedWrites = testUnguardedNonOwnerActiveChannel30Of30(handler, ctx, db, handles);
      int guardedWrites = testGuardedNonOwnerActiveChannelZeroOverwrites(handler, ctx, db, handles);
      int[] raceStats = test32ThreadTakeoverAndCrossStageRace(handler, ctx, db, handles);
      testActiveSessionWarpGateContractAndRollback(handler, ctx, db, handles);

      check(unguardedWrites == REPRO_ATTEMPTS,
          "未接入防线前非活跃所有者未关通道应复现 30/30 脏写，实际=" + unguardedWrites);
      check(guardedWrites == 0,
          "接入 L090_CrossStageOwnerLockGuard 后非活跃所有者覆写应为 0，实际=" + guardedWrites);
      check(raceStats[0] == 0, "32 线程并发压测踢后覆写应为 0，实际=" + raceStats[0]);
      check(raceStats[1] == 0, "32 线程并发压测幽灵 StageRoom 残留应为 0，实际=" + raceStats[1]);
      System.out.println(
          "PASS L090_CrossStageWarpGateRaceTest checks=" + checks
              + " unguardedOverwrites=" + unguardedWrites + "/" + REPRO_ATTEMPTS
              + " guardedOverwrites=" + guardedWrites
              + " racePostKickOverwrites=" + raceStats[0]
              + " raceGhostRooms=" + raceStats[1]);
    } finally {
      restoreProperty(L090_CrossStageOwnerLockGuard.GUARD_ENABLED_PROP, prevFlag);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static int testUnguardedNonOwnerActiveChannel30Of30(
      GameHandler handler, GameContext ctx, Database db, Handles handles) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    int overwritten = 0;
    try {
      Session oldSession = newSelectedSession(ctx, oldCh, "l090-wg-old-repro", 1L, 2001);
      Session newSession = newSelectedSession(ctx, newCh, "l090-wg-new-repro", 1L, 2002);
      check(!oldSession.isRevoked() && oldCh.isActive(),
          "前置条件：oldSession 尚未撤销且通道仍活跃（顶号关闭窗口）");
      check(!ctx.sessions().isActiveAccountOwner(oldSession),
          "前置条件：oldSession 已失去账号活跃所有权");
      check(ctx.sessions().isActiveAccountOwner(newSession),
          "前置条件：newSession 持有账号活跃所有权");

      var staleVillage = new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01");
      for (int i = 0; i < REPRO_ATTEMPTS; i++) {
        resetTransitionAndVillage(db, "VillageNewActive");
        clearEntryInProgress(handles, oldSession);
        oldSession.currentStage("StageA");
        oldSession.villageEntry(false);
        handles.useCrossStageLink().invoke(
            null, handler, oldSession, "StageA", "Sector01", "WarpGate01", staleVillage);
        String toStage = queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1");
        String village = queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1");
        if ("VillageOldStale".equals(toStage)
            && "VillageOldStale".equals(village)
            && "VillageOldStale".equals(oldSession.currentStage())) {
          overwritten++;
        }
        drainOpcodes(oldCh);
      }
      clearEntryInProgress(handles, oldSession);
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      return overwritten;
    } finally {
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static int testGuardedNonOwnerActiveChannelZeroOverwrites(
      GameHandler handler, GameContext ctx, Database db, Handles handles) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    int overwritten = 0;
    try {
      Session oldSession = newSelectedSession(ctx, oldCh, "l090-wg-old-guard", 1L, 2101);
      Session newSession = newSelectedSession(ctx, newCh, "l090-wg-new-guard", 1L, 2102);
      check(!oldSession.isRevoked() && oldCh.isActive(),
          "前置条件：防线测试 oldSession 通道仍活跃且未撤销");
      check(!ctx.sessions().isActiveAccountOwner(oldSession),
          "前置条件：防线测试 oldSession 非活跃所有者");

      var staleVillage = new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01");
      for (int i = 0; i < REPRO_ATTEMPTS; i++) {
        resetTransitionAndVillage(db, "VillageNewActive");
        oldSession.currentStage("StageA");
        oldSession.villageEntry(false);
        StageRoom beforeRoom = oldSession.stageRoom();
        boolean entered = invokeWiredCrossStageLink(
            handles, handler, ctx, oldSession, "StageA", "Sector01", "WarpGate01", staleVillage);
        check(!entered, "非活跃所有者未关通道第 " + i + " 次应被防线拦截");
        check(!isEntryInProgress(handles, oldSession),
            "被拦截返回 false 后 finally 必须释放 ENTRY_IN_PROGRESS");
        check(oldSession.stageRoom() == beforeRoom, "被拦截后 StageRoom 引用不应变化");
        check("StageA".equals(oldSession.currentStage()), "被拦截后 currentStage 不应变化");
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
      GameHandler handler, GameContext ctx, Database db, Handles handles) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    AtomicInteger postKickOverwrites = new AtomicInteger();
    AtomicInteger ghostRooms = new AtomicInteger();
    try {
      for (int round = 0; round < RACE_ROUNDS; round++) {
        runSingle32ThreadRaceRound(
            pool, handler, ctx, db, handles, round, postKickOverwrites, ghostRooms);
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
      Handles handles,
      int round,
      AtomicInteger postKickOverwrites,
      AtomicInteger ghostRooms) throws Exception {
    EmbeddedChannel oldCh = new EmbeddedChannel();
    EmbeddedChannel newCh = new EmbeddedChannel();
    Session oldSession = newSelectedSession(ctx, oldCh, "l090-wg-race-old-" + round, 1L, 2200 + round * 2);
    oldSession.currentStage("StageA");
    oldSession.combatSector("Sector01");
    oldSession.villageEntry(false);
    resetTransitionAndVillage(db, "VillageNewActive");

    Session newSession = createStandbySession(ctx, newCh, "l090-wg-race-new-" + round, 2201 + round * 2);
    var target = (round % 2 == 0)
        ? new StageInfoDao.Destination("VillageOldStale", "Sector01", "WarpGate01")
        : new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    List<Future<?>> futures = submitRaceWorkers(
        pool, handler, ctx, handles, oldSession, newSession, target, barrier, failure);
    try {
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("32 线程并发压测出现异常 round=" + round, failure.get());
      }
      verifyPostRaceInvariants(
          handler, ctx, db, handles, oldSession, newSession, target, postKickOverwrites, ghostRooms, round);
    } finally {
      clearEntryInProgress(handles, oldSession);
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldCh.finishAndReleaseAll();
      newCh.finishAndReleaseAll();
    }
  }

  private static List<Future<?>> submitRaceWorkers(
      ExecutorService pool,
      GameHandler handler,
      GameContext ctx,
      Handles handles,
      Session oldSession,
      Session newSession,
      StageInfoDao.Destination target,
      CyclicBarrier barrier,
      AtomicReference<Throwable> failure) {
    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
    for (int i = 0; i < CONCURRENT_THREADS; i++) {
      boolean isTakeoverWorker = (i < CONCURRENT_THREADS / 2);
      futures.add(pool.submit(() -> {
        try {
          barrier.await(5, TimeUnit.SECONDS);
          if (isTakeoverWorker) {
            performTakeoverAndDetach(handler, ctx, oldSession, newSession, handles.detachRuntime());
          } else {
            invokeWiredCrossStageLink(
                handles, handler, ctx, oldSession, "StageA", "Sector01", "WarpGate01", target);
          }
        } catch (Throwable ex) {
          failure.compareAndSet(null, ex);
        }
      }));
    }
    return futures;
  }

  private static void performTakeoverAndDetach(
      GameHandler handler, GameContext ctx, Session oldSession, Session newSession, Method detachRuntime)
      throws Exception {
    ctx.sessions().claimAccountOwnership(newSession);
    oldSession.revoke();
    detachRuntime.invoke(null, handler, oldSession, Boolean.FALSE);
  }

  private static void verifyPostRaceInvariants(
      GameHandler handler,
      GameContext ctx,
      Database db,
      Handles handles,
      Session oldSession,
      Session newSession,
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
    boolean postKickEntered = invokeWiredCrossStageLink(
        handles, handler, ctx, oldSession, "StageA", "Sector01", "WarpGate01", staleTarget);
    String toStage = queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1");
    String village = queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1");
    if (postKickEntered || toStage != null || !"VillageNewActive".equals(village)) {
      postKickOverwrites.incrementAndGet();
    }
    if (oldSession.stageRoom().combat().sectorEntryGeneration() != 0L) {
      ghostRooms.incrementAndGet();
    }
  }

  private static void testActiveSessionWarpGateContractAndRollback(
      GameHandler handler, GameContext ctx, Database db, Handles handles) throws Exception {
    EmbeddedChannel activeCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    try {
      Session active = newSelectedSession(ctx, activeCh, "l090-wg-active", 1L, 2401);
      active.currentStage("StageA");
      active.combatSector("Sector01");
      active.villageEntry(false);

      var missingGate = new StageInfoDao.Destination("StageB", "Sector01", "MissingGate99");
      boolean missingOk = invokeWiredCrossStageLink(
          handles, handler, ctx, active, "StageA", "Sector01", "WarpGate01", missingGate);
      check(!missingOk, "缺失 WarpGate 目标门时应拒绝传送");
      check(!isEntryInProgress(handles, active),
          "目标门校验失败后 finally 必须释放 ENTRY_IN_PROGRESS，不得误锁后续切图");
      check(!active.gate().isOpen(), "目标门失败后不应误开启 LoadingGate");
      check("StageA".equals(active.currentStage()), "目标门失败后 currentStage 不应变更");

      var stageB = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      boolean dungeonOk = invokeWiredCrossStageLink(
          handles, handler, ctx, active, "StageA", "Sector01", "WarpGate01", stageB);
      List<Integer> dungeonOps = drainOpcodes(activeCh);
      check(dungeonOk, "活跃会话跨副本传送应正常放行");
      check("StageB".equals(active.currentStage()), "活跃会话应切换到 StageB");
      check(active.gate().isOpen(), "跨副本传送后应按 CrossStageTransfer(0x16B4) 契约开启 LoadingGate");
      checkOpcodeOrder(dungeonOps, 36249, 60229, "活跃会话跨副本协议帧序");
      check(isEntryInProgress(handles, active), "成功切图后应维持 ENTRY_IN_PROGRESS 直到加载完成");

      clearEntryInProgress(handles, active);
      active.gate().discard("test stage load complete");
      var villageDest = new StageInfoDao.Destination("VillageNewActive", "Sector01", "WarpGate01");
      boolean villageOk = invokeWiredCrossStageLink(
          handles, handler, ctx, active, "StageB", "Sector01", "WarpGate01", villageDest);
      List<Integer> villageOps = drainOpcodes(activeCh);
      check(villageOk, "加载完成清理后活跃会话回城跨场景传送应正常放行");
      check("VillageNewActive".equals(active.currentStage()) && active.villageEntry(),
          "活跃会话应切换到 VillageNewActive");
      check(active.gate().isOpen(), "跨场景回城后应按 CrossStageTransfer(0x16B4) 契约开启 LoadingGate");
      checkOpcodeOrder(villageOps, 42021, 60229, "活跃会话回城协议帧序");

      verifyRollbackSwitch(ctx, revokedCh);
      clearEntryInProgress(handles, active);
      ctx.sessions().remove(active);
    } finally {
      activeCh.finishAndReleaseAll();
      revokedCh.finishAndReleaseAll();
    }
  }

  private static void verifyRollbackSwitch(GameContext ctx, EmbeddedChannel revokedCh) {
    Session revoked = new Session("l090-wg-flag-off", revokedCh, Stage.GAME);
    revoked.account(ACCOUNT_NAME);
    revoked.revoke();
    AtomicInteger hits = new AtomicInteger();
    System.setProperty(L090_CrossStageOwnerLockGuard.GUARD_ENABLED_PROP, "false");
    try {
      check(!L090_CrossStageOwnerLockGuard.isGuardEnabled(), "开关设为 false 时应进入降级态");
      boolean bypassedTrue = L090_CrossStageOwnerLockGuard.executeGuardedTransition(
          ctx.sessions(), revoked, () -> hits.incrementAndGet() > 0);
      boolean bypassedFalse = L090_CrossStageOwnerLockGuard.executeGuardedTransition(
          ctx.sessions(), revoked, () -> false);
      check(bypassedTrue && !bypassedFalse && hits.get() == 1,
          "降级开关应透传 BooleanSupplier 真实返回值以支持一键回滚");
    } finally {
      System.clearProperty(L090_CrossStageOwnerLockGuard.GUARD_ENABLED_PROP);
    }
    check(L090_CrossStageOwnerLockGuard.isGuardEnabled(), "清理属性后应默认恢复启用防线");
  }

  private static boolean invokeWiredCrossStageLink(
      Handles handles,
      GameHandler handler,
      GameContext ctx,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination destination) {
    if (!tryAcquireEntry(handles, session)) {
      return false;
    }
    boolean entered = false;
    try {
      entered = L090_CrossStageOwnerLockGuard.executeGuardedTransition(
          ctx.sessions(),
          session,
          () -> invokeExecuteCrossStageUnchecked(
              handles.executeCrossStageLink(), handler, session, fromStage, fromSector, fromGate, destination));
      return entered;
    } finally {
      if (!entered) {
        clearEntryInProgress(handles, session);
      }
    }
  }

  private static boolean invokeExecuteCrossStageUnchecked(
      Method method,
      GameHandler handler,
      Session session,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination dest) {
    try {
      return (boolean) method.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
    } catch (ReflectiveOperationException ex) {
      throw new RuntimeException(ex);
    }
  }

  private static Handles resolveHandles() throws Exception {
    Class<?> transferCls = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method useLink = transferCls.getDeclaredMethod(
        "useCrossStageLink",
        GameHandler.class,
        Session.class,
        String.class,
        String.class,
        String.class,
        StageInfoDao.Destination.class);
    useLink.setAccessible(true);

    Method execLink = transferCls.getDeclaredMethod(
        "executeCrossStageLink",
        GameHandler.class,
        Session.class,
        String.class,
        String.class,
        String.class,
        StageInfoDao.Destination.class);
    execLink.setAccessible(true);

    Class<?> gatewayCls = Class.forName("org.jfzr.handler.SessionGatewayRouter");
    Method detach = gatewayCls.getDeclaredMethod(
        "detachCharacterRuntime", GameHandler.class, Session.class, boolean.class);
    detach.setAccessible(true);

    Class<?> lifecycleCls = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method tryAcquire = lifecycleCls.getDeclaredMethod("tryAcquireEntry", Session.class);
    tryAcquire.setAccessible(true);
    Method isInProgress = lifecycleCls.getDeclaredMethod("isEntryInProgress", Session.class);
    isInProgress.setAccessible(true);
    Method clearEntry = lifecycleCls.getDeclaredMethod("clearEntryInProgress", Session.class);
    clearEntry.setAccessible(true);

    return new Handles(useLink, execLink, detach, tryAcquire, isInProgress, clearEntry);
  }

  private static boolean tryAcquireEntry(Handles handles, Session session) {
    try {
      return (boolean) handles.tryAcquireEntry().invoke(null, session);
    } catch (ReflectiveOperationException ex) {
      throw new RuntimeException(ex);
    }
  }

  private static boolean isEntryInProgress(Handles handles, Session session) {
    try {
      return (boolean) handles.isEntryInProgress().invoke(null, session);
    } catch (ReflectiveOperationException ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void clearEntryInProgress(Handles handles, Session session) {
    try {
      handles.clearEntryInProgress().invoke(null, session);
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

  private static Session createStandbySession(
      GameContext ctx, EmbeddedChannel channel, String id, int serial) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(ACCOUNT_NAME);
    session.accountId(1L);
    session.playerSerial(serial);
    session.selectCharacter(ctx.characters().findById(1L));
    session.dungeonDifficulty(1);
    ctx.sessions().add(session);
    return session;
  }

  private static void checkOpcodeOrder(List<Integer> ops, int first, int second, String label) {
    int firstIdx = ops.indexOf(first);
    int secondIdx = ops.indexOf(second);
    check(firstIdx >= 0 && secondIdx > firstIdx,
        label + "应包含 " + first + " -> " + second + " 顺序: " + ops);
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
      createWorldSchema(s);
      seedWorldRows(s);
    }
  }

  private static void createWorldSchema(Statement s) throws Exception {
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
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(" + i + ",'Sector','" + i + "','0','WarpGate01','(1,0,1)','(0,0,1)','','','')");
    }
    for (int i = 1; i <= 2; i++) {
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(" + i + ",'Sector','" + i + "','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    }
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'" + ACCOUNT_NAME + "','x',0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL090WG',1,5,0,100)");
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
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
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
