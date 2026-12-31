// 【模块职责】维护独立多槽位变身外观表 l015_appearance_slots 与角色独立冷却表 l015_appearance_cooldowns 的建表、读写、互斥激活、过期清理与图鉴写入。
// 【上下游】由 L015AppearanceCollectionHandler 与 L015AppearanceSyncCodec 调用；只读兼容投影存量 p9_selection，幂等写入 p4_account_collection。
// 【线程模型与不变量】所有写入由调用方 WriteTxn 控制事务；同一角色至多 1 条 active=1；绝不修改存量 p9_selection 表结构。
// 【验证入口】执行 L015AppearanceCollectionTest 覆盖多槽位共存、互斥激活、到期清理与兼容迁移。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

public final class L015AppearanceCollectionStore {
  public static final int REGISTER_TYPE_TRANSFORM = 0;
  public static final int REGISTER_TYPE_VEHICLE = 1;
  public static final int MIN_REGISTER_TYPE = REGISTER_TYPE_TRANSFORM;
  public static final int MAX_REGISTER_TYPE = REGISTER_TYPE_VEHICLE;
  public static final int MIN_SLOT_INDEX = 0;
  public static final int MAX_SLOT_INDEX = 7;
  public static final long PERMANENT_EXPIRES_AT = Long.MAX_VALUE;
  public static final long DEFAULT_TEMP_DURATION_SECONDS = 3600L;
  public static final long DEFAULT_COOLDOWN_SECONDS = 10L;

  public static final String TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l015_appearance_slots("
          + "owner INTEGER NOT NULL,"
          + "register_type INTEGER NOT NULL,"
          + "slot_index INTEGER NOT NULL,"
          + "appearance_id TEXT NOT NULL,"
          + "active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0,1)),"
          + "expires_at INTEGER NOT NULL,"
          + "cooldown_end_at INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner, register_type, slot_index))";

  private static final String INDEX_DDL =
      "CREATE INDEX IF NOT EXISTS l015_appearance_slots_owner_exp "
          + "ON l015_appearance_slots(owner, expires_at)";

  public static final String COOLDOWN_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l015_appearance_cooldowns("
          + "owner INTEGER PRIMARY KEY,"
          + "cooldown_end_at INTEGER NOT NULL)";

  public record AppearanceSlot(
      long owner, int registerType, int slotIndex, String appearanceId,
      boolean active, long expiresAt, long cooldownEndAt, long updatedAt) {}

  public record SyncSnapshot(
      List<String> transformCollection, List<String> vehicleCollection,
      List<AppearanceSlot> slots, AppearanceSlot activeSlot,
      long activeExpireAt, long cooldownEndAt) {}

  private L015AppearanceCollectionStore() {}

  public static boolean isValidRegisterType(int registerType) {
    return registerType >= MIN_REGISTER_TYPE && registerType <= MAX_REGISTER_TYPE;
  }

  public static boolean isValidSlotIndex(int slotIndex) {
    return slotIndex >= MIN_SLOT_INDEX && slotIndex <= MAX_SLOT_INDEX;
  }

  public static void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      tx.commit();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(TABLE_DDL);
      st.execute(INDEX_DDL);
      st.execute(COOLDOWN_TABLE_DDL);
    }
  }

