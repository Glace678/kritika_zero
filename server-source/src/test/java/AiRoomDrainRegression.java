// 【职责】真实 JVM 线程核查：最后一只怪离场后不再空转，下次登记仍能恢复原定时器。
// 【输入输出】仅新建自有 AI 练习房与三个普通怪物，观察本进程创建的工作线程。
// 【不变量】不改战斗参数，不访问游戏客户端、数据库或常驻进程。
// 【复核】从既有 PhaseCCombatAiRegression --ordinary-ai 入口执行。
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;

final class AiRoomDrainRegression {
  static void verify() throws Exception {
    removedMembershipCannotDeliver(false);
    removedMembershipCannotDeliver(true);
    preservesLatestObservation();
    wallClockEventsDoNotFreezeMonotonicTicks();
    forwardSkewExternalEventsDoNotFreezeManualTicks();
    scheduledTicksAlignToMonotonicHighWaterMark();
    rollbackEventTimestampsPreserveHoldAndCounterWindows();
    terminalActorsDoNotPoll();
    terminalReservationsRearm();
    var observed = new AtomicReference<CountDownLatch>();
    var existing = workers();
    try (var room = new MonsterAiScheduler(20, 1, () -> {
      observed.get().countDown();
      return new MonsterAiScheduler.TargetSnapshot(7, 90, 0, true);
    }, null, null)) {
      room.start();
      var first = register(room, 743, observed, existing);
      require(room.unregister(743) != null, "ordinary removal lost its actor");
      confirmRetired(room, first, "unregister");
      var second = register(room, 744, observed, existing);
      room.clear();
      confirmRetired(room, second, "clear");
      var third = register(room, 745, observed, existing);
      room.stop();
      third.join(3000);
      require(!third.isAlive() && !room.isRunning(), "repopulated worker leaked at shutdown");
    }
    System.out.println("PASS two genuinely drained AI workers and a third ordinary rearm");
  }

  public static void main(String[] args) {
    if (args.length == 1 && "terminal-tokens".equals(args[0])) {
      terminalReservationsRearm();
      return;
    }
    if (args.length != 1 || !(args[0].equals("same") || args[0].equals("replace"))) {
      throw new IllegalArgumentException("Expected same or replace ordinary actor membership");
    }
    removedMembershipCannotDeliver(args[0].equals("same"));
  }

