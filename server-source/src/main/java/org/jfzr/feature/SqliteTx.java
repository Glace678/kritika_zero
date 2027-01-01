// 【模块职责】用同一份 SQLite 即时写锁执行一次业务，统一提交和异常回滚。
// 【上游入口与下游输出】商店与库存传入已打开的连接；归属查询和写入共享本次连接。
// 【线程模型与不变量】先获取 BEGIN IMMEDIATE，再读余额或容量；拒绝与异常都不留下局部写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】改事务策略须运行授权失败、并发限购与故障回滚用例。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Predicate;
import org.jfzr.redteam.guards.L099_SqliteRetryTxGuard;

final class SqliteTx {
  private SqliteTx() {}

  @FunctionalInterface
  interface Work<T> {
    T apply(Connection connection) throws Exception;
  }

  private static final class RejectedResultException extends RuntimeException {
    final Object value;

    RejectedResultException(Object value) {
      super(null, null, false, false);
      this.value = value;
    }
  }

  private static final class CheckedWorkException extends RuntimeException {
    final Exception original;

    CheckedWorkException(Exception original) {
      super(null, original, false, false);
      this.original = original;
    }
  }

  static <T> T withTransaction(Connection connection, Work<T> work) throws Exception {
    return withTransaction(connection, work, result -> true);
  }

  @SuppressWarnings("unchecked")
  static <T> T withTransaction(Connection connection, Work<T> work, Predicate<T> accepted)
      throws Exception {
    try {
      return L099_SqliteRetryTxGuard.runWriteWithRetry(
          connection,
          conn -> {
            T result;
            try {
              result = work.apply(conn);
            } catch (SQLException | RuntimeException failure) {
              throw failure;
            } catch (Exception checked) {
              throw new CheckedWorkException(checked);
            }
            if (!accepted.test(result)) {
              throw new RejectedResultException(result);
            }
            return result;
          },
          L099_SqliteRetryTxGuard.RetryPolicy.DEFAULT);
    } catch (RejectedResultException rejected) {
      return (T) rejected.value;
    } catch (CheckedWorkException wrapped) {
      throw wrapped.original;
    }
  }
}
