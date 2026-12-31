/* 【模块职责】无状态账号级宠物三态互斥防线胶囊，按 account_id/owner + state='ACTIVE' 协同校验远征、出战与乘骑互斥。
 * 【上下游】供次日合并窗口接入 PetAndServantLifecycleService.isPetInExpedition 与 Phase9WirePetGarden.pickAvailablePet；只读宠物与角色状态表。
 * 【线程模型与不变量】无共享可变状态，复用调用方事务连接；SQLException 原样上抛绝不吞错，业务拦截抛出 LifecycleException(PET_ON_EXPEDITION) 保障事务回滚。
 * 【修改后的验证入口】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py 与 JDK 21 运行 org.jfzr.redteam.fuzz.L070_PetExpeditionMutexFuzzTest。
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
 * 账号级宠物三态互斥防线胶囊（L070 / V-B2）。
 *
 * <p>对齐 {@code L014PetMutexArbiter} 的账号级三态互斥语义并补齐 {@code state='ACTIVE'} 过滤：
 * 覆盖同账号跨角色图鉴直派（{@code pet_serial = 0}）、同 {@code pet_id} 多实例序列号错配、
 * 出战（{@code summoned = 1}）与乘骑（{@code riding = 1}）跨角色排重，以及旧表结构安全降级。
 */
public final class L070_PetExpeditionMutexGuard {
  private static final String TABLE_CHARACTER = "game_character";
  private static final String TABLE_COLLECTION = "p4_account_collection";
  private static final String TABLE_EXPLORE_PET_BINDING = "p9_explore_pet_binding";
  private static final String TABLE_PET_INSTANCE = "p19_pet_instance";
  private static final String TABLE_SERVANT_RIDE_STATE = "p19_servant_ride_state";

  private L070_PetExpeditionMutexGuard() {}

  /**
   * 校验指定角色（及同账号其他活跃角色）的宠物是否绑定在活跃远征中。
   *
   * @param conn 当前事务或只读 SQLite 连接，不得为 null
   * @param characterId 角色 ID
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
    boolean hasState = hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "state");
    String ownerCol = resolveBindingOwnerColumn(conn);
    if (ownerCol != null && hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "pet_id")) {
      long accountId = resolveAccountId(conn, characterId);
      return queryByOwnerAndPetKey(
          conn, ownerCol, characterId, accountId, normalizedPetId, petSerial, hasState);
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "character_id")) {
      return queryByLegacyCharacterId(conn, characterId, petSerial, hasState);
    }
    return queryBySerialOnly(conn, petSerial, hasState);
  }

  /**
   * 断言指定宠物当前未处于活跃远征绑定状态；若已绑定则抛出 {@link LifecycleException}（原因码 {@link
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

  /**
   * 判定指定图鉴宠物在账号维度下是否完全空闲（未被同账号任意未删除角色远征、出战或乘骑占用）。
   *
   * @param conn 当前事务或只读 SQLite 连接，不得为 null
   * @param characterId 发起选宠的角色 ID
   * @param petId 候选图鉴宠物模板 ID
   * @return 账号下三态均空闲返回 {@code true}；任一状态占用或入参非法返回 {@code false}
   * @throws SQLException 底层数据库查询失败时原样抛出
   */
  public static boolean isPetAvailableForAccountExpedition(
      Connection conn, long characterId, String petId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    String normalizedPetId = normalizePetId(petId);
    if (characterId <= 0L || normalizedPetId.isEmpty()) {
      return false;
    }
    long accountId = resolveAccountId(conn, characterId);
    return isPetAvailableForAccountExpedition(conn, characterId, accountId, normalizedPetId);
  }

