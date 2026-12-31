// 【模块职责】提供村庄坐标安全边界校验、首包出生点权威锚定与统一入村移动/非移动位置闸门。
// 【上游入口与下游输出】供 GameHandler/TownServiceRouter 接线调用；协调 VillagePositionStream、FairPlayReportBridge 与 VillageReturnSync，输出拦截决策与拉回包。
// 【线程模型与不变量】弱引用按会话与流隔离首包锚定上下文，所有坐标快照在写前深拷贝；非安全坐标绝不写入 SessionVillagePose 或触发 SpatialAoiGrid 驱逐。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界或步长阈值时须与 FairPlayReportBridge.SAFE_BOUNDS 及 SpatialAoiGrid 对齐，并复跑 MovementTeleportFuzzTest。
package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;

public final class L057_VillagePoseAuthorityGuard {
  public static final float MAX_SAFE_HORIZONTAL = 100_000f;
  public static final float MAX_SAFE_VERTICAL = 10_000f;
  public static final float MAX_NON_AOI_HORIZ_STEP = 500f;
  public static final float MAX_NON_AOI_VERT_STEP = 150f;
  public static final String ENABLED_PROP = "jfzr.l057.guard.enabled";

  private static final Object NO_STREAM_KEY = new Object();
  private static final WeakHashMap<Session, IdentityHashMap<Object, AnchorContext>> ANCHORS =
      new WeakHashMap<>();

  private L057_VillagePoseAuthorityGuard() {}

  public record Decision(
      boolean allowed,
      String reason,
      float[] lastValidSnapshot,
      Packet pullbackPacket,
      boolean anchorSynced) {
    public Decision {
      lastValidSnapshot = lastValidSnapshot == null ? null : lastValidSnapshot.clone();
    }
  }

  private record AnchorContext(
      int characterId,
      boolean villageEntry,
      String stage,
      String sector,
      RoleBusinessFrames.Scene identity) {
    static AnchorContext of(Session session) {
      return new AnchorContext(
          session.characterId(),
          session.villageEntry(),
          session.currentStage(),
          session.combatSector(),
          session.sceneIdentity());
    }
  }

  private record DecodedMovement(int serial, float x, float y, float z, long clientTs) {}

