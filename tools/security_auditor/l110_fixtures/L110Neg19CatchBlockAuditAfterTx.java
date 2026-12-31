package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;

/** 负样本 19：正常路径单次 runImmediate，catch 分支记录拦截审计日志（非拆单写，安全）。 */
public final class L110Neg19CatchBlockAuditAfterTx {
  public void bidWithBlockedAudit(Database db, long listingId, long amount) throws Exception {
    try {
      TradeModels.runImmediate(db, conn -> {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE auction_listings SET current_bid=? WHERE listing_id=?")) {
          ps.setLong(1, amount);
          ps.setLong(2, listingId);
          return ps.executeUpdate();
        }
      });
    } catch (IllegalStateException blocked) {
      TradeModels.runImmediate(db, conn -> {
        try (PreparedStatement logPs = conn.prepareStatement(
            "INSERT INTO p12_market_audit(event_type) VALUES('BLOCKED')")) {
          return logPs.executeUpdate();
        }
      });
      throw blocked;
    }
  }
}
