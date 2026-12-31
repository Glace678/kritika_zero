// 【模块职责】按副本房间分片隔离 BuffTickScheduler、定向投递 0x7E42 并在退房/断线时强制零残留回收。
// 【上游入口与下游输出】供 P12CombatReports 与 StageRoom 1 行接线路由；底层委托独立 BuffTickScheduler 执行原版 Buff/Floor 语义。
// 【线程模型与不变量】ConcurrentHashMap 分区隔离跨副本锁争用；onRoomDestroyed 原子摘除分区并确保 Buff/Floor/Actor 残留为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分区键、销毁回收或审计口径后须运行 L096_BuffPartitionGuardTest 验证零残留与零丢弃。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;

/**
 * L096 room-partitioned Buff scheduler and destruction reclamation guard.
 *
 * <p>Eliminates global {@code synchronized (this)} contention across concurrent dungeons, narrows
 * {@code 0x7E42} delivery from O(N²) server-wide broadcast to O(N) room-scoped emission, and
 * enforces strict zero-residue actor/floor reclamation on room destruction.
 */
public final class L096_BuffPartitionGuard implements AutoCloseable {
  private static final long DEFAULT_TICK_MS = 200L;
  private static final L096_BuffPartitionGuard DEFAULT_INSTANCE = new L096_BuffPartitionGuard();

  @FunctionalInterface
  public interface IntIterable {
    void forEachInt(IntConsumer consumer);

    static IntIterable empty() {
      return consumer -> {};
    }

    static IntIterable of(int... values) {
      if (values == null || values.length == 0) {
        return empty();
      }
      int[] copy = values.clone();
      return consumer -> {
        for (int value : copy) {
          consumer.accept(value);
        }
      };
    }

    static IntIterable of(Collection<Integer> values) {
      if (values == null || values.isEmpty()) {
        return empty();
      }
      List<Integer> copy = List.copyOf(values);
      return consumer -> {
        for (Integer value : copy) {
          if (value != null) {
            consumer.accept(value);
          }
        }
      };
    }
  }

  public record DestroyReceipt(
      String roomId, boolean existed, int removedActors, int clearedFloors) {}

  public record ResidueAudit(
      int activePartitions,
      int activeActors,
      int activeFloors,
      long silentlyDroppedFloors,
      long totalEmittedPackets) {}

  private static final class RoomPartition {
    final String roomId;
    final BuffTickScheduler scheduler;
    final Set<Integer> trackedActors = ConcurrentHashMap.newKeySet();
    final LongAdder emittedPackets = new LongAdder();

    RoomPartition(
        String roomId,
        long tickIntervalMs,
        Consumer<Packet> roomEmitter,
        Consumer<BuffTickScheduler.TickEffect> hpDeltaListener) {
      this.roomId = roomId;
      Consumer<Packet> guardedEmitter = wrapEmitter(roomEmitter, this.emittedPackets);
      this.scheduler = new BuffTickScheduler(tickIntervalMs, guardedEmitter, hpDeltaListener);
    }

    private static Consumer<Packet> wrapEmitter(
        Consumer<Packet> delegate, LongAdder packetCounter) {
      return packet -> {
        if (packet == null) {
          return;
        }
        packetCounter.increment();
        if (delegate != null) {
          delegate.accept(packet);
        }
      };
    }
  }

  private final long defaultTickIntervalMs;
  private final ConcurrentHashMap<String, RoomPartition> partitions = new ConcurrentHashMap<>();
  private final LongAdder silentlyDroppedFloors = new LongAdder();

  public L096_BuffPartitionGuard() {
    this(DEFAULT_TICK_MS);
  }

  public L096_BuffPartitionGuard(long defaultTickIntervalMs) {
    if (defaultTickIntervalMs < 10L) {
      throw new IllegalArgumentException("defaultTickIntervalMs must be >= 10");
    }
    this.defaultTickIntervalMs = defaultTickIntervalMs;
  }

  public static L096_BuffPartitionGuard defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  /** Derives a stable, collision-free partition key from a live {@link StageRoom} and {@link Session}. */
  public static String roomKey(StageRoom room, Session session) {
    String sessionPart = session == null ? "anonymous" : session.id();
    if (room == null) {
      return "session:" + sessionPart;
    }
    return "room:" + sessionPart + "#" + Integer.toHexString(System.identityHashCode(room));
  }

