/*
 * 【模块职责】保留数据库主故障并尝试回滚活动事务。
 * 【上游入口与下游输出】ClassSkillDao 或 QuestDao 将原 Statement 和原异常传给本方法。
 * 【线程模型与不变量】不打开连接；ROLLBACK 自身失败加入 suppressed，不能覆盖原故障。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用模拟 Statement 抛出回滚异常检查主因不变，不对关闭连接另启事务。
 */
package org.jfzr.data.dao;

import java.sql.Statement;

/** Reuses the active SQLite statement and preserves a failed rollback as a suppressed cause. */
final class TransactionRollback {
  private TransactionRollback() {}

  static void statement(Statement transaction, Exception failure) {
    try {
      transaction.execute("ROLLBACK");
    } catch (Exception suppressed) {
      failure.addSuppressed(suppressed);
    }
  }
}
