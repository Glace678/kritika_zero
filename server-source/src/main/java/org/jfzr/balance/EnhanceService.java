/* 【模块职责】处理普通装备安全强化；目标 +1 至 +15 采用按期望求根的线性 PRD 与硬保底。
 * 【上游入口与下游输出】EnhanceSync 接收 0xE61E，主表、强化进度及双录提交后才发布 0x18AE。
 * 【线程模型与不变量】同一 IMMEDIATE 事务先核对所有权再扣费；失败不掉级、不销毁装备，已超 +15 的旧装备保持旧规则。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更综合成功率须调整 EnhancementPrd，执行 ZenithPrdOracle 及主库回滚测试。
 */

package org.jfzr.balance;

import java.sql.*;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EnhancementJournal;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.util.InventoryTabIndex;

/**
 * Solo normal weapon/armor only; no destruction, hidden level loss, or cash catalysts. A complete
 * operation is one SQLite transaction; item identity and ownership are re-read after the write
 * lock.
 */
public final class EnhanceService {
  public static final String MATERIAL = "Event_Bind_EnhanceStone";
  public static final int UNSPECIFIED_TAB = -1;
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");

  public record Attempt(
      long item,
      int level,
      int losses,
      boolean improved,
      int fee,
      long gold,
      int materialTab,
      int materialSlot,
      String wornSlot,
      EnhancementPrd.Forecast forecast,
      java.util.Set<String> changedQuests) {
    public Attempt(long item, int level, int losses, boolean improved, int fee, long gold, int materialTab,
        int materialSlot, String wornSlot, EnhancementPrd.Forecast forecast) {
      this(item, level, losses, improved, fee, gold, materialTab, materialSlot, wornSlot, forecast,
          java.util.Set.of());
    }
    public Attempt(
        long item, int level, int losses, boolean improved, int fee, long gold,
        int materialTab, int materialSlot, String wornSlot) {
      this(item, level, losses, improved, fee, gold, materialTab, materialSlot, wornSlot, null);
    }
  }

  private final Database db;
  private final RandomGenerator random;
  private final java.util.List<String> questGrades;

  public EnhanceService(Database db, RandomGenerator random) {
    this(db, random, java.util.List.of());
  }

  public EnhanceService(Database db, RandomGenerator random, java.util.List<String> authoredQuestGrades) {
    this.db = db;
    this.random = random;
    this.questGrades = java.util.List.copyOf(authoredQuestGrades);
  }

  public static boolean isValidStoneTab(int stoneTab) {
    return stoneTab == UNSPECIFIED_TAB || stoneTab == CONSUME_TAB || stoneTab == MATERIAL_TAB;
  }

