// Synthetic L109 fixture: AC-006 negative (proper <= 0 guard and < 0 trade escrow clear guard)
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac006_neg_positive_guard_deduct {
  public void deductGoldSafely(Connection conn, long characterId, long goldCost) throws SQLException {
    if (goldCost <= 0L) {
      throw new IllegalArgumentException("goldCost must be positive");
    }
    String sql = "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, goldCost);
      ps.setLong(2, characterId);
      ps.setLong(3, goldCost);
      ps.executeUpdate();
    }
  }

  public void putTradeCurrency(Connection conn, long ownerId, long amount) throws SQLException {
    if (ownerId <= 0L || amount < 0L || amount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid trade currency");
    }
    String sql = "UPDATE trade_escrow SET gold = gold - ? WHERE owner_id = ? AND gold >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setLong(2, ownerId);
      ps.setLong(3, amount);
      ps.executeUpdate();
    }
  }
}
