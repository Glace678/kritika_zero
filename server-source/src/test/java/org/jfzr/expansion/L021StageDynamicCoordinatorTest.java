/* 【模块职责】端到端验证 L021StageDynamicCoordinator 总装门面、三状态机快照适配、单调 eventSeq 推帧、重连补推与退役零鬼影帧。
 * 【上游入口与下游输出】无头运行，覆盖隐藏波次预警、Boss 锁血与存活破防、竞速倒计时、Buff 房间桥接及 L021_wiring.md 全部引用签名。
 * 【线程模型与不变量】使用可控虚拟单调时钟与虚拟延迟调度器，确定性断言快照帧顺序 0x3105/0x7E6B/0x2EB7/0x7E42/0x08F3 与退役零泄露。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L021StageDynamicCoordinator 或 L021_wiring.md 后须先跑 build.py 再运行本测试。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.expansion.l021.AuthoritativeTimeAttackController;
import org.jfzr.expansion.l021.BossPhaseStateMachine;
import org.jfzr.expansion.l021.BossPhaseStateMachine.BreakWindowDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.DamageDecision;
import org.jfzr.expansion.l021.BossPhaseStateMachine.Outcome;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.CancelHandle;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.ScheduleResult;
import org.jfzr.expansion.l021.L021StageDynamicCoordinator;
import org.jfzr.expansion.l021.RoomDynamicPushBus.MemberEndpoint;
import org.jfzr.expansion.l021.RoomDynamicPushBus.RejoinDeliveryReceipt;
import org.jfzr.expansion.l021.RoomDynamicPushBus.RoomPushedEvent;
import org.jfzr.expansion.l021.RoomReconnectSnapshot;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR858;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.CompressedPopStageInfos;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.CreateNpcSpec;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.IntrusionNotice;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.MonsterWaveInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.PopStageSchedule;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.SummonNpcByItem;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

public final class L021StageDynamicCoordinatorTest {
  private static final long SEC = 1_000_000_000L;
  private static int checks;

  private L021StageDynamicCoordinatorTest() {}

  public static void main(String[] args) {
    testEndToEndSingleRoomLifecycleReconnectAndRetire();
    testWiringDocSignaturesCompileAndExecute();
    System.out.println("L021StageDynamicCoordinatorTest PASSED (" + checks + " checks)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }

  private static final class VirtualClockScheduler
      implements HiddenWaveWarningScheduler.DelayScheduler {
    private static final class Task {
      final long fireAtNanos;
      final long seq;
      final Runnable action;
      final AtomicBoolean cancelled = new AtomicBoolean(false);

      Task(long fireAtNanos, long seq, Runnable action) {
        this.fireAtNanos = fireAtNanos;
        this.seq = seq;
        this.action = action;
      }
    }

    private final AtomicLong nanoClock;
    private final AtomicLong seqGen = new AtomicLong(0L);
    private final PriorityQueue<Task> queue =
        new PriorityQueue<>(
            Comparator.comparingLong((Task t) -> t.fireAtNanos).thenComparingLong(t -> t.seq));

    VirtualClockScheduler(AtomicLong nanoClock) {
      this.nanoClock = nanoClock;
    }

    @Override
    public CancelHandle schedule(Runnable task, long delayNanos) {
      long fireAt = nanoClock.get() + Math.max(0L, delayNanos);
      Task entry = new Task(fireAt, seqGen.incrementAndGet(), task);
      queue.add(entry);
      return () -> entry.cancelled.set(true);
    }

    void advanceTo(long targetNanos) {
      while (!queue.isEmpty() && queue.peek().fireAtNanos <= targetNanos) {
        Task next = queue.poll();
        nanoClock.set(Math.max(nanoClock.get(), next.fireAtNanos));
        if (!next.cancelled.get()) {
          next.action.run();
        }
      }
      nanoClock.set(Math.max(nanoClock.get(), targetNanos));
    }

    void fireAllIgnoringCancellationForGhostTest() {
      while (!queue.isEmpty()) {
        Task next = queue.poll();
        nanoClock.set(Math.max(nanoClock.get(), next.fireAtNanos));
        next.action.run();
      }
    }
  }

  private static BuffTickScheduler.BuffSpec sampleBuff(String id, long durationMs) {
    return new BuffTickScheduler.BuffSpec(
        id, "combat", 1, 3, durationMs, 1000L, 10.0, 0.0, Map.of(), true, false);
  }

  private static void testEndToEndSingleRoomLifecycleReconnectAndRetire() {
    AtomicLong nanoClock = new AtomicLong(100L * SEC);
    AtomicLong wallClock = new AtomicLong(1_760_000_000_000L);
    VirtualClockScheduler delayScheduler = new VirtualClockScheduler(nanoClock);
    L021StageDynamicCoordinator coordinator =
        new L021StageDynamicCoordinator(delayScheduler, nanoClock::get, wallClock::get);

    BuffTickScheduler buffScheduler = new BuffTickScheduler(coordinator.buffPacketEmitter(), null);
    coordinator.bindBuffScheduler(buffScheduler);

    String roomId = coordinator.createRoom();
    List<RoomPushedEvent> p1Inbox = new ArrayList<>();
    List<RoomPushedEvent> p2Inbox = new ArrayList<>();
    coordinator.joinMember(roomId, MemberEndpoint.of("sess-p1", p1Inbox::add));
    coordinator.joinMember(roomId, MemberEndpoint.of("sess-p2", p2Inbox::add));
    coordinator.bindActor(1001, roomId);
    coordinator.bindActor(7001, roomId);

    // 1. Schedule hidden wave with 10s delay -> warning fires at +7s (3s ahead), spawn at +10s.
    AtomicInteger spawnCount = new AtomicInteger(0);
    Packet warnPkt =
        StageDynamicEventPushCodec_PR861.encodeNotifyIntrusion(new IntrusionNotice(4242));
    ScheduleResult waveScheduled =
        coordinator.scheduleHiddenWave(
            roomId, 1L, "sector1:hidden_wave_A", 10L * SEC, warnPkt, spawnCount::incrementAndGet);
    check(waveScheduled.accepted(), "hidden wave schedule must be accepted");

    delayScheduler.advanceTo(107L * SEC);
    check(spawnCount.get() == 0, "spawn must not fire at 3s advance warning time");
    check(
        p1Inbox.size() == 1
            && p1Inbox.get(0).opcode() == StageDynamicEventPushCodec_PR861.OP_NOTIFY_INTRUSION,
        "warning 0x1DFB must arrive through RoomDynamicPushBus at T+7s");

    // 2. Boss 70% phase lock (burst 5000 on 10000 HP clamps to 3000 damage -> 7000 HP).
    DamageDecision phaseDecision =
        coordinator.onBossDamage(roomId, 7001, 10_000.0D, 10_000.0D, 5_000.0D, nanoClock.get());
    check(phaseDecision.outcome() == Outcome.PHASE_LOCKED, "Boss must lock at 70% phase");
    check(Math.abs(phaseDecision.appliedDamage() - 3_000.0D) < 1e-6, "damage must clamp to 3000");
    check(p1Inbox.size() == 5, "4 Boss phase frames must broadcast to room");
    check(
        p1Inbox.get(1).opcode() == StageDynamicEventPushCodec.OP_NOTIFY_FAIL_BUFF_IGNORED
            && p1Inbox.get(2).opcode() == StageDynamicEventPushCodec.OP_ADD_RAID_PATTERN_BUFFS
            && p1Inbox.get(3).opcode() == StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE
            && p1Inbox.get(4).opcode() == StageDynamicEventPushCodec.OP_ON_SET_STEP_LEVEL_STAGE,
        "Boss phase frames must follow 0x79D9 -> 0x7E6B -> 0x3105 -> 0x6009 order");

    // 3. Boss alive toughness break window.
    BreakWindowDecision breakDecision =
        coordinator.onBossToughnessBroken(roomId, 7001, 4L * SEC, nanoClock.get());
    check(breakDecision.vulnerable(), "Boss must enter vulnerable break window");
    check(p1Inbox.size() == 7, "toughness break must broadcast 0x7E42 + 0x3105");
    check(
        p1Inbox.get(5).opcode() == StageDynamicEventPushCodec.OP_CHANGE_BUFF_DURATION
            && p1Inbox.get(6).opcode() == StageDynamicEventPushCodec.OP_UPDATE_RAID_STAGE_STATE,
        "break frames must be 0x7E42 then 0x3105");

    // 4. Start authoritative time attack (120s) + record DPS + apply active Buff on player 1001.
    AuthoritativeTimeAttackController ta =
        coordinator.startTimeAttack(roomId, "STAGE_L021", "TA_L021_RUN_1", 120L);
    check(ta != null && coordinator.canAcceptClear(roomId), "time attack must start and allow clear");
    coordinator.recordTimeAttackDps(roomId, 123_456L);
    buffScheduler.applyBuff(1001, 1001, sampleBuff("L021_Haste", 30_000L), wallClock.get());
    check(p1Inbox.size() == 11, "0xE25C + 0x2EB7 + 0x4719 + 0x7E42 must all go through pushBus");

    // Verify p1 received strictly increasing eventSeq across all 11 live frames.
    assertStrictlyIncreasingSeq(p1Inbox, "p1 live events");

    // 5. Member p2 disconnects and rejoins while hidden wave is STILL pending (T+7s < T+10s).
    check(coordinator.leaveMember(roomId, "sess-p2"), "p2 disconnect leave must succeed");
    List<RoomPushedEvent> p2RejoinInbox = new ArrayList<>();
    RejoinDeliveryReceipt receipt =
        coordinator.onMemberRejoin(roomId, MemberEndpoint.of("sess-p2", p2RejoinInbox::add));

    check(receipt.deliveredEvents().size() == 5, "rejoin snapshot must deliver all 5 sections");
    check(p2RejoinInbox.size() == 5, "p2 rejoin inbox must receive all 5 snapshot frames");
    check(
        p2RejoinInbox.get(0).opcode() == RoomReconnectSnapshot.OP_UPDATE_RAID_STAGE_STATE,
        "snapshot[0] must be 0x3105");
    check(
        p2RejoinInbox.get(1).opcode() == RoomReconnectSnapshot.OP_ADD_RAID_PATTERN_BUFFS,
        "snapshot[1] must be 0x7E6B");
    check(
        p2RejoinInbox.get(2).opcode() == RoomReconnectSnapshot.OP_SPECIAL_TIME_ATTACK_CHANGE,
        "snapshot[2] must be 0x2EB7");
    check(
        p2RejoinInbox.get(3).opcode() == RoomReconnectSnapshot.OP_CHANGE_BUFF_DURATION,
        "snapshot[3] must be 0x7E42");
    check(
        p2RejoinInbox.get(4).opcode() == RoomReconnectSnapshot.OP_SYNC_MONSTER_WAVE_INFO,
        "snapshot[4] must be 0x08F3");
    for (RoomPushedEvent ev : p2RejoinInbox) {
      check(ev.snapshotFrame(), "all rejoin frames must be marked snapshotFrame=true");
      check(roomId.equals(ev.roomInstanceId()), "snapshot frame must carry roomId");
    }
    assertStrictlyIncreasingSeq(p2RejoinInbox, "p2 reconnect snapshot");
    check(
        receipt.startSeq() == p1Inbox.get(p1Inbox.size() - 1).eventSeq() + 1L,
        "snapshot startSeq must continue strictly after last live room eventSeq");

    // Verify wire decoding of snapshot frames.
    Map<String, Object> decodedStageState =
        P12BinaryWireCodec.decodeS2c(0x3105, p2RejoinInbox.get(0).packet().body());
    check("RAID_BOSS_STAGE".equals(decodedStageState.get("StageId")), "0x3105 StageId");
    List<Integer> patternHashes =
        RoomReconnectSnapshot.decodePatternBuffHashes(p2RejoinInbox.get(1).packet().body());
    check(
        patternHashes.contains(RoomReconnectSnapshot.invincibleMarkerHash())
            && patternHashes.contains(RoomReconnectSnapshot.brokenMarkerHash()),
        "0x7E6B must include both invincible and broken markers");
    Map<String, Object> decodedTa =
        P12BinaryWireCodec.decodeS2c(0x2EB7, p2RejoinInbox.get(2).packet().body());
    check("TA_L021_RUN_1".equals(decodedTa.get("TimeAttackId")), "0x2EB7 TimeAttackId");
    P12ConditionalS2cCodec.ChangeBuffDurationData decodedBuff =
        P12ConditionalS2cCodec.decodeChangeBuffDuration(p2RejoinInbox.get(3).packet().body());
    check(decodedBuff.actorSerial() == 1001, "0x7E42 actorSerial must be 1001");
    Map<String, Object> decodedWave =
        P12BinaryWireCodec.decodeS2c(0x08F3, p2RejoinInbox.get(4).packet().body());
    check(Long.valueOf(1L).equals(decodedWave.get("LastPoint")), "0x08F3 pending wave count");

    // 6. Both members leave -> auto-retire room -> even forced delayed callbacks emit 0 ghost frames.
    int p1BeforeRetire = p1Inbox.size();
    int p2BeforeRetire = p2RejoinInbox.size();
    check(coordinator.leaveMemberAndRetireIfEmpty(roomId, "sess-p1"), "p1 leave must succeed");
    check(!coordinator.pushBus().isRetired(roomId), "room must stay active while p2 remains");
    check(coordinator.leaveMemberAndRetireIfEmpty(roomId, "sess-p2"), "p2 leave must succeed");
    check(coordinator.pushBus().isRetired(roomId), "room must auto-retire when last member leaves");

    // Force delayed hidden-wave timer & stale time-attack tick & buff after retirement -> 0 ghosts.
    delayScheduler.fireAllIgnoringCancellationForGhostTest();
    ta.tick(nanoClock.get() + 200L * SEC);
    buffScheduler.applyBuff(1001, 1001, sampleBuff("Ghost_Buff", 5_000L), wallClock.get() + 1000L);
    check(spawnCount.get() == 0, "retired room must never execute delayed hidden-wave spawn");
    check(p1Inbox.size() == p1BeforeRetire, "p1 must receive 0 ghost frames after retirement");
    check(p2RejoinInbox.size() == p2BeforeRetire, "p2 must receive 0 ghost frames after retirement");

    buffScheduler.close();
  }

  private static void testWiringDocSignaturesCompileAndExecute() {
    AtomicLong nano = new AtomicLong(10L * SEC);
    AtomicLong wall = new AtomicLong(1_760_000_000_000L);
    VirtualClockScheduler scheduler = new VirtualClockScheduler(nano);
    L021StageDynamicCoordinator coordinator =
        new L021StageDynamicCoordinator(scheduler, nano::get, wall::get);

    // Exercise every public signature documented in docs/expansion_wiring/L021_wiring.md.
    String roomId = coordinator.createRoom();
    List<RoomPushedEvent> inbox = new ArrayList<>();
    coordinator.joinMember(roomId, MemberEndpoint.of("wiring-sess", inbox::add));
    coordinator.bindActor(2001, roomId);
    BuffTickScheduler buffScheduler = new BuffTickScheduler(coordinator.buffPacketEmitter(), null);
    coordinator.bindBuffScheduler(buffScheduler);

    coordinator.onBossDamage(roomId, 9001, 1000.0D, 1000.0D, 100.0D, nano.get());
    coordinator.onBossToughnessBroken(roomId, 9001, 2L * SEC, nano.get());
    Packet warn =
        StageDynamicEventPushCodec_PR861.encodeNotifyIntrusion(new IntrusionNotice(12345));
    Packet npc =
        StageDynamicEventPushCodec_PR861.encodeCreateNpc(
            new CreateNpcSpec("NPC_WIRING", "ENEMY", "IDLE", "LOC_1", 9002, 0, 100, 100, 60, 0f, 0f, false));
    coordinator.scheduleHiddenWave(roomId, 2L, "grp:info", 5L * SEC, warn, npc);
    coordinator.startTimeAttack(roomId, "STAGE_WIRING", "RUN_WIRING", 60L);
    coordinator.tickTimeAttack(roomId);
    coordinator.recordTimeAttackDps(roomId, 50_000L);
    check(coordinator.canAcceptClear(roomId), "clear must be allowed before timeout");
    coordinator.completeTimeAttackClear(roomId);

    // Verify all documented codec static methods compile and produce valid packets.
    check(StageDynamicEventPushCodec.encodeAddRaidPatternBuffs(List.of()).opcode() == 0x7E6B, "0x7E6B");
    check(StageDynamicEventPushCodec.encodeUpdateRaidStageState("S", 1, 0L).opcode() == 0x3105, "0x3105");
    check(StageDynamicEventPushCodec.encodeNotifyFailBuffIgnored().opcode() == 0x79D9, "0x79D9");
    check(StageDynamicEventPushCodec.encodeSectorClear(0, "", false).opcode() == 0x3D5E, "0x3D5E");
    check(StageDynamicEventPushCodec.encodeEnableWarpGate(1).opcode() == 0x43D1, "0x43D1");
    check(StageDynamicEventPushCodec.encodeOnSetStepLevelStage("STEP_1").opcode() == 0x6009, "0x6009");
    check(StageDynamicEventPushCodec.encodeChangeBuffDuration(2001, List.of()).opcode() == 0x7E42, "0x7E42");

    check(StageDynamicEventPushCodec_PR858.encodeStartGuildTimeRecord().opcode() == 0xE25C, "0xE25C");
    check(StageDynamicEventPushCodec_PR858.encodeResetGuildTimeRecord().opcode() == 0xF51E, "0xF51E");
    check(
        StageDynamicEventPushCodec_PR858.encodePopStageClose(
                new StageDynamicEventPushCodec_PR858.PopStageClose(Map.of(), List.of("S")))
            .opcode()
            == 0xDF84,
        "0xDF84");
    check(
        StageDynamicEventPushCodec_PR858.encodeDpsStageInfosChange(
                new StageDynamicEventPushCodec_PR858.DpsStageInfo("S", 1L))
            .opcode()
            == 0x4719,
        "0x4719");

    check(
        StageDynamicEventPushCodec_PR861.encodeSyncMonsterWaveInfo(new MonsterWaveInfo(1L, 1L, 1L))
            .opcode()
            == 0x08F3,
        "0x08F3");
    check(
        StageDynamicEventPushCodec_PR861.encodePopStageSchedule(PopStageSchedule.empty()).opcode()
            == 0x761C,
        "0x761C");
    check(
        StageDynamicEventPushCodec_PR861.encodeSetPopStageInfos(
                new CompressedPopStageInfos(new byte[0], 0, 0, new byte[5]))
            .opcode()
            == 0x7EAE,
        "0x7EAE");
    check(
        StageDynamicEventPushCodec_PR861.encodeSummonNpcByItem(
                new SummonNpcByItem(0, 1L, 1L, "P", "N"))
            .opcode()
            == 0xD66C,
        "0xD66C");

    coordinator.hiddenWaveScheduler().clearRoom(roomId);
    coordinator.retireRoom(roomId);
    buffScheduler.close();
  }

  private static void assertStrictlyIncreasingSeq(List<RoomPushedEvent> events, String label) {
    long prev = 0L;
    for (RoomPushedEvent ev : events) {
      check(ev.eventSeq() > prev, label + " eventSeq must strictly increase: " + ev.eventSeq() + " <= " + prev);
      prev = ev.eventSeq();
    }
  }
}
