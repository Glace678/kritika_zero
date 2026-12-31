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
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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

  public static void main(String[] args) {
    testDeduplicationAndFifoSerialDispatch();
    testDisconnectAndReconnectRecovery();
    testExpiredTownCueDiscardedOnReconnect();
    testThrowingDispatcherDoesNotLeakLock();
    testSingleLaneAndMultiLaneTimelineProjection();
    testTimelineDurationClampedAt120Seconds();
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

  private static void testSingleLaneAndMultiLaneTimelineProjection() {
    // Single-lane backward compatibility
    List<Line> singleLane = List.of(
        line("NPC_KAHLEN", 1, "TXT_1", 4.0f, List.of(), List.of()),
        line("NPC_KAHLEN", 1, "TXT_2", 3.5f, List.of(), List.of()));
    ProjectedTimeline single = L018MultiLaneTimelineProjector.project("Q_SINGLE", "CD_SINGLE", singleLane, "F_WARRIOR");
    need(!single.multiLane(), "single-lane flagged false");
    need(!single.clamped(), "single-lane not clamped");
    need(single.totalDurationMs() == 7_500L, "single-lane total duration 7500ms");
    need(single.frames().size() == 2, "two single-lane frames");
    need(single.frames().get(0).startMs() == 0L && single.frames().get(0).endMs() == 4_000L, "frame 0 timing");
    need(single.frames().get(1).startMs() == 4_000L && single.frames().get(1).endMs() == 7_500L, "frame 1 timing");

    // Multi-lane (1/3/1/3/1) + explicit removals + class variant selection
    var warriorVariant = new Variant(
        "F_WARRIOR", "TXT_WARRIOR_3", "TELLER_WARRIOR", "SFX_W3", "PORTRAIT_W3", "NORMAL", "DEFAULT");
    List<Line> multiLane = List.of(
        line("NPC_A", 1, "TXT_1", 4.0f, List.of(), List.of()),
        line("NPC_B", 3, "TXT_2", 4.0f, List.of(), List.of()),
        line("NPC_A", 1, "TXT_3_BASE", 4.0f, List.of(1), List.of(warriorVariant)),
        line("NPC_B", 3, "TXT_4", 4.0f, List.of(3), List.of()),
        line("NPC_A", 1, "TXT_5", 4.0f, List.of(1, 3), List.of()));

    ProjectedTimeline projected = L018MultiLaneTimelineProjector.project(
        "Q_MULTI_37", "CD_MULTI_13131", multiLane, "F_WARRIOR");
    ProjectedTimeline repeated = L018MultiLaneTimelineProjector.project(
        "Q_MULTI_37", "CD_MULTI_13131", multiLane, "F_WARRIOR");
    need(projected.equals(repeated), "projection must be deterministic");
    need(projected.multiLane(), "multi-lane detected");
    need(!projected.clamped(), "20s script not clamped");
    need(projected.totalDurationMs() == 20_000L, "5 x 4s = 20000ms");
    need(projected.frames().size() == 5, "all 5 frames projected");

    TimelineFrame frame2 = projected.frames().get(2);
    need(frame2.lane() == 1 && frame2.startMs() == 8_000L && frame2.endMs() == 12_000L, "frame 2 lane & timing");
    need(frame2.removedLanes().equals(List.of(1)), "frame 2 removals preserved");
    need("TELLER_WARRIOR".equals(frame2.speaker()) && "TXT_WARRIOR_3".equals(frame2.text()),
        "exact class variant resolved");

    TimelineFrame frame4 = projected.frames().get(4);
    need(frame4.lane() == 1 && frame4.startMs() == 16_000L && frame4.endMs() == 20_000L, "frame 4 lane & timing");
    need(frame4.removedLanes().equals(List.of(1, 3)), "frame 4 multi removals preserved");
  }

  private static void testTimelineDurationClampedAt120Seconds() {
    var longScript = new ArrayList<Line>();
    for (int i = 0; i < 40; i++) {
      int lane = (i % 2 == 0) ? 1 : 3;
      List<Integer> removals = (i > 0 && i % 4 == 0) ? List.of(1, 3) : List.of();
      longScript.add(line("NPC_" + lane, lane, "TXT_" + i, 4.0f, removals, List.of()));
    }
    ProjectedTimeline clamped = L018MultiLaneTimelineProjector.project(
        "Q_LONG_MULTI", "CD_LONG_160S", longScript, "");
    need(clamped.multiLane(), "long script is multi-lane");
    need(clamped.clamped(), "160s script must be clamped");
    need(clamped.totalDurationMs() == L018MultiLaneTimelineProjector.MAX_DURATION_MS,
        "total duration capped at 120,000ms");
    need(clamped.frames().size() == 30, "30 x 4s fits in 120,000ms");
    need(clamped.frames().getLast().endMs() == 120_000L, "last frame ends at 120,000ms");

    // Partial-frame boundary clamp: 118s + 5s -> last frame clamped to [118000, 120000]
    List<Line> partialBoundary = List.of(
        line("NPC_1", 1, "TXT_A", 60.0f, List.of(), List.of()),
        line("NPC_3", 3, "TXT_B", 58.0f, List.of(1), List.of()),
        line("NPC_1", 1, "TXT_C", 5.0f, List.of(3), List.of()));
    ProjectedTimeline partial = L018MultiLaneTimelineProjector.project(
        "Q_BOUNDARY", "CD_BOUNDARY", partialBoundary, "");
    need(partial.clamped(), "partial boundary must be clamped");
    need(partial.totalDurationMs() == 120_000L, "partial boundary capped at 120,000ms");
    need(partial.frames().size() == 3, "partial third frame included up to cap");
    TimelineFrame last = partial.frames().get(2);
    need(last.startMs() == 118_000L && last.endMs() == 120_000L && last.durationMs() == 2_000L,
        "partial frame clamped to remaining 2000ms");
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
