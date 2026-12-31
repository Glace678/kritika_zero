package org.jfzr.l110.fixtures;

import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;

/** 正样本 06：跨两个独立 EconomyTransaction.write 拆单扣费与发装备。 */
public final class L110Pos06SplitTxEconomyWrite {
  public void craftGearSplit(Database db, long charId, long fee, String itemId) throws Exception {
    EconomyTransaction.write(db, conn -> EconomyTransaction.gold(conn, charId, -fee));
    EconomyTransaction.write(db, conn -> EconomyTransaction.change(
        conn, "INSERT INTO character_equipment(character_id, item_id) VALUES(?,?)", charId, itemId));
  }
}
