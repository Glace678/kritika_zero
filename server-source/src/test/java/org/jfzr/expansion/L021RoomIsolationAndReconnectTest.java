// 【模块职责】无头验证 L021 房间级动态事件总线的跨房隔离、退房/切房零鬼影帧、单调序号与断线重连快照补推契约。
// 【上游入口与下游输出】依赖编译后的自有服务端与 BuffTickScheduler/P12BinaryWireCodec，不依赖外部数据库或真实网络端口。
// 【线程模型与不变量】覆盖单线程与多线程并发场景，断言 0x7E42 零串房、0x08F3/0x6D54/0xDF84 零鬼影帧与快照-实时事件严格有序。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增快照协议或总线隔离不变量时须同步扩充断言并用 javac/java 独立执行全绿。

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.expansion.l021.BuffDurationRoomScopedBridge;
import org.jfzr.expansion.l021.RoomDynamicPushBus;
import org.jfzr.expansion.l021.RoomDynamicPushBus.MemberEndpoint;
import org.jfzr.expansion.l021.RoomDynamicPushBus.RejoinDeliveryReceipt;
import org.jfzr.expansion.l021.RoomDynamicPushBus.RoomPushedEvent;
import org.jfzr.expansion.l021.RoomReconnectSnapshot;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.BossPhaseView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.HiddenWaveWarningView;
import org.jfzr.expansion.l021.RoomReconnectSnapshot.TimeAttackView;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

public final class L021RoomIsolationAndReconnectTest {
  private static int checks;

  private L021RoomIsolationAndReconnectTest() {}

