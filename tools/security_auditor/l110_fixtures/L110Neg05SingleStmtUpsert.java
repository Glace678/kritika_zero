package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;

/** 负样本 05：单语句 ON CONFLICT UPSERT（安全）。 */
public final class L110Neg05SingleStmtUpsert {
  public void upsertLedgerSafe(Database db, long listingId, long fee) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO auction_fee_ledger(listing_id, fee_amount) VALUES(?,?) "
                + "ON CONFLICT(listing_id) DO UPDATE SET fee_amount=excluded.fee_amount")) {
      ps.setLong(1, listingId);
      ps.setLong(2, fee);
      ps.executeUpdate();
    }
  }
}
