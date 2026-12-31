// 【模块职责】统一处理 0xE292/0xE9F1/0x31E4/0x9631/0x70F6 变身协议族与登录/切图到期清理生命周期钩子。
// 【上下游】由 Phase9GameplayRouter 与登录/切图钩子调用；委托 L015AppearanceCollectionStore 持久化，L015AppearanceSyncCodec 编码。
// 【线程模型与不变量】所有状态变更在 WriteTxn 内原子提交或回滚；过期道具零误扣，失败回包不泄漏过期记录。
// 【验证入口】执行 L015AppearanceCollectionTest 覆盖全部 5 个协议、冷却、过期清理与 0xE093 同步闭环。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.AppearanceSlot;
import org.jfzr.expansion.l015.L015AppearanceCollectionStore.SyncSnapshot;
import org.jfzr.expansion.l015.L015AppearanceValidator.CharacterProfile;
import org.jfzr.expansion.l015.L015AppearanceValidator.ResolvedTransformItem;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;

public final class L015AppearanceCollectionHandler {
  public static final int OP_CHANGE_APPEARANCE = 0xE292;
  public static final int OP_REGISTER_SLOT = 0xE9F1;
  public static final int OP_REGISTER_BY_USE_ITEM = 0x31E4;
  public static final int OP_USE_APPEARANCE_ITEM = 0x9631;
  public static final int OP_CHECK_EXPIRED = 0x70F6;

  private static final String SQL_FIND_ITEM_PREFIX =
      "SELECT id, item_id, stack_count, ";
  private static final String SQL_FIND_ITEM_SUFFIX =
      " FROM character_inventory "
          + "WHERE character_id=? AND slot_index=? AND equipped=0 AND stack_count>=1 "
          + "ORDER BY id ASC LIMIT 1";

  private static final String SQL_HAS_APPEARANCE_PARAM =
      "SELECT 1 FROM ItemInfo WHERE Id=? "
          + "AND UsableInfo_Params_key IN ('TransformId','AppearanceId','AppearanceChangeId','CollectionId') "
          + "AND trim(coalesce(UsableInfo_Params_value,''))!='' LIMIT 1";

  private static final String SQL_DELETE_LAST_ITEM =
      "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1";

  private static final String SQL_DECREMENT_ITEM =
      "UPDATE character_inventory SET stack_count=stack_count-1 "
          + "WHERE id=? AND character_id=? AND stack_count>1";

  public record DispatchResult(
      boolean accepted, int status, Packet reply,
      Packet syncPacket, Packet aoiBroadcastPacket, boolean syncRequired) {}

  private record ConsumedItem(long inventoryRowId, String itemId) {}

  private L015AppearanceCollectionHandler() {}

  public static boolean supportsOpcode(int opcode) {
    return opcode == OP_CHANGE_APPEARANCE
        || opcode == OP_REGISTER_SLOT
        || opcode == OP_REGISTER_BY_USE_ITEM
        || opcode == OP_USE_APPEARANCE_ITEM
        || opcode == OP_CHECK_EXPIRED;
  }

  public static DispatchResult dispatch(
      Database db, long owner, int targetSerial, Phase9Wire.Request request, long nowEpochSec)
      throws SQLException {
    if (request == null || request.shape() == null) {
      throw new IllegalArgumentException("Missing Phase9Wire.Request");
    }
    return switch (request.shape().opcode()) {
      case OP_REGISTER_SLOT ->
          handleRegisterSlot(
              db, owner, request.text(0), request.i(1), decodeSlotIndex(request, 2), nowEpochSec);
      case OP_REGISTER_BY_USE_ITEM ->
          handleRegisterByUseItem(
              db, owner, request.i(0), decodeSlotIndex(request, 1), nowEpochSec);
      case OP_USE_APPEARANCE_ITEM -> handleUseAppearanceItem(db, owner, request.i(0), nowEpochSec);
      case OP_CHANGE_APPEARANCE ->
          handleChangeAppearance(
              db, owner, request.i(0), null, null, targetSerial,
              nowEpochSec, L015AppearanceCollectionStore.DEFAULT_COOLDOWN_SECONDS);
      case OP_CHECK_EXPIRED -> handleCheckExpired(db, owner, targetSerial, nowEpochSec);
      default -> throw new IllegalArgumentException("Unsupported L015 opcode");
    };
  }

