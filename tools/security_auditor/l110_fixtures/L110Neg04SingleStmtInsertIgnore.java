package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 04：单语句 INSERT OR IGNORE 幂等写邮件（安全）。 */
public final class L110Neg04SingleStmtInsertIgnore {
  public int insertMailIdempotent(Database db, long charId, String key, String title) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO character_mail(character_id, source_key, title) VALUES(?,?,?)")) {
      ps.setLong(1, charId);
      ps.setString(2, key);
      ps.setString(3, title);
      return ps.executeUpdate();
    }
  }
}