  public Attempt apply(long id, int tab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, tab, slot, UNSPECIFIED_TAB, stoneSlot, stoneId, false);
  }

  public Attempt apply(long id, int tab, int slot, int stoneTab, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, tab, slot, stoneTab, stoneSlot, stoneId, false);
  }

  /**
   * A worn and a bag item can have the same numeric slot. The caller must explicitly resolve a
   * proven source namespace.
   */
  public Attempt applyWorn(long id, int equipTab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, equipTab, slot, UNSPECIFIED_TAB, stoneSlot, stoneId, true);
  }

  public Attempt applyWorn(
      long id, int equipTab, int slot, int stoneTab, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, equipTab, slot, stoneTab, stoneSlot, stoneId, true);
  }

  private Attempt apply(
      long id, int tab, int slot, int stoneTab, int stoneSlot, String stoneId, boolean worn)
      throws SQLException {
    if (!db.solo().enabled()
        || id < 1
        || tab < 0
        || slot < 0
        || stoneSlot < 0
        || !isValidStoneTab(stoneTab)
        || !MATERIAL.equals(stoneId)) {
      throw new IllegalArgumentException("Unsupported local enhancement selection");
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        return applyLocked(connection, tx, id, tab, slot, stoneTab, stoneSlot, worn);
      } catch (Exception ex) {
        tx.execute("ROLLBACK");
        if (ex instanceof BusinessRejectionException) {
          throw new IllegalArgumentException("Stock identity rejected", ex);
        }
        throw ex;
      }
    }
  }

  private Attempt applyLocked(
      Connection connection,
      Statement tx,
      long id,
      int tab,
      int slot,
      int stoneTab,
      int stoneSlot,
      boolean worn)
      throws SQLException {
    UpgradeTarget target = readTarget(connection, id, tab, slot, worn);
    EarnedMaterial material = readMaterial(connection, id, stoneTab, stoneSlot, target.item());
    int misses = misses(connection, target.item(), id);
    int fee = SoloEconomy.enhanceFee(target.level(), target.enhancement());
    if (target.gold() < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }

    EnhancementJournal journal = null;
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      journal = new EnhancementJournal(connection, id, target.item(), material.item(), material.quantity());
      misses = journal.prior(target.enhancement(), misses);
    }
    boolean improved;
    if (journal != null && target.enhancement() < 15) {
      improved = random.nextDouble() < EnhancementPrd.profile(target.enhancement()).chance(misses);
    } else {
      improved = random.nextInt(10000) < SoloEconomy.enhanceChance(target.enhancement(), misses);
    }
    int next = improved ? target.enhancement() + 1 : target.enhancement();
    int blessing = improved ? 0 : misses + 1;
    debitGold(connection, id, fee);
    consumeMaterial(connection, id, material.item(), material.quantity());
    updateEnhancement(connection, id, target.item(), target.enhancement(), next);
    saveBlessing(connection, id, target.item(), Math.min(10, blessing));
    if (journal != null) {
      journal.apply(next, blessing, fee, target.gold() - fee);
    }
    EnhancementPrd.Forecast forecast = null;
    if (journal != null && !improved && next < 15) {
      forecast = EnhancementPrd.profile(next).forecast(blessing);
    }
    var changedQuests = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        connection, id, target.item(), target.enhancement(), next, questGrades);
    tx.execute("COMMIT");
    return new Attempt(
        target.item(),
        next,
        blessing,
        improved,
        fee,
        target.gold() - fee,
        material.tab(),
        stoneSlot,
        target.wornSlot(),
        forecast,
        changedQuests);
  }

  private record UpgradeTarget(long item, int enhancement, int level, long gold, String wornSlot) {}

  private record EarnedMaterial(long item, int quantity, int tab) {}

  private static UpgradeTarget readTarget(
      Connection connection, long id, int tab, int slot, boolean worn) throws SQLException {
    String target =
        worn
            ? " JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id"
                + " JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC'"
                + " WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1"
            : " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    String projection =
        "SELECT v.id,v.enhance_level,CAST(i.ItemLevel AS INTEGER),"
            + "i.EquipInfo_EquipPart,i.EnhanceInfo_Enable,ch.gold,"
            + (worn ? "m.slot" : "NULL");
    String expireFilter = expireFilter(connection, "v.");
    try (var findCharacterInventory =
        connection.prepareStatement(
            projection
                + " FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id"
                + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
                + target
                + " AND v.stack_count=1"
                + expireFilter)) {
      findCharacterInventory.setLong(1, id);
      findCharacterInventory.setInt(2, tab);
      findCharacterInventory.setInt(3, slot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No eligible equipment");
        }

        long item = rows.getLong(1);
        int enhancement = rows.getInt(2);
        int itemLevel = rows.getInt(3);
        String part = rows.getString(4), flag = rows.getString(5);
        long gold = rows.getLong(6);
        String wornSlot = rows.getString(7);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous equipment location");
        }

        validateEnhanceablePart(part, flag, enhancement);
        return new UpgradeTarget(item, enhancement, itemLevel, gold, wornSlot);
      }
    }
  }

  public static void validateEnhanceablePart(String part, String flag, int enhancement) {
    String normalizedFlag = flag == null ? null : flag.trim();
    if (part == null
        || !Set.of(
                "MAIN_WEAPON",
                "SUB_WEAPON",
                "HEAD",
                "UPPER",
                "LOWER",
                "HAND",
                "FOOT",
                "SHOULDER",
                "BELT",
                "EAR",
                "NECK",
                "FINGER",
                "RING",
                "BRACELET")
            .contains(part)
        || "false".equalsIgnoreCase(normalizedFlag)
        || "0".equals(normalizedFlag)
        || enhancement < 0
        || enhancement >= 20) {
      throw new IllegalArgumentException("Unsupported part or at cap");
    }
  }

  private static EarnedMaterial readMaterial(
      Connection connection, long id, int stoneTab, int stoneSlot, long item) throws SQLException {
    String expireFilter = expireFilter(connection, "");
    boolean unspecified = stoneTab == UNSPECIFIED_TAB;
    String tabPredicate = unspecified ? "tab IN (?,?)" : "tab=?";
    String sql =
        "SELECT id,stack_count,tab FROM character_inventory WHERE character_id=? AND "
            + tabPredicate
            + " AND item_id=? AND slot_index=? AND equipped=0"
            + expireFilter;
    try (var currentFindCharacterInventory = connection.prepareStatement(sql)) {
      currentFindCharacterInventory.setLong(1, id);
      int param = 2;
      if (unspecified) {
        currentFindCharacterInventory.setInt(param++, CONSUME_TAB);
        currentFindCharacterInventory.setInt(param++, MATERIAL_TAB);
      } else {
        currentFindCharacterInventory.setInt(param++, stoneTab);
      }
      currentFindCharacterInventory.setString(param++, MATERIAL);
      currentFindCharacterInventory.setInt(param, stoneSlot);
      try (var currentRows = currentFindCharacterInventory.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("No earned material");
        }

        long stone = currentRows.getLong(1);
        int qty = currentRows.getInt(2);
        int actualTab = currentRows.getInt(3);
        if (currentRows.next() || stone == item || qty < 1) {
          throw new IllegalArgumentException("Invalid material");
        }
        return new EarnedMaterial(stone, qty, actualTab);
      }
    }
  }

  private static String expireFilter(Connection connection, String prefix) throws SQLException {
    if (!TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      return "";
    }
    return " AND (COALESCE(" + prefix + "expire_time,'')='' OR julianday(" + prefix
        + "expire_time)>julianday('now'))";
  }

  private static int misses(Connection connection, long item, long id) throws SQLException {
    try (var findSoloEnhanceBlessing =
        connection.prepareStatement(
            "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?")) {
      findSoloEnhanceBlessing.setLong(1, item);
      findSoloEnhanceBlessing.setLong(2, id);
      try (var localRows = findSoloEnhanceBlessing.executeQuery()) {
        if (localRows.next()) {
          return localRows.getInt(1);
        }
      }
    }
    return 0;
  }

  private static void debitGold(Connection connection, long id, int fee) throws SQLException {
    try (var updateGameCharacter =
        connection.prepareStatement(
            "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?")) {
      updateGameCharacter.setInt(1, fee);
      updateGameCharacter.setLong(2, id);
      updateGameCharacter.setInt(3, fee);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Gold changed");
      }
    }
  }

  private static void consumeMaterial(Connection connection, long id, long stone, int qty)
      throws SQLException {
    try (var deleteCharacterInventory =
        connection.prepareStatement(
            qty == 1
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
                : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?")) {
      deleteCharacterInventory.setLong(1, stone);
      deleteCharacterInventory.setLong(2, id);
      deleteCharacterInventory.setInt(3, qty);
      if (deleteCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Material changed");
      }
    }
  }

  private static void updateEnhancement(Connection connection, long id, long item, int e, int next)
      throws SQLException {
    try (var updateCharacterInventory =
        connection.prepareStatement(
            "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=? AND enhance_level=?")) {
      updateCharacterInventory.setInt(1, next);
      updateCharacterInventory.setLong(2, item);
      updateCharacterInventory.setLong(3, id);
      updateCharacterInventory.setInt(4, e);
      if (updateCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Equipment changed");
      }
    }
  }

  private static void saveBlessing(Connection connection, long id, long item, int blessing)
      throws SQLException {
    try (var insertSoloEnhanceBlessing =
        connection.prepareStatement(
            "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id")) {
      insertSoloEnhanceBlessing.setLong(1, item);
      insertSoloEnhanceBlessing.setLong(2, id);
      insertSoloEnhanceBlessing.setInt(3, blessing);
      if (insertSoloEnhanceBlessing.executeUpdate() != 1) {
        throw new SQLException("Enhancement blessing write failed");
      }
    }
  }
}
