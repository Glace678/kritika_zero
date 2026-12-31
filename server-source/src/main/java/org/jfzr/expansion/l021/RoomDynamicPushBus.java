// 【模块职责】维护副本房间级权威动态事件总线，提供不可变房间实例 ID、严格单调序号、硬一致在房校验、退房零鬼影帧隔离与重连快照原子补推。
// 【上游入口与下游输出】房间生命周期、定时器调度器与 BuffDurationRoomScopedBridge 调用本类路由推帧；底层仅向合法在房成员的 MemberPacketSink 投递。
// 【线程模型与不变量】每房独立 ReentrantLock 串行化事件序号分配与发送；切房先离旧房再入新房避免嵌套锁死锁；每次发送前强校验 currentRoomId == roomInstanceId && !retired。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁将房间实例校验降级为事后日志告警；变更并发路由或重连逻辑后须运行 L021RoomIsolationAndReconnectTest。

package org.jfzr.expansion.l021;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class RoomDynamicPushBus {
  public static final int DEFAULT_MAX_RETIRED_TOMBSTONES = 8192;

  private final AtomicLong roomIdGenerator = new AtomicLong(0L);
  private final AtomicLong memberEpochGenerator = new AtomicLong(0L);
  private final AtomicLong droppedFrameCount = new AtomicLong(0L);
  private final ConcurrentHashMap<String, RoomChannel> rooms = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, SessionBinding> sessionBindings =
      new ConcurrentHashMap<>();
  private final Map<String, Boolean> retiredRoomTombstones;

  public RoomDynamicPushBus() {
    this(DEFAULT_MAX_RETIRED_TOMBSTONES);
  }

  public RoomDynamicPushBus(int maxRetiredTombstones) {
    if (maxRetiredTombstones <= 0) {
      throw new IllegalArgumentException(
          "maxRetiredTombstones must be positive: " + maxRetiredTombstones);
    }
    this.retiredRoomTombstones =
        new LinkedHashMap<>(16, 0.75F, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > maxRetiredTombstones;
          }
        };
  }

  @FunctionalInterface
  public interface MemberPacketSink {
    void deliver(RoomPushedEvent event);
  }

  public record RoomPushedEvent(
      String roomInstanceId,
      long eventSeq,
      int opcode,
      Packet packet,
      boolean snapshotFrame) {}

  public record MemberEndpoint(
      String sessionId, MemberPacketSink sink, BooleanSupplier activeCheck) {
    public MemberEndpoint {
      if (sessionId == null || sessionId.isBlank()) {
        throw new IllegalArgumentException("sessionId must not be null or blank");
      }
      Objects.requireNonNull(sink, "sink must not be null");
      activeCheck = activeCheck == null ? () -> true : activeCheck;
    }

    public static MemberEndpoint of(String sessionId, MemberPacketSink sink) {
      return new MemberEndpoint(sessionId, sink, () -> true);
    }

    public static MemberEndpoint forSession(Session session, Consumer<Packet> packetSender) {
      Objects.requireNonNull(session, "session must not be null");
      Objects.requireNonNull(packetSender, "packetSender must not be null");
      BooleanSupplier active =
          () -> session.characterId() > 0 && session.channel() != null && session.channel().isActive();
      return new MemberEndpoint(
          session.id(), event -> packetSender.accept(event.packet()), active);
    }

    public boolean isActive() {
      return activeCheck.getAsBoolean();
    }
  }

  public record DispatchResult(
      String roomInstanceId, long eventSeq, int deliveredCount, int droppedCount) {}

  public record RejoinDeliveryReceipt(
      String roomInstanceId,
      String sessionId,
      long startSeq,
      long endSeq,
      List<RoomPushedEvent> deliveredEvents) {
    public RejoinDeliveryReceipt {
      deliveredEvents = deliveredEvents == null ? List.of() : List.copyOf(deliveredEvents);
    }
  }

  private record SessionBinding(String roomInstanceId, long memberEpoch) {}

  private record BoundMember(MemberEndpoint endpoint, long memberEpoch) {}

  private static final class RoomChannel {
    final String roomInstanceId;
    final AtomicLong monotonicEventSeq = new AtomicLong(0L);
    final AtomicLong roomGeneration = new AtomicLong(1L);
    final AtomicBoolean retired = new AtomicBoolean(false);
    final ReentrantLock dispatchLock = new ReentrantLock();
    final Map<String, BoundMember> members = new LinkedHashMap<>();

    RoomChannel(String roomInstanceId) {
      this.roomInstanceId = roomInstanceId;
    }
  }

  public String createRoom() {
    String roomInstanceId = "room-" + roomIdGenerator.incrementAndGet();
    createRoom(roomInstanceId);
    return roomInstanceId;
  }

  public long createRoom(String roomInstanceId) {
    validateRoomId(roomInstanceId);
    if (isTombstoned(roomInstanceId)) {
      throw new IllegalStateException("Room already retired: " + roomInstanceId);
    }
    RoomChannel channel = new RoomChannel(roomInstanceId);
    RoomChannel existing = rooms.putIfAbsent(roomInstanceId, channel);
    if (existing != null) {
      throw new IllegalStateException("Room already exists: " + roomInstanceId);
    }
    return channel.roomGeneration.get();
  }

  public long roomGeneration(String roomInstanceId) {
    RoomChannel room = rooms.get(roomInstanceId);
    return room == null ? -1L : room.roomGeneration.get();
  }

  public boolean isRetired(String roomInstanceId) {
    RoomChannel room = rooms.get(roomInstanceId);
    return room == null || room.retired.get();
  }

  public boolean isRoomRetired(String roomInstanceId) {
    if (roomInstanceId == null) {
      return false;
    }
    RoomChannel room = rooms.get(roomInstanceId);
    return (room != null && room.retired.get()) || isTombstoned(roomInstanceId);
  }

  public int activeRoomCount() {
    return rooms.size();
  }

  public int retiredTombstoneCount() {
    synchronized (retiredRoomTombstones) {
      return retiredRoomTombstones.size();
    }
  }

  public long currentEventSeq(String roomInstanceId) {
    RoomChannel room = rooms.get(roomInstanceId);
    return room == null ? 0L : room.monotonicEventSeq.get();
  }

  public String currentRoomOf(String sessionId) {
    if (sessionId == null) {
      return null;
    }
    SessionBinding binding = sessionBindings.get(sessionId);
    return binding == null ? null : binding.roomInstanceId();
  }

  public long droppedFrameCount() {
    return droppedFrameCount.get();
  }

  public Set<String> activeMembers(String roomInstanceId) {
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      return Set.of();
    }
    room.dispatchLock.lock();
    try {
      return Set.copyOf(room.members.keySet());
    } finally {
      room.dispatchLock.unlock();
    }
  }

  public long joinMember(String roomInstanceId, MemberEndpoint member) {
    validateRoomId(roomInstanceId);
    Objects.requireNonNull(member, "member must not be null");
    detachFromOtherRoom(roomInstanceId, member.sessionId());
    RoomChannel room = requireActiveRoom(roomInstanceId);
    room.dispatchLock.lock();
    try {
      if (room.retired.get()) {
        throw new IllegalStateException("Cannot join retired room: " + roomInstanceId);
      }
      return registerMemberLocked(room, member);
    } finally {
      room.dispatchLock.unlock();
    }
  }

  public boolean leaveMember(String roomInstanceId, String sessionId) {
    if (roomInstanceId == null || sessionId == null) {
      return false;
    }
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      return false;
    }
    room.dispatchLock.lock();
    try {
      BoundMember removed = room.members.remove(sessionId);
      if (removed == null) {
        return false;
      }
      sessionBindings.computeIfPresent(
          sessionId,
          (ignored, current) ->
              roomInstanceId.equals(current.roomInstanceId()) ? null : current);
      return true;
    } finally {
      room.dispatchLock.unlock();
    }
  }

  public void retireRoom(String roomInstanceId) {
    if (roomInstanceId == null) {
      return;
    }
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      return;
    }
    room.dispatchLock.lock();
    try {
      if (!room.retired.compareAndSet(false, true)) {
        return;
      }
      room.roomGeneration.incrementAndGet();
      for (String sessionId : room.members.keySet()) {
        sessionBindings.computeIfPresent(
            sessionId,
            (ignored, current) ->
                roomInstanceId.equals(current.roomInstanceId()) ? null : current);
      }
      room.members.clear();
      recordRetiredTombstone(roomInstanceId);
      rooms.remove(roomInstanceId, room);
    } finally {
      room.dispatchLock.unlock();
    }
  }

  public DispatchResult broadcastToRoom(String roomInstanceId, Packet packet) {
    return broadcastInternal(roomInstanceId, -1L, packet);
  }

  public DispatchResult broadcastGuarded(
      String sourceRoomId, long expectedRoomGeneration, Packet packet) {
    return broadcastInternal(sourceRoomId, expectedRoomGeneration, packet);
  }

  public RejoinDeliveryReceipt onMemberRejoin(
      String roomInstanceId,
      MemberEndpoint member,
      RoomReconnectSnapshot.StateProvider stateProvider) {
    validateRoomId(roomInstanceId);
    Objects.requireNonNull(member, "member must not be null");
    Objects.requireNonNull(stateProvider, "stateProvider must not be null");
    detachFromOtherRoom(roomInstanceId, member.sessionId());
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      droppedFrameCount.incrementAndGet();
      return new RejoinDeliveryReceipt(roomInstanceId, member.sessionId(), 0L, 0L, List.of());
    }
    room.dispatchLock.lock();
    try {
      return rejoinLocked(room, member, stateProvider);
    } finally {
      room.dispatchLock.unlock();
    }
  }

  public RejoinDeliveryReceipt onMemberRejoin(
      String roomInstanceId, MemberEndpoint member, RoomReconnectSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot must not be null");
    return onMemberRejoin(roomInstanceId, member, ignored -> snapshot);
  }

  private DispatchResult broadcastInternal(
      String roomInstanceId, long expectedGeneration, Packet packet) {
    if (roomInstanceId == null || packet == null) {
      droppedFrameCount.incrementAndGet();
      return new DispatchResult(roomInstanceId == null ? "" : roomInstanceId, 0L, 0, 1);
    }
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      droppedFrameCount.incrementAndGet();
      return new DispatchResult(roomInstanceId, 0L, 0, 1);
    }
    room.dispatchLock.lock();
    try {
      return dispatchLocked(room, expectedGeneration, packet);
    } finally {
      room.dispatchLock.unlock();
    }
  }

  private DispatchResult dispatchLocked(
      RoomChannel room, long expectedGeneration, Packet packet) {
    if (room.retired.get()
        || (expectedGeneration > 0L && room.roomGeneration.get() != expectedGeneration)) {
      droppedFrameCount.incrementAndGet();
      return new DispatchResult(room.roomInstanceId, room.monotonicEventSeq.get(), 0, 1);
    }
    long seq = room.monotonicEventSeq.incrementAndGet();
    RoomPushedEvent event =
        new RoomPushedEvent(room.roomInstanceId, seq, packet.opcode(), packet, false);
    int delivered = 0;
    int dropped = 0;
    for (BoundMember bound : List.copyOf(room.members.values())) {
      if (isEligibleMember(room, bound)) {
        bound.endpoint().sink().deliver(event);
        delivered++;
      } else {
        dropped++;
        droppedFrameCount.incrementAndGet();
      }
    }
    return new DispatchResult(room.roomInstanceId, seq, delivered, dropped);
  }

  private RejoinDeliveryReceipt rejoinLocked(
      RoomChannel room,
      MemberEndpoint member,
      RoomReconnectSnapshot.StateProvider stateProvider) {
    if (room.retired.get()) {
      droppedFrameCount.incrementAndGet();
      return new RejoinDeliveryReceipt(
          room.roomInstanceId, member.sessionId(), 0L, 0L, List.of());
    }
    long epoch = registerMemberLocked(room, member);
    BoundMember bound = new BoundMember(member, epoch);
    RoomReconnectSnapshot snapshot = stateProvider.capture(room.roomInstanceId);
    if (snapshot == null) {
      return new RejoinDeliveryReceipt(
          room.roomInstanceId, member.sessionId(), 0L, 0L, List.of());
    }
    return deliverSnapshotFramesLocked(room, bound, snapshot.encodeOrderedFrames());
  }

  private RejoinDeliveryReceipt deliverSnapshotFramesLocked(
      RoomChannel room, BoundMember bound, List<Packet> frames) {
    List<RoomPushedEvent> delivered = new ArrayList<>(frames.size());
    long startSeq = 0L;
    long endSeq = 0L;
    for (Packet packet : frames) {
      if (!isEligibleMember(room, bound)) {
        droppedFrameCount.incrementAndGet();
        break;
      }
      long seq = room.monotonicEventSeq.incrementAndGet();
      if (startSeq == 0L) {
        startSeq = seq;
      }
      endSeq = seq;
      RoomPushedEvent event =
          new RoomPushedEvent(room.roomInstanceId, seq, packet.opcode(), packet, true);
      bound.endpoint().sink().deliver(event);
      delivered.add(event);
    }
    return new RejoinDeliveryReceipt(
        room.roomInstanceId, bound.endpoint().sessionId(), startSeq, endSeq, delivered);
  }

  private long registerMemberLocked(RoomChannel room, MemberEndpoint member) {
    long epoch = memberEpochGenerator.incrementAndGet();
    BoundMember bound = new BoundMember(member, epoch);
    room.members.put(member.sessionId(), bound);
    sessionBindings.put(member.sessionId(), new SessionBinding(room.roomInstanceId, epoch));
    return epoch;
  }

  private boolean isEligibleMember(RoomChannel room, BoundMember bound) {
    if (room.retired.get() || !bound.endpoint().isActive()) {
      return false;
    }
    SessionBinding current = sessionBindings.get(bound.endpoint().sessionId());
    return current != null
        && room.roomInstanceId.equals(current.roomInstanceId())
        && current.memberEpoch() == bound.memberEpoch();
  }

  private void detachFromOtherRoom(String targetRoomId, String sessionId) {
    SessionBinding existing = sessionBindings.get(sessionId);
    if (existing != null && !targetRoomId.equals(existing.roomInstanceId())) {
      leaveMember(existing.roomInstanceId(), sessionId);
    }
  }

  private RoomChannel requireActiveRoom(String roomInstanceId) {
    RoomChannel room = rooms.get(roomInstanceId);
    if (room == null) {
      if (isTombstoned(roomInstanceId)) {
        throw new IllegalStateException("Cannot join retired room: " + roomInstanceId);
      }
      throw new IllegalStateException("Room not found: " + roomInstanceId);
    }
    return room;
  }

  private void recordRetiredTombstone(String roomInstanceId) {
    synchronized (retiredRoomTombstones) {
      retiredRoomTombstones.put(roomInstanceId, Boolean.TRUE);
    }
  }

  private boolean isTombstoned(String roomInstanceId) {
    synchronized (retiredRoomTombstones) {
      return retiredRoomTombstones.containsKey(roomInstanceId);
    }
  }

  private static void validateRoomId(String roomInstanceId) {
    if (roomInstanceId == null || roomInstanceId.isBlank()) {
      throw new IllegalArgumentException("roomInstanceId must not be null or blank");
    }
  }
}
