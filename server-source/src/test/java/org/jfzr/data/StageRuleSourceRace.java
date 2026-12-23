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

  static void verify(Path folder) throws Exception {
    Path root = Files.createDirectory(folder.resolve("rule-race")).toRealPath();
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
      replaceAfterFirstSource(connection, later, incoming);
      connection.setAutoCommit(false);
      int changed = StageLicenseRulesImporter.refreshChangedLicenseSources(connection, root);
      connection.commit();
      expect(changed == 2, "expected both sources");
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

  private static void replaceAfterFirstSource(Connection connection, Path later, byte[] incoming) throws Exception {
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
