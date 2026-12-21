// 【职责】验证只有基础 NPC 表、具有名字覆盖、剧情友方这三种实际资料布局。
// 【输入】使用临时内存 SQLite；不读取玩家数据库。
// 【边界】刻意保留错误表结构的异常；不可将真的数据库故障吞成缺怪。
// 【入口】运行 main；空行与缺失表不自动伪造成敌怪。
package org.jfzr.protocol;

import java.sql.DriverManager;
import java.sql.SQLException;

public final class Phase19NpcSourceProof {
  public static void main(String[] args) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      check(NpcKindSource.fromDatabase(db, "Missing"), null);
      sql.execute("CREATE TABLE Npc(row_id INTEGER,Id TEXT,RaceId TEXT,Ignorable TEXT,AiScript TEXT,HpGaugeLine TEXT)");
      sql.execute("INSERT INTO Npc VALUES(1,'Warrior','Humanoid','0','AI_Melee','1'),(2,'Prop','Rock','0','AI_Object','')");
      check(NpcKindSource.fromDatabase(db, "Warrior"), NpcClassifier.Kind.HOSTILE);
      check(NpcKindSource.fromDatabase(db, "Prop"), NpcClassifier.Kind.NEUTRAL);
      check(NpcKindSource.fromDatabase(db, "Missing"), null);
      sql.execute("CREATE TABLE NamedNpc(Id TEXT,BaseNpcId TEXT,Ignorable TEXT)");
      sql.execute("INSERT INTO NamedNpc VALUES('Guide','Warrior','1')");
      check(NpcKindSource.fromDatabase(db, "Guide"), NpcClassifier.Kind.FRIENDLY);
      sql.execute("ALTER TABLE Npc RENAME COLUMN AiScript TO InvalidShape");
      try {
        NpcKindSource.fromDatabase(db, "Warrior");
        throw new AssertionError("damaged schema became an empty fallback");
      } catch (SQLException expected) {
        if (!expected.getMessage().contains("AiScript")) {
          throw expected;
        }
      }
    }
    System.out.println("NPC classification: no/partial/full schema, base/named/friendly/scene and real SQL error PASS");
  }

  private static void check(NpcClassifier.Kind actual, NpcClassifier.Kind expected) {
    if (actual != expected) {
      throw new AssertionError(actual + " != " + expected);
    }
  }
}
