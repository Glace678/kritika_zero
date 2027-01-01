// 【职责】给领域回归的自有 SQLite 夹具执行一条建表或准备数据的语句。
// 【入口与输出】角色、装备、宠物等测试传入隔离库与现有固定 SQL；不接收客户端数据。
// 【不变量】每条语句独立打开和关闭连接；保留各用例原有自动提交与异常语义。
// 【复核】如需覆盖多条语句的同一事务，应直接使用该用例的事务，而非本方法。
package org.jfzr.testing;

import java.sql.SQLException;
import org.jfzr.data.Database;

public final class SqliteFixture {
  private SqliteFixture() {}

  public static void executeSql(Database database, String sql) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }
}
