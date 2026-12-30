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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ActorEquipmentStatusSync {
  private static final Logger log = LoggerFactory.getLogger(ActorEquipmentStatusSync.class);
  public static final String WORN_OPTION_AUDIT_PROP = "jfzr.zenith.wornOptionAudit";

  private ActorEquipmentStatusSync() {}

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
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
    TreeMap sortedLookup = new TreeMap<>(result.values());

    for (String text : clientSession.actorStatusValues().keySet()) {
      sortedLookup.putIfAbsent(text, 0.0);
    }

    auditWornOptionsBeforePublish(gameContext, clientSession, result);

    Map lookup = clientSession.actorStatusValues();
    clientSession.actorStatusValues(Map.copyOf(sortedLookup));

    try {
      gameContext.sendRaw(
          clientSession,
          new Packet(8730, StatusBundleCodec.build(clientSession.playerSerial(), sortedLookup)));
    } catch (RuntimeException runtimeException) {
      clientSession.actorStatusValues(lookup);
      throw runtimeException;
    }

    clientSession.actorStatusPublishedRevision(result.revision());
    Double maxHp = (Double) sortedLookup.get("MaxHp");
    if (maxHp != null && Double.isFinite(maxHp) && maxHp > 0.0) {
      boolean refillMaxHp =
          clientSession.combatPlayerHp() < 0.0
              || (clientSession.villageEntry() && clientSession.combatPlayerHp() <= 0.0);
      clientSession.combatPlayerHp(
          refillMaxHp ? maxHp : Math.min(clientSession.combatPlayerHp(), maxHp));
    }

    log.info(
        "[ActorStatus] character={} serial={} AttackPower={} AttackSpeed={} revision={}",
        new Object[] {
          currentCharacter.id(),
          clientSession.playerSerial(),
          sortedLookup.get("AttackPower"),
          sortedLookup.get("AttackSpeed"),
          result.revision()
        });
  }

  public static Packet rewriteCapturedStatus(Session clientSession, Packet packet) {
    if (packet.opcode() == 8730 && !clientSession.actorStatusValues().isEmpty()) {
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
      if (bundle.serial() != clientSession.playerSerial()) {
        return packet;
      } else {
        LinkedHashMap orderedLookup = new LinkedHashMap();
        clientSession.stageRoom().combat().panel(clientSession)
            .forEach(
                (rewriteCapturedStatusKey, doubleValue) ->
                    orderedLookup.put(
                        StatusBundleCodec.statusKey(rewriteCapturedStatusKey), doubleValue));
        LinkedHashMap currentOrderedLookup = new LinkedHashMap<>(bundle.values());
        currentOrderedLookup.replaceAll(
            (value, inputValue) -> (Double) orderedLookup.getOrDefault(value, inputValue));
        return new Packet(
            packet.opcode(),
            StatusBundleCodec.encode(
                new StatusBundleCodec.Bundle(bundle.serial(), currentOrderedLookup)));
      }
    } else {
      return packet;
    }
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
