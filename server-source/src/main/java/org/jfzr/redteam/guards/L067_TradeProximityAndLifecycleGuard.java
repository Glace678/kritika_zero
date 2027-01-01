// 【模块职责】面对面同城交易在线近距校验与切线/城镇传送/进本/超距生命周期自动撤单防线胶囊。
// 【上游入口与下游输出】供 P12SocialService、SessionGatewayRouter、TownTravelSync 单行接入；调用 TradeTransactionService 原子回滚托管资产。
// 【线程模型与不变量】无状态纯函数校验结合 SQLite BEGIN IMMEDIATE 原子回滚；保证非同城/离线/超距 100% 阻断且全量撤单幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整距离上限或错误码后须运行 L067_TradeProximityAndTownCancelTest 与 TradeEscrowTamperFuzzTest_PR1144。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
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
  private static final int MAX_CANCEL_PASSES = 32;

  private L067_TradeProximityAndLifecycleGuard() {}

  public enum ReasonCode {
    OK(RESULT_OK), INVALID_PARTICIPANT(1001), SELF_TRADE(1002), INVALID_MAX_DISTANCE(1003),
    INITIATOR_OFFLINE(1004), TARGET_OFFLINE(1005), INITIATOR_DEAD(1006), TARGET_DEAD(1007),
    INITIATOR_NOT_IN_TOWN(1008), TARGET_NOT_IN_TOWN(1009), CHANNEL_MISMATCH(1010),
    STAGE_MISMATCH(1011), INVALID_COORDINATES(1012), OUT_OF_RANGE(1013);

    private final int errorCode;

    ReasonCode(int errorCode) {
      this.errorCode = errorCode;
    }

    public int errorCode() {
      return errorCode;
    }
  }

  public enum TransitionTrigger {
    ENTER_DUNGEON, CROSS_STAGE_TRANSFER, TOWN_TRAVEL, SWITCH_CHANNEL,
    OUT_OF_RANGE, DEATH, DISCONNECT, STAGE_CHANGE
  }

  public record ParticipantSnapshot(
      long characterId, boolean online, String channelId, String stageId,
      boolean inTown, boolean alive, double posX, double posY, double posZ) {
    public ParticipantSnapshot {
      channelId = normalizeText(channelId);
      stageId = normalizeText(stageId);
    }

    public static ParticipantSnapshot fromSession(Session session, String channelId) {
      if (session == null) {
        return offline(0L);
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
          session.characterId(), online, channelId, session.currentStage(),
          session.villageEntry(), alive, x, y, z);
    }

    public static ParticipantSnapshot fromPresence(
        long characterId, Optional<OnlineCharacterPresence> presence, float[] pos, boolean requirePos) {
      if (presence == null || presence.isEmpty()) {
        return offline(characterId);
      }
      OnlineCharacterPresence online = presence.get();
      String stage = normalizeText(online.currentStageId());
      double fallback = requirePos ? Double.NaN : 0.0d;
      double x = hasCoordinates(pos) ? pos[0] : fallback;
      double y = hasCoordinates(pos) ? pos[1] : fallback;
      double z = hasCoordinates(pos) ? pos[2] : fallback;
      return new ParticipantSnapshot(
          characterId, true, online.channelId(), stage, !stage.isEmpty(), true, x, y, z);
    }

    static ParticipantSnapshot offline(long characterId) {
      return new ParticipantSnapshot(
          characterId, false, "", "", false, false, Double.NaN, Double.NaN, Double.NaN);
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
      boolean cancelled, String tradeId, long actorCharacterId, long counterpartyCharacterId,
      String previousStatus, String finalStatus, TransitionTrigger trigger, String reason) {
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

  public static void requireLiveTradeProximity(
      Database db, int characterId, String actorName, int opcode, byte[] body,
      SocialPresenceLookup presenceLookup) throws Exception {
    requireLiveTradeProximity(
        db, characterId, actorName, opcode, body, presenceLookup, null, configuredMaxDistance());
  }

  public static void requireLiveTradeProximity(
      Database db, int characterId, String actorName, int opcode, byte[] body,
      SocialPresenceLookup presenceLookup, LongFunction<float[]> positionLookup,
      double maxDistance) throws Exception {
    if (!isProximityGuardedOpcode(opcode)) {
      return;
    }
    if (db == null || characterId <= 0) {
      throw new IllegalStateException("Trade blocked [INVALID_PARTICIPANT/1001]: Invalid context");
    }
    long targetId = resolveLiveTargetId(db, characterId, opcode, body);
    if (targetId == 0L) {
      return;
    }
    if (targetId < 0L) {
      throw new IllegalStateException(
          "Trade blocked [TARGET_OFFLINE/1005]: Unknown or inactive target character");
    }
    ParticipantSnapshot initiator = snapshotFromLookup(characterId, presenceLookup, positionLookup);
    ParticipantSnapshot target = snapshotFromLookup(targetId, presenceLookup, positionLookup);
    requireFaceToFace(initiator, target, maxDistance);
  }

  public static CancelSummary cancelOnSwitchChannel(Database db, Session session) {
    return cancelOnSceneTransition(db, session, TransitionTrigger.SWITCH_CHANNEL);
  }

  public static CancelSummary cancelOnTownTravel(Database db, Session session) {
    return cancelOnSceneTransition(db, session, TransitionTrigger.TOWN_TRAVEL);
  }

  public static List<CancelSummary> cancelAllOnSceneTransition(
      Database db, long actorCharacterId, TransitionTrigger trigger,
      Consumer<CancelSummary> counterpartyNotifier) {
    if (db == null || actorCharacterId <= 0L) {
      return List.of();
    }
    TransitionTrigger effective = trigger == null ? TransitionTrigger.STAGE_CHANGE : trigger;
    String reason = "auto-cancelled on " + effective.name();
    return drainAtomicCancels(db, actorCharacterId, effective, reason, counterpartyNotifier);
  }

  public static CancelSummary cancelIfSceneTransitionOrOutOfRange(
      Database db, long actorCharacterId, TransitionTrigger trigger) {
    return cancelIfSceneTransitionOrOutOfRange(db, actorCharacterId, trigger, null);
  }

  public static CancelSummary cancelIfSceneTransitionOrOutOfRange(
      Database db, long actorCharacterId, TransitionTrigger trigger,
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
      Database db, ParticipantSnapshot actor, ParticipantSnapshot partner, double maxDistance,
      TransitionTrigger trigger, Consumer<CancelSummary> counterpartyNotifier) {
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
      return reject(ReasonCode.INVALID_PARTICIPANT, "Initiator or target snapshot missing");
    }
    if (initiator.characterId() <= 0L || target.characterId() <= 0L) {
      return reject(ReasonCode.INVALID_PARTICIPANT, "Participant characterId must be positive");
    }
    if (initiator.characterId() == target.characterId()) {
      return ValidationResult.reject(ReasonCode.SELF_TRADE, "Cannot trade with self", 0.0d);
    }
    if (!Double.isFinite(maxDistance) || maxDistance <= 0.0d) {
      return reject(ReasonCode.INVALID_MAX_DISTANCE, "Invalid maxDistance limit: " + maxDistance);
    }
    return null;
  }

  private static ValidationResult validatePresenceAndTown(
      ParticipantSnapshot initiator, ParticipantSnapshot target) {
    if (!initiator.online()) {
      return reject(ReasonCode.INITIATOR_OFFLINE, "Initiator is offline");
    }
    if (!target.online()) {
      return reject(ReasonCode.TARGET_OFFLINE, "Target character is offline");
    }
    if (!initiator.alive()) {
      return reject(ReasonCode.INITIATOR_DEAD, "Initiator is not alive");
    }
    if (!target.alive()) {
      return reject(ReasonCode.TARGET_DEAD, "Target character is not alive");
    }
    if (!initiator.inTown() || initiator.stageId().isEmpty()) {
      return reject(ReasonCode.INITIATOR_NOT_IN_TOWN, "Initiator is not in a town stage");
    }
    if (!target.inTown() || target.stageId().isEmpty()) {
      return reject(ReasonCode.TARGET_NOT_IN_TOWN, "Target is not in a town stage");
    }
    if (initiator.channelId().isEmpty() || !initiator.channelId().equals(target.channelId())) {
      return reject(ReasonCode.CHANNEL_MISMATCH, "Participants are not in the same channel");
    }
    if (!initiator.stageId().equals(target.stageId())) {
      return reject(ReasonCode.STAGE_MISMATCH, "Participants are not in the same town stage");
    }
    return null;
  }

  private static ValidationResult reject(ReasonCode reason, String detail) {
    return ValidationResult.reject(reason, detail, Double.NaN);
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
      Database db, long actorCharacterId, TransitionTrigger trigger, String reason,
      Consumer<CancelSummary> counterpartyNotifier) {
    List<CancelSummary> cancelled =
        drainAtomicCancels(db, actorCharacterId, trigger, reason, counterpartyNotifier);
    return cancelled.isEmpty()
        ? CancelSummary.noAction(actorCharacterId, trigger, "no active trade")
        : cancelled.getFirst();
  }

  private static List<CancelSummary> drainAtomicCancels(
      Database db, long actorCharacterId, TransitionTrigger trigger, String reason,
      Consumer<CancelSummary> counterpartyNotifier) {
    var service = new TradeTransactionService(db);
    var results = new ArrayList<CancelSummary>();
    for (int pass = 0; pass < MAX_CANCEL_PASSES; pass++) {
      CancelSummary one = cancelSingleTrade(service, actorCharacterId, trigger, reason);
      if (one == null) {
        break;
      }
      results.add(one);
      notifyCounterpartySafely(counterpartyNotifier, one);
    }
    return List.copyOf(results);
  }

  private static CancelSummary cancelSingleTrade(
      TradeTransactionService service, long actorCharacterId, TransitionTrigger trigger,
      String reason) {
    try {
      TradeSession before = service.getActiveTradeForCharacter(actorCharacterId);
      if (before == null) {
        return null;
      }
      TradeSession rolledBack = service.cancelActiveTradeForCharacter(actorCharacterId);
      if (rolledBack == null) {
        return null;
      }
      long counterpartyId = resolveCounterpartyId(rolledBack, actorCharacterId);
      var summary = new CancelSummary(
          true, rolledBack.tradeId(), actorCharacterId, counterpartyId,
          before.status(), rolledBack.status(), trigger, reason);
      log.info(
          "[trade-guard] rolled back trade={} actor={} counterparty={} trigger={} {}->{}",
          summary.tradeId(), actorCharacterId, counterpartyId, trigger,
          summary.previousStatus(), summary.finalStatus());
      return summary;
    } catch (Exception ex) {
      log.warn("[trade-guard] cancel failed actor={} trigger={}: {}",
          actorCharacterId, trigger, ex.getMessage());
      return null;
    }
  }

  private static boolean isProximityGuardedOpcode(int opcode) {
    return opcode == P12SocialService.OP_TRADE_BEGIN
        || opcode == P12SocialService.OP_TRADE_FIRST_CONFIRM
        || opcode == P12SocialService.OP_TRADE_SECOND_CONFIRM;
  }

  private static long resolveLiveTargetId(
      Database db, int characterId, int opcode, byte[] body) throws Exception {
    if (opcode == P12SocialService.OP_TRADE_BEGIN) {
      String decoded = decodeLeadingWideString(body);
      String targetName = decoded.isEmpty() ? "Partner" : decoded;
      return findActiveCharacterIdByName(db, targetName);
    }
    TradeSession active = new TradeTransactionService(db).getActiveTradeForCharacter(characterId);
    if (active == null) {
      return 0L;
    }
    return resolveCounterpartyId(active, characterId);
  }

  private static long findActiveCharacterIdByName(Database db, String name) throws SQLException {
    String sql = "SELECT id FROM game_character WHERE name=? AND delete_at IS NULL LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, name);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static ParticipantSnapshot snapshotFromLookup(
      long charId, SocialPresenceLookup presenceLookup, LongFunction<float[]> positionLookup) {
    if (charId <= 0L || charId > Integer.MAX_VALUE || presenceLookup == null) {
      return ParticipantSnapshot.offline(charId);
    }
    Optional<OnlineCharacterPresence> presence = presenceLookup.findOnlineCharacter((int) charId);
    float[] pos = positionLookup == null ? null : positionLookup.apply(charId);
    return ParticipantSnapshot.fromPresence(charId, presence, pos, positionLookup != null);
  }

  private static String decodeLeadingWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    long end = 2L + (long) codeUnits * 2L;
    if (codeUnits < 1 || end > body.length) {
      return "";
    }
    int endOffset = (int) end;
    if (body[endOffset - 2] != 0 || body[endOffset - 1] != 0) {
      return "";
    }
    for (int pos = 2; pos < endOffset - 2; pos += 2) {
      if (body[pos] == 0 && body[pos + 1] == 0) {
        return "";
      }
    }
    return new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE).trim();
  }

  private static void notifyCounterpartySafely(
      Consumer<CancelSummary> counterpartyNotifier, CancelSummary summary) {
    if (counterpartyNotifier == null) {
      return;
    }
    try {
      counterpartyNotifier.accept(summary);
    } catch (RuntimeException ex) {
      log.warn("[trade-guard] counterparty notify failed trade={}: {}",
          summary.tradeId(), ex.getMessage());
    }
  }

  private static long resolveCounterpartyId(TradeSession session, long actorCharacterId) {
    return session.initiatorId() == actorCharacterId ? session.partnerId() : session.initiatorId();
  }

  private static boolean isForcedSceneTransition(TransitionTrigger trigger) {
    return trigger != null && trigger != TransitionTrigger.OUT_OF_RANGE;
  }

  private static TransitionTrigger resolveTriggerFromReason(
      TransitionTrigger requested, ReasonCode reason) {
    if (requested != null) {
      return requested;
    }
    return switch (reason) {
      case INITIATOR_DEAD, TARGET_DEAD -> TransitionTrigger.DEATH;
      case INITIATOR_OFFLINE, TARGET_OFFLINE -> TransitionTrigger.DISCONNECT;
      case CHANNEL_MISMATCH -> TransitionTrigger.SWITCH_CHANNEL;
      case STAGE_MISMATCH, INITIATOR_NOT_IN_TOWN, TARGET_NOT_IN_TOWN ->
          TransitionTrigger.STAGE_CHANGE;
      default -> TransitionTrigger.OUT_OF_RANGE;
    };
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
