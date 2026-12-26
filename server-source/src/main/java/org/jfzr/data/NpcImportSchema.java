/* 【模块职责】区分已经导入、缺失静态规则表、以及仅缺运行期表这三种状态。
 * 【上游入口与下游输出】NPC 生命、经验和掉落迁移据此决定跳过、补建运行期表或从原来源重新导入。
 * 【线程模型与不变量】在迁移自己的事务读取目录和标记；运行期记录不由静态来源重建。
 * 【安全修改指南】修改表清单时一起测试首启、只剩标记、重放和保留原有修改。
 */
package org.jfzr.data;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

enum NpcImportSchema {
  VITAL("npc_vital_import", "npc-life-v1", List.of(
      "npc_vital_level", "npc_vital_class", "npc_vital_default", "npc_vital_race", "npc_vital_policy"),
      List.of()),
  EXPERIENCE("monster_exp_import", "NpcStatus.lua + GeneralInfo_CN.xml v1", List.of(
      "monster_exp_curve", "monster_exp_multiplier", "monster_exp_level_diff", "monster_exp_setting"),
      List.of("monster_exp_death")),
  LOOT("monster_loot_import", "enabled-cn-v1", List.of(
      "monster_loot_rule", "monster_loot_npc", "monster_loot_npc_definition",
      "monster_loot_gold", "monster_loot_rank"),
      List.of("monster_loot_death", "monster_ground_loot", "monster_ground_status"));

  enum State { NEEDS_IMPORT, NEEDS_RUNTIME_TABLES, READY }

  private final int ruleCount;
  private final int tableCount;
  private final String catalogSql;
  private final String markerSql;

  NpcImportSchema(String marker, String version, List<String> rules, List<String> runtime) {
    var names = new java.util.ArrayList<String>();
    names.add(marker);
    names.addAll(rules);
    ruleCount = names.size();
    String ruleNames = quotedNames(names);
    names.addAll(runtime);
    tableCount = names.size();
    catalogSql = "SELECT count(*), sum(name COLLATE NOCASE IN (" + ruleNames + "))"
        + " FROM sqlite_schema WHERE type='table' AND name COLLATE NOCASE IN (" + quotedNames(names) + ")";
    markerSql = "SELECT 1 FROM " + marker + " WHERE source='" + version + "'";
  }

  // Names come solely from the fixed manifests above, never from a file or caller.
  private static String quotedNames(List<String> names) {
    return "'" + String.join("','", names) + "'";
  }

  State inspect(Statement statement) throws SQLException {
    int present;
    try (var rows = statement.executeQuery(catalogSql)) {
      rows.next();
      if (rows.getInt(2) != ruleCount) {
        return State.NEEDS_IMPORT;
      }
      present = rows.getInt(1);
    }
    try (var marker = statement.executeQuery(markerSql)) {
      if (!marker.next()) {
        return State.NEEDS_IMPORT;
      }
    }
    return present == tableCount ? State.READY : State.NEEDS_RUNTIME_TABLES;
  }
}
