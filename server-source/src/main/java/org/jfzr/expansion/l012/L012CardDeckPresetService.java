// 【模块职责】管理多预设卡组槽位存储、四重零信任白名单与拥有权校验、原子切换及镜像同步至 p9_card_deck_slot。
// 【上下游】由卡组预设路由调用；读写 l012_card_deck_* 并镜像 p9_card_deck_slot/summary，刷新 CollectionPassiveService。
// 【线程模型与不变量】所有写操作在单一 SQLite WriteTxn 内原子提交或回滚；只读接口严禁写库；同预设内唯一卡防重。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整预设上限或校验顺序前先核 INV-07；改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.CardDeckSupport;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WriteTxn;

public final class L012CardDeckPresetService {
  public static final int MAX_PRESETS = 5;
  public static final int MAX_DECK_SLOTS = CardDeckSupport.MAX_DECK_SLOTS;
  private static final String SUMMARY_REV_TRIGGER_INSERT = "p9_rev_card_deck_summary_INSERT";
  private static final L012CardSynergyCalculator.SynergyResult EMPTY_SYNERGY =
      new L012CardSynergyCalculator.SynergyResult(
          java.util.Map.of(), java.util.Map.of(), java.util.Map.of(), List.of());

  public record PresetSlot(
      int presetIndex,
      int slotIndex,
      String cardId,
      int count,
      int level,
      int wins,
      int draws,
      int losses) {}

  public record ActiveDeckSnapshot(
      int activePreset,
      List<PresetSlot> slots,
      L012CardSynergyCalculator.SynergyResult synergy) {}

