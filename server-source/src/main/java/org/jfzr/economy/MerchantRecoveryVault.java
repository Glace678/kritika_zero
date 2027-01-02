// 【模块职责】同一64槽保险箱保留正常商人出售的确定装备；原生回购16笔只是展示投影。
// 【上游入口与下游输出】TownShopSync 捕获并结算；BuyBackService 和授权的保险箱读取共享同一兑现销账。
// 【线程模型与不变量】出售、余额、投影、持久快照和双录同事务；对已关联票据永不回退分配新序列。
// 【安全修改指南】保留原槽和真实道具字节复核；序列冲突只能拒绝，不能用库存分配器替代。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/** Opt-in merchant sidecar for the existing shared recovery snapshots. */
public final class MerchantRecoveryVault {
  private static final String TABLE = "p14_merchant_recovery";
  private static final String ACCOUNT = "merchant_recovery";
  private static final int SELL = 0xBE87;
  private static final int REBUY = 0xBF00;
  private final Database database;

  public record SaleIntent(long owner, String vendor, long instance, int quantity, long price) {}
  public record Offer(long ticket, String vendor, String item, int plus, long price) {}

  public static final class Pending {
    private final SaleIntent sale;
    private final SalvageVaultSnapshot.Ticket item;
    private final UnifiedGameLedgerRepository ledger;

    private Pending(SaleIntent sale, SalvageVaultSnapshot.Ticket item, UnifiedGameLedgerRepository ledger) {
      this.sale = sale;
      this.item = item;
      this.ledger = ledger;
    }
  }

  private record Entry(long ticket, long legacy, String vendor, long price) {}

  public MerchantRecoveryVault(Database database) {
    this.database = database;
  }

  private static boolean enabled(Database db) {
    return db.solo().enabled() && UnifiedGameLedgerRepository.enabled()
        && Boolean.getBoolean("jfzr.p14.merchantRecoveryVault");
  }

  /** Invoked only after normal price and owned bag identity were resolved by TownShopSync. */
  public static Pending capture(Connection connection, Database db, SaleIntent sale) throws SQLException {
    if (!enabled(db) || sale.quantity() != 1 || !singleton(connection, sale)) {
      return null;
    }
    SalvageRecoveryVault.prepare(connection, sale.owner(), 1);
    makeTable(connection);
    var ledger = new UnifiedGameLedgerRepository(connection, SELL, null);
    long ticket = SalvageVaultSnapshot.capture(connection, sale.owner(), sale.instance(), 0);
    return new Pending(sale, SalvageVaultSnapshot.stored(connection, sale.owner(), ticket), ledger);
  }

  private static boolean singleton(Connection connection, SaleIntent sale) throws SQLException {
    String expireGuard = SalvageVaultSnapshot.hasExpireTime(connection)
        ? " AND (v.expire_time IS NULL OR v.expire_time='')"
        : "";
    return SalvageVaultSnapshot.count(connection, """
        SELECT count(*) FROM character_inventory v
        JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        WHERE v.id=? AND v.character_id=? AND v.stack_count=1 AND v.equipped=0
          AND CAST(i.MaxStackCount AS INTEGER)=1""" + expireGuard, sale.instance(), sale.owner()) == 1;
  }

