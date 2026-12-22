// 【职责】从静态目录只读复制 VIP 规则，检查真实 SQLite 对重复启动与差异修复的行为。
// 【输入输出】真实创建好的目录 DB → 新内存库中的变更计数，不打开玩家表。
// 【不变量】原目录只读；无差异时不制造写入，缺失或损坏的一行仍会恢复。
// 【复核】JDK 21 + 项目 SQLite JDBC，执行本类 main 及完整生产启动。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

public final class VipLevelSeedProof {
  private static final String FIELDS = "level,tier,sub,min_point";

  private static void importRules(Connection source, Connection target) throws Exception {
    try (var read = source.createStatement(); var write = target.createStatement()) {
      try (var schema = read.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='vip_level_rule'")) {
        if (!schema.next()) {
          throw new IllegalStateException("missing catalog table");
        }
        write.execute(schema.getString(1));
      }
      try (var rows = read.executeQuery("SELECT " + FIELDS + " FROM vip_level_rule ORDER BY level");
          var insert = target.prepareStatement("INSERT INTO vip_level_rule VALUES (?,?,?,?)")) {
        while (rows.next()) {
          copyRow(rows, insert);
        }
        insert.executeBatch();
      }
    }
  }

  private static void copyRow(java.sql.ResultSet row, java.sql.PreparedStatement insert)
      throws java.sql.SQLException {
    for (int col = 1; col <= 4; col++) {
      insert.setObject(col, row.getObject(col));
    }
    insert.addBatch();
  }

  private static void require(boolean check, String message) {
    if (!check) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("A read-only static catalog path is required.");
    }
    String sourceUri = Path.of(args[0]).toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var source = DriverManager.getConnection("jdbc:sqlite:" + sourceUri);
        var tmp = DriverManager.getConnection("jdbc:sqlite::memory:");
        var edit = tmp.createStatement()) {
      importRules(source, tmp);
      int first = FeatureSchema.seedVipRules(tmp);
      require(FeatureSchema.seedVipRules(tmp) == 0, "unchanged rules wrote rows");
      edit.executeUpdate("UPDATE vip_level_rule SET min_point=-1 WHERE level=5");
      edit.executeUpdate("DELETE FROM vip_level_rule WHERE level=7");
      edit.executeUpdate("INSERT INTO vip_level_rule VALUES(99,'EXTERNAL',1,887)");
      require(FeatureSchema.seedVipRules(tmp) == 2, "expected one repair and one insertion");
      require(FeatureSchema.seedVipRules(tmp) == 0, "restored rules were not stable");
      try (var rows = edit.executeQuery("""
          SELECT count(*) FROM vip_level_rule WHERE (level=5 AND tier='SILVER' AND sub=2 AND min_point=450)
             OR (level=7 AND tier='GOLD' AND sub=1 AND min_point=1200)
             OR (level=99 AND tier='EXTERNAL' AND min_point=887)
          """)) {
        require(rows.next() && rows.getInt(1) == 3, "values or unrelated catalog row changed");
      }
      System.out.println("{\"first_changed\":" + first
          + ",\"unchanged_writes\":0,\"repairs\":2,\"after_repair_writes\":0,\"unrelated_preserved\":true}");
    }
  }
}
