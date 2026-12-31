// Synthetic L109 fixture: AC-006 positive (private stack deduction helper without <= 0 guard -> MEDIUM)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac006_pos_deduct_stack_no_guard {
  private static void deductInventoryStack(Connection conn, long rowId, int count) throws SQLException {
    String sql = "UPDATE character_inventory SET stack_count = stack_count - ? WHERE id = ? AND stack_count >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, count);
      ps.setLong(2, rowId);
      ps.setInt(3, count);
      ps.executeUpdate();
    }
  }
}
