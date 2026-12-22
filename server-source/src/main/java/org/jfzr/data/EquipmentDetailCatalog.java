// 【职责】把有可靠键的原目录装备补入持久化属性表。
// 【上下游】EquipmentMigration 提供已核验的真实列名或 SQL NULL。
// 【不变量】使用调用方的事务，只插缺失行，保留已有自定义属性。
// 【验收】用完整目录库验证自动执行计划，再删除中间投影验证精确补种。
package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

final class EquipmentDetailCatalog {
  static final String ELIGIBLE =
      "Id IS NOT NULL AND Id<>'' AND EquipInfo_EquipPart IS NOT NULL AND row_id IS NOT NULL";
  static final String INDEX = "idx_iteminfo_equipment_definition";
  static final String CREATE_INDEX =
      "CREATE INDEX IF NOT EXISTS " + INDEX + " ON ItemInfo(Id,EquipInfo_EquipPart)"
          + " WHERE EquipInfo_EquipPart IS NOT NULL";

  private EquipmentDetailCatalog() {}

  static void synchronize(Connection connection, Map<String, String> columns) throws SQLException {
    if ("NULL".equals(columns.get("row_id")) || "NULL".equals(columns.get("Id"))
        || "NULL".equals(columns.get("EquipInfo_EquipPart"))) {
      return;
    }
    try (var statement = connection.createStatement()) {
      statement.execute(CREATE_INDEX);
      statement.execute(insertSql(columns));
    }
  }

  static String insertSql(Map<String, String> c) {
    String select = String.join(",",
        c.get("row_id"), c.get("Id"), c.get("Name"), c.get("Name_cn"), c.get("IconPath"),
        c.get("EquipInfo_MeshPaths"), "CAST(" + c.get("ItemLevel") + " AS INTEGER)",
        c.get("Grade"), c.get("EquipInfo_EquipCategory"), c.get("EquipInfo_EquipPart"),
        c.get("EquipInfo_BaseStatusId"), c.get("DropModelCategory"),
        "CASE WHEN " + c.get("EquipInfo_Status_key") + "='AttackPower' THEN CAST("
            + c.get("EquipInfo_Status_value") + " AS REAL) END", c.get("src_file"));
    return "INSERT OR IGNORE INTO item_detail(equip_id,item_def_id,name_key,name_cn,icon_path,"
        + "mesh_path,item_level,grade,equip_category,equip_part,base_status_id,drop_model_category,"
        + "attack_power,src_file) SELECT " + select + " FROM ItemInfo WHERE " + ELIGIBLE
        + " AND NOT EXISTS (SELECT 1 FROM item_detail AS cached WHERE cached.equip_id=ItemInfo.row_id)";
  }
}