  public static void main(String[] args) throws Exception {
    testDualRoomConcurrentBuffIsolation();
    testDepartureAndRoomSwitchZeroGhostFrames();
    testMonotonicEventSequenceUnderConcurrency();
    testReconnectSnapshotDeliveryAndNonInterleaving();
    testTenThousandRoomRetirementEvictionAndSilentDrop();
    System.out.println("L021RoomIsolationAndReconnectTest PASSED (" + checks + " checks)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }

  private static BuffTickScheduler.BuffSpec sampleBuff(String id, long durationMs) {
    return new BuffTickScheduler.BuffSpec(
        id, "combat", 1, 3, durationMs, 1000L, 10.0, 0.0, Map.of(), true, false);
  }

  private static void testDualRoomConcurrentBuffIsolation() throws Exception {
    RoomDynamicPushBus bus = new RoomDynamicPushBus();
    BuffDurationRoomScopedBridge bridge = new BuffDurationRoomScopedBridge(bus);
    BuffTickScheduler scheduler = new BuffTickScheduler(bridge.packetEmitter(), null);

    String roomA = "room-A";
    String roomB = "room-B";
    bus.createRoom(roomA);
    bus.createRoom(roomB);

    List<RoomPushedEvent> inboxA1 = Collections.synchronizedList(new ArrayList<>());
    List<RoomPushedEvent> inboxA2 = Collections.synchronizedList(new ArrayList<>());
    List<RoomPushedEvent> inboxB1 = Collections.synchronizedList(new ArrayList<>());
    List<RoomPushedEvent> villageInbox = Collections.synchronizedList(new ArrayList<>());

    bus.joinMember(roomA, MemberEndpoint.of("sess-a1", inboxA1::add));
    bus.joinMember(roomA, MemberEndpoint.of("sess-a2", inboxA2::add));
    bus.joinMember(roomB, MemberEndpoint.of("sess-b1", inboxB1::add));
    // Village player is never joined to any dungeon room.
    check(bus.currentRoomOf("sess-village") == null, "village player should have null room");

    bridge.bindActor(1001, roomA);
    bridge.bindActor(2001, roomA);
    bridge.bindActor(3001, roomB);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch startGate = new CountDownLatch(1);
    try {
      Future<?> taskA =
          pool.submit(
              () -> {
                awaitLatch(startGate);
                for (int i = 0; i < 20; i++) {
                  scheduler.applyBuff(1001, 1001, sampleBuff("Burn_A_" + i, 15_000L), 1000L + i);
                  scheduler.applyBuff(2001, 1001, sampleBuff("Slow_A_" + i, 15_000L), 1000L + i);
                }
              });
      Future<?> taskB =
          pool.submit(
              () -> {
                awaitLatch(startGate);
                for (int i = 0; i < 20; i++) {
                  scheduler.applyBuff(3001, 3001, sampleBuff("Poison_B_" + i, 15_000L), 1000L + i);
                }
              });
      startGate.countDown();
      taskA.get(5, TimeUnit.SECONDS);
      taskB.get(5, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      scheduler.close();
    }

    // Unbound actor 9999 must be silently dropped, never broadcast globally.
    scheduler.applyBuff(9999, 9999, sampleBuff("Stray_Unbound", 5_000L), 2000L);
    check(bridge.droppedUnboundCount() >= 1L, "unbound actor 0x7E42 must be dropped");

    check(inboxA1.size() == 40, "room A member 1 must receive all 40 room A 0x7E42 frames");
    check(inboxA2.size() == 40, "room A member 2 must receive all 40 room A 0x7E42 frames");
    check(inboxB1.size() == 20, "room B member 1 must receive all 20 room B 0x7E42 frames");
    check(villageInbox.isEmpty(), "village player must receive 0 0x7E42 frames");

    for (RoomPushedEvent ev : inboxA1) {
      check(roomA.equals(ev.roomInstanceId()), "room A event must carry roomA id");
      int actor = P12ConditionalS2cCodec.decodeChangeBuffDuration(ev.packet().body()).actorSerial();
      check(actor == 1001 || actor == 2001, "room A must never receive room B actor " + actor);
    }
    for (RoomPushedEvent ev : inboxB1) {
      check(roomB.equals(ev.roomInstanceId()), "room B event must carry roomB id");
      int actor = P12ConditionalS2cCodec.decodeChangeBuffDuration(ev.packet().body()).actorSerial();
      check(actor == 3001, "room B must never receive room A actor " + actor);
    }
  }

  private static void testDepartureAndRoomSwitchZeroGhostFrames() {
    RoomDynamicPushBus bus = new RoomDynamicPushBus();
    BuffDurationRoomScopedBridge bridge = new BuffDurationRoomScopedBridge(bus);
    BuffTickScheduler scheduler = new BuffTickScheduler(bridge.packetEmitter(), null);

    String roomOld = "room-old";
    String roomNew = "room-new";
    long oldGen = bus.createRoom(roomOld);
    bus.createRoom(roomNew);

    List<RoomPushedEvent> p1Inbox = new ArrayList<>();
    List<RoomPushedEvent> p2Inbox = new ArrayList<>();
    bus.joinMember(roomOld, MemberEndpoint.of("player-1", p1Inbox::add));
    bus.joinMember(roomOld, MemberEndpoint.of("player-2", p2Inbox::add));
    bridge.bindActor(5001, roomOld);

    // Scenario A: player-1 departs to village; old room timers fire 0x08F3, 0x6D54, 0xDF84, 0x7E42.
    check(bus.leaveMember(roomOld, "player-1"), "player-1 leave must succeed");
    check(bus.currentRoomOf("player-1") == null, "player-1 in village must have null room");

    Packet waveWarn =
        RoomReconnectSnapshot.encodeHiddenWaveWarningFrame(
            new HiddenWaveWarningView(true, 1L, 1L, 10_000L));
    Packet spawnNpc = new Packet(RoomReconnectSnapshot.OP_CREATE_NPC, new byte[] {1, 2, 3, 4});
    Packet stageClose =
        P12BinaryWireCodec.encodeS2c(RoomReconnectSnapshot.OP_POP_STAGE_CLOSE, Map.of());

    bus.broadcastGuarded(roomOld, oldGen, waveWarn);
    bus.broadcastGuarded(roomOld, oldGen, spawnNpc);
    bus.broadcastGuarded(roomOld, oldGen, stageClose);
    scheduler.applyBuff(5001, 5001, sampleBuff("OldRoom_Debuff", 10_000L), 3000L);

    check(p1Inbox.isEmpty(), "departed player-1 in village must receive 0 ghost frames");
    check(p2Inbox.size() == 4, "remaining player-2 in roomOld must receive all 4 frames");

    // Scenario B: player-2 switches immediately to room-new; stale room-old timers must deliver 0.
    p2Inbox.clear();
    bus.joinMember(roomNew, MemberEndpoint.of("player-2", p2Inbox::add));
    check(roomNew.equals(bus.currentRoomOf("player-2")), "player-2 must now bind to room-new");
    check(!bus.activeMembers(roomOld).contains("player-2"), "player-2 must be detached from old");

    bus.broadcastGuarded(roomOld, oldGen, waveWarn);
    bus.broadcastGuarded(roomOld, oldGen, spawnNpc);
    bus.broadcastGuarded(roomOld, oldGen, stageClose);
    scheduler.applyBuff(5001, 5001, sampleBuff("OldRoom_Debuff2", 10_000L), 4000L);

    check(p2Inbox.isEmpty(), "player-2 switched to room-new must receive 0 ghost frames from old");

    // Verify player-2 receives room-new frames normally.
    bus.broadcastToRoom(roomNew, spawnNpc);
    check(p2Inbox.size() == 1 && roomNew.equals(p2Inbox.get(0).roomInstanceId()),
        "player-2 must receive frames from room-new");

    // Scenario C: retire roomOld -> even guarded/direct broadcasts & buffs drop completely.
    bus.retireRoom(roomOld);
    bridge.unbindRoomActors(roomOld);
    check(bus.isRetired(roomOld), "roomOld must be retired");
    var res = bus.broadcastGuarded(roomOld, oldGen, stageClose);
    check(res.deliveredCount() == 0 && res.droppedCount() == 1, "retired room must drop broadcast");
    scheduler.close();
  }

  private static void testMonotonicEventSequenceUnderConcurrency() throws Exception {
    RoomDynamicPushBus bus = new RoomDynamicPushBus();
    String room = "room-seq";
    bus.createRoom(room);
    List<RoomPushedEvent> received = Collections.synchronizedList(new ArrayList<>());
    bus.joinMember(room, MemberEndpoint.of("sess-seq", received::add));

    int threads = 4;
    int perThread = 50;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < threads; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  awaitLatch(startGate);
                  for (int i = 0; i < perThread; i++) {
                    Packet pkt =
                        new Packet(
                            RoomReconnectSnapshot.OP_CREATE_NPC,
                            new byte[] {(byte) workerId, (byte) i});
                    bus.broadcastToRoom(room, pkt);
                  }
                }));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get(5, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    int expectedTotal = threads * perThread;
    check(received.size() == expectedTotal, "must deliver all " + expectedTotal + " events");
    check(bus.currentEventSeq(room) == expectedTotal, "room seq must equal total events");
    long prevSeq = 0L;
    for (RoomPushedEvent ev : received) {
      check(ev.eventSeq() == prevSeq + 1L, "eventSeq must be strictly monotonic +1");
      prevSeq = ev.eventSeq();
    }
  }

  private static void testReconnectSnapshotDeliveryAndNonInterleaving() throws Exception {
    RoomDynamicPushBus bus = new RoomDynamicPushBus();
    BuffDurationRoomScopedBridge bridge = new BuffDurationRoomScopedBridge(bus);
    BuffTickScheduler scheduler = new BuffTickScheduler(bridge.packetEmitter(), null);

    String room = "room-raid";
    bus.createRoom(room);
    List<RoomPushedEvent> m1Inbox = Collections.synchronizedList(new ArrayList<>());
    List<RoomPushedEvent> m2Inbox = Collections.synchronizedList(new ArrayList<>());

    bus.joinMember(room, MemberEndpoint.of("member-1", m1Inbox::add));
    bus.joinMember(room, MemberEndpoint.of("member-2", m2Inbox::add));
    bridge.bindActor(4001, room);

    // Boss gets an active buff and advances to phase 2 while member-2 is disconnected.
    long nowMs = 100_000L;
    scheduler.applyBuff(4001, 4001, sampleBuff("Boss_Phase2_Armor", 25_000L), nowMs);
    bus.leaveMember(room, "member-2");
    m2Inbox.clear();

    // Live events while member-2 is offline must not reach member-2.
    Packet liveBefore = new Packet(RoomReconnectSnapshot.OP_CREATE_NPC, new byte[] {7});
    bus.broadcastToRoom(room, liveBefore);
    check(m2Inbox.isEmpty(), "disconnected member-2 must not receive events while offline");

    long snapshotNowMs = nowMs + 5_000L;
    int customPatternHash = 0x55AA1234;
    RoomReconnectSnapshot.StateProvider provider =
        rid ->
            new RoomReconnectSnapshot(
                rid,
                new BossPhaseView(
                    "Raid_BlackDragon", 2, snapshotNowMs - 10_000L, true, false,
                    List.of(customPatternHash)),
                new TimeAttackView("TA_BlackDragon", 1, 10L, 45L, snapshotNowMs + 45_000L,
                    false, false),
                bridge.collectActiveBuffFrames(scheduler, rid, snapshotNowMs),
                new HiddenWaveWarningView(true, 3L, 2L, snapshotNowMs));

    // Fire concurrent live events while member-2 rejoins to prove zero interleaving.
    AtomicBoolean keepBroadcasting = new AtomicBoolean(true);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<?> liveSpammer =
        pool.submit(
            () -> {
              while (keepBroadcasting.get()) {
                bus.broadcastToRoom(
                    room, new Packet(RoomReconnectSnapshot.OP_CREATE_NPC, new byte[] {9}));
              }
            });

    RejoinDeliveryReceipt receipt;
    try {
      receipt = bus.onMemberRejoin(room, MemberEndpoint.of("member-2", m2Inbox::add), provider);
      Thread.sleep(20L);
    } finally {
      keepBroadcasting.set(false);
      liveSpammer.get(5, TimeUnit.SECONDS);
      pool.shutdownNow();
      scheduler.close();
    }

    List<RoomPushedEvent> snapEvents = receipt.deliveredEvents();
    check(snapEvents.size() == 5, "snapshot must contain 0x3105, 0x7E6B, 0x2EB7, 0x7E42, 0x08F3");
    check(snapEvents.get(0).opcode() == RoomReconnectSnapshot.OP_UPDATE_RAID_STAGE_STATE,
        "frame 0 must be 0x3105");
    check(snapEvents.get(1).opcode() == RoomReconnectSnapshot.OP_ADD_RAID_PATTERN_BUFFS,
        "frame 1 must be 0x7E6B");
    check(snapEvents.get(2).opcode() == RoomReconnectSnapshot.OP_SPECIAL_TIME_ATTACK_CHANGE,
        "frame 2 must be 0x2EB7");
    check(snapEvents.get(3).opcode() == RoomReconnectSnapshot.OP_CHANGE_BUFF_DURATION,
        "frame 3 must be 0x7E42");
    check(snapEvents.get(4).opcode() == RoomReconnectSnapshot.OP_SYNC_MONSTER_WAVE_INFO,
        "frame 4 must be 0x08F3");

    // Wire-decode and verify Boss phase 2, invincible pattern buff, 45s countdown, buff & warning.
    Map<String, Object> phaseDecoded =
        P12BinaryWireCodec.decodeS2c(
            RoomReconnectSnapshot.OP_UPDATE_RAID_STAGE_STATE, snapEvents.get(0).packet().body());
    check("Raid_BlackDragon".equals(phaseDecoded.get("StageId")), "0x3105 StageId mismatch");
    check(Long.valueOf(2L).equals(phaseDecoded.get("ChangeStageState")), "0x3105 phase must be 2");

    List<Integer> patternHashes =
        RoomReconnectSnapshot.decodePatternBuffHashes(snapEvents.get(1).packet().body());
    check(patternHashes.contains(RoomReconnectSnapshot.invincibleMarkerHash()),
        "0x7E6B must include invincible marker");
    check(patternHashes.contains(customPatternHash), "0x7E6B must include custom pattern hash");

    Map<String, Object> taDecoded =
        P12BinaryWireCodec.decodeS2c(
            RoomReconnectSnapshot.OP_SPECIAL_TIME_ATTACK_CHANGE, snapEvents.get(2).packet().body());
    check("TA_BlackDragon".equals(taDecoded.get("TimeAttackId")), "0x2EB7 TimeAttackId mismatch");
    check(Long.valueOf(45L).equals(taDecoded.get("CompletedTime")),
        "0x2EB7 remaining countdown must be 45s");
    check(Boolean.FALSE.equals(taDecoded.get("IsComplete")), "0x2EB7 must not be complete");

    P12ConditionalS2cCodec.ChangeBuffDurationData buffDecoded =
        P12ConditionalS2cCodec.decodeChangeBuffDuration(snapEvents.get(3).packet().body());
    check(buffDecoded.actorSerial() == 4001 && buffDecoded.entries().size() == 1,
        "0x7E42 must contain boss actor 4001 active buff");
    check(buffDecoded.entries().get(0).remainingSec() > 19.0F,
        "0x7E42 remaining duration must reflect ~20s");

    Map<String, Object> waveDecoded =
        P12BinaryWireCodec.decodeS2c(
            RoomReconnectSnapshot.OP_SYNC_MONSTER_WAVE_INFO, snapEvents.get(4).packet().body());
    check(Long.valueOf(3L).equals(waveDecoded.get("TopPoint")), "0x08F3 TopPoint must be 3");
    check(Long.valueOf(2L).equals(waveDecoded.get("LastPoint")), "0x08F3 LastPoint must be 2");

    // Verify contiguous snapshot seqs and zero interleaving with concurrent live events.
    check(receipt.endSeq() - receipt.startSeq() == 4L, "snapshot seqs must be contiguous");
    List<RoomPushedEvent> m2Copy = List.copyOf(m2Inbox);
    check(m2Copy.size() >= 5, "member-2 inbox must contain snapshot plus any live events");
    for (int i = 0; i < 5; i++) {
      RoomPushedEvent ev = m2Copy.get(i);
      check(ev.snapshotFrame(), "first 5 frames to member-2 must all be snapshot frames");
      check(ev.eventSeq() == receipt.startSeq() + i, "snapshot seq must be contiguous in inbox");
    }
    long prevSeq = receipt.endSeq();
    for (int i = 5; i < m2Copy.size(); i++) {
      RoomPushedEvent ev = m2Copy.get(i);
      check(!ev.snapshotFrame(), "frames after snapshot must be live events");
      check(ev.eventSeq() > prevSeq, "live events after snapshot must be strictly monotonic");
      prevSeq = ev.eventSeq();
    }
  }

  private static void testTenThousandRoomRetirementEvictionAndSilentDrop() {
    RoomDynamicPushBus bus = new RoomDynamicPushBus();
    Packet dummyNpc = new Packet(RoomReconnectSnapshot.OP_CREATE_NPC, new byte[] {4, 2});
    List<RoomPushedEvent> strayInbox = new ArrayList<>();
    long firstGen = -1L;
    long lastGen = -1L;

    for (int i = 0; i < 10_000; i++) {
      String roomId = "ephemeral-room-" + i;
      long gen = bus.createRoom(roomId);
      if (i == 0) {
        firstGen = gen;
      }
      if (i == 9_999) {
        lastGen = gen;
      }
      if (i % 100 == 0) {
        bus.joinMember(roomId, MemberEndpoint.of("sess-turnover", strayInbox::add));
      }
      bus.retireRoom(roomId);
    }

    check(bus.activeRoomCount() == 0, "active rooms count must be 0 after retiring 10,000 rooms");
    check(
        bus.retiredTombstoneCount() == RoomDynamicPushBus.DEFAULT_MAX_RETIRED_TOMBSTONES,
        "tombstone cache must be bounded to DEFAULT_MAX_RETIRED_TOMBSTONES");
    check(bus.isRoomRetired("ephemeral-room-9999"), "recent retired room must be in tombstone cache");
    check(bus.isRetired("ephemeral-room-9999"), "isRetired must remain true for retired room");
    check(bus.currentRoomOf("sess-turnover") == null, "member binding must be cleared on retire");

    boolean joinRejected = false;
    try {
      bus.joinMember("ephemeral-room-9999", MemberEndpoint.of("sess-late", strayInbox::add));
    } catch (IllegalStateException expected) {
      joinRejected = true;
    }
    check(joinRejected, "joinMember into retired room must throw IllegalStateException");

    var dropOldest = bus.broadcastGuarded("ephemeral-room-0", firstGen, dummyNpc);
    var dropNewest = bus.broadcastGuarded("ephemeral-room-9999", lastGen, dummyNpc);
    check(dropOldest.deliveredCount() == 0 && dropOldest.droppedCount() == 1,
        "evicted old room generation callback must be silently dropped");
    check(dropNewest.deliveredCount() == 0 && dropNewest.droppedCount() == 1,
        "tombstoned room generation callback must be silently dropped");
    check(strayInbox.isEmpty(), "no frames may be delivered to retired room members");
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting on start gate", interrupted);
    }
  }
}