  private L012CardDeckPresetService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS l012_card_deck_preset_slot("
            + "account_id INTEGER NOT NULL,"
            + "preset_index INTEGER NOT NULL CHECK(preset_index>=0 AND preset_index<"
            + MAX_PRESETS
            + "),"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + MAX_DECK_SLOTS
            + "),"
            + "card_id TEXT NOT NULL,"
            + "updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,preset_index,slot_index),"
            + "UNIQUE(account_id,preset_index,card_id))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS l012_card_deck_active_preset("
            + "account_id INTEGER PRIMARY KEY,"
            + "active_preset INTEGER NOT NULL DEFAULT 0 CHECK(active_preset>=0 AND active_preset<"
            + MAX_PRESETS
            + "),"
            + "updated_at INTEGER NOT NULL DEFAULT 0)");
    ensureLegacyMirrorTables(connection);
  }

  private static void ensureLegacyMirrorTables(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_slot("
            + "account_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + MAX_DECK_SLOTS
            + "),"
            + "card_id TEXT NOT NULL,"
            + "updated_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,slot_index),"
            + "UNIQUE(account_id,card_id))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_card_deck_summary("
            + "account_id INTEGER NOT NULL,"
            + "stat_key TEXT NOT NULL,"
            + "stat_value REAL NOT NULL,"
            + "is_static_stat INTEGER NOT NULL DEFAULT 0 CHECK(is_static_stat IN (0,1)),"
            + "PRIMARY KEY(account_id,stat_key))");
  }

  public static void equipSlot(
      Database db,
      long accountId,
      int presetIndex,
      int slotIndex,
      String cardId,
      String resourceRoot,
      long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    require(slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS, "slotIndex out of range");
    require(cardId != null && !cardId.isBlank(), "cardId must not be blank");
    boolean invalidated = false;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      migrateLegacyDeckToPresetZeroIfNeeded(connection, accountId);
      validateZeroTrustEquip(connection, accountId, presetIndex, slotIndex, cardId);
      exec(
          connection,
          "INSERT INTO l012_card_deck_preset_slot(account_id,preset_index,slot_index,card_id,"
              + "updated_at) VALUES(?,?,?,?,?) ON CONFLICT(account_id,preset_index,slot_index)"
              + " DO UPDATE SET card_id=excluded.card_id,updated_at=excluded.updated_at",
          accountId,
          presetIndex,
          slotIndex,
          cardId,
          nowSec);
      int active = ensureActivePresetRow(connection, accountId, nowSec);
      if (active == presetIndex) {
        mirrorActivePresetInTxn(connection, accountId, active, resourceRoot, nowSec);
        invalidated = true;
      }
      tx.commit();
    }
    if (invalidated) {
      CollectionPassiveService.invalidateAccount(accountId);
    }
  }

  public static void unequipSlot(
      Database db, long accountId, int presetIndex, int slotIndex, String resourceRoot, long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    require(slotIndex >= 0 && slotIndex < MAX_DECK_SLOTS, "slotIndex out of range");
    boolean invalidated = false;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      migrateLegacyDeckToPresetZeroIfNeeded(connection, accountId);
      int deleted =
          exec(
              connection,
              "DELETE FROM l012_card_deck_preset_slot"
                  + " WHERE account_id=? AND preset_index=? AND slot_index=?",
              accountId,
              presetIndex,
              slotIndex);
      require(deleted == 1, "preset slot is empty");
      int active = ensureActivePresetRow(connection, accountId, nowSec);
      if (active == presetIndex) {
        mirrorActivePresetInTxn(connection, accountId, active, resourceRoot, nowSec);
        invalidated = true;
      }
      tx.commit();
    }
    if (invalidated) {
      CollectionPassiveService.invalidateAccount(accountId);
    }
  }

  public static ActiveDeckSnapshot switchActivePreset(
      Database db, long accountId, int targetPresetIndex, String resourceRoot, long nowSec)
      throws SQLException {
    require(db != null && accountId > 0, "invalid database or accountId");
    require(targetPresetIndex >= 0 && targetPresetIndex < MAX_PRESETS, "presetIndex out of range");
    ActiveDeckSnapshot snapshot;
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      migrateLegacyDeckToPresetZeroIfNeeded(connection, accountId);
      validatePresetBeforeSwitch(connection, accountId, targetPresetIndex);
      exec(
          connection,
          "INSERT INTO l012_card_deck_active_preset(account_id,active_preset,updated_at)"
              + " VALUES(?,?,?) ON CONFLICT(account_id)"
              + " DO UPDATE SET active_preset=excluded.active_preset,"
              + "updated_at=excluded.updated_at",
          accountId,
          targetPresetIndex,
          nowSec);
      snapshot =
          mirrorActivePresetInTxn(connection, accountId, targetPresetIndex, resourceRoot, nowSec);
      tx.commit();
    }
    CollectionPassiveService.invalidateAccount(accountId);
    return snapshot;
  }

  public static int activePreset(Database db, long accountId) throws SQLException {
    if (db == null || accountId <= 0) {
      return 0;
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l012_card_deck_active_preset")) {
        return 0;
      }
      return readActivePresetOrDefault(connection, accountId);
    }
  }

  public static List<PresetSlot> listPresetSlots(Database db, long accountId, int presetIndex)
      throws SQLException {
    require(presetIndex >= 0 && presetIndex < MAX_PRESETS, "presetIndex out of range");
    if (db == null || accountId <= 0) {
      return List.of();
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l012_card_deck_preset_slot")
          || !tableExists(connection, "account_login_card")) {
        return List.of();
      }
      return readPresetSlots(connection, accountId, presetIndex);
    }
  }

  public static L012CardSynergyCalculator.SynergyResult evaluateActiveSynergy(
      Database db, long accountId, String resourceRoot) throws SQLException {
    if (db == null || accountId <= 0) {
      return EMPTY_SYNERGY;
    }
    try (Connection connection = db.open()) {
      if (!tableExists(connection, "l012_card_deck_preset_slot")
          || !tableExists(connection, "account_login_card")) {
        return EMPTY_SYNERGY;
      }
      int active =
          tableExists(connection, "l012_card_deck_active_preset")
              ? readActivePresetOrDefault(connection, accountId)
              : 0;
      List<PresetSlot> slots = readPresetSlots(connection, accountId, active);
      return calculateSynergyForSlots(slots, resourceRoot);
    }
  }

  private static void validateZeroTrustEquip(
      Connection connection, long accountId, int presetIndex, int slotIndex, String cardId)
      throws SQLException {
    require(
        L012AutoBattleOwnershipGuard.isCardOwnedAndWhitelisted(connection, accountId, cardId),
        "card rejected by catalog whitelist or ownership check");
    long duplicateCount =
        scalarLong(
            connection,
            "SELECT count(*) FROM l012_card_deck_preset_slot"
                + " WHERE account_id=? AND preset_index=? AND card_id=? AND slot_index<>?",
            accountId,
            presetIndex,
            cardId,
            slotIndex);
    require(duplicateCount == 0, "duplicate unique card in preset");
  }

  private static void validatePresetBeforeSwitch(
      Connection connection, long accountId, int presetIndex) throws SQLException {
    List<String> rawCardIds = new ArrayList<>();
    Set<String> uniqueCards = new LinkedHashSet<>();
    String sql =
        "SELECT slot_index, card_id FROM l012_card_deck_preset_slot"
            + " WHERE account_id=? AND preset_index=? ORDER BY slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, presetIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          String cardId = rs.getString(2);
          require(slot >= 0 && slot < MAX_DECK_SLOTS, "corrupt preset slot index");
          require(uniqueCards.add(cardId), "duplicate card detected in preset");
          rawCardIds.add(cardId);
        }
      }
    }
    for (String cardId : rawCardIds) {
      require(
          L012AutoBattleOwnershipGuard.isCardOwnedAndWhitelisted(connection, accountId, cardId),
          "preset contains unowned or non-whitelisted card: " + cardId);
    }
  }

  private static ActiveDeckSnapshot mirrorActivePresetInTxn(
      Connection connection, long accountId, int activePreset, String resourceRoot, long nowSec)
      throws SQLException {
    List<PresetSlot> slots = readPresetSlots(connection, accountId, activePreset);
    exec(connection, "DELETE FROM p9_card_deck_slot WHERE account_id=?", accountId);
    for (PresetSlot slot : slots) {
      exec(
          connection,
          "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at)"
              + " VALUES(?,?,?,?)",
          accountId,
          slot.slotIndex(),
          slot.cardId(),
          nowSec);
    }
    L012CardSynergyCalculator.SynergyResult synergy = calculateSynergyForSlots(slots, resourceRoot);
    persistMirrorSummary(connection, accountId, slots, synergy);
    return new ActiveDeckSnapshot(activePreset, slots, synergy);
  }

  private static void persistMirrorSummary(
      Connection connection,
      long accountId,
      List<PresetSlot> slots,
      L012CardSynergyCalculator.SynergyResult synergy)
      throws SQLException {
    int totalLevel = 0;
    int totalWins = 0;
    int totalDraws = 0;
    int totalLosses = 0;
    for (PresetSlot slot : slots) {
      totalLevel = Math.addExact(totalLevel, slot.level());
      totalWins = Math.addExact(totalWins, slot.wins());
      totalDraws = Math.addExact(totalDraws, slot.draws());
      totalLosses = Math.addExact(totalLosses, slot.losses());
    }
    exec(connection, "DELETE FROM p9_card_deck_summary WHERE account_id=?", accountId);
    writeMetric(connection, accountId, "equipped_count", slots.size(), 0);
    writeMetric(connection, accountId, "total_star_level", totalLevel, 0);
    writeMetric(connection, accountId, "total_wins", totalWins, 0);
    writeMetric(connection, accountId, "total_draws", totalDraws, 0);
    writeMetric(connection, accountId, "total_losses", totalLosses, 0);
    for (var entry : synergy.totalStats().entrySet()) {
      writeMetric(connection, accountId, entry.getKey(), entry.getValue(), 1);
    }
    if (tableExists(connection, "p3_status_revision")
        && tableExists(connection, "game_character")
        && !sqliteObjectExists(connection, "trigger", SUMMARY_REV_TRIGGER_INSERT)) {
      exec(
          connection,
          "INSERT INTO p3_status_revision(character_id,revision)"
              + " SELECT ch.id,1 FROM game_character ch WHERE ch.account_id=?"
              + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1",
          accountId);
    }
  }

  private static L012CardSynergyCalculator.SynergyResult calculateSynergyForSlots(
      List<PresetSlot> slots, String resourceRoot) {
    List<L012CardSynergyCalculator.EquippedCard> equipped = new ArrayList<>(slots.size());
    for (PresetSlot slot : slots) {
      equipped.add(new L012CardSynergyCalculator.EquippedCard(slot.cardId(), slot.level()));
    }
    return L012CardSynergyCalculator.calculate(resourceRoot, equipped);
  }

  private static int ensureActivePresetRow(Connection connection, long accountId, long nowSec)
      throws SQLException {
    exec(
        connection,
        "INSERT OR IGNORE INTO l012_card_deck_active_preset(account_id,active_preset,updated_at)"
            + " VALUES(?,0,?)",
        accountId,
        nowSec);
    return readActivePresetOrDefault(connection, accountId);
  }

  private static int readActivePresetOrDefault(Connection connection, long accountId)
      throws SQLException {
    String sql = "SELECT active_preset FROM l012_card_deck_active_preset WHERE account_id=?";
    return (int) scalarLong(connection, sql, accountId);
  }

  private static void migrateLegacyDeckToPresetZeroIfNeeded(Connection connection, long accountId)
      throws SQLException {
    long existing =
        scalarLong(
            connection,
            "SELECT (SELECT count(*) FROM l012_card_deck_active_preset WHERE account_id=?)"
                + " + (SELECT count(*) FROM l012_card_deck_preset_slot WHERE account_id=?)",
            accountId,
            accountId);
    if (existing > 0
        || !tableExists(connection, "account_login_card")
        || !tableExists(connection, "RandomCardInfo")) {
      return;
    }
    exec(
        connection,
        "INSERT OR IGNORE INTO l012_card_deck_preset_slot"
            + "(account_id,preset_index,slot_index,card_id,updated_at)"
            + " SELECT DISTINCT p.account_id,0,p.slot_index,p.card_id,p.updated_at"
            + " FROM p9_card_deck_slot p JOIN account_login_card c"
            + " ON c.account_id=p.account_id AND c.card_id=p.card_id"
            + " INNER JOIN RandomCardInfo r ON r.Id=p.card_id"
            + " WHERE p.account_id=? AND p.slot_index>=0 AND p.slot_index<? AND c.count>0"
            + " ORDER BY p.slot_index",
        accountId,
        MAX_DECK_SLOTS);
  }

  private static List<PresetSlot> readPresetSlots(
      Connection connection, long accountId, int presetIndex) throws SQLException {
    if (!tableExists(connection, "RandomCardInfo")) {
      return List.of();
    }
    List<PresetSlot> out = new ArrayList<>();
    String sql =
        "SELECT DISTINCT s.preset_index, s.slot_index, s.card_id, c.count, c.level,"
            + " c.win_count, c.draw_count, c.lose_count"
            + " FROM l012_card_deck_preset_slot s JOIN account_login_card c"
            + " ON c.account_id=s.account_id AND c.card_id=s.card_id"
            + " INNER JOIN RandomCardInfo r ON r.Id=s.card_id"
            + " WHERE s.account_id=? AND s.preset_index=? AND c.count>0"
            + " ORDER BY s.slot_index";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, presetIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(
              new PresetSlot(
                  rs.getInt(1),
                  rs.getInt(2),
                  rs.getString(3),
                  rs.getInt(4),
                  rs.getInt(5),
                  rs.getInt(6),
                  rs.getInt(7),
                  rs.getInt(8)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void writeMetric(
      Connection connection, long accountId, String key, double value, int isStaticStat)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p9_card_deck_summary(account_id,stat_key,stat_value,is_static_stat)"
            + " VALUES(?,?,?,?)",
        accountId,
        key,
        value,
        isStaticStat);
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static long scalarLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return sqliteObjectExists(connection, "table", tableName);
  }

  private static boolean sqliteObjectExists(Connection connection, String type, String name)
      throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type=? AND name=?";
    return scalarLong(connection, sql, type, name) > 0;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
