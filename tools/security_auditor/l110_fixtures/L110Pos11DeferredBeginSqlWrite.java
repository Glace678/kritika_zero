package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.TransactionRollback;

/** 正样本 11：显式 BEGIN DEFERRED 事务中执行写入引发 WAL 写升级。 */
public final class L110Pos11DeferredBeginSqlWrite {
  public void beginDeferredThenInsert(Database db, long charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("BEGIN DEFERRED");
      try {
        stmt.executeUpdate(
            "INSERT INTO character_inventory(character_id, item_id, stack_count) VALUES("
                + charId + ",'" + itemId + "',1)");
        stmt.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(stmt, failure);
        throw failure;
      }
    }
  }
}
