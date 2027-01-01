// 【模块职责】处理城镇便利服务：角色改名(0x9479->0x36FF)与装备刻名(0xF0A6->0x12A8)校验、扣卡与原子持久化。
// 【上游入口与下游输出】P12InventoryTransformService 委托调用；更新 game_character、社交/榜单冗余名及 p12_equipment_given_name，并供 CharacterAppearanceService 只读查询。
// 【线程模型与不变量】建表先独立提交再进入单写者 runAtomic(true) 事务；严禁无卡改名、禁止修改邮件与审计日志、畸形包 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 P12AllWavesRegression、P12DeepeningRegression、CharacterAppearanceRegression 与 TownRenameAndEquipGivenNameRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * Town convenience domain service for character rename ({@code 0x9479 -> 0x36FF}) and equipment
 * given-name engraving ({@code 0xF0A6 -> 0x12A8}).
 */
final class P12TownRenameGivenNameService {
  public static final String RENAME_TICKET_BIND = "CN_Ticket_Rename_Character_01_Bind";
  public static final String RENAME_TICKET_UNBIND = "CN_Ticket_Rename_Character_01";
  public static final String EQUIP_GIVEN_NAME_TABLE = "p12_equipment_given_name";

  private static final int MIN_CHAR_NAME_LEN = 2;
  private static final int MAX_CHAR_NAME_LEN = 16;
  private static final int MIN_GIVEN_NAME_LEN = 1;
  private static final int MAX_GIVEN_NAME_LEN = 16;
  private static final int RENAME_WSTRING_OFFSET = 6;

  private static final int ERR_GENERAL = 1;
  private static final int ERR_INVALID_NAME = 2;
  private static final int ERR_DUPLICATE_NAME = 3;
  private static final int ERR_NO_TICKET = 4;
  private static final int ERR_PENDING_TRADE = 5;
  private static final int ERR_SAME_NPC_NAME = 6;
  private static final int ERR_COST_UNVERIFIED = 7;

  private static final String EQUIP_GIVEN_NAME_DELETE_TRIGGER =
      "trg_character_inventory_delete_given_name";

  private static final Set<String> BAD_WORDS =
      Set.of("gm", "admin", "administrator", "system", "官方", "客服", "管理员", "系统");

  private static final int SQLITE_CONSTRAINT_UNIQUE_CODE = 2067;

