package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 负样本 12：TradeModels.runImmediate 2 跳保护传播（caller -> stepOne -> stepTwo，安全）。 */
public final class L110Neg12TwoHopProtectedHelper {
  public void settleSafe(Database db, long charId, long amount) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      stepOne(conn, charId, amount);
      return null;
    });
  }

  private static void stepOne(Connection conn, long charId, long amount) throws Exception {
    stepTwo(conn, charId, amount);
  }

  private static void stepTwo(Connection conn, long charId, long amount) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold = gold + ? WHERE id=?")) {
      ps.setLong(1, amount);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }
}
