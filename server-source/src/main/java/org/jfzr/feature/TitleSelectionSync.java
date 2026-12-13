package org.jfzr.feature;

import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Local title interaction, only after authenticating the selected role and validating the wire
 * payload.
 */
final class TitleSelectionSync {
  private TitleSelectionSync() {}

  static boolean handle(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 0x746b && packet.opcode() != 0x0641) {
      return false;
    }

    if (!gameContext.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(gameContext, clientSession)) {
      return true;
    }

    if (packet.opcode() == 0x0641) {
      NativeRequestEnvelope.payload(packet, 0, 0);
      for (var title :
          new QuestAuxiliaryDao(gameContext.database()).titles(clientSession.characterId(), "")) {
        gameContext.sendPacket(
            clientSession, new Packet(0x23b5, QuestAuxiliaryCodec.activeTitle(title)));
      }
    } else {
      var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 8, 332));
      String title = QuestCodec.readString(reader);
      long slot = reader.u32();
      if (slot >= TitleSelection.SLOT_COUNT || reader.remaining() != 0) {
        throw new IllegalArgumentException("Invalid title slot");
      }

      var character = gameContext.characters().findById(clientSession.characterId());
      TitleSelection.set(gameContext.database(), character.id(), (int) slot, title);
      gameContext.sendPacket(
          clientSession,
          new Packet(
              0x1500,
              new PacketWriter()
                  .bytes(RoleListBuilder.wstr(character.name()))
                  .u32(0)
                  .u32(slot)
                  .bytes(RoleListBuilder.wstr(title))
                  .u32(0)
                  .toByteArray()));
    }
    var character = gameContext.characters().findById(clientSession.characterId());
    var role = new RoleBusinessFrames(gameContext);
    gameContext.sendPacket(
        clientSession,
        role.byOpcode(
            role.snapshot(clientSession.account(), character, clientSession.villageEntry()), 8002));
    ActorEquipmentStatusSync.publish(gameContext, clientSession);
    return true;
  }
}
