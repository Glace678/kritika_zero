// 【模块职责】接管副本内 0x7E42 ChangeBuffDuration 的房间级定向分发，按 actorSerial -> roomInstanceId 路由并彻底杜绝全服广播污染。
// 【上游入口与下游输出】上游绑定 BuffTickScheduler 的 packetEmitter 回调；下游路由至 RoomDynamicPushBus，并向重连快照提供房间内激活 Buff 数据。
// 【线程模型与不变量】基于 ConcurrentHashMap 维护 actorSerial 到 roomInstanceId 映射；未绑定或已退役房间一律静默丢弃，绝不回退到全服广播。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 0x7E42 解码或实体解绑逻辑后须运行 L021RoomIsolationAndReconnectTest 验证双房零串房。

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

/**
 * Room-scoped adapter for {@link BuffTickScheduler} {@code 0x7E42 ChangeBuffDuration} packets.
 *
 * <p>Replaces global {@code ServerListenerRun.broadcast()} by resolving {@code actorSerial ->
 * roomInstanceId} and dispatching strictly through {@link RoomDynamicPushBus}.
 */
public final class BuffDurationRoomScopedBridge {
  private final RoomDynamicPushBus pushBus;
  private final ConcurrentHashMap<Integer, String> actorToRoom = new ConcurrentHashMap<>();
  private final AtomicLong droppedUnboundCount = new AtomicLong(0L);

  public BuffDurationRoomScopedBridge(RoomDynamicPushBus pushBus) {
    this.pushBus = Objects.requireNonNull(pushBus, "pushBus must not be null");
  }

  public void bindActor(int actorSerial, String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      throw new IllegalArgumentException("roomInstanceId must not be null or blank");
    }
    actorToRoom.put(actorSerial, roomInstanceId);
  }

  public void unbindActor(int actorSerial, String roomInstanceId) {
    if (roomInstanceId == null) {
      return;
    }
    actorToRoom.remove(actorSerial, roomInstanceId);
  }

  public void unbindRoomActors(String roomInstanceId) {
    if (roomInstanceId == null) {
      return;
    }
    actorToRoom.entrySet().removeIf(entry -> roomInstanceId.equals(entry.getValue()));
  }

  public String roomOfActor(int actorSerial) {
    return actorToRoom.get(actorSerial);
  }

  public Set<Integer> actorsInRoom(String roomInstanceId) {
    if (roomInstanceId == null) {
      return Set.of();
    }
    List<Integer> matched = new ArrayList<>();
    for (Map.Entry<Integer, String> entry : actorToRoom.entrySet()) {
      if (roomInstanceId.equals(entry.getValue())) {
        matched.add(entry.getKey());
      }
    }
    return Set.copyOf(matched);
  }

  public long droppedUnboundCount() {
    return droppedUnboundCount.get();
  }

  /**
   * Returns a packet emitter callback suitable for {@link BuffTickScheduler}'s constructor.
   */
  public Consumer<Packet> packetEmitter() {
    return this::dispatchBuffPacket;
  }

  /**
   * Routes a {@code 0x7E42 ChangeBuffDuration} packet strictly to the actor's bound room.
   * Unbound actors, retired rooms, or non-0x7E42 packets are silently dropped.
   */
  public RoomDynamicPushBus.DispatchResult dispatchBuffPacket(Packet packet) {
    if (packet == null
        || packet.opcode() != P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION
        || packet.body() == null) {
      droppedUnboundCount.incrementAndGet();
      return new RoomDynamicPushBus.DispatchResult("", 0L, 0, 1);
    }
    P12ConditionalS2cCodec.ChangeBuffDurationData decoded =
        P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body());
    String roomInstanceId = actorToRoom.get(decoded.actorSerial());
    if (roomInstanceId == null || pushBus.isRetired(roomInstanceId)) {
      droppedUnboundCount.incrementAndGet();
      return new RoomDynamicPushBus.DispatchResult("", 0L, 0, 1);
    }
    return pushBus.broadcastToRoom(roomInstanceId, packet);
  }

  /**
   * Collects active {@code 0x7E42} payloads for all actors currently bound to
   * {@code roomInstanceId}, for inclusion in {@link RoomReconnectSnapshot}.
   */
  public List<P12ConditionalS2cCodec.ChangeBuffDurationData> collectActiveBuffFrames(
      BuffTickScheduler scheduler, String roomInstanceId, long nowMs) {
    Objects.requireNonNull(scheduler, "scheduler must not be null");
    if (roomInstanceId == null || pushBus.isRetired(roomInstanceId)) {
      return List.of();
    }
    List<P12ConditionalS2cCodec.ChangeBuffDurationData> frames = new ArrayList<>();
    for (int actorSerial : actorsInRoom(roomInstanceId)) {
      List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(actorSerial, nowMs);
      if (active.isEmpty()) {
        continue;
      }
      frames.add(toWireData(actorSerial, active));
    }
    return List.copyOf(frames);
  }

  private static P12ConditionalS2cCodec.ChangeBuffDurationData toWireData(
      int actorSerial, List<BuffTickScheduler.BuffSnapshot> snapshots) {
    List<P12ConditionalS2cCodec.BuffDurationEntry> entries = new ArrayList<>(snapshots.size());
    for (BuffTickScheduler.BuffSnapshot snap : snapshots) {
      int buffHash = (int) OpcodeHash.hash(snap.buffId());
      entries.add(
          new P12ConditionalS2cCodec.BuffDurationEntry(
              snap.buffSerial(), buffHash, snap.stacks(), snap.remainingSec(), snap.remainingSec()));
    }
    return new P12ConditionalS2cCodec.ChangeBuffDurationData(actorSerial, entries);
  }
}
