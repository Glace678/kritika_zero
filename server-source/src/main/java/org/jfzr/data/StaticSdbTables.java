// 【模块职责】判断原版静态定义表或兼容视图是否存在，不读取任何游戏记录。
// 【上游入口与下游输出】怪物分类、血量、韧性、掉落与首领阶段共用同一 SQLite 元数据语义。
// 【线程模型与不变量】在调用者的当前连接查询；不在库之间缓存，“不存在”不能掩盖 SQL 故障。
// 【安全修改指南】保留参数绑定与 table/view 大小写兼容；用三种别名库重跑房间回归。
package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;

public final class StaticSdbTables {
  private StaticSdbTables() {}

  public static boolean contains(Connection connection, String name) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type IN ('table','view') AND name=? COLLATE NOCASE";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, name);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