  private static final String CREATE_EQUIP_GIVEN_NAME_SQL =
      "CREATE TABLE IF NOT EXISTS p12_equipment_given_name ("
          + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, item_serial))";

  private static final Map<Database, Boolean> GIVEN_NAME_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record EquipGivenNameRequest(int serial, String givenName) {}

  private P12TownRenameGivenNameService() {}

  public static void handleCharacterRename(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (packet == null || packet.bodyLength() == 0) {
      overrides.put("Result", ERR_GENERAL);
      overrides.put("AlterationName", "");
      return;
    }
    String requestedName = P12WireDecoders.tryReadWideStringAt(packet.body(), RENAME_WSTRING_OFFSET);
    if (requestedName.isEmpty()) {
      overrides.put("Result", ERR_GENERAL);
      overrides.put("AlterationName", "");
      return;
    }
    overrides.put("AlterationName", requestedName);
    if (!isValidName(requestedName, MIN_CHAR_NAME_LEN, MAX_CHAR_NAME_LEN)) {
      overrides.put("Result", ERR_INVALID_NAME);
      return;
    }
    if (stateDao == null || characterId <= 0) {
      overrides.put("Result", ERR_GENERAL);
      return;
    }
    try {
      InventorySlotSync syncedSlot =
          stateDao.runAtomic(true, conn -> executeRenameTx(conn, characterId, requestedName));
      overrides.put("Result", 0);
      if (syncedSlot != null) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, List.of(syncedSlot));
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", mapRejectionCode(rejected.getMessage()));
    } catch (RuntimeException failure) {
      if (isDuplicateCharacterNameConstraint(failure)) {
        overrides.put("Result", ERR_DUPLICATE_NAME);
        return;
      }
      throw failure;
    }
  }

  public static void handleChangeEquipGivenName(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    EquipGivenNameRequest req = decodeEquipGivenNameRequest(packet);
    if (req == null) {
      rejectEquipGivenName(overrides, ERR_GENERAL);
      return;
    }
    if (!isValidName(req.givenName(), MIN_GIVEN_NAME_LEN, MAX_GIVEN_NAME_LEN)
        || stateDao == null
        || characterId <= 0) {
      rejectEquipGivenName(overrides, ERR_INVALID_NAME);
      return;
    }
    P12EquipGivenNamePolicy.CostRule costRule =
        P12EquipGivenNamePolicy.resolveVerifiedCost(stateDao, characterId, req.serial());
    if (costRule == null) {
      rejectEquipGivenName(overrides, ERR_COST_UNVERIFIED);
      return;
    }
    ensureEquipGivenNameSchema(stateDao);
    long nowMillis = System.currentTimeMillis();
    try {
      P12EquipGivenNamePolicy.DeductionSync sync =
          stateDao.runAtomic(
              true,
              conn ->
                  executeEquipGivenNameTx(
                      conn, characterId, req.serial(), req.givenName(), costRule, nowMillis));
      overrides.put("Result", 0);
      overrides.put("Serial", req.serial());
      overrides.put("GivenName", req.givenName());
      if (!sync.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, sync.syncedSlots());
      }
      if (sync.goldSynced()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      rejectEquipGivenName(overrides, ERR_GENERAL);
    }
  }

  /** Read-only batch loader for persisted equipment given names keyed by item serial. */
  public static Map<Long, String> loadEquipGivenNames(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0
        || !TradeModels.tableExists(connection, EQUIP_GIVEN_NAME_TABLE)) {
      return Map.of();
    }
    Map<Long, String> result = new HashMap<>();
    String sql =
        "SELECT item_serial, given_name FROM p12_equipment_given_name WHERE character_id = ?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          result.put(rows.getLong(1), rows.getString(2));
        }
      }
    }
    return Map.copyOf(result);
  }

  public static void ensureEquipGivenNameSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(GIVEN_NAME_SCHEMA_READY.get(db))) {
      return;
    }
    boolean fullyReady =
        stateDao.runAtomic(
            true,
            conn -> {
              try (Statement st = conn.createStatement()) {
                st.execute(CREATE_EQUIP_GIVEN_NAME_SQL);
              }
              return ensureInventoryDeleteTrigger(conn)
                  && InventoryActionDao.allActiveEscrowTablesExist(conn);
            });
    if (fullyReady) {
      GIVEN_NAME_SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  private static boolean ensureInventoryDeleteTrigger(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.tableExists(conn, EQUIP_GIVEN_NAME_TABLE)
        || !TradeModels.columnExists(conn, "character_inventory", "item_serial")) {
      return false;
    }
    boolean hasSerialHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String serialExpr =
        hasSerialHi
            ? "((OLD.item_serial & 4294967295) | (COALESCE(OLD.item_serial_hi, 0) << 32))"
            : "(OLD.item_serial & 4294967295)";
    String escrowExcludes =
        InventoryActionDao.buildActiveEscrowExcludeSql(conn, "OLD.character_id", serialExpr);
    String triggerSql =
        "CREATE TRIGGER "
            + EQUIP_GIVEN_NAME_DELETE_TRIGGER
            + " AFTER DELETE ON character_inventory BEGIN "
            + "DELETE FROM p12_equipment_given_name "
            + "WHERE character_id = OLD.character_id AND item_serial = "
            + serialExpr
            + escrowExcludes
            + "; END";
    String existingSql = loadTriggerSql(conn, EQUIP_GIVEN_NAME_DELETE_TRIGGER);
    if (triggerSql.equals(existingSql)) {
      return true;
    }
    try (Statement st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS " + EQUIP_GIVEN_NAME_DELETE_TRIGGER);
      st.execute(triggerSql);
    }
    return true;
  }

  private static String loadTriggerSql(Connection conn, String triggerName) throws SQLException {
    String sql = "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, triggerName);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static InventorySlotSync executeRenameTx(
      Connection conn, int characterId, String newName) throws SQLException {
    String oldName = requireActiveCharacterName(conn, characterId);
    if (newName.equals(oldName)) {
      throw new BusinessRejectionException("SAME_NAME");
    }
    if (hasPendingTrade(conn, characterId, oldName)) {
      throw new BusinessRejectionException("PENDING_TRADE");
    }
    if (matchesNpcName(conn, newName)) {
      throw new BusinessRejectionException("SAME_NPC_NAME");
    }
    if (existsQuery(
        conn,
        "SELECT 1 FROM game_character WHERE name = ? AND delete_at IS NULL AND id <> ? LIMIT 1",
        newName,
        characterId)) {
      throw new BusinessRejectionException("EXIST_PLAYER_NAME");
    }
    InventorySlotSync syncedSlot = consumeRenameTicket(conn, characterId);
    updateCharacterName(conn, characterId, newName);
    syncNameReferencedTables(conn, characterId, oldName, newName, System.currentTimeMillis());
    return syncedSlot;
  }

  private static String requireActiveCharacterName(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      throw new BusinessRejectionException("CHARACTER_NOT_FOUND");
    }
    String sql = "SELECT name FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("CHARACTER_NOT_FOUND");
        }
        String name = rows.getString(1);
        return name == null ? "" : name;
      }
    }
  }

  private static boolean hasPendingTrade(Connection conn, int characterId, String oldName)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return false;
    }
    return existsQuery(
        conn,
        "SELECT 1 FROM trade_sessions WHERE status = 'PENDING' "
            + "AND (initiator_id = ? OR partner_id = ? OR target_name = ?) LIMIT 1",
        characterId,
        characterId,
        oldName);
  }

  private static boolean matchesNpcName(Connection conn, String candidate) throws SQLException {
    if (!TradeModels.tableExists(conn, "FixedNpcInfo")
        || !TradeModels.columnExists(conn, "FixedNpcInfo", "Name_cn")) {
      return false;
    }
    return existsQuery(conn, "SELECT 1 FROM FixedNpcInfo WHERE Name_cn = ? LIMIT 1", candidate);
  }

  private static InventorySlotSync consumeRenameTicket(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      throw new BusinessRejectionException("NO_RENAME_TICKET");
    }
    boolean hasTab = TradeModels.columnExists(conn, "character_inventory", "tab");
    String selectSql =
        "SELECT id, stack_count, "
            + (hasTab ? "tab" : "0")
            + ", slot_index FROM character_inventory "
            + "WHERE character_id = ? AND equipped = 0 AND stack_count >= 1 "
            + "AND item_id IN (?, ?) "
            + "ORDER BY CASE WHEN item_id = ? THEN 0 ELSE 1 END, id ASC LIMIT 1";
    long rowId;
    int stackCount;
    int tab;
    int slotIndex;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, RENAME_TICKET_BIND);
      ps.setString(3, RENAME_TICKET_UNBIND);
      ps.setString(4, RENAME_TICKET_BIND);
      try (ResultSet rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("NO_RENAME_TICKET");
        }
        rowId = rows.getLong(1);
        stackCount = rows.getInt(2);
        tab = rows.getInt(3);
        slotIndex = rows.getInt(4);
      }
    }
    int updated =
        stackCount == 1
            ? execUpdate(
                conn,
                "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = 1",
                rowId,
                characterId)
            : execUpdate(
                conn,
                "UPDATE character_inventory SET stack_count = stack_count - 1 "
                    + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?",
                rowId,
                characterId,
                stackCount);
    if (updated != 1) {
      throw new BusinessRejectionException("TICKET_CONFLICT");
    }
    return new InventorySlotSync(tab, slotIndex, 0);
  }

  private static void updateCharacterName(Connection conn, int characterId, String newName)
      throws SQLException {
    int updated;
    try {
      updated =
          TradeModels.columnExists(conn, "game_character", "updated_at")
              ? execUpdate(
                  conn,
                  "UPDATE game_character SET name = ?, updated_at = ? WHERE id = ? AND delete_at IS NULL",
                  newName,
                  LocalDateTime.now().toString(),
                  characterId)
              : execUpdate(
                  conn,
                  "UPDATE game_character SET name = ? WHERE id = ? AND delete_at IS NULL",
                  newName,
                  characterId);
    } catch (SQLException sqlEx) {
      if (isDuplicateCharacterNameConstraint(sqlEx)) {
        throw new BusinessRejectionException("EXIST_PLAYER_NAME");
      }
      throw sqlEx;
    }
    if (updated != 1) {
      throw new BusinessRejectionException("CHARACTER_NOT_FOUND");
    }
  }

  private static boolean isDuplicateCharacterNameConstraint(Throwable failure) {
    Throwable cur = failure;
    for (int depth = 0; cur != null && depth < 16; depth++) {
      if (cur instanceof SQLException sqlEx && matchesUniqueNameConstraint(sqlEx)) {
        return true;
      }
      Throwable next = cur.getCause();
      if (next == cur) {
        break;
      }
      cur = next;
    }
    return false;
  }

  private static boolean matchesUniqueNameConstraint(SQLException sqlEx) {
    if (sqlEx.getErrorCode() == SQLITE_CONSTRAINT_UNIQUE_CODE) {
      return true;
    }
    String message = sqlEx.getMessage();
    if (message == null) {
      return false;
    }
    return message.contains("SQLITE_CONSTRAINT_UNIQUE")
        || message.contains("idx_character_active_name")
        || message.contains("UNIQUE constraint failed: game_character.name");
  }

  private static void syncNameReferencedTables(
      Connection conn, int characterId, String oldName, String newName, long nowMillis)
      throws SQLException {
    P12CharacterRenameTableSync.syncAll(conn, characterId, oldName, newName, nowMillis);
  }

  private static P12EquipGivenNamePolicy.DeductionSync executeEquipGivenNameTx(
      Connection conn,
      int characterId,
      int serial,
      String givenName,
      P12EquipGivenNamePolicy.CostRule costRule,
      long nowMillis)
      throws SQLException {
    P12EquipGivenNamePolicy.TargetEquipment target =
        P12EquipGivenNamePolicy.validateAndLoadTarget(conn, characterId, serial);
    P12EquipGivenNamePolicy.DeductionSync sync =
        P12EquipGivenNamePolicy.deductCostInTx(conn, characterId, target.rowId(), costRule);
    execUpdate(
        conn,
        "INSERT INTO p12_equipment_given_name (character_id, item_serial, given_name, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, item_serial) DO UPDATE SET "
            + "given_name = excluded.given_name, updated_at = excluded.updated_at",
        characterId,
        target.fullSerial(),
        givenName,
        nowMillis);
    return sync;
  }

  private static EquipGivenNameRequest decodeEquipGivenNameRequest(Packet packet) {
    if (packet == null || packet.bodyLength() < 8) {
      return null;
    }
    byte[] body = packet.body();
    int serial = P12WireDecoders.readIntAt(body, 0);
    if (serial <= 0) {
      return null;
    }
    int endOffset = P12WireDecoders.nextWideStringOffset(body, 4);
    if (endOffset != body.length || body[endOffset - 2] != 0 || body[endOffset - 1] != 0) {
      return null;
    }
    String givenName = P12WireDecoders.tryReadWideStringAt(body, 4);
    return givenName.isEmpty() ? null : new EquipGivenNameRequest(serial, givenName);
  }

  private static void rejectEquipGivenName(Map<String, Object> overrides, int code) {
    overrides.put("Result", code);
    overrides.put("Serial", 0);
    overrides.put("GivenName", "");
  }

  private static boolean isValidName(String name, int minLen, int maxLen) {
    if (name == null || name.length() < minLen || name.length() > maxLen) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      if (!isAllowedNameChar(name.charAt(i))) {
        return false;
      }
    }
    String lower = name.toLowerCase(Locale.ROOT);
    for (String bad : BAD_WORDS) {
      if (lower.contains(bad)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isAllowedNameChar(char ch) {
    boolean digit = ch >= '0' && ch <= '9';
    boolean latin = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    boolean cjk = ch >= '\u4E00' && ch <= '\u9FFF';
    return digit || latin || cjk;
  }

  private static int mapRejectionCode(String reason) {
    if ("EXIST_PLAYER_NAME".equals(reason)) {
      return ERR_DUPLICATE_NAME;
    }
    if ("NO_RENAME_TICKET".equals(reason)) {
      return ERR_NO_TICKET;
    }
    if ("PENDING_TRADE".equals(reason)) {
      return ERR_PENDING_TRADE;
    }
    if ("SAME_NPC_NAME".equals(reason)) {
      return ERR_SAME_NPC_NAME;
    }
    return "SAME_NAME".equals(reason) ? ERR_INVALID_NAME : ERR_GENERAL;
  }

  private static boolean existsQuery(Connection conn, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindArgs(ps, args);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindArgs(ps, args);
      return ps.executeUpdate();
    }
  }

  private static void bindArgs(PreparedStatement ps, Object... args) throws SQLException {
    for (int i = 0; i < args.length; i++) {
      ps.setObject(i + 1, args[i]);
    }
  }
}
