/* 【模块职责】在消耗品或复活业务完成后同步玩家生命和蓝量。
 * 【上游入口与下游输出】ReviveSync 等输入已核实资源，发布 0xE776 与 0x221A。
 * 【线程模型与不变量】会话状态只应由当前角色的权威值刷新，不从客户端蓝量显示反推余额。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改资源字段后跑 ZenithCastBoundaryRegression 与实际用药、复活回归。
 */

package org.jfzr.protocol;

import java.util.Map;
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

  public static void afterPacket(GameContext context, Session session, Packet packet) {
    if (session.characterId() <= 0 || session.playerSerial() == 0) {
      return;
    }
    try {
      switch (packet.opcode()) {
        case 7641 -> observeActor(context, session, packet);
        case 8730 -> observeStatus(session, packet);
        case 59254 -> observeHealth(session, packet);
        default -> { return; }
      }
    } catch (RuntimeException failure) {
      if (packet.opcode() == 7641) {
        session.combatPlayerHp(-1.0);
        session.combatPlayerMp(-1.0);
      }
      log.warn("[consumable-resource] Unobserved resource layout opcode={}: {}",
          Integer.toHexString(packet.opcode()), failure.getMessage());
    }
  }

  private static void observeActor(GameContext context, Session session, Packet packet) {
    CharacterDao.Character character = context.characters().findById(session.characterId());
    if (character == null) {
      return;
    }
    int offset = ActorClassCodec.levelOffset(packet.body(), context.classCodeOf(character.classId()));
    long hp = new PacketReader(packet.body(), offset + 11).u64();
    int mp = (int) new PacketReader(packet.body(), offset + 28).u32();
    session.combatPlayerHp(hp);
    session.combatPlayerMp(mp);
  }

  private static void observeStatus(Session session, Packet packet) {
    var bundle = StatusBundleCodec.parse(packet.body());
    if (bundle.serial() != session.playerSerial()) {
      return;
    }
    Double hp = bundle.values().get(StatusBundleCodec.statusKey("Hp"));
    Double mp = bundle.values().get(StatusBundleCodec.statusKey("Mp"));
    if (hp != null) {
      session.combatPlayerHp(hp);
    }
    if (mp != null) {
      session.combatPlayerMp(mp);
    }
  }

  private static void observeHealth(Session session, Packet packet) {
    if (packet.body().length < 12) {
      return;
    }
    PacketReader reader = new PacketReader(packet.body());
    if (reader.u32() == Integer.toUnsignedLong(session.playerSerial())) {
      session.combatPlayerHp(reader.u64());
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
