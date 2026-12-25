/* 【模块职责】逐行读取排名、比赛历史或团本结果，按 SQL 已确定的顺序编号。
 * 【上下游】各业务查询负责过滤和绑定；本类只接管结果游标，不接管连接或事务。
 * 【不变量】空结果返回空列表；首行为 1，错误直接传回查询入口。
 * 【修改指南】各业务保持自己的列映射，不在这里写评分规则或改变排序。
 */
package org.jfzr.pvp;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class OrderedResults {
  private OrderedResults() {}

  @FunctionalInterface
  interface Row<T> {
    T read(ResultSet row, int position) throws SQLException;
  }

  static <T> List<T> read(PreparedStatement statement, Row<T> mapper) throws SQLException {
    List<T> result = new ArrayList<>();
    try (ResultSet row = statement.executeQuery()) {
      while (row.next()) {
        result.add(mapper.read(row, result.size() + 1));
      }
    }
    return result;
  }
}
