// Synthetic L109 fixture: AC-001 negative (Math.multiplyExact, BigInteger, headroom guard, SQL clamp)
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public final class L109_ac001_neg_exact_and_headroom {
  public int computeExactFee(int unitGold, int count) {
    return Math.multiplyExact(unitGold, count);
  }

  public long computeBigIntPayout(long stake, long pool, long totalWin) {
    BigInteger exact = BigInteger.valueOf(stake)
        .multiply(BigInteger.valueOf(pool))
        .divide(BigInteger.valueOf(totalWin));
    return exact.longValueExact();
  }

  public long creditWithHeadroom(long currentGold, long payout) {
    if (payout > (long) Integer.MAX_VALUE - currentGold) {
      throw new IllegalArgumentException("Wallet overflow");
    }
    return Math.addExact(currentGold, payout);
  }

  public void creditClampedSql(Connection conn, long characterId, int gold) throws SQLException {
    String sql = "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold BETWEEN 0 AND ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, gold);
      ps.setLong(2, characterId);
      ps.setLong(3, (long) Integer.MAX_VALUE - gold);
      ps.executeUpdate();
    }
  }
}
