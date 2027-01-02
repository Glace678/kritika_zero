// 【模块职责】无头对抗回归测试：验证 0xFE97/0x9033 中途抛错的 ENTRY_IN_PROGRESS 清锁、LOADED_MARKS 去重重试与 GameHandler 兜底清理。
// 【上游入口与下游输出】基于隔离临时 SQLite 库、EmbeddedChannel 与真实 GameHandler/StageLoadRouter/CrossStageTransfer 驱动完整分派链路。
// 【线程模型与不变量】所有测试状态隔离在临时目录与内存 Channel；单次加载异常必释放进图锁且不污染未完成的去重标记。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 StageLoadRouter 清锁/落标时序或 GameHandler.handleRouteFailure 兜底策略后须运行本测试。
package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.game.GameContext;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138StageLoadExceptionRecoveryTest {
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  private static final int OP_ACTORS_LOADED = 0x9033;
  private static final int OP_START_STAGE = 0x8D99;
  private static final int OP_JOIN_VILLAGE = 0xA425;
  private static final int OP_ALL_LOAD_END = 0x15F7;

  private static int checks;

  private L138StageLoadExceptionRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path dir = Files.createTempDirectory("l138-stage-load-recovery-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testNormalDungeonAndVillageBaseline(handler, ctx, channel);
      testStageLoadRequestMidFlightExceptionDungeon(handler, ctx, channel);
      testStageLoadRequestMidFlightExceptionVillage(handler, ctx, channel);
      testStageLoadedMidFlightExceptionAllowsRetryAndThenDedups(handler, ctx, channel);
      testStageLoadedPostCompleteExceptionKeepsLoadedMark(handler, ctx, channel, db);
      testStageLoadedVillageMidFlightExceptionClearsLock(handler, ctx, channel);
      testGameHandlerRouteFailureFallbackCleanup(handler, ctx);

      System.out.println("PASS L138StageLoadExceptionRecoveryTest checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testNormalDungeonAndVillageBaseline(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "baseline");
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);

    List<Integer> midOps =
        dispatch(handler, session, channel, startStagePacket("StageA", 1, false, false));
    check(midOps.contains(OP_START_STAGE), "baseline 0xD20F emits 0x8D99 StartStage");
    check(isEntryInProgress(session), "baseline 0xD20F retains ENTRY_IN_PROGRESS until 0xFE97");
    check(session.gate().isOpen(), "baseline 0xD20F opens LoadingGate");

    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(!isEntryInProgress(session), "baseline 0xFE97 clears ENTRY_IN_PROGRESS");
    check(session.loadRound() == 1, "baseline 0xFE97 advances loadRound to 1");
    check(!session.gate().isOpen(), "baseline 0xFE97 closes LoadingGate");

    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(loadedMarksMap().containsKey(session), "baseline 0x9033 records LOADED_MARKS");
    check(consecutiveFailures(handler, session) == 0, "baseline 0x9033 has zero route failures");
    List<Integer> delayedOps = awaitScheduledOpcodes(channel, 80L);
    check(delayedOps.contains(OP_ALL_LOAD_END), "baseline 0x9033 schedules 0x15F7 AllLoadEnd");

    // Duplicate 0x9033 for the same sector generation must be deduplicated.
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    List<Integer> dupOps = awaitScheduledOpcodes(channel, 80L);
    check(!dupOps.contains(OP_ALL_LOAD_END), "baseline duplicate 0x9033 does not re-emit 0x15F7");

    // Cross-stage to village and confirm normal trade advance is allowed after load completes.
    var dest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    List<Integer> villageOps =
        invokeCrossStage(handler, session, channel, "StageA", "Sector01", "WarpGate01", dest);
    check(villageOps.contains(OP_JOIN_VILLAGE), "baseline cross-stage to village emits 0xA425");
    check(isEntryInProgress(session), "baseline cross-stage retains ENTRY_IN_PROGRESS");

    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(!isEntryInProgress(session), "baseline village load clears ENTRY_IN_PROGRESS");
    check(!session.gate().isOpen(), "baseline village load closes LoadingGate");
    check(consecutiveFailures(handler, session) == 0, "baseline village 0x9033 has zero route failures");

    session.combatPlayerHp(-1.0);
    drainOpcodes(channel);
    invokeTradeBegin(handler, session);
    List<Integer> tradeOps = drainOpcodes(channel);
    check(!tradeOps.isEmpty(), "baseline village trade 0xFDC8 allowed after load completes");
  }

  private static void testStageLoadRequestMidFlightExceptionDungeon(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "fe97-dungeon-ex");
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);

    List<Integer> midOps =
        dispatch(handler, session, channel, startStagePacket("StageA", 1, false, false));
    check(midOps.contains(OP_START_STAGE), "dungeon 0xD20F succeeds before injected 0xFE97 fault");
    check(isEntryInProgress(session), "dungeon 0xD20F holds ENTRY_IN_PROGRESS");

    // Inject runtime exception inside flushPendingSector (L90) before nextLoadRound().
    session.pendingSectorTail(new int[] {1, 1, 1, 1, 1, 0});
    session.pendingSpawnBodies(throwingSpawnList("injected 0xFE97 dungeon flush failure"));

    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(!isEntryInProgress(session), "0xFE97 mid-flight exception clears ENTRY_IN_PROGRESS");
    check(session.loadRound() == 0, "0xFE97 failure before nextLoadRound keeps loadRound == 0");
    check(!session.isRevoked(), "single 0xFE97 failure does not revoke session");
    check(consecutiveFailures(handler, session) == 1, "single 0xFE97 failure increments counter to 1");

    // Verify subsequent 0xD20F is NOT rejected with BLOCK_STAGE / stage entry already in progress.
    List<Integer> retryEnterOps =
        dispatch(handler, session, channel, startStagePacket("StageB", 1, false, false));
    check(
        retryEnterOps.contains(OP_START_STAGE),
        "subsequent 0xD20F succeeds after 0xFE97 failure: " + retryEnterOps);
    check(
        !retryEnterOps.contains(StageLicenseCodec.FAILED),
        "subsequent 0xD20F not rejected with StageLicenseCodec.FAILED");
    check("StageB".equals(session.currentStage()), "session transitioned cleanly to StageB");

    // Clean up lock by completing normal load.
    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(!isEntryInProgress(session), "subsequent normal 0xFE97 clears ENTRY_IN_PROGRESS");
  }

  private static void testStageLoadRequestMidFlightExceptionVillage(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "fe97-village-ex");
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-village-fe97-fault");

    var dest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    List<Integer> crossOps =
        invokeCrossStage(handler, session, channel, "StageA", "Sector01", "WarpGate01", dest);
    check(crossOps.contains(OP_JOIN_VILLAGE), "cross-stage to village emits 0xA425");
    check(isEntryInProgress(session), "cross-stage to village holds ENTRY_IN_PROGRESS");

    // Inject runtime exception inside flushPendingSector (L90) during village 0xFE97.
    session.pendingSectorTail(new int[] {1, 1, 1, 1, 1, 0});
    session.pendingSpawnBodies(throwingSpawnList("injected 0xFE97 village flush failure"));

    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(!isEntryInProgress(session), "village 0xFE97 mid-flight exception clears ENTRY_IN_PROGRESS");
    check(!session.gate().isOpen(), "village 0xFE97 closed LoadingGate before flush fault");
    check(!session.isRevoked(), "single village 0xFE97 failure does not revoke session");

    // Trade advance must NOT be blocked by entry-in-progress.
    session.combatPlayerHp(-1.0);
    drainOpcodes(channel);
    invokeTradeBegin(handler, session);
    List<Integer> tradeOps = drainOpcodes(channel);
    check(
        !tradeOps.isEmpty(),
        "village trade 0xFDC8 not blocked by entry-in-progress after 0xFE97 fault: " + tradeOps);
  }

  private static void testStageLoadedMidFlightExceptionAllowsRetryAndThenDedups(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "9033-dungeon-ex");
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);

    dispatch(handler, session, channel, startStagePacket("StageA", 1, false, false));
    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(session.loadRound() == 1, "precondition: loadRound == 1 before 0x9033");
    check(!loadedMarksMap().containsKey(session), "precondition: LOADED_MARKS empty before 0x9033");

    // Inject failure during onStageLoaded L266-L292 by temporarily nulling handler.questSync.
    // Also re-arm ENTRY_IN_PROGRESS to verify onStageLoaded finally clears it on exception.
    entryInProgressSet().add(session);
    Object originalQuestSync = readField(GameHandler.class, handler, "questSync");
    setField(GameHandler.class, handler, "questSync", null);
    try {
      dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    } finally {
      setField(GameHandler.class, handler, "questSync", originalQuestSync);
    }

    check(
        !loadedMarksMap().containsKey(session),
        "0x9033 exception in L266-L292 must NOT pollute LOADED_MARKS");
    check(!isEntryInProgress(session), "0x9033 exception clears ENTRY_IN_PROGRESS in finally");
    check(!session.isRevoked(), "single 0x9033 exception does not revoke session");
    check(!session.round1TailSent(), "failed 0x9033 did not mark round1TailSent");

    // Retry 0x9033 for the same sector generation after fault resolves.
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(
        loadedMarksMap().containsKey(session),
        "retried 0x9033 succeeds and records LOADED_MARKS");
    check(session.round1TailSent(), "retried 0x9033 executes completeDungeonLoad");
    List<Integer> retryDelayedOps = awaitScheduledOpcodes(channel, 80L);
    check(
        retryDelayedOps.contains(OP_ALL_LOAD_END),
        "retried 0x9033 schedules and emits 0x15F7 AllLoadEnd: " + retryDelayedOps);

    // Subsequent duplicate 0x9033 must still be deduplicated.
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    List<Integer> dupDelayedOps = awaitScheduledOpcodes(channel, 80L);
    check(
        !dupDelayedOps.contains(OP_ALL_LOAD_END),
        "duplicate 0x9033 after successful retry is ignored without re-emitting 0x15F7");
  }

  private static void testStageLoadedPostCompleteExceptionKeepsLoadedMark(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "9033-post-complete-ex");
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);

    dispatch(handler, session, channel, startStagePacket("StageA", 1, false, false));
    dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(session.loadRound() == 1, "post-complete precondition: loadRound == 1");

    // Drop AdditionalNpcPopInfosType so completeDungeonLoad succeeds, recordDungeonLoadMark runs,
    // and questSync.restore (L295) throws IllegalStateException afterwards.
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("DROP TABLE AdditionalNpcPopInfosType");
    }
    try {
      entryInProgressSet().add(session);
      dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
      check(
          loadedMarksMap().containsKey(session),
          "post-completeDungeonLoad exception in questSync.restore still keeps LOADED_MARKS");
      check(
          !isEntryInProgress(session),
          "post-completeDungeonLoad exception clears ENTRY_IN_PROGRESS in finally");
      List<Integer> firstDelayedOps = awaitScheduledOpcodes(channel, 80L);
      check(
          firstDelayedOps.contains(OP_ALL_LOAD_END),
          "completeDungeonLoad already scheduled 0x15F7 before questSync.restore threw");
    } finally {
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute(
            "CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      }
    }

    // Duplicate 0x9033 after completeDungeonLoad must NOT re-emit 0x15F7.
    dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    List<Integer> dupDelayedOps = awaitScheduledOpcodes(channel, 80L);
    check(
        !dupDelayedOps.contains(OP_ALL_LOAD_END),
        "duplicate 0x9033 after post-completeDungeonLoad exception is deduplicated");
  }

  private static void testStageLoadedVillageMidFlightExceptionClearsLock(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L, "9033-village-ex");
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-village-9033-fault");

    var dest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    invokeCrossStage(handler, session, channel, "StageA", "Sector01", "WarpGate01", dest);
    check(isEntryInProgress(session), "precondition: village cross-stage holds ENTRY_IN_PROGRESS");

    Object originalQuestSync = readField(GameHandler.class, handler, "questSync");
    setField(GameHandler.class, handler, "questSync", null);
    try {
      dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    } finally {
      setField(GameHandler.class, handler, "questSync", originalQuestSync);
    }

    check(!isEntryInProgress(session), "village 0x9033 mid-flight exception clears ENTRY_IN_PROGRESS");
    check(!session.isRevoked(), "single village 0x9033 exception does not revoke session");
  }

  private static void testGameHandlerRouteFailureFallbackCleanup(
      GameHandler handler, GameContext ctx) throws Exception {
    // 1. Pre-router failure on stage.load clears ENTRY_IN_PROGRESS without revoking on 1 failure.
    EmbeddedChannel chLoad = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, chLoad, 1L, "fallback-stage-load");
      entryInProgressSet().add(session);
      Target<GameHandler> failingLoad =
          new Target<>(
              "stage.load",
              Preparation.IMMEDIATE,
              (h, s, p) -> {
                throw new IllegalStateException("pre-router stage.load failure");
              },
              true,
              true);
      boolean ok =
          invokeDispatchTarget(
              handler, session, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]), failingLoad, false);
      check(!ok, "failing stage.load target returns false");
      check(!isEntryInProgress(session), "handleRouteFailure clears ENTRY_IN_PROGRESS for stage.load");
      check(!session.isRevoked(), "single stage.load failure does not trip circuit breaker");
    } finally {
      chLoad.finishAndReleaseAll();
    }

    // 2. Pre-router failure on stage.loaded clears ENTRY_IN_PROGRESS without revoking on 1 failure.
    EmbeddedChannel chLoaded = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, chLoaded, 1L, "fallback-stage-loaded");
      entryInProgressSet().add(session);
      Target<GameHandler> failingLoaded =
          new Target<>(
              "stage.loaded",
              Preparation.IMMEDIATE,
              (h, s, p) -> {
                throw new IllegalStateException("pre-router stage.loaded failure");
              },
              true,
              true);
      boolean ok =
          invokeDispatchTarget(
              handler, session, new Packet(OP_ACTORS_LOADED, new byte[0]), failingLoaded, false);
      check(!ok, "failing stage.loaded target returns false");
      check(
          !isEntryInProgress(session),
          "handleRouteFailure clears ENTRY_IN_PROGRESS for stage.loaded");
      check(!session.isRevoked(), "single stage.loaded failure does not trip circuit breaker");
    } finally {
      chLoaded.finishAndReleaseAll();
    }

    // 3. Non-load route failure preserves ENTRY_IN_PROGRESS until circuit breaker revokes session.
    EmbeddedChannel chBreaker = new EmbeddedChannel();
    try {
      Session session = newSelectedSession(ctx, chBreaker, 1L, "fallback-circuit-breaker");
      entryInProgressSet().add(session);
      Target<GameHandler> failingOther =
          new Target<>(
              "misc.test",
              Preparation.IMMEDIATE,
              (h, s, p) -> {
                throw new IllegalStateException("non-load route failure");
              },
              true,
              true);
      Packet dummyPacket = new Packet(0x1234, new byte[0]);
      for (int i = 1; i <= 4; i++) {
        invokeDispatchTarget(handler, session, dummyPacket, failingOther, false);
        check(!session.isRevoked(), "non-load failure #" + i + " does not revoke session");
        check(
            isEntryInProgress(session),
            "non-load failure #" + i + " does not prematurely clear ENTRY_IN_PROGRESS");
      }
      invokeDispatchTarget(handler, session, dummyPacket, failingOther, false);
      check(session.isRevoked(), "5th consecutive route failure trips circuit breaker");
      check(
          !isEntryInProgress(session),
          "handleRouteFailure clears ENTRY_IN_PROGRESS when circuit breaker revokes session");
    } finally {
      chBreaker.finishAndReleaseAll();
    }
  }

  private static List<byte[]> throwingSpawnList(String message) {
    return new AbstractList<>() {
      @Override
      public byte[] get(int index) {
        throw new IllegalStateException(message);
      }

      @Override
      public int size() {
        return 1;
      }

      @Override
      public Iterator<byte[]> iterator() {
        throw new IllegalStateException(message);
      }
    };
  }

  private static boolean invokeDispatchTarget(
      GameHandler handler,
      Session session,
      Packet packet,
      Target<GameHandler> target,
      boolean solo)
      throws Exception {
    Method m =
        GameHandler.class.getDeclaredMethod(
            "dispatchTarget", Session.class, Packet.class, Target.class, boolean.class);
    m.setAccessible(true);
    return (boolean) m.invoke(handler, session, packet, target, solo);
  }

  private static int consecutiveFailures(GameHandler handler, Session session) throws Exception {
    Method m = GameHandler.class.getDeclaredMethod("consecutiveRouteFailures", Session.class);
    m.setAccessible(true);
    return (int) m.invoke(handler, session);
  }

  private static void invokeTradeBegin(GameHandler handler, Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.FeatureCommandRouter");
    Method m =
        router.getDeclaredMethod("binaryRequest", GameHandler.class, Session.class, Packet.class);
    m.setAccessible(true);
    m.invoke(null, handler, session, new Packet(P12SocialService.OP_TRADE_BEGIN, new byte[0]));
  }

  private static boolean isEntryInProgress(Session session) throws Exception {
    return entryInProgressSet().contains(session);
  }

  @SuppressWarnings("unchecked")
  private static Set<Session> entryInProgressSet() throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Field f = router.getDeclaredField("ENTRY_IN_PROGRESS");
    f.setAccessible(true);
    return (Set<Session>) f.get(null);
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, ?> loadedMarksMap() throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLoadRouter");
    Field f = router.getDeclaredField("LOADED_MARKS");
    f.setAccessible(true);
    return (Map<Session, ?>) f.get(null);
  }

  private static Object readField(Class<?> type, Object target, String fieldName) throws Exception {
    Field f = type.getDeclaredField(fieldName);
    f.setAccessible(true);
    return f.get(target);
  }

  private static void setField(Class<?> type, Object target, String fieldName, Object value)
      throws Exception {
    Field f = type.getDeclaredField(fieldName);
    f.setAccessible(true);
    f.set(target, value);
  }

  private static List<Integer> invokeCrossStage(
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      String fromStage,
      String fromSector,
      String fromGate,
      StageInfoDao.Destination dest)
      throws Exception {
    Class<?> crossStage = Class.forName("org.jfzr.handler.CrossStageTransfer");
    Method useLink =
        crossStage.getDeclaredMethod(
            "useCrossStageLink",
            GameHandler.class,
            Session.class,
            String.class,
            String.class,
            String.class,
            StageInfoDao.Destination.class);
    useLink.setAccessible(true);
    Throwable[] thrown = new Throwable[1];
    channel
        .eventLoop()
        .execute(
            () -> {
              try {
                useLink.invoke(null, handler, session, fromStage, fromSector, fromGate, dest);
              } catch (Throwable ex) {
                thrown[0] = ex;
              }
            });
    channel.runPendingTasks();
    if (thrown[0] != null) {
      throw new RuntimeException("useCrossStageLink failed", thrown[0]);
    }
    return drainOpcodes(channel);
  }

  private static List<Integer> dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    return drainOpcodes(channel);
  }

  private static List<Integer> awaitScheduledOpcodes(EmbeddedChannel channel, long waitMs)
      throws InterruptedException {
    Thread.sleep(waitMs);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    return drainOpcodes(channel);
  }

  private static Packet startStagePacket(
      String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        OP_STAGE_ENTER_MID,
        new PacketWriter()
            .u32(Integer.toUnsignedLong(ItemHash.of(stageId)))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static Session newSelectedSession(
      GameContext ctx, EmbeddedChannel channel, long charId, String tag) {
    Session session = new Session("l138-" + tag + "-" + charId, channel, Stage.GAME);
    session.account("l138User");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT, Scale TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, Condition_DestroyedNpcId TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute(
          "INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('object_type','0'),('collision_group','12906'),('team','PLAYER'),('scale_x','1'),('scale_y','1'),('scale_z','1'),('direction_x','0'),('direction_y','0'),('direction_z','1')");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");

      s.execute(
          "INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute(
          "INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','','(1,1,1)')");
      s.execute(
          "INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute(
          "INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
      s.execute(
          "INSERT OR IGNORE INTO StageInfo VALUES(3,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      for (int i = 1; i <= 3; i++) {
        s.execute(
            "INSERT OR IGNORE INTO Sector VALUES("
                + i
                + ",'StageInfo','"
                + i
                + "','0','Sector01','(0,0,0)','sector_"
                + i
                + "','false')");
      }
      s.execute(
          "INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','3','0','WarpGate01','(3,4)','(0,0,1)','','','')");
      for (int i = 1; i <= 2; i++) {
        s.execute(
            "INSERT OR IGNORE INTO PopInfo VALUES("
                + i
                + ",'Sector','"
                + i
                + "','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
      }
      s.execute(
          "INSERT OR IGNORE INTO stage_difficulty_rule VALUES('StageA','NORMAL'),('StageB','NORMAL')");
      s.execute(
          "INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'l138User','x',0)");
      s.execute(
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroL138',1,5,0,100)");
      s.execute(
          "INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
      s.execute(
          "INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
      s.execute(
          "INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1",
        23333,
        23332,
        23331,
        dbPath.toString(),
        resourceRoot,
        ServerConfig.FrameMode.FRAMED,
        4096,
        "TestWorld",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula");
    for (String name : List.of("PlayerStatus.lua", "UpdateStatus.lua")) {
      Path src = repoFormulaDir.resolve(name);
      if (Files.exists(src)) {
        Files.copy(src, formulaDir.resolve(name));
      }
    }
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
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
