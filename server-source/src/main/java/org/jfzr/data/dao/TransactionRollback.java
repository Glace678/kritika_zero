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
