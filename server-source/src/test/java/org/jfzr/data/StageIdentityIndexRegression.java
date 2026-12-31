// 【模块职责】用原GameplayMigration热索引与原关卡SQL验证查询顺序与完整结果。
// 【上游与输出】真实逐SHA原Stage XML独立投影、两个自造关卡和缺项；只输出静态查询。
// 【不变量】不强制索引、不改原关卡数值、保留重复项行顺序，热迁移不反复写schema。
// 【修改指南】原交易、关卡、出生、结算规则查询逐项比较；仅为查询组件、非整机或在线验收。
package org.jfzr.data;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.balance.SoloBalance;

final class StageIdentityIndexRegression {
  private static final String INDEX = "idx_p22_stageinfo_identity";
  private static final String DUPLICATE = "CP347OwnedStageDuplicate";
  private static final String MISSING = "CP347OwnedStageAbsent";
  private static final List<String> QUERIES = List.of(
      "SELECT Level FROM StageInfo WHERE Id=?",
      "SELECT Level FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT LinkedStageId FROM StageInfo WHERE Id = ? LIMIT 1",
      "SELECT StartingSectorId FROM StageInfo WHERE Id = ? LIMIT 1",
      "SELECT RecommandLevel FROM StageInfo WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1",
      "SELECT src_file FROM StageInfo WHERE Id=?",
      "SELECT Level,ItemDropRule_Id,ItemDropRule_EquipableItemLevelRange FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT StageClearRewardRule_Id,StageClearRewardRule_EquipableItemLevelRange,Level,StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT MaxDailyPlayCount FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT RandomSector_Enable FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT StageType FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1",
      "SELECT COALESCE(ClearExp,0), COALESCE(ClearGold,0), '', '' FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1");
  private StageIdentityIndexRegression() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Path station(Path input) throws Exception {
    Path path = input.toAbsolutePath().normalize();
    require(Files.isRegularFile(path) && !Files.isSymbolicLink(path)
        && path.getFileName().toString().equals("static-only.db")
        && path.getParent().getFileName().toString().startsWith("owned-stage-identity-"),
        "fresh, private, ordinary static station");
    try (var database = Database.readOnlySnapshot(path, SoloBalance.VANILLA);
        var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(
            "SELECT (SELECT count(*) FROM account),(SELECT count(*) FROM game_character)")) {
      require(rows.next() && rows.getInt(1) == 0 && rows.getInt(2) == 0, "no players");
    }
    return path;
  }

  private static int schemaVersion(Database database) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA schema_version")) {
      require(rows.next(), "schema version");
      return rows.getInt(1);
    }
  }

  static void prepare(Path input) throws Exception {
    try (var database = new Database(station(input).toString())) {
      GameplayMigration.ensureHotQueryIndexes(database);
      int version = schemaVersion(database);
      GameplayMigration.ensureHotQueryIndexes(database);
      require(version == schemaVersion(database), "warm migration must not rewrite schema");
      try (var connection = database.open(); var statement = connection.createStatement()) {
        statement.executeUpdate("INSERT INTO StageInfo"
            + "(src_file,_parent_type,Id,StageType,Level,LinkedStageId,StartingSectorId)"
            + " VALUES('owned-CP347',NULL,'" + DUPLICATE + "','VILLAGE','11','First','Entry1'),"
            + "('owned-CP347','','" + DUPLICATE + "','STAGE','29','Second','Entry2')");
      }
      System.out.println("STAGE_IDENTITY_PREPARED");
    }
  }

  private static List<String> keys(Connection connection) throws SQLException {
    var result = new ArrayList<String>();
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(
        "SELECT DISTINCT Id FROM StageInfo WHERE Id IS NOT NULL ORDER BY Id")) {
      while (rows.next()) {
        result.add(rows.getString(1));
      }
    }
    result.add(MISSING);
    require(result.size() > 500, "full authored stage identity range");
    return result;
  }

  private static List<String> plan(Connection connection, String sql) throws SQLException {
    var result = new ArrayList<String>();
    try (var query = connection.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      query.setString(1, DUPLICATE);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString("detail"));
        }
      }
    }
    return result;
  }

  private static void controls(Connection connection) throws SQLException {
    try (var query = connection.prepareStatement(QUERIES.getFirst())) {
      query.setString(1, DUPLICATE);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getString(1).equals("11") && rows.next()
            && rows.getString(1).equals("29") && !rows.next(), "exact ordinary duplicate order");
      }
      query.setString(1, MISSING);
      try (var rows = query.executeQuery()) {
        require(!rows.next(), "unknown stage stays absent");
      }
    }
    try (var query = connection.prepareStatement(QUERIES.get(2))) {
      query.setString(1, DUPLICATE);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getString(1).equals("First") && !rows.next(), "first authored row");
      }
    }
  }

  private static void hashResult(ResultSet rows, DataOutputStream output) throws Exception {
    int columns = rows.getMetaData().getColumnCount();
    while (rows.next()) {
      output.writeBoolean(true);
      for (int column = 1; column <= columns; column++) {
        String value = rows.getString(column);
        output.writeBoolean(value != null);
        if (value != null) {
          output.writeUTF(value);
        }
      }
    }
    output.writeBoolean(false);
  }

  private static String hashQueries(Connection connection, List<String> ids) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      for (String sql : QUERIES) {
        hashQuery(connection, sql, ids, output);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void hashQuery(Connection connection, String sql, List<String> ids,
      DataOutputStream output) throws Exception {
    output.writeUTF(sql);
    try (var query = connection.prepareStatement(sql)) {
      for (String id : ids) {
        output.writeUTF(id);
        query.setString(1, id);
        try (var rows = query.executeQuery()) {
          hashResult(rows, output);
        }
      }
    }
  }

  static void measure(Path input, String side) throws Exception {
    try (var database = Database.readOnlySnapshot(station(input), SoloBalance.VANILLA);
        var connection = database.open()) {
      controls(connection);
      int seeking = 0;
      for (String sql : QUERIES) {
        var plan = plan(connection, sql);
        if (plan.stream().anyMatch(line -> line.contains("SEARCH") && line.contains(INDEX))) {
          seeking++;
        }
        System.out.println("STAGE_IDENTITY_PLAN " + plan);
      }
      if (side.equals("new")) {
        require(seeking >= 11, "ordinary automatic index seeks across authored query families");
        require(plan(connection, QUERIES.get(1)).stream().noneMatch(line -> line.contains("TEMP B-TREE")),
            "ordered identity lookup needs no temp sort");
      } else {
        require(seeking == 0, "old index absent");
      }
      List<String> keys = keys(connection);
      String expected = hashQueries(connection, keys);
      long start = System.nanoTime();
      require(expected.equals(hashQueries(connection, keys)) && expected.equals(hashQueries(connection, keys)),
          "all ordinary query rows repeat");
      long elapsed = System.nanoTime() - start;
      System.out.printf("STAGE_IDENTITY_ROWS %d %d %s%n", keys.size(), QUERIES.size(), expected);
      System.out.printf("STAGE_IDENTITY_ELAPSED_NS %d%n", elapsed);
    }
  }
}
