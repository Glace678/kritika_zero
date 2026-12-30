/* 【模块职责】保留数据库主故障并尝试回滚活动事务。
 * 【上游入口与下游输出】迁移传连接、DAO 传原语句，保留抛错位置和回滚异常。
 * 【线程模型与不变量】不打开连接；ROLLBACK 自身失败加入 suppressed，不能覆盖原故障。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用模拟 Statement 抛出回滚异常检查主因不变，不对关闭连接另启事务。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.Statement;

/** Reuses the active SQLite statement and preserves a failed rollback as a suppressed cause. */
public final class TransactionRollback {
  private TransactionRollback() {}

  /** A SQLite trigger can already have rolled back; its error must remain the primary cause. */
  public static void connection(Connection transaction, Exception failure) {
    try {
      transaction.rollback();
    } catch (Exception rollbackFailure) {
      if (rollbackFailure != failure) {
        failure.addSuppressed(rollbackFailure);
      }
    }
  }

  public static void statement(Statement transaction, Exception failure) {
    try {
      transaction.execute("ROLLBACK");
    } catch (Exception rollbackFailure) {
      if (rollbackFailure != failure) {
        failure.addSuppressed(rollbackFailure);
      }
    }
  }
}
