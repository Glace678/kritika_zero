/* 【模块职责】把强化的金币、强化石与符文消耗、原装备身份和完整保底进度放在同一结算边界。
 * 【上游入口与下游输出】0xE61E 由 EnhanceService 和 RuneEnhancement 调用，写主背包和 economy_enhance_pity；旧表只镜像前十次。
 * 【线程模型与不变量】独占写连接；道具 UID、扣款或保底不匹配则整次尝试回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】旧库最多记录十次失败，修改上限后测试第十一至第十八次及失败重启。
 */

package org.jfzr.economy.zenith;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.scalar;
import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.update;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.EnhanceService;

public final class EnhancementJournal {
  public record ConsumedItem(long rowId, String itemId, int usedCount, int remaining) {}

  private record TrackedRune(long uid, String itemId, int usedCount, int remaining) {}

  private final Connection connection;
  private final UnifiedGameLedgerRepository ledger;
  private final long owner;
  private final long row;
  private final long gearUid;
  private final long stoneUid;
  private final String stoneItemId;
  private final int quantity;
  private final List<TrackedRune> runes;

  public EnhancementJournal(Connection connection, long owner, long row, long material, int quantity)
      throws SQLException {
    this(connection, owner, row, material, EnhanceService.MATERIAL, quantity, List.of());
  }

  public EnhancementJournal(
      Connection connection,
      long owner,
      long row,
      long material,
      String stoneItemId,
      int quantity,
      List<ConsumedItem> consumedRunes)
      throws SQLException {
    this.connection = connection;
    this.owner = owner;
    this.row = row;
    this.stoneItemId = stoneItemId;
    this.quantity = quantity;
    ledger = new UnifiedGameLedgerRepository(connection, 0xE61E, null);
    gearUid = StockIdentity.owned(connection, owner, row);
    stoneUid = StockIdentity.owned(connection, owner, material);
    List<TrackedRune> tracked = new ArrayList<>();
    for (ConsumedItem rune : consumedRunes) {
      long runeUid = StockIdentity.owned(connection, owner, rune.rowId());
      tracked.add(new TrackedRune(runeUid, rune.itemId(), rune.usedCount(), rune.remaining()));
    }
    this.runes = List.copyOf(tracked);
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
    StockIdentity.assertStack(connection, owner, stoneUid, stoneItemId, quantity - 1);
    for (TrackedRune rune : runes) {
      StockIdentity.assertStack(connection, owner, rune.uid(), rune.itemId(), rune.remaining());
    }
    if (update(connection, """
        INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)
        ON CONFLICT(instance_id) DO UPDATE SET
          item_uid=excluded.item_uid,level=excluded.level,misses=excluded.misses
        """, row, gearUid, level, misses) != 1) {
      throw new SQLException("Enhancement progress write failed");
    }
    ledger.consume(owner, "enhance", "GOLD", 0, fee, goldAfter);
    ledger.consume(owner, "enhance", UnifiedGameLedgerRepository.item(stoneItemId), stoneUid, 1, quantity - 1);
    for (TrackedRune rune : runes) {
      ledger.consume(
          owner,
          "enhance",
          UnifiedGameLedgerRepository.item(rune.itemId()),
          rune.uid(),
          rune.usedCount(),
          rune.remaining());
    }
  }
}
