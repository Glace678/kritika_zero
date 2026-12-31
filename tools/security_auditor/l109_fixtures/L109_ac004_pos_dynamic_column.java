package org.jfzr.l109.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public final class L109_ac004_pos_dynamic_column {
  public static String readStageColumn(Connection conn, String column, String stageId)
      throws SQLException {
    String sql = "SELECT " + column + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  public static void updateDailyTime(Connection conn, String table, long id, String time)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE " + table + " SET daily_time=? WHERE id=?")) {
      ps.setString(1, time);
      ps.setLong(2, id);
      ps.executeUpdate();
    }
  }
}
