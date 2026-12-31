package org.jfzr.l110.fixtures;

import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;

/** 负样本 09：使用单次 EconomyTransaction.write 原子执行扣费与装备变更（安全）。 */
public final class L110Neg09EconomyTransactionWrite {
  public long enhanceAtomic(Database db, long charId, long fee, long equipId) throws Exception {
    return EconomyTransaction.write(db, conn -> {
      long nextGold = EconomyTransaction.gold(conn, charId, -fee);
      EconomyTransaction.change(
          conn, "UPDATE character_equipment SET enhance_level = enhance_level + 1 WHERE id=?", equipId);
      return nextGold;
    });
  }
}
