/* 【职责】名单、当前出战、单只详情与远征投影复用同一宠物行布局。
 * 【上下游】查询已存在的实例表与可选换形表，输出生命周期服务的 PetInstance。
 * 【不变量】前十四个槽位固定；无换形表仍采用本次规则的百分比，不写入兼容数据。
 * 【修改指南】改列顺序时一起核对新/旧结构、换形默认值、原始形态和更新时间。 */
package org.jfzr.feature;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;

final class PetInstanceRows {
  private PetInstanceRows() {}

  static String select(boolean transformTable) {
    return select(transformTable, "");
  }

  static String withExpedition(boolean transformTable, PetExpeditionBindings bindings) {
    return select(transformTable, ", " + bindings.rosterColumn());
  }

  private static String select(boolean transformTable, String extraColumn) {
    String fields = """
        SELECT p.pet_serial, p.character_id, p.pet_id, p.level, p.exp, p.satiety,
               p.max_satiety, p.evolve_stage, p.summoned, p.shape_id,
        """;
    if (!transformTable) {
      return fields + "p.shape_id, '', ?, p.updated_at" + extraColumn + " FROM p19_pet_instance p";
    }
    return fields + """
        COALESCE(t.base_shape_id, p.shape_id), COALESCE(t.talent_data, ''),
        COALESCE(t.status_percentage, ?), MAX(p.updated_at, COALESCE(t.updated_at, p.updated_at))
        """ + extraColumn + " FROM p19_pet_instance p"
        + " LEFT JOIN p19_pet_transform_state t ON p.pet_serial = t.pet_serial";
  }

  static PetInstance read(ResultSet row) throws SQLException {
    return new PetInstance(
        row.getLong(1),
        row.getLong(2),
        row.getString(3),
        row.getInt(4),
        row.getLong(5),
        row.getInt(6),
        row.getInt(7),
        row.getInt(8),
        row.getInt(9) != 0,
        row.getString(10),
        row.getString(11),
        row.getString(12),
        row.getInt(13),
        row.getLong(14));
  }
}
