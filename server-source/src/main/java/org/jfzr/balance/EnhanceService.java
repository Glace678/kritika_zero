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
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.zenith.EnhancementJournal;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * Solo normal weapon/armor only; no destruction, hidden level loss, or cash catalysts. A complete
 * operation is one SQLite transaction; item identity and ownership are re-read after the write
 * lock.
 */
public final class EnhanceService {
  public static final String MATERIAL = "Event_Bind_EnhanceStone";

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

  private static final Set<String> ENHANCEABLE_PARTS = Set.of(
      "MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
      "SHOULDER", "BELT", "EAR", "NECK", "FINGER", "RING", "BRACELET");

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

  public Attempt apply(long id, int tab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, tab, slot, stoneSlot, stoneId, false);
  }

  /**
   * A worn and a bag item can have the same numeric slot. The caller must explicitly resolve a
   * proven source namespace.
   */
  public Attempt applyWorn(long id, int equipTab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, equipTab, slot, stoneSlot, stoneId, true);
  }

  private Attempt apply(long id, int tab, int slot, int stoneSlot, String stoneId, boolean worn)
      throws SQLException {
    if (!db.solo().enabled()
        || id < 1
        || tab < 0
        || slot < 0
        || stoneSlot < 0
        || !MATERIAL.equals(stoneId)) {
      throw new IllegalArgumentException("Unsupported local enhancement selection");
    }

    try (var connection = db.open();
        var tx = connection.createStatement()) {
      return applyTransaction(connection, tx, id, tab, slot, stoneSlot, worn);
    }
  }

  private Attempt applyTransaction(Connection connection, Statement tx, long id, int tab,
      int slot, int stoneSlot, boolean worn) throws SQLException {
    tx.execute("BEGIN IMMEDIATE");
    try {
      return applyLocked(connection, tx, id, tab, slot, stoneSlot, worn);
    } catch (Exception failure) {
      TransactionRollback.statement(tx, failure);
      if (failure instanceof BusinessRejectionException) {
        throw new IllegalArgumentException("Stock identity rejected", failure);
      }
      throw failure;
    }
  }

  private Attempt applyLocked(
      Connection connection, Statement tx, long id, int tab, int slot, int stoneSlot, boolean worn)
      throws SQLException {
    UpgradeTarget target = readTarget(connection, id, tab, slot, worn);
    EarnedMaterial material = readMaterial(connection, id, stoneSlot, target.item());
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
    } else {
      verifyLegacySettlement(connection, id, target, material, next, fee);
    }
    EnhancementPrd.Forecast forecast = failureForecast(journal, improved, next, blessing);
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

  private static EnhancementPrd.Forecast failureForecast(
      EnhancementJournal journal, boolean improved, int next, int blessing) {
    if (journal == null || improved || next >= 15) {
      return null;
    }
    return EnhancementPrd.profile(next).forecast(blessing);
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
    try (var findCharacterInventory =
        connection.prepareStatement(
            projection
                + " FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id"
                + " JOIN ItemInfo i ON i.row_id=v.item_row_id"
                + target
                + " AND v.stack_count=1")) {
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

  private static void validateEnhanceablePart(String part, String flag, int enhancement) {
    if (part == null
        || !ENHANCEABLE_PARTS.contains(part)
        || "false".equalsIgnoreCase(flag)
        || "0".equals(flag)
        || enhancement < 0
        || enhancement >= 20) {
      throw new IllegalArgumentException("Unsupported part or at cap");
    }
  }

  private static EarnedMaterial readMaterial(
      Connection connection, long id, int stoneSlot, long item) throws SQLException {
    try (var currentFindCharacterInventory =
        connection.prepareStatement(
            "SELECT id,stack_count,tab FROM character_inventory WHERE character_id=? AND item_id=? AND slot_index=? AND equipped=0")) {
      currentFindCharacterInventory.setLong(1, id);
      currentFindCharacterInventory.setString(2, MATERIAL);
      currentFindCharacterInventory.setInt(3, stoneSlot);
      try (var currentRows = currentFindCharacterInventory.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("No earned material");
        }

        long stone = currentRows.getLong(1);
        int qty = currentRows.getInt(2);
        int stoneTab = currentRows.getInt(3);
        if (currentRows.next() || stone == item || qty < 1) {
          throw new IllegalArgumentException("Invalid material");
        }
        return new EarnedMaterial(stone, qty, stoneTab);
      }
    }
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
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=?"
                : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?")) {
      deleteCharacterInventory.setLong(1, stone);
      deleteCharacterInventory.setLong(2, id);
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
        throw new SQLException("Enhancement blessing was not written");
      }
    }
    verifyBlessing(connection, id, item, blessing);
  }

  private static void verifyBlessing(Connection connection, long owner, long item, int blessing)
      throws SQLException {
    try (var read = connection.prepareStatement(
        "SELECT 1 FROM solo_enhance_blessing WHERE instance_id=? AND character_id=? AND misses=?")) {
      read.setLong(1, item);
      read.setLong(2, owner);
      read.setInt(3, blessing);
      try (var rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Enhancement blessing was not persisted");
        }
      }
    }
  }

  // The normal journal validates these same stock receipts itself. The ordinary
  // legacy path needs an equivalent check at its own transaction boundary.
  private static void verifyLegacySettlement(Connection connection, long owner,
      UpgradeTarget target, EarnedMaterial material, int level, int fee) throws SQLException {
    String sql = """
        SELECT ch.gold,v.enhance_level,m.id,m.character_id,m.stack_count
        FROM game_character ch
        JOIN character_inventory v ON v.character_id=ch.id AND v.id=?
        LEFT JOIN character_inventory m ON m.id=?
        WHERE ch.id=?
        """;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, target.item());
      read.setLong(2, material.item());
      read.setLong(3, owner);
      try (var row = read.executeQuery()) {
        if (!row.next() || row.getLong(1) != target.gold() - fee || row.getInt(2) != level
            || !legacyMaterialMatches(row, owner, material)) {
          throw new SQLException("Divergent enhancement receipt");
        }
      }
    }
  }

  private static boolean legacyMaterialMatches(ResultSet row, long owner, EarnedMaterial material)
      throws SQLException {
    if (material.quantity() == 1) {
      return row.getObject(3) == null;
    }
    return row.getLong(3) == material.item() && row.getLong(4) == owner
        && row.getInt(5) == material.quantity() - 1;
  }
}
