package org.jfzr.l110.fixtures;

import java.sql.PreparedStatement;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;

/** 负样本 10：使用 EconomyTransaction.begin 原子执行发信（安全）。 */
public final class L110Neg10EconomyTransactionBegin {
  public void sendRewardMail(Database db, long charId, long gold) throws Exception {
    EconomyTransaction.begin(db, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_mail(character_id, title, gold) VALUES(?, 'reward', ?)")) {
        ps.setLong(1, charId);
        ps.setLong(2, gold);
        ps.executeUpdate();
      }
      return null;
    });
  }
}
