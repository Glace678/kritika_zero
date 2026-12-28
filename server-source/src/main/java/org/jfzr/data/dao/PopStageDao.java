/* 【模块职责】按推荐等级筛选可进入的关卡候选。
 * 【上游入口与下游输出】GameContext 提供访问；selectableStages 读 StageInfo 的 STAGE 和 RecommandLevel。
 * 【线程模型与不变量】一次查询使用独立连接，按源 row_id 取候选；空或无法解析的等级定义仍放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测非 STAGE、无效区间和超出有效区间；候选不构成传送权限。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class PopStageDao {
  private final Database db;

  public PopStageDao(Database inputDb) {
    this.db = inputDb;
  }

  public List<String> selectableStages(int level) {
    var entries = new ArrayList<String>();
    String sql = """
        SELECT DISTINCT Id, IFNULL(RecommandLevel,'') FROM StageInfo
         WHERE IFNULL(StageType,'')='STAGE' ORDER BY row_id
        """;
    try (Connection connection = db.open();
        PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        String id = rows.getString(1);
        if (id != null && !id.isBlank() && levelInRange(rows.getString(2), level)) {
          entries.add(id);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "\u67e5\u53ef\u8fdb\u5165\u5173\u5361\u5931\u8d25: level=" + level, failure);
    }
    return entries;
  }

  private static boolean levelInRange(String range, int level) {
    if (range == null || range.isBlank()) {
      return true;
    }
    int open = range.indexOf('(');
    int close = range.lastIndexOf(')');
    if (open < 0 || close <= open) {
      return true;
    }
    String[] parts = range.substring(open + 1, close).split(",");
    if (parts.length < 2) {
      return true;
    }
    try {
      int minimum = Integer.parseInt(parts[0].trim());
      int maximum = Integer.parseInt(parts[1].trim());
      return level >= minimum && level <= maximum;
    } catch (NumberFormatException malformed) {
      return true; // Legacy definitions without a usable range remain selectable.
    }
  }
}
