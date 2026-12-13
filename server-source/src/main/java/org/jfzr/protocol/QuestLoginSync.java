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