  private static void removedMembershipCannotDeliver(boolean sameBrain) {
    var reference = new AtomicReference<MonsterAiScheduler>();
    var original = new MonsterAiBrain(781, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0);
    var replacement = sameBrain ? original
        : new MonsterAiBrain(781, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0);
    var observed = new java.util.ArrayList<MonsterAiBrain.AiEvent>();
    var sent = new java.util.concurrent.atomic.AtomicInteger();
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(9, 90, 0, true),
        event -> {
          observed.add(event);
          if (observed.size() == 1) {
            replaceDuringObservation(reference.get(), original, replacement, sameBrain);
          }
        }, packet -> sent.incrementAndGet())) {
      reference.set(room);
      room.register(original);
      room.tickOnce(1000);
      int expectedEvents = sameBrain ? 1 : 2;
      int expectedSent = sameBrain ? 0 : 1;
      require(observed.size() == expectedEvents && sent.get() == expectedSent,
          "retired room membership delivered stale work: " + observed.size() + "/" + sent.get());
      require(room.brain(781) == replacement, "replacement identity lost");
    }
    System.out.println("AI_MEMBERSHIP reentrant removal and re-registration suppress stale delivery");
  }

  private static void replaceDuringObservation(MonsterAiScheduler room, MonsterAiBrain previous,
      MonsterAiBrain replacement, boolean sameBrain) {
    room.applyDamage(previous.serial(), 1000, 1001);
    if (sameBrain) {
      room.clear();
    } else {
      require(room.unregister(previous.serial()) == previous, "original membership removal");
    }
    room.register(replacement);
    if (!sameBrain) {
      room.tickOnce(1100);
    }
  }

  static void preservesLatestObservation() {
    for (var tier : MonsterAiBrain.Tier.values()) {
      var target = new AtomicReference<>(new MonsterAiScheduler.TargetSnapshot(7, 400, 0, true));
      try (var reordered = new MonsterAiScheduler(target::get, null, null);
          var ordered = new MonsterAiScheduler(target::get, null, null)) {
        var first = new MonsterAiBrain(700, tier, 0, 0, 300, 1000);
        var second = new MonsterAiBrain(700, tier, 0, 0, 300, 1000);
        reordered.register(first);
        ordered.register(second);
        for (long tick : new long[] {1000, 1300, 1400}) {
          require(reordered.tickOnce(tick).equals(ordered.tickOnce(tick)), "different first three ticks");
        }
        require(first.posX() > 0 && first.state() == MonsterAiBrain.State.APPROACH, "chase setup");
        reordered.tickOnce(1320); // The next in-order tick gets only new movement time.
        require(reordered.tickOnce(1500).equals(ordered.tickOnce(1500))
            && first.posX() == second.posX(), "stale tick charged chase travel a second time: " + tier);
        target.set(MonsterAiScheduler.TargetSnapshot.NONE);
        require(reordered.tickOnce(1390).isEmpty() && first.state() == second.state(),
            "older lost-target observation cancelled the current chase");
      }
    }
    System.out.println("AI_CLOCK distinct normal/elite/boss paths matched monotone control");
  }

  static void wallClockEventsDoNotFreezeMonotonicTicks() {
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 180, 0, true), null, null)) {
      var boss = new MonsterAiBrain(761, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0);
      room.register(boss);
      var enrage = room.applyDamage(761, 600, System.currentTimeMillis());
      require(enrage != null && enrage.toState() == MonsterAiBrain.State.ENRAGE,
          "non-lethal wall-clock hit did not trigger boss enrage");
      room.tickOnce(500);
      var exitEnrage = room.tickOnce(2000);
      require(!exitEnrage.isEmpty() && boss.state() == MonsterAiBrain.State.APPROACH,
          "boss remained frozen in ENRAGE after wall-clock damage: " + boss.state());
      var telegraph = room.tickOnce(2200);
      require(!telegraph.isEmpty() && boss.state() == MonsterAiBrain.State.TELEGRAPH,
          "boss failed to resume telegraph after enrage exit: " + boss.state());
      var attack = room.tickOnce(5000);
      require(!attack.isEmpty() && boss.state() == MonsterAiBrain.State.ATTACK,
          "boss failed to reach ATTACK after wall-clock damage: " + boss.state());
    }
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 180, 0, true), null, null)) {
      var boss = new MonsterAiBrain(762, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0);
      room.register(boss);
      room.tickOnce(100);
      room.tickOnce(400);
      room.tickOnce(500);
      require(boss.isInterruptWindow(), "boss did not open interrupt window");
      var interrupted = room.tryInterrupt(762, System.currentTimeMillis());
      require(interrupted != null && interrupted.toState() == MonsterAiBrain.State.RECOVER
          && boss.isCounterWindow(), "wall-clock tryInterrupt did not enter RECOVER");
      var recovered = room.tickOnce(2000);
      require(!recovered.isEmpty() && boss.state() == MonsterAiBrain.State.APPROACH,
          "boss remained frozen in RECOVER after wall-clock interrupt: " + boss.state());
    }
    System.out.println("AI_CLOCK_DOMAIN wall-clock damage and interrupt do not freeze monotonic ticks");
  }

  static void forwardSkewExternalEventsDoNotFreezeManualTicks() {
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 100, 0, true), null, null)) {
      var mob = new MonsterAiBrain(763, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L);
      room.register(mob);
      var aggro = room.applyDamage(763, 10.0, 600_000L);
      require(aggro != null && aggro.toState() == MonsterAiBrain.State.AGGRO,
          "forward-skew applyDamage did not enter AGGRO");
      var approach = room.tickOnce(500L);
      require(!approach.isEmpty() && mob.state() == MonsterAiBrain.State.APPROACH,
          "forward-skew applyDamage froze manual tickOnce: " + mob.state());
    }
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 180, 0, true), null, null)) {
      var boss = new MonsterAiBrain(764, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0L);
      room.register(boss);
      room.tickOnce(100L);
      room.tickOnce(400L);
      room.tickOnce(500L);
      require(boss.isInterruptWindow(), "boss did not open interrupt window for forward-skew test");
      var interrupted = room.tryInterrupt(764, 600_000L);
      require(interrupted != null && interrupted.toState() == MonsterAiBrain.State.RECOVER
          && boss.isCounterWindow(), "forward-skew tryInterrupt did not enter RECOVER");
      var recovered = room.tickOnce(2000L);
      require(!recovered.isEmpty() && boss.state() == MonsterAiBrain.State.APPROACH,
          "forward-skew tryInterrupt froze manual tickOnce: " + boss.state());
    }
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 100, 0, true), null, null)) {
      var skewed = new MonsterAiBrain(765, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 600_000L);
      room.register(skewed);
      var aggro = room.tickOnce(100L);
      require(!aggro.isEmpty() && skewed.state() == MonsterAiBrain.State.AGGRO,
          "forward-skew register froze manual tickOnce: " + skewed.state());
    }
    System.out.println("AI_CLOCK_SKEW non-wall-clock forward skew does not freeze manual ticks");
  }

  static void scheduledTicksAlignToMonotonicHighWaterMark() throws InterruptedException {
    var target = new AtomicReference<>(MonsterAiScheduler.TargetSnapshot.NONE);
    var approached = new CountDownLatch(1);
    try (var room = new MonsterAiScheduler(
        20L,
        1,
        target::get,
        event -> {
          if (event.serial() == 766 && event.toState() == MonsterAiBrain.State.APPROACH) {
            approached.countDown();
          }
        },
        null)) {
      var mob = new MonsterAiBrain(766, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L);
      room.start();
      room.register(mob);
      room.tickOnce(50_000L);
      target.set(new MonsterAiScheduler.TargetSnapshot(7, 100, 0, true));
      require(approached.await(500L, TimeUnit.MILLISECONDS),
          "scheduled ticks stalled after high-water tickOnce(50_000L): state=" + mob.state());
    }
    System.out.println("AI_CLOCK_HIGHWATER scheduled ticks aligned to monotonic high-water mark");
  }

  static void rollbackEventTimestampsPreserveHoldAndCounterWindows() {
    var normal = new MonsterAiBrain(767, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L);
    normal.tick(1000L, 600.0, 0.0, true);
    var aggro = normal.applyDamage(10.0, 500L);
    require(aggro != null && aggro.toState() == MonsterAiBrain.State.AGGRO,
        "rollback applyDamage did not enter AGGRO");
    require(normal.tick(1050L, 50.0, 0.0, true) == null
        && normal.state() == MonsterAiBrain.State.AGGRO,
        "rollback applyDamage skipped AGGRO_HOLD_MS window");
    var approach = normal.tick(1250L, 50.0, 0.0, true);
    require(approach != null && approach.toState() == MonsterAiBrain.State.APPROACH,
        "normal mob did not enter APPROACH after full AGGRO_HOLD_MS");

    var bossSetHp = new MonsterAiBrain(768, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0L);
    bossSetHp.tick(1000L, 1200.0, 0.0, true);
    bossSetHp.setHp(400.0, 1000.0, 200L);
    require(bossSetHp.state() == MonsterAiBrain.State.ENRAGE, "rollback setHp did not enter ENRAGE");
    require(bossSetHp.tick(1599L, 180.0, 0.0, true) == null
        && bossSetHp.state() == MonsterAiBrain.State.ENRAGE,
        "rollback setHp skipped ENRAGE_HOLD_MS window");
    var exitSetHp = bossSetHp.tick(1600L, 180.0, 0.0, true);
    require(exitSetHp != null && exitSetHp.toState() == MonsterAiBrain.State.APPROACH,
        "boss setHp did not exit ENRAGE at 600ms");

    var bossDmg = new MonsterAiBrain(769, MonsterAiBrain.Tier.BOSS, 0, 0, 1000, 0L);
    bossDmg.tick(1000L, 1200.0, 0.0, true);
    var enrage = bossDmg.applyDamage(600.0, 200L);
    require(enrage != null && enrage.toState() == MonsterAiBrain.State.ENRAGE,
        "rollback applyDamage did not trigger boss ENRAGE");
    require(bossDmg.tick(1599L, 180.0, 0.0, true) == null
        && bossDmg.state() == MonsterAiBrain.State.ENRAGE,
        "rollback applyDamage skipped boss ENRAGE_HOLD_MS window");
    var exitDmg = bossDmg.tick(1600L, 180.0, 0.0, true);
    require(exitDmg != null && exitDmg.toState() == MonsterAiBrain.State.APPROACH,
        "boss applyDamage did not exit ENRAGE at 600ms");

    var bossInt = new MonsterAiBrain(770, MonsterAiBrain.Tier.BOSS, 0, 0, 2000, 0L);
    bossInt.tick(100L, 180.0, 0.0, true);
    bossInt.tick(400L, 180.0, 0.0, true);
    bossInt.tick(500L, 180.0, 0.0, true);
    bossInt.tick(900L, 180.0, 0.0, true);
    require(bossInt.isInterruptWindow(), "boss did not keep interrupt window at 900ms");
    var interrupted = bossInt.tryInterrupt(100L);
    require(interrupted != null && interrupted.toState() == MonsterAiBrain.State.RECOVER
        && bossInt.isCounterWindow(), "rollback tryInterrupt did not enter RECOVER with counter window");
    require(bossInt.tick(2049L, 180.0, 0.0, true) == null
        && bossInt.state() == MonsterAiBrain.State.RECOVER && bossInt.isCounterWindow(),
        "rollback tryInterrupt skipped RECOVER + 500ms counter window");
    var recovered = bossInt.tick(2050L, 180.0, 0.0, true);
    require(recovered != null && recovered.toState() == MonsterAiBrain.State.APPROACH
        && !bossInt.isCounterWindow(),
        "boss did not exit RECOVER after full counter window");
    System.out.println("AI_CLOCK_ROLLBACK rollback timestamps preserve AGGRO/ENRAGE/RECOVER windows");
  }

  static void terminalActorsDoNotPoll() throws InterruptedException {
    var observed = new AtomicReference<CountDownLatch>();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var existing = workers();
    try (var room = new MonsterAiScheduler(20, 1, () -> {
      calls.incrementAndGet();
      observed.get().countDown();
      return new MonsterAiScheduler.TargetSnapshot(7, 90, 0, true);
    }, null, null)) {
      room.start();
      var old = register(room, 746, observed, existing);
      var death = room.applyDamage(746, 500, System.currentTimeMillis());
      require(death != null && death.toState() == MonsterAiBrain.State.DEAD, "last actor did not die");
      confirmRetired(room, old, "last authoritative death");
      int stoppedAt = calls.get();
      require(room.brain(746).isDead() && room.tickOnce(System.currentTimeMillis()).isEmpty(),
          "terminal identity was removed or generated an event");
      require(calls.get() == stoppedAt, "a terminal-only room still requested a target");
      var next = register(room, 747, observed, existing);
      require(next.isAlive() && next != old, "new actor failed to rearm the ordinary timer");
    }
    System.out.println("AI_IDLE terminal state retained; no target sampled; new actor rearmed");
  }

  static void terminalReservationsRearm() {
    for (var tier : MonsterAiBrain.Tier.values()) {
      verifyTerminalReservationTier(tier);
    }
    System.out.println("AI_TERMINAL_RESERVATIONS normal/elite/boss four new windups immediately");
  }

  private static void verifyTerminalReservationTier(MonsterAiBrain.Tier tier) {
    try (var room = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 90, 0, true), null, null)) {
      var oldActors = new MonsterAiBrain[4];
      for (int i = 0; i < oldActors.length; i++) {
        oldActors[i] = new MonsterAiBrain(100 + i, tier, 0, 0, 300, 1000);
        room.register(oldActors[i]);
      }
      room.tickOnce(1000);
      room.tickOnce(1300);
      require(room.tickOnce(1400).stream().filter(e -> e.toState() == MonsterAiBrain.State.TELEGRAPH).count() == 4,
          "precondition four reserved actors");
      // Normal authoritative HP synchronization may close all actors without another scheduler tick.
      for (var actor : oldActors) {
        actor.setHp(0, 300, 1500);
        require(actor.isDead(), "HP terminal setup");
      }
      require(room.tickOnce(1500).isEmpty(), "terminal room generated work");
      for (int i = 0; i < 4; i++) {
        var actor = new MonsterAiBrain(200 + i, tier, 0, 0, 300, 2000);
        actor.tick(2000, 90, 0, true);
        actor.tick(2300, 90, 0, true);
        require(actor.state() == MonsterAiBrain.State.APPROACH, "new wave chase setup");
        room.register(actor);
      }
      long ready = room.tickOnce(2400).stream().filter(e -> e.toState() == MonsterAiBrain.State.TELEGRAPH).count();
      require(ready == 4, "terminal room stranded attack reservations: " + tier + " " + ready);
      require(room.allBrains().stream().filter(b -> b.state() == MonsterAiBrain.State.TELEGRAPH).count() == 4,
          "new reservation budget changed");
    }
  }

  private static Thread register(MonsterAiScheduler room, int serial, AtomicReference<CountDownLatch> observed,
      Set<Thread> existing) throws InterruptedException {
    var called = new CountDownLatch(1);
    observed.set(called);
    room.register(new MonsterAiBrain(serial, MonsterAiBrain.Tier.NORMAL, 0, 0, 300, 0));
    require(called.await(3, TimeUnit.SECONDS), "stocked AI room never called its target supplier");
    var current = workers();
    current.removeAll(existing);
    require(current.size() == 1, "unexpected worker count in an occupied room: " + current.size());
    return current.iterator().next();
  }

  private static void confirmRetired(MonsterAiScheduler room, Thread worker, String action)
      throws InterruptedException {
    worker.join(3000);
    System.out.println("Actual AI worker after " + action + ": alive=" + worker.isAlive());
    require(!worker.isAlive() && room.isRunning(), "drained room kept its polling worker after " + action);
  }

  private static Set<Thread> workers() {
    var result = new HashSet<Thread>();
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("jfzr-monster-ai-")) {
        result.add(thread);
      }
    }
    return result;
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
