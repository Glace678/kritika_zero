// 【模块职责】转入载具、等级奖励和铭刻等经识别的原生功能。
// 【上游入口与下游输出】P4FeatureRouter 调用；通过对应结构编码结果并执行已支持业务。
// 【线程模型与不变量】包形状成立不代表功能具备条件；不可凭回执更新无证字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更前核对具体请求和回复，并保留未经证实路径的拒绝。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Phase 8 binary-verified native gameplay router for: - ServantSystem: 0x1089 RideVehicle (Both @
 * 0x01619189) - DeadlySkillSystem: 0x4DF6 DeadlySkillModeChangePacket (Both @ 0x020d3ce0) -
 * LevelUpRewardSystem: 0x1F72 -> 0xCEF6, 0x60ED -> 0x7F33, 0x31BA -> 0xD5C6 - ImprintingSystem:
 * 0x2D1E -> 0xEAF6, 0xD823 -> 0xC0C1, 0xDE4F -> 0xDB9C, 0x1C9A -> 0xDEAA
 */
public final class Phase8GameplayRouter {
  private static final int OP_RIDE_VEHICLE = 0x1089;
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;

  private static final int OP_LV_DAILY_C2S = 0x1F72, OP_LV_DAILY_S2C = 0xCEF6;
  private static final int OP_LV_POINT_C2S = 0x60ED, OP_LV_POINT_S2C = 0x7F33;
  private static final int OP_LV_REWARD_C2S = 0x31BA, OP_LV_REWARD_S2C = 0xD5C6;
  private static final int OP_IMP_EQUIP_C2S = 0x2D1E, OP_IMP_EQUIP_S2C = 0xEAF6;
  private static final int OP_IMP_UNEQUIP_C2S = 0xD823, OP_IMP_UNEQUIP_S2C = 0xC0C1;
  private static final int OP_IMP_COMPOSE_C2S = 0xDE4F, OP_IMP_COMPOSE_S2C = 0xDB9C;
  private static final int OP_IMP_DISASM_C2S = 0x1C9A, OP_IMP_DISASM_S2C = 0xDEAA;

  private static final String GAUGE_DATA_TYPE = "Apple::GaugeData";
  public static final long SERVER_MAX_AWAKENING_GAUGE = 1000L;
  public static final long AWAKENING_MODE_DURATION_MS = 15_000L;
  public static final long MAX_GAUGE_INDEX = 3L;
  public static final int MAX_IMPRINTING_SLOT = 16;
  public static final int MAX_IMPRINTING_GRADE = 20;
  public static final int COMPOSE_COIN_COST_PER_UNIT = 10;
  public static final int DISASM_COIN_YIELD_PER_UNIT = 1;
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(Phase8GameplayRouter.class);

  public record AwakeningRuntimeState(
      long gaugePoint,
      boolean modeActive,
      long activatedAtMs,
      long expiresAtMs,
      long gaugeIndex,
      String boundStage,
      String boundRunId) {
    static final AwakeningRuntimeState EMPTY =
        new AwakeningRuntimeState(0L, false, 0L, 0L, 0L, "", "");
  }

  private static final ConcurrentHashMap<Integer, AwakeningRuntimeState> AWAKENING_GAUGES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, ScheduledFuture<?>> AWAKENING_EXPIRY_FUTURES =
      new ConcurrentHashMap<>();

  private Phase8GameplayRouter() {}

  static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (ctx == null
        || clientSession == null
        || packet == null
        || clientSession.isRevoked()
        || !ctx.sessions().isActiveAccountOwner(clientSession)
        || (clientSession.gate() != null && clientSession.gate().isOpen())
        || clientSession.characterId() <= 0) {
      return false;
    }
    int op = packet.opcode();
    if (op != OP_RIDE_VEHICLE
        && op != OP_DEADLY_SKILL_MODE
        && op != OP_LV_DAILY_C2S
        && op != OP_LV_POINT_C2S
        && op != OP_LV_REWARD_C2S
        && op != OP_IMP_EQUIP_C2S
        && op != OP_IMP_UNEQUIP_C2S
        && op != OP_IMP_COMPOSE_C2S
        && op != OP_IMP_DISASM_C2S) {
      return false;
    }
    if (!ctx.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(ctx, clientSession)) {
      return true;
    }
    if (!isSceneAllowed(op, clientSession)) {
      LOG.warn(
          "[Phase8] blocked wrong-scene opcode=0x{} inTown={} char={}",
          Integer.toHexString(op).toUpperCase(),
          clientSession.villageEntry(),
          clientSession.characterId());
      return true;
    }

