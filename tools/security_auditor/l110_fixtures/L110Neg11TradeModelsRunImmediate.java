package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 负样本 11：TradeModels.runImmediate 1 跳传播至接收 Connection 的辅助方法（安全）。 */
public final class L110Neg11TradeModelsRunImmediate {
  public void updateTradeStatus(Database db, String tradeId) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      markConfirmed(conn, tradeId);
      return null;
    });
  }

  private static void markConfirmed(Connection conn, String tradeId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE trade_session SET status='CONFIRMED' WHERE trade_id=?")) {
      ps.setString(1, tradeId);
      ps.executeUpdate();
    }
  }
}
