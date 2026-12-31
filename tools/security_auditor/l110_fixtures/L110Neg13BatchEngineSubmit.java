package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.admin.SqliteWriteBatchEngine;

/** 负样本 13：通过 SqliteWriteBatchEngine.submit 串行事务提交（安全）。 */
public final class L110Neg13BatchEngineSubmit {
  public void enqueueGrant(SqliteWriteBatchEngine batchEngine, long charId, long gold) {
    batchEngine.submit(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold = gold + ? WHERE id=?")) {
        ps.setLong(1, gold);
        ps.setLong(2, charId);
        return ps.executeUpdate();
      }
    });
  }
}
