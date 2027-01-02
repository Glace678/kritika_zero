package org.jfzr.l110.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** 负样本 22：未声明 import static 调用 ensureSchema，不应被同包无关类的同名方法污染写表集合。 */
public final class L110Neg22SamePkgNoStaticImport {
  public void readListing(Database db, long listingId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT id FROM auction_listings WHERE id=?")) {
        ps.setLong(1, listingId);
        ps.executeQuery();
      }
      tx.commit();
    }
  }
}
