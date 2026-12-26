/* 【模块职责】从按 row_id 排列的原生目录索引选出每个定义的首个来源文件。
 * 【上游入口与下游输出】NPC 生命与掉落迁移共用此表；索引顺序也是文件的访问顺序。
 * 【线程模型与不变量】沿用迁移已有连接和事务；后续同名定义不能抢占先登记的来源。
 * 【安全修改指南】修改来源选择时同时验证重复 ID、两个文件和空目录的导入结果。
 */
package org.jfzr.data;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

final class NpcDefinitionSources {
  static final String ROOT_NPCS =
      "SELECT Id,src_file FROM Npc WHERE COALESCE(_parent_type,'')='' ORDER BY row_id";
  static final String DROP_NPCS = "SELECT Id,src_file FROM NpcDropInfo ORDER BY row_id";
  static final String RACES = "SELECT Id,src_file FROM RaceInfo ORDER BY row_id";

  private NpcDefinitionSources() {}

  static Map<String, String> firstFiles(Statement statement, String query) throws SQLException {
    var sources = new LinkedHashMap<String, String>();
    try (ResultSet rows = statement.executeQuery(query)) {
      while (rows.next()) {
        sources.putIfAbsent(rows.getString(1), rows.getString(2));
      }
    }
    return sources;
  }
}
