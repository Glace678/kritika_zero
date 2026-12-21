// 【职责】使用隔离的 SQLite 内存库验证只读 PvP 任务历史所有者与分类。
// 【输入】合成的已完成、未完成、普通及他人任务；不使用玩家数据。
// 【边界】检查原生回复回读，不代替 Windows 客户端显示验收。
// 【入口】运行本类 main；成功时打印唯一 PASS 标记。
package org.jfzr.feature;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.dao.CompletedQuestHistory;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.protocol.CompletedQuestFrames;
import org.jfzr.protocol.QuestStateNativeCodec;

public final class Phase19PvpHistoryProof {
  public static void main(String[] args) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT)");
      sql.execute("CREATE TABLE character_quest_history(character_id,quest_id,completed_at,submitted_at,archived_at)");
      sql.execute("CREATE TABLE character_quest(character_id,quest_id,state,completed_at)");
      sql.execute("INSERT INTO quest_rule_definition VALUES('p','PVP_MISSION'),('q','PVP_MISSION'),('m','MAIN')");
      sql.execute("INSERT INTO character_quest_history VALUES(1,'p',NULL,'2020-01-01 00:00:01',NULL),(2,'q',NULL,NULL,'2021-02-02 12:00:00')");
      sql.execute("INSERT INTO character_quest VALUES(1,'p','COMPLETED',NULL),(1,'q','ACCEPTED',NULL),(1,'m','COMPLETED',NULL)");
      var first = CompletedQuestHistory.pvpMissions(db, 1);
      var expected = new QuestDao.Completed("p", Instant.parse("2020-01-01T00:00:01Z"));
      if (!first.equals(List.of(expected)) || !CompletedQuestHistory.pvpMissions(db, 3).isEmpty()) {
        throw new AssertionError("category, owner, state or archival precedence");
      }
      var packet = CompletedQuestFrames.packet(0xae64, first);
      var decoded = QuestStateNativeCodec.decode(packet.opcode(), packet.body()).values();
      if (!(decoded.get("CompletedQuests") instanceof List<?> rows) || rows.size() != 1) {
        throw new AssertionError("invalid completed history list");
      }
      System.out.println("PvP history: category/owner/state/archive + original AE64 native codec PASS");
    }
  }
}
