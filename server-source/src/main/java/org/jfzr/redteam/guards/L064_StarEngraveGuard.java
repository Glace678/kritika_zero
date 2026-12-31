/* 【模块职责】提供星纹刻印(0x1BF1/0xD7DA)严格装备资格复核与等值材料删行守卫胶囊。
 * 【上游入口与下游输出】供 StarEngraveService 事务接线与 L064_StarEngraveGuardTest 靶场回归调用；失败抛出 BusinessRejectionException。
 * 【线程模型与不变量】无共享可变状态，线程安全；复用 L065_StarEngraveEquipmentGuard 严格 AND 校验，并在全额删行时强制 equipped=0、未过期与 stack_count=? 精确匹配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或删行条件后运行 python3 server-source/build.py、python3 server-source/test.py --skip-probes 与 L064_StarEngraveGuardTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * 零冲突星刻资格与等值删行守卫胶囊（L064）。
 *
 * <p>收口星刻目标装备资格校验（委托 {@link L065_StarEngraveEquipmentGuard} 执行 {@code tab = 0}、{@code stack_count = 1}、
 * 未过期及 {@code ItemInfo} 双条件 {@code AND}）与材料行扣减/全额删除（对齐 {@code ReforgeDiceService}，
 * 要求 {@code equipped = 0}、未过期且全额删除时 {@code stack_count = ?} 精确匹配）。
 */
public final class L064_StarEngraveGuard {
  private static final String UNEXPIRED_SQL =
      " AND (expire_time IS NULL OR trim(expire_time) = '' OR datetime(expire_time) > datetime('now'))";

  private L064_StarEngraveGuard() {}

  /**
   * 校验角色在当前事务内持有且未过期的单件合法装备行，并联动校验 {@code ItemInfo} 严格 {@code AND} 装备资格。
   *
   * <p>直接委托 {@link L065_StarEngraveEquipmentGuard#assertOwnsStrictEquipmentInTx(Connection, int, long)}，
   * 放行背包装备（{@code tab = 0, equipped = 0}）与已穿戴装备（{@code tab = 0, equipped = 1}），
   * 拒绝已穿戴时装（{@code tab = 4}）、已穿戴宠物（{@code tab = 3}）、无装备部位或过期物品。
   */
  public static String assertOwnsStrictEquipmentInTx(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    return L065_StarEngraveEquipmentGuard.assertOwnsStrictEquipmentInTx(
        conn, characterId, itemRowId);
  }

  /**
   * 在当前事务内安全扣减或精确删除单行材料堆叠。
   *
   * <p>部分扣减（{@code take < currentStack}）要求 {@code equipped = 0}、未过期且 {@code stack_count >= ?}；
   * 整行删除（{@code take == currentStack}）要求 {@code equipped = 0}、未过期且 {@code stack_count = ?} 精确匹配，
   * 防止并发合堆导致超额删行。影响行数不等于 1 时抛出 {@link BusinessRejectionException}。
   */
  public static void deductMaterialRowExactInTx(
      Connection conn, int characterId, long rowId, int currentStack, int take)
      throws SQLException {
    if (conn == null
        || characterId <= 0
        || rowId <= 0L
        || currentStack <= 0
        || take <= 0
        || take > currentStack) {
      throw new BusinessRejectionException("Invalid StarEngrave material deduction arguments");
    }
    String expireClause = unexpiredClause(conn);
    if (take < currentStack) {
      updatePartialMaterialRowInTx(conn, characterId, rowId, take, expireClause);
      return;
    }
    deleteExactMaterialRowInTx(conn, characterId, rowId, currentStack, expireClause);
  }

  /**
   * 当 {@code character_inventory} 包含 {@code expire_time} 列时返回未过期 SQL 过滤子句，否则返回空串以兼容精简表结构。
   */
  public static String unexpiredClause(Connection conn) throws SQLException {
    if (conn == null) {
      throw new BusinessRejectionException("Database connection is null");
    }
    if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      return "";
    }
    return UNEXPIRED_SQL;
  }

  private static void updatePartialMaterialRowInTx(
      Connection conn, int characterId, long rowId, int take, String expireClause)
      throws SQLException {
    String updateSql =
        "UPDATE character_inventory SET stack_count = stack_count - ? "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?"
            + expireClause;
    try (PreparedStatement update = conn.prepareStatement(updateSql)) {
      update.setInt(1, take);
      update.setLong(2, rowId);
      update.setInt(3, characterId);
      update.setInt(4, take);
      if (update.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent or ineligible material update rejected");
      }
    }
  }

  private static void deleteExactMaterialRowInTx(
      Connection conn, int characterId, long rowId, int expectedStack, String expireClause)
      throws SQLException {
    String deleteSql =
        "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?"
            + expireClause;
    try (PreparedStatement delete = conn.prepareStatement(deleteSql)) {
      delete.setLong(1, rowId);
      delete.setInt(2, characterId);
      delete.setInt(3, expectedStack);
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent or ineligible material delete rejected");
      }
    }
  }
}
