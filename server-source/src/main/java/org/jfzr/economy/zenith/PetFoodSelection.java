/* 【模块职责】只允许把当前角色确实拥有、且静态目录认定可喂养的食物设为自动补给。
 * 【上游入口与下游输出】0xC452 读取 character_inventory 和 ItemInfo，成功才保存 0xE215 的真实物品定义。
 * 【线程模型与不变量】在同一 WAL 写事务校验与保存；本操作不是喂食，不发物品、不扣堆叠。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若目录字段变动需对照 Consume_CN.xml 并回归空值、错误食物和异主拒绝。
 */

package org.jfzr.economy.zenith;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

public final class PetFoodSelection {
  private PetFoodSelection() {}

  public static boolean select(P12WaveStateDao dao, int owner, String item) {
    if (owner <= 0 || item == null || item.isBlank() || item.length() > 256 || item.indexOf(0) >= 0) {
      return false;
    }
    return dao.runAtomic(true, connection -> saveOwnedFood(connection, owner, item));
  }

  private static boolean saveOwnedFood(Connection connection, int owner, String item) throws SQLException {
    if (!StockIdentity.table(connection, "character_inventory") || !StockIdentity.table(connection, "ItemInfo")) {
      return false;
    }
    String fields = """
        SELECT count(*) FROM pragma_table_info('ItemInfo') WHERE name IN (
          'row_id','Id','InventoryTab','UsableInfo_CooldownCategory','UsableInfo_UseEffect')
        """;
    if (UnifiedGameLedgerRepository.scalar(connection, fields) != 5) {
      return false;
    }
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time, '') = '' OR julianday(v.expire_time) > julianday('now'))"
        : "";
    String sql = """
        INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)
        SELECT ?1,'auto_pet_food',?2,1,?3
        WHERE EXISTS (
          SELECT 1 FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
          WHERE v.character_id=?1 AND v.item_id=?2 AND v.equipped=0 AND v.stack_count>0 AND v.slot_index>=0%s
            AND i.InventoryTab='PET_CONSUME_TAB' AND i.UsableInfo_CooldownCategory='PET_Food'
            AND i.UsableInfo_UseEffect='RESTORE_DURABILITY'
        )
        ON CONFLICT(character_id,state_key) DO UPDATE SET
          state_value=excluded.state_value,level_value=1,updated_at=excluded.updated_at
        """.formatted(expireFilter);
    return UnifiedGameLedgerRepository.update(connection, sql, owner, item, System.currentTimeMillis()) == 1;
  }
}