  public static DispatchResult handleRegisterSlot(
      Database db, long owner, String appearanceId, int registerType,
      int slotIndex, long nowEpochSec) throws SQLException {
    if (appearanceId == null
        || appearanceId.isBlank()
        || !L015AppearanceCollectionStore.isValidRegisterType(registerType)
        || !L015AppearanceCollectionStore.isValidSlotIndex(slotIndex)) {
      return rejectedRegisterSlot();
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      prepareOwnerState(conn, owner, nowEpochSec);
      CharacterProfile profile = L015AppearanceValidator.loadCharacterProfile(conn, owner);
      if (!L015AppearanceCollectionStore.hasOwnedAppearance(
          conn, profile.accountId(), registerType, appearanceId)) {
        return rejectedRegisterSlot();
      }
      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, profile, appearanceId, appearanceId);
      long existingCooldown = L015AppearanceCollectionStore.maxOwnerCooldownEnd(conn, owner);
      AppearanceSlot slot =
          new AppearanceSlot(
              owner, registerType, slotIndex, appearanceId, false,
              L015AppearanceCollectionStore.PERMANENT_EXPIRES_AT, existingCooldown, nowEpochSec);
      L015AppearanceCollectionStore.upsertSlot(conn, slot);
      tx.commit();
      Packet reply =
          L015AppearanceSyncCodec.encodeRegisterSlotReply(
              0, registerType, appearanceId, existingCooldown);
      return new DispatchResult(true, 0, reply, null, null, false);
    } catch (IllegalArgumentException rejected) {
      return rejectedRegisterSlot();
    }
  }

  public static DispatchResult handleRegisterByUseItem(
      Database db, long owner, int inventorySlot, int slotIndex, long nowEpochSec)
      throws SQLException {
    return registerByUseItemInternal(db, owner, inventorySlot, null, slotIndex, nowEpochSec);
  }

  public static DispatchResult handleRegisterByUseItem(
      Database db, long owner, int inventorySlot, int registerType,
      int slotIndex, long nowEpochSec) throws SQLException {
    if (!L015AppearanceCollectionStore.isValidRegisterType(registerType)) {
      return rejectedRegisterByUseItem();
    }
    return registerByUseItemInternal(db, owner, inventorySlot, registerType, slotIndex, nowEpochSec);
  }

  private static DispatchResult registerByUseItemInternal(
      Database db, long owner, int inventorySlot, Integer explicitRegisterType,
      int slotIndex, long nowEpochSec) throws SQLException {
    if (inventorySlot < 0
        || inventorySlot >= 4096
        || !L015AppearanceCollectionStore.isValidSlotIndex(slotIndex)) {
      return rejectedRegisterByUseItem();
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      prepareOwnerState(conn, owner, nowEpochSec);
      CharacterProfile profile = L015AppearanceValidator.loadCharacterProfile(conn, owner);
      ConsumedItem consumed =
          consumeUnexpiredTransformItem(conn, owner, inventorySlot, nowEpochSec);
      ResolvedTransformItem resolved =
          L015AppearanceValidator.resolveTransformItem(conn, consumed.itemId(), true);
      int effectiveRegisterType =
          explicitRegisterType != null ? explicitRegisterType : resolved.registerType();
      if (!L015AppearanceCollectionStore.isValidRegisterType(effectiveRegisterType)) {
        return rejectedRegisterByUseItem();
      }
      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, profile, resolved.appearanceId(), consumed.itemId());
      long expiresAt = Math.addExact(nowEpochSec, resolved.durationSeconds());
      long existingCooldown = L015AppearanceCollectionStore.maxOwnerCooldownEnd(conn, owner);
      AppearanceSlot slot =
          new AppearanceSlot(
              owner, effectiveRegisterType, slotIndex, resolved.appearanceId(),
              false, expiresAt, existingCooldown, nowEpochSec);
      L015AppearanceCollectionStore.upsertSlot(conn, slot);
      tx.commit();
      Packet reply =
          L015AppearanceSyncCodec.encodeRegisterByUseItemReply(
              0, effectiveRegisterType, resolved.appearanceId(), expiresAt, existingCooldown);
      return new DispatchResult(true, 0, reply, null, null, false);
    } catch (IllegalArgumentException | ArithmeticException rejected) {
      return rejectedRegisterByUseItem();
    }
  }

  public static DispatchResult handleUseAppearanceItem(
      Database db, long owner, int inventorySlot, long nowEpochSec) throws SQLException {
    if (inventorySlot < 0 || inventorySlot >= 4096) {
      return rejectedUseItem();
    }
    long accountId;
    ResolvedTransformItem resolved;
    SyncSnapshot snapshot;
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      prepareOwnerState(conn, owner, nowEpochSec);
      CharacterProfile profile = L015AppearanceValidator.loadCharacterProfile(conn, owner);
      accountId = profile.accountId();
      ConsumedItem consumed =
          consumeUnexpiredTransformItem(conn, owner, inventorySlot, nowEpochSec);
      resolved = L015AppearanceValidator.resolveTransformItem(conn, consumed.itemId(), false);
      L015AppearanceValidator.verifyClassAndGenderCompatibility(
          conn, profile, resolved.appearanceId(), consumed.itemId());
      L015AppearanceCollectionStore.unlockAccountAppearance(
          conn, accountId, resolved.registerType(), resolved.appearanceId());
      snapshot = L015AppearanceCollectionStore.loadSyncSnapshot(conn, owner, accountId, nowEpochSec);
      tx.commit();
    } catch (IllegalArgumentException rejected) {
      return rejectedUseItem();
    }
    CollectionPassiveService.invalidateAccount(accountId);
    Packet reply =
        L015AppearanceSyncCodec.encodeUseItemReply(
            0, resolved.registerType(), resolved.appearanceId());
    Packet syncPacket = L015AppearanceSyncCodec.encodeSyncCollectionPacket(snapshot);
    return new DispatchResult(true, 0, reply, syncPacket, null, true);
  }

  public static DispatchResult handleChangeAppearance(
      Database db, long owner, int activeFlag, Integer registerType,
      Integer slotIndex, int targetSerial, long nowEpochSec, long cooldownSeconds)
      throws SQLException {
    if (activeFlag != 0 && activeFlag != 1) {
      return rejectedChangeAppearance(targetSerial);
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      prepareOwnerState(conn, owner, nowEpochSec);
      Optional<AppearanceSlot> targetOpt =
          resolveTargetSlot(conn, owner, registerType, slotIndex, nowEpochSec);
      if (targetOpt.isEmpty()) {
        return rejectedChangeAppearance(targetSerial);
      }
      AppearanceSlot target = targetOpt.get();
      long ownerCooldownEnd = L015AppearanceCollectionStore.maxOwnerCooldownEnd(conn, owner);
      if (ownerCooldownEnd > nowEpochSec || target.cooldownEndAt() > nowEpochSec) {
        return rejectedChangeAppearance(targetSerial);
      }
      long nextCooldownEnd = Math.addExact(nowEpochSec, Math.max(1L, cooldownSeconds));
      int updated =
          L015AppearanceCollectionStore.setSlotActiveExclusive(
              conn, owner, target.registerType(), target.slotIndex(),
              activeFlag == 1, nextCooldownEnd, nowEpochSec);
      if (updated != 1) {
        return rejectedChangeAppearance(targetSerial);
      }
      tx.commit();
      Packet reply =
          L015AppearanceSyncCodec.encodeChangeAppearanceReply(
              0, target.registerType(), activeFlag == 1, targetSerial,
              target.appearanceId(), target.expiresAt(), nextCooldownEnd);
      return new DispatchResult(true, 0, reply, null, reply, false);
    } catch (IllegalArgumentException | ArithmeticException rejected) {
      return rejectedChangeAppearance(targetSerial);
    }
  }

  public static DispatchResult handleCheckExpired(
      Database db, long owner, int targetSerial, long nowEpochSec) throws SQLException {
    int purged = purgeExpiredOnLifecycle(db, owner, nowEpochSec);
    boolean deleted = purged > 0;
    Packet reply = L015AppearanceSyncCodec.encodeCheckExpiredReply(deleted);
    Packet aoiReset =
        deleted
            ? L015AppearanceSyncCodec.encodeChangeAppearanceReply(
                0, 0, false, targetSerial, "", 0L, 0L)
            : null;
    return new DispatchResult(true, 0, reply, null, aoiReset, false);
  }

  public static int purgeExpiredOnLifecycle(Database db, long owner, long nowEpochSec)
      throws SQLException {
    if (db == null || owner <= 0L) {
      throw new IllegalArgumentException("Invalid database or owner");
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      L015AppearanceCollectionStore.ensureSchema(conn);
      L015AppearanceCollectionStore.migrateFromLegacyIfEmpty(conn, owner, nowEpochSec);
      int purged = L015AppearanceCollectionStore.purgeExpired(conn, owner, nowEpochSec);
      tx.commit();
      return purged;
    }
  }

  public static SyncSnapshot loadLoginSyncSnapshot(Database db, long owner, long nowEpochSec)
      throws SQLException {
    purgeExpiredOnLifecycle(db, owner, nowEpochSec);
    try (Connection conn = db.open()) {
      CharacterProfile profile = L015AppearanceValidator.loadCharacterProfile(conn, owner);
      return L015AppearanceCollectionStore.loadSyncSnapshot(
          conn, owner, profile.accountId(), nowEpochSec);
    }
  }

  public static Packet encodeSyncPacket(Database db, long characterId, long nowEpochSec)
      throws SQLException {
    return L015AppearanceSyncCodec.encodeSyncCollectionPacket(
        loadLoginSyncSnapshot(db, characterId, nowEpochSec));
  }

  public static List<Phase3Gear.Worn> filterActiveWornVisuals(
      Database db, long owner, List<Phase3Gear.Worn> wornItems, long nowEpochSec)
      throws SQLException {
    try (Connection conn = db.open()) {
      return L015AppearanceValidator.filterActiveWornVisuals(conn, owner, wornItems, nowEpochSec);
    }
  }

  private static void prepareOwnerState(Connection conn, long owner, long nowEpochSec)
      throws SQLException {
    L015AppearanceCollectionStore.ensureSchema(conn);
    L015AppearanceCollectionStore.migrateFromLegacyIfEmpty(conn, owner, nowEpochSec);
    L015AppearanceCollectionStore.purgeExpired(conn, owner, nowEpochSec);
  }

  private static Optional<AppearanceSlot> resolveTargetSlot(
      Connection conn, long owner, Integer registerType, Integer slotIndex, long nowEpochSec)
      throws SQLException {
    if (registerType == null && slotIndex == null) {
      return L015AppearanceCollectionStore.findPreferredSlot(conn, owner, nowEpochSec);
    }
    if (registerType == null
        || slotIndex == null
        || !L015AppearanceCollectionStore.isValidRegisterType(registerType)
        || !L015AppearanceCollectionStore.isValidSlotIndex(slotIndex)) {
      return Optional.empty();
    }
    return L015AppearanceCollectionStore.findSlot(
        conn, owner, registerType, slotIndex, nowEpochSec);
  }

  private static int decodeSlotIndex(Phase9Wire.Request request, int fieldIndex) {
    if (request.fields().size() > fieldIndex
        && request.fields().get(fieldIndex) instanceof Integer idx) {
      return idx;
    }
    return 0;
  }

  private static ConsumedItem consumeUnexpiredTransformItem(
      Connection conn, long owner, int inventorySlot, long nowEpochSec) throws SQLException {
    String expireCol = hasColumn(conn, "character_inventory", "expire_time") ? "expire_time" : "''";
    String findSql = SQL_FIND_ITEM_PREFIX + expireCol + SQL_FIND_ITEM_SUFFIX;
    long rowId;
    String itemId;
    int stackCount;
    String expireRaw;
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setLong(1, owner);
      ps.setInt(2, inventorySlot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("No appearance item at slot " + inventorySlot);
        }
        rowId = rs.getLong(1);
        itemId = rs.getString(2);
        stackCount = rs.getInt(3);
        expireRaw = rs.getString(4);
      }
    }
    if (isItemExpired(expireRaw, nowEpochSec)) {
      throw new IllegalArgumentException("Expired appearance item at slot " + inventorySlot);
    }
    if (!isSupportedAppearanceItem(conn, itemId)) {
      throw new IllegalArgumentException("Item is not a supported appearance item: " + itemId);
    }
    String mutateSql = stackCount == 1 ? SQL_DELETE_LAST_ITEM : SQL_DECREMENT_ITEM;
    try (PreparedStatement ps = conn.prepareStatement(mutateSql)) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Concurrent appearance item mutation");
      }
    }
    return new ConsumedItem(rowId, itemId);
  }

  private static boolean isSupportedAppearanceItem(Connection conn, String itemId)
      throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (L015AppearanceCollectionStore.tableExists(conn, "ItemInfo")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_key")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_value")) {
      try (PreparedStatement ps = conn.prepareStatement(SQL_HAS_APPEARANCE_PARAM)) {
        ps.setString(1, itemId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    return itemId.contains("Transform");
  }

  private static boolean isItemExpired(String raw, long nowEpochSec) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    String trimmed = raw.trim();
    try {
      if (trimmed.chars().allMatch(Character::isDigit)) {
        return Long.parseLong(trimmed) <= nowEpochSec;
      }
      if (trimmed.endsWith("Z")) {
        return Instant.parse(trimmed).getEpochSecond() <= nowEpochSec;
      }
      LocalDateTime parsed = LocalDateTime.parse(trimmed.replace(' ', 'T'));
      return parsed.toEpochSecond(ZoneOffset.UTC) <= nowEpochSec;
    } catch (DateTimeParseException | NumberFormatException ex) {
      return true;
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    String sql = "PRAGMA table_info(" + table + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static DispatchResult rejectedRegisterSlot() {
    Packet reply = L015AppearanceSyncCodec.encodeRegisterSlotReply(1, 0, "", 0L);
    return new DispatchResult(false, 1, reply, null, null, false);
  }

  private static DispatchResult rejectedRegisterByUseItem() {
    Packet reply = L015AppearanceSyncCodec.encodeRegisterByUseItemReply(1, 0, "", 0L, 0L);
    return new DispatchResult(false, 1, reply, null, null, false);
  }

  private static DispatchResult rejectedUseItem() {
    Packet reply = L015AppearanceSyncCodec.encodeUseItemReply(1, 0, "");
    return new DispatchResult(false, 1, reply, null, null, false);
  }

  private static DispatchResult rejectedChangeAppearance(int targetSerial) {
    Packet reply =
        L015AppearanceSyncCodec.encodeChangeAppearanceReply(1, 0, false, targetSerial, "", 0L, 0L);
    return new DispatchResult(false, 1, reply, null, null, false);
  }
}
