/* 【模块职责】处理 0x5D04 迷你老虎机、0x9869 开启答题箱与 0x6DC1 提交答题的外部 SDB 驱动闭环。
 * 【上游入口与下游输出】P12InventoryTransformService 委托调用；原子扣减/发放 character_inventory 并持久化 p12_quiz_session。
 * 【线程模型与不变量】缺外部 XML 或未命中规则一律 fail-closed 不扣道具；所有道具与会话变更在单次 runAtomic 内完成。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁内置虚构题库或奖励；改动后运行 P12MinigameLoopRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class P12TownQuizSlotService {
  public static final String RESOURCE_DIR_PROP = "jfzr.resource.dir";
  public static final String QUIZ_SESSION_TTL_PROP = "jfzr.quiz.sessionTtlMs";
  private static final long DEFAULT_QUIZ_SESSION_TTL_MS = 600_000L;
  private static final Logger log = LoggerFactory.getLogger(P12TownQuizSlotService.class);
  private static final String SUB_PATH_PREFIX = "Common/Database";
  private static final long MAX_XML_BYTES = 4L * 1024L * 1024L;
  private static final String QUIZ_SESSION_DDL =
      "CREATE TABLE IF NOT EXISTS p12_quiz_session ("
          + "character_id INTEGER PRIMARY KEY,"
          + "box_item_id TEXT NOT NULL,"
          + "reward_table_id TEXT NOT NULL DEFAULT '',"
          + "quiz_id TEXT NOT NULL,"
          + "status TEXT NOT NULL,"
          + "updated_at INTEGER NOT NULL)";

  private static final Set<Database> ENSURED_DBS = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<String> WARNED_MISSING_XML = ConcurrentHashMap.newKeySet();
  private static final AtomicReference<CachedFile<Map<String, SlotGameRule>>> SLOT_CACHE = new AtomicReference<>();
  private static final AtomicReference<CachedFile<Map<String, String>>> QUIZ_INFO_CACHE = new AtomicReference<>();
  private static final AtomicReference<CachedFile<Map<String, RewardEntry>>> QUIZ_REWARD_CACHE = new AtomicReference<>();
  private static final AtomicReference<CachedFile<Map<String, QuizTableRule>>> QUIZ_TABLE_CACHE = new AtomicReference<>();
  private static final AtomicReference<CachedFile<Map<String, LevelRange>>> QUIZ_LEVEL_CACHE = new AtomicReference<>();

  private P12TownQuizSlotService() {}

  private record CachedFile<T>(Path path, long mtime, long size, T data) {}
  private record SlotRequest(int tab, int slot) {}
  private record AnswerRequest(String quizId, String answer) {}
  private record InvSlotRow(long rowId, String itemId, int stackCount, int tab, int slot) {}
  private record RewardEntry(
      String itemId, int count, int weight, String grade, int tab, boolean jackpot, long gold) {}
  private record SlotGameRule(String itemId, int consumeCount, List<RewardEntry> rewards, long totalWeight) {}
  private record QuizTableRule(String boxItemId, String tableId, String rewardTableId, String levelTableId, List<String> quizIds) {}
  private record LevelRange(int minLevel, int maxLevel) {}
  private record QuizSessionRow(
      String boxItemId, String rewardTableId, String quizId, String status, long updatedAt) {}
  private record QuizCatalog(
      Map<String, QuizTableRule> tables,
      Map<String, String> answers,
      Map<String, RewardEntry> rewards,
      Map<String, LevelRange> levels) {}
  private record SlotOutcome(List<InventorySlotSync> syncedSlots, boolean goldGranted) {}
  private record QuizOutcome(
      String quizId, boolean jackpot, List<InventorySlotSync> syncedSlots, boolean goldGranted) {}

  static void handlePlayMiniSlotGame(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    setSlotFailure(overrides);
    if (!isStockAuthoritative(stateDao, characterId, clientSession)) {
      return;
    }
    SlotRequest request = decodeSlotRequest(packet == null ? null : packet.body());
    Map<String, SlotGameRule> rules = loadCachedXml("MiniSlotGameInfo.xml", P12TownQuizSlotService::parseSlotRules, SLOT_CACHE);
    if (request == null || rules == null || rules.isEmpty()) {
      return;
    }
    try {
      SlotOutcome outcome =
          stateDao.runAtomic(true, conn -> playSlotInTx(conn, characterId, request, rules));
      overrides.put("ValidateResult", 0);
      overrides.put("Result", 0);
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, outcome.syncedSlots());
      if (outcome.goldGranted()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      log.debug("[mini-slot] Rejected char={}: {}", characterId, rejected.getMessage());
      setSlotFailure(overrides);
    }
  }

  static void handleOpenQuizBox(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    setQuizFailure(overrides);
    if (!isStockAuthoritative(stateDao, characterId, clientSession)) {
      return;
    }
    SlotRequest request = decodeSlotRequest(packet == null ? null : packet.body());
    QuizCatalog catalog = loadQuizCatalog();
    if (request == null || catalog == null) {
      return;
    }
    ensureQuizSessionSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      QuizOutcome out = stateDao.runAtomic(true, conn -> openQuizBoxInTx(conn, characterId, request, catalog, now));
      applyQuizSuccess(overrides, out);
    } catch (BusinessRejectionException rejected) {
      log.debug("[quiz-box] Open rejected char={}: {}", characterId, rejected.getMessage());
      setQuizFailure(overrides);
    }
  }

  static void handleAnswerQuiz(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    setQuizFailure(overrides);
    if (!isStockAuthoritative(stateDao, characterId, clientSession)) {
      return;
    }
    AnswerRequest request = decodeAnswerRequest(packet == null ? null : packet.body());
    QuizCatalog catalog = loadQuizCatalog();
    if (request == null || catalog == null) {
      return;
    }
    ensureQuizSessionSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      QuizOutcome out = stateDao.runAtomic(true, conn -> answerQuizInTx(conn, characterId, request, catalog, now));
      if (out == null) {
        setQuizFailure(overrides);
        return;
      }
      applyQuizSuccess(overrides, out);
    } catch (BusinessRejectionException rejected) {
      log.debug("[quiz-box] Answer rejected char={}: {}", characterId, rejected.getMessage());
      setQuizFailure(overrides);
    }
  }

  private static void applyQuizSuccess(Map<String, Object> overrides, QuizOutcome out) {
    overrides.put("Result", 0);
    overrides.put("QuizId", out.quizId());
    overrides.put("IsJackpot", out.jackpot());
    if (!out.syncedSlots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, out.syncedSlots());
    }
    if (out.goldGranted()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  private static boolean isStockAuthoritative(P12WaveStateDao stateDao, int characterId, Session clientSession) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return false;
    }
    try (Connection conn = stateDao.database().open()) {
      return TradeModels.tableExists(conn, "game_character")
          && TradeModels.tableExists(conn, "character_inventory");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect minigame stock tables", failure);
    }
  }

  private static SlotOutcome playSlotInTx(
      Connection conn, int characterId, SlotRequest request, Map<String, SlotGameRule> rules) throws SQLException {
    readCharacterLevel(conn, characterId);
    InvSlotRow slotRow = loadInventorySlot(conn, characterId, request);
    SlotGameRule rule = rules.get(slotRow.itemId());
    if (rule == null || slotRow.stackCount() < rule.consumeCount()) {
      throw new BusinessRejectionException("No matching mini slot rule or insufficient tokens");
    }
    deductInventoryStack(conn, characterId, slotRow, rule.consumeCount());
    RewardEntry reward = pickWeightedReward(rule);
    List<InventorySlotSync> synced = new ArrayList<>();
    synced.add(new InventorySlotSync(slotRow.tab(), slotRow.slot(), 0));
    boolean goldGranted = grantRewardInTx(conn, characterId, reward, synced);
    return new SlotOutcome(List.copyOf(synced), goldGranted);
  }

  private static QuizOutcome openQuizBoxInTx(
      Connection conn, int characterId, SlotRequest request, QuizCatalog catalog, long now) throws SQLException {
    int level = readCharacterLevel(conn, characterId);
    QuizSessionRow existing = loadQuizSession(conn, characterId);
    if (existing != null
        && "OPEN".equals(existing.status())
        && !existing.quizId().isEmpty()
        && !isQuizSessionExpired(existing, now)) {
      return new QuizOutcome(existing.quizId(), false, List.of(), false);
    }
    InvSlotRow slotRow = loadInventorySlot(conn, characterId, request);
    QuizTableRule table = catalog.tables().get(slotRow.itemId());
    if (table == null || table.quizIds().isEmpty()) {
      throw new BusinessRejectionException("No matching quiz box table: " + slotRow.itemId());
    }
    verifyQuizLevel(catalog, table, level);
    List<String> validIds = table.quizIds().stream().filter(catalog.answers()::containsKey).toList();
    if (validIds.isEmpty()) {
      throw new BusinessRejectionException("No valid QuizInfo_CN entries for box: " + slotRow.itemId());
    }
    String quizId = validIds.get(ThreadLocalRandom.current().nextInt(validIds.size()));
    deductInventoryStack(conn, characterId, slotRow, 1);
    upsertQuizSession(conn, characterId, table.boxItemId(), table.rewardTableId(), quizId, now);
    return new QuizOutcome(quizId, false, List.of(new InventorySlotSync(slotRow.tab(), slotRow.slot(), 0)), false);
  }

  private static QuizOutcome answerQuizInTx(
      Connection conn, int characterId, AnswerRequest request, QuizCatalog catalog, long now) throws SQLException {
    readCharacterLevel(conn, characterId);
    QuizSessionRow session = loadQuizSession(conn, characterId);
    if (session == null || !"OPEN".equals(session.status()) || !session.quizId().equals(request.quizId())) {
      throw new BusinessRejectionException("No matching open quiz session");
    }
    if (isQuizSessionExpired(session, now)) {
      expireQuizSession(conn, characterId, session.quizId(), now);
      return null;
    }
    String expected = catalog.answers().get(session.quizId());
    if (expected == null) {
      throw new BusinessRejectionException("Missing quiz answer for quizId=" + session.quizId());
    }
    if (!expected.equalsIgnoreCase(request.answer())) {
      failQuizSession(conn, characterId, session.quizId(), now);
      return null;
    }
    RewardEntry reward = resolveQuizReward(catalog, session);
    if (reward == null) {
      throw new BusinessRejectionException("Missing quiz reward entry for quizId=" + session.quizId());
    }
    List<InventorySlotSync> synced = new ArrayList<>();
    boolean goldGranted = grantRewardInTx(conn, characterId, reward, synced);
    closeQuizSession(conn, characterId, session.quizId(), now);
    return new QuizOutcome(session.quizId(), reward.jackpot(), List.copyOf(synced), goldGranted);
  }

  private static boolean grantRewardInTx(
      Connection conn, int characterId, RewardEntry reward, List<InventorySlotSync> syncedSlots)
      throws SQLException {
    if (!reward.itemId().isEmpty()) {
      grantRewardItemInTx(conn, characterId, reward, syncedSlots);
    }
    if (reward.gold() > 0L) {
      StockLedgerRows.adjustCharacterWallet(conn, characterId, reward.gold(), 0L);
      return true;
    }
    return false;
  }

  private static void grantRewardItemInTx(
      Connection conn, int characterId, RewardEntry reward, List<InventorySlotSync> syncedSlots)
      throws SQLException {
    if (canUseRewardInventory(conn, reward.itemId())) {
      try {
        List<FeatureDb.InventoryChange> changes =
            RewardInventory.give(
                conn, characterId, reward.itemId(), reward.count(), reward.grade(), 0, true);
        for (FeatureDb.InventoryChange change : changes) {
          syncedSlots.add(
              new InventorySlotSync(change.item().tab(), change.item().slot(), change.added()));
        }
        return;
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException("Inventory full or possession limit exceeded for " + reward.itemId());
      } catch (SQLException failure) {
        throw failure;
      } catch (RuntimeException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new SQLException("Failed to grant minigame reward via RewardInventory", failure);
      }
    }
    long itemRowId = lookupItemRowId(conn, reward.itemId());
    String effectiveGrade = reward.grade().isEmpty() ? "COMMON" : reward.grade();
    StockInventoryTransactions.GrantedItem granted =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            conn, characterId, reward.itemId(), itemRowId, effectiveGrade, reward.count(), reward.tab(), 0);
    syncedSlots.add(new InventorySlotSync(granted.tab(), granted.slot(), reward.count()));
  }

  private static boolean canUseRewardInventory(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")
        || !StockLedgerRows.hasColumn(conn, "character_inventory", "option_choice")) {
      return false;
    }
    String sql =
        "SELECT m.scope FROM ItemInfo i JOIN inventory_tab_map m "
            + "ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
            + "WHERE i.Id = ? ORDER BY i.row_id LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String scope = rows.getString(1);
        if ("ROLE".equals(scope)) {
          return TradeModels.tableExists(conn, "character_inventory_expansion")
              && TradeModels.tableExists(conn, "InventoryExtendLevelInfo");
        }
        return true;
      }
    }
  }

  private static long lookupItemRowId(Connection conn, String itemId) throws SQLException {
    if (itemId == null || itemId.isEmpty() || !TradeModels.tableExists(conn, "ItemInfo")) {
      return 0L;
    }
    String sql = "SELECT row_id FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int readCharacterLevel(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement("SELECT level FROM game_character WHERE id = ? LIMIT 1")) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Unknown character: " + characterId);
        }
        return rows.getInt(1);
      }
    }
  }

  private static void verifyQuizLevel(QuizCatalog catalog, QuizTableRule table, int charLevel) {
    LevelRange range = !table.levelTableId().isEmpty()
        ? catalog.levels().get(table.levelTableId())
        : catalog.levels().get(table.tableId());
    if (!table.levelTableId().isEmpty() && range == null) {
      throw new BusinessRejectionException("Missing QuizTableLevelInfo rule: " + table.levelTableId());
    }
    if (range != null && (charLevel < range.minLevel() || charLevel > range.maxLevel())) {
      throw new BusinessRejectionException("Character level outside quiz table range");
    }
  }

  private static RewardEntry resolveQuizReward(QuizCatalog catalog, QuizSessionRow session) {
    RewardEntry byQuiz = catalog.rewards().get(session.quizId());
    if (byQuiz != null) {
      return byQuiz;
    }
    RewardEntry byTable = session.rewardTableId().isEmpty() ? null : catalog.rewards().get(session.rewardTableId());
    return byTable != null ? byTable : catalog.rewards().get(session.boxItemId());
  }

  private static InvSlotRow loadInventorySlot(Connection conn, int characterId, SlotRequest req) throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean filterTab = hasTab && req.tab() >= 0;
    String tabSelect = hasTab ? ", tab" : ", 0";
    String whereTab = filterTab ? " AND tab = ?" : "";
    String sql = "SELECT id, item_id, stack_count" + tabSelect
        + " FROM character_inventory WHERE character_id = ?" + whereTab + " AND slot_index = ? AND equipped = 0 LIMIT 2";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, filterTab ? req.tab() : req.slot());
      if (filterTab) {
        stmt.setInt(3, req.slot());
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("No unequipped item at slot " + req.slot());
        }
        InvSlotRow row = new InvSlotRow(rows.getLong(1), rows.getString(2), rows.getInt(3), rows.getInt(4), req.slot());
        if (rows.next() || row.stackCount() <= 0 || row.itemId() == null || row.itemId().isBlank()) {
          throw new BusinessRejectionException("Ambiguous or empty inventory slot");
        }
        return row;
      }
    }
  }

  private static void deductInventoryStack(Connection conn, int characterId, InvSlotRow row, int count) throws SQLException {
    boolean partial = count < row.stackCount();
    String sql = partial
        ? "UPDATE character_inventory SET stack_count = stack_count - ? WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?"
        : "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int idx = 1;
      if (partial) {
        stmt.setInt(idx++, count);
      }
      stmt.setLong(idx++, row.rowId());
      stmt.setInt(idx++, characterId);
      stmt.setInt(idx, partial ? count : row.stackCount());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent stack mutation on row " + row.rowId());
      }
    }
  }

  private static RewardEntry pickWeightedReward(SlotGameRule rule) {
    long roll = ThreadLocalRandom.current().nextLong(rule.totalWeight());
    long acc = 0L;
    for (RewardEntry entry : rule.rewards()) {
      acc += entry.weight();
      if (roll < acc) {
        return entry;
      }
    }
    return rule.rewards().get(rule.rewards().size() - 1);
  }

  private static QuizSessionRow loadQuizSession(Connection conn, int characterId) throws SQLException {
    String sql =
        "SELECT box_item_id, reward_table_id, quiz_id, status, updated_at FROM p12_quiz_session WHERE character_id = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next()
            ? new QuizSessionRow(
                rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getLong(5))
            : null;
      }
    }
  }

  private static long quizSessionTtlMs() {
    String raw = System.getProperty(QUIZ_SESSION_TTL_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_QUIZ_SESSION_TTL_MS;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed <= 0L ? 0L : parsed;
    } catch (NumberFormatException invalid) {
      return DEFAULT_QUIZ_SESSION_TTL_MS;
    }
  }

  private static boolean isQuizSessionExpired(QuizSessionRow session, long now) {
    long ttlMs = quizSessionTtlMs();
    return ttlMs > 0L && (now - session.updatedAt()) >= ttlMs;
  }

  private static void expireQuizSession(Connection conn, int characterId, String quizId, long now) throws SQLException {
    String sql =
        "UPDATE p12_quiz_session SET status = 'EXPIRED', updated_at = ? "
            + "WHERE character_id = ? AND status = 'OPEN' AND quiz_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setInt(2, characterId);
      stmt.setString(3, quizId);
      stmt.executeUpdate();
    }
  }

  private static void failQuizSession(Connection conn, int characterId, String quizId, long now) throws SQLException {
    String sql =
        "UPDATE p12_quiz_session SET status = 'FAILED', updated_at = ? "
            + "WHERE character_id = ? AND status = 'OPEN' AND quiz_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setInt(2, characterId);
      stmt.setString(3, quizId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent quiz session failure");
      }
    }
  }

  private static void upsertQuizSession(
      Connection conn, int characterId, String boxItemId, String rewardTableId, String quizId, long now) throws SQLException {
    String sql =
        "INSERT INTO p12_quiz_session (character_id, box_item_id, reward_table_id, quiz_id, status, updated_at) "
            + "VALUES (?, ?, ?, ?, 'OPEN', ?) ON CONFLICT(character_id) DO UPDATE SET "
            + "box_item_id = excluded.box_item_id, reward_table_id = excluded.reward_table_id, "
            + "quiz_id = excluded.quiz_id, status = 'OPEN', updated_at = excluded.updated_at";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, boxItemId);
      stmt.setString(3, rewardTableId);
      stmt.setString(4, quizId);
      stmt.setLong(5, now);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Failed to persist quiz session");
      }
    }
  }

  private static void closeQuizSession(Connection conn, int characterId, String quizId, long now) throws SQLException {
    String sql = "UPDATE p12_quiz_session SET status = 'COMPLETED', updated_at = ? WHERE character_id = ? AND status = 'OPEN' AND quiz_id = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setInt(2, characterId);
      stmt.setString(3, quizId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent quiz session completion");
      }
    }
  }

  private static QuizCatalog loadQuizCatalog() {
    Map<String, String> answers = loadCachedXml("QuizInfo_CN.xml", P12TownQuizSlotService::parseQuizAnswers, QUIZ_INFO_CACHE);
    Map<String, RewardEntry> rewards = loadCachedXml("QuizBoxRewardInfo.xml", P12TownQuizSlotService::parseQuizRewards, QUIZ_REWARD_CACHE);
    Map<String, QuizTableRule> tables = loadCachedXml("QuizTableInfo.xml", P12TownQuizSlotService::parseQuizTables, QUIZ_TABLE_CACHE);
    if (answers == null || answers.isEmpty() || rewards == null || rewards.isEmpty() || tables == null || tables.isEmpty()) {
      return null;
    }
    Path levelPath = resolveXmlFile("QuizTableLevelInfo.xml");
    Map<String, LevelRange> levels = Map.of();
    if (levelPath != null) {
      levels = loadCachedXml("QuizTableLevelInfo.xml", P12TownQuizSlotService::parseLevelRanges, QUIZ_LEVEL_CACHE);
      if (levels == null) {
        return null;
      }
    }
    return new QuizCatalog(tables, answers, rewards, levels);
  }

  private static <T> T loadCachedXml(String fileName, Function<Element, T> parser, AtomicReference<CachedFile<T>> cache) {
    Path file = resolveXmlFile(fileName);
    if (file == null) {
      return null;
    }
    try {
      long size = Files.size(file);
      if (size <= 0L || size > MAX_XML_BYTES) {
        return null;
      }
      long mtime = Files.getLastModifiedTime(file).toMillis();
      CachedFile<T> snap = cache.get();
      if (snap != null && snap.path().equals(file) && snap.mtime() == mtime && snap.size() == size) {
        return snap.data();
      }
      T parsed = parser.apply(parseXml(file));
      if (parsed == null) {
        return null;
      }
      cache.set(new CachedFile<>(file, mtime, size, parsed));
      return parsed;
    } catch (Exception failure) {
      log.warn("[town-convenience] Failed loading {}: {}", fileName, failure.getMessage());
      return null;
    }
  }

  private static Map<String, SlotGameRule> parseSlotRules(Element root) {
    Map<String, SlotGameRule> rules = new HashMap<>();
    for (Element entry : directElements(root)) {
      String itemId = readField(entry, "ItemId", "UseItemId", "TokenItemId", "Id");
      int consume = parseInt(readField(entry, "ConsumeCount", "UseCount", "Count"), 1);
      List<RewardEntry> rewards = new ArrayList<>();
      long totalWeight = collectRewards(entry, rewards);
      if (!itemId.isEmpty() && consume > 0 && !rewards.isEmpty() && totalWeight > 0L) {
        rules.put(itemId, new SlotGameRule(itemId, consume, List.copyOf(rewards), totalWeight));
      }
    }
    return Map.copyOf(rules);
  }

  private static long collectRewards(Element entry, List<RewardEntry> out) {
    long total = 0L;
    for (Element child : directElements(entry)) {
      String tag = child.getTagName();
      if ("Rewards".equals(tag) || "RewardList".equals(tag) || "Items".equals(tag)) {
        total += collectRewards(child, out);
      } else if ("Reward".equals(tag) || "SlotReward".equals(tag) || "Item".equals(tag)) {
        RewardEntry reward = parseRewardEntry(child);
        if (reward != null && reward.weight() > 0) {
          out.add(reward);
          total += reward.weight();
        }
      }
    }
    return total;
  }

  private static Map<String, String> parseQuizAnswers(Element root) {
    Map<String, String> answers = new HashMap<>();
    for (Element entry : directElements(root)) {
      String quizId = readField(entry, "QuizId", "Id", "id");
      String answer = readField(entry, "Answer", "CorrectAnswer", "RightAnswer");
      if (!quizId.isEmpty() && !answer.isEmpty()) {
        answers.put(quizId, answer);
      }
    }
    return Map.copyOf(answers);
  }

  private static Map<String, RewardEntry> parseQuizRewards(Element root) {
    Map<String, RewardEntry> rewards = new HashMap<>();
    for (Element entry : directElements(root)) {
      String key = readField(entry, "QuizId", "RewardId", "BoxItemId", "Id");
      RewardEntry reward = parseRewardEntry(entry);
      if (!key.isEmpty() && reward != null) {
        rewards.put(key, reward);
      }
    }
    return Map.copyOf(rewards);
  }

  private static Map<String, QuizTableRule> parseQuizTables(Element root) {
    Map<String, QuizTableRule> tables = new HashMap<>();
    for (Element entry : directElements(root)) {
      String boxItemId = readField(entry, "BoxItemId", "ItemId", "Id");
      String tableId = readField(entry, "TableId", "QuizTableId", "Id");
      String rewardTableId = readField(entry, "RewardId", "RewardTableId");
      String levelTableId = readField(entry, "LevelTableId", "LevelGroupId");
      List<String> quizIds = collectQuizIds(entry);
      if (!boxItemId.isEmpty() && !quizIds.isEmpty()) {
        tables.put(boxItemId, new QuizTableRule(boxItemId, tableId, rewardTableId, levelTableId, List.copyOf(quizIds)));
      }
    }
    return Map.copyOf(tables);
  }

  private static List<String> collectQuizIds(Element entry) {
    List<String> ids = new ArrayList<>();
    String csv = readField(entry, "QuizIds");
    if (!csv.isEmpty()) {
      for (String token : csv.split(",")) {
        if (!token.trim().isEmpty()) {
          ids.add(token.trim());
        }
      }
    }
    for (Element child : directElements(entry)) {
      String tag = child.getTagName();
      if ("QuizId".equals(tag) || "Quiz".equals(tag)) {
        String id = readField(child, "QuizId", "Id", "value");
        String resolved = id.isEmpty() ? child.getTextContent().trim() : id;
        if (!resolved.isEmpty()) {
          ids.add(resolved);
        }
      } else if ("Quizzes".equals(tag) || "QuizList".equals(tag)) {
        ids.addAll(collectQuizIds(child));
      }
    }
    return ids;
  }

  private static Map<String, LevelRange> parseLevelRanges(Element root) {
    Map<String, LevelRange> ranges = new HashMap<>();
    for (Element entry : directElements(root)) {
      String key = readField(entry, "LevelTableId", "TableId", "QuizTableId", "Id");
      int min = parseInt(readField(entry, "MinLevel", "MinLv"), 0);
      int max = parseInt(readField(entry, "MaxLevel", "MaxLv"), Integer.MAX_VALUE);
      if (!key.isEmpty() && min >= 0 && max >= min) {
        ranges.put(key, new LevelRange(min, max));
      }
    }
    return Map.copyOf(ranges);
  }

  private static RewardEntry parseRewardEntry(Element node) {
    String itemId = readField(node, "RewardItemId", "ItemId");
    int count = parseInt(readField(node, "Count", "StackCount", "RewardCount"), 1);
    int weight = parseInt(readField(node, "Weight", "Rate"), 1);
    String grade = readField(node, "Grade");
    int tab = parseInt(readField(node, "Tab", "TabIndex"), 0);
    boolean jackpot = Boolean.parseBoolean(readField(node, "IsJackpot", "Jackpot"));
    long gold = parseLong(readField(node, "Gold", "RewardGold"), 0L);
    if (tab < 0 || gold < 0L) {
      return null;
    }
    if (itemId.isEmpty() && gold <= 0L) {
      return null;
    }
    if (!itemId.isEmpty() && count <= 0) {
      return null;
    }
    return new RewardEntry(itemId, count, weight, grade, tab, jackpot, gold);
  }

  private static Path resolveXmlFile(String fileName) {
    String dirProp = System.getProperty(RESOURCE_DIR_PROP, "").trim();
    if (dirProp.isEmpty()) {
      warnMissingXmlOnce(fileName, dirProp);
      return null;
    }
    Path root = Path.of(dirProp).toAbsolutePath().normalize();
    Path nested = root.resolve(SUB_PATH_PREFIX).resolve(fileName).normalize();
    if (nested.startsWith(root) && !Files.isSymbolicLink(nested) && Files.isRegularFile(nested)) {
      return nested;
    }
    Path direct = root.resolve(fileName).normalize();
    if (direct.startsWith(root) && !Files.isSymbolicLink(direct) && Files.isRegularFile(direct)) {
      return direct;
    }
    warnMissingXmlOnce(fileName, dirProp);
    return null;
  }

  private static void warnMissingXmlOnce(String fileName, String dirProp) {
    if (WARNED_MISSING_XML.add(fileName)) {
      log.warn(
          "[town-convenience] Missing external SDB XML '{}' ({}={}); mount authentic Resource/Common/Database/ via -D{}=<path> (fail-closed)",
          fileName,
          RESOURCE_DIR_PROP,
          dirProp.isEmpty() ? "<unset>" : dirProp,
          RESOURCE_DIR_PROP);
    }
  }

  private static Element parseXml(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder().parse(new ByteArrayInputStream(Files.readAllBytes(file))).getDocumentElement();
  }

  private static List<Element> directElements(Element parent) {
    List<Element> list = new ArrayList<>();
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        list.add(element);
      }
    }
    return list;
  }

  private static String readField(Element element, String... names) {
    for (String name : names) {
      String child = findChildValue(element, name);
      if (!child.isEmpty()) {
        return child;
      }
      String attr = element.getAttribute(name);
      if (attr != null && !attr.isBlank()) {
        return attr.trim();
      }
    }
    return "";
  }

  private static String findChildValue(Element element, String tagName) {
    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child && tagName.equals(child.getTagName())) {
        String val = child.getAttribute("value");
        String text = (val != null && !val.isBlank()) ? val : child.getTextContent();
        if (text != null && !text.isBlank()) {
          return text.trim();
        }
      }
    }
    return "";
  }

  private static SlotRequest decodeSlotRequest(byte[] body) {
    if (body == null || (body.length != 4 && body.length != 6 && body.length != 8)) {
      return null;
    }
    if (body.length == 4) {
      int slot = P12WireDecoders.readIntAt(body, 0);
      return slot >= 0 ? new SlotRequest(-1, slot) : null;
    }
    int tab = P12WireDecoders.readIntAt(body, 0);
    int slot = body.length == 6
        ? ((body[4] & 0xFF) | ((body[5] & 0xFF) << 8))
        : P12WireDecoders.readIntAt(body, 4);
    return (tab >= 0 && slot >= 0) ? new SlotRequest(tab, slot) : null;
  }

  private static AnswerRequest decodeAnswerRequest(byte[] body) {
    if (body == null || body.length < 5) {
      return null;
    }
    String quizId = P12WireDecoders.tryReadWideStringAt(body, 0);
    int next = P12WireDecoders.nextWideStringOffset(body, 0);
    if (quizId.isEmpty() || next <= 0 || next >= body.length) {
      return null;
    }
    String answer = decodeAnswerValue(body, next);
    return answer.isEmpty() ? null : new AnswerRequest(quizId, answer);
  }

  private static String decodeAnswerValue(byte[] body, int offset) {
    if (P12WireDecoders.nextWideStringOffset(body, offset) == body.length) {
      return P12WireDecoders.tryReadWideStringAt(body, offset).trim();
    }
    int remaining = body.length - offset;
    if (remaining == 4) {
      return Integer.toString(P12WireDecoders.readIntAt(body, offset));
    }
    return remaining == 1 ? Integer.toString(body[offset] & 0xFF) : "";
  }

  private static int parseInt(String raw, int fallback) {
    if (raw == null || raw.isEmpty()) {
      return fallback;
    }
    try {
      return Integer.parseInt(raw);
    } catch (NumberFormatException invalid) {
      return -1;
    }
  }

  private static long parseLong(String raw, long fallback) {
    if (raw == null || raw.isEmpty()) {
      return fallback;
    }
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException invalid) {
      return -1L;
    }
  }

  private static void setSlotFailure(Map<String, Object> overrides) {
    overrides.put("ValidateResult", 1);
    overrides.put("Result", 1);
  }

  private static void setQuizFailure(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("QuizId", "");
    overrides.put("IsJackpot", Boolean.FALSE);
  }

  private static void ensureQuizSessionSchema(P12WaveStateDao stateDao) {
    Database db = stateDao.database();
    synchronized (ENSURED_DBS) {
      if (ENSURED_DBS.contains(db)) {
        return;
      }
      stateDao.runAtomic(
          true,
          connection -> {
            try (Statement statement = connection.createStatement()) {
              statement.execute(QUIZ_SESSION_DDL);
            }
            return null;
          });
      ENSURED_DBS.add(db);
    }
  }
}
