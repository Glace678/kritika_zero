package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;

/** 正样本 15：邮件与托管表跨方法写序倒置（character_mail <-> trade_escrow）。 */
public final class L110Pos15LockOrderMailEscrowPair {
  public void mailThenEscrow(Database db, long charId, long escrowId) throws Exception {
    EconomyTransaction.write(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement(
          "INSERT INTO character_mail(character_id, title, gold) VALUES(?, 'refund', 0)")) {
        p1.setLong(1, charId);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "UPDATE trade_escrow SET state='RETURNED' WHERE escrow_id=?")) {
        p2.setLong(1, escrowId);
        p2.executeUpdate();
      }
      return null;
    });
  }

  public void escrowThenMail(Database db, long charId, long escrowId) throws Exception {
    EconomyTransaction.write(db, conn -> {
      try (PreparedStatement p1 = conn.prepareStatement(
          "UPDATE trade_escrow SET state='CLAIMED' WHERE escrow_id=?")) {
        p1.setLong(1, escrowId);
        p1.executeUpdate();
      }
      try (PreparedStatement p2 = conn.prepareStatement(
          "INSERT INTO character_mail(character_id, title, gold) VALUES(?, 'claim', 0)")) {
        p2.setLong(1, charId);
        p2.executeUpdate();
      }
      return null;
    });
  }
}
