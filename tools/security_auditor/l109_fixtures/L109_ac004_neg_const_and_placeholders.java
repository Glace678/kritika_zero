package org.jfzr.l109.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;

public final class L109_ac004_neg_const_and_placeholders {
  private static final String COLUMNS =
      "item_id, uid_lo, uid_mid, uid_hi, class_code, attack_power";

  public static void queryByConstantColumns(Connection conn, long itemId) throws SQLException {
    String sql =
        "SELECT "
            + COLUMNS
            + " FROM weapon_uid_map"
            + " WHERE item_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
      }
    }
  }

  public static void queryWithNCopies(Connection conn, List<Long> ids) throws SQLException {
    String marks = String.join(",", Collections.nCopies(ids.size(), "?"));
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT instance,channel,color FROM p3_dye WHERE instance IN ("
                + marks
                + ") ORDER BY instance,channel")) {
      for (int i = 0; i < ids.size(); i++) {
        ps.setLong(i + 1, ids.get(i));
      }
      ps.executeQuery().close();
    }
  }

  public static void queryWithPlaceholderBuilder(Connection conn, List<String> entries)
      throws SQLException {
    StringBuilder sb = new StringBuilder("SELECT Id, SkillType FROM Skill WHERE Id IN (");
    for (int i = 0; i < entries.size(); i++) {
      sb.append(i == 0 ? "?" : ",?");
    }
    sb.append(')');
    try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
      for (int i = 0; i < entries.size(); i++) {
        ps.setString(i + 1, entries.get(i));
      }
      ps.executeQuery().close();
    }
  }
}
