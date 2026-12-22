// 【模块职责】验证地面掉落恢复只给指定角色、场次和当前扇区的未拾取物件。
// 【上游入口与下游输出】经正式 MonsterLootDao.ground 读取全新的虚构物件和词条，按物件编号核对。
// 【线程模型与不变量】不读取已有游戏库；跨角色、跨场次、跨房、已拾取和空位置均不得混入。
// 【安全修改指南】调整地面查询后重验物件数量、金币、强化、坐标和词条都没有变化。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class GroundOwnershipRegression {
  public static void main(String[] args) throws Exception {
    Path work = Files.createDirectory(Path.of(args[0]));
    try (var db = new Database(work.resolve("ground.sqlite").toString())) {
      seed(db);
      var loot = new MonsterLootDao(db);
      var found = loot.ground(1, "Run", "A");
      require(found.stream().map(MonsterLootDao.Ground::id).toList().equals(List.of(2L, 5L)), "scope/order");
      var g = found.get(0);
      require(g.character() == 1 && g.run().equals("Run") && g.sector().equals("A")
          && g.npcSerial() == 62 && g.x() == 1.25F && g.y() == 2.5F && g.z() == 3.75F
          && g.rank() == 7 && g.state().equals("GROUND"), "ground payload");
      require(g.item().equals(new MonsterLootDao.Item("SyntheticItem", 2, 15, "FixtureGrade",
          Map.of("FixtureStatus", 4.5), 13)), "item payload");
      require(loot.ground(2, "Run", "A").size() == 1, "different owner");
      require(loot.ground(1, null, "A").isEmpty() && loot.ground(1, "Run", null).isEmpty(), "no scope");
      require(db.openLeaseCounts()[0] == 0, "lease");
      System.out.println("GROUND_OWNERSHIP two ordered results; "
          + "owner, run, sector, state, full item and SQL leases OK");
    }
  }

  private static void seed(Database db) throws Exception {
    try (var con = db.open(); var sql = con.createStatement()) {
      sql.execute("CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY,character_id INTEGER,run_id TEXT,"
          + "sector_id TEXT,state TEXT,npc_serial INTEGER,item_id TEXT,quantity INTEGER,gold INTEGER,"
          + "grade TEXT,enhance_level INTEGER,x REAL,y REAL,z REAL,npc_rank INTEGER)");
      sql.execute("CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)");
      String values = ",62,'SyntheticItem',2,15,'FixtureGrade',13,1.25,2.5,3.75,7)";
      for (String row : List.of("(5,1,'Run','A','GROUND'", "(2,1,'Run','A','GROUND'",
          "(8,1,'Run','A','TAKEN'", "(7,1,'OtherRun','A','GROUND'", "(4,1,'Run','B','GROUND'",
          "(9,2,'Run','A','GROUND'")) {
        sql.execute("INSERT INTO monster_ground_loot VALUES" + row + values);
      }
      sql.execute("INSERT INTO monster_ground_status VALUES(2,'FixtureStatus',4.5)");
    }
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
