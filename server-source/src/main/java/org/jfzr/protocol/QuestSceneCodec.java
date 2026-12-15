/*
 * 【模块职责】编码场景任务标记及绑定在 NPC 上的任务外观。
 * 【上游入口与下游输出】QuestSceneSync 调用 marks 发送 0xD3F6，使用已选角色的任务标记集合。
 * 【线程模型与不变量】每包单独生成，不改任务或 NPC 实体；保留字段标签与用途。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改后在 zenith_native_journey.py 检查实际任务场景回执。
 */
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
