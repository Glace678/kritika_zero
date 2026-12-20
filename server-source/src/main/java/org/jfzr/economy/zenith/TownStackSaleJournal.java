/*
 * 【模块职责】为普通商人部分出售记录原堆叠物品及金币的双录。
 * 【上游入口与下游输出】TownShopSync 在真实卖价及背包槽位确定后调用；钱包更新后写入统一账本。
 * 【线程模型与不变量】沿用同一 BEGIN IMMEDIATE；堆叠必须留在原实例、原槽位及原 UID。
 * 【安全修改指南】不要用行号代替原 UID；整件回购、完整堆出售及旧账模式不进入本路径。
 */
package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class TownStackSaleJournal {
  private static final String STOCK = """
      SELECT v.item_id, (coalesce(v.item_serial_hi,0)<<32)|(v.item_serial&4294967295),
        v.tab,v.slot_index,v.stack_count
      FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      WHERE v.id=? AND v.character_id=? AND v.equipped=0
      """;

  private TownStackSaleJournal() {}

  private record Stock(String item, long uid, int tab, int slot, int count) {}

  public static final class Sale {
    private final long owner;
    private final long row;
    private final Stock before;
    private final int units;
    private final long unitGold;
    private final UnifiedGameLedgerRepository journal;

    private Sale(long owner, long row, Stock before, int units, long unitGold,
        UnifiedGameLedgerRepository journal) {
      this.owner = owner;
      this.row = row;
      this.before = before;
      this.units = units;
      this.unitGold = unitGold;
      this.journal = journal;
    }

    public void record(Connection db, long beforeGold, long afterGold, long dia) throws SQLException {
      int remaining = before.count() - units;
      var expected = new Stock(before.item(), before.uid(), before.tab(), before.slot(), remaining);
      long proceeds = Math.multiplyExact(unitGold, units);
      if (!expected.equals(stock(db, owner, row)) || afterGold != Math.addExact(beforeGold, proceeds)) {
        throw new SQLException("Partial merchant sale state diverged");
      }
      StockIdentity.assertStack(db, owner, before.uid(), before.item(), remaining);
      StockIdentity.assertWallet(db, owner, afterGold, dia);
      String asset = UnifiedGameLedgerRepository.item(before.item());
      journal.consume(owner, "shop", asset, before.uid(), units, remaining);
      journal.grant(owner, "shop", "GOLD", 0, proceeds, afterGold);
    }
  }

  public static Sale capture(Connection db, Database database, long owner, long row,
      int count, int units, long unitGold) throws SQLException {
    if (units >= count || !database.solo().enabled() || !UnifiedGameLedgerRepository.enabled()
        || !StockIdentity.hasIdentityColumns(db)) {
      return null;
    }
    var before = stock(db, owner, row);
    if (before == null || before.uid() == 0 || before.count() != count) {
      throw new SQLException("Partial merchant sale has no canonical source UID");
    }
    var journal = new UnifiedGameLedgerRepository(db, 0xBE87, null);
    if (StockIdentity.owned(db, owner, row) != before.uid()) {
      throw new SQLException("Partial merchant sale stock ownership diverged");
    }
    StockIdentity.assertStack(db, owner, before.uid(), before.item(), count);
    return new Sale(owner, row, before, units, unitGold, journal);
  }

  private static Stock stock(Connection db, long owner, long row) throws SQLException {
    try (var read = db.prepareStatement(STOCK)) {
      read.setLong(1, row);
      read.setLong(2, owner);
      try (var found = read.executeQuery()) {
        if (!found.next()) {
          return null;
        }
        return new Stock(found.getString(1), found.getLong(2), found.getInt(3), found.getInt(4), found.getInt(5));
      }
    }
  }
}