  public static boolean isGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROP, "true"));
  }

  public static boolean isWithinSafeWorldBounds(float x, float y, float z) {
    return Float.isFinite(x)
        && Float.isFinite(y)
        && Float.isFinite(z)
        && Math.abs(x) <= MAX_SAFE_HORIZONTAL
        && Math.abs(y) <= MAX_SAFE_VERTICAL
        && Math.abs(z) <= MAX_SAFE_HORIZONTAL;
  }

  public static void clearAnchor(Session session) {
    if (session == null) {
      return;
    }
    synchronized (ANCHORS) {
      ANCHORS.remove(session);
    }
  }

  public static Decision guardVillagePacket(
      Session session, Packet packet, VillagePositionStream stream, boolean isAoiMovement) {
    return guardVillagePacket(null, session, packet, stream, isAoiMovement);
  }

  public static Decision guardVillagePacket(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream stream,
      boolean isAoiMovement) {
    if (session == null || packet == null) {
      return new Decision(false, "NULL_INPUT", null, null, false);
    }
    float[] lastValid = captureLastValid(session);
    boolean anchorSynced = ensureFirstPacketAnchor(session, stream, lastValid);
    if (anchorSynced && lastValid == null) {
      lastValid = captureLastValid(session);
    }
    if (isAoiMovement) {
      return guardAoiMovement(db, session, packet, stream, lastValid, anchorSynced);
    }
    return guardNonAoiPacket(db, session, packet, lastValid, anchorSynced);
  }

  private static float[] captureLastValid(Session session) {
    float[] current = session.scenePosition();
    if (isValidSafeVector(current)) {
      return new float[] {current[0], current[1], current[2]};
    }
    return spawnFromIdentity(session);
  }

  private static float[] spawnFromIdentity(Session session) {
    RoleBusinessFrames.Scene identity = session.sceneIdentity();
    if (identity != null && isWithinSafeWorldBounds(identity.x(), identity.y(), identity.z())) {
      return new float[] {identity.x(), identity.y(), identity.z()};
    }
    return null;
  }

  private static boolean isValidSafeVector(float[] pos) {
    return pos != null
        && pos.length >= 3
        && isWithinSafeWorldBounds(pos[0], pos[1], pos[2]);
  }

  private static boolean ensureFirstPacketAnchor(
      Session session, VillagePositionStream stream, float[] fallbackPos) {
    if (!session.villageEntry()) {
      return false;
    }
    AnchorContext current = AnchorContext.of(session);
    Object streamKey = stream != null ? stream : NO_STREAM_KEY;
    synchronized (ANCHORS) {
      IdentityHashMap<Object, AnchorContext> perStream = ANCHORS.get(session);
      if (perStream != null && Objects.equals(perStream.get(streamKey), current)) {
        return false;
      }
      float[] spawnPos = resolveAnchorPoint(session, fallbackPos);
      if (spawnPos == null) {
        return false;
      }
      if (stream != null) {
        stream.syncAuthoritativePosition(session, spawnPos);
      }
      FairPlayReportBridge.recordWarp(session, spawnPos);
      ANCHORS.computeIfAbsent(session, k -> new IdentityHashMap<>()).put(streamKey, current);
      return true;
    }
  }

  private static float[] resolveAnchorPoint(Session session, float[] fallbackPos) {
    float[] spawn = spawnFromIdentity(session);
    if (spawn != null) {
      return spawn;
    }
    return isValidSafeVector(fallbackPos) ? fallbackPos.clone() : null;
  }

  private static Decision guardNonAoiPacket(
      Database db, Session session, Packet packet, float[] lastValid, boolean anchorSynced) {
    if (!LootPositionCodec.supports(packet.opcode())) {
      return new Decision(true, "NON_POSITION_OPCODE", lastValid, null, anchorSynced);
    }
    List<LootPositionCodec.Position> entries;
    try {
      entries = LootPositionCodec.read(packet.opcode(), packet.body());
    } catch (IllegalArgumentException badWire) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return rejectWithPullback(session, "INVALID_WIRE_OR_NONFINITE", lastValid, 0L, anchorSynced);
    }
    String violation = validateNonAoiEntries(session, entries, lastValid);
    if (violation != null) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return rejectWithPullback(session, violation, lastValid, 0L, anchorSynced);
    }
    VillageReturnSync.notePosition(session, packet);
    return new Decision(true, "ALLOWED", lastValid, null, anchorSynced);
  }

  private static String validateNonAoiEntries(
      Session session, List<LootPositionCodec.Position> entries, float[] lastValid) {
    int ownerSerial = session.playerSerial();
    for (LootPositionCodec.Position entry : entries) {
      if (ownerSerial != 0 && entry.serial() != ownerSerial) {
        continue;
      }
      if (!isWithinSafeWorldBounds(entry.x(), entry.y(), entry.z())) {
        return "OUT_OF_SAFE_BOUNDS";
      }
      if (exceedsNonAoiStep(lastValid, entry.x(), entry.y(), entry.z())) {
        return "NON_AOI_STEP_EXCEEDED";
      }
    }
    return null;
  }

  private static boolean exceedsNonAoiStep(float[] lastValid, float x, float y, float z) {
    if (!isValidSafeVector(lastValid)) {
      return false;
    }
    double horiz = Math.hypot((double) x - lastValid[0], (double) z - lastValid[2]);
    double vert = Math.abs((double) y - lastValid[1]);
    return horiz > MAX_NON_AOI_HORIZ_STEP || vert > MAX_NON_AOI_VERT_STEP;
  }

  private static Decision guardAoiMovement(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream stream,
      float[] lastValid,
      boolean anchorSynced) {
    DecodedMovement decoded;
    try {
      decoded = decodeAoiMovement(packet);
    } catch (IllegalArgumentException badWire) {
      reportNonFiniteWire(db, session, badWire);
      return rejectWithPullback(session, "INVALID_WIRE_OR_NONFINITE", lastValid, 0L, anchorSynced);
    }
    if (decoded == null) {
      return new Decision(false, "UNSUPPORTED_AOI_OPCODE", lastValid, null, anchorSynced);
    }
    if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
      return rejectWithPullback(session, "SERIAL_MISMATCH", lastValid, decoded.clientTs(), anchorSynced);
    }
    if (!isWithinSafeWorldBounds(decoded.x(), decoded.y(), decoded.z())) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return rejectWithPullback(session, "OUT_OF_SAFE_BOUNDS", lastValid, decoded.clientTs(), anchorSynced);
    }
    return verifyAndCommitAoi(db, session, packet, stream, decoded, lastValid, anchorSynced);
  }

  private static Decision verifyAndCommitAoi(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream stream,
      DecodedMovement decoded,
      float[] lastValid,
      boolean anchorSynced) {
    float[] pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, decoded.clientTs());
    if (!signal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
      restoreScenePosition(session, lastValid);
      return rejectWithPullback(
          session, "FAIRPLAY_ENFORCED_" + signal.kind().name(), lastValid, decoded.clientTs(), anchorSynced);
    }
    if (stream != null) {
      stream.onMovementUplink(session, packet);
      float[] after = session.scenePosition();
      if (!Arrays.equals(pos, lastValid) && !Arrays.equals(after, pos)) {
        restoreScenePosition(session, lastValid);
        return rejectWithPullback(
            session, "STREAM_MOTION_REJECTED", lastValid, decoded.clientTs(), anchorSynced);
      }
    }
    VillageReturnSync.notePosition(session, packet);
    return new Decision(true, "ALLOWED", lastValid, null, anchorSynced);
  }

  private static DecodedMovement decodeAoiMovement(Packet packet) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int opcode = packet.opcode();
    if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
      var p = VillagePositionStream.decodePositionSync(body);
      return new DecodedMovement(p.serial(), p.x(), p.y(), p.z(), Integer.toUnsignedLong(p.timeStamp()));
    }
    if (opcode == VillagePositionStream.OP_ACTION_SYNC) {
      var a = VillagePositionStream.decodeActionSync(body);
      return new DecodedMovement(a.serial(), a.x(), a.y(), a.z(), Integer.toUnsignedLong(a.clientTime()));
    }
    if (opcode == VillagePositionStream.OP_DIRECTION_SYNC) {
      var d = VillagePositionStream.decodeDirectionSync(body);
      return new DecodedMovement(d.serial(), d.x(), d.y(), d.z(), -1L);
    }
    return null;
  }

  private static void reportNonFiniteWire(Database db, Session session, IllegalArgumentException ex) {
    if (ex.getMessage() != null && ex.getMessage().contains("Nonfinite")) {
      FairPlayReportBridge.checkPosition(
          db, session, new float[] {Float.NaN, Float.NaN, Float.NaN}, -1L);
    }
  }

  private static void restoreScenePosition(Session session, float[] lastValid) {
    if (isValidSafeVector(lastValid)) {
      session.scenePosition(lastValid.clone());
    }
  }

  private static Decision rejectWithPullback(
      Session session, String reason, float[] lastValid, long clientTs, boolean anchorSynced) {
    Packet pullback = buildPullbackPacket(session, lastValid, clientTs);
    return new Decision(false, reason, lastValid, pullback, anchorSynced);
  }

  private static Packet buildPullbackPacket(Session session, float[] lastValid, long clientTs) {
    if (!isValidSafeVector(lastValid) || session.playerSerial() <= 0) {
      return null;
    }
    return VillagePositionStream.encodePositionSync(
        session.playerSerial(), lastValid, (int) Math.max(0L, clientTs));
  }
}
