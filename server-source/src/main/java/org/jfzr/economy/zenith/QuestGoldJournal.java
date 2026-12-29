/* 【模块职责】把普通任务已入包的固定物品与正金币奖励记入统一双录账。
 * 【上游入口与下游输出】QuestRuntimeDao 在真实完成事务内调用；对应虚拟世界科目 system:quest。
 * 【线程模型与不变量】每一角色、任务、周期仅有一次普通完成；实读钱包与收据后才记账。
 * 【安全修改指南】不用于接取、批处理、经验或可选物品；禁止把协议回包当作资产收据。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb.InventoryChange;

public final class QuestGoldJournal {
  public record Receipt(long owner, String quest, String cycle, long before, long after) {}

  public record FixedItem(String item, int quantity, long before) {}

  private QuestGoldJournal() {}

  public static FixedItem beforeFixed(Connection connection, long owner, QuestRulesDao.Value reward)
      throws Exception {
    var items = reward.child("ItemsToGive");
    if (items.children().size() != 1 || !reward.child("SelectableItems").empty()
        || !reward.child("ItemsToRemove").empty() || !reward.child("ItemsToGiveMail").empty()
        || !StockIdentity.hasIdentityColumns(connection)) {
      return null;
    }
    var pair = items.pairs().entrySet().stream().findFirst().orElse(null);
    if (pair == null || scalar(connection, "SELECT count(*) FROM ItemInfo WHERE Id=?", pair.getKey()) != 1) {
      return null;
    }
    int quantity = Integer.parseInt(pair.getValue());
    return new FixedItem(pair.getKey(), quantity, RewardInventory.count(connection, owner, pair.getKey()));
  }

  public static void record(Connection connection, Receipt receipt, FixedItem fixed, List<InventoryChange> grants)
      throws Exception {
    record(connection, receipt, fixed, grants, 0x0138);
  }

  public static void record(
      Connection connection, Receipt receipt, FixedItem fixed, List<InventoryChange> grants,
      int opcode)
      throws Exception {
    if (opcode != 0x0138 && opcode != 0xC752) {
      throw new IllegalArgumentException("Unsupported quest journal opcode: " + opcode);
    }
    long gold = Math.subtractExact(receipt.after(), receipt.before());
    String wallet = "SELECT count(*) FROM game_character WHERE id=? AND typeof(gold)='integer' AND gold=?";
    String completion = """
        SELECT count(*) FROM character_quest_reward_event
        WHERE character_id=? AND quest_id=? AND cycle=? AND event='COMPLETE'
        """;
    if (gold < 0 || (gold == 0 && fixed == null)
        || scalar(connection, wallet, receipt.owner(), receipt.after()) != 1
        || scalar(connection, completion, receipt.owner(), receipt.quest(), receipt.cycle()) != 1) {
      throw new SQLException("Missing committed quest gold or its ordinary completion receipt");
    }

    // Length prefix keeps quest IDs and cycles unambiguous, independent of punctuation in source IDs.
    String key = "quest:ordinary-gold:" + receipt.owner() + ":" + receipt.quest().length() + ":"
        + receipt.quest() + ":" + receipt.cycle();
    var journal = new UnifiedGameLedgerRepository(connection, opcode, key);
    if (gold > 0) {
      journal.grant(receipt.owner(), "quest", "GOLD", 0, gold, receipt.after());
    }
    if (fixed != null) {
      recordFixed(connection, journal, receipt.owner(), fixed, grants);
    }
  }

  private static void recordFixed(
      Connection db, UnifiedGameLedgerRepository journal, long owner, FixedItem fixed,
      List<InventoryChange> grants)
      throws Exception {
    var seen = new HashSet<Long>();
    int total = 0;
    String asset = UnifiedGameLedgerRepository.item(fixed.item());
    String assigned = """
        SELECT (coalesce(v.item_serial_hi,0)<<32)|(v.item_serial&4294967295)
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.item_id=?
        """;
    for (var grant : grants) {
      var row = grant.item();
      long uid = scalar(db, assigned, row.id(), owner, fixed.item());
      if (!fixed.item().equals(row.itemId()) || uid == 0 || !seen.add(uid)
          || grant.added() <= 0 || grant.added() > row.count()
          || StockIdentity.owned(db, owner, row.id()) != uid) {
        throw new SQLException("Missing native fixed quest reward identity");
      }
      StockIdentity.assertStack(db, owner, uid, fixed.item(), row.count());
      journal.grant(owner, "quest", asset, uid, grant.added(), row.count());
      total = Math.addExact(total, grant.added());
    }
    if (fixed.quantity() <= 0 || total != fixed.quantity()
        || RewardInventory.count(db, owner, fixed.item()) != Math.addExact(fixed.before(), total)) {
      throw new SQLException("Fixed quest reward count diverged");
    }
  }

}