  public static boolean migrateFromLegacyIfEmpty(
      Connection conn, long owner, long nowEpochSec) throws SQLException {
    if (countOwnerSlots(conn, owner) > 0 || !tableExists(conn, "p9_selection")) {
      return false;
    }
    String sql =
        "SELECT kind, id, active, expires FROM p9_selection WHERE owner=? AND expires>? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        int legacyKind = rs.getInt(1);
        String appearanceId = rs.getString(2);
        boolean active = rs.getInt(3) != 0;
        long expiresAt = rs.getLong(4);
        if (appearanceId == null || appearanceId.isBlank()) {
          return false;
        }
        int registerType =
            isValidRegisterType(legacyKind) ? legacyKind : REGISTER_TYPE_TRANSFORM;
        AppearanceSlot projected =
            new AppearanceSlot(
                owner, registerType, 0, appearanceId, active, expiresAt, 0L, nowEpochSec);
        upsertSlot(conn, projected);
        return true;
      }
    }
  }

  public static void upsertSlot(Connection conn, AppearanceSlot slot) throws SQLException {
    if (!isValidRegisterType(slot.registerType()) || !isValidSlotIndex(slot.slotIndex())) {
      throw new IllegalArgumentException("Invalid registerType or slotIndex");
    }
    if (slot.active()) {
      deactivateAllOwnerSlots(conn, slot.owner(), slot.updatedAt());
    }
    String sql =
        "INSERT INTO l015_appearance_slots("
            + "owner,register_type,slot_index,appearance_id,active,expires_at,cooldown_end_at,updated_at)"
            + " VALUES(?,?,?,?,?,?,?,?) "
            + "ON CONFLICT(owner,register_type,slot_index) DO UPDATE SET "
            + "appearance_id=excluded.appearance_id,"
            + "active=excluded.active,"
            + "expires_at=excluded.expires_at,"
            + "cooldown_end_at=excluded.cooldown_end_at,"
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, slot.owner());
      ps.setInt(2, slot.registerType());
      ps.setInt(3, slot.slotIndex());
      ps.setString(4, slot.appearanceId());
      ps.setInt(5, slot.active() ? 1 : 0);
      ps.setLong(6, slot.expiresAt());
      ps.setLong(7, slot.cooldownEndAt());
      ps.setLong(8, slot.updatedAt());
      ps.executeUpdate();
    }
  }

  public static int setSlotActiveExclusive(
      Connection conn, long owner, int registerType, int slotIndex,
      boolean active, long cooldownEndAt, long nowEpochSec) throws SQLException {
    deactivateAllOwnerSlots(conn, owner, nowEpochSec);
    String sql =
        "UPDATE l015_appearance_slots SET active=?, cooldown_end_at=?, updated_at=? "
            + "WHERE owner=? AND register_type=? AND slot_index=? AND expires_at>?";
    int updated;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, active ? 1 : 0);
      ps.setLong(2, cooldownEndAt);
      ps.setLong(3, nowEpochSec);
      ps.setLong(4, owner);
      ps.setInt(5, registerType);
      ps.setInt(6, slotIndex);
      ps.setLong(7, nowEpochSec);
      updated = ps.executeUpdate();
    }
    if (updated > 0 && cooldownEndAt > 0L) {
      upsertOwnerCooldown(conn, owner, cooldownEndAt);
    }
    return updated;
  }

  public static void upsertOwnerCooldown(Connection conn, long owner, long cooldownEndAt)
      throws SQLException {
    String sql =
        "INSERT INTO l015_appearance_cooldowns(owner, cooldown_end_at) VALUES(?, ?) "
            + "ON CONFLICT(owner) DO UPDATE SET "
            + "cooldown_end_at=max(cooldown_end_at, excluded.cooldown_end_at)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, cooldownEndAt);
      ps.executeUpdate();
    }
  }

  public static int purgeExpired(Connection conn, long owner, long nowEpochSec)
      throws SQLException {
    String sql = "DELETE FROM l015_appearance_slots WHERE owner=? AND expires_at<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, nowEpochSec);
      return ps.executeUpdate();
    }
  }

  public static Optional<AppearanceSlot> findSlot(
      Connection conn, long owner, int registerType, int slotIndex, long nowEpochSec)
      throws SQLException {
    String sql =
        "SELECT owner,register_type,slot_index,appearance_id,active,expires_at,cooldown_end_at,updated_at "
            + "FROM l015_appearance_slots "
            + "WHERE owner=? AND register_type=? AND slot_index=? AND expires_at>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, registerType);
      ps.setInt(3, slotIndex);
      ps.setLong(4, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readSlot(rs)) : Optional.empty();
      }
    }
  }

  public static Optional<AppearanceSlot> findActiveSlot(
      Connection conn, long owner, long nowEpochSec) throws SQLException {
    String sql =
        "SELECT owner,register_type,slot_index,appearance_id,active,expires_at,cooldown_end_at,updated_at "
            + "FROM l015_appearance_slots "
            + "WHERE owner=? AND active=1 AND expires_at>? "
            + "ORDER BY updated_at DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readSlot(rs)) : Optional.empty();
      }
    }
  }

  public static Optional<AppearanceSlot> findPreferredSlot(
      Connection conn, long owner, long nowEpochSec) throws SQLException {
    Optional<AppearanceSlot> active = findActiveSlot(conn, owner, nowEpochSec);
    if (active.isPresent()) {
      return active;
    }
    String sql =
        "SELECT owner,register_type,slot_index,appearance_id,active,expires_at,cooldown_end_at,updated_at "
            + "FROM l015_appearance_slots WHERE owner=? AND expires_at>? "
            + "ORDER BY updated_at DESC, register_type ASC, slot_index ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(readSlot(rs)) : Optional.empty();
      }
    }
  }

  public static List<AppearanceSlot> listValidSlots(
      Connection conn, long owner, long nowEpochSec) throws SQLException {
    List<AppearanceSlot> out = new ArrayList<>();
    String sql =
        "SELECT owner,register_type,slot_index,appearance_id,active,expires_at,cooldown_end_at,updated_at "
            + "FROM l015_appearance_slots WHERE owner=? AND expires_at>? "
            + "ORDER BY register_type ASC, slot_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readSlot(rs));
        }
      }
    }
    return List.copyOf(out);
  }

  public static long maxOwnerCooldownEnd(Connection conn, long owner) throws SQLException {
    long cooldown = 0L;
    if (tableExists(conn, "l015_appearance_cooldowns")) {
      String cdSql = "SELECT cooldown_end_at FROM l015_appearance_cooldowns WHERE owner=?";
      try (PreparedStatement ps = conn.prepareStatement(cdSql)) {
        ps.setLong(1, owner);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            cooldown = rs.getLong(1);
          }
        }
      }
    }
    String slotSql = "SELECT coalesce(max(cooldown_end_at), 0) FROM l015_appearance_slots WHERE owner=?";
    try (PreparedStatement ps = conn.prepareStatement(slotSql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          cooldown = Math.max(cooldown, rs.getLong(1));
        }
      }
    }
    return cooldown;
  }

  public static boolean unlockAccountAppearance(
      Connection conn, long accountId, int registerType, String appearanceId) throws SQLException {
    if (!isValidRegisterType(registerType) || appearanceId == null || appearanceId.isBlank()) {
      throw new IllegalArgumentException("Invalid registerType or appearanceId");
    }
    String category = registerType == REGISTER_TYPE_VEHICLE ? "VEHICLE" : "TRANSFORM";
    String sql =
        "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id) "
            + "VALUES(?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, category);
      ps.setString(3, appearanceId);
      return ps.executeUpdate() == 1;
    }
  }

  public static boolean unlockAccountTransform(
      Connection conn, long accountId, String collectionId) throws SQLException {
    return unlockAccountAppearance(conn, accountId, REGISTER_TYPE_TRANSFORM, collectionId);
  }

  public static boolean hasOwnedAppearance(
      Connection conn, long accountId, int registerType, String appearanceId) throws SQLException {
    if (registerType == REGISTER_TYPE_TRANSFORM) {
      return hasAccountCollection(conn, accountId, "TRANSFORM", appearanceId);
    }
    if (hasAccountCollection(conn, accountId, "VEHICLE", appearanceId)) {
      return true;
    }
    if (!tableExists(conn, "p14_permanent_vehicle")) {
      return false;
    }
    String sql =
        "SELECT count(*) FROM p14_permanent_vehicle WHERE account_id=? AND vehicle_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, appearanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  public static List<String> listAccountTransforms(Connection conn, long accountId)
      throws SQLException {
    return listAccountCollection(conn, accountId, "TRANSFORM");
  }

  public static List<String> listAccountVehicles(Connection conn, long accountId)
      throws SQLException {
    LinkedHashSet<String> merged = new LinkedHashSet<>(listAccountCollection(conn, accountId, "VEHICLE"));
    if (tableExists(conn, "p14_permanent_vehicle")) {
      String sql =
          "SELECT vehicle_id FROM p14_permanent_vehicle WHERE account_id=? ORDER BY vehicle_id";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, accountId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String id = rs.getString(1);
            if (id != null && !id.isBlank()) {
              merged.add(id);
            }
          }
        }
      }
    }
    return List.copyOf(merged);
  }

  public static SyncSnapshot loadSyncSnapshot(
      Connection conn, long owner, long accountId, long nowEpochSec) throws SQLException {
    List<String> transforms = listAccountTransforms(conn, accountId);
    List<String> vehicles = listAccountVehicles(conn, accountId);
    List<AppearanceSlot> slots = listValidSlots(conn, owner, nowEpochSec);
    AppearanceSlot active = null;
    long maxCooldown = maxOwnerCooldownEnd(conn, owner);
    for (AppearanceSlot slot : slots) {
      if (slot.active()) {
        active = slot;
      }
      if (slot.cooldownEndAt() > maxCooldown) {
        maxCooldown = slot.cooldownEndAt();
      }
    }
    long activeExpire = active != null ? active.expiresAt() : 0L;
    return new SyncSnapshot(transforms, vehicles, slots, active, activeExpire, maxCooldown);
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private static boolean hasAccountCollection(
      Connection conn, long accountId, String category, String collectionId) throws SQLException {
    if (!tableExists(conn, "p4_account_collection")) {
      return false;
    }
    String sql =
        "SELECT count(*) FROM p4_account_collection "
            + "WHERE account_id=? AND category=? AND collection_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, category);
      ps.setString(3, collectionId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private static List<String> listAccountCollection(
      Connection conn, long accountId, String category) throws SQLException {
    if (!tableExists(conn, "p4_account_collection")) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    String sql =
        "SELECT collection_id FROM p4_account_collection "
            + "WHERE account_id=? AND category=? ORDER BY collection_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, category);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            out.add(id);
          }
        }
      }
    }
    return List.copyOf(out);
  }

  private static void deactivateAllOwnerSlots(Connection conn, long owner, long nowEpochSec)
      throws SQLException {
    String sql =
        "UPDATE l015_appearance_slots SET active=0, updated_at=? WHERE owner=? AND active=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowEpochSec);
      ps.setLong(2, owner);
      ps.executeUpdate();
    }
  }

  private static long countOwnerSlots(Connection conn, long owner) throws SQLException {
    String sql = "SELECT count(*) FROM l015_appearance_slots WHERE owner=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static AppearanceSlot readSlot(ResultSet rs) throws SQLException {
    return new AppearanceSlot(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
        rs.getInt(5) != 0, rs.getLong(6), rs.getLong(7), rs.getLong(8));
  }
}