  public BuffTickScheduler partitionFor(String roomId, Consumer<Packet> roomEmitter) {
    return partitionFor(roomId, defaultTickIntervalMs, roomEmitter, null);
  }

  public BuffTickScheduler partitionFor(
      String roomId,
      Consumer<Packet> roomEmitter,
      Consumer<BuffTickScheduler.TickEffect> hpDeltaListener) {
    return partitionFor(roomId, defaultTickIntervalMs, roomEmitter, hpDeltaListener);
  }

  public BuffTickScheduler partitionFor(
      String roomId,
      long tickIntervalMs,
      Consumer<Packet> roomEmitter,
      Consumer<BuffTickScheduler.TickEffect> hpDeltaListener) {
    String key = requireRoomId(roomId);
    RoomPartition partition =
        partitions.computeIfAbsent(
            key, id -> new RoomPartition(id, tickIntervalMs, roomEmitter, hpDeltaListener));
    return partition.scheduler;
  }

  public BuffTickScheduler partitionFor(
      StageRoom room, Session owner, Consumer<Packet> roomEmitter) {
    return partitionFor(roomKey(room, owner), roomEmitter);
  }

  public BuffTickScheduler existingPartition(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return null;
    }
    RoomPartition partition = partitions.get(roomId);
    return partition == null ? null : partition.scheduler;
  }

  public void trackActor(String roomId, int actorSerial) {
    if (roomId == null || roomId.isBlank()) {
      return;
    }
    RoomPartition partition = partitions.get(roomId);
    if (partition != null) {
      partition.trackedActors.add(actorSerial);
    }
  }

  public BuffTickScheduler.BuffSnapshot applyBuff(
      String roomId,
      Consumer<Packet> roomEmitter,
      int actorSerial,
      int casterSerial,
      BuffTickScheduler.BuffSpec spec,
      long nowMs) {
    RoomPartition partition = getOrCreate(roomId, roomEmitter);
    partition.trackedActors.add(actorSerial);
    return partition.scheduler.applyBuff(actorSerial, casterSerial, spec, nowMs);
  }

  public void setActorHp(
      String roomId, Consumer<Packet> roomEmitter, int actorSerial, double hp, double maxHp) {
    RoomPartition partition = getOrCreate(roomId, roomEmitter);
    partition.trackedActors.add(actorSerial);
    partition.scheduler.setActorHp(actorSerial, hp, maxHp);
  }

  /**
   * Adds a floor to the room's isolated scheduler and records silent drops if quota/capacity or
   * duration bounds reject the floor.
   */
  public boolean addFloorGuarded(
      String roomId,
      Consumer<Packet> roomEmitter,
      BuffTickScheduler.FloorEffect floor,
      long nowMs) {
    RoomPartition partition = getOrCreate(roomId, roomEmitter);
    if (floor == null || floor.endTimeMs() <= 0L) {
      partition.scheduler.addFloor(floor);
      return false;
    }
    partition.scheduler.addFloor(floor);
    boolean accepted =
        containsFloor(partition.scheduler.activeFloors(nowMs), floor.ownerSerial(), floor.floorSerial());
    if (!accepted) {
      silentlyDroppedFloors.increment();
      return false;
    }
    partition.trackedActors.add(floor.ownerSerial());
    return true;
  }

  public List<BuffTickScheduler.TickEffect> tickRoom(String roomId, long nowMs) {
    BuffTickScheduler scheduler = existingPartition(roomId);
    if (scheduler == null) {
      return List.of();
    }
    return scheduler.tickOnce(nowMs);
  }

  public List<BuffTickScheduler.TickEffect> tickAll(long nowMs) {
    List<BuffTickScheduler.TickEffect> all = new ArrayList<>();
    for (RoomPartition partition : partitions.values()) {
      all.addAll(partition.scheduler.tickOnce(nowMs));
    }
    return List.copyOf(all);
  }

  /**
   * Mandatory destruction reclamation gate: removes all actors, clears all room floors, stops the
   * partition scheduler, and removes the partition entry from the registry.
   */
  public DestroyReceipt onRoomDestroyed(String roomId, IntIterable actorSerials) {
    if (roomId == null || roomId.isBlank()) {
      return new DestroyReceipt("", false, 0, 0);
    }
    RoomPartition partition = partitions.remove(roomId);
    if (partition == null) {
      return new DestroyReceipt(roomId, false, 0, 0);
    }
    return reclaimPartition(partition, actorSerials);
  }

  public DestroyReceipt onRoomDestroyed(String roomId, int... actorSerials) {
    return onRoomDestroyed(roomId, IntIterable.of(actorSerials));
  }

  public DestroyReceipt onRoomDestroyed(String roomId, Collection<Integer> actorSerials) {
    return onRoomDestroyed(roomId, IntIterable.of(actorSerials));
  }

  public DestroyReceipt onRoomDestroyed(StageRoom room, Session owner) {
    IntIterable actors =
        owner != null && owner.playerSerial() > 0
            ? IntIterable.of(owner.playerSerial())
            : IntIterable.empty();
    return onRoomDestroyed(roomKey(room, owner), actors);
  }

  public ResidueAudit auditResidue() {
    return auditResidue(System.currentTimeMillis());
  }

  public ResidueAudit auditResidue(long nowMs) {
    int activePartitions = 0;
    int activeActors = 0;
    int activeFloors = 0;
    long emittedPackets = 0L;
    for (RoomPartition partition : partitions.values()) {
      activePartitions++;
      List<BuffTickScheduler.FloorEffect> roomFloors = partition.scheduler.activeFloors(nowMs);
      activeFloors += roomFloors.size();
      activeActors += countActiveActors(partition, roomFloors, nowMs);
      emittedPackets += partition.emittedPackets.sum();
    }
    return new ResidueAudit(
        activePartitions, activeActors, activeFloors, silentlyDroppedFloors.sum(), emittedPackets);
  }

  public long silentlyDroppedFloors() {
    return silentlyDroppedFloors.sum();
  }

  @Override
  public void close() {
    List<String> keys = new ArrayList<>(partitions.keySet());
    for (String roomId : keys) {
      onRoomDestroyed(roomId, IntIterable.empty());
    }
  }

  private RoomPartition getOrCreate(String roomId, Consumer<Packet> roomEmitter) {
    String key = requireRoomId(roomId);
    return partitions.computeIfAbsent(
        key, id -> new RoomPartition(id, defaultTickIntervalMs, roomEmitter, null));
  }

  private static DestroyReceipt reclaimPartition(
      RoomPartition partition, IntIterable actorSerials) {
    Set<Integer> actorsToRemove = new HashSet<>(partition.trackedActors);
    if (actorSerials != null) {
      actorSerials.forEachInt(actorsToRemove::add);
    }
    List<BuffTickScheduler.FloorEffect> liveFloors = partition.scheduler.activeFloors(0L);
    for (BuffTickScheduler.FloorEffect floor : liveFloors) {
      actorsToRemove.add(floor.ownerSerial());
    }
    for (int serial : actorsToRemove) {
      partition.scheduler.removeActor(serial);
    }
    for (BuffTickScheduler.FloorEffect leftover : partition.scheduler.activeFloors(0L)) {
      partition.scheduler.removeFloor(leftover.ownerSerial(), leftover.floorSerial());
    }
    partition.trackedActors.clear();
    partition.scheduler.stop();
    return new DestroyReceipt(
        partition.roomId, true, actorsToRemove.size(), liveFloors.size());
  }

  private static int countActiveActors(
      RoomPartition partition, List<BuffTickScheduler.FloorEffect> roomFloors, long nowMs) {
    Set<Integer> alive = new HashSet<>();
    for (BuffTickScheduler.FloorEffect floor : roomFloors) {
      alive.add(floor.ownerSerial());
    }
    for (int serial : partition.trackedActors) {
      if (alive.contains(serial)) {
        continue;
      }
      if (!partition.scheduler.activeBuffs(serial, nowMs).isEmpty()
          || partition.scheduler.actorHp(serial) >= 0.0) {
        alive.add(serial);
      }
    }
    return alive.size();
  }

  private static boolean containsFloor(
      List<BuffTickScheduler.FloorEffect> floors, int ownerSerial, int floorSerial) {
    for (BuffTickScheduler.FloorEffect existing : floors) {
      if (existing.ownerSerial() == ownerSerial && existing.floorSerial() == floorSerial) {
        return true;
      }
    }
    return false;
  }

  private static String requireRoomId(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      throw new IllegalArgumentException("roomId must not be null or blank");
    }
    return roomId;
  }
}
