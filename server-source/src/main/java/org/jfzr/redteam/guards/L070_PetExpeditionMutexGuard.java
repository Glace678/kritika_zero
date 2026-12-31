/* 【模块职责】无状态宠物远征互斥防线胶囊，按 owner + (pet_id OR pet_serial>0) 精确判定远征绑定状态并阻断改造。
 * 【上下游】供合并窗口单行接入 P12PetTransformBridge.requireOwnedIdlePet 与 PetAndServantLifecycleService.requireNotInExpedition；只读 p9_explore_pet_binding。
 * 【线程模型与不变量】无共享可变状态，复用调用方事务连接；SQLException 原样上抛绝不吞错，业务拦截抛出 LifecycleException(PET_ON_EXPEDITION) 保障事务回滚。
 * 【修改后的验证入口】执行 python3 build.py 与 JDK 21 运行 org.jfzr.redteam.fuzz.L070_PetExpeditionMutexFuzzTest。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;

/**
 * 独立 4 参宠物远征互斥防线胶囊（L070 / V-B2）。
 *
 * <p>与 {@code PetAndServantLifecycleService.isPetInExpedition(Connection, long, String, long)}
 * 语义严格对齐：覆盖图鉴直派合法写入 {@code pet_serial = 0}、同 {@code pet_id} 多实例序列号不一致，
 * 以及仅含旧列 {@code character_id} 或缺失远征表时的安全降级场景。
 */
public final class L070_PetExpeditionMutexGuard {
  private static final String TABLE_EXPLORE_PET_BINDING = "p9_explore_pet_binding";

  private static final String SQL_OWNER_AND_PET_ID_OR_SERIAL =
      """
      SELECT 1
        FROM p9_explore_pet_binding
       WHERE owner = ?
         AND ((? <> '' AND pet_id = ?) OR (pet_serial > 0 AND pet_serial = ?))
       LIMIT 1
      """;

  private static final String SQL_LEGACY_CHARACTER_ID =
      """
      SELECT 1
        FROM p9_explore_pet_binding
       WHERE character_id = ?
         AND pet_serial > 0
         AND pet_serial = ?
       LIMIT 1
      """;

  private static final String SQL_FALLBACK_SERIAL_ONLY =
      """
      SELECT 1
        FROM p9_explore_pet_binding
       WHERE pet_serial > 0
         AND pet_serial = ?
       LIMIT 1
      """;

  private L070_PetExpeditionMutexGuard() {}

  /**
   * 校验指定角色的宠物是否绑定在活跃远征中。
   *
   * @param conn 当前事务或只读 SQLite 连接，不得为 null
   * @param characterId 角色 ID（对应 {@code p9_explore_pet_binding.owner}）
   * @param petId 宠物模板 ID（对应 {@code p9_explore_pet_binding.pet_id}），可为 null 或空串
   * @param petSerial 宠物实例序列号（对应 {@code p9_explore_pet_binding.pet_serial}）
   * @return 命中活跃远征绑定返回 {@code true}；表不存在或未命中返回 {@code false}
   * @throws SQLException 底层数据库查询失败时原样抛出
   */
  public static boolean isPetBoundToExpedition(
      Connection conn, long characterId, String petId, long petSerial) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    String normalizedPetId = normalizePetId(petId);
    if (normalizedPetId.isEmpty() && petSerial <= 0L) {
      return false;
    }
    if (!tableExists(conn, TABLE_EXPLORE_PET_BINDING)) {
      return false;
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "owner")
        && hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "pet_id")) {
      return queryByOwnerAndPetKey(conn, characterId, normalizedPetId, petSerial);
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "character_id")) {
      return queryByLegacyCharacterId(conn, characterId, petSerial);
    }
    return queryBySerialOnly(conn, petSerial);
  }

  /**
   * 断言指定宠物当前未处于远征绑定状态；若已绑定则抛出 {@link LifecycleException}（原因码 {@link
   * Reason#PET_ON_EXPEDITION}）以触发外层事务原子回滚。
   *
   * @param conn 当前事务 SQLite 连接，不得为 null
   * @param characterId 角色 ID
   * @param petId 宠物模板 ID
   * @param petSerial 宠物实例序列号
   * @throws SQLException 底层数据库查询失败时原样抛出
   * @throws LifecycleException 宠物处于活跃远征中时抛出
   */
  public static void requireNotInExpedition(
      Connection conn, long characterId, String petId, long petSerial) throws SQLException {
    if (isPetBoundToExpedition(conn, characterId, petId, petSerial)) {
      String normalizedPetId = normalizePetId(petId);
      throw new LifecycleException(
          Reason.PET_ON_EXPEDITION,
          "Pet is currently bound to an active expedition: owner="
              + characterId
              + ", petId="
              + normalizedPetId
              + ", petSerial="
              + petSerial);
    }
  }

  private static boolean queryByOwnerAndPetKey(
      Connection conn, long characterId, String normalizedPetId, long petSerial)
      throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_OWNER_AND_PET_ID_OR_SERIAL)) {
      ps.setLong(1, characterId);
      ps.setString(2, normalizedPetId);
      ps.setString(3, normalizedPetId);
      ps.setLong(4, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryByLegacyCharacterId(
      Connection conn, long characterId, long petSerial) throws SQLException {
    if (characterId <= 0L || petSerial <= 0L) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_LEGACY_CHARACTER_ID)) {
      ps.setLong(1, characterId);
      ps.setLong(2, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryBySerialOnly(Connection conn, long petSerial) throws SQLException {
    if (petSerial <= 0L) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_FALLBACK_SERIAL_ONLY)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String normalizePetId(String petId) {
    if (petId == null) {
      return "";
    }
    return petId.trim();
  }
}
