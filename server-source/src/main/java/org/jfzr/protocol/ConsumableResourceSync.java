/*
 * 【模块职责】在消耗品或复活业务完成后同步玩家生命和蓝量。
 * 【上游入口与下游输出】ReviveSync 等输入已核实资源，发布 0xE776 与 0x221A。
 * 【线程模型与不变量】会话状态只应由当前角色的权威值刷新，不从客户端蓝量显示反推余额。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改资源字段后跑 ZenithCastBoundaryRegression 与实际用药、复活回归。
 */
package org.jfzr.protocol;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConsumableResourceSync {
  private static final Logger log = LoggerFactory.getLogger(ConsumableResourceSync.class);

  private ConsumableResourceSync() {}

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession.characterId() > 0 && clientSession.playerSerial() != 0) {
      try {
        if (packet.opcode() == 7641) {
          CharacterDao.Character character =
              gameContext.characters().findById((long) clientSession.characterId());
          if (character == null) {
            return;
          }

          int levelOffset =
              ActorClassCodec.levelOffset(
                  packet.body(), gameContext.classCodeOf(character.classId()));
          long identifier = new PacketReader(packet.body(), levelOffset + 11).u64();
          int number = (int) new PacketReader(packet.body(), levelOffset + 28).u32();
          clientSession.combatPlayerHp((double) identifier);
          clientSession.combatPlayerMp((double) number);
        } else if (packet.opcode() == 8730) {
          StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
          if (bundle.serial() != clientSession.playerSerial()) {
            return;
          }

          Double doubleValue = bundle.values().get(StatusBundleCodec.statusKey("Hp"));
          Double currentDoubleValue = bundle.values().get(StatusBundleCodec.statusKey("Mp"));
          if (doubleValue != null) {
            clientSession.combatPlayerHp(doubleValue);
          }

          if (currentDoubleValue != null) {
            clientSession.combatPlayerMp(currentDoubleValue);
          }
        } else if (packet.opcode() == 59254 && packet.body().length >= 12) {
          PacketReader packetReader = new PacketReader(packet.body());
          if (packetReader.u32() == Integer.toUnsignedLong(clientSession.playerSerial())) {
            clientSession.combatPlayerHp((double) packetReader.u64());
          }
        }
      } catch (RuntimeException runtimeException) {
        if (packet.opcode() == 7641) {
          clientSession.combatPlayerHp(-1.0);
          clientSession.combatPlayerMp(-1.0);
        }

        log.warn(
            "[consumable-resource] Unobserved resource layout opcode={}: {}",
            Integer.toHexString(packet.opcode()),
            runtimeException.getMessage());
      }
    }
  }

  public static ConsumableUseDao$Resources current(GameContext gameContext, Session clientSession) {
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character == null) {
      return null;
    } else {
      EquipmentSnapshot equipmentSnapshot =
          clientSession.equipmentSnapshot() == null
              ? gameContext.equipment().snapshot(character.id())
              : clientSession.equipmentSnapshot();
      Map<String, Double> lookup =
          gameContext
              .playerStatuses()
              .calculate(
                  gameContext.classCodeOf(character.classId()),
                  character.level(),
                  equipmentSnapshot)
              .values();
      return new ConsumableUseDao$Resources(
          clientSession.combatPlayerHp(),
          clientSession.combatPlayerMp(),
          lookup.getOrDefault("MaxHp", 0.0),
          lookup.getOrDefault("MaxMp", 0.0));
    }
  }

  public static void publish(
      GameContext gameContext,
      Session clientSession,
      ConsumableUseDao$Resources consumableUseDaoResources) {
    clientSession.combatPlayerHp(consumableUseDaoResources.hp());
    clientSession.combatPlayerMp(consumableUseDaoResources.mp());
    gameContext.sendRaw(
        clientSession,
        new Packet(
            59254,
            CombatHandler.buildChangeHpResult(
                clientSession.playerSerial(), consumableUseDaoResources.hp(), false, true, 0)));
    gameContext.sendRaw(
        clientSession,
        new Packet(
            8730,
            StatusBundleCodec.build(
                clientSession.playerSerial(),
                Map.of(
                    "Hp", consumableUseDaoResources.hp(), "Mp", consumableUseDaoResources.mp()))));
  }
}
