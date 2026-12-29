/* 【模块职责】在自建明文关卡源之间切换版本，核对导入收据。
 * 【上游入口与下游输出】由 RuleSubtreesRegression 调用；只写临时 SQLite 和两个测试文件。
 * 【线程模型与不变量】无账号，不连服务端；同一事务在第一份文件结束后替换第二份。
 * 【安全修改指南】不要用真实角色库；保留“实际解析字节、人工规则不覆盖、复跑不重导”三个断言。
 */
package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import org.sqlite.Function;

final class StageRuleSourceRace {
  private StageRuleSourceRace() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--quick-service-receipt".equals(args[0])) {
      quickServiceReceipt(Path.of(args[1]), args[2]);
      return;
    }
    if (args.length == 3 && "--quick-service-real".equals(args[0])) {
      quickServiceReal(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    if (args.length == 3 && "--ordinary-static-row-receipt".equals(args[0])) {
      ordinaryRowReceipt(Path.of(args[1]), args[2]);
      System.out.println("ordinary stage static rule receipts rollback and exact retry: " + args[2]);
      return;
    }
    if (args.length == 3 && "--ignored-import-receipt".equals(args[0])) {
      ignoredReceipt(Path.of(args[1]), args[2]);
      System.out.println("durable stage rules and stamp on " + args[2] + ": rollback, repair, replay");
      return;
    }
    if (args.length == 2 && "--same-time-replacement".equals(args[0])) {
      verify(Path.of(args[1]));
      System.out.println("same-time source replacement and administrator rule preserved");
      return;
    }
    if (args.length != 3 || !"--static-source-catalog".equals(args[0])) {
      throw new IllegalArgumentException("Pass a fresh projected catalog or the same-time fixture directory");
    }
    Path root = Path.of(args[1]).toRealPath();
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + Path.of(args[2]))) {
      expect(value(connection, "SELECT COUNT(*) FROM gameplay_import_state").equals("0"), "new static catalog required");
      connection.setAutoCommit(false);
      int cold = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      connection.commit();
      long start = System.nanoTime();
      int unchanged = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      connection.commit();
      long ns = System.nanoTime() - start;
      expect(cold > 0 && unchanged == 0, "expected one source import and an unchanged warm catalog");
      System.out.printf("catalog sources=%d unchanged=%d warm_ns=%d%n", cold, unchanged, ns);
    }
  }

  static void verify(Path folder) throws Exception {
    replacement(folder.resolve("rule-race"), 0);
    replacement(folder.resolve("rule-race-parallel"), 6);
    ignoredReceipt(folder.resolve("absent-stamp"), "INSERT");
    ignoredReceipt(folder.resolve("unchanged-stamp"), "UPDATE");
  }

  private static void quickSchema(Connection connection) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
    }
  }

  private static void quickServiceReceipt(Path folder, String fault) throws Exception {
    Path resource = folder.resolve("resource");
    Path root = Files.createDirectories(resource.resolve("Common/Database"));
    Path file = root.resolve("GeneralInfo_CN.xml");
    String source = "<root><QuickServiceNpcId value='FixtureQuick'/></root>";
    Files.writeString(file, fault.equals("blank") ? source.replace("FixtureQuick", " ") : source);
    try (var db = new Database(folder.resolve("quick-only.sqlite").toString());
        var connection = db.open(); var sql = connection.createStatement()) {
      quickSchema(connection);
      if (fault.equals("admin")) {
        sql.execute("INSERT INTO gameplay_setting VALUES('stage.quick_service_npc','custom','local')");
        StageProgressMigration.apply(db, resource.toString());
        expect(value(connection, "SELECT value||':'||source FROM gameplay_setting").equals("custom:local"),
            "local setting overwritten");
      } else {
        if (!fault.equals("blank")) {
          sql.execute("CREATE TRIGGER fixture_quick " + quickFault(fault));
        }
        expectQuickFailure(db, resource, fault);
        expect(value(connection, "SELECT count(*) FROM gameplay_setting").equals("0"),
            "setting escaped rollback");
        expect(value(connection, "SELECT count(*) FROM sqlite_schema WHERE name='character_stage_clear'").equals("0"),
            "history structure escaped rollback");
        if (fault.equals("blank")) {
          Files.writeString(file, source);
        } else {
          sql.execute("DROP TRIGGER fixture_quick");
        }
        StageProgressMigration.apply(db, resource.toString());
        StageProgressMigration.apply(db, resource.toString());
        expect(value(connection, "SELECT value||':'||source FROM gameplay_setting")
            .equals("FixtureQuick:GeneralInfo_CN.xml/QuickServiceNpcId"), "exact retry");
      }
    }
    System.out.println("PASS quick-service NPC ordinary source and rollback/retry: " + fault);
  }

  private static void expectQuickFailure(Database db, Path root, String fault) {
    try {
      StageProgressMigration.apply(db, root.toString());
      throw new AssertionError("Incomplete quick-service NPC definition reported success: " + fault);
    } catch (IllegalStateException failure) {
      if (fault.equals("blank")) {
        expect(failure.getCause() instanceof IllegalStateException, "wrong invalid source cause");
      } else {
        expect(failure.getCause() instanceof java.sql.SQLException, "wrong write failure cause");
      }
    }
  }

  private static String quickFault(String fault) {
    return switch (fault) {
      case "ignored" -> "BEFORE INSERT ON gameplay_setting BEGIN SELECT RAISE(IGNORE); END";
      case "rewritten-value" -> "AFTER INSERT ON gameplay_setting "
          + "BEGIN UPDATE gameplay_setting SET value='bad' WHERE key=NEW.key; END";
      case "rewritten-source" -> "AFTER INSERT ON gameplay_setting "
          + "BEGIN UPDATE gameplay_setting SET source='bad' WHERE key=NEW.key; END";
      default -> throw new IllegalArgumentException(fault);
    };
  }

  private static void quickServiceReal(Path resource, Path folder) throws Exception {
    Files.createDirectories(folder);
    try (var db = new Database(folder.resolve("quick-real-only.sqlite").toString());
        var connection = db.open()) {
      quickSchema(connection);
      StageProgressMigration.apply(db, resource.toString());
      StageProgressMigration.apply(db, resource.toString());
      expect(value(connection, "SELECT value||':'||source FROM gameplay_setting")
          .equals("Yolana_QuickService:GeneralInfo_CN.xml/QuickServiceNpcId"),
          "actual original quick-service definition differs");
      System.out.println("PASS original quick-service NPC source Yolana_QuickService, replay unchanged");
    }
  }

  private static void ignoredReceipt(Path folder, String operation) throws Exception {
    if (!operation.equals("INSERT") && !operation.equals("UPDATE")) {
      throw new IllegalArgumentException("Use INSERT or UPDATE");
    }
    Path resources = folder.resolve("resource");
    Path root = Files.createDirectories(resources.resolve("Common/Database"));
    Files.writeString(root.resolve("GeneralInfo.xml"), "<root/>");
    Files.writeString(root.resolve("Z.xml"), stageRules(false));
    try (var db = new Database(folder.resolve("owned-rules.db").toString());
        var connection = db.open(); var statement = connection.createStatement()) {
      schema(connection);
      boolean previous = operation.equals("UPDATE");
      if (previous) {
        StageLicenseRulesImporter.apply(db, resources.toString());
        Files.writeString(root.resolve("Z.xml"), stageRules(true));
      }
      statement.execute("CREATE TRIGGER omit_stamp BEFORE " + operation + " ON gameplay_import_state "
          + "WHEN NEW.source LIKE '%:Z.xml' BEGIN SELECT RAISE(IGNORE); END");
      try {
        StageLicenseRulesImporter.apply(db, resources.toString());
        throw new AssertionError("ignored " + operation + " stamp was reported as an imported source");
      } catch (IllegalStateException failure) {
        expect(failure.getCause() instanceof java.sql.SQLException
            && failure.getCause().getMessage().contains("No import receipt"), "missing primary receipt error");
      }
      String row = "SELECT COUNT(*) FROM stage_difficulty_rule WHERE difficulty='"
          + (previous ? "EASY" : "NORMAL") + "'";
      String stamps = "SELECT COUNT(*) FROM gameplay_import_state";
      expect(value(connection, row).equals("0"), "a rule escaped the failed transaction");
      expect(value(connection, stamps).equals(previous ? "2" : "0"), "partial import receipt");
      statement.execute("DROP TRIGGER omit_stamp");
      StageLicenseRulesImporter.apply(db, resources.toString());
      expect(value(connection, row).equals("1") && value(connection, stamps).equals("2"),
          "repair did not persist");
      expect(value(connection, "SELECT rule_value FROM stage_difficulty_rule WHERE difficulty='HARD'")
          .equals("CUSTOM"), "administrator rule was overwritten");
      connection.setAutoCommit(false);
      int reread = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      expect(reread == 0, "replay imported again");
      connection.commit();
    }
  }

  private static void ordinaryRowReceipt(Path folder, String fault) throws Exception {
    Path resources = folder.resolve("resource");
    Path root = Files.createDirectories(resources.resolve("Common/Database"));
    Files.writeString(root.resolve("Z.xml"), stageRules(false));
    Files.writeString(root.resolve("GeneralInfo.xml"), """
        <root><DefaultLicenses><item><StageId value='S'/><Difficulty value='NORMAL'/>
        </item></DefaultLicenses></root>
        """);
    Files.writeString(root.resolve("Quest.xml"), """
        <root><item type='Fixture::Quest'><Id value='Q'/><AcceptReward>
        <LicensesToGive><item type='pair'><key value='S'/><value value='NORMAL'/></item>
        </LicensesToGive></AcceptReward></item></root>
        """);
    try (var db = new Database(folder.resolve("ordinary-static.sqlite").toString());
        var connection = db.open();
        var statement = connection.createStatement()) {
      schema(connection);
      statement.execute("INSERT INTO Quest VALUES(1,'Q','Quest.xml')");
      statement.execute("CREATE TRIGGER fixture_static " + ordinaryFault(fault));
      expectOrdinaryWriteFailure(db, resources, fault);
      expect(value(connection, "SELECT COUNT(*) FROM gameplay_import_state").equals("0"),
          "import marker escaped rollback");
      expect(value(connection, "SELECT COUNT(*) FROM stage_difficulty_rule").equals("1"),
          "partial new stage rules escaped rollback");
      expect(value(connection, "SELECT COUNT(*) FROM quest_stage_license_reward").equals("0"),
          "partial quest rule escaped rollback");
      expect(value(connection, "SELECT COUNT(*) FROM stage_default_license").equals("0"),
          "partial default rule escaped rollback");
      statement.execute("DROP TRIGGER fixture_static");
      StageLicenseRulesImporter.apply(db, resources.toString());
      StageLicenseRulesImporter.apply(db, resources.toString());
      verifyOrdinaryRows(connection);
    }
  }

  private static String ordinaryFault(String fault) {
    return switch (fault) {
      case "difficulty-ignored" -> "BEFORE INSERT ON stage_difficulty_rule "
          + "WHEN NEW.difficulty='NORMAL' BEGIN SELECT RAISE(IGNORE); END";
      case "difficulty-rewritten" -> "AFTER INSERT ON stage_difficulty_rule "
          + "WHEN NEW.difficulty='NORMAL' BEGIN UPDATE stage_difficulty_rule SET rule_value='bad' "
          + "WHERE stage_id=NEW.stage_id AND difficulty=NEW.difficulty; END";
      case "quest-ignored" -> "BEFORE INSERT ON quest_stage_license_reward "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "default-ignored" -> "BEFORE INSERT ON stage_default_license "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "stamp-rewritten" -> "AFTER INSERT ON gameplay_import_state WHEN NEW.source LIKE '%:Z.xml' "
          + "BEGIN UPDATE gameplay_import_state SET stamp='bad' WHERE source=NEW.source; END";
      default -> throw new IllegalArgumentException(fault);
    };
  }

  private static void expectOrdinaryWriteFailure(Database db, Path resources, String fault) {
    try {
      StageLicenseRulesImporter.apply(db, resources.toString());
      throw new AssertionError("Incomplete ordinary static row reported success: " + fault);
    } catch (IllegalStateException failure) {
      expect(failure.getCause() instanceof java.sql.SQLException, "wrong primary cause");
    }
  }

  private static void verifyOrdinaryRows(Connection connection) throws Exception {
    expect(value(connection, "SELECT COUNT(*) FROM gameplay_import_state").equals("3"),
        "source receipt count");
    expect(value(connection, "SELECT rule_value FROM stage_difficulty_rule WHERE difficulty='NORMAL'")
        .equals("ordinary"), "ordinary difficulty was not persisted exactly");
    expect(value(connection, "SELECT rule_value FROM stage_difficulty_rule WHERE difficulty='HARD'")
        .equals("CUSTOM"), "administrator rule overwritten");
    expect(value(connection, "SELECT COUNT(*) FROM quest_stage_license_reward WHERE "
        + "quest_id='Q' AND event='ACCEPT' AND stage_id='S' AND difficulty='NORMAL'").equals("1"),
        "quest row missing or duplicated");
    expect(value(connection, "SELECT COUNT(*) FROM stage_default_license WHERE "
        + "class_code='' AND stage_id='S' AND difficulty='NORMAL'").equals("1"),
        "default row missing or duplicated");
  }

  private static String stageRules(boolean easy) {
    String normal = "<item type='pair'><key value='NORMAL'/><value value='ordinary'/></item>";
    String extra = easy ? "<item type='pair'><key value='EASY'/><value value='second'/></item>" : "";
    return "<root><item type='Fixture::StageInfo'><Id value='S'/><DifficultyInfos>"
        + normal + extra + "</DifficultyInfos></item></root>";
  }

  private static void replacement(Path fixture, int extraSources) throws Exception {
    Path root = Files.createDirectory(fixture).toRealPath();
    Path later = root.resolve("Z.xml");
    Files.writeString(root.resolve("GeneralInfo.xml"), "<root/>");
    String template = "<root><item type='Fixture::StageInfo'><Id value='S'/><DifficultyInfos>"
        + "<item type='pair'><key value='NORMAL'/><value value='OLD'/></item>"
        + "<item type='pair'><key value='HARD'/><value value='HISTORICAL'/></item>"
        + "</DifficultyInfos></item></root>";
    Files.writeString(later, template);
    byte[] incoming = template.replace("OLD", "NEW").getBytes(StandardCharsets.UTF_8);
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("only-test.db"))) {
      schema(connection);
      try (var insert = connection.prepareStatement("INSERT INTO StageInfo VALUES(?,?,?)")) {
        String[] missingOwners = {null, " "};
        for (int index = 0; index < extraSources; index++) {
          String name = "Y" + index + ".xml";
          Files.writeString(root.resolve(name), "<root/>");
          insert.setInt(1, index + 2);
          // A source without an owner is still part of the catalog and gets a receipt.
          insert.setString(2, index < missingOwners.length ? missingOwners[index] : "extra" + index);
          insert.setString(3, name);
          insert.executeUpdate();
        }
      }
      replaceAfterFirstSource(connection, later, incoming);
      connection.setAutoCommit(false);
      int changed = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      connection.commit();
      expect(changed == 2 + extraSources, "expected every declared source");
      expect(value(connection, "SELECT rule_value FROM stage_difficulty_rule WHERE difficulty='NORMAL'").equals("NEW"),
          "the changed source was not imported");
      expect(value(connection, "SELECT rule_value FROM stage_difficulty_rule WHERE difficulty='HARD'").equals("CUSTOM"),
          "administrator rule overwritten");
      String stamp = value(connection, "SELECT stamp FROM gameplay_import_state WHERE source LIKE '%:Z.xml'");
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update("stage:S".getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update((byte) 0);
      String actual = later + ":" + HexFormat.of().formatHex(digest.digest(incoming));
      expect(stamp.equals(actual), "receipt came from preflight instead of the XML stream actually imported");
      int repeated = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      expect(repeated == 0, "unnecessary second import");
      connection.commit();
    }
  }

  private static void schema(Connection connection) throws Exception {
    try (var s = connection.createStatement()) {
      s.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id,src_file)");
      s.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id,src_file)");
      s.execute("CREATE TABLE stage_difficulty_rule("
          + "stage_id,difficulty,rule_value,source,PRIMARY KEY(stage_id,difficulty))");
      s.execute("CREATE TABLE quest_stage_license_reward(quest_id,event,stage_id,difficulty,source)");
      s.execute("CREATE TABLE stage_default_license(class_code,stage_id,difficulty,source)");
      s.execute("CREATE TABLE gameplay_import_state(source PRIMARY KEY,stamp)");
      s.execute("INSERT INTO StageInfo VALUES(1,'S','Z.xml')");
      s.execute("INSERT INTO stage_difficulty_rule VALUES('S','HARD','CUSTOM','manual')");
    }
  }

  private static void replaceAfterFirstSource(
      Connection connection, Path later, byte[] incoming) throws Exception {
    Function.create(connection, "replace_own_fixture", new Function() {
      protected void xFunc() throws java.sql.SQLException {
        try {
          var modified = Files.getLastModifiedTime(later);
          Files.write(later, incoming);
          Files.setLastModifiedTime(later, modified);
          result(1);
        } catch (java.io.IOException error) {
          throw new java.sql.SQLException("could not replace the fixture", error);
        }
      }
    });
    try (var s = connection.createStatement()) {
      s.execute("CREATE TRIGGER change_later_source AFTER INSERT ON gameplay_import_state "
          + "WHEN NEW.source LIKE '%:GeneralInfo.xml' BEGIN SELECT replace_own_fixture(); END");
    }
  }

  private static String value(Connection connection, String sql) throws Exception {
    try (var statement = connection.createStatement(); var row = statement.executeQuery(sql)) {
      expect(row.next(), "missing fixture row");
      return row.getString(1);
    }
  }

  private static void expect(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
