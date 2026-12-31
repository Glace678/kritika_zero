package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.admin.SqliteWriteBatchEngine;

/** 负样本 14：通过 SqliteWriteBatchEngine.write 同步批量写事务提交（安全）。 */
public final class L110Neg14BatchEngineWrite {
  public int writeSync(SqliteWriteBatchEngine batchEngine, long charId, long gold) throws Exception {
    return batchEngine.write(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold = gold + ? WHERE id=?")) {
        ps.setLong(1, gold);
        ps.setLong(2, charId);
        return ps.executeUpdate();
      }
    });
  }
}
