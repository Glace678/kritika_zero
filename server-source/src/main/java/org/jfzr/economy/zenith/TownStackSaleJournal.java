/* 【模块职责】按原商人票据为普通堆叠的部分及整堆出售与回购记金币和物品双录。
 * 【上游入口与下游输出】TownShopSync 在未被保险箱接管时调用；钱包更新后写入统一账本。
 * 【线程模型与不变量】沿用同一 BEGIN IMMEDIATE；部分出售保留原槽 UID，整堆出售核对余量为零。
 * 【安全修改指南】不要用行号替代原 UID；无已入账票据不补历史，并与保险箱严格互斥。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.Database;

public final class TownStackSaleJournal {
  private static final int SELL = 0xBE87;
  private static final int BATCH_SELL = 0xFA1F;
  private static final int REBUY = 0xBF00;
  private static final String SHOP = "shop";
  private static final String SHOP_ACCOUNT = "system:shop";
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
    private final boolean full;

    private Sale(long owner, long row, Stock before, int units, long unitGold, boolean full) {
      this.owner = owner;
      this.row = row;
      this.before = before;
      this.units = units;
      this.unitGold = unitGold;
      this.full = full;
    }

    public void record(Connection db, long ticket, String vendor, long beforeGold, long afterGold, long dia)
        throws SQLException {
      record(db, ticket, vendor, beforeGold, afterGold, dia, SELL);
    }

    public void record(
        Connection db, long ticket, String vendor, long beforeGold, long afterGold, long dia, int opcode)
        throws SQLException {
      if (opcode != SELL && opcode != BATCH_SELL) {
        throw new SQLException("Unsupported merchant sale opcode: 0x" + Integer.toHexString(opcode));
      }
      int remaining = before.count() - units;
      long proceeds = Math.multiplyExact(unitGold, units);
      boolean stockOk = full
          ? remaining == 0 && stock(db, owner, row) == null
          : remaining > 0
              && new Stock(before.item(), before.uid(), before.tab(), before.slot(), remaining)
                  .equals(stock(db, owner, row));
      if (!stockOk || afterGold != Math.addExact(beforeGold, proceeds)) {
        throw new SQLException("Merchant sale state diverged");
      }
      var lot = new Lot(owner, vendor, ticket, before.uid(), before.item(), units, proceeds, full);
      verifyTicket(db, lot, row);
      if (full) {
        // Its verified buyback ticket now holds the stock; the bag-row check above requires absence.
        StockIdentity.verify(db, before.uid(), 1);
      } else {
        StockIdentity.assertStack(db, owner, before.uid(), before.item(), remaining);
      }
      StockIdentity.assertWallet(db, owner, afterGold, dia);
      String asset = UnifiedGameLedgerRepository.item(before.item());
      var journal = new UnifiedGameLedgerRepository(db, opcode, lot.key("sell"));
      journal.consume(owner, SHOP, asset, before.uid(), units, remaining);
      journal.grant(owner, SHOP, "GOLD", 0, proceeds, afterGold);
    }
  }

  public static Sale capture(Connection db, Database database, long owner, long row,
      int count, int units, long unitGold) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || !StockIdentity.hasIdentityColumns(db)) {
      return null;
    }
    if (units <= 0 || units > count || unitGold < 0L) {
      throw new IllegalArgumentException("Invalid merchant sale units or unitGold");
    }
    var before = stock(db, owner, row);
    if (before == null || before.uid() == 0 || before.count() != count) {
      throw new SQLException("Merchant sale has no canonical source UID");
    }
    LedgerSchema.install(db);
    if (StockIdentity.owned(db, owner, row) != before.uid()) {
      throw new SQLException("Merchant sale stock ownership diverged");
    }
    StockIdentity.assertStack(db, owner, before.uid(), before.item(), count);
    return new Sale(owner, row, before, units, unitGold, units == count);
  }

  public record Lot(
      long owner, String vendor, long ticket, long parent, String item, int count, long price, boolean full) {
    private String key(String action) {
      String prefix = full ? "town-full:" : "town-partial:";
      return prefix + action + ":" + ticket + ":" + owner + ":" + vendor;
    }
  }

  public static final class Repurchase {
    private final Lot lot;
    private final long gold;
    private final long dia;

    private Repurchase(Lot lot, long gold, long dia) {
      this.lot = lot;
      this.gold = gold;
      this.dia = dia;
    }

    public void record(Connection connection, long row, int tab, int slot, long wallet) throws SQLException {
      var item = stock(connection, lot.owner(), row);
      boolean uidOk = item != null && item.uid() != 0 && (lot.full() || item.uid() != lot.parent());
      if (!uidOk || item.count() != lot.count()
          || !lot.item().equals(item.item()) || item.tab() != tab || item.slot() != slot
          || Math.subtractExact(gold, lot.price()) != wallet) {
        throw new SQLException("Merchant repurchase item or wallet diverged");
      }
      StockIdentity.assertStack(connection, lot.owner(), item.uid(), item.item(), item.count());
      StockIdentity.assertWallet(connection, lot.owner(), wallet, dia);
      var journal = new UnifiedGameLedgerRepository(connection, REBUY, lot.key("restore"));
      journal.consume(lot.owner(), SHOP, "GOLD", 0, lot.price(), wallet);
      journal.grant(lot.owner(), SHOP, UnifiedGameLedgerRepository.item(item.item()),
          item.uid(), item.count(), item.count());
    }
  }

  public static Repurchase tracked(Connection connection, Database database, Lot lot) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()
        || !StockIdentity.table(connection, "economy_ledger_tx")) {
      return null;
    }
    long tx = scalar(connection, "SELECT coalesce((SELECT tx_id FROM economy_ledger_tx"
        + " WHERE request_key=? AND reason_opcode IN (?,?)),0)", lot.key("sell"), SELL, BATCH_SELL);
    if (tx != 0) {
      verifySale(connection, lot, tx);
    } else {
      long batchTx = findBatchSaleTx(connection, lot);
      if (batchTx == 0) {
        return null;
      }
      verifyBatchSale(connection, lot, batchTx);
    }
    long gold = scalar(connection, "SELECT gold FROM game_character WHERE id=?", lot.owner());
    long dia = scalar(connection, "SELECT dia FROM game_character WHERE id=?", lot.owner());
    return new Repurchase(lot, gold, dia);
  }

  private static void verifyTicket(Connection db, Lot lot, long row) throws SQLException {
    long matching = scalar(db, """
        SELECT count(*) FROM track2_merchant_sale
        WHERE id=? AND owner=? AND vendor=? AND original_instance=? AND was_full=?
          AND ((coalesce(serial_hi,0)<<32)|(serial_lo&4294967295))=?
          AND item_id=? AND amount=? AND sold_for=?
        """, lot.ticket(), lot.owner(), lot.vendor(), row, lot.full() ? 1 : 0,
        lot.parent(), lot.item(), lot.count(), lot.price());
    if (matching != 1) {
      throw new SQLException("Merchant sale disagrees with its native ticket");
    }
  }

  private static void verifySale(Connection db, Lot lot, long tx) throws SQLException {
    String entry = """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE tx_id=? AND pair_no=? AND source_account=? AND sink_account=?
          AND asset_type=? AND item_uid=? AND abs(delta_amount)=?
        """;
    String owner = UnifiedGameLedgerRepository.player(lot.owner());
    String asset = UnifiedGameLedgerRepository.item(lot.item());
    if (lot.parent() == 0 || lot.count() <= 0 || lot.price() <= 0 || !canonical(db, lot.vendor())
        || scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE tx_id=?", tx) != 4
        || scalar(db, entry, tx, 1, owner, SHOP_ACCOUNT, asset, lot.parent(), lot.count()) != 2
        || scalar(db, entry, tx, 2, SHOP_ACCOUNT, owner, "GOLD", 0, lot.price()) != 2) {
      throw new SQLException("Merchant repurchase has a mismatched sale journal");
    }
  }

  private static long findBatchSaleTx(Connection db, Lot lot) throws SQLException {
    if (lot.owner() <= 0 || lot.parent() == 0 || lot.count() <= 0 || lot.price() <= 0
        || lot.item() == null || lot.item().isBlank()) {
      return 0L;
    }
    String owner = UnifiedGameLedgerRepository.player(lot.owner());
    String asset = UnifiedGameLedgerRepository.item(lot.item());
    return scalar(db, """
        SELECT coalesce((
          SELECT t.tx_id
          FROM economy_ledger_tx t
          JOIN economy_double_entry_journal j ON j.tx_id = t.tx_id
          WHERE t.reason_opcode = ?
            AND j.source_account = ?
            AND j.sink_account = ?
            AND j.asset_type = ?
            AND j.item_uid = ?
            AND j.side = 1
            AND j.delta_amount = ?
          ORDER BY t.tx_id DESC
          LIMIT 1
        ), 0)
        """, BATCH_SELL, owner, SHOP_ACCOUNT, asset, lot.parent(), lot.count());
  }

  private static void verifyBatchSale(Connection db, Lot lot, long tx) throws SQLException {
    String owner = UnifiedGameLedgerRepository.player(lot.owner());
    long goldMatched = scalar(db, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE tx_id = ?
          AND source_account = ?
          AND sink_account = ?
          AND asset_type = 'GOLD'
          AND item_uid = 0
          AND side = 1
          AND delta_amount >= ?
        """, tx, SHOP_ACCOUNT, owner, lot.price());
    if (!canonical(db, lot.vendor()) || goldMatched < 1) {
      throw new SQLException("Merchant repurchase has a mismatched sale journal");
    }
  }

  private static boolean canonical(Connection db, String vendor) throws SQLException {
    return scalar(db, """
        SELECT EXISTS(SELECT 1 FROM FixedNpcInfo f JOIN ShopInfo i ON i.row_id=f.Shop_row_id
          WHERE f.Id=? AND f.Shop_table='ShopInfo' AND i.IsCanonical=1)
        """, vendor) == 1;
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