  private static void makeTable(Connection connection) throws SQLException {
    try (var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_merchant_recovery (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            legacy_sale INTEGER NOT NULL UNIQUE CHECK(legacy_sale>0),
            vendor TEXT NOT NULL CHECK(length(vendor)>0),
            price INTEGER NOT NULL CHECK(price BETWEEN 1 AND 2147483647)
          ) STRICT
          """);
    }
  }

  /** Must follow bag removal and still be inside the sale write transaction. */
  public static void settle(Connection connection, Pending pending, long legacy, long wallet) throws SQLException {
    if (pending == null) {
      return;
    }
    var sale = pending.sale;
    var saved = pending.item;
    var entry = new Entry(saved.id(), legacy, sale.vendor(), sale.price());
    if (!matchesProjection(connection, saved, entry)
        || Math.addExact(EconomyTransaction.wallet(connection, sale.owner()), sale.price()) != wallet) {
      throw new SQLException("Merchant recovery sale projection or balance diverged");
    }
    assertSoldCustody(connection, sale.owner(), saved.id(), entry.legacy(), saved.uid());
    cleanupSoldCompanionRows(connection, sale.owner(), saved.item().id());
    SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, """
        INSERT INTO p14_merchant_recovery(ticket,legacy_sale,vendor,price) VALUES(?,?,?,?)
        """, entry.ticket(), entry.legacy(), entry.vendor(), entry.price()));
    String item = UnifiedGameLedgerRepository.item(saved.item().itemId());
    pending.ledger.consume(sale.owner(), ACCOUNT, item, saved.uid(), 1, 0);
    pending.ledger.grant(sale.owner(), ACCOUNT, "GOLD", 0, sale.price(), wallet);
  }

  private static void assertSoldCustody(
      Connection connection, long owner, long ticket, long legacySale, long uid) throws SQLException {
    long inBag = SalvageVaultSnapshot.count(connection, """
        SELECT count(*) FROM character_inventory
        WHERE character_id=? AND COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)=?
        """, owner, uid);
    long inVault = SalvageVaultSnapshot.count(connection, """
        SELECT count(*) FROM p14_salvage_recovery
        WHERE ticket=? AND character_id=? AND ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))=?
        """, ticket, owner, uid);
    long inSale = SalvageVaultSnapshot.count(connection, """
        SELECT count(*) FROM track2_merchant_sale
        WHERE id=? AND owner=? AND was_full=1 AND ((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295))=?
        """, legacySale, owner, uid);
    if (inBag != 0 || inVault != 1 || inSale != 1) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
    StockIdentity.verify(connection, uid, 2);
  }

  private static void cleanupSoldCompanionRows(Connection connection, long owner, long instanceId)
      throws SQLException {
    if (SalvageVaultSnapshot.count(
        connection, "SELECT count(*) FROM character_inventory WHERE id=?", instanceId) != 0) {
      throw new SQLException("Sold equipment row still exists in character_inventory");
    }
    if (TradeModels.tableExists(connection, "character_item_enchants")) {
      EconomyTransaction.change(connection,
          "DELETE FROM character_item_enchants WHERE character_id=? AND inventory_id=?",
          owner, instanceId);
    }
    if (TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      EconomyTransaction.change(connection,
          "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?",
          owner, instanceId);
    }
  }

  static boolean exists(Connection connection) throws SQLException {
    return StockIdentity.table(connection, TABLE);
  }

  static boolean isMerchant(Connection connection, long ticket) throws SQLException {
    return exists(connection) && SalvageVaultSnapshot.count(connection,
        "SELECT count(*) FROM p14_merchant_recovery WHERE ticket=?", ticket) == 1;
  }

  public List<Offer> offers(long authorizedOwner) throws SQLException {
    requireEnabled(database, authorizedOwner);
    try (var connection = database.open()) {
      if (!exists(connection)) {
        return List.of();
      }
      var out = new ArrayList<Offer>();
      try (var read = connection.prepareStatement("""
          SELECT v.ticket,m.vendor,v.item_id,v.enhance_level,m.price
          FROM p14_salvage_recovery v JOIN p14_merchant_recovery m USING(ticket)
          WHERE v.character_id=? ORDER BY v.ticket DESC LIMIT 64
          """)) {
        read.setLong(1, authorizedOwner);
        try (var rows = read.executeQuery()) {
          while (rows.next()) {
            out.add(new Offer(
                rows.getLong(1), rows.getString(2), rows.getString(3), rows.getInt(4), rows.getLong(5)));
          }
        }
      }
      return List.copyOf(out);
    }
  }

  public BuyBackService.Restored restore(long authorizedOwner, long ticket) throws Exception {
    requireEnabled(database, authorizedOwner);
    return EconomyTransaction.write(database, connection -> {
      var entry = byTicket(connection, authorizedOwner, ticket);
      if (entry == null) {
        throw new IllegalArgumentException("No valid merchant recovery for this character");
      }
      return restoreLocked(connection, authorizedOwner, entry);
    });
  }

  // The caller has already proved the exact active native advertisement, under this reservation.
  static BuyBackService.Restored restoreAdvertised(
      Connection connection, Database db, long owner, String vendor, long legacy) throws Exception {
    if (!exists(connection)) {
      return null;
    }
    var entry = byLegacy(connection, owner, vendor, legacy);
    if (entry == null) {
      return null;
    }
    requireEnabled(db, owner);
    return restoreLocked(connection, owner, entry);
  }

  private static Entry byLegacy(Connection connection, long owner, String vendor, long legacy)
      throws SQLException {
    try (var read = connection.prepareStatement("""
        SELECT m.ticket,m.vendor,m.price,v.character_id FROM p14_merchant_recovery m
        LEFT JOIN p14_salvage_recovery v USING(ticket) WHERE m.legacy_sale=?
        """)) {
      read.setLong(1, legacy);
      try (var row = read.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        if (row.getLong(4) != owner || !vendor.equals(row.getString(2))) {
          throw new IllegalArgumentException("Merchant recovery owner or vendor changed");
        }
        return new Entry(row.getLong(1), legacy, vendor, row.getLong(3));
      }
    }
  }

  private static Entry byTicket(Connection connection, long owner, long id) throws SQLException {
    if (id <= 0 || !exists(connection)) {
      return null;
    }
    try (var read = connection.prepareStatement("""
        SELECT m.legacy_sale,m.vendor,m.price FROM p14_merchant_recovery m
        JOIN p14_salvage_recovery v USING(ticket) WHERE m.ticket=? AND v.character_id=?
        """)) {
      read.setLong(1, id);
      read.setLong(2, owner);
      try (var row = read.executeQuery()) {
        if (row.next()) {
          return new Entry(id, row.getLong(1), row.getString(2), row.getLong(3));
        }
        return null;
      }
    }
  }

  private static void requireEnabled(Database db, long owner) {
    if (owner <= 0 || !enabled(db)) {
      throw new IllegalArgumentException("Merchant recovery is not enabled for this character");
    }
  }

  private static BuyBackService.Restored restoreLocked(Connection connection, long owner, Entry entry)
      throws Exception {
    SalvageVaultSnapshot.verifySchema(connection);
    var item = SalvageVaultSnapshot.stored(connection, owner, entry.ticket());
    // A present projection must be the same sale. A rotated projection need not exist.
    if (projectionExists(connection, entry)) {
      if (!matchesProjection(connection, item, entry)) {
        throw new IllegalArgumentException("Merchant recovery sale projection changed");
      }
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection,
          "DELETE FROM track2_merchant_sale WHERE id=? AND owner=? AND vendor=?",
          entry.legacy(), owner, entry.vendor()));
    }
    SalvageVaultSnapshot.checkDestination(connection, item);
    long wallet = EconomyTransaction.gold(connection, owner, -entry.price());
    SalvageVaultSnapshot.restore(connection, item);
    String itemAsset = UnifiedGameLedgerRepository.item(item.item().itemId());
    String key = "merchant-return:" + owner + ":" + entry.ticket();
    var ledger = new UnifiedGameLedgerRepository(connection, REBUY, key);
    ledger.consume(owner, ACCOUNT, "GOLD", 0, entry.price(), wallet);
    ledger.grant(owner, ACCOUNT, itemAsset, item.uid(), 1, 1);
    return new BuyBackService.Restored(item.item().id(), item.item().tab(), item.item().slot(), wallet);
  }

  private static boolean projectionExists(Connection connection, Entry entry) throws SQLException {
    String query = "SELECT count(*) FROM track2_merchant_sale WHERE id=?";
    return SalvageVaultSnapshot.count(connection, query, entry.legacy()) != 0;
  }

  private static boolean matchesProjection(Connection connection, SalvageVaultSnapshot.Ticket item, Entry entry)
      throws SQLException {
    String sql = """
        SELECT p.item FROM track2_merchant_sale s JOIN track2_merchant_preview p ON p.sale=s.id
        WHERE s.id=? AND s.owner=? AND s.vendor=? AND s.sold_for=? AND s.original_instance=? AND s.was_full=1
          AND s.amount=1 AND ((s.serial_hi<<32) | (s.serial_lo & 4294967295))=?
        """;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, entry.legacy());
      read.setLong(2, item.owner());
      read.setString(3, entry.vendor());
      read.setLong(4, entry.price());
      read.setLong(5, item.item().id());
      read.setLong(6, item.uid());
      try (var row = read.executeQuery()) {
        return row.next() && Arrays.equals(row.getBytes(1), item.nativeBytes());
      }
    }
  }
}
