package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 负样本 15：手工 BEGIN IMMEDIATE + COMMIT + TransactionRollback.statement + try-with-resources（安全）。 */
public final class L110Neg15ManualBeginImmediateWithRollback {
  public void manualImmediateSafe(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        tx.executeUpdate("UPDATE game_character SET gold = gold + 5 WHERE id=" + charId);
        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    }
  }
}
