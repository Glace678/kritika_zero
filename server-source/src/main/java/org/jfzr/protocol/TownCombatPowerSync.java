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
    if (packet.opcode() != 8730 || clientSession.characterId() <= 0
        || clientSession.playerSerial() == 0 || clientSession.actorStatusValues().isEmpty()) {
      return;
    }
    StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
    if (bundle.serial() != clientSession.playerSerial()) {
      return;
    }
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character == null) {
      return;
    }
    float amount = new StageCombatPowerCalculator(gameContext.database())
        .calculate(gameContext.classCodeOf(character.classId()), character.level(),
            clientSession.actorStatusValues());
    if (!Float.isFinite(amount) || amount < 0.0F) {
      throw new IllegalStateException("Invalid native combat power");
    }
    gameContext.sendRaw(
        clientSession, new Packet(5132, new PacketWriter().u64((long) amount).toByteArray()));
  }

  public static Packet rewrite(GameContext gameContext, Packet packet) {
    if (packet.opcode() != 15724) {
      return packet;
    }
    PacketReader reader = new PacketReader(packet.body());
    String login = QuestCodec.readString(reader);
    String roleName = QuestCodec.readString(reader);
    if (gameContext.characters().findByLoginAndName(login, roleName) == null) {
      return packet;
    }
    int offset = villageDpsOffset(packet.body());
    byte[] body = packet.body().clone();
    Arrays.fill(body, offset, offset + 8, (byte) 0);
    return new Packet(packet.opcode(), body);
  }

  public static int villageDpsOffset(byte[] payload) {
    int start = InventoryCapacitySync.dynamicExpansionOffset(payload) + 4;
    int offset = -1;
    for (int index = start + 24; index + 8 <= payload.length; index++) {
      PacketReader reader = new PacketReader(payload, index);
      if (reader.u16() != OpcodeHash.hash16("ReceiveDpsRankRewardDateTimes")
          || reader.u16() != OpcodeHash.hash16("associative_array")) {
        continue;
      }
      long count = reader.u32();
      if (count > 4096L || count * 12L > reader.remaining()) {
        continue;
      }
      if (offset >= 0) {
        throw new IllegalArgumentException("Ambiguous village DPS scalar tail");
      }
      offset = index - 20;
    }
    if (offset < 0) {
      throw new IllegalArgumentException("Missing village DPS scalar tail");
    }
    return offset;
  }
}
