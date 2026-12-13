package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import org.jfzr.data.dao.QuestSceneDao;

public final class QuestSceneCodec {
  public static final int MARKS = 54262;

  private QuestSceneCodec() {}

  public static byte[] scenery(
      QuestSceneDao.Scenery inputScenery, int sceneryIndex, int inputSceneryIndex, long sceneryId) {
    byte[] createNpc =
        WaveSpawner.buildCreateNpc(
            inputScenery.npc(),
            inputScenery.action(),
            sceneryIndex,
            inputSceneryIndex,
            inputScenery.x(),
            inputScenery.z(),
            inputScenery.dx(),
            inputScenery.dy(),
            inputScenery.dz(),
            sceneryId,
            inputScenery.sx(),
            inputScenery.sy(),
            inputScenery.sz());
    PacketReader packetReader = new PacketReader(createNpc);

    for (int index = 0; index < 4; index++) {
      QuestCodec.readString(packetReader);
    }

    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(inputScenery.npc()))
        .bytes(RoleListBuilder.wstr(inputScenery.team()))
        .bytes(RoleListBuilder.wstr(inputScenery.action()))
        .bytes(RoleListBuilder.wstr(inputScenery.location()))
        .bytes(Arrays.copyOfRange(createNpc, packetReader.position(), createNpc.length))
        .toByteArray();
  }

  public static byte[] marks(String marksKey, Collection<String> values) {
    LinkedHashSet members = new LinkedHashSet(values);
    PacketWriter packetWriter =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(marksKey))
            .fieldTag("EnabledSectorIds")
            .fieldTag("array")
            .u32((long) members.size());

    for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
      if (text == null || text.isBlank()) {
        throw new IllegalArgumentException("Invalid quest target sector");
      }

      packetWriter.bytes(RoleListBuilder.wstr(text));
    }

    return packetWriter.toByteArray();
  }
}
