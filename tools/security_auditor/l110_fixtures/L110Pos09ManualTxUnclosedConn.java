package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 正样本 09：未使用 try-with-resources 打开连接且缺少 finally close() 导致连接泄漏。 */
public final class L110Pos09ManualTxUnclosedConn {
  public void writeWithoutClosingConnection(Database db, long charId) throws Exception {
    Connection conn = db.open();
    Statement tx = conn.createStatement();
    try {
      tx.execute("BEGIN IMMEDIATE");
      tx.executeUpdate("UPDATE game_character SET gold = gold + 10 WHERE id=" + charId);
      tx.execute("COMMIT");
    } catch (Exception failure) {
      TransactionRollback.statement(tx, failure);
      throw failure;
    }
  }
}
