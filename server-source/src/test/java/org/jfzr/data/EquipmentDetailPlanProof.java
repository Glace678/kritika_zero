// 【职责】使用生产迁移语句和真实 JDBC 优化器，比较两份独立目录副本。
// 【上下游】输入静态目录 SQLite 和新的空目录，返回执行计划、三对耗时与中间行复原结果。
// 【不变量】不连接原库，只检查原文件；所有测试修改均在副本事务中回滚。
// 【运行】用 JDK 21 及项目 sqlite-jdbc；缺失目标表/索引未自动命中时退出失败。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class EquipmentDetailPlanProof {
  static final String[] FIELDS = {"row_id", "Id", "Name", "Name_cn", "IconPath", "EquipInfo_MeshPaths",
      "ItemLevel", "Grade", "EquipInfo_EquipCategory", "EquipInfo_EquipPart", "EquipInfo_BaseStatusId",
      "DropModelCategory", "EquipInfo_Status_key", "EquipInfo_Status_value", "src_file"};

  public static void main(String[] args) throws Exception {
    if (args.length != 2) {
      throw new IllegalArgumentException("static.db NEW_EMPTY_DIRECTORY");
    }
    Path source = Path.of(args[0]).toRealPath(), root = Files.createDirectory(Path.of(args[1]));
    var baseline = Files.copy(source, root.resolve("baseline.db"));
    var candidate = Files.copy(source, root.resolve("candidate.db"));
    try (Connection left = DriverManager.getConnection("jdbc:sqlite:" + baseline);
        Connection right = DriverManager.getConnection("jdbc:sqlite:" + candidate)) {
      String sql = EquipmentDetailCatalog.insertSql(columns(left));
      System.out.println("jdbc_sqlite=" + scalar(left, "select sqlite_version()"));
      String before = plan(left, sql);
      long start = System.nanoTime();
      try (var s = right.createStatement()) {
        s.execute(EquipmentDetailCatalog.CREATE_INDEX);
      }
      System.out.printf(Locale.ROOT, "index_creation_ms=%.3f%n", (System.nanoTime() - start) / 1e6);
      try (var s = right.createStatement()) {
        s.execute(EquipmentDetailCatalog.CREATE_INDEX);
      }
      String after = plan(right, sql);
      System.out.println("before_plan=" + before);
      System.out.println("after_plan=" + after);
      if (before.contains(EquipmentDetailCatalog.INDEX)
          || !after.contains(EquipmentDetailCatalog.INDEX)) {
        throw new AssertionError("automatic plan did not select the candidate");
      }
      compareTimes(left, right, sql);
      List<String> a = restoreOne(left, sql), b = restoreOne(right, sql);
      if (!a.equals(b)) {
        throw new AssertionError("restored definitions differ");
      }
      System.out.println("recovered_equal=true existing_custom_row_preserved=true");
    }
  }

  private static Map<String, String> columns(Connection db) throws Exception {
    var map = new HashMap<String, String>();
    for (String field : FIELDS) {
      map.put(field, "NULL");
    }
    try (var s = db.createStatement(); var rows = s.executeQuery("pragma table_info(ItemInfo)")) {
      while (rows.next()) {
        String field = rows.getString("name");
        if (map.containsKey(field)) {
          map.put(field, "\"" + field + "\"");
        }
      }
    }
    return map;
  }

  private static String scalar(Connection db, String sql) throws Exception {
    try (var s = db.createStatement(); var rows = s.executeQuery(sql)) {
      if (!rows.next()) {
        throw new AssertionError("missing row");
      }
      return rows.getString(1);
    }
  }

  private static String plan(Connection db, String sql) throws Exception {
    var lines = new ArrayList<String>();
    try (var s = db.createStatement(); var rows = s.executeQuery("EXPLAIN QUERY PLAN " + sql)) {
      while (rows.next()) {
        lines.add(rows.getString(4));
      }
    }
    return String.join(" / ", lines);
  }

  private static double sample(Connection db, String sql) throws Exception {
    db.setAutoCommit(false);
    try (var s = db.createStatement()) {
      long start = System.nanoTime();
      int inserted = s.executeUpdate(sql);
      double ms = (System.nanoTime() - start) / 1e6;
      if (inserted != 0) {
        throw new AssertionError("expected fully populated warm projection: " + inserted);
      }
      return ms;
    } finally {
      db.rollback();
      db.setAutoCommit(true);
    }
  }

  private static void compareTimes(Connection left, Connection right, String sql) throws Exception {
    sample(left, sql);
    sample(right, sql);
    var a = new double[3];
    var b = new double[3];
    for (int i = 0; i < 3; i++) {
      if (i % 2 == 0) {
        a[i] = sample(left, sql);
        b[i] = sample(right, sql);
      } else {
        b[i] = sample(right, sql);
        a[i] = sample(left, sql);
      }
    }
    System.out.println("before_ms=" + Arrays.toString(a) + " after_ms=" + Arrays.toString(b));
    Arrays.sort(a);
    Arrays.sort(b);
    System.out.printf(Locale.ROOT, "paired_medians_ms=%.3f,%.3f%n", a[1], b[1]);
  }

  private static List<String> restoreOne(Connection db, String sql) throws Exception {
    long id = Long.parseLong(scalar(db,
        "SELECT i.row_id FROM ItemInfo AS i JOIN item_detail AS d "
            + "ON i.row_id=d.equip_id WHERE i.Id IS NOT NULL AND i.Id<>'' AND i.EquipInfo_EquipPart "
            + "IS NOT NULL ORDER BY i.row_id LIMIT 1 OFFSET 50"));
    long other = Long.parseLong(scalar(db, "SELECT min(equip_id) FROM item_detail"));
    if (id == other) {
      throw new AssertionError("fixture keys must differ");
    }
    db.setAutoCommit(false);
    try (var s = db.createStatement()) {
      s.executeUpdate("DELETE FROM item_detail WHERE equip_id=" + id);
      s.executeUpdate("UPDATE item_detail SET note='p22-preserve' WHERE equip_id=" + other);
      if (s.executeUpdate(sql) != 1) {
        throw new AssertionError("expected exactly one repair");
      }
      if (!"p22-preserve".equals(scalar(db, "SELECT note FROM item_detail WHERE equip_id=" + other))) {
        throw new AssertionError("existing player modification changed");
      }
      try (var rows = s.executeQuery("SELECT equip_id,item_def_id,name_key,name_cn,icon_path,mesh_path,"
               + "item_level,grade,equip_category,equip_part,base_status_id,drop_model_category,attack_"
                 + "power,src_file "
               + "FROM item_detail WHERE equip_id=" + id)) {
        if (!rows.next()) {
          throw new AssertionError("missing restored item");
        }
        var result = new ArrayList<String>();
        for (int n = 1; n <= 14; n++) {
          result.add(rows.getString(n));
        }
        return result;
      }
    } finally {
      db.rollback();
      db.setAutoCommit(true);
    }
  }
}
