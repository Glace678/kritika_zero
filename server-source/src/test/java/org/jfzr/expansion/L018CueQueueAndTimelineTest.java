// 【模块职责】回归验证 L018 过场去重队列、断线重连演出锁释放及多轨 removals 时间轴投影与 120,000ms 封顶保护。
// 【上游入口与下游输出】独立运行校验 L018CueQueueManager、L018CutsceneLockManager_PR874 与 L018MultiLaneTimelineProjector。
// 【线程模型与不变量】单 JVM 纯内存可控时钟测试；零数据库与网络依赖，所有断言失败即抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L018 队列或时间轴规则后复跑本测试，保留去重、解锁与封顶回归。

package org.jfzr.expansion;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.expansion.l018.L018CueQueueManager;
import org.jfzr.expansion.l018.L018CueQueueManager.CueStatus;
import org.jfzr.expansion.l018.L018CueQueueManager.EnqueueOutcome;
import org.jfzr.expansion.l018.L018CueQueueManager.QueuedCue;
import org.jfzr.expansion.l018.L018CueQueueManager.ReconnectSummary;
import org.jfzr.expansion.l018.L018CutsceneLockManager_PR874;
import org.jfzr.expansion.l018.L018MultiLaneTimelineProjector;
import org.jfzr.expansion.l018.L018MultiLaneTimelineProjector.ProjectedTimeline;
import org.jfzr.expansion.l018.L018MultiLaneTimelineProjector.TimelineFrame;
import org.jfzr.world.quest.QuestCinematicDispatcher.DispatchCue;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class L018CueQueueAndTimelineTest {
  private static final long CHAR_ID = 1001L;
  private static final String RUN_A = "run-ep04-001";
  private static final String RUN_B = "run-ep04-002";

  private static final class MutableClock extends Clock {
    private final AtomicLong millis;

    private MutableClock(long initialMillis) {
      this.millis = new AtomicLong(initialMillis);
    }

    void advanceMillis(long delta) {
      millis.addAndGet(delta);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }
  }

  private L018CueQueueAndTimelineTest() {}

  public static void main(String[] args) throws Exception {
    testDeduplicationAndFifoSerialDispatch();
    testDisconnectAndReconnectRecovery();
    testExpiredTownCueDiscardedOnReconnect();
    testThrowingDispatcherDoesNotLeakLock();
    testAsSinkDeliversExactlyOnceIncludingQueuedPromotion();
    testConcurrentDisconnectReconnectNoLockLeak();
    testTtlExpirationAutoReleasesLockAndUnblocksQueue();
    testTownRepeatableQuestRetriggersAfterShortTtlAndDisconnectEvictsEmptyState();
    testQueueCapacityLimitAndIterativeFailureDelivery();
    testSingleLaneAndMultiLaneTimelineProjection();
    testTimelineDurationClampedAt120Seconds();
    testInvalidRemovalsAndNegativePositionRejected();
    System.out.println("PASS L018CueQueueAndTimelineTest");
  }

  private static void testDeduplicationAndFifoSerialDispatch() {
    var clock = new MutableClock(1_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var dispatched = new ArrayList<QueuedCue>();
    var queue = new L018CueQueueManager(lockManager, dispatched::add, clock, 60_000L);

    var killCue = new DispatchCue("Q_EP04_01", When.KILL_NPC, "F_WARRIOR", "CD_KILL_BOSS", "");
    var enterCue = new DispatchCue("Q_EP04_01", When.ENTER_SECTOR, "F_WARRIOR", "CD_ENTER_S2", "");
    var clearCue = new DispatchCue("Q_EP04_01", When.CLEAR_SECTOR, "F_WARRIOR", "CD_CLEAR_S2", "Movie/S2.bik");
    var hiddenNpcCue = new DispatchCue("Q_EP04_HIDDEN", When.KILL_NPC, "F_WARRIOR", "CD_HIDDEN_NPC", "");

    // Repeated KILL_NPC in same run -> dispatched once, duplicates rejected.
    need(queue.enqueue(CHAR_ID, RUN_A, killCue) == EnqueueOutcome.DISPATCHED, "first kill cue dispatches");
    need(queue.enqueue(CHAR_ID, RUN_A, killCue) == EnqueueOutcome.DUPLICATE, "duplicate kill cue ignored");
    need(dispatched.size() == 1, "only one cue dispatched initially");
    need(lockManager.isLocked(CHAR_ID), "combat cutscene acquires lock");

    // Queue ENTER_SECTOR, CLEAR_SECTOR, and hidden NPC trigger + duplicates while in-flight.
    need(queue.enqueue(CHAR_ID, RUN_A, enterCue) == EnqueueOutcome.QUEUED, "enter cue queued");
    need(queue.enqueue(CHAR_ID, RUN_A, enterCue) == EnqueueOutcome.DUPLICATE, "duplicate enter cue ignored");
    need(queue.enqueue(CHAR_ID, RUN_A, clearCue) == EnqueueOutcome.QUEUED, "clear cue queued");
    need(queue.enqueue(CHAR_ID, RUN_A, clearCue) == EnqueueOutcome.DUPLICATE, "duplicate clear cue ignored");
    need(queue.enqueue(CHAR_ID, RUN_A, hiddenNpcCue) == EnqueueOutcome.QUEUED, "hidden npc cue queued");
    need(queue.enqueue(CHAR_ID, RUN_A, hiddenNpcCue) == EnqueueOutcome.DUPLICATE, "duplicate hidden npc ignored");
    need(dispatched.size() == 1, "still strictly serial while first cue is in flight");

    // Drain strictly in FIFO order.
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete kill cue");
    need(dispatched.size() == 2 && "CD_ENTER_S2".equals(dispatched.get(1).key().scriptId()), "enter cue second");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete enter cue");
    need(dispatched.size() == 3 && "CD_CLEAR_S2".equals(dispatched.get(2).key().scriptId()), "clear cue third");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete clear cue");
    need(dispatched.size() == 4 && "CD_HIDDEN_NPC".equals(dispatched.get(3).key().scriptId()), "hidden npc fourth");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete hidden npc cue");
    need(!lockManager.isLocked(CHAR_ID), "lock released after queue drains");

    // New dungeon run allows the same quest/script to trigger again.
    need(queue.enqueue(CHAR_ID, RUN_B, killCue) == EnqueueOutcome.DISPATCHED, "new run dispatches again");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete new run cue");
    need(!lockManager.isLocked(CHAR_ID), "lock released after new run");
  }

  private static void testDisconnectAndReconnectRecovery() {
    var clock = new MutableClock(2_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var dispatched = new ArrayList<QueuedCue>();
    var queue = new L018CueQueueManager(lockManager, dispatched::add, clock, 60_000L);

    var combatActive = new DispatchCue("Q_STAGE_01", When.CLEAR_SECTOR, "F_WARRIOR", "CD_COMBAT_1", "");
    var combatQueued = new DispatchCue("Q_STAGE_02", When.KILL_NPC, "F_WARRIOR", "CD_COMBAT_2", "");
    var townHint = new DispatchCue("Q_TOWN_01", When.COMPLETED, "F_WARRIOR", "CD_TOWN_HINT", "");

    need(queue.enqueue(CHAR_ID, RUN_A, combatActive, true) == EnqueueOutcome.DISPATCHED, "combat active dispatched");
    need(lockManager.isLocked(CHAR_ID), "combat cutscene holds invincibility lock");
    need(queue.enqueue(CHAR_ID, RUN_A, combatQueued, true) == EnqueueOutcome.QUEUED, "combat queued");
    need(queue.enqueue(CHAR_ID, "", townHint, false) == EnqueueOutcome.QUEUED, "town hint queued");

    // Disconnect immediately releases lock and marks all unfinished cues RECOVERABLE.
    List<QueuedCue> recoverable = queue.onDisconnect(CHAR_ID);
    need(!lockManager.isLocked(CHAR_ID), "disconnect must 100% release cutscene lock");
    need(recoverable.size() == 3, "all 3 unfinished cues marked recoverable");
    for (QueuedCue cue : recoverable) {
      need(cue.status() == CueStatus.RECOVERABLE, "expected RECOVERABLE status");
    }

    // Reconnect discards combat cutscenes and recovers only the town non-combat hint.
    clock.advanceMillis(5_000L);
    ReconnectSummary summary = queue.onReconnect(CHAR_ID);
    need(summary.lockReleased(), "reconnect confirms lock released");
    need(!lockManager.isLocked(CHAR_ID), "no stale combat lock after reconnect");
    need(summary.discardedCount() == 2, "both combat cutscenes discarded on reconnect");
    need(summary.recoveredCues().size() == 1, "only town non-combat hint recovered");
    need("CD_TOWN_HINT".equals(summary.recoveredCues().getFirst().key().scriptId()), "recovered town hint script");
    need(dispatched.size() == 2 && "CD_TOWN_HINT".equals(dispatched.get(1).key().scriptId()),
        "town hint dispatched on reconnect");

    // Complete recovered town hint and verify subsequent combat cue works without stuck lock.
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete recovered town hint");
    var nextCombat = new DispatchCue("Q_STAGE_03", When.ENTER_SECTOR, "F_WARRIOR", "CD_NEXT_COMBAT", "");
    need(queue.enqueue(CHAR_ID, RUN_B, nextCombat, true) == EnqueueOutcome.DISPATCHED, "subsequent op succeeds");
    need(lockManager.isLocked(CHAR_ID), "new combat cue acquires lock normally");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete subsequent combat cue");
    need(!lockManager.isLocked(CHAR_ID), "lock released cleanly");
  }

  private static void testExpiredTownCueDiscardedOnReconnect() {
    var clock = new MutableClock(3_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var dispatched = new ArrayList<QueuedCue>();
    var queue = new L018CueQueueManager(lockManager, dispatched::add, clock, 10_000L);

    var activeCombat = new DispatchCue("Q_STAGE_09", When.ENTER_SECTOR, "M_ROGUE", "CD_ENTER_9", "");
    var townHint = new DispatchCue("Q_TOWN_09", When.ACCEPTED, "M_ROGUE", "CD_TOWN_EXPIRED", "");
    queue.enqueue(CHAR_ID, RUN_A, activeCombat, true);
    queue.enqueue(CHAR_ID, "", townHint, false);

    queue.onDisconnect(CHAR_ID);
    need(!lockManager.isLocked(CHAR_ID), "lock released on disconnect");
    clock.advanceMillis(15_000L);

    ReconnectSummary summary = queue.onReconnect(CHAR_ID);
    need(summary.discardedCount() == 2, "combat + expired town hint both discarded");
    need(summary.recoveredCues().isEmpty(), "no expired cues recovered");
    need(!lockManager.isLocked(CHAR_ID), "no lock after expired reconnect");
  }

  private static void testThrowingDispatcherDoesNotLeakLock() {
    var clock = new MutableClock(4_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var failFirst = new AtomicBoolean(true);
    var delivered = new ArrayList<String>();
    var queue = new L018CueQueueManager(lockManager, cue -> {
      if (failFirst.compareAndSet(true, false)) {
        throw new IllegalStateException("simulated sink failure");
      }
      delivered.add(cue.key().scriptId());
    }, clock, 60_000L);

    var first = new DispatchCue("Q_ERR_1", When.KILL_NPC, "F_WARRIOR", "CD_FAIL_1", "");
    var second = new DispatchCue("Q_ERR_2", When.KILL_NPC, "F_WARRIOR", "CD_OK_2", "");
    queue.enqueue(CHAR_ID, RUN_A, first, true);
    need(!lockManager.isLocked(CHAR_ID), "throwing sink must not leak cutscene lock");

    queue.enqueue(CHAR_ID, RUN_A, second, true);
    need(delivered.size() == 1 && "CD_OK_2".equals(delivered.getFirst()), "subsequent cue dispatches");
    queue.completeCurrent(CHAR_ID);
    need(!lockManager.isLocked(CHAR_ID), "lock released after second cue");
  }

  private static void testAsSinkDeliversExactlyOnceIncludingQueuedPromotion() {
    var clock = new MutableClock(4_500_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var baseDispatched = new ArrayList<String>();
    var downstreamEmitted = new ArrayList<String>();
    var queue = new L018CueQueueManager(lockManager, cue -> baseDispatched.add(cue.key().scriptId()), clock, 60_000L);
    QuestCinematicSink sink =
        queue.asSink(ctx -> RUN_A, (ctx, cue) -> downstreamEmitted.add(cue.scriptId()));
    var character = new CharacterDao.Character(
        CHAR_ID, 1L, 0, "SinkHero", 27, 20, 0L, 0L, 0L, new int[0], new int[0]);
    var ctx = new QuestCinematicSink.Context(null, null, character, true);

    var first = new DispatchCue("Q_SINK_1", When.ENTER_SECTOR, "F_WARRIOR", "CD_SINK_1", "");
    var second = new DispatchCue("Q_SINK_2", When.CLEAR_SECTOR, "F_WARRIOR", "CD_SINK_2", "");

    sink.emit(ctx, first);
    need(baseDispatched.isEmpty(), "asSink must not double-dispatch via base dispatcher");
    need(downstreamEmitted.equals(List.of("CD_SINK_1")), "first cue delivered to downstream exactly once");
    need(lockManager.isLocked(CHAR_ID), "combat cue via asSink acquires lock");

    // Duplicate ignored; second cue queued without premature downstream delivery.
    sink.emit(ctx, first);
    sink.emit(ctx, second);
    need(downstreamEmitted.equals(List.of("CD_SINK_1")), "queued second cue must wait for completion");

    // Completing first cue promotes second cue and delivers to downstream exactly once.
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete first asSink cue");
    need(baseDispatched.isEmpty(), "promoted asSink cue must not hit base dispatcher");
    need(downstreamEmitted.equals(List.of("CD_SINK_1", "CD_SINK_2")),
        "queued promotion must invoke downstream exactly once");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete second asSink cue");
    need(!lockManager.isLocked(CHAR_ID), "lock released after second asSink cue");
  }

  private static void testConcurrentDisconnectReconnectNoLockLeak() throws Exception {
    var clock = new MutableClock(5_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var delivered = Collections.synchronizedList(new ArrayList<String>());
    var queue = new L018CueQueueManager(lockManager, cue -> delivered.add(cue.key().scriptId()), clock, 60_000L);

    // Direct reconnect without prior disconnect must still clear stale inFlight combat cue & lock.
    var staleCombat = new DispatchCue("Q_STALE", When.ENTER_SECTOR, "F_WARRIOR", "CD_STALE", "");
    need(queue.enqueue(CHAR_ID, RUN_A, staleCombat, true) == EnqueueOutcome.DISPATCHED, "stale combat dispatched");
    need(lockManager.isLocked(CHAR_ID), "stale combat holds lock");
    ReconnectSummary directReconnect = queue.onReconnect(CHAR_ID);
    need(directReconnect.discardedCount() == 1, "stale inFlight combat discarded on direct reconnect");
    need(!lockManager.isLocked(CHAR_ID), "direct reconnect releases stale combat lock");
    need(queue.inFlight(CHAR_ID).isEmpty(), "no stale inFlight after direct reconnect");

    // High-concurrency race stress: enqueue vs onDisconnect vs onReconnect.
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      int iterations = 150;
      var start = new CountDownLatch(1);
      var counter = new AtomicInteger();
      Runnable enqueuer = () -> {
        awaitQuietly(start);
        for (int i = 0; i < iterations; i++) {
          int id = counter.incrementAndGet();
          var cue = new DispatchCue("Q_RACE_" + id, When.KILL_NPC, "F_WARRIOR", "CD_RACE_" + id, "");
          queue.enqueue(CHAR_ID, "run-race-" + id, cue, true);
        }
      };
      Runnable disconnector = () -> {
        awaitQuietly(start);
        for (int i = 0; i < iterations; i++) {
          queue.onDisconnect(CHAR_ID);
          queue.onReconnect(CHAR_ID);
        }
      };
      var f1 = pool.submit(enqueuer);
      var f2 = pool.submit(enqueuer);
      var f3 = pool.submit(disconnector);
      var f4 = pool.submit(disconnector);
      start.countDown();
      f1.get(10, TimeUnit.SECONDS);
      f2.get(10, TimeUnit.SECONDS);
      f3.get(10, TimeUnit.SECONDS);
      f4.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    queue.onDisconnect(CHAR_ID);
    need(!lockManager.isLocked(CHAR_ID), "no active lock leaked after disconnect");
    queue.onReconnect(CHAR_ID);
    need(!lockManager.isLocked(CHAR_ID), "no active lock leaked after final reconnect");
    need(lockManager.activeLockCount() == 0, "zero active locks remaining");
  }

  private static void testTtlExpirationAutoReleasesLockAndUnblocksQueue() {
    var clock = new MutableClock(6_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var dispatched = new ArrayList<String>();
    var queue = new L018CueQueueManager(lockManager, cue -> dispatched.add(cue.key().scriptId()), clock, 60_000L);

    var first = new DispatchCue("Q_TTL_1", When.ENTER_SECTOR, "F_WARRIOR", "CD_TTL_1", "");
    var second = new DispatchCue("Q_TTL_2", When.CLEAR_SECTOR, "F_WARRIOR", "CD_TTL_2", "");
    var third = new DispatchCue("Q_TTL_3", When.KILL_NPC, "F_WARRIOR", "CD_TTL_3", "");

    need(queue.enqueue(CHAR_ID, RUN_A, first, true) == EnqueueOutcome.DISPATCHED, "first TTL cue dispatched");
    need(queue.enqueue(CHAR_ID, RUN_A, second, true) == EnqueueOutcome.QUEUED, "second TTL cue queued");
    need(lockManager.isLocked(CHAR_ID), "lock acquired for first cue");

    // Advance clock past DEFAULT_LOCK_TIMEOUT_MS (120s).
    clock.advanceMillis(L018CutsceneLockManager_PR874.DEFAULT_LOCK_TIMEOUT_MS + 1L);
    need(queue.inFlight(CHAR_ID).isEmpty(), "inFlight must lazily reclaim expired cue");
    need(!lockManager.isLocked(CHAR_ID), "expired combat lock must be auto-released");

    // Enqueueing third cue promotes pending second cue in FIFO order and queues third.
    need(queue.enqueue(CHAR_ID, RUN_A, third, true) == EnqueueOutcome.QUEUED, "third queued behind promoted second");
    need(dispatched.equals(List.of("CD_TTL_1", "CD_TTL_2")), "second cue promoted after first expired");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete second cue");
    need(dispatched.equals(List.of("CD_TTL_1", "CD_TTL_2", "CD_TTL_3")), "third cue promoted");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete third cue");
    need(!lockManager.isLocked(CHAR_ID), "lock cleanly released");
  }

  private static void testTownRepeatableQuestRetriggersAfterShortTtlAndDisconnectEvictsEmptyState() {
    var clock = new MutableClock(7_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var dispatched = new ArrayList<String>();
    var queue = new L018CueQueueManager(
        lockManager, cue -> dispatched.add(cue.key().scriptId()), clock, 60_000L, 5_000L, 16);

    var townDaily = new DispatchCue("Q_TOWN_DAILY", When.ACCEPTED, "F_WARRIOR", "CD_TOWN_DAILY", "");
    need(queue.enqueue(CHAR_ID, "", townDaily, false) == EnqueueOutcome.DISPATCHED, "first town trigger");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete first town trigger");
    need(queue.enqueue(CHAR_ID, "", townDaily, false) == EnqueueOutcome.DUPLICATE,
        "within short TTL window duplicate suppressed");

    clock.advanceMillis(5_001L);
    need(queue.enqueue(CHAR_ID, "", townDaily, false) == EnqueueOutcome.DISPATCHED,
        "repeatable town quest re-triggers after short TTL expires");
    need(queue.completeCurrent(CHAR_ID).isPresent(), "complete second town trigger");
    need(dispatched.equals(List.of("CD_TOWN_DAILY", "CD_TOWN_DAILY")), "town quest dispatched twice");

    // Empty state cleaned up on disconnect.
    need(queue.trackedCharacterCount() == 1, "character tracked before disconnect");
    need(queue.onDisconnect(CHAR_ID).isEmpty(), "no recoverable cues when idle");
    need(queue.trackedCharacterCount() == 0, "empty character state evicted on disconnect");
  }

  private static void testQueueCapacityLimitAndIterativeFailureDelivery() {
    var clock = new MutableClock(8_000_000L);
    var lockManager = new L018CutsceneLockManager_PR874(clock);
    var failCount = new AtomicInteger();
    var queue = new L018CueQueueManager(lockManager, cue -> {
      failCount.incrementAndGet();
      throw new IllegalStateException("always fail");
    }, clock, 60_000L, 10_000L, 3);

    // First verify capacity limit while normal first cue is inFlight.
    var holdLockManager = new L018CutsceneLockManager_PR874(clock);
    var holdQueue = new L018CueQueueManager(holdLockManager, cue -> {}, clock, 60_000L, 10_000L, 2);
    need(holdQueue.enqueue(CHAR_ID, RUN_A, new DispatchCue("Q_CAP_0", When.KILL_NPC, "F_WARRIOR", "CD_0", ""))
        == EnqueueOutcome.DISPATCHED, "cap 0 dispatched");
    need(holdQueue.enqueue(CHAR_ID, RUN_A, new DispatchCue("Q_CAP_1", When.KILL_NPC, "F_WARRIOR", "CD_1", ""))
        == EnqueueOutcome.QUEUED, "cap 1 queued");
    need(holdQueue.enqueue(CHAR_ID, RUN_A, new DispatchCue("Q_CAP_2", When.KILL_NPC, "F_WARRIOR", "CD_2", ""))
        == EnqueueOutcome.QUEUED, "cap 2 queued");
    need(holdQueue.enqueue(CHAR_ID, RUN_A, new DispatchCue("Q_CAP_3", When.KILL_NPC, "F_WARRIOR", "CD_3", ""))
        == EnqueueOutcome.QUEUE_FULL, "cap 3 rejected as QUEUE_FULL");

    // Iterative failure drain across queued disconnected items -> no stack overflow, no lock leak.
    var largeQueue = new L018CueQueueManager(lockManager, cue -> {
      failCount.incrementAndGet();
      throw new IllegalStateException("boom");
    }, clock, 60_000L, 10_000L, 64);
    largeQueue.enqueue(CHAR_ID, "", new DispatchCue("Q_INIT", When.ACCEPTED, "F_WARRIOR", "CD_INIT", ""), false);
    // Re-use a fresh disconnected character with 40 queued non-combat cues that all throw on reconnect.
    long failChar = 2002L;
    var okFirst = new AtomicBoolean(true);
    var iterQueue = new L018CueQueueManager(lockManager, cue -> {
      if (okFirst.compareAndSet(true, false)) {
        return;
      }
      failCount.incrementAndGet();
      throw new IllegalStateException("iterative failure");
    }, clock, 60_000L, 10_000L, 64);
    iterQueue.enqueue(failChar, "", new DispatchCue("Q_HOLD", When.ACCEPTED, "F_WARRIOR", "CD_HOLD", ""), false);
    for (int i = 0; i < 40; i++) {
      iterQueue.enqueue(failChar, "", new DispatchCue("Q_F_" + i, When.ACCEPTED, "F_WARRIOR", "CD_F_" + i, ""), false);
    }
    int before = failCount.get();
    iterQueue.completeCurrent(failChar);
    need(failCount.get() - before == 40, "all 40 failing cues drained iteratively");
    need(iterQueue.inFlight(failChar).isEmpty(), "queue empty after iterative drain");
    need(!lockManager.isLocked(failChar), "no lock leaked after iterative failure drain");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void testSingleLaneAndMultiLaneTimelineProjection() {
    // Single-lane backward compatibility
    List<Line> singleLane = List.of(
        line("NPC_KAHLEN", 1, "TXT_1", 4.0f, List.of(), List.of()),
        line("NPC_KAHLEN", 1, "TXT_2", 3.5f, List.of(), List.of()));
    ProjectedTimeline single = L018MultiLaneTimelineProjector.project("Q_SINGLE", "CD_SINGLE", singleLane, "F_WARRIOR");
    need(!single.multiLane(), "single-lane flagged false");
    need(single.timed(), "single-lane without removals and duration>0 must be timed");
    need(!single.clamped(), "single-lane not clamped");
    need(single.totalDurationMs() == 7_500L, "single-lane total duration 7500ms");
    need(single.frames().size() == 2, "two single-lane frames");
    need(single.frames().get(0).authoredIndex() == 0 && single.frames().get(0).startMs() == 0L
        && single.frames().get(0).endMs() == 4_000L, "frame 0 timing");
    need(single.frames().get(1).authoredIndex() == 1 && single.frames().get(1).startMs() == 4_000L
        && single.frames().get(1).endMs() == 7_500L, "frame 1 timing");
    need(single.frames().get(0).activeLanes().equals(Set.of(1)), "single-lane active set");

    // Multi-lane (1/3/1/3/1) + explicit removals + 3-tier class variant selection (authored order only!)
    var baseVariant = new Variant(
        "F_WARRIOR", "TXT_WARRIOR_BASE", "TELLER_BASE", "SFX_B3", "PORTRAIT_B3", "NORMAL", "DEFAULT");
    List<Line> multiLane = List.of(
        line("NPC_A", 1, "TXT_1", 4.0f, List.of(), List.of()),
        line("NPC_B", 3, "TXT_2", 4.0f, List.of(), List.of()),
        new Line("NPC_A", 1, "TXT_3_BASE", List.of(baseVariant), "PORTRAIT_1", "SFX_1",
            4.0f, List.of(1), "THINK", "FADE"),
        line("NPC_B", 3, "TXT_4", 4.0f, List.of(3), List.of()),
        line("NPC_A", 1, "TXT_5", 4.0f, List.of(1, 3), List.of()));

    ProjectedTimeline projected = L018MultiLaneTimelineProjector.project(
        "Q_MULTI_37", "CD_MULTI_13131", multiLane, "f_warrior_02", "F_WARRIOR");
    ProjectedTimeline repeated = L018MultiLaneTimelineProjector.project(
        "Q_MULTI_37", "CD_MULTI_13131", multiLane, "f_warrior_02", "F_WARRIOR");
    need(projected.equals(repeated), "projection must be deterministic");
    need(projected.multiLane(), "multi-lane detected");
    need(!projected.timed(), "multi-lane must NOT fabricate absolute timeline");
    need(!projected.clamped(), "untimed multi-lane not clamped");
    need(projected.totalDurationMs() == 0L, "multi-lane must not accumulate totalDurationMs");
    need(projected.frames().size() == 5, "all 5 authored steps preserved");

    TimelineFrame frame2 = projected.frames().get(2);
    need(frame2.authoredIndex() == 2 && frame2.lane() == 1 && !frame2.timed(), "frame 2 untimed authored step");
    need(frame2.startMs() == -1L && frame2.endMs() == -1L && frame2.authoredSeconds() == 4.0f,
        "frame 2 preserves authoredSeconds without absolute timing");
    need(frame2.removedLanes().equals(List.of(1)), "frame 2 removals preserved");
    need(frame2.activeLanes().equals(Set.of(1, 3)), "frame 2 active lanes");
    need("TELLER_BASE".equals(frame2.speaker()) && "TXT_WARRIOR_BASE".equals(frame2.text()),
        "3-tier base class variant resolved");
    need("THINK".equals(frame2.bubble()) && "FADE".equals(frame2.animation()),
        "baseline bubble and animation preserved through 3-tier merge");

    TimelineFrame frame4 = projected.frames().get(4);
    need(frame4.authoredIndex() == 4 && frame4.lane() == 1, "frame 4 authored index & lane");
    need(frame4.removedLanes().equals(List.of(1, 3)), "frame 4 multi removals preserved");
    need(frame4.activeLanes().equals(Set.of(1)), "frame 4 active lanes after removing 1 and 3");
  }

  private static void testTimelineDurationClampedAt120Seconds() {
    var longSingleLane = new ArrayList<Line>();
    for (int i = 0; i < 40; i++) {
      longSingleLane.add(line("NPC_1", 1, "TXT_" + i, 4.0f, List.of(), List.of()));
    }
    ProjectedTimeline clamped = L018MultiLaneTimelineProjector.project(
        "Q_LONG_SINGLE", "CD_LONG_160S", longSingleLane, "");
    need(!clamped.multiLane() && clamped.timed(), "long single-lane script is timed");
    need(clamped.clamped(), "160s single-lane script must be clamped");
    need(clamped.totalDurationMs() == L018MultiLaneTimelineProjector.MAX_DURATION_MS,
        "total duration capped at 120,000ms");
    need(clamped.frames().size() == 30, "30 x 4s fits in 120,000ms");
    need(clamped.frames().getLast().endMs() == 120_000L, "last frame ends at 120,000ms");

    // Partial-frame boundary clamp on single-lane: 60s + 58s + 5s -> last frame clamped to [118000, 120000]
    List<Line> partialBoundary = List.of(
        line("NPC_1", 1, "TXT_A", 60.0f, List.of(), List.of()),
        line("NPC_1", 1, "TXT_B", 58.0f, List.of(), List.of()),
        line("NPC_1", 1, "TXT_C", 5.0f, List.of(), List.of()));
    ProjectedTimeline partial = L018MultiLaneTimelineProjector.project(
        "Q_BOUNDARY", "CD_BOUNDARY", partialBoundary, "");
    need(partial.timed() && partial.clamped(), "partial boundary must be timed and clamped");
    need(partial.totalDurationMs() == 120_000L, "partial boundary capped at 120,000ms");
    need(partial.frames().size() == 3, "partial third frame included up to cap");
    TimelineFrame last = partial.frames().get(2);
    need(last.startMs() == 118_000L && last.endMs() == 120_000L && last.durationMs() == 2_000L,
        "partial frame clamped to remaining 2000ms");
  }

  private static void testInvalidRemovalsAndNegativePositionRejected() {
    // 1. Negative lane position rejected
    assertIllegalArgument(
        () -> L018MultiLaneTimelineProjector.project(
            "Q_NEG_POS", "CD_NEG_POS", List.of(line("NPC", -1, "TXT", 4.0f, List.of(), List.of()))),
        "negative lane position");

    // 2. Removal referencing inactive lane rejected
    assertIllegalArgument(
        () -> L018MultiLaneTimelineProjector.project(
            "Q_INACTIVE_REM",
            "CD_INACTIVE_REM",
            List.of(
                line("NPC_1", 1, "TXT_1", 4.0f, List.of(), List.of()),
                line("NPC_2", 2, "TXT_2", 4.0f, List.of(3), List.of()))),
        "removal referencing inactive lane");

    // 3. Excessive removals (> MAX_CUES) rejected
    var excessiveRemovals = new ArrayList<Integer>();
    for (int i = 0; i <= L018MultiLaneTimelineProjector.MAX_CUES; i++) {
      excessiveRemovals.add(1);
    }
    assertIllegalArgument(
        () -> L018MultiLaneTimelineProjector.project(
            "Q_EXCESS_REM",
            "CD_EXCESS_REM",
            List.of(
                line("NPC_1", 1, "TXT_1", 4.0f, List.of(), List.of()),
                line("NPC_1", 1, "TXT_2", 4.0f, excessiveRemovals, List.of()))),
        "excessive removals");

    // 4. Single-lane with zero duration must fall back to untimed authored order
    ProjectedTimeline zeroDur = L018MultiLaneTimelineProjector.project(
        "Q_ZERO", "CD_ZERO", List.of(line("NPC_1", 1, "TXT_0", 0.0f, List.of(), List.of())));
    need(!zeroDur.timed() && zeroDur.totalDurationMs() == 0L,
        "zero-duration script must not produce absolute timing window");
  }

  private static void assertIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static Line line(
      String teller,
      int position,
      String text,
      float seconds,
      List<Integer> removals,
      List<Variant> variants) {
    return new Line(teller, position, text, variants, "PORTRAIT_" + position, "SFX_" + position,
        seconds, removals, "NORMAL", "DEFAULT");
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L018 test failed: " + message);
    }
  }
}
