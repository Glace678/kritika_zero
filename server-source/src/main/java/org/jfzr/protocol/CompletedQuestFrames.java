// 【职责】把服务端已完成任务行写入两种使用相同布局的原生回复。
// 【入口】副本尾帧、玩家 PvP 任务历史只读请求。
// 【边界】无数据库写入；沿用已有 1400 年纪元与单条归档语义。
// 【复核】Phase19PvpHistoryProof 走生产编码器和独立解码回读。
package org.jfzr.protocol;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestDao;

public final class CompletedQuestFrames {
  private static final Instant EPOCH = Instant.parse("1400-01-01T00:00:00Z");

  private CompletedQuestFrames() {}

  public static Packet packet(int opcode, List<QuestDao.Completed> completed) {
    var entries = completed.stream().map(CompletedQuestFrames::row).toList();
    return new Packet(opcode, QuestStateNativeCodec.encode(opcode, Map.of("CompletedQuests", entries)));
  }

  private static Map<String, Object> row(QuestDao.Completed quest) {
    long micros = ChronoUnit.MICROS.between(EPOCH, quest.completedAt());
    return Map.of("Key", quest.questId(), "Value",
        Map.of("Count", 1L, "CompletedTime", micros, "OidQuestComplete", 0L));
  }
}
