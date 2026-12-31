package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 01：单语句条件守卫扣点券（原子单语句，安全）。 */
public final class L110Neg01SingleStmtGuardedCash {
  public boolean deductCashSafe(Database db, long accountId, int amount) throws Exception {
    if (amount <= 0) {
      return false;
    }
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point >= ?")) {
      ps.setInt(1, amount);
      ps.setLong(2, accountId);
      ps.setInt(3, amount);
      return ps.executeUpdate() == 1;
    }
  }
}
