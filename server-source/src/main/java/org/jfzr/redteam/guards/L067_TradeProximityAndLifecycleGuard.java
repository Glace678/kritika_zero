// 【模块职责】面对面同城交易空间距离校验与切图/进本/超距生命周期自动撤单防线胶囊。
// 【上游入口与下游输出】供 P12SocialService、EconomyPacketRouter 及各场景切换路由单行接入；调用 TradeTransactionService 原子回滚托管资产。
// 【线程模型与不变量】无状态纯函数校验结合 SQLite BEGIN IMMEDIATE 原子回滚；保证非同城/离线/超距 100% 阻断且撤单幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整距离上限或错误码后须运行 TradeEscrowTamperFuzzTest 与既有交易回归验证资产守恒。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Self-contained guard capsule enforcing original Kritika face-to-face town trade proximity rules
 * and automatic escrow rollback when a participant transitions stages, switches channels, dies,
 * disconnects, or moves out of range.
 */
public final class L067_TradeProximityAndLifecycleGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L067_TradeProximityAndLifecycleGuard.class);

  public static final String MAX_DISTANCE_PROP = "jfzr.trade.maxDistance";
  public static final double DEFAULT_MAX_DISTANCE = 15.0d;
  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;

  private L067_TradeProximityAndLifecycleGuard() {}

  public enum ReasonCode {
    OK(RESULT_OK),
    INVALID_PARTICIPANT(1001),
    SELF_TRADE(1002),
    INVALID_MAX_DISTANCE(1003),
    INITIATOR_OFFLINE(1004),
    TARGET_OFFLINE(1005),
    INITIATOR_DEAD(1006),
    TARGET_DEAD(1007),
    INITIATOR_NOT_IN_TOWN(1008),
    TARGET_NOT_IN_TOWN(1009),
    CHANNEL_MISMATCH(1010),
    STAGE_MISMATCH(1011),
    INVALID_COORDINATES(1012),
    OUT_OF_RANGE(1013);

    private final int errorCode;

    ReasonCode(int errorCode) {
      this.errorCode = errorCode;
    }

    public int errorCode() {
      return errorCode;
    }
  }

  public enum TransitionTrigger {
    ENTER_DUNGEON,
    CROSS_STAGE_TRANSFER,
    TOWN_TRAVEL,
    SWITCH_CHANNEL,
    OUT_OF_RANGE,
    DEATH,
    DISCONNECT,
    STAGE_CHANGE
  }

  public record ParticipantSnapshot(
      long characterId,
      boolean online,
      String channelId,
      String stageId,
      boolean inTown,
      boolean alive,
      double posX,
      double posY,
      double posZ) {
    public ParticipantSnapshot {
      channelId = normalizeText(channelId);
      stageId = normalizeText(stageId);
    }

    public static ParticipantSnapshot fromSession(Session session, String channelId) {
      if (session == null) {
        return new ParticipantSnapshot(
            0L, false, "", "", false, false, Double.NaN, Double.NaN, Double.NaN);
      }
      boolean activeChannel =
          session.channel() != null && session.channel().isActive() && !session.isRevoked();
      boolean online = session.characterId() > 0 && activeChannel;
      double hp = session.combatPlayerHp();
      boolean alive = hp < 0.0d || hp > 0.0d;
      float[] pos = session.scenePosition();
      double x = hasCoordinates(pos) ? pos[0] : Double.NaN;
      double y = hasCoordinates(pos) ? pos[1] : Double.NaN;
      double z = hasCoordinates(pos) ? pos[2] : Double.NaN;
      return new ParticipantSnapshot(
          session.characterId(),
          online,
          channelId,
          session.currentStage(),
          session.villageEntry(),
          alive,
          x,
          y,
          z);
    }
  }

  public record ValidationResult(
      boolean allowed, int errorCode, ReasonCode reason, String detail, double distance) {
    public static ValidationResult allow(double distance) {
      return new ValidationResult(true, RESULT_OK, ReasonCode.OK, "Face-to-face trade permitted", distance);
    }

    public static ValidationResult reject(ReasonCode reason, String detail, double distance) {
      ReasonCode safeReason = Objects.requireNonNull(reason, "reason");
      return new ValidationResult(false, safeReason.errorCode(), safeReason, detail, distance);
    }
  }

  public record CancelSummary(
      boolean cancelled,
      String tradeId,
      long actorCharacterId,
      long counterpartyCharacterId,
      String previousStatus,
      String finalStatus,
      TransitionTrigger trigger,
      String reason) {
    public static CancelSummary noAction(
        long actorCharacterId, TransitionTrigger trigger, String reason) {
      return new CancelSummary(
          false, "", actorCharacterId, 0L, "", "", trigger, normalizeText(reason));
    }
  }

  public static double configuredMaxDistance() {
    String raw = System.getProperty(MAX_DISTANCE_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MAX_DISTANCE;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (Double.isFinite(parsed) && parsed > 0.0d) {
        return parsed;
      }
      return DEFAULT_MAX_DISTANCE;
    } catch (NumberFormatException ex) {
      log.warn("[trade-guard] invalid {}='{}', using default {}", MAX_DISTANCE_PROP, raw, DEFAULT_MAX_DISTANCE);
      return DEFAULT_MAX_DISTANCE;
    }
  }

  public static ValidationResult validateFaceToFace(
      ParticipantSnapshot initiator, ParticipantSnapshot target) {
    return validateFaceToFace(initiator, target, configuredMaxDistance());
  }

  public static ValidationResult validateFaceToFace(
      ParticipantSnapshot initiator, ParticipantSnapshot target, double maxDistance) {
    ValidationResult identityCheck = validateIdentityAndLimit(initiator, target, maxDistance);
    if (identityCheck != null) {
      return identityCheck;
    }
    ValidationResult stateCheck = validatePresenceAndTown(initiator, target);
    if (stateCheck != null) {
      return stateCheck;
    }
    return validateSpatialDistance(initiator, target, maxDistance);
  }

  public static void requireFaceToFace(
      ParticipantSnapshot initiator, ParticipantSnapshot target, double maxDistance) {
    ValidationResult result = validateFaceToFace(initiator, target, maxDistance);
    if (!result.allowed()) {
      throw new IllegalStateException(
          "Trade blocked [" + result.reason() + "/" + result.errorCode() + "]: " + result.detail());
    }
  }

  public static CancelSummary cancelIfSceneTransitionOrOutOfRange(
      Database db, long actorCharacterId, TransitionTrigger trigger) {
    return cancelIfSceneTransitionOrOutOfRange(db, actorCharacterId, trigger, null);
  }

  public static CancelSummary cancelIfSceneTransitionOrOutOfRange(
      Database db,
      long actorCharacterId,
      TransitionTrigger trigger,
      Consumer<CancelSummary> counterpartyNotifier) {
    if (db == null || actorCharacterId <= 0L) {
      return CancelSummary.noAction(actorCharacterId, trigger, "missing database or character");
    }
    TransitionTrigger effectiveTrigger =
        trigger == null ? TransitionTrigger.STAGE_CHANGE : trigger;
    String reason = "auto-cancelled on " + effectiveTrigger.name();
    return executeAtomicCancel(db, actorCharacterId, effectiveTrigger, reason, counterpartyNotifier);
  }

  public static CancelSummary cancelIfSceneTransitionOrOutOfRange(
      Database db,
      ParticipantSnapshot actor,
      ParticipantSnapshot partner,
      double maxDistance,
      TransitionTrigger trigger,
      Consumer<CancelSummary> counterpartyNotifier) {
    long actorId = actor == null ? 0L : actor.characterId();
    if (db == null || actorId <= 0L) {
      return CancelSummary.noAction(actorId, trigger, "missing database or actor");
    }
    if (isForcedSceneTransition(trigger)) {
      String reason = "auto-cancelled on " + trigger.name();
      return executeAtomicCancel(db, actorId, trigger, reason, counterpartyNotifier);
    }
    ValidationResult check = validateFaceToFace(actor, partner, maxDistance);
    if (check.allowed()) {
      return CancelSummary.noAction(actorId, trigger, "participants still face-to-face");
    }
    TransitionTrigger resolved = resolveTriggerFromReason(trigger, check.reason());
    return executeAtomicCancel(db, actorId, resolved, check.detail(), counterpartyNotifier);
  }

  public static CancelSummary cancelOnSceneTransition(
      Database db, Session session, TransitionTrigger trigger) {
    if (session == null || session.characterId() <= 0) {
      return CancelSummary.noAction(0L, trigger, "no bound character on session");
    }
    return cancelIfSceneTransitionOrOutOfRange(db, session.characterId(), trigger, null);
  }

  private static ValidationResult validateIdentityAndLimit(
      ParticipantSnapshot initiator, ParticipantSnapshot target, double maxDistance) {
    if (initiator == null || target == null) {
      return ValidationResult.reject(
          ReasonCode.INVALID_PARTICIPANT, "Initiator or target snapshot missing", Double.NaN);
    }
    if (initiator.characterId() <= 0L || target.characterId() <= 0L) {
      return ValidationResult.reject(
          ReasonCode.INVALID_PARTICIPANT, "Participant characterId must be positive", Double.NaN);
    }
    if (initiator.characterId() == target.characterId()) {
      return ValidationResult.reject(
          ReasonCode.SELF_TRADE, "Cannot trade with self", 0.0d);
    }
    if (!Double.isFinite(maxDistance) || maxDistance <= 0.0d) {
      return ValidationResult.reject(
          ReasonCode.INVALID_MAX_DISTANCE, "Invalid maxDistance limit: " + maxDistance, Double.NaN);
    }
    return null;
  }

  private static ValidationResult validatePresenceAndTown(
      ParticipantSnapshot initiator, ParticipantSnapshot target) {
    if (!initiator.online()) {
      return ValidationResult.reject(
          ReasonCode.INITIATOR_OFFLINE, "Initiator is offline", Double.NaN);
    }
    if (!target.online()) {
      return ValidationResult.reject(
          ReasonCode.TARGET_OFFLINE, "Target character is offline", Double.NaN);
    }
    if (!initiator.alive()) {
      return ValidationResult.reject(
          ReasonCode.INITIATOR_DEAD, "Initiator is not alive", Double.NaN);
    }
    if (!target.alive()) {
      return ValidationResult.reject(
          ReasonCode.TARGET_DEAD, "Target character is not alive", Double.NaN);
    }
    if (!initiator.inTown() || initiator.stageId().isEmpty()) {
      return ValidationResult.reject(
          ReasonCode.INITIATOR_NOT_IN_TOWN, "Initiator is not in a town stage", Double.NaN);
    }
    if (!target.inTown() || target.stageId().isEmpty()) {
      return ValidationResult.reject(
          ReasonCode.TARGET_NOT_IN_TOWN, "Target is not in a town stage", Double.NaN);
    }
    if (initiator.channelId().isEmpty() || !initiator.channelId().equals(target.channelId())) {
      return ValidationResult.reject(
          ReasonCode.CHANNEL_MISMATCH, "Participants are not in the same channel", Double.NaN);
    }
    if (!initiator.stageId().equals(target.stageId())) {
      return ValidationResult.reject(
          ReasonCode.STAGE_MISMATCH, "Participants are not in the same town stage", Double.NaN);
    }
    return null;
  }

  private static ValidationResult validateSpatialDistance(
      ParticipantSnapshot initiator, ParticipantSnapshot target, double maxDistance) {
    if (!hasFiniteCoordinates(initiator) || !hasFiniteCoordinates(target)) {
      return ValidationResult.reject(
          ReasonCode.INVALID_COORDINATES, "Non-finite participant coordinates", Double.NaN);
    }
    double dx = initiator.posX() - target.posX();
    double dy = initiator.posY() - target.posY();
    double dz = initiator.posZ() - target.posZ();
    double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
    if (!Double.isFinite(distance) || distance > maxDistance) {
      return ValidationResult.reject(
          ReasonCode.OUT_OF_RANGE,
          "Distance " + distance + " exceeds max trade radius " + maxDistance,
          distance);
    }
    return ValidationResult.allow(distance);
  }

  private static CancelSummary executeAtomicCancel(
      Database db,
      long actorCharacterId,
      TransitionTrigger trigger,
      String reason,
      Consumer<CancelSummary> counterpartyNotifier) {
    var service = new TradeTransactionService(db);
    try {
      TradeSession before = service.getActiveTradeForCharacter(actorCharacterId);
      if (before == null) {
        return CancelSummary.noAction(actorCharacterId, trigger, "no active trade");
      }
      TradeSession rolledBack = service.cancelActiveTradeForCharacter(actorCharacterId);
      if (rolledBack == null) {
        return CancelSummary.noAction(actorCharacterId, trigger, "trade already finalized");
      }
      long counterpartyId = resolveCounterpartyId(rolledBack, actorCharacterId);
      var summary =
          new CancelSummary(
              true,
              rolledBack.tradeId(),
              actorCharacterId,
              counterpartyId,
              before.status(),
              rolledBack.status(),
              trigger,
              reason);
      log.info(
          "[trade-guard] rolled back trade={} actor={} counterparty={} trigger={} {}->{}",
          summary.tradeId(),
          actorCharacterId,
          counterpartyId,
          trigger,
          summary.previousStatus(),
          summary.finalStatus());
      notifyCounterpartySafely(counterpartyNotifier, summary);
      return summary;
    } catch (Exception ex) {
      log.warn(
          "[trade-guard] cancel failed actor={} trigger={}: {}",
          actorCharacterId,
          trigger,
          ex.getMessage());
      return CancelSummary.noAction(actorCharacterId, trigger, "cancel failed: " + ex.getMessage());
    }
  }

  private static void notifyCounterpartySafely(
      Consumer<CancelSummary> counterpartyNotifier, CancelSummary summary) {
    if (counterpartyNotifier == null) {
      return;
    }
    try {
      counterpartyNotifier.accept(summary);
    } catch (RuntimeException ex) {
      log.warn(
          "[trade-guard] counterparty notify failed trade={}: {}",
          summary.tradeId(),
          ex.getMessage());
    }
  }

  private static long resolveCounterpartyId(TradeSession session, long actorCharacterId) {
    if (session.initiatorId() == actorCharacterId) {
      return session.partnerId();
    }
    return session.initiatorId();
  }

  private static boolean isForcedSceneTransition(TransitionTrigger trigger) {
    return trigger != null && trigger != TransitionTrigger.OUT_OF_RANGE;
  }

  private static TransitionTrigger resolveTriggerFromReason(
      TransitionTrigger requested, ReasonCode reason) {
    if (requested != null) {
      return requested;
    }
    if (reason == ReasonCode.INITIATOR_DEAD || reason == ReasonCode.TARGET_DEAD) {
      return TransitionTrigger.DEATH;
    }
    if (reason == ReasonCode.INITIATOR_OFFLINE || reason == ReasonCode.TARGET_OFFLINE) {
      return TransitionTrigger.DISCONNECT;
    }
    if (reason == ReasonCode.CHANNEL_MISMATCH) {
      return TransitionTrigger.SWITCH_CHANNEL;
    }
    if (reason == ReasonCode.STAGE_MISMATCH
        || reason == ReasonCode.INITIATOR_NOT_IN_TOWN
        || reason == ReasonCode.TARGET_NOT_IN_TOWN) {
      return TransitionTrigger.STAGE_CHANGE;
    }
    return TransitionTrigger.OUT_OF_RANGE;
  }

  private static boolean hasCoordinates(float[] pos) {
    return pos != null && pos.length >= 3;
  }

  private static boolean hasFiniteCoordinates(ParticipantSnapshot s) {
    return Double.isFinite(s.posX()) && Double.isFinite(s.posY()) && Double.isFinite(s.posZ());
  }

  private static String normalizeText(String value) {
    return value == null ? "" : value.trim();
  }
}
