package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.OptionalLong;
import org.jfzr.data.dao.NpcVitalDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class NpcVitalSync {
  private NpcVitalSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession != null
        && !clientSession.villageEntry()
        && (packet.opcode() == 63236 || packet.opcode() == 27988)) {
      String text;
      int number;
      int currentNumber;
      if (packet.opcode() == 63236) {
        if (packet.body().length < 36) {
          return packet;
        }

        int localNumber = (int) new PacketReader(packet.body()).u32();
        List entries = clientSession.baseNpcIds();
        if (entries.isEmpty()) {
          entries =
              gameContext
                  .stageInfos()
                  .baseNpcs(clientSession.currentStage(), clientSession.combatSector());
        }

        if (localNumber < 0 || localNumber >= entries.size()) {
          return packet;
        }

        text = (String) entries.get(localNumber);
        number = 20;
        currentNumber = 28;
      } else {
        PacketReader packetReader = new PacketReader(packet.body());
        text = QuestCodec.readString(packetReader);

        for (int index = 0; index < 3; index++) {
          QuestCodec.readString(packetReader);
        }

        currentNumber = packetReader.position() + 16;
        number = packetReader.position() + 28;
      }

      OptionalLong optionalLong =
          new NpcVitalDao(gameContext.database()).maximum(text, clientSession.currentStage());
      if (optionalLong.isEmpty()) {
        return packet;
      } else {
        byte[] clone = (byte[]) packet.body().clone();
        ByteBuffer buffer = ByteBuffer.wrap(clone).order(ByteOrder.LITTLE_ENDIAN);
        long identifier = buffer.getLong(number);
        long currentIdentifier = buffer.getLong(currentNumber);
        long asLong = optionalLong.getAsLong();
        long localIdentifier =
            identifier > 0L
                ? Math.min(
                    asLong,
                    Math.max(
                        0L,
                        (long)
                            ((double) asLong * (double) currentIdentifier / (double) identifier)))
                : asLong;
        buffer.putLong(number, asLong);
        buffer.putLong(currentNumber, localIdentifier);
        return new Packet(packet.opcode(), clone);
      }
    } else {
      return packet;
    }
  }
}
