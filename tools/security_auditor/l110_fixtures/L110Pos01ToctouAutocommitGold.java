package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

/** 正样本 01：自动提交模式下先读余额再扣金币（TOCTOU）。 */
public final class L110Pos01ToctouAutocommitGold {
  public boolean spendGoldAutocommit(Database db, long charId, long cost) throws Exception {
    try (Connection conn = db.open()) {
      long gold = 0L;
      try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
        ps.setLong(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            gold = rs.getLong(1);
          }
        }
      }
      if (gold < cost) {
        return false;
      }
      try (PreparedStatement upd = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
        upd.setLong(1, gold - cost);
        upd.setLong(2, charId);
        upd.executeUpdate();
      }
      return true;
    }
  }
}
