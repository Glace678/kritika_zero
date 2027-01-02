// 【模块职责】只向已经收到另一角色创建帧的本村观察者推送可合并的位置更新，关卡与战斗事件保持原路。
// 【上游入口与下游输出】GameHandler 传入场景创建回执及原解码器确认后的位置，输出原生村庄位置帧。
// 【线程模型与不变量】短锁保护网格和入队标志；编码和发送回到观察者自己的事件循环，离村或换角即失效。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止从裸包直接改网格。无米制换算或未收到角色创建时不得扩展可见集。
package org.jfzr.net.aoi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.VillageMotionFields.MotionLimits;
import org.jfzr.net.aoi.VillageMotionFields.MotionState;
import org.jfzr.net.aoi.VillageMotionFields.StampKind;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VillagePositionStream {
  private static final Logger log = LoggerFactory.getLogger(VillagePositionStream.class);
  public static final int OP_ACTION_SYNC = 0x66DC;
  public static final int OP_POSITION_SYNC = 0xA8B2;
  public static final int OP_DIRECTION_SYNC = 0x1379;
  private static final int MIN_CAPACITY = 2;
  private static final int CAPACITY = 512;
  private static final long OVERFLOW_LOG_INTERVAL_NANOS = 10_000_000_000L;
  private static final double OUTER_METRES = 90.0;
  private static final double FANOUT_CELL_METRES = 30.0;
  private static final int FANOUT_CELL_SPAN = (int) Math.ceil(OUTER_METRES / FANOUT_CELL_METRES);
  private static final int DEFAULT_MAX_FANOUT_PEERS = 20;
  private static final int DEFAULT_MAX_DRAIN_ENTRIES = 20;
  private static final long DEFAULT_FANOUT_MIN_INTERVAL_MS = 50L;
  private static final long DEFAULT_ACTION_MIN_INTERVAL_MS = 50L;
  private static final long DEFAULT_PULLBACK_MIN_INTERVAL_MS = 200L;
  private static final long MILLIS_TO_NANOS = 1_000_000L;
  private static final long SECOND = 1_000_000_000L;
  private static final int PENDING_FAST_CHECK_LIMIT = 16;
  private static final long PENDING_RECHECK_INTERVAL_NANOS = 250_000_000L;
  private final SessionManager sessions;
  private final BiConsumer<Session, Packet> send;
  private final LongSupplier clock;
  private final double unitsPerMetre;
  private final MotionLimits limits;
  private final long origin;
  private final int maxFanoutPeers;
  private final int maxDrainEntries;
  private final long fanoutMinIntervalNanos;
  private final long actionMinIntervalNanos;
  private final long pullbackMinIntervalNanos;
  private final TieredInterestGrid grid;
  private final SpatialAoiGrid<Session> movementGrid = new SpatialAoiGrid<>(FANOUT_CELL_METRES);
  private final IdentityHashMap<Session, long[]> fanoutTimestamps = new IdentityHashMap<>();
  private final IdentityHashMap<Session, FanoutThrottle> fanoutThrottles = new IdentityHashMap<>();
  private final IdentityHashMap<Session, Seat> active = new IdentityHashMap<>();
  private final IdentityHashMap<Session, MotionState> motionStates = new IdentityHashMap<>();
  private final Seat[] members;
  private final int[] selected;
  private final ArrayList<Session> pendingGameSessions = new ArrayList<>();
  private final ArrayList<Session> trackedNonGameSessions = new ArrayList<>();
  private long lastPendingCheckNanos = Long.MIN_VALUE;
  private int lastSyncedGameCount = -1;
  private long lastSyncedGameHash;
  private boolean allGameSessionsIndexed;
  private int coldSyncCount;
  private long seatOverflowDrops;
  private long lastOverflowLogNanos = Long.MIN_VALUE;

  private static final class Seat {
    final Session session;
    final int slot;
    final int character;
    final RoleBusinessFrames.Scene identity;
    final String village;
    final String sector;
    boolean scheduled;
    float[] position;
    float[] direction;
    Frame frame;

    Seat(Session session, int slot) {
      this.session = session;
      this.slot = slot;
      this.character = session.characterId();
      this.identity = session.sceneIdentity();
      this.village = session.currentStage();
      this.sector = session.combatSector();
    }

    boolean current(SessionManager registry) {
      return session.channel().isActive() && registry.get(session.id()) == session
          && session.stage() == Stage.GAME && session.villageEntry() && session.identityFrameSent()
          && character > 0 && session.characterId() == character
          && identity != null && identity.village() && identity == session.sceneIdentity()
          && identity.actorSerial() == session.playerSerial()
          && village != null && !village.isBlank() && village.equals(session.currentStage())
          && sector != null && !sector.isBlank() && sector.equals(session.combatSector());
    }
  }

  private record Frame(Seat owner, Map<String, Object> values) {}

  private static final class FanoutThrottle {
    long lastPosNanos = Long.MIN_VALUE;
    long lastDirNanos = Long.MIN_VALUE;
    long lastActNanos = Long.MIN_VALUE;
    long lastWakeNanos = Long.MIN_VALUE;
    long windowStartNanos = Long.MIN_VALUE;
    int windowDelivered;
    boolean wakePending;
    ScheduledFuture<?> pendingWakeTask;

    void cancelPendingWake() {
      wakePending = false;
      ScheduledFuture<?> task = pendingWakeTask;
      pendingWakeTask = null;
      if (task != null) {
        task.cancel(false);
      }
    }

    long lastForOpcode(int opcode) {
      if (opcode == OP_POSITION_SYNC) {
        return lastPosNanos;
      }
      if (opcode == OP_DIRECTION_SYNC) {
        return lastDirNanos;
      }
      return lastActNanos;
    }

    void recordOpcode(int opcode, long now) {
      if (opcode == OP_POSITION_SYNC) {
        lastPosNanos = now;
      } else if (opcode == OP_DIRECTION_SYNC) {
        lastDirNanos = now;
      } else {
        lastActNanos = now;
      }
    }
  }

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p14.aoi.enabled", "true"));
  }

  public static boolean spatialAoiEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p9.aoi", "true"));
  }

  public static boolean isMovementUplink(int opcode) {
    return opcode == OP_ACTION_SYNC || opcode == OP_POSITION_SYNC || opcode == OP_DIRECTION_SYNC;
  }

  static double configuredUnitsPerMetre() {
    String scale = System.getProperty("jfzr.p14.aoi.unitsPerMetre", "10.0");
    return Double.parseDouble(scale);
  }

  public static VillagePositionStream configured(GameContext context) {
    if (!isEnabled()) {
      return null;
    }
    return new VillagePositionStream(
        context.sessions(), context::sendPacket, System::nanoTime, configuredUnitsPerMetre());
  }

  public VillagePositionStream(SessionManager registry, BiConsumer<Session, Packet> sink,
      LongSupplier clock, double scale) {
    if (!Double.isFinite(scale) || scale <= 0) {
      throw new IllegalArgumentException("a positive world-units-per-metre scale is required");
    }
    sessions = registry;
    send = sink;
    this.clock = clock;
    unitsPerMetre = scale;
    int seatCapacity = configuredSeatCapacity();
    this.grid = new TieredInterestGrid(seatCapacity);
    this.members = new Seat[seatCapacity];
    this.selected = new int[seatCapacity];
    limits = VillageMotionFields.MotionLimits.fromProperties(scale);
    origin = clock.getAsLong();
    maxFanoutPeers = readIntProp("jfzr.p14.aoi.fanout.maxPeers", DEFAULT_MAX_FANOUT_PEERS, 1);
    maxDrainEntries = readIntProp("jfzr.p14.aoi.drain.maxEntries", DEFAULT_MAX_DRAIN_ENTRIES, 1);
    fanoutMinIntervalNanos =
        readLongProp("jfzr.p14.aoi.fanout.minIntervalMs", DEFAULT_FANOUT_MIN_INTERVAL_MS, 0L)
            * MILLIS_TO_NANOS;
    actionMinIntervalNanos =
        readLongProp("jfzr.p14.aoi.fanout.actionMinIntervalMs", DEFAULT_ACTION_MIN_INTERVAL_MS, 0L)
            * MILLIS_TO_NANOS;
    pullbackMinIntervalNanos =
        readLongProp("jfzr.p14.aoi.pullback.minIntervalMs", DEFAULT_PULLBACK_MIN_INTERVAL_MS, 0L)
            * MILLIS_TO_NANOS;
  }

  private static int configuredSeatCapacity() {
    String raw = System.getProperty("jfzr.aoi.maxVillageSeats");
    if (raw == null || raw.isBlank()) {
      return CAPACITY;
    }
    int parsed = Integer.parseInt(raw.trim());
    return Math.max(MIN_CAPACITY, Math.min(parsed, CAPACITY));
  }

  public int seatCapacity() {
    return members.length;
  }

  public synchronized int activeSeatCount() {
    return active.size();
  }

  public synchronized long seatOverflowDrops() {
    return seatOverflowDrops;
  }

  private static int readIntProp(String key, int fallback, int min) {
    String raw = System.getProperty(key);
    int value = (raw == null || raw.isBlank()) ? fallback : Integer.parseInt(raw.trim());
    if (value < min) {
      throw new IllegalArgumentException(key + " must be >= " + min);
    }
    return value;
  }

  private static long readLongProp(String key, long fallback, long min) {
    String raw = System.getProperty(key);
    long value = (raw == null || raw.isBlank()) ? fallback : Long.parseLong(raw.trim());
    if (value < min) {
      throw new IllegalArgumentException(key + " must be >= " + min);
    }
    return value;
  }

  static long tick(long elapsed) {
    return (elapsed / SECOND) * 60 + (elapsed % SECOND) * 60 / SECOND;
  }

  static long delay(long elapsed) {
    long phase = (elapsed % SECOND) * 60 % SECOND;
    return (SECOND - phase + 59) / 60;
  }

  public static Map<String, Object> entry(int serial, float[] position, float[] direction) {
    Map<String, Float> facing = Map.of("X", direction[0], "Z", direction[2]);
    Map<String, Float> point = Map.of("X", position[0], "Y", position[1], "Z", position[2]);
    return Map.of("Value", Map.of("Serial", Integer.toUnsignedLong(serial),
        "Direction", facing, "Position", point));
  }

  public synchronized void forget(Session session) {
    if (session == null) {
      return;
    }
    movementGrid.remove(session);
    pendingGameSessions.remove(session);
    trackedNonGameSessions.remove(session);
    fanoutTimestamps.remove(session);
    clearFanoutThrottle(session);
    motionStates.remove(session);
    allGameSessionsIndexed = false;
    Seat seat = active.remove(session);
    if (seat != null) {
      seat.scheduled = false;
      grid.forget(seat.slot);
      members[seat.slot] = null;
    }
  }

  private Seat existing(Session session) {
    Seat current = active.get(session);
    if (current != null && !current.current(sessions)) {
      forget(session);
      return null;
    }
    return current;
  }

  private Seat ensure(Session session) {
    if (session == null) {
      return null;
    }
    Seat seat = existing(session);
    if (seat != null) {
      return seat;
    }
    for (int slot = 0; slot < members.length; slot++) {
      if (members[slot] == null) {
        return register(session, slot);
      }
    }
    int reclaimed = reclaimStaleSeats();
    if (reclaimed >= 0) {
      return register(session, reclaimed);
    }
    recordSeatOverflow(session);
    return null;
  }

  private void recordSeatOverflow(Session session) {
    seatOverflowDrops++;
    long now = clock.getAsLong();
    if (lastOverflowLogNanos != Long.MIN_VALUE
        && now - lastOverflowLogNanos < OVERFLOW_LOG_INTERVAL_NANOS) {
      return;
    }
    lastOverflowLogNanos = now;
    log.warn(
        "村庄位置流槽位已满 ({}/{}), 拒绝入座 session={}, 累计溢出={}",
        active.size(),
        members.length,
        session.id(),
        seatOverflowDrops);
  }

  private int reclaimStaleSeats() {
    int firstFree = -1;
    for (int slot = 0; slot < members.length; slot++) {
      Seat candidate = members[slot];
      if (candidate == null) {
        continue;
      }
      boolean stale =
          !candidate.current(sessions)
              || candidate.session.scenePosition() == null
              || candidate.session.sceneDirection() == null;
      if (stale) {
        forget(candidate.session);
        if (firstFree < 0) {
          firstFree = slot;
        }
      }
    }
    return firstFree;
  }

  private Seat register(Session session, int slot) {
    Seat seat = new Seat(session, slot);
    if (!seat.current(sessions) || !refresh(seat)) {
      return null;
    }
    members[slot] = seat;
    active.put(session, seat);
    return seat;
  }

  private boolean refresh(Seat seat) {
    float[] position = seat.session.scenePosition();
    float[] direction = seat.session.sceneDirection();
    if (position == null || position.length < 3 || direction == null || direction.length < 3) {
      forget(seat.session);
      return false;
    }
    if (!validPoint(position) || !withinAnchorTolerance(seat.session, position)) {
      return false;
    }
    if (Arrays.equals(position, seat.position) && Arrays.equals(direction, seat.direction)) {
      return false;
    }
    if (!Float.isFinite(position[0]) || !Float.isFinite(position[1]) || !Float.isFinite(position[2])
        || !Float.isFinite(direction[0]) || !Float.isFinite(direction[1]) || !Float.isFinite(direction[2])) {
      return false;
    }
    if (!seat.current(sessions)) {
      forget(seat.session);
      return false;
    }
    if (!validPoint(position)) {
      return false;
    }
    double x = position[0] / unitsPerMetre;
    double z = position[2] / unitsPerMetre;
    if (!TieredInterestGrid.usable(x, z)) {
      return false;
    }
    grid.place(seat.slot, seat.village, seat.sector, x, z);
    seat.position = position;
    seat.direction = direction;
    seat.frame = new Frame(seat, entry(seat.identity.actorSerial(), position, direction));
    return true;
  }

  public synchronized boolean introduced(Session viewer, Session peer, RoleBusinessFrames.Scene published,
      float[] publishedPosition, float[] publishedDirection) {
    if (peer != null && published != null && peer.sceneIdentity() == published) {
      seedAnchorFromPublished(peer, publishedPosition);
    }
    indexMovementPeer(peer);
    indexMovementPeer(viewer);
    Seat actor = ensure(peer);
    Seat receiver = ensure(viewer);
    if (actor == null || receiver == null || actor.identity != published) {
      return false;
    }
    long now = tick(clock.getAsLong() - origin);
    if (!grid.introduce(receiver.slot, actor.slot, now)) {
      return false;
    }
    if (!Arrays.equals(publishedPosition, actor.position)
        || !Arrays.equals(publishedDirection, actor.direction)) {
      grid.invalidate(receiver.slot, actor.slot);
      wake(receiver);
    }
    return true;
  }

  public synchronized void changed(Session session) {
    if (session == null) {
      return;
    }
    float[] position = session.scenePosition();
    if (position != null && !validPoint(position)) {
      return;
    }
    indexMovementPeer(session);
    Seat actor = existing(session);
    if (actor == null || !refresh(actor)) {
      return;
    }
    grid.evictFarForActor(actor.slot);
    cancelPendingWake(session);
    wakeFollowingViewers(actor);
  }

  private void wakeFollowingViewers(Seat actor) {
    for (Seat viewer : members) {
      if (viewer == null) {
        continue;
      }
      if (!viewer.current(sessions)) {
        forget(viewer.session);
        continue;
      }
      if (viewer == actor || grid.follows(viewer.slot, actor.slot)) {
        wake(viewer);
      }
    }
  }

  private void wake(Seat viewer) {
    if (viewer.scheduled || !grid.watching(viewer.slot)) {
      return;
    }
    viewer.scheduled = true;
    try {
      long wait = delay(clock.getAsLong() - origin);
      viewer.session.channel().eventLoop().schedule(() -> dispatch(viewer), wait, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException closedLoop) {
      forget(viewer.session);
    }
  }

  private synchronized List<Frame> poll(Seat viewer) {
    if (existing(viewer.session) != viewer) {
      return List.of();
    }
    viewer.scheduled = false;
    int count = grid.drain(viewer.slot, tick(clock.getAsLong() - origin), selected, maxDrainEntries);
    if (grid.deferred(viewer.slot)) {
      wake(viewer);
    }
    if (count == 0) {
      return List.of();
    }
    List<Frame> batch = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      Seat peer = members[selected[index]];
      if (peer != null && existing(peer.session) == peer) {
        batch.add(peer.frame);
      }
    }
    return batch;
  }

  private void dispatch(Seat viewer) {
    List<Frame> batch = poll(viewer);
    if (batch.isEmpty() || !viewer.current(sessions)) {
      return;
    }
    List<Map<String, Object>> updates = new ArrayList<>(batch.size());
    for (Frame item : batch) {
      if (item.owner().current(sessions)) {
        updates.add(item.values());
      }
    }
    if (!updates.isEmpty() && viewer.current(sessions)) {
      byte[] payload = StageLifecycleNativeCodec.encode(3872, Map.of("Positions", updates));
      send.accept(viewer.session, new Packet(3872, payload));
    }
  }

  public record ActionSync(
      int serial, int actionSerial, int actionHash, Map<String, String> params,
      float x, float y, float z, short dirX, short dirY, short moveX, short moveY,
      int clientTime, int randomSeed, int prevActionSerial, int prevActionPlayTime, boolean skipValidation) {}

  public record PositionSync(int serial, float x, float y, float z, int timeStamp) {}

  public record DirectionSync(
      int serial, float x, float y, float z, short dirX, short dirY, short moveX, short moveY) {}

  public int onMovementUplink(Session sender, Packet packet) {
    if (sender == null || packet == null || !isMovementUplink(packet.opcode())) {
      return 0;
    }
    if (!canBroadcast(sender)) {
      rollbackToLastAccepted(sender, "cannot_broadcast", null);
      return 0;
    }
    try {
      if (packet.opcode() == OP_POSITION_SYNC) {
        PositionSync p = decodePositionSync(packet.body());
        if (p.serial() != sender.playerSerial()) {
          rollbackToLastAccepted(sender, "position_serial_mismatch", new float[] {p.x(), p.y(), p.z()});
          return 0;
        }
        return broadcastPositionSync(sender, new float[] {p.x(), p.y(), p.z()}, p.timeStamp());
      }
      if (packet.opcode() == OP_DIRECTION_SYNC) {
        DirectionSync d = decodeDirectionSync(packet.body());
        if (d.serial() != sender.playerSerial()) {
          rollbackToLastAccepted(sender, "direction_serial_mismatch", new float[] {d.x(), d.y(), d.z()});
          return 0;
        }
        return broadcastDirectionSync(
            sender, new float[] {d.x(), d.y(), d.z()}, d.dirX(), d.dirY(), d.moveX(), d.moveY());
      }
      ActionSync a = decodeActionSync(packet.body());
      if (a.serial() != sender.playerSerial()) {
        rollbackToLastAccepted(sender, "action_serial_mismatch", new float[] {a.x(), a.y(), a.z()});
        return 0;
      }
      return broadcastActionSync(sender, a);
    } catch (IllegalArgumentException badWire) {
      rollbackToLastAccepted(sender, "bad_wire:" + badWire.getMessage(), null);
      return 0;
    }
  }

  public int broadcastPositionSync(Session sender, float[] pos, int timeStamp) {
    if (!canBroadcast(sender)) {
      rollbackToLastAccepted(sender, "position_cannot_broadcast", pos);
      return 0;
    }
    if (!validPoint(pos)) {
      rollbackToLastAccepted(sender, "position_invalid_point", pos);
      return 0;
    }
    if (!acceptMotion(sender, pos, StampKind.POSITION, timeStamp)) {
      rollbackToLastAccepted(sender, "position_motion_rejected", pos);
      return 0;
    }
    sender.scenePosition(pos);
    recordVillageReturnPosition(sender, pos);
    indexMovementPeer(sender);
    changed(sender);
    int budget = prepareMovementFanout(sender, OP_POSITION_SYNC);
    if (budget <= 0) {
      return 0;
    }
    return fanoutMovement(
        sender, OP_POSITION_SYNC, pos, encodePositionSync(sender.playerSerial(), pos, timeStamp), budget);
  }

  public int broadcastDirectionSync(
      Session sender, float[] pos, short dirX, short dirY, short moveX, short moveY) {
    if (!canBroadcast(sender)) {
      rollbackToLastAccepted(sender, "direction_cannot_broadcast", pos);
      return 0;
    }
    if (!validPoint(pos)) {
      rollbackToLastAccepted(sender, "direction_invalid_point", pos);
      return 0;
    }
    if (!acceptMotion(sender, pos, StampKind.NONE, 0)) {
      rollbackToLastAccepted(sender, "direction_motion_rejected", pos);
      return 0;
    }
    sender.scenePosition(pos);
    recordVillageReturnPosition(sender, pos);
    float dx = dirX;
    float dz = dirY;
    float len = (float) Math.hypot(dx, dz);
    if (len > 0f) {
      sender.sceneDirection(new float[] {dx / len, 0f, dz / len});
    }
    int budget = prepareMovementFanout(sender, OP_DIRECTION_SYNC);
    if (budget <= 0) {
      return 0;
    }
    Packet pkt = encodeDirectionSync(sender.playerSerial(), pos, dirX, dirY, moveX, moveY);
    return fanoutMovement(sender, OP_DIRECTION_SYNC, pos, pkt, budget);
  }

  public int broadcastActionSync(Session sender, ActionSync action) {
    if (action == null
        || !canBroadcast(sender)
        || !VillageMotionFields.validActionParams(action.params())
        || !VillageMotionFields.validFiniteTimeBits(action.clientTime())
        || !VillageMotionFields.validFiniteTimeBits(action.prevActionPlayTime())) {
      rollbackToLastAccepted(sender, "action_invalid_fields", null);
      return 0;
    }
    float[] pos = new float[] {action.x(), action.y(), action.z()};
    if (!validPoint(pos)) {
      rollbackToLastAccepted(sender, "action_invalid_point", pos);
      return 0;
    }
    if (!acceptMotion(sender, pos, StampKind.ACTION, action.clientTime())) {
      rollbackToLastAccepted(sender, "action_motion_rejected", pos);
      return 0;
    }
    sender.scenePosition(pos);
    recordVillageReturnPosition(sender, pos);
    indexMovementPeer(sender);
    changed(sender);
    int budget = prepareMovementFanout(sender, OP_ACTION_SYNC);
    if (budget <= 0) {
      return 0;
    }
    ActionSync sanitized = action.skipValidation() ? new ActionSync(action.serial(), action.actionSerial(), action.actionHash(), action.params(), action.x(), action.y(), action.z(), action.dirX(), action.dirY(), action.moveX(), action.moveY(), action.clientTime(), action.randomSeed(), action.prevActionSerial(), action.prevActionPlayTime(), false) : action;
    return fanoutMovement(sender, OP_ACTION_SYNC, pos, encodeActionSync(sender.playerSerial(), sanitized), budget);
  }

  private static void recordVillageReturnPosition(Session sender, float[] pos) {
    if (sender.villageEntry() && sender.identityFrameSent() && sender.playerSerial() != 0 && sender.characterId() > 0 && sender.currentStage() != null && !sender.currentStage().isBlank() && sender.combatSector() != null && !sender.combatSector().isBlank()) {
      sender.recordVillagePosition(new StageLicenseDao.ReturnPoint((long) sender.characterId(), sender.currentStage(), sender.combatSector(), pos[0], pos[1], pos[2]));
    }
  }

  public synchronized void syncAuthoritativePosition(Session session, float[] pos) {
    if (session == null || !validPoint(pos)) {
      return;
    }
    MotionState state = motionStates.get(session);
    if (state == null) {
      state = new MotionState();
      motionStates.put(session, state);
    }
    if (!state.sameContext(session)) {
      state.resetContext(session, limits);
      clearFanoutThrottle(session);
    }
    float[] anchor = copyPoint(pos);
    state.lastAcceptedPos = anchor;
    state.lastAcceptedNanos = clock.getAsLong();
    state.rejectedStreak = 0;
    session.scenePosition(anchor.clone());
    indexMovementPeer(session);
    Seat actor = existing(session);
    if (actor != null && refresh(actor)) {
      grid.evictFarForActor(actor.slot);
    }
  }

  void rollbackToLastAccepted(Session sender) {
    rollbackToLastAccepted(sender, "rejected", null);
  }

  private void rollbackToLastAccepted(Session sender, String reason, float[] attemptedPos) {
    Packet pullback = prepareRollback(sender, reason, attemptedPos);
    if (pullback != null) {
      send.accept(sender, pullback);
    }
  }

  private synchronized Packet prepareRollback(Session sender, String reason, float[] attemptedPos) {
    if (sender == null || !canBroadcast(sender)) {
      return null;
    }
    MotionState state = motionStates.get(sender);
    float[] anchor = null;
    if (state != null && state.sameContext(sender) && validPoint(state.lastAcceptedPos)) {
      anchor = state.lastAcceptedPos;
    } else if (canBroadcast(sender)
        && (state == null || state.sceneIdentity != sender.sceneIdentity())) {
      float[] identityAnchor = sceneIdentityAnchor(sender);
      if (identityAnchor != null) {
        state = seedAnchor(sender, state, false, identityAnchor, clock.getAsLong());
        anchor = state.lastAcceptedPos;
      }
    }
    if (anchor == null) {
      return null;
    }
    sender.scenePosition(anchor.clone());
    indexMovementPeer(sender);
    Seat actor = existing(sender);
    if (actor != null) {
      refresh(actor);
    }
    state.rejectedStreak++;
    long now = clock.getAsLong();
    boolean pullbackDue = state.lastPullbackNanos == Long.MIN_VALUE
        || now - state.lastPullbackNanos >= pullbackMinIntervalNanos;
    if (!pullbackDue) {
      return null;
    }
    state.lastPullbackNanos = now;
    int pullbackStamp = state.hasPositionTimestamp ? state.lastPositionTimestamp : 0;
    log.warn(
        "Village movement rejected & pullback sent: charId={} serial={} stage={} sector={} reason={} streak={} anchor=({}, {}, {}) attempted={}",
        sender.characterId(),
        sender.playerSerial(),
        sender.currentStage(),
        sender.combatSector(),
        reason,
        state.rejectedStreak,
        anchor[0], anchor[1], anchor[2],
        formatAttemptedPos(attemptedPos));
    return encodePositionSync(sender.playerSerial(), anchor, pullbackStamp);
  }

  private static String formatAttemptedPos(float[] pos) {
    if (pos == null || pos.length < 3) {
      return "n/a";
    }
    return "(" + pos[0] + ", " + pos[1] + ", " + pos[2] + ")";
  }

  private static boolean sameStageContext(MotionState state, Session sender) {
    return state != null
        && state.initialized
        && state.characterId == sender.characterId()
        && state.villageEntry == sender.villageEntry()
        && Objects.equals(state.stage, sender.currentStage())
        && state.stageRoom == sender.stageRoom();
  }

  private static float[] sceneSpawnPoint(Session sender) {
    RoleBusinessFrames.Scene scene = sender.sceneIdentity();
    if (scene == null) {
      return null;
    }
    return new float[] {scene.x(), scene.y(), scene.z()};
  }

  private float[] rollbackAnchor(Session sender, MotionState state) {
    if (sameStageContext(state, sender) && validPoint(state.lastAcceptedPos)) {
      return state.lastAcceptedPos;
    }
    return sceneSpawnPoint(sender);
  }

  private float[] initialAnchor(Session sender, MotionState state, boolean sameCtx) {
    if (sameCtx && state.lastAcceptedPos != null) {
      return state.lastAcceptedPos;
    }
    if (sameStageContext(state, sender) && validPoint(state.lastAcceptedPos)) {
      return state.lastAcceptedPos;
    }
    float[] spawn = sceneSpawnPoint(sender);
    if (spawn != null) {
      return spawn;
    }
    return sender.scenePosition();
  }

  private void seedAnchorFromPublished(Session peer, float[] publishedPosition) {
    if (!validPoint(publishedPosition)) {
      return;
    }
    MotionState state = motionStates.get(peer);
    if (state != null && state.sameContext(peer) && state.lastAcceptedPos != null) {
      return;
    }
    seedAnchor(peer, state, state != null && state.sameContext(peer), publishedPosition, clock.getAsLong());
  }

  private MotionState seedAnchor(
      Session session, MotionState state, boolean sameCtx, float[] anchor, long now) {
    MotionState resolved = ensureMotionState(session, state, sameCtx);
    resolved.lastAcceptedPos = copyPoint(anchor);
    resolved.lastAcceptedNanos = now;
    return resolved;
  }

  private float[] sceneIdentityAnchor(Session session) {
    if (session == null) {
      return null;
    }
    RoleBusinessFrames.Scene identity = session.sceneIdentity();
    if (identity == null || identity.village() != session.villageEntry()) {
      return null;
    }
    float[] anchor = new float[] {identity.x(), identity.y(), identity.z()};
    return validPoint(anchor) ? anchor : null;
  }

  private boolean withinAnchorTolerance(Session session, float[] position) {
    MotionState state = motionStates.get(session);
    boolean sameCtx = state != null && state.sameContext(session);
    float[] anchor;
    double elapsedSeconds;
    if (sameCtx && validPoint(state.lastAcceptedPos)) {
      anchor = state.lastAcceptedPos;
      elapsedSeconds = MotionLimits.clampElapsed((clock.getAsLong() - state.lastAcceptedNanos) / 1e9);
    } else {
      if (state != null && state.sceneIdentity == session.sceneIdentity()) {
        return true;
      }
      anchor = sceneIdentityAnchor(session);
      if (anchor == null) {
        return true;
      }
      elapsedSeconds = 0.0;
    }
    double maxHoriz = (sameCtx ? state.horizBudget : limits.burstMetres()) + limits.maxSpeedMps() * elapsedSeconds;
    double maxClimb = (sameCtx ? state.climbBudget : limits.climbBurstMetres()) + limits.maxClimbSpeedMps() * elapsedSeconds;
    double maxFall = (sameCtx ? state.fallBudget : limits.fallBurstMetres()) + limits.maxFallSpeedMps() * elapsedSeconds;
    double horiz = Math.hypot(position[0] - anchor[0], position[2] - anchor[2]) / unitsPerMetre;
    double dy = (position[1] - anchor[1]) / unitsPerMetre;
    double climb = Math.max(0.0, dy);
    double fall = Math.max(0.0, -dy);
    return horiz <= maxHoriz && climb <= maxClimb && fall <= maxFall;
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }

  private synchronized boolean acceptMotion(Session sender, float[] pos, StampKind kind, int stamp) {
    long now = clock.getAsLong();
    MotionState state = motionStates.get(sender);
    boolean sameCtx = state != null && state.sameContext(sender);
    if (!acceptTimestamp(state, sameCtx, kind, stamp)) {
      return false;
    }
    float[] identityAnchor = null;
    float[] prev;
    if (sameCtx && validPoint(state.lastAcceptedPos)) {
      prev = state.lastAcceptedPos;
    } else {
      if (state == null || state.sceneIdentity != sender.sceneIdentity()) {
        identityAnchor = sceneIdentityAnchor(sender);
      }
      prev = identityAnchor != null ? identityAnchor : sender.scenePosition();
    }
    if (prev != null && prev.length >= 3) {
      double clamped = MotionLimits.clampElapsed(sameCtx ? (now - state.lastAcceptedNanos) / 1e9 : 0.0);
      double availHoriz = (sameCtx ? state.horizBudget : limits.burstMetres()) + limits.maxSpeedMps() * clamped;
      double availClimb = (sameCtx ? state.climbBudget : limits.climbBurstMetres()) + limits.maxClimbSpeedMps() * clamped;
      double availFall = (sameCtx ? state.fallBudget : limits.fallBurstMetres()) + limits.maxFallSpeedMps() * clamped;
      double horiz = Math.hypot(pos[0] - prev[0], pos[2] - prev[2]) / unitsPerMetre;
      double dy = (pos[1] - prev[1]) / unitsPerMetre;
      double climb = Math.max(0.0, dy);
      double fall = Math.max(0.0, -dy);
      if (horiz > availHoriz || climb > availClimb || fall > availFall) {
        if (identityAnchor != null) {
          seedAnchor(sender, state, sameCtx, identityAnchor, now);
        }
        return false;
      }
      state = ensureMotionState(sender, state, sameCtx);
      state.setBudgets(
          Math.min(limits.burstMetres(), availHoriz - horiz),
          Math.min(limits.climbBurstMetres(), availClimb - climb),
          Math.min(limits.fallBurstMetres(), availFall - fall));
    } else {
      state = ensureMotionState(sender, state, sameCtx);
    }
    state.lastAcceptedPos = copyPoint(pos);
    state.rejectedStreak = 0;
    recordAcceptedStamp(state, now, kind, stamp);
    return true;
  }

  private static boolean acceptTimestamp(MotionState state, boolean sameCtx, StampKind kind, int stamp) {
    if (!sameCtx) {
      return true;
    }
    if (kind == StampKind.POSITION
        && state.hasPositionTimestamp
        && (stamp - state.lastPositionTimestamp) < 0) {
      return false;
    }
    return kind != StampKind.ACTION
        || !state.hasActionClientTime
        || (stamp - state.lastActionClientTime) >= 0;
  }

  private MotionState ensureMotionState(Session sender, MotionState state, boolean sameCtx) {
    if (state == null) {
      state = new MotionState();
      motionStates.put(sender, state);
    }
    if (!sameCtx) {
      state.resetContext(sender, limits);
      clearFanoutThrottle(sender);
    }
    return state;
  }

  private static void recordAcceptedStamp(MotionState state, long now, StampKind kind, int stamp) {
    state.lastAcceptedNanos = now;
    if (kind == StampKind.POSITION) {
      state.lastPositionTimestamp = stamp;
      state.hasPositionTimestamp = true;
    } else if (kind == StampKind.ACTION) {
      state.lastActionClientTime = stamp;
      state.hasActionClientTime = true;
    }
  }

  private boolean canBroadcast(Session sender) {
    return sender != null
        && sender.stage() == Stage.GAME
        && sender.identityFrameSent()
        && sender.characterId() > 0
        && sender.playerSerial() != 0
        && sender.currentStage() != null
        && !sender.currentStage().isBlank()
        && sender.channel().isActive();
  }

  private boolean validPoint(float[] pos) {
    return VillageMotionFields.validPoint(pos, limits.maxWorldCoord());
  }

  private record MovementRoomKey(boolean villageEntry, String sector, Object stageRoom) {}

  private static MovementRoomKey movementRoomKey(Session session) {
    boolean village = session.villageEntry();
    String sector = session.combatSector();
    if (sector == null) {
      sector = "";
    }
    Object stageRoom = village ? null : session.stageRoom();
    return new MovementRoomKey(village, sector, stageRoom);
  }

  private synchronized void indexMovementPeer(Session session) {
    indexMovementPeer(session, true);
  }

  private void indexMovementPeer(Session session, boolean invalidateOnSpaceChange) {
    if (session == null) {
      return;
    }
    float[] pos = session.scenePosition();
    if (!canBroadcast(session)
        || (!session.villageEntry() && session.stageRoom() == null)) {
      if (movementGrid.contains(session)) {
        movementGrid.remove(session);
        if (invalidateOnSpaceChange) {
          allGameSessionsIndexed = false;
        }
      }
      return;
    }
    String stage = session.currentStage();
    MovementRoomKey roomKey = movementRoomKey(session);
    boolean spaceChanged =
        invalidateOnSpaceChange
            && movementGrid.contains(session)
            && !movementGrid.matchesSpace(session, stage, roomKey);
    movementGrid.put(
        session,
        stage,
        roomKey,
        pos[0] / unitsPerMetre,
        pos[2] / unitsPerMetre);
    if (spaceChanged) {
      allGameSessionsIndexed = false;
    }
  }

  private boolean nonGameSessionsChanged() {
    for (int i = 0; i < trackedNonGameSessions.size(); i++) {
      Session peer = trackedNonGameSessions.get(i);
      if (peer.stage() == Stage.GAME || sessions.get(peer.id()) != peer) {
        return true;
      }
    }
    return false;
  }

  private static long gameSessionsHash(List<Session> gameSessions) {
    long hash = 0L;
    for (Session peer : gameSessions) {
      long mixed = System.identityHashCode(peer) * 0x9E3779B97F4A7C15L;
      hash += mixed ^ (mixed >>> 32);
    }
    return hash;
  }

  private void relocateDriftedMovementPeers(List<Session> gameSessions) {
    for (Session peer : gameSessions) {
      if (!movementGrid.contains(peer)) {
        continue;
      }
      if (movementGrid.matchesSpace(peer, peer.currentStage(), movementRoomKey(peer))) {
        continue;
      }
      indexMovementPeer(peer);
      if (movementGrid.contains(peer)) {
        continue;
      }
      if (!canBroadcast(peer) || !validPoint(peer.scenePosition())) {
        pendingGameSessions.add(peer);
      } else {
        allGameSessionsIndexed = false;
      }
    }
  }

  private synchronized void ensureMovementGridSynced() {
    List<Session> gameSessions = sessions.byStage(Stage.GAME);
    int gameCount = gameSessions.size();
    long gameHash = gameSessionsHash(gameSessions);
    if (allGameSessionsIndexed
        && movementGrid.size() > 0
        && gameCount == lastSyncedGameCount
        && gameHash == lastSyncedGameHash) {
      if (!pendingGameSessions.isEmpty()) {
        promoteReadyPendingSessions();
      }
      relocateDriftedMovementPeers(gameSessions);
      return;
    }
    coldSyncCount++;
    pendingGameSessions.clear();
    trackedNonGameSessions.clear();
    Collection<Session> snapshot = sessions.all();
    int indexedGameCount = 0;
    boolean allIndexed = true;
    for (Session peer : gameSessions) {
      MovementRoomKey roomKey = movementRoomKey(peer);
      if (movementGrid.contains(peer)
          && movementGrid.matchesSpace(peer, peer.currentStage(), roomKey)) {
        indexedGameCount++;
        continue;
      }
      indexMovementPeer(peer, false);
      if (movementGrid.matchesSpace(peer, peer.currentStage(), roomKey)) {
        indexedGameCount++;
        continue;
      }
      if (!canBroadcast(peer) || !validPoint(peer.scenePosition())) {
        pendingGameSessions.add(peer);
      } else {
        allIndexed = false;
      }
    }
    if (movementGrid.size() > indexedGameCount) {
      movementGrid.removeIf(
          peer -> peer == null || peer.stage() != Stage.GAME || sessions.get(peer.id()) != peer);
    }
    lastPendingCheckNanos = clock.getAsLong();
    allGameSessionsIndexed = allIndexed;
    lastSyncedGameCount = gameCount;
    lastSyncedGameHash = gameHash;
  }

  private void promoteReadyPendingSessions() {
    if (pendingGameSessions.size() > PENDING_FAST_CHECK_LIMIT) {
      long now = clock.getAsLong();
      if (lastPendingCheckNanos != Long.MIN_VALUE
          && now - lastPendingCheckNanos < PENDING_RECHECK_INTERVAL_NANOS) {
        return;
      }
      lastPendingCheckNanos = now;
    }
    for (int i = pendingGameSessions.size() - 1; i >= 0; i--) {
      Session peer = pendingGameSessions.get(i);
      MovementRoomKey roomKey = movementRoomKey(peer);
      if (movementGrid.matchesSpace(peer, peer.currentStage(), roomKey)) {
        removePendingAt(i);
        continue;
      }
      if (!canBroadcast(peer) || !validPoint(peer.scenePosition())) {
        continue;
      }
      indexMovementPeer(peer, false);
      if (movementGrid.matchesSpace(peer, peer.currentStage(), roomKey)) {
        removePendingAt(i);
      }
    }
  }

  private void removePendingAt(int index) {
    int last = pendingGameSessions.size() - 1;
    if (index != last) {
      pendingGameSessions.set(index, pendingGameSessions.get(last));
    }
    pendingGameSessions.remove(last);
  }

  synchronized int coldSyncCount() {
    return coldSyncCount;
  }

  private long aggregateCooldownNanos() {
    return Math.min(fanoutMinIntervalNanos, actionMinIntervalNanos);
  }

  private void cancelPendingWake(Session session) {
    FanoutThrottle throttle = fanoutThrottles.get(session);
    if (throttle != null) {
      throttle.cancelPendingWake();
    }
  }

  private void clearFanoutThrottle(Session session) {
    FanoutThrottle throttle = fanoutThrottles.remove(session);
    if (throttle != null) {
      throttle.cancelPendingWake();
    }
  }

  private long remainingDeferredWakeNanos(FanoutThrottle throttle, long now) {
    long aggWindow = aggregateCooldownNanos();
    if (aggWindow <= 0L) {
      return 0L;
    }
    long remaining = 0L;
    if (throttle.lastWakeNanos != Long.MIN_VALUE) {
      remaining = Math.max(remaining, aggWindow - (now - throttle.lastWakeNanos));
    }
    if (throttle.windowStartNanos != Long.MIN_VALUE
        && throttle.windowDelivered >= maxFanoutPeers) {
      remaining = Math.max(remaining, aggWindow - (now - throttle.windowStartNanos));
    }
    return remaining;
  }

  private void scheduleDeferredWake(Session sender, Seat actor, int opcode) {
    FanoutThrottle throttle = fanoutThrottles.computeIfAbsent(sender, ignored -> new FanoutThrottle());
    throttle.wakePending = true;
    if (throttle.pendingWakeTask != null && !throttle.pendingWakeTask.isDone()) {
      return;
    }
    long now = clock.getAsLong();
    long remaining = remainingDeferredWakeNanos(throttle, now);
    long minInterval = opcode == OP_ACTION_SYNC ? actionMinIntervalNanos : fanoutMinIntervalNanos;
    if (minInterval > 0L) {
      long last = throttle.lastForOpcode(opcode);
      if (last != Long.MIN_VALUE) {
        remaining = Math.max(remaining, minInterval - (now - last));
      }
    }
    scheduleDeferredWakeTask(sender, actor, throttle, remaining);
  }

  private void scheduleDeferredWakeTask(
      Session sender, Seat actor, FanoutThrottle throttle, long remainingNanos) {
    long maxDelay = Math.max(fanoutMinIntervalNanos, aggregateCooldownNanos());
    long clamped = maxDelay > 0L ? Math.min(remainingNanos, maxDelay) : remainingNanos;
    long delayNanos = Math.max(1L, clamped);
    try {
      throttle.pendingWakeTask =
          sender.channel().eventLoop().schedule(
              () -> runDeferredWake(sender, actor), delayNanos, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException closedLoop) {
      forget(sender);
    }
  }

  private synchronized void runDeferredWake(Session sender, Seat expectedActor) {
    FanoutThrottle throttle = fanoutThrottles.get(sender);
    if (throttle == null) {
      return;
    }
    throttle.pendingWakeTask = null;
    if (!throttle.wakePending
        || existing(sender) != expectedActor
        || !expectedActor.current(sessions)) {
      throttle.wakePending = false;
      return;
    }
    long now = clock.getAsLong();
    long remaining = remainingDeferredWakeNanos(throttle, now);
    if (remaining > 0L) {
      scheduleDeferredWakeTask(sender, expectedActor, throttle, remaining);
      return;
    }
    throttle.wakePending = false;
    throttle.lastWakeNanos = now;
    wakeFollowingViewers(expectedActor);
  }

  private synchronized int prepareMovementFanout(Session sender, int opcode) {
    indexMovementPeer(sender);
    Seat actor = existing(sender);
    boolean moved = actor != null && refresh(actor);
    if (moved) {
      grid.evictFarForActor(actor.slot);
    }
    int budget = remainingFanoutBudget(sender, opcode);
    if (budget <= 0) {
      if (moved) {
        scheduleDeferredWake(sender, actor, opcode);
      }
      return 0;
    }
    if (moved) {
      if (canWakeChanged(sender)) {
        cancelPendingWake(sender);
        wakeFollowingViewers(actor);
      } else {
        scheduleDeferredWake(sender, actor, opcode);
      }
    }
    return budget;
  }

  private boolean canWakeChanged(Session sender) {
    long aggWindow = aggregateCooldownNanos();
    if (aggWindow <= 0L) {
      return true;
    }
    long now = clock.getAsLong();
    FanoutThrottle throttle = fanoutThrottles.computeIfAbsent(sender, ignored -> new FanoutThrottle());
    if (throttle.lastWakeNanos != Long.MIN_VALUE && now - throttle.lastWakeNanos < aggWindow) {
      return false;
    }
    throttle.lastWakeNanos = now;
    return true;
  }

  private synchronized int remainingFanoutBudget(Session sender, int opcode) {
    long minInterval = opcode == OP_ACTION_SYNC ? actionMinIntervalNanos : fanoutMinIntervalNanos;
    long aggWindow = aggregateCooldownNanos();
    if (minInterval <= 0L && aggWindow <= 0L) {
      return maxFanoutPeers;
    }
    FanoutThrottle throttle = fanoutThrottles.get(sender);
    if (throttle == null) {
      return maxFanoutPeers;
    }
    long now = clock.getAsLong();
    if (minInterval > 0L) {
      long last = throttle.lastForOpcode(opcode);
      if (last != Long.MIN_VALUE && now - last < minInterval) {
        return 0;
      }
    }
    if (aggWindow > 0L
        && throttle.windowStartNanos != Long.MIN_VALUE
        && now - throttle.windowStartNanos < aggWindow) {
      return Math.max(0, maxFanoutPeers - throttle.windowDelivered);
    }
    return maxFanoutPeers;
  }

  private synchronized void recordFanout(Session sender, int opcode, int delivered) {
    long minInterval = opcode == OP_ACTION_SYNC ? actionMinIntervalNanos : fanoutMinIntervalNanos;
    long aggWindow = aggregateCooldownNanos();
    if (minInterval <= 0L && aggWindow <= 0L) {
      return;
    }
    long now = clock.getAsLong();
    FanoutThrottle throttle = fanoutThrottles.computeIfAbsent(sender, ignored -> new FanoutThrottle());
    if (minInterval > 0L) {
      throttle.recordOpcode(opcode, now);
    }
    if (aggWindow > 0L) {
      if (throttle.windowStartNanos == Long.MIN_VALUE || now - throttle.windowStartNanos >= aggWindow) {
        throttle.windowStartNanos = now;
        throttle.windowDelivered = delivered;
      } else {
        throttle.windowDelivered += delivered;
      }
    }
  }

  private int fanoutMovement(Session sender, int opcode, float[] pos, Packet pkt, int budget) {
    if (budget <= 0) {
      return 0;
    }
    ensureMovementGridSynced();
    double maxDistSq = (OUTER_METRES * unitsPerMetre) * (OUTER_METRES * unitsPerMetre);
    Session[] nearest = new Session[budget];
    double[] nearestDistSq = new double[budget];
    int delivered = 0;
    for (Session peer : movementGrid.nearby(sender, FANOUT_CELL_SPAN)) {
      if (peer == sender) {
        continue;
      }
      if (!canBroadcast(peer)
          || sessions.get(peer.id()) != peer
          || !sameTownAndSector(sender, peer)) {
        reconcileStalePeer(peer);
        continue;
      }
      double distSq = distanceSq(pos, peer.scenePosition());
      if (distSq > maxDistSq) {
        continue;
      }
      delivered = insertNearest(nearest, nearestDistSq, delivered, peer, distSq);
    }
    if (delivered > 0) {
      recordFanout(sender, opcode, delivered);
    }
    for (int i = 0; i < delivered; i++) {
      send.accept(nearest[i], pkt);
    }
    return delivered;
  }

  private synchronized void reconcileStalePeer(Session peer) {
    if (peer == null) {
      return;
    }
    if (sessions.get(peer.id()) != peer) {
      movementGrid.remove(peer);
      allGameSessionsIndexed = false;
      return;
    }
    indexMovementPeer(peer, true);
  }

  private static int insertNearest(
      Session[] nearest, double[] nearestDistSq, int count, Session peer, double distSq) {
    int limit = nearest.length;
    if (count == limit && distSq >= nearestDistSq[limit - 1]) {
      return count;
    }
    int pos = count < limit ? count : limit - 1;
    while (pos > 0 && distSq < nearestDistSq[pos - 1]) {
      nearest[pos] = nearest[pos - 1];
      nearestDistSq[pos] = nearestDistSq[pos - 1];
      pos--;
    }
    nearest[pos] = peer;
    nearestDistSq[pos] = distSq;
    return count < limit ? count + 1 : limit;
  }

  private static boolean sameTownAndSector(Session firstPlayer, Session secondPlayer) {
    if (firstPlayer.villageEntry() != secondPlayer.villageEntry()) {
      return false;
    }
    if (!firstPlayer.villageEntry()
        && (firstPlayer.stageRoom() == null || firstPlayer.stageRoom() != secondPlayer.stageRoom())) {
      return false;
    }
    if (!firstPlayer.currentStage().equals(secondPlayer.currentStage())) {
      return false;
    }
    String sa = firstPlayer.combatSector() == null ? "" : firstPlayer.combatSector();
    String sb = secondPlayer.combatSector() == null ? "" : secondPlayer.combatSector();
    return sa.equals(sb);
  }

  private static double distanceSq(float[] a, float[] b) {
    if (b == null || b.length < 3) {
      return Double.POSITIVE_INFINITY;
    }
    double dx = a[0] - b[0];
    double dz = a[2] - b[2];
    double distSq = dx * dx + dz * dz;
    return Double.isFinite(distSq) ? distSq : Double.POSITIVE_INFINITY;
  }

  public static Packet encodePositionSync(int serial, float[] position, int timeStamp) {
    return VillageMotionFields.encodePositionSync(serial, position, timeStamp);
  }

  public static PositionSync decodePositionSync(byte[] body) {
    return VillageMotionFields.decodePositionSync(body);
  }

  public static Packet encodeDirectionSync(
      int serial, float[] position, short dirX, short dirY, short moveX, short moveY) {
    return VillageMotionFields.encodeDirectionSync(serial, position, dirX, dirY, moveX, moveY);
  }

  public static DirectionSync decodeDirectionSync(byte[] body) {
    return VillageMotionFields.decodeDirectionSync(body);
  }

  public static Packet encodeActionSync(int serial, ActionSync action) {
    return VillageMotionFields.encodeActionSync(serial, action);
  }

  public static ActionSync decodeActionSync(byte[] body) {
    return VillageMotionFields.decodeActionSync(body);
  }
}
