/*
 * 【模块职责】把登录任务包中的旧快照替换为已选角色的当前进度。
 * 【上游入口与下游输出】GameContext 出站链在 0x0B2E 时读 CharacterDao 和 QuestDao.snapshot，再交 QuestCodec。
 * 【线程模型与不变量】无角色或找不到角色保留原包；只读取进度，不发起任务或登记录取。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整时保持账户与角色分别取值，跑 zenith_native_journey.py 的重登对照。
 */
package org.jfzr.protocol;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestLoginSync {
  private QuestLoginSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 2862 && clientSession.characterId() > 0) {
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character == null) {
        return packet;
      } else {
        PacketReader packetReader = new PacketReader(packet.body());
        String string = QuestCodec.readString(packetReader);
        QuestCodec.readString(packetReader);
        if (clientSession.account() != null && !clientSession.account().isBlank()) {
          string = clientSession.account();
        }

        return new Packet(
            packet.opcode(),
            QuestCodec.loginAccepted(
                string,
                character.name(),
                gameContext.quests().snapshot(character.id()),
                packet.body()));
      }
    } else {
      return packet;
    }
  }
}
