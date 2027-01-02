/* 【模块职责】给装备分解逐个核销旧 UID，并对每个实际材料堆叠和金币手续费写入双录账。
 * 【上游入口与下游输出】DisassembleService 以已锁定的角色和服务端配方调用，发放仍由 RewardInventory 决定。
 * 【线程模型与不变量】不另开连接，不自提交；销毁输入与所有增量、身份、余额任一不符即回滚整个批次。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改材料堆叠时同时验证新堆栈和向现有堆栈合并，不能记客户端声明量。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.item;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;

public final class DisassemblyJournal {
  private static final String BAG_COUNT_SQL = """
      SELECT count(*) FROM character_inventory
      WHERE character_id=? AND COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)=?
      """;
  private static final String VAULT_COUNT_SQL = """
      SELECT count(*) FROM p14_salvage_recovery
      WHERE character_id=? AND ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))=?
      """;

  private record Removed(long uid, String key) {}

  private final Connection connection;
  private final long owner;
  private final UnifiedGameLedgerRepository ledger;
  private final List<Removed> removed = new ArrayList<>();
  private final Map<String, Long> held = new HashMap<>();

  public DisassemblyJournal(Connection connection, long owner) throws SQLException {
    this.connection = connection;
    this.owner = owner;
    this.ledger = new UnifiedGameLedgerRepository(connection, 0x6F6B, null);
  }

  public void capture(long rowId, String definition) throws SQLException {
    long uid = StockIdentity.owned(connection, owner, rowId);
    StockIdentity.assertStack(connection, owner, uid, definition, 1);
    removed.add(new Removed(uid, definition));
  }

  public void beforeRewards(Map<String, Integer> rewards) throws Exception {
    for (var entry : rewards.entrySet()) {
      if (entry.getValue() < 1) {
        throw new IllegalArgumentException("Invalid salvage output count");
      }
      held.put(entry.getKey(), RewardInventory.count(connection, owner, entry.getKey()));
    }
  }

  public void settle(int fee, long wallet, Map<String, Integer> expected, List<FeatureDb.InventoryChange> grants)
      throws Exception {
    settle(fee, wallet, expected, grants, false);
  }

  public void settle(
      int fee,
      long wallet,
      Map<String, Integer> expected,
      List<FeatureDb.InventoryChange> grants,
      boolean retainedInVault)
      throws Exception {
    if (scalar(connection, "SELECT gold FROM game_character WHERE id=?", owner) != wallet) {
      throw new IllegalArgumentException("Salvage wallet mismatch");
    }
    ledger.consume(owner, "salvage", "GOLD", 0, fee, wallet);
    for (var input : removed) {
      if (retainedInVault) {
        assertRetainedInVault(input.uid());
      } else {
        StockIdentity.assertStack(connection, owner, input.uid(), input.key(), 0);
      }
      ledger.consume(owner, "salvage", item(input.key()), input.uid(), 1, 0);
    }
    var totals = new HashMap<String, Integer>();
    for (var change : grants) {
      var output = change.item();
      long uid = StockIdentity.owned(connection, owner, output.id());
      StockIdentity.assertStack(connection, owner, uid, output.itemId(), output.count());
      if (change.added() < 1 || change.added() > output.count()) {
        throw new IllegalArgumentException("Invalid salvage grant");
      }
      totals.merge(output.itemId(), change.added(), Math::addExact);
      ledger.grant(owner, "salvage", item(output.itemId()), uid, change.added(), output.count());
    }
    if (!totals.equals(expected)) {
      throw new IllegalArgumentException("Salvage recipe mismatch");
    }
    for (var entry : totals.entrySet()) {
      String key = entry.getKey();
      long wanted = Math.addExact(held.get(key), entry.getValue());
      if (RewardInventory.count(connection, owner, key) != wanted) {
        throw new IllegalArgumentException("Salvage output drift");
      }
    }
  }

  private void assertRetainedInVault(long uid) throws SQLException {
    if (scalar(connection, BAG_COUNT_SQL, owner, uid) != 0
        || scalar(connection, VAULT_COUNT_SQL, owner, uid) != 1) {
      throw new BusinessRejectionException("Stock count or owner diverged");
    }
    StockIdentity.verify(connection, uid, 1);
  }
}
