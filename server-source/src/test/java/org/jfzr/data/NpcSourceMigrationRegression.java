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
    if (args.length == 1 && args[0].equals("--experience-ignored-write")) {
      checkExperienceRestore(Files.createTempDirectory("npc-xp-ignored-write-"));
      return;
    }
    if (args.length == 2 && args[0].equals("--cold-vital-fault")) {
      coldVitalFault(Files.createTempDirectory("npc-cold-vital-proof-"), args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--cold-loot-fault")) {
      coldLootFault(Files.createTempDirectory("npc-cold-loot-proof-"), args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--retire-fault")) {
      retirementFault(Files.createTempDirectory("npc-retirement-proof-"), args[1]);
      return;
    }
    if (args.length == 0) {
      run(Files.createTempDirectory("npc-source-fixture-"));
      return;
    }
    if (args.length == 2 && args[0].equals("--fresh-static-experience")) {
      Path destination = Path.of("fresh-static-experience.sqlite");
      Files.createFile(destination);
      try (var database = new Database(destination.toString())) {
        MonsterExperienceMigration.apply(database, args[1]);
      }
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
    checkExperienceRestore(temp);
    System.out.println("PASS NPC source ownership, missing derived-table recovery and marked replay");
  }

  private static void seedColdVital(Path root, Statement sql) throws Exception {
    write(root, "Common/Script/Formula/NpcStatus.lua",
        "NpcStatus[\"MaxHp\"][1].Basis=100; NpcStatus[\"MaxHp\"][2].Basis=200;"
            + " NpcStatus[\"MaxHp\"][\"NORMAL\"]=1;");
    write(root, "Common/Script/Formula/UpdateStatus.lua", "actor:SetMaxHp(stat * 0.5)");
    write(root, "Common/Database/a.xml", definitions("12", false));
    write(root, "Common/Database/b.xml", definitions("91", true));
    seed(sql);
    for (String ddl : new String[]{
        "CREATE TABLE npc_vital_import(source TEXT PRIMARY KEY)",
        "CREATE TABLE npc_vital_level(level INTEGER,kind TEXT,value REAL,PRIMARY KEY(level,kind))",
        "CREATE TABLE npc_vital_class(class_type TEXT PRIMARY KEY,rate REAL)",
        "CREATE TABLE npc_vital_default(npc_id TEXT PRIMARY KEY,hit_counter REAL,absolute_hp REAL,hp_rate REAL,little_hp INTEGER,source TEXT)",
        "CREATE TABLE npc_vital_race(race_id TEXT PRIMARY KEY,hp_rate REAL)",
        "CREATE TABLE npc_vital_policy(key TEXT PRIMARY KEY,value REAL)"
    }) {
      sql.execute(ddl);
    }
    sql.execute("INSERT INTO npc_vital_level VALUES(1,'Basis',75)");
  }

  private static void coldVitalFault(Path root, String fault) throws Exception {
    try (var database = new Database(root.resolve("vital.sqlite").toString());
        var connection = database.open(); var sql = connection.createStatement()) {
      seedColdVital(root, sql);
      String table = switch (fault) {
        case "level" -> "npc_vital_level";
        case "class" -> "npc_vital_class";
        case "default" -> "npc_vital_default";
        case "race" -> "npc_vital_race";
        case "policy" -> "npc_vital_policy";
        case "marker" -> "npc_vital_import";
        default -> throw new IllegalArgumentException(fault);
      };
      sql.execute("CREATE TRIGGER vital_fixture BEFORE INSERT ON " + table
          + (fault.equals("level") ? " WHEN NEW.level=2" : "")
          + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        NpcVitalMigration.apply(database, root.toString());
        throw new AssertionError("Missing cold vital write reported success: " + fault);
      } catch (IllegalStateException expected) {
        requireRetirement(expected.getCause() instanceof java.sql.SQLException, expected.toString());
      }
      for (String name : new String[]{"npc_vital_import", "npc_vital_class",
          "npc_vital_default", "npc_vital_race", "npc_vital_policy"}) {
        expect(sql, "SELECT count(*) FROM " + name, "0");
      }
      expect(sql, "SELECT count(*) FROM npc_vital_level", "1");
      expect(sql, "SELECT value FROM npc_vital_level WHERE level=1", "75.0");
      sql.execute("DROP TRIGGER vital_fixture");
      verifyColdVitalRetry(database, root, sql);
      System.out.println("PASS ordinary cold vital abort preserves local data and exact retry: " + fault);
    }
  }

  private static void verifyColdVitalRetry(Database database, Path root, Statement sql) throws Exception {
    NpcVitalMigration.apply(database, root.toString());
    NpcVitalMigration.apply(database, root.toString());
    expect(sql, "SELECT count(*) FROM npc_vital_import", "1");
    expect(sql, "SELECT value FROM npc_vital_level WHERE level=1", "75.0");
    expect(sql, "SELECT value FROM npc_vital_level WHERE level=2", "200.0");
    expect(sql, "SELECT count(*) FROM npc_vital_class", "1");
    expect(sql, "SELECT count(*) FROM npc_vital_default", "2");
    expect(sql, "SELECT count(*) FROM npc_vital_race", "2");
    expect(sql, "SELECT value FROM npc_vital_policy", "0.5");
  }

  private static void seedColdLoot(Path root, Statement sql) throws Exception {
    write(root, "Common/Script/Formula/NpcStatus.lua",
        "NpcStatus[\"Gold\"].Basis=12; NpcStatus[\"Gold\"].Increment=4;");
    write(root, "Common/Database/DropRuleInfos.xml",
        "<db><ItemDropRuleInfos><item value='/Database/rules.xml'/></ItemDropRuleInfos></db>");
    write(root, "Common/Database/rules.xml",
        "<db><item type='Apple::Sdb::ItemDropRule'><DropRuleName value='r'/><Difficulty value='n'/>"
            + "<Rank value='small'/></item></db>");
    write(root, "Common/Database/Rank/Ranks.xml",
        "<db><item type='Apple::Sdb::Rank'><Id value='small'/><ItemDropCount value='1'/></item></db>");
    write(root, "Common/Database/a.xml", definitions("12", false));
    write(root, "Common/Database/b.xml", definitions("91", true));
    seed(sql);
    for (String ddl : new String[]{
        "CREATE TABLE monster_loot_import(source TEXT PRIMARY KEY)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT,source TEXT,PRIMARY KEY(rule_id,difficulty,rank))",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER,drop_count INTEGER)"
    }) {
      sql.execute(ddl);
    }
    sql.execute("INSERT INTO monster_loot_gold VALUES('Basis',77)");
  }

  private static void coldLootFault(Path root, String fault) throws Exception {
    try (var database = new Database(root.resolve("cold.sqlite").toString());
        var connection = database.open(); var sql = connection.createStatement()) {
      seedColdLoot(root, sql);
      String target = switch (fault) {
        case "rule" -> "monster_loot_rule";
        case "drop" -> "monster_loot_npc";
        case "npc" -> "monster_loot_npc_definition";
        case "gold" -> "monster_loot_gold";
        case "rank" -> "monster_loot_rank";
        case "marker" -> "monster_loot_import";
        default -> throw new IllegalArgumentException(fault);
      };
      sql.execute("CREATE TRIGGER cold_fixture BEFORE INSERT ON " + target
          + (fault.equals("gold") ? " WHEN NEW.key='Increment'" : "")
          + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        MonsterLootMigration.apply(database, root.toString());
        throw new AssertionError("Missing cold loot write reported success: " + fault);
      } catch (IllegalStateException expected) {
        requireRetirement(expected.getCause() instanceof java.sql.SQLException, expected.toString());
      }
      assertColdLootRollback(sql);
      sql.execute("DROP TRIGGER cold_fixture");
      MonsterLootMigration.apply(database, root.toString());
      MonsterLootMigration.apply(database, root.toString());
      expect(sql, "SELECT count(*) FROM monster_loot_import", "1");
      expect(sql, "SELECT count(*) FROM monster_loot_rule", "1");
      expect(sql, "SELECT count(*) FROM monster_loot_npc", "2");
      expect(sql, "SELECT count(*) FROM monster_loot_npc_definition", "2");
      expect(sql, "SELECT value FROM monster_loot_gold WHERE key='Basis'", "77.0");
      expect(sql, "SELECT value FROM monster_loot_gold WHERE key='Increment'", "4.0");
      expect(sql, "SELECT count(*) FROM monster_loot_rank", "1");
      System.out.println("PASS ordinary cold loot abort preserves local data and exact retry: " + fault);
    }
  }

  private static void assertColdLootRollback(Statement sql) throws Exception {
    for (String table : new String[]{"monster_loot_import", "monster_loot_rule",
        "monster_loot_npc", "monster_loot_npc_definition", "monster_loot_rank"}) {
      expect(sql, "SELECT count(*) FROM " + table, "0");
    }
    expect(sql, "SELECT count(*) FROM monster_loot_gold", "1");
    expect(sql, "SELECT value FROM monster_loot_gold WHERE key='Basis'", "77.0");
    expect(sql, "SELECT count(*) FROM sqlite_schema WHERE name='monster_ground_loot'", "0");
  }

  private static void retirementFault(Path root, String fault) throws Exception {
    writeLootCatalog(root);
    try (var database = new Database(root.resolve("retire.sqlite").toString());
        var connection = database.open(); var sql = connection.createStatement()) {
      prepareRetirement(sql, root);
      String trigger = prepareRetirementFault(sql, fault);
      String previous = retirementSnapshot(sql);
      try {
        MonsterLootCatalogMigration.apply(database, root.toString());
        throw new AssertionError("false successful NPC retirement " + fault + " " + retirementSnapshot(sql));
      } catch (IllegalStateException expected) {
        requireRetirement(expected.getCause() instanceof java.sql.SQLException, expected.toString());
      }
      requireRetirement(retirementSnapshot(sql).equals(previous), "retirement failed to roll back");
      if (trigger == null) {
        sql.executeUpdate("DELETE FROM monster_loot_npc_retired WHERE npc_id='old'");
      } else {
        sql.execute("DROP TRIGGER retirement_fault");
      }
      MonsterLootCatalogMigration.apply(database, root.toString());
      expect(sql, "SELECT count(*) FROM monster_loot_npc WHERE npc_id='old'", "0");
      expect(sql, "SELECT count(*) FROM monster_loot_npc_retired WHERE npc_id='old'", "1");
      expect(sql, "SELECT definition_xml FROM monster_loot_npc WHERE npc_id='edited'", "local administrator");
      expect(sql, "SELECT count(*) FROM monster_loot_npc WHERE npc_id='new'", "1");
      expect(sql, "SELECT count(*) FROM monster_loot_import", "1");
      String recovered = retirementSnapshot(sql);
      MonsterLootCatalogMigration.apply(database, root.toString());
      requireRetirement(retirementSnapshot(sql).equals(recovered), "repeat changed retired definitions");
      System.out.println("PASS ordinary NPC catalog retirement rollback, exact archive and marked replay "
          + fault);
    }
  }

  private static void writeLootCatalog(Path root) throws Exception {
    String prefix = "Common/Database/";
    write(root, prefix + "DBList.xml", """
        <db><DatabaseList><CategoryDropInfoPath value="/Database/category_CN.xml"/>
        <NpcDropInfoListFilePath value="/Database/drop-list.xml"/></DatabaseList></db>
        """);
    write(root, prefix + "drop-list.xml", """
        <db><NpcDropInfoList><item value="/Database/active.xml"/></NpcDropInfoList></db>
        """);
    write(root, prefix + "category_CN.xml", """
        <db><item type="Apple::Sdb::CategoryDropInfo"><Id value="ordinary-category"/></item></db>
        """);
    String item = "<item type=\"Apple::Sdb::NpcDropInfo\"><Id value=\"%s\"/></item>";
    write(root, prefix + "inactive.xml", "<db>" + item.formatted("old") + item.formatted("edited") + "</db>");
    write(root, prefix + "active.xml", "<db>" + item.formatted("new") + "</db>");
  }

  private static void prepareRetirement(Statement sql, Path root) throws Exception {
    sql.execute("CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY)");
    sql.execute("CREATE TABLE monster_loot_import(source TEXT PRIMARY KEY)");
    sql.execute("CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)");
    sql.execute("CREATE TABLE monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)");
    sql.execute("""
        CREATE TABLE monster_loot_npc_retired(npc_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT,reason TEXT)
        """);
    var doc = org.jfzr.data.dao.QuestRulesDao.document(root.resolve("Common/Database/inactive.xml"));
    var item = (org.w3c.dom.Element) doc.getElementsByTagName("item").item(0);
    String xml = org.jfzr.data.dao.QuestRulesDao.xml(item);
    try (var insert = sql.getConnection().prepareStatement("INSERT INTO monster_loot_npc VALUES('old',?,'inactive.xml')")) {
      insert.setString(1, xml);
      insert.executeUpdate();
    }
    sql.execute("INSERT INTO monster_loot_npc VALUES('edited','local administrator','inactive.xml')");
  }

  private static String prepareRetirementFault(Statement sql, String fault) throws Exception {
    if (fault.equals("archive-conflict")) {
      sql.execute("INSERT INTO monster_loot_npc_retired VALUES('old','different','inactive.xml','existing')");
      return null;
    }
    String operation = switch (fault) {
      case "archive-ignore" -> "INSERT ON monster_loot_npc_retired";
      case "delete-ignore" -> "DELETE ON monster_loot_npc";
      case "marker-ignore" -> "INSERT ON monster_loot_import";
      default -> throw new IllegalArgumentException(fault);
    };
    sql.execute("CREATE TRIGGER retirement_fault BEFORE " + operation + " BEGIN SELECT RAISE(IGNORE); END");
    return operation;
  }

  private static String retirementSnapshot(Statement sql) throws Exception {
    try (var row = sql.executeQuery("""
        SELECT (SELECT count(*) FROM monster_loot_npc)||':'||
          (SELECT count(*) FROM monster_loot_npc_retired)||':'||
          (SELECT count(*) FROM monster_loot_category)||':'||
          (SELECT count(*) FROM monster_loot_import)
        """)) {
      row.next();
      return row.getString(1);
    }
  }

  private static void requireRetirement(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void checkExperienceRestore(Path temp) throws Exception {
    Path root = Files.createDirectory(temp.resolve("experience-restore"));
    Path lua = write(root, "Common/Script/Formula/NpcStatus.lua",
        "NpcStatus[\"Exp\"][1]=81;\nNpcStatus[\"Exp\"][2]=100;\n"
        + "NpcStatus[\"Exp\"].EliteRate=2.5;\n");
    Path info = write(root, "Common/Database/GeneralInfo_CN.xml", """
        <db><GeneralInfo><StageLevelDiffExpRates><item><LevelDiffRange value="(-5, 5)"/>
        <Slope value="0"/><Intercept value="1"/></item></StageLevelDiffExpRates>
        <StageLevelDiffExpRateLimit value="(0, 1)"/><StageLevelDiffExpLimit value="(1, 200)"/>
        <DeadPlayerGetExpRate value="0.25"/></GeneralInfo></db>
        """);
    try (var database = new Database(root.resolve("experience.sqlite").toString());
         var connection = database.open(); var sql = connection.createStatement()) {
      MonsterExperienceMigration.apply(database, root.toString());
      expect(sql, "SELECT base_exp FROM monster_exp_curve WHERE level=1", "81");
      sql.executeUpdate("UPDATE monster_exp_curve SET base_exp=75 WHERE level=1");
      sql.executeUpdate("INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,"
          + "npc_serial,npc_id,npc_level,amount,reason) VALUES(7,'test','stage','room',1,'npc',1,81,'test')");
      sql.executeUpdate("DROP TABLE monster_exp_level_diff");
      Path unavailable = Files.move(info, info.resolveSibling("GeneralInfo.away"));
      expectExperienceSourceFailure(database, root, null);
      expect(sql, "SELECT count(*) FROM sqlite_schema WHERE name='monster_exp_level_diff'", "0");
      Files.move(unavailable, info);
      sql.executeUpdate("CREATE TRIGGER stop_test_xp BEFORE INSERT ON monster_exp_multiplier"
          + " WHEN NEW.name='ELITE' BEGIN SELECT RAISE(ROLLBACK,'XP rule write fixture'); END");
      expectExperienceSourceFailure(database, root, "XP rule write fixture");
      expect(sql, "SELECT count(*) FROM sqlite_schema WHERE name='monster_exp_level_diff'", "0");
      sql.executeUpdate("DROP TRIGGER stop_test_xp");
      sql.executeUpdate("DELETE FROM monster_exp_multiplier WHERE kind='RANK' AND name='ELITE'");
      sql.executeUpdate("CREATE TRIGGER skip_fixture_xp BEFORE INSERT ON monster_exp_multiplier"
          + " WHEN NEW.name='ELITE' BEGIN SELECT RAISE(IGNORE); END");
      expectExperienceSourceFailure(database, root, null);
      expect(sql, "SELECT count(*) FROM sqlite_schema WHERE name='monster_exp_level_diff'", "0");
      expect(sql, "SELECT count(*) FROM monster_exp_multiplier WHERE name='ELITE'", "0");
      sql.executeUpdate("DROP TRIGGER skip_fixture_xp");
      MonsterExperienceMigration.apply(database, root.toString());
      expect(sql, "SELECT intercept FROM monster_exp_level_diff WHERE min_difference=-5", "1.0");
      expect(sql, "SELECT multiplier FROM monster_exp_multiplier WHERE name='ELITE'", "2.5");
      expect(sql, "SELECT base_exp FROM monster_exp_curve WHERE level=1", "75");
      expect(sql, "SELECT count(*) FROM monster_exp_death", "1");
      expect(sql, "SELECT count(*) FROM monster_exp_import", "1");
      sql.executeUpdate("DROP TABLE monster_exp_death");
      Files.delete(lua);
      Files.delete(info);
      MonsterExperienceMigration.apply(database, root.toString());
      expect(sql, "SELECT count(*) FROM monster_exp_death", "0");
      expect(sql, "SELECT base_exp FROM monster_exp_curve WHERE level=1", "75");
    }
    System.out.println("PASS recovered XP rules, rolled back unreadable source, retained local XP and death");
  }

  private static void expectExperienceSourceFailure(Database database, Path root, String primary) {
    try {
      MonsterExperienceMigration.apply(database, root.toString());
      throw new AssertionError("XP rule restore falsely reported complete");
    } catch (IllegalStateException failure) {
      Throwable cause = failure.getCause();
      if (cause == null) {
        throw failure;
      }
      if (primary != null && (!cause.getMessage().contains(primary) || cause.getSuppressed().length != 1)) {
        throw new AssertionError("Primary rule write or secondary rollback lost", failure);
      }
    }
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
