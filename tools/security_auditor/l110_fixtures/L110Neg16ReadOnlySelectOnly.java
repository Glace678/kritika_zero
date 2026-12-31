package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

/** 负样本 16：纯只读多条 SELECT 查询（无任何写入，安全）。 */
public final class L110Neg16ReadOnlySelectOnly {
  public long loadGoldAndMailCount(Database db, long charId) throws Exception {
    long total = 0L;
    try (Connection conn = db.open()) {
      try (PreparedStatement p1 = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
        p1.setLong(1, charId);
        try (ResultSet rs = p1.executeQuery()) {
          if (rs.next()) {
            total += rs.getLong(1);
          }
        }
      }
      try (PreparedStatement p2 = conn.prepareStatement("SELECT COUNT(*) FROM character_mail WHERE character_id=?")) {
        p2.setLong(1, charId);
        try (ResultSet rs = p2.executeQuery()) {
          if (rs.next()) {
            total += rs.getLong(1);
          }
        }
      }
    }
    return total;
  }
}
