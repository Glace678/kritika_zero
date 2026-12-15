/*
 * 【模块职责】编码任务解锁的称号快照与装备槽位通知。
 * 【上游入口与下游输出】QuestAuxiliarySync 从 QuestAuxiliaryDao 取实际状态后发 0x23B5、0xF35E。
 * 【线程模型与不变量】只读传入称号和槽位；不解锁或写入角色。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 QuestEmptyRewardRegression，并复核任务完成后公布的解锁状态。
 */
package org.jfzr.protocol;

import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.QuestAuxiliaryDao;

public final class QuestAuxiliaryCodec {
  private QuestAuxiliaryCodec() {}

  public static byte[] activeTitle(QuestAuxiliaryDao.Title title) {
    PacketWriter packetWriter =
        new PacketWriter()
            .u32(0L)
            .bytes(RoleListBuilder.wstr(title.group()))
            .bytes(RoleListBuilder.wstr(title.subgroup()))
            .fieldTag("Title")
            .fieldTag("Apple::Title")
            .bytes(RoleListBuilder.wstr(title.id()))
            .u64(title.oid());
    status(packetWriter, title.status());
    empty(packetWriter, "EventOptions", "array");
    packetWriter.fieldTag("PeriodOption").fieldTag("Apple::Title::PeriodOptionInfo");
    status(packetWriter, Map.of());
    empty(packetWriter, "EventOptions", "array");
    date(packetWriter, 0L);
    date(packetWriter, 271389657600000000L);
    return packetWriter.toByteArray();
  }

  public static byte[] unlocked(int unlockedIndex) {
    return new PacketWriter().u32(0L).u32(0L).u16(unlockedIndex).toByteArray();
  }

  private static void status(PacketWriter packetWriter, Map<String, Float> lookup) {
    packetWriter.fieldTag("Status").fieldTag("associative_array").u32((long) lookup.size());
    new TreeMap<String, Float>(lookup)
        .forEach(
            (statusKey, floatValue) ->
                packetWriter.bytes(RoleListBuilder.wstr(statusKey)).f32(floatValue));
  }

  private static void empty(PacketWriter packetWriter, String emptyKey, String inputEmptyKey) {
    packetWriter.fieldTag(emptyKey).fieldTag(inputEmptyKey).u32(0L);
  }

  private static void date(PacketWriter packetWriter, long dateId) {
    packetWriter.fieldTag("ExpirationTime").fieldTag("Apple::DateTime").u64(dateId);
  }
}
