// 【模块职责】双时钟域隔离守卫胶囊，隔离 0xA8B2（uint32 毫秒）、0x66DC（float32 秒）与 0x1379（无时钟方向）上行包校验。
// 【上游入口与下游输出】对齐 GameHandler.checkAndDispatchAoiMovement 签名；独立校验 0x66DC 动作时钟域后委托 FairPlayReportBridge 与 VillagePositionStream。
// 【线程模型与不变量】按 WeakHashMap<Session, ActionClockState> 同步隔离会话状态并随角色/场景上下文自动重置；拉回包绝不写入 float32 位模式。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 GameHandler/FairPlayReportBridge 契约一致；改后运行 build.py、L057_ActionSyncClockFuzzTest 与 MovementTeleportFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * L057 双时钟域隔离守卫胶囊：解决 {@code OP_ACTION_SYNC (0x66DC)} 的 IEEE-754 单精度浮点秒时钟
 * 与 {@code OP_POSITION_SYNC (0xA8B2)} 的 uint32 毫秒时钟混入同一条时间轴导致的合法动作误杀，
 * 以及强执模式下将浮点位模式写入拉回包 {@code timeStamp} 字段的问题。
 */
public final class L057_ActionSyncClockGuard {
  public static final float MAX_ACTION_CLIENT_TIME_SEC = 1.0e12f;
  public static final long MAX_CLIENT_REORDER_MS = 150L;
  public static final long MAX_CLOCK_ROLLBACK_MS = 1000L;
  public static final long CLOCK_WINDOW_MS = 6000L;
  public static final double SPEED_WINDOW_RATIO = 2.0;
  public static final double SPEED_WINDOW_MARGIN_MS = 500.0;
  public static final int MAX_REORDERS_PER_WINDOW = 6;
  public static final int MAX_MID_ROLLBACKS_PER_WINDOW = 2;

  private static final int WEIGHT_ROLLBACK = 65;
  private static final int WEIGHT_CRITICAL = 100;

  private static final WeakHashMap<Session, ActionClockState> SESSION_STATES = new WeakHashMap<>();

  public enum ClockDomain {
    /** {@code OP_POSITION_SYNC (0xA8B2)}: uint32 毫秒时间戳。 */
    POSITION_MS_U32,
    /** {@code OP_ACTION_SYNC (0x66DC)}: IEEE-754 float32 秒级时间戳。 */
    ACTION_SEC_F32,
    /** {@code OP_DIRECTION_SYNC (0x1379)}: 无时钟字段方向包。 */
    DIRECTION_NO_CLOCK
  }

  public record ClockCheckResult(
      boolean dispatched,
      ClockDomain domain,
      Signal actionClockSignal,
      Signal positionSignal,
      long pullbackTimestampMs) {}

  private static final class ActionClockState {
    boolean contextInitialized;
    int characterId;
    boolean villageEntry;
    String currentStage = "";
    String combatSector = "";
    Object stageRoom;

    long lastPositionTsMs;
    long lastServerMs = -1L;

    long lastActionServerMs = -1L;
    long lastActionClientMs = -1L;
    long windowStartServerMs = -1L;
    long windowStartClientMs = -1L;
    long windowMaxClientMs = -1L;
    int reorderCount;
    int midRollbackCount;

    void ensureContext(Session session) {
      int cid = session.characterId();
      boolean village = session.villageEntry();
      String stage = session.currentStage() == null ? "" : session.currentStage();
      String sector = session.combatSector() == null ? "" : session.combatSector();
      Object room = session.stageRoom();
      if (contextInitialized
          && characterId == cid
          && villageEntry == village
          && Objects.equals(currentStage, stage)
          && Objects.equals(combatSector, sector)
          && stageRoom == room) {
        return;
      }
      contextInitialized = true;
      characterId = cid;
      villageEntry = village;
      currentStage = stage;
      combatSector = sector;
      stageRoom = room;
      resetClocks();
    }

