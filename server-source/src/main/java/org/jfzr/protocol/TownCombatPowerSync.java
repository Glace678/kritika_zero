/* 【模块职责】把城镇角色的当前战力写入原生展示字段。
 * 【上游入口与下游输出】GameContext 发送与改写城镇快照，必要时发布 0x140C 的战力显示。
 * 【线程模型与不变量】展示不充当战斗攻防输入；只修改可定位的字段，不写装备或属性来源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改偏移后跑 p4_feature_completion_e2e.py，核对更换装备后的城镇显示。
 */

package org.jfzr.protocol;

import java.util.Arrays;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;

public final class TownCombatPowerSync {
  private TownCombatPowerSync() {}

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 8730
        && clientSession.characterId() > 0
        && clientSession.playerSerial() != 0
        && !clientSession.actorStatusValues().isEmpty()) {
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
      if (bundle.serial() == clientSession.playerSerial()) {
        CharacterDao.Character character =
            gameContext.characters().findById((long) clientSession.characterId());
        if (character != null) {
          float amount =
              new StageCombatPowerCalculator(gameContext.database())
                  .calculateAuthoritative(
                      gameContext.classCodeOf(character.classId()),
                      character.level(),
                      clientSession.actorStatusValues());
          if (Float.isFinite(amount) && !(amount < 0.0F)) {
            gameContext.sendRaw(
                clientSession,
                new Packet(5132, new PacketWriter().u64((long) amount).toByteArray()));
          } else {
            throw new IllegalStateException("Invalid native combat power");
          }
        }
      }
    }
  }

  public static Packet rewrite(GameContext gameContext, Packet packet) {
    if (packet.opcode() != 15724) {
      return packet;
    } else {
      PacketReader packetReader = new PacketReader(packet.body());
      String string = QuestCodec.readString(packetReader);
      String currentString = QuestCodec.readString(packetReader);
      if (gameContext.characters().findByLoginAndName(string, currentString) == null) {
        return packet;
      } else {
        int currentVillageDpsOffset = villageDpsOffset(packet.body());
        byte[] clone = (byte[]) packet.body().clone();
        Arrays.fill(clone, currentVillageDpsOffset, currentVillageDpsOffset + 8, (byte) 0);
        return new Packet(packet.opcode(), clone);
      }
    }
  }

  public static int villageDpsOffset(byte[] payload) {
    int index = InventoryCapacitySync.dynamicExpansionOffset(payload) + 4;
    int number = -1;

    for (int currentIndex = index + 24; currentIndex + 8 <= payload.length; currentIndex++) {
      PacketReader packetReader = new PacketReader(payload, currentIndex);
      if (packetReader.u16() == OpcodeHash.hash16("ReceiveDpsRankRewardDateTimes")
          && packetReader.u16() == OpcodeHash.hash16("associative_array")) {
        long u32 = packetReader.u32();
        if (u32 <= 4096L && u32 * 12L <= (long) packetReader.remaining()) {
          if (number >= 0) {
            throw new IllegalArgumentException("Ambiguous village DPS scalar tail");
          }

          number = currentIndex - 20;
        }
      }
    }

    if (number < 0) {
      throw new IllegalArgumentException("Missing village DPS scalar tail");
    } else {
      return number;
    }
  }
}
