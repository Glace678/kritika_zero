/*
 * 【模块职责】在法定城镇购买事务内记金币支出及按原 UID 入库的进账。
 * 【上游入口与下游输出】TownShopSync 校验商人和商品并完成库存／钱包后调用；仅写统一双录主账。
 * 【线程模型与不变量】复用同一 BEGIN IMMEDIATE；未证明的物品序号或数量使整笔购买回滚。
 * 【安全修改指南】不得将商人/商品号当请求去重键；不扩展到出售、回购或无原始序号的历史模式。
 */
package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import org.jfzr.feature.FeatureDb.InventoryChange;

public final class TownPurchaseJournal {
  public record Receipt(long owner, long beforeGold, long afterGold, long dia,
                        int units, List<InventoryChange> additions) {}

  private static final String ASSIGNED = """
      SELECT (coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295)
      FROM character_inventory WHERE id=? AND character_id=? AND equipped=0
      """;

  private TownPurchaseJournal() {}

  public static void record(Connection connection, Receipt receipt) throws SQLException {
    long gold = Math.subtractExact(receipt.beforeGold(), receipt.afterGold());
    if (gold < 1 || receipt.units() < 1 || receipt.additions().isEmpty()) {
      throw new SQLException("Invalid town purchase balances");
    }
    StockIdentity.assertWallet(connection, receipt.owner(), receipt.afterGold(), receipt.dia());
    // Shop selling already uses system:shop. Native buying has no stable request ID: each purchase is distinct.
    var journal = new UnifiedGameLedgerRepository(connection, 0x2878, null);
    journal.consume(receipt.owner(), "shop", "GOLD", 0, gold, receipt.afterGold());
    var observed = new HashSet<Long>();
    int added = 0;
    for (var change : receipt.additions()) {
      var item = change.item();
      long uid = scalar(connection, ASSIGNED, item.id(), receipt.owner());
      if (uid == 0 || !observed.add(uid) || change.added() < 1 || change.added() > item.count()
          || StockIdentity.owned(connection, receipt.owner(), item.id()) != uid) {
        throw new SQLException("Invalid town purchase stock identity");
      }
      StockIdentity.assertStack(connection, receipt.owner(), uid, item.itemId(), item.count());
      journal.grant(receipt.owner(), "shop", UnifiedGameLedgerRepository.item(item.itemId()),
          uid, change.added(), item.count());
      added = Math.addExact(added, change.added());
    }
    if (added != receipt.units()) {
      throw new SQLException("Town purchase stock does not match the canonical offer quantity");
    }
  }
}