    void resetClocks() {
      lastPositionTsMs = 0L;
      lastServerMs = -1L;
      lastActionServerMs = -1L;
      lastActionClientMs = -1L;
      windowStartServerMs = -1L;
      windowStartClientMs = -1L;
      windowMaxClientMs = -1L;
      reorderCount = 0;
      midRollbackCount = 0;
    }

    long nextServerMs(long rawNowMs) {
      long clamped = Math.max(0L, rawNowMs);
      if (lastServerMs >= 0L && clamped < lastServerMs) {
        return lastServerMs;
      }
      lastServerMs = clamped;
      return clamped;
    }

    Signal observeActionClockMs(long serverNowMs, long actionClientMs) {
      if (lastActionServerMs < 0L) {
        lastActionServerMs = serverNowMs;
        lastActionClientMs = actionClientMs;
        windowStartServerMs = serverNowMs;
        windowStartClientMs = actionClientMs;
        windowMaxClientMs = actionClientMs;
        reorderCount = 0;
        midRollbackCount = 0;
        return Signal.OK;
      }

      if (actionClientMs < lastActionClientMs) {
        long rollbackMs = lastActionClientMs - actionClientMs;
        if (rollbackMs > MAX_CLOCK_ROLLBACK_MS) {
          return new Signal(
              Signal.Kind.CLOCK, WEIGHT_ROLLBACK, (double) (actionClientMs - lastActionClientMs), 0.0, false);
        }
        if (rollbackMs <= MAX_CLIENT_REORDER_MS) {
          reorderCount++;
          if (reorderCount > MAX_REORDERS_PER_WINDOW) {
            return new Signal(
                Signal.Kind.CLOCK, WEIGHT_ROLLBACK, reorderCount, MAX_REORDERS_PER_WINDOW, false);
          }
        } else {
          midRollbackCount++;
          if (midRollbackCount >= MAX_MID_ROLLBACKS_PER_WINDOW) {
            return new Signal(
                Signal.Kind.CLOCK, WEIGHT_ROLLBACK, (double) (actionClientMs - lastActionClientMs), 0.0, false);
          }
        }
      } else {
        lastActionClientMs = actionClientMs;
      }

      lastActionServerMs = serverNowMs;
      if (actionClientMs > windowMaxClientMs) {
        windowMaxClientMs = actionClientMs;
      }

      long dt = serverNowMs - windowStartServerMs;
      if (dt < CLOCK_WINDOW_MS) {
        return Signal.OK;
      }

      long effectiveClient = Math.max(actionClientMs, windowMaxClientMs);
      long advanced = effectiveClient - windowStartClientMs;
      windowStartServerMs = serverNowMs;
      windowStartClientMs = effectiveClient;
      windowMaxClientMs = effectiveClient;
      reorderCount = 0;
      midRollbackCount = 0;

      if (advanced > SPEED_WINDOW_RATIO * dt + SPEED_WINDOW_MARGIN_MS) {
        return new Signal(
            Signal.Kind.CLOCK, WEIGHT_CRITICAL, (double) advanced / dt, SPEED_WINDOW_RATIO, true);
      }
      return Signal.OK;
    }
  }

  private L057_ActionSyncClockGuard() {}

  /** 显式清理会话在独立动作时钟守卫中的状态，防止长连接重用或断开后残留。 */
  public static void clearState(Session session) {
    if (session == null) {
      return;
    }
    synchronized (SESSION_STATES) {
      SESSION_STATES.remove(session);
    }
  }

  /**
   * 与 {@code GameHandler.checkAndDispatchAoiMovement} 签名对齐的统一入口，
   * 次日解除写锁后可在 {@code GameHandler} 中单行委托调用。
   */
  public static boolean checkAndDispatchAoiMovement(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      BiConsumer<Session, Packet> pullbackSender) {
    return evaluateAoiPacket(
            db, session, packet, villagePositions, pullbackSender, System::currentTimeMillis)
        .dispatched();
  }

