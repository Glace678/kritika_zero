// 【模块职责】让启动迁移沿用 JDBC 延迟事务，统一提交和回滚。
// 【上游入口与下游输出】调用方传入现成连接和迁移步骤；正常返回时提交一次。
// 【线程模型与不变量】步骤在调用线程执行，不借用连接、不切换成 BEGIN IMMEDIATE。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留原始写入异常，回滚失败只作附带原因。
package org.jfzr.data;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.TransactionRollback;

final class MigrationTransaction {
  private MigrationTransaction() {}

  @FunctionalInterface
  interface Work<E extends Exception> {
    void apply() throws E;
  }

  static <E extends Exception> void run(Connection connection, Work<E> migration)
      throws E, SQLException {
    connection.setAutoCommit(false);
    try {
      migration.apply();
      connection.commit();
    } catch (Exception failure) {
      TransactionRollback.connection(connection, failure);
      throw failure;
    }
  }
}
