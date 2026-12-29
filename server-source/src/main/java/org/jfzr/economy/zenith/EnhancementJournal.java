/* 【模块职责】把强化的金币与强化石消耗、原装备身份和完整保底进度放在同一结算边界。
 * 【上游入口与下游输出】0xE61E 由 EnhanceService 调用，写主背包和 economy_enhance_pity；旧表只镜像前十次。
 * 【线程模型与不变量】独占写连接；道具 UID、扣款或保底不匹配则整次尝试回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】旧库最多记录十次失败，修改上限后测试第十一至第十八次及失败重启。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.update;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.balance.EnhanceService;

public final class EnhancementJournal {
  private final Connection connection;
  private final UnifiedGameLedgerRepository ledger;
  private final long owner;
  private final long row;
  private final long gearUid;
  private final long stoneUid;
  private final int quantity;

  public EnhancementJournal(Connection connection, long owner, long row, long material, int quantity)
      throws SQLException {
    this.connection = connection;
    this.owner = owner;
    this.row = row;
    this.quantity = quantity;
    ledger = new UnifiedGameLedgerRepository(connection, 0xE61E, null);
    gearUid = StockIdentity.owned(connection, owner, row);
    stoneUid = StockIdentity.owned(connection, owner, material);
  }

  public int prior(int level, int legacy) throws SQLException {
    long value = scalar(connection, """
        SELECT coalesce((SELECT misses FROM economy_enhance_pity
          WHERE instance_id=? AND item_uid=? AND level=?),?)
        """, row, gearUid, level, legacy);
    if (value < 0 || value > 100 || Math.min(value, 10) != legacy) {
      throw new IllegalArgumentException("Inconsistent pity progress");
    }
    return (int) value;
  }

  public void apply(int level, int misses, int fee, long goldAfter) throws SQLException {
    if (StockIdentity.owned(connection, owner, row) != gearUid
        || scalar(connection, "SELECT gold FROM game_character WHERE id=?", owner) != goldAfter
        || scalar(connection, "SELECT enhance_level FROM character_inventory WHERE id=?", row) != level) {
      throw new IllegalArgumentException("Divergent enhancement receipt");
    }
    String stone = EnhanceService.MATERIAL;
    StockIdentity.assertStack(connection, owner, stoneUid, stone, quantity - 1);
    if (update(connection, """
        INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)
        ON CONFLICT(instance_id) DO UPDATE SET
          item_uid=excluded.item_uid,level=excluded.level,misses=excluded.misses
        """, row, gearUid, level, misses) != 1) {
      throw new SQLException("Enhancement progress write failed");
    }
    if (scalar(connection, """
        SELECT count(*) FROM economy_enhance_pity
        WHERE instance_id=? AND item_uid=? AND level=? AND misses=?
        """, row, gearUid, level, misses) != 1) {
      throw new SQLException("Enhancement progress was not persisted");
    }
    ledger.consume(owner, "enhance", "GOLD", 0, fee, goldAfter);
    ledger.consume(owner, "enhance", UnifiedGameLedgerRepository.item(stone), stoneUid, 1, quantity - 1);
  }
}
