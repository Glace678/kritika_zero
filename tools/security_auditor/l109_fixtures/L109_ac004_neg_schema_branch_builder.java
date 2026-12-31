package org.jfzr.l109.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

public final class L109_ac004_neg_schema_branch_builder {
  public static void queryWithSchemaBranches(
      Connection conn, long characterId, boolean hasSlotMap, boolean hasExpireTime)
      throws SQLException {
    StringBuilder sql = new StringBuilder();
    sql.append("SELECT e.slot, e.equip_id");
    sql.append(hasExpireTime ? ", v.expire_time" : ", NULL AS expire_time");
    sql.append(" FROM character_equipment e");
    if (hasSlotMap) {
      sql.append(" JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1");
    }
    sql.append(" WHERE e.character_id=?");
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      ps.setLong(1, characterId);
      ps.executeQuery().close();
    }
  }

  public static void runWithNumericSavepoint(Connection conn, long bindingId) throws SQLException {
    String savepoint = "mentor_grad_" + bindingId;
    try (Statement st = conn.createStatement()) {
      st.execute("SAVEPOINT " + savepoint);
      st.execute("RELEASE SAVEPOINT " + savepoint);
    }
  }
}
