// 【模块职责】用同一份 SQLite 即时写锁执行一次业务，统一提交和异常回滚。
// 【上游入口与下游输出】商店与库存传入已打开的连接；归属查询和写入共享本次连接。
// 【线程模型与不变量】先获取 BEGIN IMMEDIATE，再读余额或容量；拒绝与异常都不留下局部写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】改事务策略须运行授权失败、并发限购与故障回滚用例。
package org.jfzr.feature;

import java.sql.Connection;
import java.util.function.Predicate;

final class SqliteTx {
  private SqliteTx() {}

  @FunctionalInterface
  interface Work<T> {
    T apply(Connection connection) throws Exception;
  }

  static <T> T withTransaction(Connection connection, Work<T> work) throws Exception {
    return withTransaction(connection, work, result -> true);
  }

  static <T> T withTransaction(Connection connection, Work<T> work, Predicate<T> accepted) throws Exception {
    try (var tx = new WriteTxn(connection)) {
      T result = work.apply(connection);
      if (accepted.test(result)) {
        tx.commit();
      }
      return result;
    }
  }
}
