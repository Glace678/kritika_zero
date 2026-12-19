/*
 * 【模块职责】只读说明已经进入正常角色面板的静态普通鉴定词条。
 * 【上游入口与下游输出】正常 0x221A 完成后可选调用；核对同一装备快照的输入与已发布面板。
 * 【线程模型与不变量】只处理已穿戴实例和单一原版鉴定来源；不写数据库、技能、角色或协议。
 * 【安全修改指南（供人类与轻量 AI 阅读）】持久值包含鉴定与底值，不重造随机词条或把它称为独立增量。
 */
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;

public final class WornOptionAudit {
  private static final String QUERY = """
      SELECT s.status_key,s.value
        FROM equipment_instance_status AS s
        JOIN character_inventory AS i ON i.id=s.instance_id
       WHERE i.character_id=? AND i.id=? AND i.equipped=1
         AND s.kind='STATUS' AND s.source='p3:SDB-identify'
       ORDER BY s.status_key LIMIT 257
      """;

  public record Entry(String slot, String stat, float resolvedItemValue, double panelContribution,
                      double finalPanelValue) {}

  private WornOptionAudit() {}

  public static List<Entry> inspect(Database db, EquipmentSnapshot equipment,
      PlayerStatusCalculator.Result published) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement select = connection.prepareStatement(QUERY)) {
      List<Entry> result = new ArrayList<>();
      int steps = ZenithWeaponCurve.steps(db.solo(), equipment);
      select.setLong(1, equipment.characterId());
      for (var item : equipment.items()) {
        select.setLong(2, item.inventoryId());
        visit(db, select, item, steps, published, result);
      }
      return List.copyOf(result);
    }
  }

  private static void visit(Database db, PreparedStatement select, EquipmentSnapshot.Item item,
      int steps, PlayerStatusCalculator.Result published, List<Entry> result) throws SQLException {
    int fields = 0;
    int rank = ZenithWeaponCurve.primaryRank(item, steps);
    try (var rows = select.executeQuery()) {
      while (rows.next()) {
        if (++fields > 256) {
          throw new SQLException("Invalid count of resolved item statuses");
        }
        String key = rows.getString(1);
        float input = rows.getFloat(2);
        Float snapshot = item.status().get(key);
        Double panel = published.values().get(key);
        if (snapshot == null || panel == null || !Float.isFinite(input)
            || Float.floatToRawIntBits(input) != Float.floatToRawIntBits(snapshot)
            || !PlayerStatusCalculator.usesItemStatus(item, key)) {
          continue;
        }
        double contribution = PlayerStatusCalculator.effectiveItemStatus(db, item, rank, key, input);
        result.add(new Entry(item.slot(), key, input, contribution, panel));
      }
    }
  }
}
