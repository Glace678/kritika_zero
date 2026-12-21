// 【模块职责】从一次新建的本地资料库核验正式端任务历史读取去重与时间优先级。
// 【上下游】隔离副本路径与两个选定的原任务 ID；调用实际 QuestHistorySnapshot 只读成员。
// 【不变量】不运行身份服务、不增加任务完成、不碰玩家存档；验证的是快照投影而非领奖。
// 【修改指南】归档与已完成活动行同时存在时优先原归档，只让同一角色每个 ID 出现一次。
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;

public final class Phase18QuestSnapshotProof {
  private Phase18QuestSnapshotProof() {}

  public static void main(String[] args) throws Exception {
    String path = Path.of(args[0]).toAbsolutePath().toUri() + "?mode=ro&immutable=1";
    var rows = new ArrayList<QuestDao.Completed>();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      QuestHistorySnapshot.readCompletedQuestSnapshot(db, 11, rows);
    }
    var ids = new HashSet<String>();
    boolean corrected = false;
    boolean restored = false;
    for (var row : rows) {
      if (!ids.add(row.questId())) {
        throw new AssertionError("duplicate completed quest");
      }
      if (row.questId().equals(args[1])) {
        corrected = row.completedAt().equals(Instant.parse("2024-06-07T08:09:10Z"));
      }
      if (row.questId().equals(args[2])) {
        restored = row.completedAt().equals(Instant.parse("2024-08-08T12:00:00Z"));
      }
    }
    if (!corrected || !restored) {
      throw new AssertionError("archive precedence or retained receipt time");
    }
    System.out.println(
        "P18-QUEST-SNAPSHOT\t" + rows.size() + "\t" + ids.size() + "\tarchived-first");
  }
}
