// 【模块职责】只向已经收到另一角色创建帧的本村观察者推送可合并的位置更新，关卡与战斗事件保持原路。
// 【上游入口与下游输出】GameHandler 传入场景创建回执及原解码器确认后的位置，输出原生村庄位置帧。
// 【线程模型与不变量】短锁保护网格和入队标志；编码和发送回到观察者自己的事件循环，离村或换角即失效。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止从裸包直接改网格。无米制换算或未收到角色创建时不得扩展可见集。
package org.jfzr.net.aoi;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillagePositionStream {
  public static final int OP_ACTION_SYNC = 0x66DC;
  public static final int OP_POSITION_SYNC = 0xA8B2;
  public static final int OP_DIRECTION_SYNC = 0x1379;
  private static final int MAP_TYPE_TAG = 52878;
  private static final int CAPACITY = 512;
  private static final double OUTER_METRES = 90.0;
  private static final long SECOND = 1_000_000_000L;
  private final SessionManager sessions;
  private final BiConsumer<Session, Packet> send;
  private final LongSupplier clock;
  private final double unitsPerMetre;
  private final long origin;
  private final TieredInterestGrid grid = new TieredInterestGrid(CAPACITY);
  private final SpatialAoiGrid.Scenes spatial = new SpatialAoiGrid.Scenes();
  private final IdentityHashMap<Session, Seat> active = new IdentityHashMap<>();
  private final Seat[] members = new Seat[CAPACITY];
  private final int[] selected = new int[CAPACITY];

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

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p14.aoi.enabled", "true"));
  }

  public static boolean spatialAoiEnabled() {
    return Boolean.parseBoolean(System.getProperty("jfzr.p9.aoi", "true"));
  }

  public static boolean isMovementUplink(int opcode) {
    return opcode == OP_ACTION_SYNC || opcode == OP_POSITION_SYNC || opcode == OP_DIRECTION_SYNC;
  }

  public static VillagePositionStream configured(GameContext context) {
    if (!isEnabled()) {
      return null;
    }
    String scale = System.getProperty("jfzr.p14.aoi.unitsPerMetre", "10.0");
    return new VillagePositionStream(
        context.sessions(), context::sendPacket, System::nanoTime, Double.parseDouble(scale));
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
    origin = clock.getAsLong();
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
    spatial.forget(session);
    Seat seat = active.remove(session);
    if (seat != null) {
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
    Seat seat = existing(session);
    if (seat != null) {
      return seat;
    }
    for (int slot = 0; slot < members.length; slot++) {
      if (members[slot] == null) {
        return register(session, slot);
      }
    }
    return null;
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
    if (position == null || direction == null) {
      forget(seat.session);
      return false;
    }
    if (Arrays.equals(position, seat.position) && Arrays.equals(direction, seat.direction)) {
      return false;
    }
    double x = position[0] / unitsPerMetre;
    double z = position[2] / unitsPerMetre;
    if (!TieredInterestGrid.usable(x, z) || !seat.current(sessions)) {
      forget(seat.session);
      return false;
    }
    grid.place(seat.slot, seat.village, seat.sector, x, z);
    seat.position = position;
    seat.direction = direction;
    seat.frame = new Frame(seat, entry(seat.identity.actorSerial(), position, direction));
    return true;
  }

  public synchronized void introduced(Session viewer, Session peer, RoleBusinessFrames.Scene published,
      float[] publishedPosition, float[] publishedDirection) {
    Seat actor = ensure(peer);
    Seat receiver = ensure(viewer);
    if (actor == null || receiver == null || actor.identity != published) {
      return;
    }
    long now = tick(clock.getAsLong() - origin);
    if (!grid.introduce(receiver.slot, actor.slot, now)) {
      return;
    }
    if (!Arrays.equals(publishedPosition, actor.position)
        || !Arrays.equals(publishedDirection, actor.direction)) {
      grid.invalidate(receiver.slot, actor.slot);
      wake(receiver);
    }
  }

  public synchronized void changed(Session session) {
    Seat actor = existing(session);
    if (actor == null || !refresh(actor)) {
      return;
    }
    for (Seat viewer : members) {
      if (viewer != null && (viewer == actor || grid.follows(viewer.slot, actor.slot))) {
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
    int count = grid.drain(viewer.slot, tick(clock.getAsLong() - origin), selected);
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
    if (sender == null || packet == null || !isMovementUplink(packet.opcode()) || !canBroadcast(sender)) {
      return 0;
    }
    try {
      if (packet.opcode() == OP_POSITION_SYNC) {
        PositionSync p = decodePositionSync(packet.body());
        if (p.serial() != sender.playerSerial()) {
          return 0;
        }
        return broadcastPositionSync(sender, new float[] {p.x(), p.y(), p.z()}, p.timeStamp());
      }
      if (packet.opcode() == OP_DIRECTION_SYNC) {
        DirectionSync d = decodeDirectionSync(packet.body());
        if (d.serial() != sender.playerSerial()) {
          return 0;
        }
        return broadcastDirectionSync(
            sender, new float[] {d.x(), d.y(), d.z()}, d.dirX(), d.dirY(), d.moveX(), d.moveY());
      }
      ActionSync a = decodeActionSync(packet.body());
      if (a.serial() != sender.playerSerial()) {
        return 0;
      }
      return broadcastActionSync(sender, a);
    } catch (IllegalArgumentException badWire) {
      return 0;
    }
  }

  public int broadcastPositionSync(Session sender, float[] pos, int timeStamp) {
    if (!canBroadcast(sender) || !validPoint(pos)) {
      return 0;
    }
    sender.scenePosition(pos);
    spatial.update(sender);
    changed(sender);
    return fanoutMovement(sender, pos, encodePositionSync(sender.playerSerial(), pos, timeStamp));
  }

  public int broadcastDirectionSync(
      Session sender, float[] pos, short dirX, short dirY, short moveX, short moveY) {
    if (!canBroadcast(sender) || !validPoint(pos)) {
      return 0;
    }
    sender.scenePosition(pos);
    float dx = dirX;
    float dz = dirY;
    float len = (float) Math.hypot(dx, dz);
    if (len > 0f) {
      sender.sceneDirection(new float[] {dx / len, 0f, dz / len});
    }
    spatial.update(sender);
    changed(sender);
    Packet pkt = encodeDirectionSync(sender.playerSerial(), pos, dirX, dirY, moveX, moveY);
    return fanoutMovement(sender, pos, pkt);
  }

  public int broadcastActionSync(Session sender, ActionSync action) {
    if (action == null || !canBroadcast(sender)) {
      return 0;
    }
    float[] pos = new float[] {action.x(), action.y(), action.z()};
    if (!validPoint(pos)) {
      return 0;
    }
    sender.scenePosition(pos);
    spatial.update(sender);
    changed(sender);
    return fanoutMovement(sender, pos, encodeActionSync(sender.playerSerial(), action));
  }

  private boolean canBroadcast(Session sender) {
    return sender != null
        && sender.stage() == Stage.GAME
        && sender.characterId() > 0
        && sender.playerSerial() != 0
        && sender.currentStage() != null
        && !sender.currentStage().isBlank()
        && sender.channel().isActive();
  }

  private static boolean validPoint(float[] pos) {
    return pos != null
        && pos.length == 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private int fanoutMovement(Session sender, float[] pos, Packet pkt) {
    double maxDistSq = (OUTER_METRES * unitsPerMetre) * (OUTER_METRES * unitsPerMetre);
    int delivered = 0;
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (peer == sender || !canBroadcast(peer) || !sameTownAndSector(sender, peer)) {
        continue;
      }
      if (!withinRange(pos, peer.scenePosition(), maxDistSq)) {
        continue;
      }
      send.accept(peer, pkt);
      delivered++;
    }
    return delivered;
  }

  private static boolean sameTownAndSector(Session firstPlayer, Session secondPlayer) {
    if (firstPlayer.villageEntry() != secondPlayer.villageEntry()) {
      return false;
    }
    if (!firstPlayer.currentStage().equals(secondPlayer.currentStage())) {
      return false;
    }
    String sa = firstPlayer.combatSector() == null ? "" : firstPlayer.combatSector();
    String sb = secondPlayer.combatSector() == null ? "" : secondPlayer.combatSector();
    return sa.equals(sb);
  }

  private static boolean withinRange(float[] a, float[] b, double maxDistSq) {
    if (b == null || b.length < 3) {
      return false;
    }
    double dx = a[0] - b[0];
    double dz = a[2] - b[2];
    return dx * dx + dz * dz <= maxDistSq;
  }

  public static Packet encodePositionSync(int serial, float[] pos, int timeStamp) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).f32(pos[0]).f32(pos[1]).f32(pos[2]).u32(timeStamp);
    return new Packet(OP_POSITION_SYNC, w.toByteArray());
  }

  public static PositionSync decodePositionSync(byte[] body) {
    PacketReader r = new PacketReader(body);
    if (r.remaining() < 20) {
      throw new IllegalArgumentException("Truncated PositionSyncPacket (0xA8B2)");
    }
    int serial = (int) r.u32();
    float x = f32(r);
    float y = f32(r);
    float z = f32(r);
    int ts = (int) r.u32();
    return new PositionSync(serial, x, y, z, ts);
  }

  public static Packet encodeDirectionSync(
      int serial, float[] pos, short dirX, short dirY, short moveX, short moveY) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).f32(pos[0]).f32(pos[1]).f32(pos[2]);
    w.u16(dirX).u16(dirY).u16(moveX).u16(moveY);
    return new Packet(OP_DIRECTION_SYNC, w.toByteArray());
  }

  public static DirectionSync decodeDirectionSync(byte[] body) {
    PacketReader r = new PacketReader(body);
    if (r.remaining() < 24) {
      throw new IllegalArgumentException("Truncated DirectionSyncPacket (0x1379)");
    }
    int serial = (int) r.u32();
    float x = f32(r);
    float y = f32(r);
    float z = f32(r);
    return new DirectionSync(
        serial, x, y, z, (short) r.u16(), (short) r.u16(), (short) r.u16(), (short) r.u16());
  }

  public static Packet encodeActionSync(int serial, ActionSync a) {
    PacketWriter w = new PacketWriter();
    w.u32(serial).u32(a.actionSerial()).u32(a.actionHash());
    Map<String, String> params = a.params() == null ? Map.of() : a.params();
    boolean hasParams = !params.isEmpty();
    w.u8(hasParams ? 1 : 0);
    if (hasParams) {
      w.u16(OpcodeHash.hash16("Params")).u16(MAP_TYPE_TAG).u32(params.size());
      for (var e : params.entrySet()) {
        writeWString(w, e.getKey());
        writeWString(w, e.getValue());
      }
    }
    w.f32(a.x()).f32(a.y()).f32(a.z());
    w.u16(a.dirX()).u16(a.dirY()).u16(a.moveX()).u16(a.moveY());
    w.u32(a.clientTime()).u32(a.randomSeed()).u32(a.prevActionSerial()).u32(a.prevActionPlayTime());
    w.u8(a.skipValidation() ? 1 : 0);
    return new Packet(OP_ACTION_SYNC, w.toByteArray());
  }

  public static ActionSync decodeActionSync(byte[] body) {
    PacketReader r = new PacketReader(body);
    int serial = (int) r.u32();
    int actionSerial = (int) r.u32();
    int actionHash = (int) r.u32();
    boolean hasParams = r.u8() != 0;
    Map<String, String> params = new java.util.LinkedHashMap<>();
    if (hasParams) {
      if (r.u16() != OpcodeHash.hash16("Params") || r.u16() != MAP_TYPE_TAG) {
        throw new IllegalArgumentException("Invalid ActionSync Params header");
      }
      int count = (int) r.u32();
      if (count < 0 || count > 128) {
        throw new IllegalArgumentException("ActionSync Params count out of bounds");
      }
      for (int i = 0; i < count; i++) {
        params.put(readWString(r), readWString(r));
      }
    }
    float x = f32(r);
    float y = f32(r);
    float z = f32(r);
    short dx = (short) r.u16();
    short dy = (short) r.u16();
    short mx = (short) r.u16();
    short my = (short) r.u16();
    return new ActionSync(
        serial, actionSerial, actionHash, params, x, y, z, dx, dy, mx, my,
        (int) r.u32(), (int) r.u32(), (int) r.u32(), (int) r.u32(), r.u8() != 0);
  }

  private static float f32(PacketReader r) {
    float v = Float.intBitsToFloat((int) r.u32());
    if (!Float.isFinite(v)) {
      throw new IllegalArgumentException("Nonfinite movement coordinate");
    }
    return v;
  }

  private static String readWString(PacketReader r) {
    int count = r.u16();
    if (count == 0 || r.remaining() < count * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wstring");
    }
    byte[] raw = r.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWString(PacketWriter w, String s) {
    String safe = s == null ? "" : s;
    w.u16(safe.length() + 1);
    w.bytes(safe.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
  }
}
