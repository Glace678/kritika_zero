package org.jfzr.l109.fixtures;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

public final class L109_ac004_pos_value_concat {
  record DropRow(long row) {}

  public static void updateInventory(Connection connection, long id, int n, long instance, int count)
      throws SQLException {
    try (var ps =
        connection.prepareStatement(
            count == n
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=?"
                : "UPDATE character_inventory SET stack_count=stack_count-"
                    + n
                    + " WHERE id=? AND character_id=?")) {
      ps.setLong(1, instance);
      ps.setLong(2, id);
      ps.executeUpdate();
    }
  }

  public static void insertRow(Statement statement, DropRow first) throws SQLException {
    statement.execute("INSERT INTO temp.character_inventory VALUES(1,1," + first.row() + ")");
  }
}
