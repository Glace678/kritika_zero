/* 【模块职责】按权威 NPC 生命配置重写关卡生成帧的生命槽位。
 * 【上游入口与下游输出】GameContext 与 StageBusinessFrames 在发 0xF704、0x6D54 之前调用，并经 NpcVitalDao 获取定义。
 * 【线程模型与不变量】只改当前回包的生命字段；初始按索引识别，显式波次按 NPC ID 识别。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更偏移后跑 StageRoomIntegrationRegression、ToughnessRegression。
 */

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

  public static Packet rewrite(GameContext context, Session session, Packet packet) {
    if (context == null || session == null || packet == null || packet.body() == null || session.villageEntry()) {
      return packet;
    }
    if (packet.opcode() == 63236) {
      return rewriteIndexed(context, session, packet);
    }
    if (packet.opcode() != 27988) {
      return packet;
    }
    byte[] body = packet.body();
    int offset = StageCombatWire.skipFourWstr(body);
    if (offset < 0 || offset + 36 > body.length) {
      return packet;
    }
    String npc = StageCombatWire.npcIdOf(body);
    if (npc.isEmpty()) {
      return packet;
    }
    return rewriteLife(context, session, packet, npc, offset + 28, offset + 16);
  }

  private static Packet rewriteIndexed(GameContext context, Session session, Packet packet) {
    if (packet.body().length < 36) {
      return packet;
    }
    int index = (int) new PacketReader(packet.body()).u32();
    List<String> entries = session.baseNpcIds();
    if (entries.isEmpty()) {
      entries = context.stageInfos().baseNpcs(session.currentStage(), session.combatSector());
    }
    if (index < 0 || index >= entries.size()) {
      return packet;
    }
    return rewriteLife(context, session, packet, entries.get(index), 20, 28);
  }

  private static Packet rewriteLife(GameContext context, Session session, Packet packet,
      String npc, int maximumOffset, int currentOffset) {
    OptionalLong configured = new NpcVitalDao(context.database()).maximum(npc, session.currentStage());
    if (configured.isEmpty()) {
      return packet;
    }
    byte[] payload = packet.body().clone();
    ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
    long oldMaximum = buffer.getLong(maximumOffset);
    long oldCurrent = buffer.getLong(currentOffset);
    long maximum = configured.getAsLong();
    // An already-full NPC stays exactly full. Multiplying and dividing the same old
    // maximum in double precision could otherwise turn a full HP into maximum minus one.
    long current;
    if (oldMaximum <= 0L || oldCurrent >= oldMaximum) {
      current = maximum;
    } else {
      current = Math.min(maximum, Math.max(0L,
          (long) ((double) maximum * (double) oldCurrent / (double) oldMaximum)));
    }
    buffer.putLong(maximumOffset, maximum);
    buffer.putLong(currentOffset, current);
    return new Packet(packet.opcode(), payload);
  }
}
