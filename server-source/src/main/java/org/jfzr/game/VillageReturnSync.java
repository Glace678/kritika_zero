// 【模块职责】保存村庄出发坐标并判断返回点是否仍匹配。
// 【上游入口与下游输出】GameHandler 将原生移动报告交给 LootPositionCodec；向副本入口提供 ReturnPoint。
// 【线程模型与不变量】按当前玩家串号、角色、村庄和 sector 对齐；切换位置不沿用他人记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改入门或回城路径时测试不同角色、不同 sector 和缺坐标。

package org.jfzr.game;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VillageReturnSync {
  private static final Logger LOG = LoggerFactory.getLogger(VillageReturnSync.class);
  private static final long RATE_WARN_INTERVAL_NANOS = 1_000_000_000L;
  private static final Map<Session, AuxMotionState> AUX_MOTION_STATES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final class AuxMotionState {
    int characterId;
    String stage;
    String sector;
    RoleBusinessFrames.Scene sceneIdentity;
    long lastAcceptedNanos;
    long lastRateWarnNanos = Long.MIN_VALUE;
    int suppressedRateWarns;
    double horizBudget;
    double climbBudget;
    double fallBudget;
    boolean initialized;

    boolean sameContext(Session session) {
      return initialized
          && characterId == session.characterId()
          && Objects.equals(stage, session.currentStage())
          && Objects.equals(sector, session.combatSector())
          && sceneIdentity == session.sceneIdentity();
    }

    void accept(
        Session session, long now, double nextHoriz, double nextClimb, double nextFall) {
      characterId = session.characterId();
      stage = session.currentStage();
      sector = session.combatSector();
      sceneIdentity = session.sceneIdentity();
      lastAcceptedNanos = now;
      horizBudget = nextHoriz;
      climbBudget = nextClimb;
      fallBudget = nextFall;
      initialized = true;
    }
  }

  private VillageReturnSync() {}

  public static void notePosition(Session clientSession, Packet packet) {
    notePosition(clientSession, packet, System::nanoTime);
  }

  public static void notePosition(Session clientSession, Packet packet, LongSupplier clock) {
    if (packet == null || VillagePositionStream.isMovementUplink(packet.opcode())) {
      return;
    }
    if (!canNoteAuxiliaryPosition(clientSession, packet.opcode())) {
      return;
    }
    LongSupplier resolvedClock = clock == null ? System::nanoTime : clock;
    float[] anchor = clientSession.scenePosition();
    try {
      for (LootPositionCodec.Position position :
          LootPositionCodec.read(packet.opcode(), packet.body())) {
        if (position.serial() == clientSession.playerSerial()) {
          acceptAuxiliaryPosition(clientSession, packet.opcode(), anchor, position, resolvedClock);
        }
      }
    } catch (IllegalArgumentException illegalArgumentException) {
      LOG.debug(
          "[village-return] Rejected incomplete or invalid movement report: {}",
          illegalArgumentException.getMessage());
    }
  }

  private static boolean canNoteAuxiliaryPosition(Session clientSession, int opcode) {
    return clientSession != null
        && clientSession.villageEntry()
        && clientSession.identityFrameSent()
        && clientSession.playerSerial() != 0
        && clientSession.characterId() > 0
        && clientSession.currentStage() != null
        && !clientSession.currentStage().isBlank()
        && clientSession.combatSector() != null
        && !clientSession.combatSector().isBlank()
        && LootPositionCodec.supports(opcode);
  }

  private static void acceptAuxiliaryPosition(
      Session clientSession,
      int opcode,
      float[] anchor,
      LootPositionCodec.Position position,
      LongSupplier clock) {
    if (!VillageMotionFields.isWithinWorldBounds(position.x(), position.y(), position.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds auxiliary position op=0x{} characterId={} pos=({}, {}, {})",
          Integer.toHexString(opcode),
          clientSession.characterId(),
          position.x(),
          position.y(),
          position.z());
      return;
    }
    AuxMotionState state = motionStateFor(clientSession);
    long now = clock.getAsLong();
    synchronized (state) {
      if (anchor == null
          || !VillageMotionFields.isWithinAuxiliaryDisplacement(
              anchor, position.x(), position.y(), position.z())) {
        logRateLimitedRejection(
            clientSession, state, "excessive auxiliary displacement", opcode, position, now);
        return;
      }
      if (!consumeAuxiliaryBudget(clientSession, state, opcode, position, now)) {
        return;
      }
      clientSession.recordVillagePosition(
          new StageLicenseDao.ReturnPoint(
              (long) clientSession.characterId(),
              clientSession.currentStage(),
              clientSession.combatSector(),
              position.x(),
              position.y(),
              position.z()));
      clientSession.scenePosition(position.vector());
    }
  }

  private static AuxMotionState motionStateFor(Session clientSession) {
    synchronized (AUX_MOTION_STATES) {
      return AUX_MOTION_STATES.computeIfAbsent(clientSession, ignored -> new AuxMotionState());
    }
  }

  private static boolean consumeAuxiliaryBudget(
      Session clientSession,
      AuxMotionState state,
      int opcode,
      LootPositionCodec.Position position,
      long now) {
    float[] currentAnchor = clientSession.scenePosition();
    if (!VillageMotionFields.isWithinWorldBounds(currentAnchor)) {
      return false;
    }
    boolean sameCtx = state.sameContext(clientSession);
    double elapsed = sameCtx ? clampElapsedSeconds(now - state.lastAcceptedNanos) : 0.0;
    double availHoriz =
        (sameCtx ? state.horizBudget : VillageMotionFields.DEFAULT_BURST_METRES)
            + VillageMotionFields.DEFAULT_MAX_SPEED_MPS * elapsed;
    double availClimb =
        (sameCtx ? state.climbBudget : VillageMotionFields.DEFAULT_CLIMB_BURST_METRES)
            + VillageMotionFields.DEFAULT_MAX_CLIMB_SPEED_MPS * elapsed;
    double availFall =
        (sameCtx ? state.fallBudget : VillageMotionFields.DEFAULT_FALL_BURST_METRES)
            + VillageMotionFields.DEFAULT_MAX_FALL_SPEED_MPS * elapsed;
    double horiz =
        Math.hypot(
                (double) position.x() - currentAnchor[0],
                (double) position.z() - currentAnchor[2])
            / VillageMotionFields.DEFAULT_UNITS_PER_METRE;
    double dy =
        ((double) position.y() - currentAnchor[1]) / VillageMotionFields.DEFAULT_UNITS_PER_METRE;
    double climb = Math.max(0.0, dy);
    double fall = Math.max(0.0, -dy);
    if (!Double.isFinite(horiz)
        || !Double.isFinite(dy)
        || horiz > availHoriz
        || climb > availClimb
        || fall > availFall) {
      logRateLimitedRejection(
          clientSession, state, "rate-limited auxiliary position", opcode, position, now);
      return false;
    }
    double nextHoriz = Math.min(VillageMotionFields.DEFAULT_BURST_METRES, availHoriz - horiz);
    double nextClimb =
        Math.min(VillageMotionFields.DEFAULT_CLIMB_BURST_METRES, availClimb - climb);
    double nextFall = Math.min(VillageMotionFields.DEFAULT_FALL_BURST_METRES, availFall - fall);
    state.accept(clientSession, now, nextHoriz, nextClimb, nextFall);
    return true;
  }

  private static double clampElapsedSeconds(long elapsedNanos) {
    double seconds = elapsedNanos / 1e9;
    return Math.min(Math.max(0.0, seconds), VillageMotionFields.MAX_BURST_SECONDS);
  }

  private static void logRateLimitedRejection(
      Session clientSession,
      AuxMotionState state,
      String reason,
      int opcode,
      LootPositionCodec.Position position,
      long now) {
    if (state.lastRateWarnNanos == Long.MIN_VALUE
        || now - state.lastRateWarnNanos >= RATE_WARN_INTERVAL_NANOS) {
      int suppressed = state.suppressedRateWarns;
      state.lastRateWarnNanos = now;
      state.suppressedRateWarns = 0;
      LOG.warn(
          "[village-return] Rejected {} op=0x{} characterId={} pos=({}, {}, {}) suppressed={}",
          reason,
          Integer.toHexString(opcode),
          clientSession.characterId(),
          position.x(),
          position.y(),
          position.z(),
          suppressed);
      return;
    }
    state.suppressedRateWarns++;
  }

  public static StageLicenseDao.ReturnPoint departure(Session clientSession) {
    if (clientSession == null
        || !clientSession.villageEntry()
        || !clientSession.identityFrameSent()
        || clientSession.characterId() <= 0
        || clientSession.scenePosition() == null
        || clientSession.currentStage() == null
        || clientSession.currentStage().isBlank()
        || clientSession.combatSector() == null
        || clientSession.combatSector().isBlank()) {
      return null;
    }
    if (!clientSession.villageGateEntered()) {
      float[] floatArray = clientSession.scenePosition();
      if (!VillageMotionFields.isWithinWorldBounds(floatArray)) {
        LOG.warn(
            "[village-return] Rejected out-of-bounds departure scenePosition characterId={}",
            clientSession.characterId());
        return null;
      }
      return new StageLicenseDao.ReturnPoint(
          (long) clientSession.characterId(),
          clientSession.currentStage(),
          clientSession.combatSector(),
          floatArray[0],
          floatArray[1],
          floatArray[2]);
    }
    StageLicenseDao.ReturnPoint returnPoint = clientSession.gateReturnPoint();
    if (returnPoint == null
        || returnPoint.characterId() != (long) clientSession.characterId()
        || !returnPoint.village().equals(clientSession.currentStage())
        || !returnPoint.sector().equals(clientSession.combatSector())) {
      return null;
    }
    if (!VillageMotionFields.isWithinWorldBounds(
        returnPoint.x(), returnPoint.y(), returnPoint.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds gate departure characterId={} pos=({}, {}, {})",
          clientSession.characterId(),
          returnPoint.x(),
          returnPoint.y(),
          returnPoint.z());
      return null;
    }
    return returnPoint;
  }

  public static void enterGate(Session clientSession) {
    if (clientSession != null
        && clientSession.villageEntry()
        && clientSession.identityFrameSent()
        && clientSession.characterId() > 0) {
      clientSession.captureVillageGateReturn();
    }
  }

  public static float[] destination(Session clientSession, long destinationId) {
    if (clientSession == null || !clientSession.villageEntry()) {
      return null;
    }
    StageLicenseDao.ReturnPoint returnPoint = clientSession.pendingVillageReturn();
    if (returnPoint == null
        || returnPoint.characterId() != destinationId
        || !returnPoint.village().equals(clientSession.currentStage())
        || !returnPoint.sector().equals(clientSession.combatSector())) {
      return null;
    }
    if (!VillageMotionFields.isWithinWorldBounds(
        returnPoint.x(), returnPoint.y(), returnPoint.z())) {
      LOG.warn(
          "[village-return] Rejected out-of-bounds destination characterId={} stage={} sector={} pos=({}, {}, {})",
          destinationId,
          returnPoint.village(),
          returnPoint.sector(),
          returnPoint.x(),
          returnPoint.y(),
          returnPoint.z());
      return null;
    }
    return returnPoint.position();
  }
}
