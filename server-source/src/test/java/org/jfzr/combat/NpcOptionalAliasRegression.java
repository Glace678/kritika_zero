// 【模块职责】验证普通怪、具名别名和同名优先级在三种真实可选表形态下的结算。
// 【上游入口与下游输出】通过房间使用的公共 NpcCombatStatsResolver.get 获取等级、攻防和生命值。
// 【线程模型与不变量】只建新临时测试库，不访问任何存档；沿用只读原版数字曲线。
// 【安全修改指南】缺必要表必须报错；缺可选表只影响别名，不能关掉普通怪或破坏物目标过滤。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class NpcOptionalAliasRegression {
  public static void main(String[] args) throws Exception {
    Path resources = Path.of(args[0]);
    Path fresh = Files.createDirectory(Path.of(args[1]));
    var tables = curves(fresh, resources);
    String mode = args[2];
    try (var db = new Database(fresh.resolve("npc.sqlite").toString())) {
      schema(db, mode);
      var catalog = new NpcCombatStatsResolver(db, tables, 4, "NORMAL");
      expect(catalog, "FixtureWolf", "NORMAL", 5, 2000);
      expect(catalog, "FixtureBoth", "CHAMPION", 7, 3500);
      expect(catalog, "FixtureRelative", "NORMAL", 6, 1200);
      require(catalog.get("FixtureDecor").isEmpty(), "destructible decoration counted as creature");
      require(catalog.get("FixtureMissing").isEmpty(), "missing actor unexpectedly resolved");
      if (mode.equals("absent")) {
        require(catalog.get("FixtureBoss").isEmpty(), "absent alias unexpectedly resolved");
      } else {
        expect(catalog, "FixtureBoss", "BOSS", 5, 5500);
      }
      var tower = new NpcCombatStatsResolver(db, tables, 9, "NORMAL", true);
      expect(tower, "FixtureWolf", "NORMAL", 9, 2000);
      System.out.println("NPC_OPTIONAL_ALIAS mode=" + mode + " room/tower/stats OK");
    }
  }

  private static FormulaTables curves(Path work, Path root) throws Exception {
    Path dst = Files.createDirectories(work.resolve("Common/Script/Formula"));
    for (var name : List.of("RequiredValueTable.lua", "NpcStatus.lua")) {
      Files.copy(root.resolve("Common/Script/Formula").resolve(name), dst.resolve(name));
    }
    Path stage = Files.createDirectories(work.resolve("Common/Database/Stage"));
    Files.writeString(stage.resolve("StageDifficultySettings.xml"), """
        <allm><StageDifficultySettings><item><Id value="NORMAL"/>
        <StatusIncreaseRate></StatusIncreaseRate></item></StageDifficultySettings></allm>
        """);
    return FormulaTables.load(work);
  }

  private static void schema(Database db, String mode) throws Exception {
    try (Connection con = db.open(); var st = con.createStatement()) {
      st.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT,Rank TEXT,"
          + "Level INTEGER,DeltaLevel INTEGER,RaceId TEXT,src_file TEXT,Unhitable TEXT,_parent_type TEXT)");
      st.execute("CREATE TABLE RaceInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
      st.execute("CREATE TABLE npc_vital_default(npc_id TEXT,absolute_hp REAL,hp_rate REAL,little_hp INTEGER)");
      st.execute("CREATE TABLE npc_vital_race(race_id TEXT,hp_rate REAL)");
      st.execute("INSERT INTO Npc VALUES(1,'FixtureWolf','WARRIOR','NORMAL',5,0,'Beast',NULL,'false',''),"
          + "(2,'FixtureBoth','WARRIOR','CHAMPION',7,0,'Beast',NULL,'false',''),"
          + "(3,'FixtureRelative','WARRIOR','NORMAL',0,2,'Beast',NULL,'false',''),"
          + "(4,'FixtureDecor','WARRIOR','NORMAL',1,0,'Destructibleobject',NULL,'false','')");
      st.execute("INSERT INTO npc_vital_default VALUES('FixtureWolf',2000,1,0),('FixtureBoth',3500,1,0),"
          + "('FixtureRelative',1200,1,0),('FixtureBoss',5500,1,0)");
      if (!mode.equals("absent")) {
        st.execute("CREATE TABLE alias_rows(Id TEXT,BaseNpcId TEXT,Rank TEXT)");
        st.execute("INSERT INTO alias_rows VALUES('FixtureBoss','FixtureWolf','BOSS'),"
            + "('FixtureBoth','FixtureWolf','BOSS')");
        if (mode.equals("view")) {
          st.execute("CREATE VIEW NamedNpc AS SELECT * FROM alias_rows");
        } else if (mode.equals("table")) {
          st.execute("ALTER TABLE alias_rows RENAME TO NamedNpc");
        } else {
          throw new IllegalArgumentException("mode must be absent, table or view");
        }
      }
    }
  }

  private static void expect(NpcCombatStatsResolver catalog, String name, String rank, int level, long hp) {
    var s = catalog.get(name).orElseThrow();
    require(s.maxHp() == hp && s.actor().level() == level && s.actor().rank().equals(rank), name);
    require(s.actor().stats().get("AttackPower") > 0, "missing native attack " + name);
    require(catalog.get(name).orElseThrow() == s, "room cache " + name);
    System.out.println("resolved " + name + " " + rank + " " + level + " " + hp
        + " " + new TreeMap<>(s.actor().stats()));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
