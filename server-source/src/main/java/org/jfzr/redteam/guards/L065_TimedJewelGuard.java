// 【模块职责】提供 L065 限时宝石禁洗白静态守卫，阻止非空 expire_time 的宝石或材料进入永久合成与孔位镶嵌。
// 【上游入口与下游输出】供 JewelSocketService 与 JewelSocketSchema 在写事务内调用；违规时抛出 BusinessRejectionException 触发原子回滚。
// 【线程模型与不变量】纯无状态静态方法，线程安全；任何非空白 expire_time（含未过期限时与已过期）一律拒绝，与 ImprintingStore permanentOnly 一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整判定规则后须运行 JewelImprintCraftFuzzTest 与 JewelSocketServiceRegression 核验四类矩阵。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

public final class L065_TimedJewelGuard {
  private static final String DEFAULT_ROLE = "jewel";
  private static final String MATERIAL_ROLE = "material";

  private L065_TimedJewelGuard() {}

  public static boolean isTimedAsset(String expireTime) {
    return expireTime != null && !expireTime.isBlank();
  }

  public static void requirePermanentJewel(String expireTime) {
    requirePermanentJewel(expireTime, DEFAULT_ROLE);
  }

  public static void requirePermanentJewel(String expireTime, String roleLabel) {
    if (!isTimedAsset(expireTime)) {
      return;
    }
    String label = (roleLabel == null || roleLabel.isBlank()) ? DEFAULT_ROLE : roleLabel.trim();
    throw new BusinessRejectionException(
        "Timed " + label + " cannot enter permanent jewel combine or socket insert");
  }

  public static void assertCombineAndInsertInputsPermanent(String primaryJewelExpireTime) {
    requirePermanentJewel(primaryJewelExpireTime, DEFAULT_ROLE);
  }

  public static void assertCombineAndInsertInputsPermanent(
      String primaryJewelExpireTime, String materialExpireTime) {
    requirePermanentJewel(primaryJewelExpireTime, DEFAULT_ROLE);
    requirePermanentJewel(materialExpireTime, MATERIAL_ROLE);
  }

  public static void assertCombineAndInsertInputsPermanent(
      String primaryJewelExpireTime,
      String firstMaterialExpireTime,
      String... extraMaterialExpireTimes) {
    requirePermanentJewel(primaryJewelExpireTime, DEFAULT_ROLE);
    requirePermanentJewel(firstMaterialExpireTime, MATERIAL_ROLE + "[0]");
    if (extraMaterialExpireTimes == null) {
      return;
    }
    for (int i = 0; i < extraMaterialExpireTimes.length; i++) {
      requirePermanentJewel(extraMaterialExpireTimes[i], MATERIAL_ROLE + "[" + (i + 1) + "]");
    }
  }

  public static void assertSlotPermanent(
      Connection conn, int characterId, int tab, int slot, String roleLabel) throws SQLException {
    if (conn == null || characterId <= 0 || tab < 0 || slot < 0) {
      throw new BusinessRejectionException("Invalid inventory slot for permanent jewel check");
    }
    if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      return;
    }
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    String sql = buildExpireLookupSql(hasTab);
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, tab);
      }
      query.setInt(idx, slot);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          requirePermanentJewel(rows.getString(1), roleLabel);
        }
      }
    }
  }

  private static String buildExpireLookupSql(boolean hasTab) {
    String tabFilter = hasTab ? "AND tab = ? " : "";
    return "SELECT expire_time FROM character_inventory "
        + "WHERE character_id = ? "
        + tabFilter
        + "AND slot_index = ? AND equipped = 0 LIMIT 2";
  }
}
