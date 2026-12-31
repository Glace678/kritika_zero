// 【模块职责】核对固定NPC静态关系查询逐字段结果和正式建表自动索引。
// 【上游入口与下游输出】只接受新建的私有静态投影，走 Database.applySchema 和真实生产查询。
// 【线程模型与不变量】没有玩家档，原静态库不变；第二次初始化不写任何新表或索引。
// 【安全修改指南】保持旧CAST数值语义和扇区排序，不用强制索引语句替代实际执行计划。
package org.jfzr.game;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import org.jfzr.data.Database;

public final class StageFixedRosterIndexRegression {
  private StageFixedRosterIndexRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath().normalize();
    require(args.length == 2 && Files.size(file) < 64L * 1024 * 1024
        && file.getParent().getFileName().toString().startsWith("owned-fixed-index-"),
        "new owned fixed NPC projection only");
    try (var db = new Database(file.toString())) {
      db.applySchema();
      int initialized = schemaVersion(db);
      db.applySchema();
      require(initialized == schemaVersion(db), "warm schema initialization changed the schema");
      try (var conn = db.open()) {
        var keys = sectorKeys(conn);
        require(keys.size() == 52, "exact static sector list plus missing controls");
        verifyQuery(conn, querySql("SECTOR_FIXED_SQL"), keys, 850, "direct", args[1]);
        verifyQuery(conn, querySql("QUEST_FIXED_SQL"), keys, 51, "quest", args[1]);
        castControls(conn);
      }
    }
  }

  private static String querySql(String name) throws Exception {
    return (String) StageFixedRoster.class.getDeclaredField(name).get(null);
  }

  private static int schemaVersion(Database db) throws Exception {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rows = stmt.executeQuery("PRAGMA schema_version")) {
      require(rows.next(), "schema version");
      return rows.getInt(1);
    }
  }

  private static List<Long> sectorKeys(Connection conn) throws Exception {
    var keys = new TreeSet<Long>();
    try (var stmt = conn.createStatement();
        var rows = stmt.executeQuery("""
            SELECT DISTINCT CAST(_parent_row_id AS INTEGER) FROM FixedNpc
             WHERE _parent_table='Sector' AND _parent_row_id IS NOT NULL
            UNION
            SELECT DISTINCT CAST(_parent_row_id AS INTEGER) FROM FixedNpcByQuest
             WHERE _parent_table='Sector' AND _parent_row_id IS NOT NULL
            """)) {
      while (rows.next()) {
        keys.add(rows.getLong(1));
      }
    }
    var result = new ArrayList<>(keys);
    result.add(-1L);
    result.add(0L);
    result.add(keys.last() + 1);
    return result;
  }

  private static void verifyQuery(Connection conn, String sql, List<Long> keys,
      int expected, String label, String mode) throws Exception {
    var plan = queryPlan(conn, sql, keys.getFirst());
    if (mode.equals("after")) {
      require(seeks(plan, "idx_p22_fixednpc_numeric_parent"), "FixedNpc must seek its numeric parent");
      if (label.equals("quest")) {
        require(seeks(plan, "idx_p22_fixedquest_numeric_parent"), "quest must seek the requested sector");
      }
    } else {
      require(plan.stream().noneMatch(row -> row.contains("idx_p22_fixed")), "old schema has new index");
    }
    var digest = MessageDigest.getInstance("SHA-256");
    int count = 0;
    try (var query = conn.prepareStatement(sql);
        var bytes = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      for (long key : keys) {
        query.setLong(1, key);
        bytes.writeLong(key);
        try (var rows = query.executeQuery()) {
          count += hashRows(rows, bytes);
        }
      }
    }
    require(count == expected, "different static fixed NPC row count: " + label);
    System.out.printf("FIXED_ROWS %s %d %s%n", label, count, HexFormat.of().formatHex(digest.digest()));
    System.out.println("FIXED_PLAN " + label + " " + plan);
  }

  private static boolean seeks(List<String> plan, String index) {
    return plan.stream().anyMatch(row -> row.contains("SEARCH") && row.contains(index)
        && row.contains("<expr>=?"));
  }

  private static List<String> queryPlan(Connection conn, String query, long key) throws Exception {
    var plan = new ArrayList<String>();
    try (var stmt = conn.prepareStatement("EXPLAIN QUERY PLAN " + query)) {
      stmt.setLong(1, key);
      try (var rows = stmt.executeQuery()) {
        while (rows.next()) {
          plan.add(rows.getString("detail"));
        }
      }
    }
    return plan;
  }

  private static int hashRows(java.sql.ResultSet rows, DataOutputStream bytes) throws Exception {
    int count = 0;
    while (rows.next()) {
      int width = rows.getMetaData().getColumnCount();
      bytes.writeInt(width);
      for (int column = 1; column <= width; column++) {
        String value = rows.getString(column);
        bytes.writeBoolean(value != null);
        if (value != null) {
          bytes.writeUTF(value);
        }
      }
      count++;
    }
    bytes.writeInt(count);
    return count;
  }

  private static void castControls(Connection conn) throws Exception {
    long sector = 987654321L;
    try (var sql = conn.createStatement()) {
      sql.execute("""
          INSERT INTO FixedNpc(row_id,_parent_table,_parent_row_id,_ordinal,Id,Position,Direction,Scale)
           VALUES(987654320,'Sector','0987654321','2','Late','(1,2)','(0,0,1)','(1,1,1)'),
                 (987654319,'Sector','987654321suffix','1','Early','(1,2)','(0,0,1)','(1,1,1)'),
                 (987654318,'FixedNpcByQuest','0987654322','0','QuestNpc','(1,2)','(0,0,1)','(1,1,1)')
          """);
      sql.execute("""
          INSERT INTO FixedNpcByQuest(row_id,_parent_table,_parent_row_id,_ordinal,
              Visible,QuestId,QuestType,MinimumDifficulty)
           VALUES(987654322,'Sector','987654321suffix','1','true','Owned','QUEST_ACCEPT','NONE')
          """);
    }
    require(ids(conn, querySql("SECTOR_FIXED_SQL"), sector).equals(List.of("Early", "Late")),
        "legacy numeric CAST and original ordering");
    require(ids(conn, querySql("QUEST_FIXED_SQL"), sector).equals(List.of("QuestNpc")),
        "legacy numeric CAST in both join relations");
    System.out.println("FIXED_CAST exact legacy numeric spelling and order");
  }

  private static List<String> ids(Connection conn, String sql, long key) throws Exception {
    var values = new ArrayList<String>();
    try (var query = conn.prepareStatement(sql)) {
      query.setLong(1, key);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          values.add(rows.getString(1));
        }
      }
    }
    return values;
  }

  private static void require(boolean valid, String reason) {
    if (!valid) {
      throw new AssertionError(reason);
    }
  }
}
