// 【模块职责】用原Database.applySchema与原NPC最大生命SQL验证真正热索引。
// 【上游与输出】已独立核验零玩家的静态投影及自造根优先对照；输出完整逐ID结果和实际查询计划。
// 【线程与不变量】保持所有字段、根优先和row_id次序，不强制索引，不触碰母本或真实玩家。
// 【修改指南】仅测实际组件查询；不替代正常启动、战斗或全量验收。
package org.jfzr.data.dao;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class NpcVitalIndexRegression {
  private static final String ROOT = "CP346OwnedNpcPriority";
  private static final String CHILD = "CP346OwnedNpcOnlyChild";
  private static final String ABSENT = "CP346OwnedNpcAbsent";
  private static final String INDEX = "idx_p22_npc_vital_identity";

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private static Path station(String argument) throws Exception {
    Path path = Path.of(argument).toAbsolutePath().normalize();
    require(Files.isRegularFile(path) && !Files.isSymbolicLink(path)
        && path.getFileName().toString().equals("static-only.db")
        && path.getParent().getFileName().toString().startsWith("owned-npc-vital-index-"),
        "only fresh owned ordinary static projections");
    try (var database = Database.readOnlySnapshot(path, SoloBalance.VANILLA);
        var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT (SELECT count(*) FROM account),(SELECT count(*) FROM game_character)")) {
      require(rows.next() && rows.getInt(1) == 0 && rows.getInt(2) == 0,
          "no ordinary player rows are allowed in fixture");
    }
    return path;
  }

  private static int schemaVersion(Database database) throws Exception {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA schema_version")) {
      require(rows.next(), "schema version");
      return rows.getInt(1);
    }
  }

  private static void prepare(Path path) throws Exception {
    try (var database = new Database(path.toString())) {
      database.applySchema();
      int version = schemaVersion(database);
      database.applySchema();
      require(schemaVersion(database) == version, "warm schema unchanged");
      appendPriorityRows(database);
      var dao = new NpcVitalDao(database);
      require(dao.maximum(ROOT, "Owned").orElseThrow() == 12345L
          && dao.maximum(ABSENT, "Owned").isEmpty(),
          "actual ordinary DAO authority and unknown NPC");
      System.out.println("NPC_VITAL_INDEX_PREPARED warm_schema_unchanged=true");
    }
  }

  private static void appendPriorityRows(Database database) throws Exception {
    String npcSql = "INSERT INTO Npc"
        + "(src_file,_parent_type,Id,RaceId,ClassType,Rank,Ignorable,DeltaLevel,Level)"
        + " VALUES('owned-cp346',?,?,?,'Fixture','NORMAL','true','0','1')";
    try (var connection = database.open();
        var insert = connection.prepareStatement(npcSql)) {
      append(insert, "nested", ROOT, "ChildFirst");
      append(insert, null, ROOT, "RootFirst");
      append(insert, "", ROOT, "RootSecond");
      append(insert, "nested", CHILD, "ChildOnlyFirst");
      append(insert, "nested", CHILD, "ChildOnlySecond");
    }
    String vitalSql = "INSERT INTO npc_vital_default"
        + "(npc_id,absolute_hp,hp_rate,little_hp,source) VALUES(?,12345,1,0,'owned-cp346')";
    try (var connection = database.open();
        var insert = connection.prepareStatement(vitalSql)) {
      insert.setString(1, ROOT);
      require(insert.executeUpdate() == 1, "synthetic authored life");
    }
  }

  private static void append(PreparedStatement insert, String parent, String id, String race)
      throws Exception {
    insert.setString(1, parent);
    insert.setString(2, id);
    insert.setString(3, race);
    require(insert.executeUpdate() == 1, "one owned priority fixture");
  }

  private static List<String> keys(Connection connection) throws Exception {
    var keys = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT DISTINCT Id FROM Npc WHERE Id IS NOT NULL AND Id<>'' ORDER BY Id")) {
      while (rows.next()) {
        keys.add(rows.getString(1));
      }
    }
    keys.add(ABSENT);
    require(keys.size() > 1000, "full real authored static NPC identity range plus controls");
    return keys;
  }

  private static List<String> plan(Connection connection) throws Exception {
    var plan = new ArrayList<String>();
    try (var query = connection.prepareStatement("EXPLAIN QUERY PLAN " + NpcVitalDao.MAXIMUM_SQL)) {
      query.setString(1, ROOT);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          plan.add(rows.getString("detail"));
        }
      }
    }
    return plan;
  }

  private static String race(Connection connection, String id) throws Exception {
    try (var query = connection.prepareStatement(NpcVitalDao.MAXIMUM_SQL)) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void hashRow(ResultSet rows, DataOutputStream output) throws Exception {
    boolean present = rows.next();
    output.writeBoolean(present);
    if (!present) {
      return;
    }
    for (int column = 1; column <= 10; column++) {
      String value = rows.getString(column);
      output.writeBoolean(value != null);
      if (value != null) {
        output.writeUTF(value);
      }
    }
    require(!rows.next(), "ordinary LIMIT 1");
  }

  private static String hashRows(Connection connection, List<String> keys) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (var query = connection.prepareStatement(NpcVitalDao.MAXIMUM_SQL);
        var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      for (String id : keys) {
        query.setString(1, id);
        output.writeUTF(id);
        try (var rows = query.executeQuery()) {
          hashRow(rows, output);
        }
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void measure(Path path, String side) throws Exception {
    try (var database = Database.readOnlySnapshot(path, SoloBalance.VANILLA);
        var connection = database.open()) {
      List<String> plan = plan(connection);
      if (side.equals("new")) {
        require(plan.stream().anyMatch(line -> line.contains("SEARCH") && line.contains(INDEX))
            && plan.stream().noneMatch(line -> line.contains("TEMP B-TREE")), "actual automatic index seek");
      } else {
        require(plan.stream().anyMatch(line -> line.contains("SCAN n"))
            && plan.stream().anyMatch(line -> line.contains("TEMP B-TREE")), "existing scan and sort");
      }
      require("RootFirst".equals(race(connection, ROOT))
          && "ChildOnlyFirst".equals(race(connection, CHILD)) && race(connection, ABSENT) == null,
          "exact authored root-first priority and row-id fallback");
      List<String> ids = keys(connection);
      String warm = hashRows(connection, ids);
      long start = System.nanoTime();
      require(warm.equals(hashRows(connection, ids)) && warm.equals(hashRows(connection, ids)),
          "all real rows repeat");
      long elapsed = System.nanoTime() - start;
      System.out.println("NPC_VITAL_PLAN " + plan);
      System.out.printf("NPC_VITAL_ROWS %d %s%n", ids.size(), warm);
      System.out.printf("NPC_VITAL_ELAPSED_NS %d%n", elapsed);
    }
  }

  public static void main(String[] args) throws Exception {
    Path path = station(args[0]);
    if (args[1].equals("prepare")) {
      prepare(path);
      return;
    }
    measure(path, args[1]);
  }
}
