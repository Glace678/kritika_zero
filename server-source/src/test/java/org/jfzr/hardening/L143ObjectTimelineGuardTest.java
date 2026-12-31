/* 【模块职责】验证 StageObjectTimeline 到期终态清理与调度异常回滚，防止扇区软锁及伪造脚本见证。
 * 【上游入口与下游输出】直接构建会话、房间战斗状态与脚本时间线，覆盖成功退役、失败退役与事件循环拒绝调度。
 * 【线程模型与不变量】使用 EmbeddedChannel 同步事件循环，不依赖外部数据库或线上资产；断言零脏条目与状态一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅验证时间线契约，不得放宽 scripted 防伪造或回滚断言。
 */

package org.jfzr.hardening;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;

public final class L143ObjectTimelineGuardTest {
  private static final String STAGE_ID = "L143TimelineStage";
  private static final String SECTOR_ID = "Sector01";
  private static final String RUN_ID = "l143-run";
  private static final int PLAYER_SERIAL = 1000;
  private static final long SHORT_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l143-timeline-");
    var db = new Database(tempDir.resolve("guard.db").toString());
    try {
      testExpireRetirementSuccess(db);
      testExpireRetirementFailureWhenDestroyed(db);
      testExpireRetirementFailureWhenMissingFromRoster();
      testScheduleRejectedExecutionRollback();
      testExpireRescheduleRejectedExecutionRollback();
      testLoadedPartialFailureRollback();
      System.out.println("L143_OBJECT_TIMELINE_GUARD_TEST PASS cases=6");
    } finally {
      Files.deleteIfExists(tempDir.resolve("guard.db"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void testExpireRetirementSuccess(Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      String npc = "ScriptedGateSuccess";
      int serial = 2001;
      var changedCount = new AtomicInteger();
      var session = createSession(channel);
      bindRosterActor(db, session, serial, npc);
      var catalog = createCatalog(Map.of(npc, new StageActionCatalog.Program(
          npc, "SelfDestroy", "Action/Test.xml", List.of(1L), SHORT_NANOS)));
      var timeline = createTimeline(session, catalog, () -> true, changedCount::incrementAndGet);
      attachTimeline(session.stageRoom().waves(), timeline);

      invokeEmitted(timeline, serial, npc, "SelfDestroy");
      var fronts = List.of(createFront(npc));
      require(invokeWaiting(timeline, fronts), "退役前应处于等待状态");
      require(changedCount.get() == 1, "emitted 应触发一次刷新");

      Thread.sleep(20);
      channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      require(mapField(timeline, "timers").isEmpty(), "退役成功后 timers 必须清空");
      require(mapField(timeline, "pending").isEmpty(), "退役成功后 pending 必须清空");
      require(invokeScripted(timeline).contains(npc), "退役成功后 scripted 必须记录该 NPC");
      require(!invokeWaiting(timeline, fronts), "退役成功后 waiting 必须解除阻塞");
      require(changedCount.get() == 2, "退役成功后必须触发 changed.run()");
      require(session.questNpcId(serial) == null, "退役成功后会话对象映射必须解除");
      require(!session.stageRoom().combat().monsterSerials().containsKey(serial), "退役成功后花名册必须移除");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testExpireRetirementFailureWhenDestroyed(Database db) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      String npc = "ScriptedGateDestroyed";
      int serial = 2002;
      var changedCount = new AtomicInteger();
      var session = createSession(channel);
      bindRosterActor(db, session, serial, npc);
      var catalog = createCatalog(Map.of(npc, new StageActionCatalog.Program(
          npc, "SelfDestroy", "Action/Test.xml", List.of(2L), SHORT_NANOS)));
      var timeline = createTimeline(session, catalog, () -> true, changedCount::incrementAndGet);
      attachTimeline(session.stageRoom().waves(), timeline);

      invokeEmitted(timeline, serial, npc, "SelfDestroy");
      var fronts = List.of(createFront(npc));
      require(invokeWaiting(timeline, fronts), "到期前应处于等待状态");

      session.stageRoom().combat().markDestroyed(new int[] {serial});
      Thread.sleep(20);
      channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      require(mapField(timeline, "timers").isEmpty(), "退役返回 false 后 timers 必须清空");
      require(mapField(timeline, "pending").isEmpty(), "退役返回 false 后 pending 必须清空");
      require(!invokeScripted(timeline).contains(npc), "退役失败严禁伪造 scripted 见证");
      require(!invokeWaiting(timeline, fronts), "退役失败清理后 waiting 必须解除阻塞");
      require(changedCount.get() == 2, "退役失败分支也必须执行 changed.run()");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testExpireRetirementFailureWhenMissingFromRoster() throws Exception {
    var channel = new EmbeddedChannel();
    try {
      String npc = "ScriptedGateMissing";
      int serial = 2003;
      var changedCount = new AtomicInteger();
      var session = createSession(channel);
      session.questNpc(serial, npc);
      var catalog = createCatalog(Map.of(npc, new StageActionCatalog.Program(
          npc, "SelfDestroy", "Action/Test.xml", List.of(3L), SHORT_NANOS)));
      var timeline = createTimeline(session, catalog, () -> true, changedCount::incrementAndGet);
      attachTimeline(session.stageRoom().waves(), timeline);

      invokeEmitted(timeline, serial, npc, "SelfDestroy");
      var fronts = List.of(createFront(npc));
      require(invokeWaiting(timeline, fronts), "到期前应处于等待状态");

      Thread.sleep(20);
      channel.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();

      require(mapField(timeline, "timers").isEmpty(), "花名册缺失导致退役失败时 timers 必须清空");
      require(mapField(timeline, "pending").isEmpty(), "花名册缺失导致退役失败时 pending 必须清空");
      require(invokeScripted(timeline).isEmpty(), "花名册缺失导致退役失败时严禁写入 scripted");
      require(!invokeWaiting(timeline, fronts), "花名册缺失清理后 waiting 必须返回 false");
      require(changedCount.get() == 2, "花名册缺失退役失败分支也必须执行 changed.run()");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testScheduleRejectedExecutionRollback() throws Exception {
    var baseChannel = new EmbeddedChannel();
    try {
      var rejectAll = new AtomicBoolean(true);
      Channel proxyChannel = rejectingChannel(baseChannel, callIndex -> rejectAll.get(), new AtomicReference<>());
      String npc = "ScriptedGateReject";
      int serial = 2004;
      var changedCount = new AtomicInteger();
      var session = createSession(proxyChannel);
      session.questNpc(serial, npc);
      var catalog = createCatalog(Map.of(npc, new StageActionCatalog.Program(
          npc, "SelfDestroy", "Action/Test.xml", List.of(4L), SHORT_NANOS)));
      var timeline = createTimeline(session, catalog, () -> true, changedCount::incrementAndGet);
      attachTimeline(session.stageRoom().waves(), timeline);

      boolean rejected = false;
      try {
        invokeEmitted(timeline, serial, npc, "SelfDestroy");
      } catch (RejectedExecutionException expected) {
        rejected = true;
      }
      require(rejected, "事件循环拒绝调度时必须向上传播 RejectedExecutionException");
      require(mapField(timeline, "timers").isEmpty(), "调度异常后 timers 不得残留脏条目");
      require(mapField(timeline, "pending").isEmpty(), "调度异常后 pending 不得残留脏条目");
      require(!invokeWaiting(timeline, List.of(createFront(npc))), "调度异常回滚后 waiting 必须为 false");
      require(changedCount.get() == 0, "调度失败时不应触发 changed.run()");
    } finally {
      baseChannel.finishAndReleaseAll();
    }
  }

  private static void testExpireRescheduleRejectedExecutionRollback() throws Exception {
    var baseChannel = new EmbeddedChannel();
    try {
      var rejectSecond = new AtomicBoolean(true);
      var firstFuture = new AtomicReference<ScheduledFuture<?>>();
      Channel proxyChannel = rejectingChannel(
          baseChannel, callIndex -> rejectSecond.get() && callIndex == 2, firstFuture);
      String npc = "ScriptedGateRescheduleReject";
      int serial = 2007;
      var session = createSession(proxyChannel);
      session.questNpc(serial, npc);
      long longNanos = TimeUnit.SECONDS.toNanos(10);
      var catalog = createCatalog(Map.of(npc, new StageActionCatalog.Program(
          npc, "SelfDestroy", "Action/Test.xml", List.of(7L), longNanos)));
      var timeline = createTimeline(session, catalog, () -> true, () -> {});
      attachTimeline(session.stageRoom().waves(), timeline);

      invokeEmitted(timeline, serial, npc, "SelfDestroy");
      baseChannel.advanceTimeBy(10, TimeUnit.SECONDS);
      baseChannel.runScheduledPendingTasks();

      boolean rejected = false;
      try {
        firstFuture.get().get(1, TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException wrapped) {
        rejected = wrapped.getCause() instanceof RejectedExecutionException;
      }
      require(rejected, "expire() 重调度被拒绝时定时任务必须以 RejectedExecutionException 失败");
      require(mapField(timeline, "timers").isEmpty(), "重调度异常后 timers 不得残留脏条目");
      require(mapField(timeline, "pending").isEmpty(), "重调度异常后 pending 不得残留脏条目");
      require(!invokeWaiting(timeline, List.of(createFront(npc))), "重调度异常回滚后 waiting 必须为 false");
    } finally {
      baseChannel.finishAndReleaseAll();
    }
  }

  private static void testLoadedPartialFailureRollback() throws Exception {
    var baseChannel = new EmbeddedChannel();
    try {
      var rejectSecond = new AtomicBoolean(true);
      var firstFuture = new AtomicReference<ScheduledFuture<?>>();
      Channel proxyChannel = rejectingChannel(
          baseChannel, callIndex -> rejectSecond.get() && callIndex == 2, firstFuture);
      String npcA = "ScriptedInitA";
      String npcB = "ScriptedInitB";
      int serialA = 2005;
      int serialB = 2006;
      var changedCount = new AtomicInteger();
      var session = createSession(proxyChannel);
      session.questNpc(serialA, npcA);
      session.questNpc(serialB, npcB);
      var progA = new StageActionCatalog.Program(npcA, "SelfDestroy", "Action/Test.xml", List.of(5L), SHORT_NANOS);
      var progB = new StageActionCatalog.Program(npcB, "SelfDestroy", "Action/Test.xml", List.of(6L), SHORT_NANOS);
      var catalog = createCatalog(Map.of(npcA, progA, npcB, progB));
      var timeline = createTimeline(session, catalog, () -> true, changedCount::incrementAndGet);
      attachTimeline(session.stageRoom().waves(), timeline);

      Map<Object, Object> initial = mapField(timeline, "initial");
      initial.put(serialA, progA);
      initial.put(serialB, progB);

      boolean rejected = false;
      try {
        invokeLoaded(timeline);
      } catch (RejectedExecutionException expected) {
        rejected = true;
      }
      require(rejected, "loaded() 第二条调度失败必须抛出 RejectedExecutionException");
      require(!booleanField(timeline, "loaded"), "loaded() 失败后 loaded 标志必须保持 false");
      require(mapField(timeline, "timers").isEmpty(), "loaded() 失败后已武装的 timers 必须全部回滚");
      require(mapField(timeline, "pending").isEmpty(), "loaded() 失败后已武装的 pending 必须全部回滚");
      require(firstFuture.get() != null && firstFuture.get().isCancelled(), "loaded() 失败后首个定时器必须被取消");
      require(initial.size() == 2, "loaded() 失败后 initial 不得处于半清空状态");
      require(changedCount.get() == 0, "loaded() 失败时不应触发 changed.run()");

      rejectSecond.set(false);
      invokeLoaded(timeline);
      require(booleanField(timeline, "loaded"), "重试成功后 loaded 标志必须置为 true");
      require(initial.isEmpty(), "重试成功后 initial 必须清空");
      require(mapField(timeline, "timers").size() == 2, "重试成功后应武装全部两个定时器");
      require(mapField(timeline, "pending").size() == 2, "重试成功后应登记全部两个定时句柄");
      require(changedCount.get() == 1, "重试成功后应触发一次 changed.run()");
    } finally {
      baseChannel.finishAndReleaseAll();
    }
  }

  private static Session createSession(Channel channel) {
    var session = new Session("l143-guard", channel, Stage.GAME);
    session.currentStage(STAGE_ID);
    session.combatSector(SECTOR_ID);
    session.dungeonRunId(RUN_ID);
    session.dungeonDifficulty(1);
    session.playerSerial(PLAYER_SERIAL);
    session.villageEntry(false);
    return session;
  }

  private static void bindRosterActor(Database db, Session session, int serial, String npc) throws Exception {
    session.questNpc(serial, npc);
    StageCombatState combat = session.stageRoom().combat();
    var tablesCtor = org.jfzr.combat.FormulaTables.class.getDeclaredConstructor(
        Path.class, Map.class, Map.class, Map.class);
    tablesCtor.setAccessible(true);
    var tables = tablesCtor.newInstance(Path.of("."), Map.of(), Map.of(), Map.of());
    setField(combat, "formulas", new NpcCombatStatsResolver(db, tables, 1, "NORMAL"));
    setField(combat, "boundRun", RUN_ID);
    setField(combat, "boundStage", STAGE_ID);
    setField(combat, "boundDifficulty", 1);
    setField(combat, "playerSerial", PLAYER_SERIAL);
    Object roster = field(combat, "roster");
    @SuppressWarnings("unchecked")
    Map<Integer, String> namesBySerial = (Map<Integer, String>) field(roster, "namesBySerial");
    namesBySerial.put(serial, npc);
  }

  private static StageActionCatalog createCatalog(Map<String, StageActionCatalog.Program> byNpc) throws Exception {
    Class<?> keyClass = Class.forName("org.jfzr.world.stage.StageActionCatalog$Key");
    Constructor<?> keyCtor = keyClass.getDeclaredConstructor(String.class, String.class, String.class, String.class);
    keyCtor.setAccessible(true);
    var programs = new java.util.HashMap<Object, StageActionCatalog.Program>();
    for (var entry : byNpc.entrySet()) {
      var program = entry.getValue();
      Object key = keyCtor.newInstance(STAGE_ID, SECTOR_ID, program.npc(), program.action());
      programs.put(key, program);
    }
    Class<?> resultsClass = Class.forName("org.jfzr.world.stage.StageActionWitness$Results");
    Constructor<?> resultsCtor = resultsClass.getDeclaredConstructor(int.class, int.class, int.class);
    resultsCtor.setAccessible(true);
    Object witness = resultsCtor.newInstance(programs.size(), programs.size(), 0);
    Constructor<StageActionCatalog> catalogCtor = StageActionCatalog.class.getDeclaredConstructor(
        Map.class, resultsClass);
    catalogCtor.setAccessible(true);
    return catalogCtor.newInstance(programs, witness);
  }

  private static Object createTimeline(
      Session session, StageActionCatalog catalog, BooleanSupplier current, Runnable changed) throws Exception {
    Class<?> timelineClass = Class.forName("org.jfzr.world.stage.StageObjectTimeline");
    Constructor<?> ctor = timelineClass.getDeclaredConstructor(
        Session.class, StageActionCatalog.class, BooleanSupplier.class, Runnable.class);
    ctor.setAccessible(true);
    return ctor.newInstance(session, catalog, current, changed);
  }

  private static void attachTimeline(StageWaveRuntime waves, Object timeline) throws Exception {
    setField(waves, "objects", timeline);
  }

  private static Object createFront(String destroyedNpc) throws Exception {
    var condition = new StageGraph.Condition(
        0L, 0L, 0, "", destroyedNpc, "", "", 0, Set.of(), false, false);
    Class<?> frontClass = Class.forName("org.jfzr.world.stage.StageWaveEngine$Front");
    Constructor<?> ctor = frontClass.getDeclaredConstructor(StageGraph.Condition.class, Map.class);
    ctor.setAccessible(true);
    return ctor.newInstance(condition, Map.of());
  }

  private static void invokeEmitted(Object timeline, int serial, String npc, String action) throws Exception {
    invokeUnchecked(timeline, "emitted", new Class<?>[] {int.class, String.class, String.class},
        serial, npc, action);
  }

  private static void invokeLoaded(Object timeline) throws Exception {
    invokeUnchecked(timeline, "loaded", new Class<?>[] {});
  }

  private static boolean invokeWaiting(Object timeline, List<?> fronts) throws Exception {
    return (boolean) invokeUnchecked(timeline, "waiting", new Class<?>[] {List.class}, fronts);
  }

  @SuppressWarnings("unchecked")
  private static Set<String> invokeScripted(Object timeline) throws Exception {
    return (Set<String>) invokeUnchecked(timeline, "scripted", new Class<?>[] {});
  }

  private static Object invokeUnchecked(Object target, String name, Class<?>[] types, Object... args)
      throws Exception {
    Method method = target.getClass().getDeclaredMethod(name, types);
    method.setAccessible(true);
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (wrapped.getCause() instanceof Error error) {
        throw error;
      }
      throw wrapped;
    }
  }

  private static Channel rejectingChannel(
      EmbeddedChannel delegate,
      java.util.function.IntPredicate shouldReject,
      AtomicReference<ScheduledFuture<?>> firstScheduled) {
    var scheduleCalls = new AtomicInteger();
    EventLoop baseLoop = delegate.eventLoop();
    EventLoop proxyLoop = (EventLoop) Proxy.newProxyInstance(
        EventLoop.class.getClassLoader(),
        new Class<?>[] {EventLoop.class},
        (proxy, method, args) -> {
          if ("schedule".equals(method.getName())) {
            int call = scheduleCalls.incrementAndGet();
            if (shouldReject.test(call)) {
              throw new RejectedExecutionException("event loop rejected schedule #" + call);
            }
            Object future = method.invoke(baseLoop, args);
            if (call == 1 && future instanceof ScheduledFuture<?> scheduled) {
              firstScheduled.set(scheduled);
            }
            return future;
          }
          return method.invoke(baseLoop, args);
        });
    return (Channel) Proxy.newProxyInstance(
        Channel.class.getClassLoader(),
        new Class<?>[] {Channel.class},
        (proxy, method, args) -> "eventLoop".equals(method.getName())
            ? proxyLoop
            : method.invoke(delegate, args));
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, Object> mapField(Object target, String name) throws Exception {
    return (Map<Object, Object>) field(target, name);
  }

  private static boolean booleanField(Object target, String name) throws Exception {
    return (boolean) field(target, name);
  }

  private static Object field(Object target, String name) throws Exception {
    Field declared = target.getClass().getDeclaredField(name);
    declared.setAccessible(true);
    return declared.get(target);
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field declared = target.getClass().getDeclaredField(name);
    declared.setAccessible(true);
    declared.set(target, value);
  }
}
