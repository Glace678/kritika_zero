/* 【模块职责】验证生命、种族和掉落索引的首文件归属、数值与导入标记。
 * 【上游入口与下游输出】PhaseBSdbDropRegression 在独立临时数据库运行；不打开游戏母库。
 * 【线程模型与不变量】按 row_id 选择文件；重试已有导入标记时不应再次读 XML 或替换管理员值。
 * 【安全修改指南】普通 main 只处理本次新建的测试目录，真实静态抽样入口要求专用测试标记。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;

public final class NpcSourceMigrationRegression {
  private NpcSourceMigrationRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      run(Files.createTempDirectory("npc-source-fixture-"));
      return;
    }
    if (args.length != 2 || !args[0].equals("--projected-static")) {
      throw new IllegalArgumentException("Expected --projected-static RESOURCE_ROOT");
    }
    Path file = Path.of("projected-npc-sources.sqlite");
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException("Missing private static test projection");
    }
    try (var database = new Database(file.toString());
         var connection = database.open(); var check = connection.createStatement()) {
      expect(check, "SELECT marker FROM owned_npc_projection", "owned-static-only-v1");
      migrate(database, Path.of(args[1]));
    }
  }

  public static void run(Path temp) throws Exception {
    Path root = Files.createDirectory(temp.resolve("npc-source-ownership"));
    write(root, "Common/Script/Formula/NpcStatus.lua",
        "NpcStatus[\"MaxHp\"][1].Basis=100; NpcStatus[\"Gold\"].Basis=12;");
    write(root, "Common/Script/Formula/UpdateStatus.lua", "actor:SetMaxHp(stat * 0.5)");
    write(root, "Common/Database/DropRuleInfos.xml", "<db><ItemDropRuleInfos/></db>");
    write(root, "Common/Database/Rank/Ranks.xml", "<db/>");
    Path a = write(root, "Common/Database/a.xml", definitions("12", false));
    Path b = write(root, "Common/Database/b.xml", definitions("91", true));
    try (var database = new Database(root.resolve("fixture.sqlite").toString());
         var connection = database.open(); var sql = connection.createStatement()) {
      seed(sql);
      migrate(database, root);
      expect(sql, "SELECT absolute_hp||':'||little_hp||':'||source FROM npc_vital_default"
          + " WHERE npc_id='shared'", "12.0:0:a.xml");
      expect(sql, "SELECT absolute_hp||':'||little_hp||':'||source FROM npc_vital_default"
          + " WHERE npc_id='other'", "91.0:1:b.xml");
      expect(sql, "SELECT hp_rate FROM npc_vital_race WHERE race_id='shared'", "12.0");
      expect(sql, "SELECT hp_rate FROM npc_vital_race WHERE race_id='other'", "91.0");
      expect(sql, "SELECT source FROM monster_loot_npc WHERE npc_id='shared'", "a.xml");
      expect(sql, "SELECT source FROM monster_loot_npc_definition WHERE npc_id='other'", "b.xml");
      expect(sql, "SELECT count(*) FROM monster_loot_npc_definition", "2");
      sql.executeUpdate("UPDATE npc_vital_default SET absolute_hp=75 WHERE npc_id='shared'");
      sql.executeUpdate("INSERT INTO monster_loot_death VALUES(7,'private-demo','room',1,'shared')");
      sql.executeUpdate("DROP TABLE npc_vital_race");
      sql.executeUpdate("DROP TABLE monster_loot_npc");
      migrate(database, root);
      expect(sql, "SELECT hp_rate FROM npc_vital_race WHERE race_id='shared'", "12.0");
      expect(sql, "SELECT source FROM monster_loot_npc WHERE npc_id='shared'", "a.xml");
      expect(sql, "SELECT absolute_hp FROM npc_vital_default WHERE npc_id='shared'", "75.0");
      expect(sql, "SELECT count(*) FROM monster_loot_death", "1");
      sql.executeUpdate("DROP TABLE monster_ground_status");
      Files.delete(a);
      Files.delete(b);
      migrate(database, root);
      expect(sql, "SELECT count(*) FROM sqlite_schema WHERE name='monster_ground_status'", "1");
      expect(sql, "SELECT absolute_hp FROM npc_vital_default WHERE npc_id='shared'", "75.0");
    }
    System.out.println("PASS NPC source ownership, missing derived-table recovery and marked replay");
  }

  private static void migrate(Database database, Path root) {
    NpcVitalMigration.apply(database, root.toString());
    MonsterLootMigration.apply(database, root.toString());
  }

  private static void seed(Statement sql) throws Exception {
    for (String table : new String[]{"Npc", "RaceInfo", "NpcDropInfo"}) {
      sql.execute("CREATE TABLE " + table + "(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " src_file TEXT, _parent_type TEXT)");
      sql.execute("INSERT INTO " + table + " VALUES(1,'shared','a.xml',''),"
          + "(2,'shared','b.xml',''),(3,'other','b.xml','')");
    }
  }

  private static String definitions(String hp, boolean extra) {
    return "<db>" + definition("shared", hp, extra)
        + (extra ? definition("other", hp, true) : "") + "</db>";
  }

  private static String definition(String id, String hp, boolean little) {
    String field = "<Id value='" + id + "'/>";
    return "<item type='Apple::Sdb::Npc'>" + field
        + "<DefaultStatus>" + pair("HasLittleHp", Boolean.toString(little)) + "</DefaultStatus>"
        + "<AbsoulteStatusValue>" + pair("MaxHp", hp) + "</AbsoulteStatusValue>"
        + "<StatusIncreaseRate>" + pair("MaxHp", hp) + "</StatusIncreaseRate></item>"
        + "<item type='Apple::Sdb::NpcDropInfo'>" + field + "</item>";
  }

  private static String pair(String key, String value) {
    return "<entry type='pair'><key value='" + key + "'/><value value='" + value + "'/></entry>";
  }

  private static Path write(Path root, String relative, String text) throws Exception {
    Path target = root.resolve(relative);
    Files.createDirectories(target.getParent());
    return Files.writeString(target, text);
  }

  private static void expect(Statement sql, String query, String expected) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      if (!rows.next() || !expected.equals(rows.getString(1))) {
        throw new AssertionError("Unexpected result for " + query + "; expected " + expected);
      }
    }
  }
}
