/* 【模块职责】核对双方封单、全额入托管、净额出托管和钻石手续费，禁止重复结算。
 * 【上游入口与下游输出】交易 0x5005 调用，读取 p12_trade_escrow 并在钱包写回后核对双录流水。
 * 【线程模型与不变量】同一写事务下两方都先足额出资，托管尾数必须严格为零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整税率时同时修改付款与余额验证，运行 ZenithLedgerRegression 交换及拒绝用例。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

public final class TradeJournal {
  public record TransferredItem(
      long fromCharacterId, long toCharacterId, String itemId, long itemUid, int stackCount) {}

  private final UnifiedGameLedgerRepository ledger;
  private final String escrow;
  private final TradeEscrowState trade;
  private final Map<Long, Integer> quantities;

  public TradeJournal(Connection connection, TradeEscrowState before, TradeEscrowState after,
      Map<Long, Integer> quantities)
      throws SQLException {
    boolean empty = before.itemsA().isEmpty() && before.itemsB().isEmpty() && before.gold() == 0
        && before.partnerGold() == 0 && before.dia() == 0 && before.partnerDia() == 0;
    if (empty || !matches(before, after)) {
      throw new BusinessRejectionException("Settlement does not correspond to locked offer");
    }
    String query = """
        SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state='LOCKED'
          AND initiator_id=? AND partner_id=? AND gold_a=? AND gold_b=? AND dia_a=? AND dia_b=?
          AND items_a=? AND items_b=?
        """;
    if (scalar(connection, query, before.tradeId(), before.initiatorId(), before.partnerId(),
        before.gold(), before.partnerGold(), before.dia(), before.partnerDia(),
        ids(before.itemsA()), ids(before.itemsB())) != 1) {
      throw new BusinessRejectionException("Offer not locked or changed");
    }
    trade = before;
    this.quantities = quantities;
    escrow = "trade:" + before.tradeId();
    ledger = new UnifiedGameLedgerRepository(connection, 0x5005, escrow);
  }

  public static String ids(Set<Long> values) {
    return values.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
  }

  private static boolean matches(TradeEscrowState before, TradeEscrowState after) {
    return "LOCKED".equals(before.status()) && "COMMITTED".equals(after.status())
        && before.tradeId().equals(after.tradeId())
        && before.initiatorId() == after.initiatorId() && before.partnerId() == after.partnerId()
        && before.itemsA().equals(after.itemsB()) && before.itemsB().equals(after.itemsA())
        && before.gold() == after.partnerGold() && before.partnerGold() == after.gold()
        && before.dia() == after.partnerDia() && before.partnerDia() == after.dia()
        && before.initiatorId() != before.partnerId();
  }

  public static void recordLiveSettlement(
      Connection connection,
      String tradeId,
      long initiatorId,
      long partnerId,
      long[] offerA,
      long[] offerB,
      long[] startA,
      long[] startB,
      long[] endA,
      long[] endB,
      List<TransferredItem> items)
      throws SQLException {
    if (tradeId == null || tradeId.isBlank() || initiatorId <= 0 || partnerId <= 0
        || initiatorId == partnerId) {
      throw new BusinessRejectionException("Invalid live trade settlement identity");
    }
    requireWalletPair(offerA, offerB, startA, startB, endA, endB);
    boolean empty = (items == null || items.isEmpty())
        && offerA[0] == 0 && offerA[1] == 0 && offerB[0] == 0 && offerB[1] == 0;
    if (empty) {
      throw new BusinessRejectionException("Cannot record empty live trade settlement");
    }
    String liveEscrow = "trade:" + tradeId;
    var liveLedger = new UnifiedGameLedgerRepository(connection, 0x5005, liveEscrow);
    settleWallets(connection, liveLedger, liveEscrow, initiatorId, partnerId,
        offerA, offerB, startA, startB, endA, endB);
    if (items != null) {
      for (TransferredItem transferred : items) {
        recordItemTransfer(connection, liveLedger, transferred);
      }
    }
  }

  public void wallet(
      Connection connection, long[] walletA, long[] walletB, long[] afterA, long[] afterB)
      throws SQLException {
    settleWallets(connection, ledger, escrow, trade.initiatorId(), trade.partnerId(),
        new long[] {trade.gold(), trade.dia()},
        new long[] {trade.partnerGold(), trade.partnerDia()},
        walletA, walletB, afterA, afterB);
  }

  private static void requireWalletPair(long[]... wallets) {
    for (long[] wallet : wallets) {
      if (wallet == null || wallet.length != 2) {
        throw new BusinessRejectionException("Invalid trade wallet array");
      }
    }
  }

  private static void settleWallets(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      String escrow,
      long initiatorId,
      long partnerId,
      long[] offerA,
      long[] offerB,
      long[] startA,
      long[] startB,
      long[] endA,
      long[] endB)
      throws SQLException {
    requireWalletPair(offerA, offerB, startA, startB, endA, endB);
    StockIdentity.assertWallet(connection, initiatorId, endA[0], endA[1]);
    StockIdentity.assertWallet(connection, partnerId, endB[0], endB[1]);
    settleCurrencyAsset(ledger, escrow, initiatorId, partnerId, "GOLD",
        offerA[0], offerB[0], startA[0], startB[0], endA[0], endB[0]);
    settleCurrencyAsset(ledger, escrow, initiatorId, partnerId, "DIA",
        offerA[1], offerB[1], startA[1], startB[1], endA[1], endB[1]);
  }

  private static void settleCurrencyAsset(
      UnifiedGameLedgerRepository ledger, String escrow, long initiatorId, long partnerId,
      String asset, long a, long b, long startA, long startB, long endA, long endB)
      throws SQLException {
    if (a < 0L || b < 0L || startA < 0L || startB < 0L || endA < 0L || endB < 0L) {
      throw new BusinessRejectionException("Negative trade amount or wallet balance");
    }
    if (startA < a || startB < b) {
      throw new BusinessRejectionException("Insufficient trade balance");
    }
    String source = player(initiatorId);
    String partner = player(partnerId);
    long netA, netB, afterEscrowA, afterEscrowB, totalEscrow, fees, escrowAfterNetA;
    try {
      netA = "DIA".equals(asset) ? Math.subtractExact(a, a / 20L) : a;
      netB = "DIA".equals(asset) ? Math.subtractExact(b, b / 20L) : b;
      afterEscrowA = Math.subtractExact(startA, a);
      afterEscrowB = Math.subtractExact(startB, b);
      if (Math.addExact(afterEscrowA, netB) != endA
          || Math.addExact(afterEscrowB, netA) != endB) {
        throw new BusinessRejectionException("Unbalanced trade");
      }
      totalEscrow = Math.addExact(a, b);
      fees = Math.subtractExact(totalEscrow, Math.addExact(netA, netB));
      escrowAfterNetA = Math.addExact(netB, fees);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Unbalanced trade");
    }
    if (a > 0) {
      ledger.transfer(source, escrow, asset, 0, a, afterEscrowA, a);
    }
    if (b > 0) {
      ledger.transfer(partner, escrow, asset, 0, b, afterEscrowB, totalEscrow);
    }
    if (netA > 0) {
      ledger.transfer(escrow, partner, asset, 0, netA, escrowAfterNetA, endB);
    }
    if (netB > 0) {
      ledger.transfer(escrow, source, asset, 0, netB, fees, endA);
    }
    if (fees > 0) {
      ledger.fee(escrow, fees);
    }
  }

  private static void recordItemTransfer(
      Connection connection, UnifiedGameLedgerRepository ledger, TransferredItem transferred)
      throws SQLException {
    StockIdentity.assertStack(connection, transferred.toCharacterId(), transferred.itemUid(),
        transferred.itemId(), transferred.stackCount());
    ledger.transfer(player(transferred.fromCharacterId()), player(transferred.toCharacterId()),
        UnifiedGameLedgerRepository.item(transferred.itemId()), transferred.itemUid(),
        transferred.stackCount(), 0, transferred.stackCount());
  }

  private static final String[][] ITEM_METADATA_TABLES = {
      {"solo_enhance_blessing", "instance_id"},
      {"character_item_enchants", "inventory_id"},
      {"p12_item_jewel_sockets", "item_row_id"},
      {"p12_item_star_engrave", "item_row_id"},
      {"p12_item_star_engrave_pieces", "item_row_id"},
      {"p12_base_status_state", "instance_id"},
      {"p12_dice_reforge_state", "instance_id"},
  };

  public void move(Connection connection, long from, long to, long row, long uid) throws SQLException {
    String sql = "SELECT item_id,stack_count FROM character_inventory WHERE id=? AND character_id=?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, row);
      statement.setLong(2, to);
      try (var result = statement.executeQuery()) {
        if (!result.next()) {
          throw new BusinessRejectionException("Missing transferred item");
        }
        String definition = result.getString(1);
        int qty = result.getInt(2);
        if (quantities != null && quantities.getOrDefault(uid, -1) != qty) {
          throw new BusinessRejectionException("Trade quantity no longer matches the offered stack");
        }
        StockIdentity.assertStack(connection, to, uid, definition, qty);
        ledger.transfer(player(from), player(to), UnifiedGameLedgerRepository.item(definition), uid, qty, 0, qty);
      }
    }
    migrateItemMetadata(connection, from, to, row, uid);
  }

  private static void migrateItemMetadata(
      Connection connection, long from, long to, long row, long uid) throws SQLException {
    for (String[] entry : ITEM_METADATA_TABLES) {
      if (StockIdentity.table(connection, entry[0])) {
        String sql = "UPDATE " + entry[0] + " SET character_id=? WHERE " + entry[1]
            + "=? AND character_id=?";
        UnifiedGameLedgerRepository.update(connection, sql, to, row, from);
      }
    }
    if (StockIdentity.table(connection, "p12_equipment_given_name")) {
      UnifiedGameLedgerRepository.update(
          connection,
          "UPDATE p12_equipment_given_name SET character_id=? WHERE item_serial=? AND character_id=?",
          to, uid, from);
    }
  }
}
