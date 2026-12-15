/*
 * 【模块职责】读取指定 NPC 的任务历史请求并编码已完成列表。
 * 【上游入口与下游输出】QuestSync 处理 0xBB91→0x0C20，传入 DAO 已完成记录做筛选。
 * 【线程模型与不变量】只读请求和完成快照；没有该项不能凭客户端列表写入历史。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段或筛选后跑 zenith_native_journey.py 的任务和重登链。
 */
package org.jfzr.protocol;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.QuestDao;

public final class NpcQuestHistoryCodec {
  public static final int REQUEST = 48017;
  public static final int RESPONSE = 3104;

  private NpcQuestHistoryCodec() {}

  public static NpcQuestHistoryCodec.Request read(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    String string = QuestCodec.readString(packetReader);
    if (!string.isBlank()
        && packetReader.remaining() >= 8
        && packetReader.u16() == OpcodeHash.hash16("CheckQuestIdHashes")
        && packetReader.u16() == OpcodeHash.hash16("array")) {
      long u32 = packetReader.u32();
      if (u32 <= 4096L && (long) packetReader.remaining() == u32 * 4L + 3L) {
        LinkedHashSet members = new LinkedHashSet();

        for (int index = 0; (long) index < u32; index++) {
          members.add((int) packetReader.u32());
        }

        return new NpcQuestHistoryCodec.Request(string, Set.copyOf(members));
      } else {
        throw new IllegalArgumentException("Invalid NPC quest history count/tail");
      }
    } else {
      throw new IllegalArgumentException("Invalid NPC quest history header");
    }
  }

  public static byte[] reply(
      NpcQuestHistoryCodec.Request request, List<QuestDao.Completed> completedList) {
    List entries =
        completedList.stream()
            .filter(completed -> request.hashes().contains(ItemHash.of(completed.questId())))
            .toList();
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(request.npcId()))
        .bytes(QuestCodec.completed(entries))
        .toByteArray();
  }

  public static record Request(String npcId, Set<Integer> hashes) {}
}