  /** 纯判定与分发入口（默认使用系统毫秒时钟），便于上层检查与测试。 */
  public static ClockCheckResult evaluateAoiPacket(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      BiConsumer<Session, Packet> pullbackSender) {
    return evaluateAoiPacket(
        db, session, packet, villagePositions, pullbackSender, System::currentTimeMillis);
  }

  /**
   * 可注入单调服务端毫秒时钟的完整判定与分发入口，便于确定性回归与模糊测试。
   */
  public static ClockCheckResult evaluateAoiPacket(
      Database db,
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      BiConsumer<Session, Packet> pullbackSender,
      LongSupplier serverClockMs) {
    if (session == null || packet == null) {
      return new ClockCheckResult(false, null, Signal.OK, Signal.OK, 0L);
    }

    LongSupplier clock = serverClockMs == null ? System::currentTimeMillis : serverClockMs;
    int opcode = packet.opcode();
    ClockDomain domain = domainForOpcode(opcode);
    byte[] body = packet.body() == null ? new byte[0] : packet.body();

    ActionClockState state = stateOf(session);
    long currentPullbackTsMs;
    synchronized (state) {
      state.ensureContext(session);
      currentPullbackTsMs = state.lastPositionTsMs;
    }

    try {
      if (domain == ClockDomain.POSITION_MS_U32) {
        var decoded = VillagePositionStream.decodePositionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return new ClockCheckResult(false, domain, Signal.OK, Signal.OK, currentPullbackTsMs);
        }
        float[] pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        long posTsMs = Integer.toUnsignedLong(decoded.timeStamp());
        Signal positionSignal = FairPlayReportBridge.checkPosition(db, session, pos, posTsMs);
        long pullbackTsMs;
        synchronized (state) {
          state.ensureContext(session);
          if (positionSignal.allowedEvent()) {
            state.lastPositionTsMs = posTsMs;
          }
          pullbackTsMs = state.lastPositionTsMs;
        }
        if (!positionSignal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
          sendPullback(session, pullbackSender, pullbackTsMs);
          return new ClockCheckResult(false, domain, Signal.OK, positionSignal, pullbackTsMs);
        }
        dispatchAccepted(session, packet, villagePositions, true, pos, posTsMs);
        return new ClockCheckResult(true, domain, Signal.OK, positionSignal, pullbackTsMs);
      }

      if (domain == ClockDomain.ACTION_SEC_F32) {
        var decoded = VillagePositionStream.decodeActionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return new ClockCheckResult(false, domain, Signal.OK, Signal.OK, currentPullbackTsMs);
        }
        float[] pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        float clientTimeSec = Float.intBitsToFloat(decoded.clientTime());

        if (!Float.isFinite(clientTimeSec)
            || clientTimeSec < 0.0f
            || clientTimeSec > MAX_ACTION_CLIENT_TIME_SEC) {
          double observed = Float.isFinite(clientTimeSec) ? (double) clientTimeSec : -1.0;
          double allowed = clientTimeSec < 0.0f ? 0.0 : (double) MAX_ACTION_CLIENT_TIME_SEC;
          Signal badTimeSignal = new Signal(Signal.Kind.CLOCK, WEIGHT_ROLLBACK, observed, allowed, false);
          if (FairPlayReportBridge.enforceReportsEnabled()) {
            sendPullback(session, pullbackSender, currentPullbackTsMs);
          }
          return new ClockCheckResult(false, domain, badTimeSignal, Signal.OK, currentPullbackTsMs);
        }

        long actionClientMs = Math.round((double) clientTimeSec * 1000.0);
        Signal actionClockSignal;
        long pullbackTsMs;
        synchronized (state) {
          state.ensureContext(session);
          long serverNowMs = state.nextServerMs(clock.getAsLong());
          actionClockSignal = state.observeActionClockMs(serverNowMs, actionClientMs);
          pullbackTsMs = state.lastPositionTsMs;
        }

        Signal positionSignal = Signal.OK;
        if (actionClockSignal.allowedEvent()) {
          positionSignal = FairPlayReportBridge.checkPosition(db, session, pos, -1L);
        }

        boolean allowed = actionClockSignal.allowedEvent() && positionSignal.allowedEvent();
        if (!allowed && FairPlayReportBridge.enforceReportsEnabled()) {
          sendPullback(session, pullbackSender, pullbackTsMs);
          return new ClockCheckResult(false, domain, actionClockSignal, positionSignal, pullbackTsMs);
        }

        dispatchAccepted(session, packet, villagePositions, false, pos, -1L);
        return new ClockCheckResult(true, domain, actionClockSignal, positionSignal, pullbackTsMs);
      }

