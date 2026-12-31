// 【模块职责】回归验证 Phase C2 怪物分级 AI、Buff 周期调度、默认伤害校验、29 条上行与条件 S2C。
// 【上游入口与下游输出】直接调用 MonsterAiScheduler、BuffTickScheduler、StageCombatState 与 P12CombatReports。
// 【线程模型与不变量】启用与关闭守护线程池后校验无线程泄漏；使用独立内存状态，不读写正式库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增战斗规则或协议变更后须重跑本测试并保持全部断言通过。
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.data.Database;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

public final class PhaseCCombatAiRegression {
  private static int assertions;

  private static void check(boolean ok, String label) {
    assertions++;
    if (!ok) {
      throw new AssertionError("PhaseC check failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--prior-room-budget".equals(args[0])) {
      verifyRoomAttackBudget(true);
      return;
    }
    if (args.length == 1 && "--ordinary-clock".equals(args[0])) {
      AiRoomDrainRegression.preservesLatestObservation();
      AiRoomDrainRegression.wallClockEventsDoNotFreezeMonotonicTicks();
      AiRoomDrainRegression.forwardSkewExternalEventsDoNotFreezeManualTicks();
      AiRoomDrainRegression.scheduledTicksAlignToMonotonicHighWaterMark();
      AiRoomDrainRegression.rollbackEventTimestampsPreserveHoldAndCounterWindows();
      System.out.println("PASS ordinary AI monotonic clock and rollback guards");
      return;
    }
    if (args.length == 1 && "--ordinary-terminal-room".equals(args[0])) {
      AiRoomDrainRegression.terminalActorsDoNotPoll();
      return;
    }
    verifyRoomAttackBudget(false);
    verifyTieredMonsterAi();
    verifyEmptyOwnerActivation();
    AiRoomDrainRegression.verify();
    verifyMonsterAiSchedulerLifecycle();
    verifyOrderedEvents(false);
    verifyOrderedEvents(true);
    verifyUnavailableObserver();
    verifyBoundaryAndOutboxRecovery();
    verifyAttackHitWindowSignals();
    verifyRetiredRoomSnapshotAndClockAlignment();
    verifyDamagedPursuitAndHomeLeash();
    if (args.length == 1 && "--ordinary-ai".equals(args[0])) {
      System.out.println("PASS ordinary tiered AI, lifecycle and event order: " + assertions);
      return;
    }
    verifyBuffTickScheduler();
    verifyCombatModifiersHardening();
    verifyDefaultDamageCheckAndAntiTamper();
    verifyAll29StatusBuffActionUplinks();
    verifyLiveConditionalS2cEncoding();
    verifyCombatEdgeAndTowerWeightGuards();
    System.out.println("{\"status\":\"PASS\",\"assertions\":" + assertions + "}");
  }

  private static void verifyRoomAttackBudget(boolean prior) {
    var reached = new java.util.HashSet<Integer>();
    var wasAlive = new MonsterAiBrain(801, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0);
    wasAlive.setHp(Double.NaN, 1000, 10);
    boolean badSampleKilled = wasAlive.isDead();
    var terminal = new MonsterAiBrain(802, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0);
    terminal.applyDamage(1000, 11);
    terminal.setHp(450, 1000, 12);
    boolean deadStayedDead = terminal.isDead() && terminal.hp() == 0;
    int peak = 0, telegraphs = 0;
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(3, 80, 0, true), null, null)) {
      for (int index = 0; index < 12; index++) {
        var tier = MonsterAiBrain.Tier.values()[index % 3];
        room.register(new MonsterAiBrain(900 + index, tier, 0, 0, 1000, 0));
      }
      for (int step = 1; step <= 900; step++) {
        telegraphs += countWindups(room.tickOnce(step * 100L), reached);
        peak = Math.max(peak, attackingActors(room));
      }
    }
    check(reached.size() == 12 && telegraphs >= 50, "all twelve receive windows in a long encounter");
    check(peak == (prior ? 12 : 4), "simultaneous attack budget " + peak);
    check(badSampleKilled == prior && deadStayedDead != prior, "invalid HP and terminal state");
    System.out.println("AI_BUDGET actors=" + reached.size() + " windups=" + telegraphs
        + " peak=" + peak + " badHpKilled=" + badSampleKilled + " deadStayedDead=" + deadStayedDead);
  }

  private static int countWindups(List<MonsterAiBrain.AiEvent> events, java.util.Set<Integer> reached) {
    int count = 0;
    for (var event : events) {
      if (event.toState() == MonsterAiBrain.State.TELEGRAPH) {
        reached.add(event.serial());
        count++;
      }
    }
    return count;
  }

  private static int attackingActors(MonsterAiScheduler room) {
    int count = 0;
    for (var actor : room.allBrains()) {
      count += switch (actor.state()) {
        case TELEGRAPH, ATTACK, COMBO -> 1;
        default -> 0;
      };
    }
    return count;
  }

  private static void verifyTieredMonsterAi() {
    check(MonsterAiBrain.classifyTier("NORMAL", 10) == MonsterAiBrain.Tier.NORMAL, "tier NORMAL");
    check(MonsterAiBrain.classifyTier("ELITE", 20) == MonsterAiBrain.Tier.ELITE, "tier ELITE");
    check(MonsterAiBrain.classifyTier("NORMAL", 45) == MonsterAiBrain.Tier.ELITE, "high level ELITE");
    check(MonsterAiBrain.classifyTier("BOSS", 60) == MonsterAiBrain.Tier.BOSS, "tier BOSS");

    MonsterAiBrain normal = new MonsterAiBrain(101, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
    check(normal.tick(2000, 2000, 0, true).toState() == MonsterAiBrain.State.PATROL, "normal patrol");
    check(normal.tick(2100, 300, 0, true).toState() == MonsterAiBrain.State.AGGRO, "normal aggro");
    check(normal.tick(2400, 100, 0, true).toState() == MonsterAiBrain.State.APPROACH, "normal approach");
    check(normal.tick(2500, 100, 0, true).toState() == MonsterAiBrain.State.TELEGRAPH, "normal telegraph");
    check(normal.tick(3600, 100, 0, true) == null, "normal generous dodge window");
    check(normal.tick(3750, 100, 0, true).toState() == MonsterAiBrain.State.ATTACK, "normal attack");
    check(normal.tick(4000, 100, 0, true).toState() == MonsterAiBrain.State.RECOVER, "normal no combo");
    check(normal.applyDamage(500, 4100).toState() == MonsterAiBrain.State.DEAD, "normal dead");

    MonsterAiBrain elite = new MonsterAiBrain(102, MonsterAiBrain.Tier.ELITE, 0, 0, 1000, 0);
    elite.tick(100, 50, 0, true);
    elite.tick(400, 50, 0, true);
    double beforeSpace = elite.posX();
    MonsterAiBrain.AiEvent retreat = elite.tick(500, 50, 0, true);
    check(elite.posX() < beforeSpace && elite.dirX() > 0.99 && retreat != null && retreat.dirX() > 0.99,
        "elite smart spacing retreats while facing target");
    check(elite.state() == MonsterAiBrain.State.TELEGRAPH, "elite telegraph");
    elite.tick(1250, 100, 0, true);
    check(elite.state() == MonsterAiBrain.State.ATTACK, "elite attack");
    check(elite.tick(1500, 100, 0, true).toState() == MonsterAiBrain.State.COMBO, "elite combo chain");

    MonsterAiBrain boss = new MonsterAiBrain(103, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0);
    boss.tick(100, 180, 0, true);
    boss.tick(400, 180, 0, true);
    boss.tick(500, 180, 0, true);
    check(boss.isAoeTelegraph() && boss.isInterruptWindow(), "boss aoe telegraph + interrupt window");
    MonsterAiBrain.AiEvent inter = boss.tryInterrupt(700);
    check(inter != null && inter.toState() == MonsterAiBrain.State.RECOVER && boss.isCounterWindow(),
        "boss interrupt opens counter window");
    MonsterAiBrain.AiEvent enr2 = boss.applyDamage(1100, 800);
    check(enr2 != null && enr2.toState() == MonsterAiBrain.State.ENRAGE && boss.phase() == 2
        && !boss.isCounterWindow() && boss.comboStep() == 0, "boss phase 2 enrage");
    MonsterAiBrain.AiEvent afterEnr = boss.tick(1450, 180, 0, true);
    check(afterEnr != null && afterEnr.toState() == MonsterAiBrain.State.APPROACH
        && boss.currentSkillId().isEmpty() && boss.comboStep() == 0, "boss enrage exit clears state");
    MonsterAiBrain.AiEvent enr3 = boss.applyDamage(500, 1500);
    check(enr3 != null && enr3.toState() == MonsterAiBrain.State.ENRAGE && boss.phase() == 3,
        "boss phase 3 enrage");
  }

  private static void verifyEmptyOwnerActivation() throws Exception {
    var firstLiveTick = new java.util.concurrent.CountDownLatch(1);
    var knownThreads = aiWorkers();
    try (var scheduler = new MonsterAiScheduler(20, 1, () -> {
      firstLiveTick.countDown();
      return new MonsterAiScheduler.TargetSnapshot(7, 90, 0, true);
    }, null, null)) {
      scheduler.start();
      scheduler.start();
      check(scheduler.isRunning(), "empty scheduler still advertises enabled state");
      var extra = aiWorkers();
      extra.removeAll(knownThreads);
      System.out.println("Empty AI scheduler workers created: " + extra.size());
      check(extra.isEmpty(), "an empty AI room must not create a polling worker");
      scheduler.register(new MonsterAiBrain(742, MonsterAiBrain.Tier.ELITE, 0, 0, 300, 0));
      boolean active = firstLiveTick.await(3, java.util.concurrent.TimeUnit.SECONDS);
      check(active, "first real NPC must arm ordinary ticks");
      var live = aiWorkers();
      live.removeAll(knownThreads);
      check(live.size() == 1, "only one AI worker was armed for the first NPC");
      scheduler.stop();
      check(!scheduler.isRunning(), "stopped room disabled");
      for (Thread thread : Thread.getAllStackTraces().keySet()) {
        if (live.contains(thread.threadId())) {
          thread.join(3000);
        }
      }
      live.retainAll(aiWorkers());
      check(live.isEmpty(), "the previously armed ordinary worker must terminate");
    }
  }

  private static java.util.Set<Long> aiWorkers() {
    var live = new java.util.HashSet<Long>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("jfzr-monster-ai-")) {
        live.add(thread.threadId());
      }
    }
    return live;
  }

  private static void verifyMonsterAiSchedulerLifecycle() throws Exception {
    List<Packet> emitted = new ArrayList<>();
    AtomicReference<MonsterAiScheduler.TargetSnapshot> target =
        new AtomicReference<>(new MonsterAiScheduler.TargetSnapshot(1, 150, 0, true));
    int beforeThreads = Thread.activeCount();
    try (MonsterAiScheduler scheduler =
        new MonsterAiScheduler(50L, 1, target::get, null, emitted::add)) {
      MonsterAiBrain mob = new MonsterAiBrain(201, MonsterAiBrain.Tier.ELITE, 0, 0, 800, 0);
      scheduler.register(mob);
      List<MonsterAiBrain.AiEvent> events = scheduler.tickOnce(100);
      check(!events.isEmpty() && !emitted.isEmpty(), "scheduler emits 0x66DC on transition");
      Packet announced = emitted.get(0);
      check(announced.opcode() == P12ConditionalS2cCodec.OP_ACTION_SYNC, "scheduler packet opcode 0x66DC");
      var decoded = P12ConditionalS2cCodec.decodeActionSync(announced.opcode(), announced.body());
      check(decoded.serial() == 201 && Math.abs(decoded.clientAbsoluteTime() - 0.1F) < 0.001F,
          "scheduler 0x66DC round-trip serial and small timestamp");
      scheduler.start();
      check(scheduler.isRunning(), "scheduler running");
      Thread.sleep(80L);
    }
    Thread.sleep(30L);
    check(Thread.activeCount() <= beforeThreads + 1, "scheduler daemon threads cleaned up");
  }

  private static void verifyOrderedEvents(boolean concurrent) throws Exception {
    var release = new java.util.concurrent.CountDownLatch(1);
    var entered = new java.util.concurrent.CountDownLatch(1);
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
    List<String> wire = new java.util.concurrent.CopyOnWriteArrayList<>();
    List<Integer> ordinals = new java.util.concurrent.CopyOnWriteArrayList<>();
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(20, 80, 0, true),
        transition -> {
          events.add(transition.toState().name());
          if (events.size() != 1) {
            return;
          }
          entered.countDown();
          if (concurrent) {
            await(release);
            return;
          }
          schedulerRef.get().applyDamage(411, 1000, 1001);
        },
        packet -> {
          var decoded = P12ConditionalS2cCodec.decodeActionSync(packet.opcode(), packet.body());
          wire.add(decoded.params().get("AiState"));
          ordinals.add(decoded.actionSerial());
        })) {
      schedulerRef.set(scheduler);
      scheduler.register(new MonsterAiBrain(411, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
      if (concurrent) {
        completeConcurrentHit(scheduler, entered, release);
      } else {
        scheduler.tickOnce(1000);
      }
    }
    System.out.println("AI_ORDER concurrent=" + concurrent + " events=" + events + " wire=" + wire);
    check(events.size() == 2 && !"DEAD".equals(events.getFirst()) && "DEAD".equals(events.getLast()),
        "two real distinct transitions");
    check(wire.equals(events) && ordinals.equals(List.of(1, 2)), "wire snapshots follow event order");
  }

  private static void completeConcurrentHit(MonsterAiScheduler scheduler,
      java.util.concurrent.CountDownLatch entered,
      java.util.concurrent.CountDownLatch release) throws Exception {
    var tick = java.util.concurrent.CompletableFuture.runAsync(() -> scheduler.tickOnce(1000));
    try {
      await(entered);
      scheduler.applyDamage(411, 1000, 1001);
    } finally {
      release.countDown();
    }
    tick.get(4, java.util.concurrent.TimeUnit.SECONDS);
  }

  private static void verifyUnavailableObserver() {
    var observed = new java.util.concurrent.atomic.AtomicInteger();
    List<String> packets = new ArrayList<>();
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(20, 80, 0, true),
        event -> {
          if (observed.getAndIncrement() == 0) {
            throw new IllegalStateException("fixture observer temporarily unavailable");
          }
        },
        packet -> packets.add(P12ConditionalS2cCodec.decodeActionSync(
            packet.opcode(), packet.body()).params().get("AiState")))) {
      scheduler.register(new MonsterAiBrain(412, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
      scheduler.tickOnce(1000);
      scheduler.applyDamage(412, 1000, 1001);
    }
    check(observed.get() == 2 && packets.equals(List.of("AGGRO", "DEAD")),
        "one optional observer failure cannot discard a captured packet or strand the next event");
  }

  private static void verifyBoundaryAndOutboxRecovery() {
    for (double[] bad : new double[][] {{Double.NaN, 0}, {0, Double.POSITIVE_INFINITY}}) {
      boolean rejected = false;
      try {
        new MonsterAiBrain(991, MonsterAiBrain.Tier.NORMAL, bad[0], bad[1], 500, 0);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "non-finite start coords rejected");
    }
    MonsterAiBrain cancel = new MonsterAiBrain(992, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0);
    cancel.tick(100, 150, 0, true);
    cancel.tick(400, 150, 0, true);
    cancel.tick(500, 150, 0, true);
    MonsterAiBrain.AiEvent idle = cancel.tick(600, 150, 0, false);
    check(idle != null && idle.toState() == MonsterAiBrain.State.IDLE
        && cancel.currentSkillId().isEmpty() && cancel.comboStep() == 0, "telegraph cancel clears state");
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    List<Float> times = new ArrayList<>();
    try (var room = new MonsterAiScheduler(() -> new MonsterAiScheduler.TargetSnapshot(20, 80, 0, true),
        event -> {
          if (calls.getAndIncrement() == 0) {
            throw new AssertionError("simulated observer error");
          }
        },
        packet -> times.add(P12ConditionalS2cCodec.decodeActionSync(
            packet.opcode(), packet.body()).clientAbsoluteTime()))) {
      long epoch = 1_750_000_000_000L;
      room.register(new MonsterAiBrain(413, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, epoch));
      boolean threw = false;
      try {
        room.tickOnce(epoch);
      } catch (AssertionError expected) {
        threw = true;
      }
      check(threw, "observer Error propagated");
      room.applyDamage(413, 1000, epoch + 100L);
      check(calls.get() == 2 && times.size() == 1 && Math.abs(times.get(0) - 0.1F) < 0.001F,
          "outbox recovers after Error and preserves ms precision");
    }
    verifyOutboxBackpressure();
  }

  private static void verifyOutboxBackpressure() {
    var aliveTarget = new MonsterAiScheduler.TargetSnapshot(20, 80, 0, true);
    var target = new AtomicReference<>(aliveTarget);
    var roomRef = new AtomicReference<MonsterAiScheduler>();
    var delivered = new java.util.concurrent.atomic.AtomicInteger();
    var packets = new java.util.concurrent.atomic.AtomicInteger();
    var victimDeadDelivered = new java.util.concurrent.atomic.AtomicBoolean();
    var recoveryDeadDelivered = new java.util.concurrent.atomic.AtomicBoolean();
    try (var room = new MonsterAiScheduler(
        target::get,
        event -> {
          int count = delivered.incrementAndGet();
          if (event.serial() == 421 && event.toState() == MonsterAiBrain.State.DEAD) {
            victimDeadDelivered.set(true);
          }
          if (event.serial() == 450 && event.toState() == MonsterAiBrain.State.DEAD) {
            recoveryDeadDelivered.set(true);
          }
          if (count == 1) {
            var scheduler = roomRef.get();
            scheduler.applyDamage(421, 500, 1001);
            for (int step = 0; step < 460; step++) {
              target.set((step & 1) == 0 ? MonsterAiScheduler.TargetSnapshot.NONE : aliveTarget);
              scheduler.tickOnce(1010L + step * 10L);
            }
          }
        },
        packet -> packets.incrementAndGet())) {
      roomRef.set(room);
      room.register(new MonsterAiBrain(421, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
      for (int i = 0; i < 10; i++) {
        room.register(new MonsterAiBrain(430 + i, MonsterAiBrain.Tier.NORMAL, 0, 0, 1000, 0));
      }
      room.tickOnce(1000);
      int afterBurst = delivered.get();
      check(afterBurst <= 4097 && afterBurst == 4097,
          "outbox capped pending burst at 4096 (delivered=" + afterBurst + ")");
      check(victimDeadDelivered.get(), "outbox preserved terminal DEAD event under backpressure");
      check(packets.get() == afterBurst, "outbox delivered matching packet count under backpressure");
      room.register(new MonsterAiBrain(450, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
      room.applyDamage(450, 500, 9999);
      check(recoveryDeadDelivered.get(), "outbox resumed normal draining after backpressure burst");
    }
  }

  private static void verifyAttackHitWindowSignals() {
    int playerSerial = 777;
    AtomicReference<MonsterAiScheduler.TargetSnapshot> target =
        new AtomicReference<>(new MonsterAiScheduler.TargetSnapshot(playerSerial, 100.0, 0.0, true));
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(target::get, null, null)) {
      MonsterAiBrain normal = new MonsterAiBrain(950, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      scheduler.register(normal);
      scheduler.tickOnce(100);  // AGGRO
      scheduler.tickOnce(400);  // APPROACH
      scheduler.tickOnce(500);  // TELEGRAPH
      scheduler.tickOnce(1750); // ATTACK within attackRange (100 <= 150 * 1.15)
      check(normal.state() == MonsterAiBrain.State.ATTACK && normal.isLastAttackInHitWindow(),
          "close-range attack sets hit window flag");
      var snap1 = scheduler.attackWindowSnapshot(playerSerial);
      check(snap1.targetSerial() == playerSerial && snap1.hitWindowCount() == 1L
          && snap1.firstWindowMs() == 1750L && snap1.lastWindowMs() == 1750L,
          "scheduler increments close-range attack hit window");
      check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 1L,
          "global active scheduler lookup exposes close-range window");

      scheduler.tickOnce(2000); // RECOVER
      check(!normal.isLastAttackInHitWindow(), "leaving ATTACK clears hit window flag");
      scheduler.tickOnce(3500); // APPROACH
      scheduler.tickOnce(3600); // TELEGRAPH while in range
      // Player dodges outside attackRange * 1.15 (172.5) before ATTACK fires
      target.set(new MonsterAiScheduler.TargetSnapshot(playerSerial, 300.0, 0.0, true));
      scheduler.tickOnce(4850); // ATTACK out of range
      check(normal.state() == MonsterAiBrain.State.ATTACK && !normal.isLastAttackInHitWindow(),
          "out-of-range attack does not set hit window flag");
      check(scheduler.attackWindowSnapshot(playerSerial).hitWindowCount() == 1L,
          "out-of-range attack does not increment hit window counter");

      // Dead target cancels telegraph and must not increment hit window
      scheduler.tickOnce(5100); // RECOVER
      target.set(new MonsterAiScheduler.TargetSnapshot(playerSerial, 100.0, 0.0, true));
      scheduler.tickOnce(6600); // APPROACH
      scheduler.tickOnce(6700); // TELEGRAPH
      target.set(new MonsterAiScheduler.TargetSnapshot(playerSerial, 100.0, 0.0, false));
      scheduler.tickOnce(7950); // IDLE
      check(scheduler.attackWindowSnapshot(playerSerial).hitWindowCount() == 1L,
          "dead target does not increment hit window counter");

      scheduler.clear();
      check(scheduler.attackWindowSnapshot(playerSerial).hitWindowCount() == 0L,
          "clear resets scheduler attack window counter");
      check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 0L,
          "clear detaches scheduler from global lookup");

      // Re-populate and verify close()/stop() cleans up windows
      target.set(new MonsterAiScheduler.TargetSnapshot(playerSerial, 100.0, 0.0, true));
      MonsterAiBrain second = new MonsterAiBrain(951, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0);
      scheduler.register(second);
      scheduler.tickOnce(100);
      scheduler.tickOnce(400);
      scheduler.tickOnce(500);
      scheduler.tickOnce(1750);
      check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 1L,
          "repopulated scheduler records attack window before stop");
    }
    check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 0L,
        "stop/close clears attack windows and detaches scheduler");
  }

  private static void verifyRetiredRoomSnapshotAndClockAlignment() throws Exception {
    int playerSerial = 778;
    var target = new MonsterAiScheduler.TargetSnapshot(playerSerial, 100.0, 0.0, true);
    var beforeWorkers = aiWorkers();
    try (var s1 = new MonsterAiScheduler(20L, 1, () -> target, null, null);
        var s2 = new MonsterAiScheduler(() -> target, null, null);
        var s3 = new MonsterAiScheduler(() -> target, null, null)) {
      s1.register(new MonsterAiBrain(952, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
      long s1Now = advanceAttackWindows(s1, playerSerial, 4L, 0L);
      check(s1.attackWindowSnapshot(playerSerial).hitWindowCount() == 4L,
          "s1 accumulated 4 attack windows");

      s1.start();
      var armed = aiWorkers();
      armed.removeAll(beforeWorkers);
      s1.applyDamage(952, 5000.0, s1Now + 100L);
      for (Thread thread : Thread.getAllStackTraces().keySet()) {
        if (armed.contains(thread.threadId())) {
          thread.join(3000L);
        }
      }
      check(s1.attackWindowSnapshot(playerSerial).hitWindowCount() == 4L,
          "retired s1 retains instance attackWindowSnapshot for same-frame reads");

      s2.register(new MonsterAiBrain(953, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
      long s2Now = advanceAttackWindows(s2, playerSerial, 1L, 0L);
      var latestAfterS2 = MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial);
      check(latestAfterS2.equals(s2.attackWindowSnapshot(playerSerial))
          && latestAfterS2.hitWindowCount() == 1L,
          "retired s1 must not shadow live s2 snapshot (got=" + latestAfterS2.hitWindowCount() + ")");

      // Non-started room cleared of all living mobs must also not shadow a newer live room
      s2Now = advanceAttackWindows(s2, playerSerial, 2L, s2Now);
      s2.applyDamage(953, 5000.0, s2Now + 100L);
      s3.register(new MonsterAiBrain(954, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
      advanceAttackWindows(s3, playerSerial, 1L, 0L);
      var latestAfterS3 = MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial);
      check(latestAfterS3.equals(s3.attackWindowSnapshot(playerSerial))
          && latestAfterS3.hitWindowCount() == 1L,
          "dead non-started s2 must not shadow live s3 snapshot");

      // Re-registering a living mob in retired s1 re-attaches it without overriding newer s3 until s1 updates
      s1.register(new MonsterAiBrain(955, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0));
      check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 1L,
          "re-registered s1 with older sequence does not override newer active s3");
      advanceAttackWindows(s1, playerSerial, 5L, s1Now + 200L);
      check(MonsterAiScheduler.latestAttackWindowSnapshot(playerSerial).hitWindowCount() == 5L,
          "re-registered s1 becomes latest again after producing a newer attack window");
    }

    // Verify tickOnce(future) followed by start() does not stall background scheduled ticks
    var clockTarget = new AtomicReference<>(MonsterAiScheduler.TargetSnapshot.NONE);
    var approached = new java.util.concurrent.CountDownLatch(1);
    try (var futureRoom = new MonsterAiScheduler(
        20L,
        1,
        clockTarget::get,
        event -> {
          if (event.serial() == 956 && event.toState() == MonsterAiBrain.State.APPROACH) {
            approached.countDown();
          }
        },
        null)) {
      var mob = new MonsterAiBrain(956, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L);
      futureRoom.register(mob);
      futureRoom.tickOnce(50_000L);
      clockTarget.set(target);
      futureRoom.start();
      check(approached.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS),
          "start() after tickOnce(50_000L) must advance scheduled clock without stalling (state="
              + mob.state() + ")");
    }
  }

  private static long advanceAttackWindows(
      MonsterAiScheduler room, int playerSerial, long targetCount, long startMs) {
    long nowMs = startMs;
    long limitMs = startMs + 60_000L;
    while (room.attackWindowSnapshot(playerSerial).hitWindowCount() < targetCount && nowMs < limitMs) {
      nowMs += 100L;
      room.tickOnce(nowMs);
    }
    return nowMs;
  }

  private static void verifyDamagedPursuitAndHomeLeash() {
    // Case 1: Reproduce and verify fix for L14-PROBE-02-AI-LEASH-LOOP (NORMAL mob, target at 750)
    MonsterAiBrain normal = new MonsterAiBrain(960, MonsterAiBrain.Tier.NORMAL, 0, 0, 500.0, 0);
    int bounces = 0;
    long t = 100L;
    for (int round = 0; round < 5; round++) {
      normal.applyDamage(20.0, t);
      MonsterAiBrain.AiEvent e1 = normal.tick(t + 250L, 750.0, 0.0, true);
      if (e1 != null && e1.fromState() == MonsterAiBrain.State.APPROACH
          && e1.toState() == MonsterAiBrain.State.IDLE) {
        bounces++;
      }
      MonsterAiBrain.AiEvent e2 = normal.tick(t + 350L, 750.0, 0.0, true);
      if (e2 != null && e2.fromState() == MonsterAiBrain.State.APPROACH
          && e2.toState() == MonsterAiBrain.State.IDLE) {
        bounces++;
      }
      check(normal.state() != MonsterAiBrain.State.IDLE,
          "ranged damaged pursuit does not bounce to IDLE on round " + round);
      t += 500L;
    }
    check(bounces == 0, "zero APPROACH->IDLE bounces during 5 ranged damage rounds");
    check(normal.posX() > 0.0 && Math.abs(normal.hp() - 400.0) < 1e-6,
        "normal mob advances toward ranged attacker while taking damage");
    boolean reachedTelegraph = false;
    for (int step = 0; step < 60; step++) {
      t += 100L;
      normal.tick(t, 750.0, 0.0, true);
      if (normal.state() == MonsterAiBrain.State.TELEGRAPH) {
        reachedTelegraph = true;
        break;
      }
    }
    check(reachedTelegraph && Math.hypot(750.0 - normal.posX(), normal.posZ()) <= 150.0 + 1e-6,
        "normal mob closes within attackRange and enters TELEGRAPH");

    // Case 2: Home leash cap (maxHomeLeash = 800), smooth return home, and cooldown anti-oscillation
    List<Packet> packets = new ArrayList<>();
    try (MonsterAiScheduler scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(88, 1500.0, 0.0, true), null, packets::add)) {
      MonsterAiBrain leashed = new MonsterAiBrain(961, MonsterAiBrain.Tier.NORMAL, 0, 0, 1000.0, 0);
      scheduler.register(leashed);
      long now = 100L;
      scheduler.applyDamage(961, 20.0, now);
      now += 250L;
      scheduler.tickOnce(now); // APPROACH
      double maxHomeDist = 0.0;
      boolean disengaged = false;
      for (int step = 0; step < 50; step++) {
        now += 200L;
        if (step % 5 == 0) {
          scheduler.applyDamage(961, 10.0, now);
        }
        scheduler.tickOnce(now);
        double hd = Math.hypot(leashed.posX(), leashed.posZ());
        maxHomeDist = Math.max(maxHomeDist, hd);
        if (leashed.state() == MonsterAiBrain.State.IDLE) {
          disengaged = true;
          break;
        }
      }
      check(disengaged, "mob disengages to IDLE upon reaching home leash cap");
      check(maxHomeDist > 500.0 && maxHomeDist <= 800.0 + 1e-6,
          "mob pursuit stays within maxHomeLeash (maxHomeDist=" + maxHomeDist + ")");

      int packetsAtDisengage = packets.size();
      double posAtDisengage = leashed.posX();
      double hpAtDisengage = leashed.hp();
      for (int hit = 0; hit < 4; hit++) {
        now += 250L;
        scheduler.applyDamage(961, 10.0, now);
        scheduler.tickOnce(now);
      }
      check(Math.abs(leashed.hp() - (hpAtDisengage - 40.0)) < 1e-6,
          "damage still applies during leash disengage cooldown");
      check(leashed.state() == MonsterAiBrain.State.IDLE && packets.size() == packetsAtDisengage,
          "cooldown suppresses IDLE->AGGRO->APPROACH->IDLE 0x66DC oscillation");
      check(leashed.posX() < posAtDisengage,
          "mob smoothly moves back toward home during IDLE return");

      for (int step = 0; step < 80 && Math.hypot(leashed.posX(), leashed.posZ()) > 10.0; step++) {
        now += 100L;
        scheduler.tickOnce(now);
      }
      check(Math.hypot(leashed.posX(), leashed.posZ()) <= 10.0,
          "mob completes smooth return to home anchor");
    }

    // Case 3: All tiers ranged damaged pursuit + immediate target-death disengage
    double[] rangedTargets = {750.0, 1050.0, 1350.0};
    MonsterAiBrain.Tier[] tiers = {
        MonsterAiBrain.Tier.NORMAL, MonsterAiBrain.Tier.ELITE, MonsterAiBrain.Tier.BOSS};
    for (int i = 0; i < tiers.length; i++) {
      MonsterAiBrain mob = new MonsterAiBrain(970 + i, tiers[i], 0, 0, 2000.0, 0);
      mob.applyDamage(20.0, 100L);
      mob.tick(350L, rangedTargets[i], 0.0, true);
      MonsterAiBrain.AiEvent pursueEvt = mob.tick(550L, rangedTargets[i], 0.0, true);
      check(pursueEvt == null && mob.state() == MonsterAiBrain.State.APPROACH && mob.posX() > 0.0,
          tiers[i] + " pursues ranged attacker beyond 1.4x aggroRange");
      MonsterAiBrain.AiEvent deadTargetEvt = mob.tick(650L, rangedTargets[i], 0.0, false);
      check(deadTargetEvt != null && deadTargetEvt.toState() == MonsterAiBrain.State.IDLE,
          tiers[i] + " immediately disengages to IDLE when target dies");
    }
  }

  private static void await(java.util.concurrent.CountDownLatch gate) {
    try {
      if (!gate.await(4, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new AssertionError("AI delivery held a producer lock");
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AssertionError(failure);
    }
  }

  private static void verifyBuffTickScheduler() throws Exception {
    List<Packet> emitted = new ArrayList<>();
    List<BuffTickScheduler.TickEffect> effects = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, emitted::add, effects::add)) {
      buffs.setActorHp(500, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec burn =
          new BuffTickScheduler.BuffSpec(
              "Debuff_Burn", "DOT", 1, 3, 2500L, 1000L, 40.0, 0.0, Map.of("Defense", -10.0), true, false);
      BuffTickScheduler.BuffSpec regen =
          new BuffTickScheduler.BuffSpec(
              "Buff_Regen", "HOT", 1, 2, 2500L, 1000L, 0.0, 25.0, Map.of("AttackPower", 15.0), true, true);
      buffs.applyBuff(500, 1, burn, 0L);
      BuffTickScheduler.BuffSnapshot stacked = buffs.applyBuff(500, 1, burn, 100L);
      check(stacked.stacks() == 2, "burn stacked to 2");
      buffs.applyBuff(500, 1, regen, 0L);
      check(buffs.activeStatDeltas(500).get("Defense") == -20.0, "stacked stat delta");
      List<BuffTickScheduler.TickEffect> firstTick = buffs.tickOnce(1050L);
      check(!firstTick.isEmpty(), "dot/hot tick emitted");
      check(buffs.actorHp(500) == 945.0, "burn -80 + regen +25 = 945 HP");
      check(emitted.stream().allMatch(p -> p.opcode() == 0x7E42), "all emitted packets are 0x7E42");
      P12ConditionalS2cCodec.ChangeBuffDurationData dec =
          P12ConditionalS2cCodec.decodeChangeBuffDuration(emitted.get(emitted.size() - 1).body());
      check(dec.actorSerial() == 500 && !dec.entries().isEmpty(), "0x7E42 round-trip decoded");
      buffs.tickOnce(3000L);
      check(buffs.activeBuffs(500, 3000L).isEmpty(), "buffs expired and removed");
      buffs.start();
      Thread.sleep(70L);
    }
    verifyBuffTickSchedulerHardening();
    verifyBuffTickSchedulerFloorGuards();
    verifyBuffSchedulerStopSyncAndPermanentBuff();
    verifyBuffHostileProtectionFloorCapAndExpiredReplacement();
  }

  private static void verifyBuffTickSchedulerFloorGuards() {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      buffs.tickOnce(1_000L);

      // (a) Reject Long.MAX_VALUE and excessive floor durations (> 600_000ms)
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          701, 1, "F_Perm", 0, 0, 0, 0, 0, 1, Long.MAX_VALUE, true));
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          701, 2, "F_TooLong", 0, 0, 0, 0, 0, 1, 1_000L + 600_001L, true));
      check(buffs.activeFloors(1_000L).isEmpty(),
          "Long.MAX_VALUE and over-cap duration floors rejected");

      // (b) Per-owner quota caps a single owner at 64 while another owner still succeeds
      for (int i = 0; i < 70; i++) {
        buffs.addFloor(new BuffTickScheduler.FloorEffect(
            701, 100 + i, "F_Spam_" + i, 0, 0, 0, 0, 0, 1, 11_000L, true));
      }
      long owner701Count = buffs.activeFloors(1_000L).stream()
          .filter(f -> f.ownerSerial() == 701).count();
      check(owner701Count == 64L, "single owner capped at per-owner floor quota (64)");

      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          702, 1, "F_OtherOwner", 1, 2, 3, 0, 0, 1, 21_000L, true));
      long owner702Count = buffs.activeFloors(1_000L).stream()
          .filter(f -> f.ownerSerial() == 702).count();
      check(owner702Count == 1L, "other owner can still add floor when attacker hits quota");

      // Updating an existing floor key for a full owner still succeeds with valid duration,
      // while attempting to overwrite it with Long.MAX_VALUE is rejected
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          701, 100, "F_Spam_0_Updated", 5, 6, 7, 0, 0, 1, 12_000L, true));
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          701, 100, "F_Spam_0_Perm", 5, 6, 7, 0, 0, 1, Long.MAX_VALUE, true));
      BuffTickScheduler.FloorEffect updated = buffs.activeFloors(1_000L).stream()
          .filter(f -> f.ownerSerial() == 701 && f.floorSerial() == 100)
          .findFirst().orElseThrow();
      check("F_Spam_0_Updated".equals(updated.floorId()) && updated.endTimeMs() == 12_000L,
          "existing floor updates within cap and ignores Long.MAX_VALUE overwrite");

      // (c) activeFloors(Long.MAX_VALUE) must not wipe active unexpired floors,
      // while real expired timestamps still prune normally
      List<BuffTickScheduler.FloorEffect> afterSentinel = buffs.activeFloors(Long.MAX_VALUE);
      check(afterSentinel.size() == 65, "activeFloors(Long.MAX_VALUE) does not wipe active floors");
      List<BuffTickScheduler.FloorEffect> afterNearMax = buffs.activeFloors(Long.MAX_VALUE - 10L);
      check(afterNearMax.size() == 65, "activeFloors(near Long.MAX_VALUE) does not wipe active floors");

      List<BuffTickScheduler.FloorEffect> afterOwner701Expired = buffs.activeFloors(12_000L);
      check(afterOwner701Expired.size() == 1 && afterOwner701Expired.get(0).ownerSerial() == 702,
          "real expired timestamp prunes expired floors and keeps unexpired ones");

      // Lazy prune on addFloor allows owner 701 to add again once clock advances past expiry
      buffs.tickOnce(12_000L);
      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          701, 500, "F_AfterExpiry", 0, 0, 0, 0, 0, 1, 25_000L, true));
      check(buffs.activeFloors(12_000L).size() == 2,
          "owner can add new floor after previous floors expire");
      check(buffs.activeFloors(25_000L).isEmpty(),
          "all floors pruned once real clock reaches expiry");
    }
  }

  private static void verifyBuffSchedulerStopSyncAndPermanentBuff() throws Exception {
    verifyBuffSchedulerConcurrentStopNoDeadlock();
    verifyBuffSchedulerDeathIrreversibleUnderConcurrentHot();
    verifyBuffSchedulerPermanentBuffAndClockSentinel();
  }

  private static void verifyBuffSchedulerConcurrentStopNoDeadlock() throws Exception {
    var enteredCallback = new java.util.concurrent.CountDownLatch(1);
    var stopStarted = new java.util.concurrent.CountDownLatch(1);
    var packetCount = new java.util.concurrent.atomic.AtomicInteger();
    var schedulerRef = new AtomicReference<BuffTickScheduler>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(
        10L,
        packet -> {
          packetCount.incrementAndGet();
          if (Thread.currentThread().getName().startsWith("jfzr-buff-tick-")
              && enteredCallback.getCount() > 0) {
            enteredCallback.countDown();
            try {
              stopStarted.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
              Thread.currentThread().interrupt();
            }
            BuffTickScheduler s = schedulerRef.get();
            if (s != null) {
              s.activeBuffs(800, System.currentTimeMillis());
            }
          }
        },
        null)) {
      schedulerRef.set(buffs);
      buffs.setActorHp(800, 50.0, 100.0);
      BuffTickScheduler.BuffSpec hot = new BuffTickScheduler.BuffSpec(
          "StopRace_Hot", "HOT", 1, 1, 60_000L, 10L, 0.0, 1.0, Map.of(), true, false);
      buffs.applyBuff(800, 1, hot, System.currentTimeMillis());
      buffs.start();
      check(enteredCallback.await(2L, java.util.concurrent.TimeUnit.SECONDS),
          "background buff tick entered callback before stop");
      long startNs = System.nanoTime();
      stopStarted.countDown();
      buffs.stop();
      long stopMs = (System.nanoTime() - startNs) / 1_000_000L;
      check(stopMs < 200L && !buffs.isRunning(),
          "concurrent stop() completes in < 200ms without 2s deadlock (stopMs=" + stopMs + ")");
      int countAfterStop = packetCount.get();
      Thread.sleep(40L);
      check(packetCount.get() == countAfterStop,
          "no leaked scheduled ticks emitted after stop()");
    }
  }

  private static void verifyBuffSchedulerDeathIrreversibleUnderConcurrentHot() throws Exception {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      BuffTickScheduler.BuffSpec hot = new BuffTickScheduler.BuffSpec(
          "DeathRace_Hot", "HOT", 1, 1, 600_000L, 1L, 0.0, 25.0, Map.of(), true, false);
      buffs.setActorHp(801, 50.0, 100.0);
      buffs.applyBuff(801, 1, hot, 0L);
      long clock = 10L;
      for (int round = 0; round < 100; round++) {
        buffs.setActorHp(801, 50.0, 100.0);
        long baseClock = clock;
        var startGate = new java.util.concurrent.CountDownLatch(1);
        var ticker = java.util.concurrent.CompletableFuture.runAsync(() -> {
          try {
            startGate.await();
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          for (int step = 0; step < 30; step++) {
            buffs.tickOnce(baseClock + step * 5L);
          }
        });
        startGate.countDown();
        Thread.yield();
        buffs.setActorHp(801, 0.0, 100.0);
        ticker.get(4L, java.util.concurrent.TimeUnit.SECONDS);
        clock = baseClock + 200L;
        buffs.tickOnce(clock);
        check(buffs.actorHp(801) == 0.0,
            "dead actor HP stays 0 under concurrent HoT tickOnce (round=" + round + ")");
      }
    }
  }

  private static void verifyBuffSchedulerPermanentBuffAndClockSentinel() {
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      BuffTickScheduler.BuffSpec perm = new BuffTickScheduler.BuffSpec(
          "Perm_Aura", "AURA", 1, 3, 0L, 0L, 0.0, 0.0, Map.of("AttackPower", 120.0), true, true);
      BuffTickScheduler.BuffSpec finite = new BuffTickScheduler.BuffSpec(
          "Temp_Shield", "DEF", 1, 1, 5_000L, 0L, 0.0, 0.0, Map.of("Defense", 30.0), true, false);
      buffs.applyBuff(802, 1, perm, 1_000L);
      buffs.applyBuff(802, 1, finite, 1_000L);

      List<BuffTickScheduler.BuffSnapshot> atMax = buffs.activeBuffs(802, Long.MAX_VALUE);
      check(atMax.size() == 1 && "Perm_Aura".equals(atMax.get(0).buffId()),
          "activeBuffs(Long.MAX_VALUE) preserves permanent buff");
      Map<String, Double> deltasAtMax = buffs.activeStatDeltas(802, Long.MAX_VALUE);
      check(!deltasAtMax.isEmpty() && deltasAtMax.get("AttackPower") == 120.0,
          "activeStatDeltas(Long.MAX_VALUE) retains permanent buff stats");

      buffs.tickOnce(Long.MAX_VALUE);
      List<BuffTickScheduler.BuffSnapshot> afterTick = buffs.activeBuffs(802, 2_000L);
      check(afterTick.size() == 1 && "Perm_Aura".equals(afterTick.get(0).buffId()),
          "tickOnce(Long.MAX_VALUE) does not remove permanent buff");

      BuffTickScheduler.BuffSnapshot stackedPerm = buffs.applyBuff(802, 1, perm, Long.MAX_VALUE);
      check(stackedPerm.stacks() == 2,
          "reapplying permanent buff at Long.MAX_VALUE stacks instead of expiring");

      buffs.applyBuff(802, 1, finite, 2_000L);
      Map<String, Double> effectiveDeltas = buffs.activeStatDeltas(802);
      check(effectiveDeltas.get("AttackPower") == 240.0 && effectiveDeltas.get("Defense") == 30.0,
          "observeNow(Long.MAX_VALUE) does not lock lastObservedNowMs");
    }
  }

  private static void verifyBuffTickSchedulerHardening() throws Exception {
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_NaN_Dot", "DOT", 1, 1, 1000L, 500L, Double.NaN, 0.0, Map.of(), false, false), "NaN dotPerStack");
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_Inf_Hot", "HOT", 1, 1, 1000L, 500L, 0.0, Double.POSITIVE_INFINITY, Map.of(), false, false),
        "Infinite hotPerStack");
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_NaN_Stat", "STAT", 1, 1, 1000L, 0L, 0.0, 0.0, Map.of("Atk", Double.NaN), false, false),
        "NaN statDelta");

    List<Integer> notifiedActors = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(
        50L,
        packet -> {
          if (P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body()).actorSerial() == 601) {
            throw new IllegalStateException("emitter boom");
          }
        },
        effect -> {
          notifiedActors.add(effect.actorSerial());
          if (effect.actorSerial() == 601) {
            throw new IllegalStateException("listener boom");
          }
        })) {
      BuffTickScheduler.BuffSpec dot = new BuffTickScheduler.BuffSpec(
          "Debuff_Poison", "DOT", 1, 1, 1000L, 500L, 50.0, 0.0, Map.of("Atk", -5.0), true, false);
      buffs.setActorHp(600, 0.0, 1000.0);
      buffs.applyBuff(600, 1, dot, 0L);
      check(buffs.tickOnce(500L).isEmpty() && buffs.actorHp(600) == 0.0,
          "dead actor suppresses non-zero periodic TickEffect");

      buffs.setActorHp(601, 500.0, 1000.0);
      buffs.setActorHp(602, 500.0, 1000.0);
      buffs.applyBuff(601, 1, dot, 0L);
      buffs.applyBuff(602, 1, dot, 0L);
      buffs.tickOnce(1000L);
      check(buffs.activeBuffs(601, 1000L).isEmpty(), "failing actor expired buff still removed");
      check(buffs.actorHp(602) == 450.0 && notifiedActors.contains(602),
          "actor 602 still settled despite actor 601 callback failure");

      BuffTickScheduler.BuffSnapshot sat = buffs.applyBuff(603, 1, dot, Long.MAX_VALUE - 10L);
      check(sat.endTimeMs() == Long.MAX_VALUE, "duration addition saturates without negative overflow");

      buffs.addFloor(new BuffTickScheduler.FloorEffect(604, 1, "F_Neg", 0, 0, 0, 0, 0, 1, -100L, true));
      buffs.addFloor(new BuffTickScheduler.FloorEffect(604, 2, "F_NaN", Float.NaN, 0, 0, 0, 0, 1, 5000L, true));
      check(buffs.activeFloors(100L).isEmpty(), "negative-overflow and NaN floors rejected");
      buffs.tickOnce(100L);
      check(buffs.activeFloors(100L).isEmpty(), "overflow floor stays cleaned after tickOnce");

      buffs.setActorHp(604, 800.0, 1000.0);
      buffs.applyBuff(604, 1, dot, 0L);
      buffs.addFloor(new BuffTickScheduler.FloorEffect(604, 3, "F_Ok", 1, 2, 3, 0, 0, 1, 5000L, true));
      check(buffs.activeBuffs(604, 1500L).isEmpty() && buffs.activeStatDeltas(604, 1500L).isEmpty(),
          "expired buffs filtered on read");
      buffs.removeActor(604);
      check(buffs.actorHp(604) == -1.0 && buffs.activeFloors(100L).isEmpty(),
          "removeActor clears buffs, HP, and owned floors");
    }
    verifyBuffSpecAndStateHardening();
    verifyBuffLockFreeCallbacksAndFloors();
  }

  private static void verifyBuffSpecAndStateHardening() throws Exception {
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_Neg_Dot", "DOT", 1, 1, 1000L, 500L, -10.0, 0.0, Map.of(), false, false), "negative dotPerStack");
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_Neg_Hot", "HOT", 1, 1, 1000L, 500L, 0.0, -5.0, Map.of(), false, false), "negative hotPerStack");
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_Neg_Dur", "STAT", 1, 1, -1L, 0L, 0.0, 0.0, Map.of(), false, false), "negative durationMs");
    checkThrowsIae(() -> new BuffTickScheduler.BuffSpec(
        "Bad_Neg_Tick", "STAT", 1, 1, 1000L, -1L, 0.0, 0.0, Map.of(), false, false), "negative tickIntervalMs");

    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      BuffTickScheduler.BuffSpec noRefresh = new BuffTickScheduler.BuffSpec(
          "NoRefresh_Buff", "STAT", 1, 3, 500L, 0L, 0.0, 0.0, Map.of("Atk", 10.0), false, false);
      buffs.applyBuff(610, 1, noRefresh, 0L);
      BuffTickScheduler.BuffSnapshot reappliedNoRefresh = buffs.applyBuff(610, 1, noRefresh, 600L);
      buffs.tickOnce(700L);
      List<BuffTickScheduler.BuffSnapshot> aliveNoRefresh = buffs.activeBuffs(610, 700L);
      check(reappliedNoRefresh.stacks() == 1 && aliveNoRefresh.size() == 1
          && aliveNoRefresh.get(0).stacks() == 1,
          "expired non-refresh buff reapplied before tick survives with 1 stack");

      BuffTickScheduler.BuffSpec refreshable = new BuffTickScheduler.BuffSpec(
          "Refresh_Buff", "DOT", 1, 5, 500L, 200L, 10.0, 0.0, Map.of(), true, false);
      buffs.applyBuff(611, 1, refreshable, 0L);
      buffs.applyBuff(611, 1, refreshable, 100L);
      BuffTickScheduler.BuffSnapshot reappliedRefresh = buffs.applyBuff(611, 1, refreshable, 700L);
      check(reappliedRefresh.stacks() == 1,
          "expired refreshable buff resets to 1 stack instead of resurrecting old stacks");

      BuffTickScheduler.BuffSpec maxStackSpec = new BuffTickScheduler.BuffSpec(
          "MaxStack_Buff", "STAT", 1, Integer.MAX_VALUE, 5000L, 0L, 0.0, 0.0, Map.of(), false, false);
      buffs.applyBuff(612, 1, maxStackSpec, 0L);
      setActiveBuffStacksForTest(buffs, 612, Integer.MAX_VALUE);
      BuffTickScheduler.BuffSnapshot atCap = buffs.applyBuff(612, 1, maxStackSpec, 100L);
      check(atCap.stacks() == Integer.MAX_VALUE && atCap.stacks() > 0,
          "maxStacks Integer.MAX_VALUE saturates without signed overflow");

      BuffTickScheduler.BuffSpec hugeStat = new BuffTickScheduler.BuffSpec(
          "HugeStat_Buff", "STAT", 1, 3, 5000L, 0L, 0.0, 0.0,
          Map.of("Atk", Double.MAX_VALUE * 0.75), false, false);
      buffs.applyBuff(613, 1, hugeStat, 0L);
      buffs.applyBuff(613, 1, hugeStat, 10L);
      Map<String, Double> hugeDeltas = buffs.activeStatDeltas(613, 20L);
      check(!hugeDeltas.isEmpty() && hugeDeltas.values().stream().allMatch(Double::isFinite),
          "activeStatDeltas clamps overflow to finite values without Infinity or NaN");
    }
  }

  private static void verifyBuffLockFreeCallbacksAndFloors() {
    var emitterLockFree = new java.util.concurrent.atomic.AtomicBoolean(true);
    var listenerLockFree = new java.util.concurrent.atomic.AtomicBoolean(true);
    var emitterCount = new java.util.concurrent.atomic.AtomicInteger(0);
    var listenerCount = new java.util.concurrent.atomic.AtomicInteger(0);
    var schedulerRef = new java.util.concurrent.atomic.AtomicReference<BuffTickScheduler>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(
        50L,
        packet -> {
          BuffTickScheduler s = schedulerRef.get();
          if (s != null) {
            if (Thread.holdsLock(s)) {
              emitterLockFree.set(false);
            }
            s.activeBuffs(620, 500L);
            emitterCount.incrementAndGet();
          }
        },
        effect -> {
          BuffTickScheduler s = schedulerRef.get();
          if (s != null) {
            if (Thread.holdsLock(s)) {
              listenerLockFree.set(false);
            }
            s.activeBuffs(effect.actorSerial(), 500L);
            listenerCount.incrementAndGet();
          }
        })) {
      schedulerRef.set(buffs);
      buffs.setActorHp(620, 500.0, 1000.0);
      BuffTickScheduler.BuffSpec dot = new BuffTickScheduler.BuffSpec(
          "LockFree_Dot", "DOT", 1, 2, 1000L, 200L, 10.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSnapshot applied = buffs.applyBuff(620, 1, dot, 0L);
      buffs.tickOnce(250L);
      buffs.forceDetachBySerial(620, applied.buffSerial(), 300L);
      buffs.applyBuff(620, 1, dot, 310L);
      buffs.forceDetachById(620, "LockFree_Dot", 1, 320L);
      buffs.applyBuff(620, 1, dot, 330L);
      buffs.forceDetachAll(620, true, 340L);
      BuffTickScheduler.BuffSpec selfBuff = new BuffTickScheduler.BuffSpec(
          "LockFree_Self", "STAT", 1, 1, 1000L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSnapshot selfApplied = buffs.applyBuff(620, 620, selfBuff, 350L);
      check(buffs.detachBySerial(620, selfApplied.buffSerial(), 360L),
          "self-cast non-hostile buff detaches lock-free");
      check(emitterCount.get() >= 8 && listenerCount.get() >= 1
          && emitterLockFree.get() && listenerLockFree.get(),
          "packetEmitter and hpDeltaListener execute without holding BuffTickScheduler lock");

      buffs.addFloor(new BuffTickScheduler.FloorEffect(
          621, 1, "F_Perm", 0, 0, 0, 0, 0, 1, Long.MAX_VALUE, true));
      List<BuffTickScheduler.FloorEffect> permFloors = buffs.activeFloors(100L);
      check(permFloors.isEmpty(),
          "Long.MAX_VALUE floor endTimeMs is strictly rejected");
    }
  }

  private static void verifyBuffHostileProtectionFloorCapAndExpiredReplacement() {
    List<Packet> emitted = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, emitted::add, null)) {
      // 1. Hostile DoT applied by monster (9001) to player (1001) cannot be removed by client detach*
      buffs.setActorHp(1001, 1000.0, 1000.0);
      BuffTickScheduler.BuffSpec bossBleed = new BuffTickScheduler.BuffSpec(
          "Boss_Bleed", "DEBUFF", 1, 3, 10_000L, 1_000L, 50.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec selfHaste = new BuffTickScheduler.BuffSpec(
          "Player_Haste", "BUFF", 1, 1, 10_000L, 0L, 0.0, 0.0, Map.of("Speed", 10.0), true, false);
      BuffTickScheduler.BuffSnapshot bleedSnap = buffs.applyBuff(1001, 9001, bossBleed, 0L);
      buffs.applyBuff(1001, 1001, selfHaste, 0L);

      check(buffs.detachById(1001, "Boss_Bleed", 1, 100L) == 0,
          "detachById must not remove hostile monster DoT");
      check(!buffs.detachBySerial(1001, bleedSnap.buffSerial(), 100L),
          "detachBySerial must not remove hostile monster DoT");
      check(buffs.detachByCategory(1001, "DEBUFF", 100L) == 0,
          "detachByCategory must not remove hostile monster DoT");
      check(buffs.detachAll(1001, true, 100L) == 1,
          "detachAll(includeGlobal=true) removes self buff only and preserves hostile DoT");
      List<BuffTickScheduler.BuffSnapshot> remaining = buffs.activeBuffs(1001, 100L);
      check(remaining.size() == 1 && "Boss_Bleed".equals(remaining.get(0).buffId()),
          "hostile DoT remains active after all restricted detach attempts");

      buffs.tickOnce(1_000L);
      check(buffs.actorHp(1001) == 950.0, "hostile DoT continues ticking damage after blocked detach");
      check(buffs.forceDetachBySerial(1001, bleedSnap.buffSerial(), 1_100L),
          "server-authoritative forceDetachBySerial removes hostile DoT");
      check(buffs.activeBuffs(1001, 1_100L).isEmpty(), "hostile DoT cleared by forceDetachBySerial");

      buffs.applyBuff(1001, 9001, bossBleed, 1_200L);
      check(buffs.forceDetachById(1001, "Boss_Bleed", 1, 1_250L) == 1,
          "server-authoritative forceDetachById removes hostile DoT");
      buffs.applyBuff(1001, 9001, bossBleed, 1_300L);
      check(buffs.forceDetachAll(1001, true, 1_350L) == 1,
          "server-authoritative forceDetachAll removes hostile DoT");

      // 2. Same-key floor overwrite at +490s clamps to createdAtMs + 600_000L absolute cap
      long t0 = 10_000L;
      buffs.tickOnce(t0);
      check(buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
          1001, 42, "Floor_AoE", 1f, 2f, 3f, 0f, 0f, 1f, t0 + 500_000L, true)),
          "initial floor (1001, 42) accepted");
      long t490 = t0 + 490_000L;
      buffs.tickOnce(t490);
      check(buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
          1001, 42, "Floor_AoE", 4f, 5f, 6f, 0f, 0f, 1f, t490 + 500_000L, true)),
          "overwrite floor (1001, 42) accepted with absolute lifetime clamp");
      BuffTickScheduler.FloorEffect clampedFloor = buffs.activeFloors(t490).stream()
          .filter(f -> f.ownerSerial() == 1001 && f.floorSerial() == 42)
          .findFirst().orElseThrow();
      check(clampedFloor.endTimeMs() - t0 <= BuffTickScheduler.MAX_FLOOR_DURATION_MS
          && clampedFloor.endTimeMs() == t0 + BuffTickScheduler.MAX_FLOOR_DURATION_MS,
          "overwritten floor total lifespan strictly <= 600_000ms (got "
              + (clampedFloor.endTimeMs() - t0) + ")");
      check(clampedFloor.posX() == 4f, "clamped floor overwrite still updates coordinates");
      check(!buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
          1001, 42, "Floor_AoE", 9f, 9f, 9f, 0f, 0f, 1f, t490 - 1L, true)),
          "already-expired floor overwrite rejected");

      long t600 = t0 + BuffTickScheduler.MAX_FLOOR_DURATION_MS;
      buffs.activeBuffs(1001, t600);
      check(!buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
          1001, 42, "Floor_AoE", 4f, 5f, 6f, 0f, 0f, 1f, t600 + 500_000L, true)),
          "overwrite after 600s absolute cap rejected");
      check(buffs.activeFloors(t600).isEmpty(), "clamped floor expires at createdAtMs + 600_000ms");

      // 3. Overwriting an expired buff in applyBuff emits old removal + new add in 0x7E42
      emitted.clear();
      BuffTickScheduler.BuffSpec shortBuff = new BuffTickScheduler.BuffSpec(
          "Short_Atk", "BUFF", 1, 2, 500L, 0L, 0.0, 0.0, Map.of("Atk", 20.0), false, false);
      BuffTickScheduler.BuffSnapshot oldSnap = buffs.applyBuff(1002, 1002, shortBuff, t600 + 1_000L);
      emitted.clear();
      BuffTickScheduler.BuffSnapshot newSnap = buffs.applyBuff(1002, 1002, shortBuff, t600 + 2_000L);
      check(newSnap.buffSerial() != oldSnap.buffSerial(), "expired replacement gets new buffSerial");
      check(emitted.size() == 1, "expired replacement emits single 0x7E42 packet");
      P12ConditionalS2cCodec.ChangeBuffDurationData wire =
          P12ConditionalS2cCodec.decodeChangeBuffDuration(emitted.get(0).body());
      check(wire.actorSerial() == 1002 && wire.entries().size() == 2,
          "expired replacement packet carries old removal and new add entries");
      check(wire.entries().get(0).buffSerial() == oldSnap.buffSerial()
          && wire.entries().get(0).stacks() == 0 && wire.entries().get(0).remainingSec() == 0.0F,
          "first entry removes expired old buffSerial");
      check(wire.entries().get(1).buffSerial() == newSnap.buffSerial()
          && wire.entries().get(1).stacks() == 1 && wire.entries().get(1).remainingSec() > 0.0F,
          "second entry adds new buffSerial");

      // 4. BuffSpec caps maxStacks and prevents non-global durationMs=0L from mapping to Long.MAX_VALUE
      BuffTickScheduler.BuffSpec zeroDurNonGlobal = new BuffTickScheduler.BuffSpec(
          "ZeroDur_Normal", "BUFF", 1, 500, 0L, 0L, 0.0, 0.0, Map.of(), false, false);
      check(zeroDurNonGlobal.maxStacks() == BuffTickScheduler.MAX_BUFF_STACKS,
          "BuffSpec caps maxStacks to MAX_BUFF_STACKS");
      check(zeroDurNonGlobal.durationMs() > 0L
          && zeroDurNonGlobal.durationMs() <= BuffTickScheduler.MAX_BUFF_DURATION_MS,
          "non-global durationMs=0L is bounded to safe finite duration");
      BuffTickScheduler.BuffSnapshot zeroSnap =
          buffs.applyBuff(1003, 1003, zeroDurNonGlobal, t600 + 3_000L);
      check(zeroSnap.endTimeMs() < Long.MAX_VALUE,
          "non-global durationMs=0L does not map to Long.MAX_VALUE");
    }
  }

  private static void setActiveBuffStacksForTest(
      BuffTickScheduler buffs, int actorSerial, int stacks) throws Exception {
    java.lang.reflect.Field actorBuffsField = BuffTickScheduler.class.getDeclaredField("actorBuffs");
    actorBuffsField.setAccessible(true);
    Map<?, ?> actorBuffs = (Map<?, ?>) actorBuffsField.get(buffs);
    Map<?, ?> perActor = (Map<?, ?>) actorBuffs.get(actorSerial);
    Object activeBuff = perActor.values().iterator().next();
    java.lang.reflect.Field stacksField = activeBuff.getClass().getDeclaredField("stacks");
    stacksField.setAccessible(true);
    stacksField.setInt(activeBuff, stacks);
  }

  private static void checkThrowsIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(true, label);
      return;
    }
    check(false, label + " should throw IllegalArgumentException");
  }

  private static void verifyDefaultDamageCheckAndAntiTamper() {
    check(StageCombatState.checkDamageEnabled(), "CHECK_DAMAGE enabled by default");
    StageCombatState state = new StageCombatState();
    Session session = new Session("phase-c-check", null, null);
    session.playerSerial(1000);
    session.combatPlayerHp(5000.0);
    synchronized (state) {
      state.monsterHp(9001, 1000.0);
    }
    List<int[]> emittedOps = new ArrayList<>();
    List<byte[]> emittedBodies = new ArrayList<>();
    java.util.function.BiConsumer<Integer, byte[]> send =
        (op, body) -> {
          emittedOps.add(new int[] {op});
          emittedBodies.add(body);
        };
    check(
        state.validateClientDamageClaim(session, 9001, 1000, 500.0, false, 600.0, send),
        "valid damage accepted");
    check(
        !state.validateClientDamageClaim(session, 9001, 1000, 99999.0, false, 600.0, send),
        "tampered damage rejected");
    check(
        !state.validateClientDamageClaim(session, 9001, 1000, 100.0, true, 600.0, send),
        "tampered fake kill rejected");
    check(state.rejectedTamperCount(9001) == 2L, "tamper count recorded");
    check(emittedOps.size() == 2 && emittedOps.get(0)[0] == 59254, "corrective 0xE776 emitted");
    check(state.verifySkillCooldown(1000, 42, 1000L, 500L), "first cast allowed");
    check(!state.verifySkillCooldown(1000, 42, 1200L, 500L), "cooldown violation rejected");
    check(state.verifySkillCooldown(1000, 42, 1600L, 500L), "cast after cooldown allowed");
    check(state.verifyHitRange(new Vec(0, 0, 0), new Vec(100, 0, 0), 250.0, 100L), "in-range ok");
    check(!state.verifyHitRange(new Vec(0, 0, 0), new Vec(2500, 0, 0), 250.0, 100L), "out-of-range rejected");
  }

  private static void verifyAll29StatusBuffActionUplinks() {
    check(P12CombatReports.ALL_STATUS_BUFF_ACTION_OPCODES.size() == 29, "exactly 29 uplinks");
    for (int op : P12CombatReports.ALL_STATUS_BUFF_ACTION_OPCODES) {
      check(P12CombatReports.supports(op), "supports opcode " + op);
    }
    Session s = new Session("phase-c-uplink", null, null);
    s.playerSerial(700);
    s.combatPlayerHp(500.0);
    s.combatPlayerMp(100.0);
    s.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    List<Packet> emitted = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, emitted::add, null)) {
      BuffTickScheduler.BuffSpec b1 =
          new BuffTickScheduler.BuffSpec("B_Shield", "DEF", 1, 3, 5000L, 0L, 0, 0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec b2 =
          new BuffTickScheduler.BuffSpec("B_Haste", "SPD", 1, 2, 5000L, 0L, 0, 0, Map.of(), true, true);
      buffs.applyBuff(700, 700, b1, 0L);
      buffs.applyBuff(700, 700, b1, 10L);
      buffs.applyBuff(700, 700, b2, 20L);
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_DETACH_BY_ID,
          new PacketWriter().u32(700).bytes(RoleListBuilder.wstr("B_Shield")).u16(1).toByteArray()),
          buffs, (op, b) -> emitted.add(new Packet(op, b)));
      check(buffs.activeBuffs(700, 30L).get(0).stacks() == 1, "DetachById reduced stack");
      PacketWriter addFloor = new PacketWriter()
          .u16(12769).u16(54659) // Key struct_hdr
          .u32(700).u32(55) // Creator, Serial
          .u16(54126).u16(28574) // Floor struct_hdr
          .bytes(RoleListBuilder.wstr("Floor_Fire"))
          .u32(0) // InfoHash
          .u16(29266).u16(14652).u32(0) // FloorPoints empty array
          .f32(0.0F).f32(10.0F) // HeightRange
          .f32(10.0F).f32(20.0F) // Center
          .f32(5.0F) // Radius
          .u16(17938).u16(7199) // Effect struct_hdr
          .f32(12.5F).f32(3.0F).f32(45.5F) // Position
          .f32(0.0F).f32(1.0F).f32(0.0F) // Direction
          .f32(1.0F).f32(1.0F).f32(1.0F) // Scale
          .u8(0) // Following
          .f32(10.0F); // Duration
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_ADD_FLOOR, addFloor.toByteArray()),
          buffs, null);
      check(buffs.activeFloors(100L).size() == 1, "_AddBuffFloor added floor");
      check(buffs.activeFloors(100L).get(0).posX() == 12.5F, "_AddBuffFloor stored real posX");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_CHANGE_FLOOR,
          new PacketWriter().u16(12769).u16(54659).u32(700).u32(55)
              .f32(1).f32(2).f32(3).f32(0).f32(0).f32(1).toByteArray()),
          buffs, null);
      check(buffs.activeFloors(100L).get(0).posX() == 1.0F, "ChangeBuffFloorEffect updated pos");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_REMOVE_FLOOR,
          new PacketWriter().u16(12769).u16(54659).u32(700).u32(55).toByteArray()), buffs, null);
      check(buffs.activeFloors(100L).isEmpty(), "RemoveBuffFloor removed floor");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_DEADLY_GAUGE,
          new PacketWriter().u32(700).u32(0).u32(999).toByteArray()), buffs, null);
      check(P12CombatReports.stateOf(s).rejectedGaugeSpikes == 1, "deadly gauge spike rejected");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_DEADLY_GAUGE,
          new PacketWriter().u32(700).u32(0).u32(50).toByteArray()), buffs, null);
      check(P12CombatReports.stateOf(s).deadlyGauge == 50, "valid deadly gauge updated");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_HEAL,
          new PacketWriter().u32(700).u64(250).u8(1).toByteArray()), buffs, null);
      check(
          s.combatPlayerHp() == 500.0 && P12CombatReports.stateOf(s).healReportCount == 1,
          "heal report audits without overwriting authoritative player HP");
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(!P12CombatReports.stateOf(s).dead, "alive LocalPlayerDead rejected");
      check(buffs.activeBuffs(700, 100L).size() == 2, "alive LocalPlayerDead preserves buffs");
      s.combatPlayerHp(0.0);
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_LOCAL_DEAD, new byte[0]), buffs, null);
      check(P12CombatReports.stateOf(s).dead, "LocalPlayerDead marks dead");
      check(buffs.activeBuffs(700, 100L).size() == 1, "death detached non-global buffs only");
      buffs.applyBuff(700, 700, b1, 100L);
      P12CombatReports.handle(s, new Packet(P12CombatReports.OP_DETACH_ALL,
          new PacketWriter().u32(700).u8(1).toByteArray()), buffs, null);
      List<BuffTickScheduler.BuffSnapshot> afterClientDetachAll = buffs.activeBuffs(700, 100L);
      check(
          afterClientDetachAll.size() == 1 && "B_Haste".equals(afterClientDetachAll.get(0).buffId()),
          "client OP_DETACH_ALL detaches non-global buffs only and preserves global buff");
      check(
          buffs.detachAll(700, true, System.currentTimeMillis()) == 1
              && buffs.activeBuffs(700, 100L).isEmpty(),
          "server-side detachAll(includeGlobal=true) removes remaining global buff");
      for (int op : P12CombatReports.ALL_STATUS_BUFF_ACTION_OPCODES) {
        check(P12CombatReports.handle(s, new Packet(op, new byte[0]), buffs, null), "handled op=" + op);
      }
      P12CombatReports.clearState(s);
    }
  }

  @SuppressWarnings("deprecation")
  private static void verifyLiveConditionalS2cEncoding() {
    // 22 字节私服自定义 0xCC65 HitInfoEntry 测试边界（严禁直接向原版 109 字节客户端下发）
    Packet hitPkt = P12CombatReports.encodeProjectileHitPacket(
        new P12ConditionalS2cCodec.ProjectileHitData(
            List.of(new P12ConditionalS2cCodec.HitInfoEntry(9001, 700, 1234L, true, false, 1))));
    check(hitPkt.opcode() == P12ConditionalS2cCodec.OP_PROJECTILE_HIT, "0xCC65 opcode");
    P12ConditionalS2cCodec.ProjectileHitData hitDec =
        P12ConditionalS2cCodec.decodeProjectileHit(hitPkt.body());
    check(hitDec.hits().size() == 1 && hitDec.hits().get(0).damage() == 1234L, "0xCC65 round-trip");

    P12ItemWireHelper.ItemData dropItem = P12ItemWireHelper.ItemData.empty();
    Packet dropPkt =
        P12CombatReports.encodeDropItemPacket(
            333, 700, dropItem, 2, 120.5F, 0.0F, -45.25F, 0.0F, 0.0F, 1.0F);
    check(dropPkt.opcode() == P12ConditionalS2cCodec.OP_DROP_ITEM, "0x927A opcode");
    P12ConditionalS2cCodec.DropItemData dropDec =
        P12ConditionalS2cCodec.decodeDropItem(dropPkt.body());
    check(dropDec.actor().actorId().isEmpty(), "0x927A actorId empty matching GroundLootCodec");
    check(dropDec.actor().posX() == 120.5F, "0x927A posX preserved");
    check(dropDec.actor().posY() == 0.0F, "0x927A posY preserved");
    check(dropDec.actor().posZ() == -45.25F, "0x927A posZ preserved");
    check(
        dropDec.actor().dirX() == 0.0F
            && dropDec.actor().dirY() == 0.0F
            && dropDec.actor().dirZ() == 1.0F,
        "0x927A direction preserved");
    check(dropDec.ownerSerial() == 700, "0x927A round-trip ownerSerial");
    check(dropDec.dropNpcRankType() == 2 && dropDec.itemExists(), "0x927A rank and itemExists");

    Packet viaWire = P12BinaryWireCodec.encodeConditionalS2c(
        P12ConditionalS2cCodec.OP_PROJECTILE_HIT,
        new P12ConditionalS2cCodec.ProjectileHitData(List.of()));
    check(viaWire.opcode() == 0xCC65, "P12BinaryWireCodec dispatches conditional S2C");
    Packet actionPkt = P12CombatReports.encodeActionSyncPacket(
        P12ConditionalS2cCodec.ActionSyncData.passive(700, 1, 2, Map.of("K", "V")));
    check(actionPkt.opcode() == P12ConditionalS2cCodec.OP_ACTION_SYNC, "0x66DC live caller");
  }

  private static void verifyCombatModifiersHardening() throws Exception {
    verifyCombatModifiersOverflowAndBaseline();
    verifyCombatModifiersValidationAndCapacity();
    verifyCombatModifiersConcurrency();
  }

  private static void verifyCombatModifiersOverflowAndBaseline() {
    var base = Map.of("AttackPower", 100.0, "DamagePlusRate", 0.25);
    var mods = new CombatModifiers();
    mods.put("buff_a", Map.of("AttackPower", 25.0), 1000L);
    mods.put("buff_a", Map.of("AttackPower", 40.0), 1000L);
    mods.putPermanent("perm_b", Map.of("AttackPower", 10.0, "DamagePlusRate", 0.5));
    var applied = mods.apply(base, 500L);
    check(applied.get("AttackPower") == 150.0 && applied.get("DamagePlusRate") == 0.75,
        "same-source replaces and finite deltas stack identically");
    var expired = mods.apply(base, 1000L);
    check(expired.get("AttackPower") == 110.0 && expired.get("DamagePlusRate") == 0.75,
        "expired timed modifier dropped while permanent remains");
    mods.clear();
    check(mods.apply(base, 500L).equals(base), "clear resets all modifiers");

    mods.putPermanent("big_1", Map.of("AttackPower", 20.0, "DamagePlusRate", Double.MAX_VALUE * 0.75));
    mods.putPermanent("big_2", Map.of("DamagePlusRate", Double.MAX_VALUE * 0.75));
    var posOverflow = mods.apply(base, 500L);
    check(posOverflow.get("AttackPower") == 120.0
        && posOverflow.values().stream().allMatch(Double::isFinite)
        && posOverflow.get("DamagePlusRate") > 0.0,
        "positive infinity overflow saturates only overflowing key while preserving valid deltas");

    mods.clear();
    mods.putPermanent("neg_1", Map.of("DamagePlusRate", -Double.MAX_VALUE * 0.75));
    mods.putPermanent("neg_2", Map.of("DamagePlusRate", -Double.MAX_VALUE * 0.75));
    var negOverflow = mods.apply(base, 500L);
    check(negOverflow.get("AttackPower") == 100.0
        && negOverflow.values().stream().allMatch(Double::isFinite)
        && negOverflow.get("DamagePlusRate") >= -0.99,
        "negative infinity overflow saturates and clamps sensitive rate above -1.0");
  }

  private static void verifyCombatModifiersValidationAndCapacity() {
    var mods = new CombatModifiers();
    var nullKeyDelta = new java.util.HashMap<String, Double>();
    nullKeyDelta.put(null, 10.0);
    var nullValueDelta = new java.util.HashMap<String, Double>();
    nullValueDelta.put("AttackPower", null);
    checkThrowsIae(() -> mods.put("s1", nullKeyDelta, 100L), "put rejects null delta key with IAE");
    checkThrowsIae(() -> mods.putPermanent("s1", nullKeyDelta), "putPermanent rejects null delta key with IAE");
    checkThrowsIae(() -> mods.put("s1", Map.of("   ", 10.0), 100L), "put rejects blank delta key with IAE");
    checkThrowsIae(() -> mods.putPermanent("s1", Map.of("", 10.0)), "putPermanent rejects empty delta key with IAE");
    checkThrowsIae(() -> mods.put("s1", nullValueDelta, 100L), "put rejects null delta value with IAE");
    checkThrowsIae(() -> mods.put("s1", Map.of("AttackPower", Double.NaN), 100L), "put rejects NaN value");

    for (int i = 0; i < 128; i++) {
      mods.put("src_" + i, Map.of("AttackPower", 1.0), i == 0 ? 500L : 5000L);
    }
    checkThrowsIae(() -> mods.put("src_overflow", Map.of("AttackPower", 1.0), 5000L),
        "capacity limit rejects new source beyond 128");
    mods.put("src_0", Map.of("AttackPower", 2.0), 500L);
    check(mods.apply(Map.of("AttackPower", 0.0), 499L).get("AttackPower") == 129.0,
        "same-source overwrite permitted at capacity");
    check(mods.apply(Map.of("AttackPower", 0.0), 500L).get("AttackPower") == 127.0,
        "expired entry evicted on apply");
    mods.put("src_after_expiry", Map.of("AttackPower", 3.0), 5000L);
    check(mods.apply(Map.of("AttackPower", 0.0), 501L).get("AttackPower") == 130.0,
        "new source accepted after expired entry eviction");

    var expiredFull = new CombatModifiers();
    long monoNow = System.nanoTime();
    for (int i = 0; i < 128; i++) {
      expiredFull.put("exp_" + i, Map.of("AttackPower", 1.0), monoNow - 1_000_000L);
    }
    long futureDeadline = System.nanoTime() + 60_000_000_000L;
    expiredFull.put("active_129", Map.of("AttackPower", 42.0), futureDeadline);
    check(expiredFull.apply(Map.of("AttackPower", 0.0), System.nanoTime()).get("AttackPower") == 42.0,
        "129th active modifier evicts 128 expired entries and takes effect");

    var refClock = new CombatModifiers();
    for (int i = 0; i < 128; i++) {
      refClock.put("ref_exp_" + i, Map.of("AttackPower", 1.0), 1000L, 500L);
    }
    refClock.put("ref_active_129", Map.of("AttackPower", 77.0), 5000L, 2000L);
    check(refClock.apply(Map.of("AttackPower", 0.0), 2000L).get("AttackPower") == 77.0,
        "explicit reference time evicts 128 expired entries before capacity check");
  }

  private static void verifyCombatModifiersConcurrency() throws Exception {
    var mods = new CombatModifiers();
    var base = Map.of("AttackPower", 100.0);
    var failure = new AtomicReference<Throwable>();
    var start = new java.util.concurrent.CountDownLatch(1);
    var workers = new ArrayList<Thread>();
    for (int t = 0; t < 4; t++) {
      int id = t;
      var thread = new Thread(() -> {
        try {
          start.await();
          for (int i = 0; i < 400; i++) {
            mods.put("w" + id + "_" + (i % 16), Map.of("AttackPower", (double) (i % 10)), i + 50L);
            var stats = mods.apply(base, i);
            if (!Double.isFinite(stats.get("AttackPower"))) {
              throw new AssertionError("concurrent apply non-finite");
            }
            if (i % 25 == 0) {
              mods.clear();
            }
          }
        } catch (Throwable err) {
          failure.compareAndSet(null, err);
        }
      }, "combat-modifiers-test-" + t);
      workers.add(thread);
      thread.start();
    }
    start.countDown();
    for (var thread : workers) {
      thread.join(5000L);
      check(!thread.isAlive(), "concurrency worker finished");
    }
    check(failure.get() == null, "concurrent put/apply/clear has no exception: " + failure.get());
  }

  private static void verifyCombatEdgeAndTowerWeightGuards() throws Exception {
    var policy = new ToughnessEngine.Policy(true, 1.15, .45, .3, .2, 1500, 1000);
    var toughness = ToughnessEngine.fixture(policy, 51, 500, true, Map.of("TG_ElementalDmgRate_FIRE", "0.0"));
    check(!toughness.hit(51, new ToughnessEngine.Hit(1, 0, 1, 10, "FIRE", "NONE", ToughnessEngine.HitType.SKILL, false), 100),
        "single FIRE immune hit rejected");
    check(!toughness.hit(51, new ToughnessEngine.Hit(2, 0, 1, 10, "FIRE ICE", "NONE", ToughnessEngine.HitType.SKILL, false), 110),
        "multi-element FIRE ICE immune hit rejected");
    check(toughness.snapshot(51, 110).current() == 500.0, "immune hits cause zero toughness loss");
    check(toughness.hit(51, new ToughnessEngine.Hit(3, 0, 1, 10, null, null, ToughnessEngine.HitType.BASIC, false), 120),
        "null element/physical hit does not throw NPE");
    check(toughness.snapshot(51, 120).current() == 400.0, "null element/physical hit depletes normally");
    check(toughness.hit(51, new ToughnessEngine.Hit(4, 0, 1, 10, "   ", "", ToughnessEngine.HitType.BASIC, false), 130),
        "blank element/physical hit accepted");
    check(toughness.snapshot(51, 130).current() == 300.0, "blank element/physical hit depletes normally");

    var armoredFireImmune = ToughnessEngine.fixture(
        policy, 52, 500, true, Map.of("TG_ElementalDmgRate_FIRE", "0.0", "TG_SetArmor", "50"));
    check(!armoredFireImmune.hit(
            52, new ToughnessEngine.Hit(1, 0, 1, 10, "FIRE", "NONE", ToughnessEngine.HitType.SKILL, false), 100),
        "immune hit with TG_SetArmor > 0 must not deal 0.1 floor toughness loss");
    check(armoredFireImmune.snapshot(52, 100).current() == 500.0,
        "immune target with TG_SetArmor=50 preserves full toughness");

    var tmpDir = java.nio.file.Files.createTempDirectory("phase-c-tower-weight-");
    var dbPath = tmpDir.resolve("npc.sqlite");
    try (var db = new Database(dbPath.toString())) {
      try (var conn = db.open(); var stmt = conn.createStatement()) {
        stmt.execute("CREATE TABLE Npc (row_id INTEGER, Id TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
        stmt.execute("INSERT INTO Npc VALUES (1, 'TestTowerMob', 'Monster', 'false', 'Ai_Mob', '1')");
      }
      NpcClassifier.bindDatabase(db);
      var waveChoices = ChaosTower.class.getDeclaredMethod("waveChoices", List.class, java.util.function.Predicate.class);
      waveChoices.setAccessible(true);
      var entries = List.of(
          new SdbSectorReader.WaveEntry(0, "TestTowerMob", Double.POSITIVE_INFINITY, "(0,0,0)"),
          new SdbSectorReader.WaveEntry(1, "TestTowerMob", Double.NEGATIVE_INFINITY, "(0,0,0)"),
          new SdbSectorReader.WaveEntry(2, "TestTowerMob", Double.NaN, "(0,0,0)"),
          new SdbSectorReader.WaveEntry(3, "TestTowerMob", 0.0, "(0,0,0)"),
          new SdbSectorReader.WaveEntry(4, "TestTowerMob", -1.0, "(0,0,0)"),
          new SdbSectorReader.WaveEntry(5, "TestTowerMob", 2.5, "(0,0,0)"));
      var filtered = (List<?>) waveChoices.invoke(null, entries, (java.util.function.Predicate<String>) id -> true);
      check(filtered.size() == 1, "non-finite and non-positive ChaosTower wave rates filtered out");
    } finally {
      NpcClassifier.bindDatabase(null);
      java.nio.file.Files.deleteIfExists(dbPath);
      java.nio.file.Files.deleteIfExists(tmpDir);
    }
  }
}
