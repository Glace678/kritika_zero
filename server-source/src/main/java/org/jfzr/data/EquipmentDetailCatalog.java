// 【职责】把有可靠键的原目录装备补入持久化属性表。
// 【上下游】EquipmentMigration 提供已核验的真实列名或 SQL NULL。
// 【不变量】使用调用方的事务，只插缺失行，保留已有自定义属性。
// 【验收】用完整目录库验证自动执行计划，再删除中间投影验证精确补种。
package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

final class EquipmentDetailCatalog {
  static final String ELIGIBLE =
      "Id IS NOT NULL AND Id<>'' AND EquipInfo_EquipPart IS NOT NULL AND row_id IS NOT NULL";
  static final String INDEX = "idx_iteminfo_equipment_definition";
  static final String CREATE_INDEX =
      "CREATE INDEX IF NOT EXISTS " + INDEX + " ON ItemInfo(Id,EquipInfo_EquipPart)"
          + " WHERE EquipInfo_EquipPart IS NOT NULL";

  private static final String FIELDS = "equip_id,item_def_id,name_key,name_cn,icon_path,mesh_path,"
      + "item_level,grade,equip_category,equip_part,base_status_id,drop_model_category,attack_power,src_file";
  private static final String MISSING = " FROM ItemInfo WHERE " + ELIGIBLE
      + " AND NOT EXISTS (SELECT 1 FROM item_detail AS cached WHERE cached.equip_id=ItemInfo.row_id)";
  private static final String EXPECTED = "temp.equipment_detail_expected";

  private EquipmentDetailCatalog() {}

  static void synchronize(Connection connection, Map<String, String> columns) throws SQLException {
    if ("NULL".equals(columns.get("row_id")) || "NULL".equals(columns.get("Id"))
        || "NULL".equals(columns.get("EquipInfo_EquipPart"))) {
      return;
    }
    try (var statement = connection.createStatement()) {
      statement.execute(CREATE_INDEX);
      if (!hasRow(statement, "SELECT 1" + MISSING + " LIMIT 1")) {
        return;
      }
      stageExpected(statement, columns);
      statement.execute(insertSql(columns));
      verifyExpected(statement);
      statement.execute("DROP TABLE " + EXPECTED);
    }
  }

  private static boolean hasRow(Statement statement, String sql) throws SQLException {
    try (var rows = statement.executeQuery(sql)) {
      return rows.next();
    }
  }

  private static void stageExpected(Statement statement, Map<String, String> columns) throws SQLException {
    // Use the target SQL affinities for the new rows, not Java guesses at nullable fields.
    statement.execute("""
        CREATE TEMP TABLE equipment_detail_expected (
          equip_id INTEGER, item_def_id TEXT, name_key TEXT, name_cn TEXT, icon_path TEXT,
          mesh_path TEXT, item_level INTEGER, grade TEXT, equip_category TEXT,
          equip_part TEXT, base_status_id TEXT, drop_model_category TEXT, attack_power REAL, src_file TEXT)
        """);
    statement.execute("INSERT INTO " + EXPECTED + "(" + FIELDS + ") " + selectMissing(columns));
  }

  private static void verifyExpected(Statement statement) throws SQLException {
    String actualFields = "d." + FIELDS.replace(",", ",d.");
    String missing = "SELECT 1 FROM (SELECT " + FIELDS + " FROM " + EXPECTED
        + " EXCEPT SELECT " + actualFields + " FROM item_detail d JOIN " + EXPECTED
        + " e ON e.equip_id=d.equip_id) LIMIT 1";
    if (hasRow(statement, missing)) {
      // The caller owns the transaction and closes its private SQLite connection on failure.
      throw new SQLException("Equipment detail import differs from the staged source rows");
    }
  }

  static String insertSql(Map<String, String> columns) {
    return "INSERT OR IGNORE INTO item_detail(" + FIELDS + ") " + selectMissing(columns);
  }

  private static String selectMissing(Map<String, String> c) {
    String select = String.join(",",
        c.get("row_id"), c.get("Id"), c.get("Name"), c.get("Name_cn"), c.get("IconPath"),
        c.get("EquipInfo_MeshPaths"), "CAST(" + c.get("ItemLevel") + " AS INTEGER)",
        c.get("Grade"), c.get("EquipInfo_EquipCategory"), c.get("EquipInfo_EquipPart"),
        c.get("EquipInfo_BaseStatusId"), c.get("DropModelCategory"),
        "CASE WHEN " + c.get("EquipInfo_Status_key") + "='AttackPower' THEN CAST("
            + c.get("EquipInfo_Status_value") + " AS REAL) END", c.get("src_file"));
    return "SELECT " + select + MISSING;
  }
}
