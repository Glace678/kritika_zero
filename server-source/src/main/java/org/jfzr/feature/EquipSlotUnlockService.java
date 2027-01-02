/* 【模块职责】处理 0x5722 装备槽解锁：校验静态槽位表、外部成本配置并原子扣费写入权威解锁表。
 * 【上游入口与下游输出】由 P12InventoryTransformService 调用，写入 character_quest_equip_unlock 并返回 0xF35E 覆盖字段。
 * 【线程模型与不变量】所有资源扣减与解锁写入在单次 runAtomic 事务中完成；缺配置或越界一律 fail-closed 回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁硬编码价格或道具 ID；改动后运行 EquipSlotUnlockRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EquipSlotUnlockService {
  public static final String RESOURCE_DIR_PROP = "jfzr.resource.dir";
  public static final String RESOURCE_ROOT_CAMEL_PROP = "jfzr.resourceRoot";
  public static final String RESOURCE_ROOT_DOT_PROP = "jfzr.resource.root";
  public static final String RESOURCE_ROOT_ENV = "JFZR_RESOURCE_ROOT";
  public static final String COST_TABLE_FILE = "equip_slot_unlock_costs.tsv";

  private static final Logger log = LoggerFactory.getLogger(EquipSlotUnlockService.class);
  private static final String DIRECT_UNLOCK_SOURCE = "DIRECT_UNLOCK";
  private static final String SUB_PATH_PREFIX = "Common/Database";
  private static final String DEFAULT_RESOURCE_ROOT = "../Resource";
  private static final int MIN_UNLOCK_BODY_BYTES = 12;
  private static final String EXPIRE_FILTER_SQL =
      " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))";

  private static volatile CachedRules cachedRules;

  private EquipSlotUnlockService() {}

  private enum TableMode {
    ISOLATED_COMPAT,
    MISSING_FAIL_CLOSED,
    STOCK_AUTHORITATIVE
  }

  private record UnlockCostRule(
      String equipPart, int requiredLevel, String ticketItemId, int ticketCount, long goldCost) {}

  private record CachedRules(Path sourcePath, long lastModifiedMillis, Map<String, UnlockCostRule> rules) {}

  private record InventoryStack(long rowId, int tab, int slotIndex, int stackCount) {}

  private record UnlockTxResult(
      long goldSpent, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {}

  public static void handleUnlockEquipSlot(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    overrides.put("TabIndex", 0);
    overrides.put("SlotIndex", 0);
    if (stateDao == null || stateDao.database() == null) {
      overrides.put("Result", 1);
      return;
    }
    TableMode mode = detectTableMode(stateDao, clientSession);
    if (mode == TableMode.ISOLATED_COMPAT) {
      byte[] rawBody = packet == null ? null : packet.body();
      overrides.put("TabIndex", decodeTabIndex(rawBody));
      overrides.put("SlotIndex", decodeSlotIndex(rawBody));
      stateDao.incrementProgressionLevel(characterId, "unlocked_equip_slots", "UNLOCKED", 1);
      return;
    }
    if (mode == TableMode.MISSING_FAIL_CLOSED) {
      log.warn("[equip-unlock] Missing stock tables in live/partial DB for characterId={}", characterId);
      overrides.put("Result", 1);
      return;
    }
    byte[] body =
        packet == null
            ? null
            : EconomyEnvelope.body(
                clientSession, packet, MIN_UNLOCK_BODY_BYTES, MIN_UNLOCK_BODY_BYTES);
    if (body == null) {
      overrides.put("Result", 1);
      return;
    }
    int tabIndex = decodeTabIndex(body);
    int slotIndex = decodeSlotIndex(body);
    overrides.put("TabIndex", tabIndex);
    overrides.put("SlotIndex", slotIndex);
    if (!isAuthoritativeEntryAllowed(characterId, clientSession)
        || !isValidRequest(body, tabIndex, slotIndex, characterId)) {
      overrides.put("Result", 1);
      return;
    }
    EquipSlotUnlockSchema.ensureEquipSlotUnlockSchema(stateDao);
    executeAuthoritativeUnlock(stateDao, characterId, tabIndex, slotIndex, overrides);
  }

  private static boolean isAuthoritativeEntryAllowed(int characterId, Session clientSession) {
    return P12StockSaveBridge.isEnabled()
        && clientSession != null
        && clientSession.characterId() == characterId;
  }

  private static void executeAuthoritativeUnlock(
      P12WaveStateDao stateDao,
      int characterId,
      int tabIndex,
      int slotIndex,
      Map<String, Object> overrides) {
    Database database = stateDao.database();
    long nowMillis = System.currentTimeMillis();
    try {
      UnlockTxResult txResult =
          stateDao.runAtomic(
              true,
              connection ->
                  unlockInTransaction(
                      database, connection, characterId, tabIndex, slotIndex, nowMillis));
      overrides.put("Result", 0);
      if (txResult.goldSpent() > 0L) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      if (!txResult.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, txResult.syncedSlots());
      }
    } catch (BusinessRejectionException rejected) {
      log.debug(
          "[equip-unlock] Rejected characterId={} tab={} slot={}: {}",
          characterId,
          tabIndex,
          slotIndex,
          rejected.getMessage());
      overrides.put("Result", 1);
    }
  }

  private static UnlockTxResult unlockInTransaction(
      Database database,
      Connection connection,
      int characterId,
      int tabIndex,
      int slotIndex,
      long nowMillis)
      throws SQLException {
    String equipPart = resolveRequiredUnlockPart(connection, tabIndex, slotIndex);
    ensureNotAlreadyUnlocked(connection, characterId, equipPart);
    UnlockCostRule rule = requireExternalCostRule(database, equipPart);
    verifyCharacterLevel(connection, characterId, rule.requiredLevel());
    if (rule.goldCost() > 0L) {
      StockLedgerRows.adjustCharacterWallet(connection, characterId, -rule.goldCost(), 0L);
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots =
        rule.ticketCount() > 0
            ? deductUnlockTickets(connection, characterId, rule.ticketItemId(), rule.ticketCount())
            : List.of();
    insertAuthoritativeUnlock(connection, characterId, equipPart);
    insertUnlockAudit(connection, characterId, equipPart, tabIndex, slotIndex, rule, nowMillis);
    return new UnlockTxResult(rule.goldCost(), syncedSlots);
  }

  private static TableMode detectTableMode(P12WaveStateDao stateDao, Session clientSession) {
    boolean liveSession = clientSession != null && clientSession.channel() != null;
    try (Connection connection = stateDao.database().open()) {
      boolean hasSlotMap = TradeModels.tableExists(connection, "equipment_slot_map");
      boolean hasUnlock = TradeModels.tableExists(connection, "character_quest_equip_unlock");
      if (!hasSlotMap && !hasUnlock) {
        return liveSession ? TableMode.MISSING_FAIL_CLOSED : TableMode.ISOLATED_COMPAT;
      }
      if (!hasSlotMap || !hasUnlock) {
        return TableMode.MISSING_FAIL_CLOSED;
      }
      return TableMode.STOCK_AUTHORITATIVE;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect equipment unlock tables", failure);
    }
  }

  private static String resolveRequiredUnlockPart(
      Connection connection, int tabIndex, int slotIndex) throws SQLException {
    String sql =
        "SELECT enabled, required_unlock FROM equipment_slot_map "
            + "WHERE tab_index = ? AND slot_index = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, tabIndex);
      statement.setInt(2, slotIndex);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Equipment slot out of bounds: tab=" + tabIndex + ", slot=" + slotIndex);
        }
        if (rows.getInt(1) != 1) {
          throw new BusinessRejectionException(
              "Equipment slot is disabled: tab=" + tabIndex + ", slot=" + slotIndex);
        }
        String requiredUnlock = rows.getString(2);
        if (requiredUnlock == null || requiredUnlock.isBlank()) {
          throw new BusinessRejectionException("Equipment slot is already open by default");
        }
        return requiredUnlock.trim();
      }
    }
  }

  private static void ensureNotAlreadyUnlocked(
      Connection connection, int characterId, String equipPart) throws SQLException {
    String sql =
        "SELECT 1 FROM character_quest_equip_unlock "
            + "WHERE character_id = ? AND equip_part = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, equipPart);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException("Equipment slot already unlocked: " + equipPart);
        }
      }
    }
  }

  private static void verifyCharacterLevel(
      Connection connection, int characterId, int requiredLevel) throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Missing game_character table");
    }
    String activeFilter =
        hasGameCharacterDeleteAt(connection) ? " AND COALESCE(delete_at, '') = ''" : "";
    String sql = "SELECT level FROM game_character WHERE id = ?" + activeFilter + " LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown or deleted character: " + characterId);
        }
        int level = rows.getInt(1);
        if (level < requiredLevel) {
          throw new BusinessRejectionException(
              "Character level " + level + " below required " + requiredLevel);
        }
      }
    }
  }

  private static boolean hasGameCharacterDeleteAt(Connection connection) throws SQLException {
    try (PreparedStatement statement =
            connection.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        if ("delete_at".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<P12StockSaveBridge.InventorySlotSync> deductUnlockTickets(
      Connection connection, int characterId, String itemId, int requiredCount)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("Missing character_inventory table");
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    boolean hasExpire = StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time");
    List<InventoryStack> stacks =
        loadTicketStacks(connection, characterId, itemId, hasTab, hasExpire);
    Set<P12StockSaveBridge.InventorySlotSync> syncedSlots = new LinkedHashSet<>();
    int remaining = requiredCount;
    for (InventoryStack stack : stacks) {
      int take = Math.min(remaining, stack.stackCount());
      applyTicketStackDeduction(connection, characterId, stack, take, hasExpire);
      syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
      if (remaining == 0) {
        return List.copyOf(syncedSlots);
      }
    }
    throw new BusinessRejectionException("Insufficient unlock ticket items: " + itemId);
  }

  private static List<InventoryStack> loadTicketStacks(
      Connection connection, int characterId, String itemId, boolean hasTab, boolean hasExpire)
      throws SQLException {
    String tabExpr = hasTab ? "tab" : "0";
    String expireFilter = hasExpire ? EXPIRE_FILTER_SQL : "";
    String sql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND stack_count > 0 "
            + "AND slot_index >= 0"
            + expireFilter
            + " ORDER BY id ASC";
    List<InventoryStack> stacks = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          stacks.add(
              new InventoryStack(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return stacks;
  }

  private static void applyTicketStackDeduction(
      Connection connection, int characterId, InventoryStack stack, int take, boolean hasExpire)
      throws SQLException {
    String expireFilter = hasExpire ? EXPIRE_FILTER_SQL : "";
    if (take < stack.stackCount()) {
      String updateSql =
          "UPDATE character_inventory SET stack_count = stack_count - ? "
              + "WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 "
              + "AND stack_count >= ?"
              + expireFilter;
      try (PreparedStatement update = connection.prepareStatement(updateSql)) {
        update.setInt(1, take);
        update.setLong(2, stack.rowId());
        update.setInt(3, characterId);
        update.setInt(4, take);
        if (update.executeUpdate() != 1) {
          throw new BusinessRejectionException("Concurrent ticket stack update: " + stack.rowId());
        }
      }
      return;
    }
    String deleteSql =
        "DELETE FROM character_inventory "
            + "WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 "
            + "AND stack_count = ?"
            + expireFilter;
    try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
      delete.setLong(1, stack.rowId());
      delete.setInt(2, characterId);
      delete.setInt(3, stack.stackCount());
      if (delete.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent ticket stack delete: " + stack.rowId());
      }
    }
  }

  private static void insertAuthoritativeUnlock(
      Connection connection, int characterId, String equipPart) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO character_quest_equip_unlock"
            + "(character_id, equip_part, source_quest) VALUES (?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, equipPart);
      statement.setString(3, DIRECT_UNLOCK_SOURCE);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Concurrent duplicate equipment slot unlock: " + equipPart);
      }
    }
  }

  private static void insertUnlockAudit(
      Connection connection,
      int characterId,
      String equipPart,
      int tabIndex,
      int slotIndex,
      UnlockCostRule rule,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO p12_equip_slot_unlock_audit "
            + "(character_id, equip_part, tab_index, slot_index, gold_cost, item_id, item_count, unlocked_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, equipPart);
      statement.setInt(3, tabIndex);
      statement.setInt(4, slotIndex);
      statement.setLong(5, rule.goldCost());
      statement.setString(6, rule.ticketItemId());
      statement.setInt(7, rule.ticketCount());
      statement.setLong(8, nowMillis);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist unlock audit row");
      }
    }
  }

  private static UnlockCostRule requireExternalCostRule(Database database, String equipPart) {
    Map<String, UnlockCostRule> rules = loadExternalCostRules(database);
    UnlockCostRule rule = rules.get(equipPart);
    if (rule == null) {
      String envState = firstNonBlank(System.getenv(RESOURCE_ROOT_ENV)) == null ? "<unset>" : "<set>";
      log.warn(
          "[equip-unlock] Fail-closed: missing external unlock cost rule for equipPart={} "
              + "(jfzr.resource.dir={}, jfzr.resourceRoot={}, jfzr.resource.root={}, env={})",
          equipPart,
          System.getProperty(RESOURCE_DIR_PROP, "<unset>"),
          System.getProperty(RESOURCE_ROOT_CAMEL_PROP, "<unset>"),
          System.getProperty(RESOURCE_ROOT_DOT_PROP, "<unset>"),
          envState);
      throw new BusinessRejectionException("Missing external unlock cost rule: " + equipPart);
    }
    return rule;
  }

  private static Map<String, UnlockCostRule> loadExternalCostRules(Database database) {
    Path configPath = resolveCostConfigPath(database);
    if (configPath == null) {
      return Map.of();
    }
    long lastModified;
    try {
      lastModified = Files.getLastModifiedTime(configPath).toMillis();
    } catch (IOException failure) {
      log.warn("[equip-unlock] Could not stat external cost config {}: {}", configPath, failure.getMessage());
      return Map.of();
    }
    CachedRules snapshot = cachedRules;
    if (snapshot != null
        && snapshot.sourcePath().equals(configPath)
        && snapshot.lastModifiedMillis() == lastModified) {
      return snapshot.rules();
    }
    Map<String, UnlockCostRule> parsed = parseCostConfig(configPath);
    if (parsed == null) {
      return Map.of();
    }
    cachedRules = new CachedRules(configPath, lastModified, parsed);
    return parsed;
  }

  private static Path resolveCostConfigPath(Database database) {
    try {
      String explicit =
          firstNonBlank(
              System.getProperty(RESOURCE_DIR_PROP),
              System.getProperty(RESOURCE_ROOT_CAMEL_PROP),
              System.getProperty(RESOURCE_ROOT_DOT_PROP),
              System.getenv(RESOURCE_ROOT_ENV));
      if (explicit != null) {
        return resolveInRoot(Path.of(explicit));
      }
      if (database != null && database.file() != null && database.file().getParent() != null) {
        Path derived = resolveInRoot(database.file().getParent().resolve("../../Resource"));
        if (derived != null) {
          return derived;
        }
      }
      return resolveInRoot(Path.of(DEFAULT_RESOURCE_ROOT));
    } catch (InvalidPathException failure) {
      log.warn("[equip-unlock] Invalid resource root path: {}", failure.getMessage());
      return null;
    }
  }

  private static Path resolveInRoot(Path root) {
    if (root == null) {
      return null;
    }
    Path normalizedRoot = root.toAbsolutePath().normalize();
    if (!Files.isDirectory(normalizedRoot)) {
      return null;
    }
    Path direct = normalizedRoot.resolve(COST_TABLE_FILE).normalize();
    if (isSafeRegularFile(normalizedRoot, direct)) {
      return direct;
    }
    Path nested = normalizedRoot.resolve(SUB_PATH_PREFIX).resolve(COST_TABLE_FILE).normalize();
    return isSafeRegularFile(normalizedRoot, nested) ? nested : null;
  }

  private static boolean isSafeRegularFile(Path normalizedRoot, Path candidate) {
    return candidate.startsWith(normalizedRoot)
        && !Files.isSymbolicLink(candidate)
        && Files.isRegularFile(candidate);
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return null;
  }

  private static Map<String, UnlockCostRule> parseCostConfig(Path configPath) {
    List<String> lines;
    try {
      lines = Files.readAllLines(configPath, StandardCharsets.UTF_8);
    } catch (IOException failure) {
      log.warn("[equip-unlock] Failed reading external cost config {}: {}", configPath, failure.getMessage());
      return null;
    }
    Map<String, UnlockCostRule> rules = new HashMap<>();
    for (int index = 0; index < lines.size(); index++) {
      String raw = lines.get(index).trim();
      if (raw.isEmpty() || raw.startsWith("#")) {
        continue;
      }
      if (!parseCostLine(raw, rules, configPath, index + 1)) {
        return null;
      }
    }
    return Map.copyOf(rules);
  }

  private static boolean parseCostLine(
      String line, Map<String, UnlockCostRule> rules, Path configPath, int lineNo) {
    String[] cols = line.split("\t", -1);
    if (cols.length != 5) {
      log.warn("[equip-unlock] Malformed cost rule at {}:{} (expected 5 tab columns)", configPath, lineNo);
      return false;
    }
    String equipPart = cols[0].trim();
    if ("required_unlock".equalsIgnoreCase(equipPart)) {
      return true;
    }
    UnlockCostRule rule = buildCostRule(equipPart, cols);
    if (rule == null || rules.putIfAbsent(equipPart, rule) != null) {
      log.warn("[equip-unlock] Invalid or duplicate cost rule at {}:{}", configPath, lineNo);
      return false;
    }
    return true;
  }

  private static UnlockCostRule buildCostRule(String equipPart, String[] cols) {
    if (equipPart.isEmpty()) {
      return null;
    }
    int requiredLevel;
    int ticketCount;
    long goldCost;
    try {
      requiredLevel = Integer.parseInt(cols[1].trim());
      ticketCount = Integer.parseInt(cols[3].trim());
      goldCost = Long.parseLong(cols[4].trim());
    } catch (NumberFormatException invalidNumber) {
      return null;
    }
    String ticketItemId = cols[2].trim();
    if (requiredLevel < 0 || ticketCount < 0 || goldCost < 0L || goldCost > Integer.MAX_VALUE) {
      return null;
    }
    if (ticketCount > 0 && ticketItemId.isEmpty()) {
      return null;
    }
    if (ticketCount == 0 && !ticketItemId.isEmpty()) {
      return null;
    }
    return new UnlockCostRule(equipPart, requiredLevel, ticketItemId, ticketCount, goldCost);
  }

  private static boolean isValidRequest(byte[] body, int tabIndex, int slotIndex, int characterId) {
    return body != null
        && body.length == MIN_UNLOCK_BODY_BYTES
        && tabIndex >= 0
        && slotIndex >= 0
        && characterId > 0;
  }

  private static int decodeTabIndex(byte[] body) {
    if (body == null) {
      return 0;
    }
    if (body.length >= 10) {
      return P12WireDecoders.readIntAt(body, 6);
    }
    if (body.length >= 4) {
      return P12WireDecoders.readIntAt(body, 0);
    }
    return 0;
  }

  private static int decodeSlotIndex(byte[] body) {
    if (body == null || body.length < MIN_UNLOCK_BODY_BYTES) {
      return 0;
    }
    return (short) ((body[10] & 0xFF) | ((body[11] & 0xFF) << 8));
  }
}
