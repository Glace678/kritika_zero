/* 【模块职责】检查普通角色静态状态脚本的首次导入、历史部分标记及实际 SQLite 失败收据。
 * 【上下游】生产 RoleProtocolMigration 和自建零玩家静态库；可只读实际静态 UpdateStatus.lua。
 * 【不变量】保留先前定义及脚本的首值优先级，任何未完整写入的初始化不得留下成功标记。
 * 【修改指南】不得读取任何现有玩家库，旧红新绿及正常静态输出哈希需分别证明。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;

public final class RoleStatusScriptReceiptRegression {
  private static final String SCRIPT = """
      local PlayerStatusList = {"MaxHp","FixtureFloat","FixtureInt","FixtureLegacy"}
      local hasFloatStatusList = {"FixtureFloat"}
      function CalculatePlayerStatus(actor)
        actor:SetInt("FixtureDuplicate", 7)
        actor:SetBoolean("FixtureBool", true)
        actor:SetString("FixtureText", "literal")
      end
      function CommonStatusInit(actor)
        actor:SetInt("FixtureDuplicate", 9)
        actor:SetFloat("FixtureScale", -1.25)
      end
      """;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void seed(Statement sql) throws Exception {
    for (String statement : """
        CREATE TABLE DefaultStatusData(Key TEXT,StatusType TEXT);
        INSERT INTO DefaultStatusData VALUES('FixtureLegacy','Int'),('FixtureFloat','ExistingFloat');
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,color_head INT,color_upper INT,color_lower INT,
          color_hand INT,color_foot INT,color_face INT,color_eye INT);
        CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER);
        CREATE TABLE Skill(row_id INTEGER,Id TEXT,IsCatalapisSkill TEXT);
        CREATE TABLE equipment_slot_map(tab_index INTEGER,slot_index INTEGER);
        INSERT INTO equipment_slot_map VALUES(0,1),(0,3);
        CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT);
        CREATE TABLE role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT NOT NULL,source TEXT NOT NULL);
        CREATE TABLE role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,status_type TEXT NOT NULL,
          value TEXT NOT NULL,source TEXT NOT NULL)
        """.split(";")) {
      sql.execute(statement);
    }
  }

  private static String trigger(String mode) {
    return switch (mode) {
      case "type" -> "INSERT ON role_protocol_status_type WHEN new.status_key='FixtureInt'";
      case "default" -> "INSERT ON role_protocol_actor_status_default WHEN new.status_key='FixtureBool'";
      case "first-duplicate" -> "INSERT ON role_protocol_actor_status_default"
          + " WHEN new.status_key='FixtureDuplicate' AND new.value='7'";
      case "marker" -> "INSERT ON gameplay_import_state WHEN new.source LIKE 'role-protocol-update-status-%'";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static Path script(Path folder) throws Exception {
    Path root = Files.createDirectory(folder.resolve("owned-static"));
    Path formula = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(formula.resolve("UpdateStatus.lua"), SCRIPT);
    return root;
  }

  private static String stamp(Path root) throws Exception {
    Path file = root.resolve("Common/Script/Formula/UpdateStatus.lua").toAbsolutePath().normalize();
    return file + ":" + Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
  }

  private static void oldMarker(Connection db, Statement sql, Path root) throws Exception {
    sql.execute("INSERT INTO role_protocol_actor_status_default VALUES('AlreadyPresent','Int','12','preserved')");
    try (var insert = db.prepareStatement("INSERT INTO gameplay_import_state VALUES(?,?)")) {
      insert.setString(1, "role-protocol-update-status-v1");
      insert.setString(2, stamp(root));
      insert.executeUpdate();
    }
  }

  private static int count(Statement sql, String query) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      check(rows.next(), "no count");
      return rows.getInt(1);
    }
  }

  private static void zeroAndReceipt(Statement sql, int markers) throws Exception {
    check(count(sql, "SELECT count(*) FROM game_character") == 0, "fixture never has players");
    check(count(sql, "SELECT count(*) FROM character_skill") == 0, "fixture never has player skills");
    check(count(sql, "SELECT count(*) FROM gameplay_import_state") == markers, "wrong import markers");
  }

  private static void verifySynthetic(Statement sql, boolean migrated) throws Exception {
    check(count(sql, "SELECT count(*) FROM role_protocol_status_type WHERE status_key='FixtureInt'"
        + " AND status_type='Int'") == 1, "missing script status type");
    check(count(sql, "SELECT count(*) FROM role_protocol_status_type WHERE status_key='FixtureFloat'"
        + " AND status_type='ExistingFloat'") == 1, "existing SDB type overwritten");
    check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default WHERE status_key='FixtureDuplicate'"
        + " AND status_type='Int' AND value='7'") == 1, "first script occurrence lost");
    check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default WHERE status_key='FixtureBool'"
        + " AND status_type='Bool' AND value='1'") == 1, "boolean default lost");
    check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default WHERE status_key='FixtureText'"
        + " AND status_type='String' AND value='literal'") == 1, "string default lost");
    check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default WHERE status_key='FixtureScale'"
        + " AND status_type='Float' AND value='-1.25'") == 1, "float default lost");
    if (migrated) {
      check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default WHERE status_key='AlreadyPresent'"
          + " AND value='12' AND source='preserved'") == 1, "legacy default overwritten");
    }
    zeroAndReceipt(sql, migrated ? 2 : 1);
  }

  private static void digestRows(Statement sql, String table, MessageDigest digest) throws Exception {
    try (var rows = sql.executeQuery("SELECT * FROM " + table + " ORDER BY 1,2")) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        for (int column = 1; column <= columns; column++) {
          digest.update((rows.getString(column) + "|").getBytes(StandardCharsets.UTF_8));
        }
        digest.update((byte) '\n');
      }
    }
  }

  private static String staticDigest(Statement sql) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    for (String table : List.of("role_protocol_status_type", "role_protocol_actor_status_default",
        "role_protocol_default", "role_protocol_scene_rule", "role_protocol_equipment_group")) {
      digest.update(table.getBytes(StandardCharsets.UTF_8));
      digestRows(sql, table, digest);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void rejects(Database db, Path root, String mode) {
    try {
      RoleProtocolMigration.apply(db, root.toString());
      throw new AssertionError("unwritten static status import committed: " + mode);
    } catch (IllegalStateException expected) {
      check(expected.getCause() instanceof java.sql.SQLException, "original SQL receipt not preserved");
    }
  }

  private static void prepare(Path file, Path root, String mode) throws Exception {
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      seed(sql);
      if (mode.equals("legacy")) {
        oldMarker(connection, sql, root);
      }
      if (List.of("type", "default", "first-duplicate", "marker").contains(mode)) {
        sql.execute("CREATE TRIGGER ignored_write BEFORE " + trigger(mode) + " BEGIN SELECT RAISE(IGNORE); END");
        rejects(db, root, mode);
        zeroAndReceipt(sql, 0);
        check(count(sql, "SELECT count(*) FROM role_protocol_status_type") == 0, "type leaked after rollback");
        check(count(sql, "SELECT count(*) FROM role_protocol_actor_status_default") == 0, "default leaked after rollback");
        sql.execute("DROP TRIGGER ignored_write");
      }
    }
  }

  private static String verifyAndReopen(Path file, String mode, Path root) throws Exception {
    try (var db = new Database(file.toString())) {
      RoleProtocolMigration.apply(db, root.toString());
      String first;
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        if (!mode.equals("real")) {
          verifySynthetic(sql, mode.equals("legacy"));
        } else {
          zeroAndReceipt(sql, 1);
        }
        first = staticDigest(sql);
      }
      RoleProtocolMigration.apply(db, root.toString());
      return verifyStable(db, first);
    }
  }

  private static String verifyStable(Database db, String first) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement()) {
      String next = staticDigest(sql);
      check(first.equals(next), "repeat import changed static rows");
      return next;
    }
  }

  public static void main(String[] args) throws Exception {
    Path folder = Files.createDirectory(Path.of(args[0]));
    String mode = args[1];
    Path root = mode.equals("real") ? Path.of(args[2]) : script(folder);
    Path file = folder.resolve("static-only.sqlite");
    prepare(file, root, mode);
    String digest = verifyAndReopen(file, mode, root);
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      check(staticDigest(sql).equals(digest), "reopened database differs");
    }
    System.out.println("PASS STATIC_STATUS " + mode + " SHA " + digest);
  }
}
