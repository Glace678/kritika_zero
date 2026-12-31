/* 【模块职责】根据当前角色装备与属性发布角色状态束。
 * 【上游入口与下游输出】GameContext.afterPacket、WearSync 等入口触发；状态束使用 0x221A。
 * 【线程模型与不变量】使用当前会话角色和玩家序号；状态刷新不授予装备或修改库存。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改状态映射后跑 p4_feature_completion_e2e.py 并对照穿戴前后属性。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.WornOptionAudit;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ActorEquipmentStatusSync {
  private static final Logger log = LoggerFactory.getLogger(ActorEquipmentStatusSync.class);
  public static final String WORN_OPTION_AUDIT_PROP = "jfzr.zenith.wornOptionAudit";

  private ActorEquipmentStatusSync() {}

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    requireArg(gameContext, "gameContext");
    requireArg(clientSession, "clientSession");
    requireArg(packet, "packet");
    if (packet.opcode() == 7641) {
      clientSession.actorStatusPublishedRevision(null);
      clientSession.actorStatusValues(Map.of());
    } else if (packet.opcode() == 19427
        && clientSession.playerSerial() != 0
        && clientSession.characterId() > 0
        && clientSession.equipmentSnapshot() != null) {
      publish(gameContext, clientSession);
    } else if (packet.opcode() == 5623 || packet.opcode() == 31622) {
      publish(gameContext, clientSession, true);
    }
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    publish(gameContext, clientSession, false);
  }

  private static void publish(GameContext gameContext, Session clientSession, boolean enabled) {
    requireArg(gameContext, "gameContext");
    requireArg(clientSession, "clientSession");
    if (clientSession.characterId() <= 0
        || clientSession.playerSerial() == 0
        || clientSession.equipmentSnapshot() == null) {
      return;
    }
    CharacterDao.Character currentCharacter =
        gameContext.characters().findById((long) clientSession.characterId());
    if (currentCharacter == null
        || clientSession.equipmentSnapshot().characterId() != currentCharacter.id()) {
      return;
    }
    PlayerStatusCalculator.Result result =
        gameContext
            .playerStatuses()
            .calculate(
                gameContext.classCodeOf(currentCharacter.classId()),
                currentCharacter.level(),
                clientSession.equipmentSnapshot());
    if (!enabled && result.revision().equals(clientSession.actorStatusPublishedRevision())) {
      return;
    }
    TreeMap<String, Double> sortedLookup =
        buildValidatedSortedLookup(result.values(), clientSession.actorStatusValues());

    auditWornOptionsBeforePublish(gameContext, clientSession, result);

    Map<String, Double> previous = clientSession.actorStatusValues();
    clientSession.actorStatusValues(Map.copyOf(sortedLookup));
    sendStatusBundle(gameContext, clientSession, sortedLookup, previous);

    clientSession.actorStatusPublishedRevision(result.revision());
    updateCombatPlayerHp(clientSession, sortedLookup);
    log.info(
        "[ActorStatus] character={} serial={} AttackPower={} AttackSpeed={} revision={}",
        currentCharacter.id(),
        clientSession.playerSerial(),
        sortedLookup.get("AttackPower"),
        sortedLookup.get("AttackSpeed"),
        result.revision());
  }

  private static void sendStatusBundle(
      GameContext gameContext,
      Session clientSession,
      Map<String, Double> sortedLookup,
      Map<String, Double> previous) {
    try {
      gameContext.sendRaw(
          clientSession,
          new Packet(
              StatusBundleCodec.OPCODE,
              StatusBundleCodec.build(clientSession.playerSerial(), sortedLookup)));
    } catch (RuntimeException runtimeException) {
      clientSession.actorStatusValues(previous);
      throw runtimeException;
    }
  }

  public static Packet rewriteCapturedStatus(Session clientSession, Packet packet) {
    requireArg(clientSession, "clientSession");
    requireArg(packet, "packet");
    if (packet.opcode() != StatusBundleCodec.OPCODE
        || clientSession.actorStatusValues().isEmpty()) {
      return packet;
    }
    StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
    if (bundle.serial() != clientSession.playerSerial()) {
      return packet;
    }
    StageRoom stageRoom = clientSession.stageRoom();
    if (stageRoom == null || stageRoom.combat() == null) {
      return packet;
    }
    Map<String, Double> panel = stageRoom.combat().panel(clientSession);
    if (panel == null) {
      return packet;
    }
    Map<Integer, Double> orderedLookup = new LinkedHashMap<>();
    for (Map.Entry<String, Double> entry : panel.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (value == null || !Double.isFinite(value)) {
        throw new IllegalArgumentException("Non-finite status value: " + key);
      }
      orderedLookup.put(StatusBundleCodec.statusKey(key), value);
    }
    Map<Integer, Double> currentOrderedLookup = new LinkedHashMap<>(bundle.values());
    currentOrderedLookup.replaceAll(
        (key, existingValue) -> orderedLookup.getOrDefault(key, existingValue));
    return new Packet(
        packet.opcode(),
        StatusBundleCodec.encode(
            new StatusBundleCodec.Bundle(bundle.serial(), currentOrderedLookup)));
  }

  private static void requireArg(Object value, String name) {
    if (value == null) {
      throw new IllegalArgumentException("Missing " + name);
    }
  }

  private static TreeMap<String, Double> buildValidatedSortedLookup(
      Map<String, Double> calculatedValues, Map<String, Double> existingValues) {
    validateFiniteStatusValues(calculatedValues);
    TreeMap<String, Double> sortedLookup = new TreeMap<>(calculatedValues);
    for (String text : existingValues.keySet()) {
      sortedLookup.putIfAbsent(text, 0.0);
    }
    validateFiniteStatusValues(sortedLookup);
    return sortedLookup;
  }

  private static void validateFiniteStatusValues(Map<String, Double> values) {
    if (values == null) {
      throw new IllegalArgumentException("Missing status values");
    }
    for (Map.Entry<String, Double> entry : values.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (key == null || value == null || !Double.isFinite(value)) {
        throw new IllegalArgumentException("Non-finite status value: " + key);
      }
    }
  }

  private static void updateCombatPlayerHp(
      Session clientSession, Map<String, Double> sortedLookup) {
    Double maxHp = sortedLookup.get("MaxHp");
    if (maxHp == null || !Double.isFinite(maxHp) || maxHp <= 0.0) {
      return;
    }
    boolean refillMaxHp =
        clientSession.combatPlayerHp() < 0.0
            || (clientSession.villageEntry() && clientSession.combatPlayerHp() <= 0.0);
    clientSession.combatPlayerHp(
        refillMaxHp ? maxHp : Math.min(clientSession.combatPlayerHp(), maxHp));
  }

  public static boolean wornOptionAuditEnabled() {
    return Boolean.parseBoolean(System.getProperty(WORN_OPTION_AUDIT_PROP, "true"));
  }

  private static void auditWornOptionsBeforePublish(
      GameContext context, Session owner, PlayerStatusCalculator.Result calculated) {
    if (!wornOptionAuditEnabled()) {
      return;
    }
    try {
      WornOptionAudit.AuditReport report =
          WornOptionAudit.audit(context.database(), owner.equipmentSnapshot(), calculated);
      if (report.hasAnomalies()) {
        for (WornOptionAudit.Anomaly anomaly : report.anomalies()) {
          log.warn(
              "[WornOptionAudit] characterId={} instanceId={} slot={} kind={} source={} stat={} rawValue={} status={} disposition={}",
              anomaly.characterId(),
              anomaly.instanceId(),
              anomaly.slot(),
              anomaly.kind(),
              anomaly.source(),
              anomaly.stat(),
              anomaly.rawValue(),
              anomaly.status(),
              anomaly.disposition());
        }
      }
      if (log.isDebugEnabled()) {
        log.debug(
            "[WornOptionAudit] characterId={} entries={} anomalies={} details={}",
            report.characterId(),
            report.entries().size(),
            report.anomalies().size(),
            report.entries());
      }
    } catch (java.sql.SQLException | RuntimeException invalid) {
      log.warn(
          "[WornOptionAudit] audit_error characterId={} reason={}",
          owner.characterId(),
          invalid.getMessage());
    }
  }
}