  /**
   * 面向 {@code Phase9WirePetGarden.pickAvailablePet} 的账号级空闲图鉴宠物挑选入口。
   *
   * <p>按 {@code collection_id} 升序扫描账号图鉴宠物，跳过被同账号任意存活角色活跃远征、出战或乘骑占用的宠物。
   *
   * @param conn 当前事务或只读 SQLite 连接，不得为 null
   * @param characterId 发起远征的角色 ID
   * @return 首只账号级空闲图鉴宠物 ID；无可用宠物或缺少图鉴表时返回 {@code null}
   * @throws SQLException 底层数据库查询失败时原样抛出
   */
  public static String pickAvailablePetForAccount(Connection conn, long characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || !tableExists(conn, TABLE_COLLECTION)) {
      return null;
    }
    long accountId = resolveAccountId(conn, characterId);
    if (accountId <= 0L) {
      return null;
    }
    String sql =
        "SELECT collection_id FROM "
            + TABLE_COLLECTION
            + " WHERE account_id = ? AND category = 'PET' ORDER BY collection_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String candidate = normalizePetId(rs.getString(1));
          if (!candidate.isEmpty()
              && isPetAvailableForAccountExpedition(conn, characterId, accountId, candidate)) {
            return candidate;
          }
        }
      }
    }
    return null;
  }

  private static boolean isPetAvailableForAccountExpedition(
      Connection conn, long characterId, long accountId, String normalizedPetId)
      throws SQLException {
    if (isPetBoundToExpedition(conn, characterId, normalizedPetId, 0L)) {
      return false;
    }
    if (queryAccountStateBusy(
        conn, TABLE_PET_INSTANCE, "pet_id", "summoned = 1", characterId, accountId, normalizedPetId)) {
      return false;
    }
    return !queryAccountStateBusy(
        conn,
        TABLE_SERVANT_RIDE_STATE,
        "servant_id",
        "riding = 1",
        characterId,
        accountId,
        normalizedPetId);
  }

  private static boolean queryByOwnerAndPetKey(
      Connection conn,
      String ownerCol,
      long characterId,
      long accountId,
      String normalizedPetId,
      long petSerial,
      boolean hasState)
      throws SQLException {
    if (characterId <= 0L) {
      return false;
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "account_id")) {
      String sql =
          "SELECT 1 FROM "
              + TABLE_EXPLORE_PET_BINDING
              + " WHERE ((pet_serial > 0 AND pet_serial = ?)"
              + " OR (("
              + ownerCol
              + " = ? OR (account_id > 0 AND account_id = ?)) AND ? <> '' AND pet_id = ?))"
              + activeStateClause(hasState, "")
              + " LIMIT 1";
      return executeAccountBindingQuery(conn, sql, petSerial, characterId, accountId, normalizedPetId);
    }
    if (accountId > 0L) {
      String activeChar = activeCharacterClause(conn, "gc.");
      String sql =
          "SELECT 1 FROM "
              + TABLE_EXPLORE_PET_BINDING
              + " b LEFT JOIN "
              + TABLE_CHARACTER
              + " gc ON gc.id = b."
              + ownerCol
              + " WHERE ((b.pet_serial > 0 AND b.pet_serial = ?)"
              + " OR ((b."
              + ownerCol
              + " = ? OR (gc.account_id = ?"
              + activeChar
              + ")) AND ? <> '' AND b.pet_id = ?))"
              + activeStateClause(hasState, "b.")
              + " LIMIT 1";
      return executeAccountBindingQuery(conn, sql, petSerial, characterId, accountId, normalizedPetId);
    }
    return querySingleOwner(conn, ownerCol, characterId, normalizedPetId, petSerial, hasState);
  }

  private static boolean executeAccountBindingQuery(
      Connection conn,
      String sql,
      long petSerial,
      long characterId,
      long accountId,
      String normalizedPetId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, normalizedPetId);
      ps.setString(5, normalizedPetId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean querySingleOwner(
      Connection conn,
      String ownerCol,
      long characterId,
      String normalizedPetId,
      long petSerial,
      boolean hasState)
      throws SQLException {
    String sql =
        "SELECT 1 FROM "
            + TABLE_EXPLORE_PET_BINDING
            + " WHERE ((pet_serial > 0 AND pet_serial = ?)"
            + " OR ("
            + ownerCol
            + " = ? AND ? <> '' AND pet_id = ?))"
            + activeStateClause(hasState, "")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, characterId);
      ps.setString(3, normalizedPetId);
      ps.setString(4, normalizedPetId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryByLegacyCharacterId(
      Connection conn, long characterId, long petSerial, boolean hasState) throws SQLException {
    if (characterId <= 0L || petSerial <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM "
            + TABLE_EXPLORE_PET_BINDING
            + " WHERE character_id = ? AND pet_serial > 0 AND pet_serial = ?"
            + activeStateClause(hasState, "")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryBySerialOnly(Connection conn, long petSerial, boolean hasState)
      throws SQLException {
    if (petSerial <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM "
            + TABLE_EXPLORE_PET_BINDING
            + " WHERE pet_serial > 0 AND pet_serial = ?"
            + activeStateClause(hasState, "")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean queryAccountStateBusy(
      Connection conn,
      String table,
      String petIdCol,
      String statePred,
      long characterId,
      long accountId,
      String normalizedPetId)
      throws SQLException {
    if (!tableExists(conn, table)) {
      return false;
    }
    if (accountId <= 0L) {
      String sql =
          "SELECT 1 FROM "
              + table
              + " WHERE character_id = ? AND "
              + petIdCol
              + " = ? AND "
              + statePred
              + " LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setString(2, normalizedPetId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    String activeChar = activeCharacterClause(conn, "gc.");
    String sql =
        "SELECT 1 FROM "
            + table
            + " t LEFT JOIN "
            + TABLE_CHARACTER
            + " gc ON gc.id = t.character_id"
            + " WHERE t."
            + statePred
            + " AND t."
            + petIdCol
            + " = ?"
            + " AND (t.character_id = ? OR (gc.account_id = ?"
            + activeChar
            + ")) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, normalizedPetId);
      ps.setLong(2, characterId);
      ps.setLong(3, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long resolveAccountId(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L
        || !tableExists(conn, TABLE_CHARACTER)
        || !hasColumn(conn, TABLE_CHARACTER, "account_id")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(account_id, 0) FROM "
            + TABLE_CHARACTER
            + " WHERE id = ?"
            + activeCharacterClause(conn, "")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        return Math.max(0L, rs.getLong(1));
      }
    }
  }

  private static String resolveBindingOwnerColumn(Connection conn) throws SQLException {
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "owner")) {
      return "owner";
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "owner_character_id")) {
      return "owner_character_id";
    }
    if (hasColumn(conn, TABLE_EXPLORE_PET_BINDING, "character_id")) {
      return "character_id";
    }
    return null;
  }

  private static String activeStateClause(boolean hasState, String alias) {
    if (!hasState) {
      return "";
    }
    return " AND UPPER(COALESCE(" + alias + "state, '')) = 'ACTIVE'";
  }

  private static String activeCharacterClause(Connection conn, String alias) throws SQLException {
    if (!hasColumn(conn, TABLE_CHARACTER, "delete_at")) {
      return "";
    }
    return " AND " + alias + "delete_at IS NULL";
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
