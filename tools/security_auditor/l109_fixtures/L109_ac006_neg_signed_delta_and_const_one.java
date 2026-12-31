// Synthetic L109 fixture: AC-006 negative (signed delta primitive whitelist and literal stack_count - 1)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac006_neg_signed_delta_and_const_one {
  static long gold(Connection conn, long owner, long delta) throws SQLException {
    long next = Math.addExact(1000L, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Wallet out of bounds");
    }
    return next;
  }

  static void adjustCharacterWallet(Connection conn, long characterId, long goldDelta) throws SQLException {
    String sql = "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold BETWEEN 0 AND ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, goldDelta);
      ps.setLong(2, characterId);
      ps.setLong(3, (long) Integer.MAX_VALUE);
      ps.executeUpdate();
    }
  }

  private static int consumeScroll(Connection conn, long scrollId, int stackCount) throws SQLException {
    String sql = "UPDATE character_inventory SET stack_count = stack_count - 1 WHERE id = ? AND stack_count = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, scrollId);
      ps.setInt(2, stackCount);
      ps.executeUpdate();
      return stackCount - 1;
    }
  }
}