      if (domain == ClockDomain.DIRECTION_NO_CLOCK) {
        var decoded = VillagePositionStream.decodeDirectionSync(body);
        if (session.playerSerial() > 0 && decoded.serial() != session.playerSerial()) {
          return new ClockCheckResult(false, domain, Signal.OK, Signal.OK, currentPullbackTsMs);
        }
        float[] pos = new float[] {decoded.x(), decoded.y(), decoded.z()};
        Signal positionSignal = FairPlayReportBridge.checkPosition(db, session, pos, -1L);
        if (!positionSignal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
          sendPullback(session, pullbackSender, currentPullbackTsMs);
          return new ClockCheckResult(false, domain, Signal.OK, positionSignal, currentPullbackTsMs);
        }
        dispatchAccepted(session, packet, villagePositions, false, pos, -1L);
        return new ClockCheckResult(true, domain, Signal.OK, positionSignal, currentPullbackTsMs);
      }
    } catch (IllegalArgumentException badWire) {
      Signal wireSignal = Signal.OK;
      if (badWire.getMessage() != null && badWire.getMessage().contains("Nonfinite")) {
        wireSignal =
            FairPlayReportBridge.checkPosition(
                db, session, new float[] {Float.NaN, Float.NaN, Float.NaN}, -1L);
      }
      return new ClockCheckResult(false, domain, Signal.OK, wireSignal, currentPullbackTsMs);
    }

    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    return new ClockCheckResult(true, null, Signal.OK, Signal.OK, currentPullbackTsMs);
  }

  /** 将 opcode 映射到显式时钟域枚举；未识别 opcode 返回 null。 */
  public static ClockDomain domainForOpcode(int opcode) {
    if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
      return ClockDomain.POSITION_MS_U32;
    }
    if (opcode == VillagePositionStream.OP_ACTION_SYNC) {
      return ClockDomain.ACTION_SEC_F32;
    }
    if (opcode == VillagePositionStream.OP_DIRECTION_SYNC) {
      return ClockDomain.DIRECTION_NO_CLOCK;
    }
    return null;
  }

  private static ActionClockState stateOf(Session session) {
    synchronized (SESSION_STATES) {
      return SESSION_STATES.computeIfAbsent(session, ignored -> new ActionClockState());
    }
  }

  private static void sendPullback(
      Session session, BiConsumer<Session, Packet> pullbackSender, long pullbackTimestampMs) {
    float[] lastValid = session.scenePosition();
    if (pullbackSender != null
        && lastValid != null
        && lastValid.length >= 3
        && session.playerSerial() > 0) {
      pullbackSender.accept(
          session,
          VillagePositionStream.encodePositionSync(
              session.playerSerial(), lastValid, (int) Math.max(0L, pullbackTimestampMs)));
    }
  }

  private static void dispatchAccepted(
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      boolean recordVerifiedPosition,
      float[] pos,
      long posTsMs) {
    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    if (recordVerifiedPosition) {
      P12CombatReports.recordVerifiedPositionSync(session, pos, posTsMs);
    }
  }
}
