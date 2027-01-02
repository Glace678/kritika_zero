// 【模块职责】核对重铸与重鉴定实际消耗的催化剂、锁词条石及保护券，并记入统一库存双录。
// 【上游入口与下游输出】接 0xCA0C、0xDAFF 与 0xD73C 本地库存事务；支持单事务共享账本聚合多笔分录与真实库存余量。
// 【线程模型与不变量】真实非零物品序列、同一所属角色、单次扣减数量精确减少一件；错误整笔回滚。
// 【安全修改指南】不得用数据库行号充作序列；不记通用变体或饰品选项，改动后复测 CatalystRulesAndOptionPoolsRegression 与 PhaseDProgressionRegression。
package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureDb.InvRow;

public final class ReforgeCatalystJournal {
  private static final int REASSIGN = 0xCA0C;
  private static final int REIDENTIFY = 0xDAFF;
  private static final int REIDENTIFY_ALL_IN_ONE = 0xD73C;
  private static final String ASSIGNED = """
      SELECT (COALESCE(v.item_serial_hi,0)<<32)|(v.item_serial&4294967295)
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
       WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.tab=1 AND v.slot_index>=0
         AND v.item_id=? AND i.InventoryTab='CONSUME_TAB'
      """;
  private static final String HELD = """
      SELECT coalesce(sum(v.stack_count),0)
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
       WHERE v.character_id=? AND v.item_id=? AND v.equipped=0 AND v.tab=1 AND v.slot_index>=0
         AND i.InventoryTab='CONSUME_TAB'
      """;

  private final UnifiedGameLedgerRepository ledger;
  private final long owner;
  private final String item;
  private final long uid;
  private final int count;
  private final long held;
  private final String expireFilter;

  private ReforgeCatalystJournal(
      UnifiedGameLedgerRepository ledger,
      long owner,
      InvRow row,
      long uid,
      long held,
      String expireFilter) {
    this.ledger = ledger;
    this.owner = owner;
    this.item = row.itemId();
    this.uid = uid;
    this.count = row.count();
    this.held = held;
    this.expireFilter = expireFilter;
  }

  private static String expireFilter(Connection db) throws SQLException {
    return TradeModels.columnExists(db, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
  }

  public static UnifiedGameLedgerRepository openLedger(Connection db, int opcode)
      throws SQLException {
    validateOpcode(opcode);
    return new UnifiedGameLedgerRepository(db, opcode, null);
  }

  public static ReforgeCatalystJournal begin(Connection db, long owner, InvRow row) throws SQLException {
    return begin(db, owner, row, REASSIGN);
  }

  public static ReforgeCatalystJournal begin(Connection db, long owner, InvRow row, int opcode)
      throws SQLException {
    validateOpcode(opcode);
    return beginVerified(db, null, opcode, owner, row);
  }

  public static ReforgeCatalystJournal begin(
      Connection db, UnifiedGameLedgerRepository ledger, long owner, InvRow row)
      throws SQLException {
    if (ledger == null) {
      throw new IllegalArgumentException("Missing reforge ledger");
    }
    return beginVerified(db, ledger, 0, owner, row);
  }

  private static void validateOpcode(int opcode) {
    if (opcode != REASSIGN && opcode != REIDENTIFY && opcode != REIDENTIFY_ALL_IN_ONE) {
      throw new IllegalArgumentException("Unsupported reforge catalyst opcode: " + opcode);
    }
  }

  private static ReforgeCatalystJournal beginVerified(
      Connection db, UnifiedGameLedgerRepository sharedLedger, int opcode, long owner, InvRow row)
      throws SQLException {
    if (!StockIdentity.hasIdentityColumns(db)) {
      throw new IllegalArgumentException("Missing assigned reforge catalyst identity");
    }
    String expire = expireFilter(db);
    long uid = scalar(db, ASSIGNED + expire, row.id(), owner, row.itemId());
    if (uid == 0) {
      throw new IllegalArgumentException("Missing assigned reforge catalyst serial");
    }
    var ledger = sharedLedger != null ? sharedLedger : new UnifiedGameLedgerRepository(db, opcode, null);
    if (StockIdentity.owned(db, owner, row.id()) != uid) {
      throw new SQLException("Reforge catalyst identity diverged");
    }
    StockIdentity.assertStack(db, owner, uid, row.itemId(), row.count());
    return new ReforgeCatalystJournal(
        ledger, owner, row, uid, scalar(db, HELD + expire, owner, row.itemId()), expire);
  }

  public void consumed(Connection db, int remaining) throws SQLException {
    if (remaining != count - 1 || scalar(db, HELD + expireFilter, owner, item) != held - 1) {
      throw new SQLException("Reforge catalyst stock did not fall by one");
    }
    StockIdentity.assertStack(db, owner, uid, item, remaining);
    ledger.consume(owner, "reforge", UnifiedGameLedgerRepository.item(item), uid, 1, remaining);
  }
}