    try {
      switch (op) {
        case OP_RIDE_VEHICLE -> handleRideVehicle(ctx, clientSession, packet);
        case OP_DEADLY_SKILL_MODE -> handleDeadlySkillMode(ctx, clientSession, packet);
        case OP_LV_DAILY_C2S -> LevelRewardActions.handleLevelUpDaily(ctx, clientSession, packet);
        case OP_LV_POINT_C2S -> LevelRewardActions.handleLevelUpPoint(ctx, clientSession, packet);
        case OP_LV_REWARD_C2S -> LevelRewardActions.handleLevelUpReward(ctx, clientSession, packet);
        case OP_IMP_EQUIP_C2S -> handleImprintingEquip(ctx, clientSession, packet);
        case OP_IMP_UNEQUIP_C2S -> handleImprintingUnequip(ctx, clientSession, packet);
        case OP_IMP_COMPOSE_C2S -> handleImprintingCompose(ctx, clientSession, packet);
        case OP_IMP_DISASM_C2S -> handleImprintingDisassembly(ctx, clientSession, packet);
      }
    } catch (IllegalArgumentException | IndexOutOfBoundsException rejected) {
      sendError(ctx, clientSession, op);
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Phase 8 gameplay operation failed op=0x" + Integer.toHexString(op), failure);
    }
    return true;
  }

  private static boolean isSceneAllowed(int op, Session clientSession) {
    if (op == OP_DEADLY_SKILL_MODE) {
      return !clientSession.villageEntry();
    }
    if (op == OP_RIDE_VEHICLE
        || op == OP_IMP_EQUIP_C2S
        || op == OP_IMP_UNEQUIP_C2S
        || op == OP_IMP_COMPOSE_C2S
        || op == OP_IMP_DISASM_C2S) {
      return clientSession.villageEntry();
    }
    return true;
  }

  private static void handleRideVehicle(GameContext ctx, Session clientSession, Packet packet) {
    VehicleValidationService.handleRideVehicle(
        ctx,
        clientSession,
        packet,
        clientSession.villageEntry(),
        VehicleValidationService.isSessionAlive(clientSession),
        (sender, reply) -> broadcastToSameStage(ctx, sender, reply));
  }

  public static void broadcastToSameStage(GameContext ctx, Session sender, Packet reply) {
    if (ctx == null || sender == null || reply == null) {
      return;
    }
    boolean deliveredToSender = false;
    for (Session peer : ctx.sessions().byStage(org.jfzr.session.Stage.GAME)) {
      if (peer.channel() != null
          && peer.channel().isActive()
          && !peer.isRevoked()
          && shouldReceiveVehicleBroadcast(sender, peer)) {
        ctx.sendPacket(peer, reply);
        if (peer == sender) {
          deliveredToSender = true;
        }
      }
    }
    if (!deliveredToSender
        && !sender.isRevoked()
        && sender.channel() != null
        && sender.channel().isActive()) {
      ctx.sendPacket(sender, reply);
    }
  }

  public static boolean shouldReceiveVehicleBroadcast(Session sender, Session peer) {
    if (sender == null || peer == null || peer.isRevoked()) {
      return false;
    }
    if (peer == sender) {
      return true;
    }
    if (sender.villageEntry() != peer.villageEntry()) {
      return false;
    }
    String stage = sender.currentStage();
    if (stage == null || stage.isBlank() || !stage.equals(peer.currentStage())) {
      return false;
    }
    if (sender.villageEntry()) {
      return true;
    }
    String runId = sender.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return runId.equals(peer.dungeonRunId());
    }
    String peerRunId = peer.dungeonRunId();
    if (peerRunId != null && !peerRunId.isBlank()) {
      return false;
    }
    return sender.stageRoom() != null && peer.stageRoom() == sender.stageRoom();
  }

  public static Packet rideVehicleReply(int result, int playerSerial, int vehicleHash) {
    return new Packet(
        OP_RIDE_VEHICLE,
        new PacketWriter().u32(result).u32(playerSerial).u32(vehicleHash).toByteArray());
  }

  public static void setServerAwakeningGauge(int characterId, long point) {
    if (characterId <= 0) {
      return;
    }
    long clamped = Math.max(0L, Math.min(SERVER_MAX_AWAKENING_GAUGE, point));
    AWAKENING_GAUGES.compute(
        characterId,
        (id, prev) -> {
          AwakeningRuntimeState base = prev == null ? AwakeningRuntimeState.EMPTY : prev;
          return new AwakeningRuntimeState(
              clamped,
              base.modeActive(),
              base.activatedAtMs(),
              base.expiresAtMs(),
              base.gaugeIndex(),
              base.boundStage(),
              base.boundRunId());
        });
  }

  static long effectiveGaugePoint(AwakeningRuntimeState state, long nowMs) {
    if (state == null) {
      return 0L;
    }
    if (state.modeActive() && state.expiresAtMs() > 0L && nowMs < state.expiresAtMs()) {
      long remainingMs =
          Math.min(AWAKENING_MODE_DURATION_MS, Math.max(0L, state.expiresAtMs() - nowMs));
      return (SERVER_MAX_AWAKENING_GAUGE * remainingMs) / AWAKENING_MODE_DURATION_MS;
    }
    return state.gaugePoint();
  }

  public static long serverAwakeningGauge(int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    AwakeningRuntimeState state = AWAKENING_GAUGES.get(characterId);
    return state == null ? 0L : state.gaugePoint();
  }

  public static long serverAwakeningGauge(int characterId, long nowMs) {
    if (characterId <= 0) {
      return 0L;
    }
    return effectiveGaugePoint(AWAKENING_GAUGES.get(characterId), nowMs);
  }

  public static long chargeServerAwakeningGauge(int characterId, long delta) {
    if (characterId <= 0 || delta <= 0L) {
      return serverAwakeningGauge(characterId);
    }
    long nowMs = System.currentTimeMillis();
    AwakeningRuntimeState updated =
        AWAKENING_GAUGES.compute(
            characterId,
            (id, prev) -> {
              AwakeningRuntimeState base = prev == null ? AwakeningRuntimeState.EMPTY : prev;
              boolean activeNow =
                  base.modeActive() && (base.expiresAtMs() <= 0L || nowMs < base.expiresAtMs());
              if (activeNow) {
                return base;
              }
              long cur = base.gaugePoint();
              long next =
                  delta >= SERVER_MAX_AWAKENING_GAUGE - cur
                      ? SERVER_MAX_AWAKENING_GAUGE
                      : cur + delta;
              return new AwakeningRuntimeState(
                  next,
                  base.modeActive(),
                  base.activatedAtMs(),
                  base.expiresAtMs(),
                  base.gaugeIndex(),
                  base.boundStage(),
                  base.boundRunId());
            });
    return updated.gaugePoint();
  }

  public static long consumeServerAwakeningGauge(int characterId, long cost) {
    if (characterId <= 0 || cost <= 0L) {
      return serverAwakeningGauge(characterId);
    }
    AwakeningRuntimeState updated =
        AWAKENING_GAUGES.computeIfPresent(
            characterId,
            (id, prev) -> {
              long cur = prev.gaugePoint();
              long next = cur - Math.min(cur, cost);
              return new AwakeningRuntimeState(
                  next,
                  prev.modeActive(),
                  prev.activatedAtMs(),
                  prev.expiresAtMs(),
                  prev.gaugeIndex(),
                  prev.boundStage(),
                  prev.boundRunId());
            });
    return updated == null ? 0L : updated.gaugePoint();
  }

  public static boolean tryConsumeServerAwakeningGauge(int characterId, long cost) {
    if (characterId <= 0 || cost <= 0L) {
      return false;
    }
    long nowMs = System.currentTimeMillis();
    boolean[] consumed = {false};
    AWAKENING_GAUGES.compute(
        characterId,
        (id, prev) -> {
          if (prev == null) {
            return null;
          }
          boolean activeNow =
              prev.modeActive() && (prev.expiresAtMs() <= 0L || nowMs < prev.expiresAtMs());
          if (activeNow || prev.gaugePoint() < cost) {
            return prev;
          }
          consumed[0] = true;
          return new AwakeningRuntimeState(
              prev.gaugePoint() - cost,
              prev.modeActive(),
              prev.activatedAtMs(),
              prev.expiresAtMs(),
              prev.gaugeIndex(),
              prev.boundStage(),
              prev.boundRunId());
        });
    return consumed[0];
  }

  public static long refundServerAwakeningGauge(int characterId, long amount) {
    if (characterId <= 0 || amount <= 0L) {
      return serverAwakeningGauge(characterId);
    }
    AwakeningRuntimeState updated =
        AWAKENING_GAUGES.compute(
            characterId,
            (id, prev) -> {
              AwakeningRuntimeState base = prev == null ? AwakeningRuntimeState.EMPTY : prev;
              long cur = base.gaugePoint();
              long next =
                  amount >= SERVER_MAX_AWAKENING_GAUGE - cur
                      ? SERVER_MAX_AWAKENING_GAUGE
                      : cur + amount;
              return new AwakeningRuntimeState(
                  next,
                  base.modeActive(),
                  base.activatedAtMs(),
                  base.expiresAtMs(),
                  base.gaugeIndex(),
                  base.boundStage(),
                  base.boundRunId());
            });
    return updated.gaugePoint();
  }

  public static long applyAuthoritativeDeadlyGaugeReport(
      int characterId, long reportedOld, long reportedNew, long maxStep) {
    if (characterId <= 0
        || reportedOld < 0L
        || reportedOld > SERVER_MAX_AWAKENING_GAUGE
        || reportedNew < 0L
        || reportedNew > SERVER_MAX_AWAKENING_GAUGE
        || maxStep < 0L) {
      return -1L;
    }
    long nowMs = System.currentTimeMillis();
    long[] accepted = {-1L};
    AWAKENING_GAUGES.compute(
        characterId,
        (id, prev) -> {
          AwakeningRuntimeState base = prev == null ? AwakeningRuntimeState.EMPTY : prev;
          boolean activeNow =
              base.modeActive() && (base.expiresAtMs() <= 0L || nowMs < base.expiresAtMs());
          if (activeNow
              || reportedNew > base.gaugePoint()
              || reportedNew - base.gaugePoint() > maxStep) {
            return prev;
          }
          accepted[0] = reportedNew;
          return new AwakeningRuntimeState(
              reportedNew,
              base.modeActive(),
              base.activatedAtMs(),
              base.expiresAtMs(),
              base.gaugeIndex(),
              base.boundStage(),
              base.boundRunId());
        });
    return accepted[0];
  }

  public static void clearAwakeningState(int characterId) {
    if (characterId > 0) {
      cancelAwakeningExpiryFuture(characterId);
      AWAKENING_GAUGES.remove(characterId);
    }
  }

  public static void onSceneLeave(Database db, Session session, long nowMs) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    int characterId = session.characterId();
    clearAwakeningState(characterId);
    if (db != null) {
      SpecialAttackStateService.resetActiveSession(new P12WaveStateDao(db), characterId, nowMs);
    }
  }

  private static String normalizeSceneToken(String value) {
    return value == null ? "" : value;
  }

  private static void cancelAwakeningExpiryFuture(int characterId) {
    ScheduledFuture<?> future = AWAKENING_EXPIRY_FUTURES.remove(characterId);
    if (future != null) {
      future.cancel(false);
    }
  }

  private static void scheduleAwakeningExpiry(
      GameContext ctx, Session clientSession, int characterId, long activatedAtMs) {
    cancelAwakeningExpiryFuture(characterId);
    if (clientSession == null
        || clientSession.channel() == null
        || clientSession.channel().eventLoop() == null) {
      return;
    }
    ScheduledFuture<?> scheduled =
        clientSession
            .channel()
            .eventLoop()
            .schedule(
                () -> {
                  long callbackNow =
                      Math.max(
                          System.currentTimeMillis(),
                          activatedAtMs + AWAKENING_MODE_DURATION_MS);
                  expireAwakeningModeIfNeeded(ctx, clientSession, callbackNow, activatedAtMs);
                },
                AWAKENING_MODE_DURATION_MS,
                TimeUnit.MILLISECONDS);
    ScheduledFuture<?> previous = AWAKENING_EXPIRY_FUTURES.put(characterId, scheduled);
    if (previous != null && previous != scheduled) {
      previous.cancel(false);
    }
  }

  private static boolean isSameActiveDungeonScene(Session session, AwakeningRuntimeState state) {
    if (session == null || state == null || session.villageEntry()) {
      return false;
    }
    String boundRunId = normalizeSceneToken(state.boundRunId());
    String currentRunId = normalizeSceneToken(session.dungeonRunId());
    if (!boundRunId.equals(currentRunId)) {
      return false;
    }
    String boundStage = normalizeSceneToken(state.boundStage());
    if (boundStage.isEmpty()) {
      return true;
    }
    return Objects.equals(boundStage, normalizeSceneToken(session.currentStage()));
  }

  private static void clearStaleSceneAwakeningIfNeeded(Session session) {
    if (session == null || session.characterId() <= 0) {
      return;
    }
    int characterId = session.characterId();
    boolean[] cleared = {false};
    AWAKENING_GAUGES.computeIfPresent(
        characterId,
        (id, cur) -> {
          if (!cur.modeActive() || isSameActiveDungeonScene(session, cur)) {
            return cur;
          }
          cleared[0] = true;
          return new AwakeningRuntimeState(cur.gaugePoint(), false, 0L, 0L, cur.gaugeIndex(), "", "");
        });
    if (cleared[0]) {
      cancelAwakeningExpiryFuture(characterId);
    }
  }

  public static boolean isAwakeningModeActive(int characterId, long nowMs) {
    if (characterId <= 0) {
      return false;
    }
    AwakeningRuntimeState state = AWAKENING_GAUGES.get(characterId);
    if (state == null || !state.modeActive()) {
      return false;
    }
    if (state.expiresAtMs() > 0L && nowMs >= state.expiresAtMs()) {
      boolean[] cleared = {false};
      AWAKENING_GAUGES.computeIfPresent(
          characterId,
          (id, cur) -> {
            if (!cur.modeActive() || cur.expiresAtMs() <= 0L || nowMs < cur.expiresAtMs()) {
              return cur;
            }
            cleared[0] = true;
            return new AwakeningRuntimeState(
                cur.gaugePoint(), false, 0L, 0L, cur.gaugeIndex(), "", "");
          });
      if (cleared[0]) {
        cancelAwakeningExpiryFuture(characterId);
      }
      return false;
    }
    return true;
  }

  public static boolean expireAwakeningModeIfNeeded(GameContext ctx, Session session, long nowMs) {
    return expireAwakeningModeIfNeeded(ctx, session, nowMs, 0L);
  }

  private static boolean expireAwakeningModeIfNeeded(
      GameContext ctx, Session session, long nowMs, long expectedActivatedAtMs) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    int characterId = session.characterId();
    AwakeningRuntimeState[] expiredState = {null};
    AWAKENING_GAUGES.computeIfPresent(
        characterId,
        (id, cur) -> {
          if (!cur.modeActive() || cur.expiresAtMs() <= 0L || nowMs < cur.expiresAtMs()) {
            return cur;
          }
          if (expectedActivatedAtMs > 0L && cur.activatedAtMs() != expectedActivatedAtMs) {
            return cur;
          }
          expiredState[0] = cur;
          return new AwakeningRuntimeState(
              cur.gaugePoint(), false, 0L, 0L, cur.gaugeIndex(), "", "");
        });
    if (expiredState[0] == null) {
      return false;
    }
    cancelAwakeningExpiryFuture(characterId);
    if (ctx != null && isSameActiveDungeonScene(session, expiredState[0])) {
      Packet closeReply =
          deadlySkillModeReply(
              session.playerSerial(),
              false,
              SERVER_MAX_AWAKENING_GAUGE,
              expiredState[0].gaugeIndex(),
              expiredState[0].gaugePoint(),
              SERVER_MAX_AWAKENING_GAUGE);
      broadcastToSameStage(ctx, session, closeReply);
    }
    return true;
  }

  public static void handleDeadlySkillMode(GameContext ctx, Session clientSession, Packet packet) {
    handleDeadlySkillMode(ctx, clientSession, packet, System.currentTimeMillis());
  }

  public static void handleDeadlySkillMode(
      GameContext ctx, Session clientSession, Packet packet, long nowMs) {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 25, 25));
    packetReader.u32(); // client Serial (overridden with authoritative session.playerSerial())
    int activated = packetReader.u8();
    if (activated > 1) {
      throw new IllegalArgumentException("Invalid Activated bool");
    }
    if (packetReader.u16() != OpcodeHash.hash16("GaugeData")
        || packetReader.u16() != OpcodeHash.hash16(GAUGE_DATA_TYPE)) {
      throw new IllegalArgumentException("Invalid GaugeData header");
    }
    long reqFullGauge = packetReader.u32();
    long gaugeIndex = packetReader.u32();
    long reqPoint = packetReader.u32();
    long reqMaxPoint = packetReader.u32();
    boolean activating = activated == 1;
    int charId = clientSession.characterId();
    clearStaleSceneAwakeningIfNeeded(clientSession);
    if (activating) {
      boolean hasCombatRoom =
          !clientSession.villageEntry()
              && clientSession.currentStage() != null
              && !clientSession.currentStage().isBlank()
              && clientSession.dungeonRunId() != null
              && !clientSession.dungeonRunId().isBlank()
              && clientSession.stageRoom() != null
              && clientSession.stageRoom().combat() != null
              && clientSession.playerSerial() > 0;
      if (!hasCombatRoom) {
        throw new IllegalArgumentException("Awakening mode requires bound combat room");
      }
    } else {
      if (expireAwakeningModeIfNeeded(ctx, clientSession, nowMs)) {
        return;
      }
      if (!isAwakeningModeActive(charId, nowMs)) {
        throw new IllegalArgumentException("Awakening mode is not active");
      }
    }
    long nextPoint =
        validateAndConsumeAwakeningGauge(
            charId,
            activating,
            reqFullGauge,
            gaugeIndex,
            reqPoint,
            reqMaxPoint,
            nowMs,
            clientSession.currentStage(),
            clientSession.dungeonRunId());
    if (activating) {
      scheduleAwakeningExpiry(ctx, clientSession, charId, nowMs);
    } else {
      cancelAwakeningExpiryFuture(charId);
    }
    Packet reply =
        deadlySkillModeReply(
            clientSession.playerSerial(),
            activating,
            SERVER_MAX_AWAKENING_GAUGE,
            gaugeIndex,
            nextPoint,
            SERVER_MAX_AWAKENING_GAUGE);
    broadcastToSameStage(ctx, clientSession, reply);
  }

  public static long validateAndConsumeAwakeningGauge(
      int characterId,
      boolean activated,
      long reqFullGauge,
      long gaugeIndex,
      long reqPoint,
      long reqMaxPoint) {
    return validateAndConsumeAwakeningGauge(
        characterId,
        activated,
        reqFullGauge,
        gaugeIndex,
        reqPoint,
        reqMaxPoint,
        System.currentTimeMillis(),
        "",
        "");
  }

  private static long validateAndConsumeAwakeningGauge(
      int characterId,
      boolean activated,
      long reqFullGauge,
      long gaugeIndex,
      long reqPoint,
      long reqMaxPoint,
      long nowMs,
      String boundStage,
      String boundRunId) {
    if (characterId <= 0 || gaugeIndex > MAX_GAUGE_INDEX) {
      throw new IllegalArgumentException("Invalid awakening target or gauge index");
    }
    String[] rejectReason = {null};
    long[] nextPoint = {0L};
    String stage = normalizeSceneToken(boundStage);
    String runId = normalizeSceneToken(boundRunId);
    AWAKENING_GAUGES.compute(
        characterId,
        (id, prev) -> {
          AwakeningRuntimeState base = prev == null ? AwakeningRuntimeState.EMPTY : prev;
          boolean activeNow =
              base.modeActive() && (base.expiresAtMs() <= 0L || nowMs < base.expiresAtMs());
          if (activated && activeNow) {
            rejectReason[0] = "Awakening mode is already active";
            return prev;
          }
          long current = base.gaugePoint();
          long maxAllowedPoint = activated ? current : Math.max(current, effectiveGaugePoint(base, nowMs));
          if (reqPoint > maxAllowedPoint
              || reqMaxPoint > SERVER_MAX_AWAKENING_GAUGE
              || reqFullGauge > SERVER_MAX_AWAKENING_GAUGE) {
            rejectReason[0] = "Forged awakening gauge values rejected";
            return prev;
          }
          if (activated && current < SERVER_MAX_AWAKENING_GAUGE) {
            rejectReason[0] = "Awakening gauge below server threshold";
            return prev;
          }
          long next = activated ? 0L : current;
          nextPoint[0] = next;
          if (activated) {
            return new AwakeningRuntimeState(
                next, true, nowMs, nowMs + AWAKENING_MODE_DURATION_MS, gaugeIndex, stage, runId);
          }
          return new AwakeningRuntimeState(next, false, 0L, 0L, gaugeIndex, "", "");
        });
    if (rejectReason[0] != null) {
      throw new IllegalArgumentException(rejectReason[0]);
    }
    return nextPoint[0];
  }

  public static Packet deadlySkillModeReply(
      int serial, boolean activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {
    return new Packet(
        OP_DEADLY_SKILL_MODE,
        new PacketWriter()
            .u32(serial)
            .u8(activated ? 1 : 0)
            .fieldTag("GaugeData")
            .fieldTag(GAUGE_DATA_TYPE)
            .u32(fullGauge)
            .u32(gaugeIndex)
            .u32(point)
            .u32(maxPoint)
            .toByteArray());
  }

  public static Packet levelUpDailyReply(long ticks, int result) {
    return new Packet(
        OP_LV_DAILY_S2C,
        new PacketWriter()
            .fieldTag("LastReceivedDailyLevelUpRewardTime")
            .u16(Phase8EconomyCodec.DATETIME_TAG)
            .u64(ticks)
            .u32(result)
            .toByteArray());
  }

  public static Packet levelUpPointReply(int result) {
    return new Packet(
        OP_LV_POINT_S2C,
        new PacketWriter()
            .fieldTag("RewardItems")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(0)
            .u32(result)
            .toByteArray());
  }

  public static List<Integer> claimLevelReward(Database db, long owner, int level)
      throws Exception {
    return LevelRewardActions.claimLevelReward(db, owner, level);
  }

  public static Packet levelUpRewardReply(List<Integer> receivedLevels, int result) {
    var packetWriter =
        new PacketWriter()
            .fieldTag("ReceivedLevelRewards")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(receivedLevels.size());
    for (int lv : receivedLevels) {
      packetWriter.u32(lv);
    }

    packetWriter.u32(result);
    return new Packet(OP_LV_REWARD_S2C, packetWriter.toByteArray());
  }

  private static void handleImprintingEquip(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 6, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int requestedSlot = packetReader.remaining() == 4 ? (int) packetReader.u32() : -1;
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE) {
      throw new IllegalArgumentException("Invalid imprinting equip");
    }
    int slotType = ImprintingStore.equipImprinting(
        ctx.database(), clientSession.characterId(), requestedSlot, id, grade);
    ctx.sendPacket(
        clientSession, imprintingEquipReply(clientSession.playerSerial(), 0, slotType, id, grade));
  }

  public static int equipImprinting(
      Database db, long owner, int requestedSlot, String id, int grade) throws Exception {
    return ImprintingStore.equipImprinting(db, owner, requestedSlot, id, grade);
  }

  public static Packet imprintingEquipReply(
      int playerSerial, int result, int slotType, String id, int grade) {
    return new Packet(
        OP_IMP_EQUIP_S2C,
        new PacketWriter()
            .u32(playerSerial)
            .u32(result)
            .u32(slotType)
            .bytes(RoleListBuilder.wstr(id == null ? "" : id))
            .u32(grade)
            .toByteArray());
  }

  private static void handleImprintingUnequip(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int slotType = (int) packetReader.u32();
    if (slotType < 0 || slotType > MAX_IMPRINTING_SLOT) {
      throw new IllegalArgumentException("Invalid imprinting slotType");
    }
    ImprintingStore.unequipImprinting(ctx.database(), clientSession.characterId(), slotType);
    ctx.sendPacket(
        clientSession, imprintingUnequipReply(clientSession.playerSerial(), 0, slotType));
  }

  public static void unequipImprinting(Database db, long owner, int slotType) throws Exception {
    ImprintingStore.unequipImprinting(db, owner, slotType);
  }

  public static Packet imprintingUnequipReply(int playerSerial, int result, int slotType) {
    return new Packet(
        OP_IMP_UNEQUIP_S2C,
        new PacketWriter().u32(playerSerial).u32(result).u32(slotType).toByteArray());
  }

  private static void handleImprintingCompose(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 10, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int count = (int) packetReader.u32();
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 1 || grade > MAX_IMPRINTING_GRADE
        || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting compose");
    }
    int coins = ImprintingStore.composeImprinting(ctx.database(), clientSession.characterId(), id, grade, count);
    ctx.sendPacket(
        clientSession,
        new Packet(
            OP_IMP_COMPOSE_S2C,
            new PacketWriter()
                .u32(0)
                .bytes(RoleListBuilder.wstr(id))
                .u32(grade)
                .u32(count)
                .u32(coins)
                .toByteArray()));
  }

  private static void handleImprintingDisassembly(
      GameContext ctx, Session clientSession, Packet packet) throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 10, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int count = (int) packetReader.u32();
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE
        || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting disassembly");
    }
    int coins = ImprintingStore.disassembleImprinting(
        ctx.database(), clientSession.characterId(), id, grade, count);
    ctx.sendPacket(
        clientSession,
        new Packet(
            OP_IMP_DISASM_S2C,
            new PacketWriter()
                .u32(0)
                .bytes(RoleListBuilder.wstr(id))
                .u32(grade)
                .u32(count)
                .u32(coins)
                .toByteArray()));
  }

  public static int composeImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    return ImprintingStore.composeImprinting(db, owner, id, grade, count);
  }

  public static int disassembleImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    return ImprintingStore.disassembleImprinting(db, owner, id, grade, count);
  }

  public static int updateImprintingCoins(Database db, long owner, int delta) throws Exception {
    return ImprintingCoins.updateImprintingCoins(db, owner, delta);
  }

  private static void sendError(GameContext ctx, Session clientSession, int reqOp) {
    switch (reqOp) {
      case OP_RIDE_VEHICLE ->
          ctx.sendPacket(clientSession, rideVehicleReply(1, clientSession.playerSerial(), 0));
      case OP_DEADLY_SKILL_MODE ->
          ctx.sendPacket(
              clientSession,
              deadlySkillModeReply(
                  clientSession.playerSerial(),
                  false,
                  SERVER_MAX_AWAKENING_GAUGE,
                  0L,
                  serverAwakeningGauge(clientSession.characterId()),
                  SERVER_MAX_AWAKENING_GAUGE));
      case OP_LV_DAILY_C2S -> ctx.sendPacket(clientSession, levelUpDailyReply(0L, 1));
      case OP_LV_POINT_C2S -> ctx.sendPacket(clientSession, levelUpPointReply(1));
      case OP_LV_REWARD_C2S -> ctx.sendPacket(clientSession, levelUpRewardReply(List.of(), 1));
      case OP_IMP_EQUIP_C2S ->
          ctx.sendPacket(
              clientSession, imprintingEquipReply(clientSession.playerSerial(), 1, 0, "", 0));
      case OP_IMP_UNEQUIP_C2S ->
          ctx.sendPacket(clientSession, imprintingUnequipReply(clientSession.playerSerial(), 1, 0));
      case OP_IMP_COMPOSE_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(
                  OP_IMP_COMPOSE_S2C,
                  new PacketWriter()
                      .u32(1)
                      .bytes(RoleListBuilder.wstr(""))
                      .u32(0)
                      .u32(0)
                      .u32(0)
                      .toByteArray()));
      case OP_IMP_DISASM_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(
                  OP_IMP_DISASM_S2C,
                  new PacketWriter()
                      .u32(1)
                      .bytes(RoleListBuilder.wstr(""))
                      .u32(0)
                      .u32(0)
                      .u32(0)
                      .toByteArray()));
    }
  }
}
