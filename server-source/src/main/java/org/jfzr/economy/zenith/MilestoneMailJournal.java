/*
 * 【模块职责】在本地单人里程碑邮件领取事务内同时核对金币和真正入包的附件。
 * 【上游入口与下游输出】MailService 核实邮件模板后调用；保留原邮件账本键和既有货币来源。
 * 【线程模型与不变量】不另开连接；库存、金币或实际序列不一致时使已读／已领及全部奖励回滚。
 * 【安全修改指南】不要将玩家或管理员邮件标记为里程碑；旧库不允许用行号替代物品序列。
 */
package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb.InventoryChange;

public final class MilestoneMailJournal {
  private static final String SOURCE = "milestone_mail";
  private static final int CLAIM_OPCODE = 0x3096;
  private static final long LEGACY_WITHOUT_SERIAL = -1;
  private static final String ASSIGNED = """
      SELECT (coalesce(v.item_serial_hi,0)<<32)|(v.item_serial&4294967295)
      FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.item_id=?
      """;

  public record Receipt(long owner, long mailId, int gold, long beforeGold, long afterGold,
                        String item, int quantity, long beforeUnits) {}

  private MilestoneMailJournal() {}

  public static long beforeAttachment(Connection db, long owner, String item) throws Exception {
    if (!StockIdentity.hasIdentityColumns(db)) {
      return LEGACY_WITHOUT_SERIAL;
    }
    return RewardInventory.count(db, owner, item);
  }

  public static void record(Connection db, Receipt mail, List<InventoryChange> grants) throws Exception {
    long delta = Math.subtractExact(mail.afterGold(), mail.beforeGold());
    if (delta != mail.gold() || delta <= 0
        || scalar(db, "SELECT gold FROM game_character WHERE id=?", mail.owner()) != mail.afterGold()) {
      throw new SQLException("Unbalanced milestone mail gold");
    }
    var ledger = new UnifiedGameLedgerRepository(db, CLAIM_OPCODE, "mail:milestone:gold:" + mail.mailId());
    ledger.grant(mail.owner(), SOURCE, "GOLD", 0, delta, mail.afterGold());
    if (mail.beforeUnits() != LEGACY_WITHOUT_SERIAL) {
      recordAttachment(db, mail, grants, ledger);
    }
  }

  private static void recordAttachment(
      Connection db, Receipt mail, List<InventoryChange> grants, UnifiedGameLedgerRepository ledger)
      throws Exception {
    var seen = new HashSet<Long>();
    int units = 0;
    String asset = UnifiedGameLedgerRepository.item(mail.item());
    for (var grant : grants) {
      var item = grant.item();
      long uid = scalar(db, ASSIGNED, item.id(), mail.owner(), mail.item());
      if (!mail.item().equals(item.itemId()) || uid == 0 || !seen.add(uid) || grant.added() <= 0
          || grant.added() > item.count() || StockIdentity.owned(db, mail.owner(), item.id()) != uid) {
        throw new SQLException("Invalid milestone attachment identity");
      }
      StockIdentity.assertStack(db, mail.owner(), uid, mail.item(), item.count());
      ledger.grant(mail.owner(), SOURCE, asset, uid, grant.added(), item.count());
      units = Math.addExact(units, grant.added());
    }
    if (mail.quantity() <= 0 || units != mail.quantity()
        || RewardInventory.count(db, mail.owner(), mail.item()) != Math.addExact(mail.beforeUnits(), units)) {
      throw new SQLException("Milestone attachment count diverged");
    }
  }
}
