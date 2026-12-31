/* 【模块职责】处理普通装备安全强化；+1 至 +15 与 +15 至 +20 均采用单调递减线性 PRD 与连续硬保底预报。
 * 【上游入口与下游输出】EnhanceSync 接收 0xE61E，主表、强化进度及双录提交后才发布 0x18AE。
 * 【线程模型与不变量】同一 IMMEDIATE 事务先核对所有权再扣费；失败不掉级、不销毁装备，+15~+20 首抽不高于 +14 且不超原版上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更综合成功率须同步校验 EnhancementPrd、ZenithPrdOracle 及高阶单调性回归测试。
 */

package org.jfzr.balance;

import java.sql.*;
import org.jfzr.balance.EnhancementInventory.EarnedMaterial;
import static org.jfzr.balance.EnhancementInventory.*;
import static org.jfzr.balance.VanillaEnhancement.equipPartCode;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.TradeModels;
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
  private static final EnhancementPrd.Profile[] HIGH_TIER_PRD_PROFILES = buildHighTierPrdProfiles();

  private static EnhancementPrd.Profile[] buildHighTierPrdProfiles() {
    int count = SoloEconomy.MAX_ENHANCE_LEVEL - SoloEconomy.HIGH_TIER_MIN_LEVEL;
    EnhancementPrd.Profile[] profiles = new EnhancementPrd.Profile[count];
    for (int i = 0; i < count; i++) {
      SoloEconomy.HighTierPrdProfile p =
          SoloEconomy.highTierPrdProfile(SoloEconomy.HIGH_TIER_MIN_LEVEL + i);
      profiles[i] = new EnhancementPrd.Profile(p.target(), p.cap(), p.slope());
    }
    return profiles;
  }

  /** Unified solo PRD profile covering +0..+19 without modifying EnhancementPrd (+0..+14). */
  public static EnhancementPrd.Profile soloPrdProfile(int curEnh) {
    if (curEnh < 0 || curEnh >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException("Unsupported enhancement level for PRD: " + curEnh);
    }
    if (curEnh < SoloEconomy.HIGH_TIER_MIN_LEVEL) {
      return EnhancementPrd.profile(curEnh);
    }
    return HIGH_TIER_PRD_PROFILES[curEnh - SoloEconomy.HIGH_TIER_MIN_LEVEL];
  }

  public static double soloPrdChance(int curEnh, int misses) {
    return soloPrdProfile(curEnh).chance(misses);
  }

  public static int soloPrdChanceBps(int curEnh, int misses) {
    return soloPrdProfile(curEnh).forecast(misses).chanceBps();
  }
  private static final EnhancementPrd.Profile[] HIGH_TIER_PROFILES = buildHighTierProfiles();

  public record Outcome(
      int nextLevel, int blessing, int legacyBlessing, boolean downgraded, boolean protectedApplied) {}

  public record EnhanceTarget(
      long item, int enhancement, int itemLevel, String grade, long gold, String wornSlot, String equipPart) {}

  public static int reportedBlessing(Outcome outcome, boolean hasJournal) {
    return hasJournal ? outcome.blessing() : outcome.legacyBlessing();
  }

  public record RollResult(boolean improved, int chanceBps) {}

  private static EnhancementPrd.Profile[] buildHighTierProfiles() {
    double[] targets = {0.030, 0.025, 0.020, 0.017, 0.015};
    int[] caps = {48, 58, 72, 85, 96};
    EnhancementPrd.Profile[] profiles = new EnhancementPrd.Profile[targets.length];
    for (int i = 0; i < targets.length; i++) {
      double vanillaCap = VanillaEnhancement.baseChance(15 + i) / 10000.0;
      double target = Math.min(vanillaCap, targets[i]);
      profiles[i] = new EnhancementPrd.Profile(target, caps[i], EnhancementPrd.solve(target, caps[i]));
    }
    return profiles;
  }

  private static EnhancementPrd.Profile soloProfile(int curEnh) {
    return curEnh < 15 ? EnhancementPrd.profile(curEnh) : HIGH_TIER_PROFILES[curEnh - 15];
  }

  /** Unified solo enhance success chance in basis points for +0..+19 (shared by bare and rune paths). */
  public static int resolveSoloEnhanceChanceBps(
      int curEnh, int misses, int runeBonusBps, boolean usePrd) {
    if (curEnh < 0 || curEnh >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException("Unsupported enhance level: " + curEnh);
    }
    if (misses < 0) {
      throw new IllegalArgumentException("Negative miss count");
    }
    int bonus = Math.max(0, runeBonusBps);
    if (!usePrd && curEnh < 15) {
      return (int) Math.clamp((long) SoloEconomy.enhanceChance(curEnh, misses) + bonus, 1L, 10000L);
    }
    double chance = Math.min(1.0, soloProfile(curEnh).chance(misses) + bonus / 10000.0);
    return (int) Math.clamp(Math.round(chance * 10000.0), 1L, 10000L);
  }

  /** Unified solo pity forecast for +0..+19 failures when unified ledger PRD is active. */
  public static EnhancementPrd.Forecast resolveSoloForecast(
      boolean soloEnabled,
      boolean usePrd,
      int nextLevel,
      int blessing,
      boolean improved,
      boolean downgraded) {
    if (!soloEnabled
        || !usePrd
        || improved
        || downgraded
        || nextLevel < 0
        || nextLevel >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      return null;
    }
    return soloProfile(nextLevel).forecast(blessing);
  }

  /** Unified enhancement roll for solo and vanilla modes, with optional lucky rune bonus. */
  public static RollResult rollEnhanceOutcome(
      Connection connection,
      boolean soloEnabled,
      boolean usePrd,
      int curEnh,
      int misses,
      int runeBonusBps,
      RandomGenerator rng)
      throws SQLException {
    int bonus = Math.max(0, runeBonusBps);
    if (!soloEnabled) {
      int chanceBps = (int) Math.clamp((long) vanillaChanceBps(connection, curEnh) + bonus, 1L, 10000L);
      return new RollResult(rng.nextInt(10000) < chanceBps, chanceBps);
    }
    int chanceBps = resolveSoloEnhanceChanceBps(curEnh, misses, bonus, usePrd);
    if (usePrd || curEnh >= 15) {
      double chance = Math.min(1.0, soloProfile(curEnh).chance(misses) + bonus / 10000.0);
      return new RollResult(rng.nextDouble() < chance, chanceBps);
    }
    return new RollResult(rng.nextInt(10000) < chanceBps, chanceBps);
  }

  /** Shared settlement policy for bare and rune enhancement in solo and vanilla modes. */
  public static Outcome settleOutcome(
      boolean soloEnabled, int curEnh, int misses, boolean improved, boolean hasProtection) {
    if (improved) {
      return new Outcome(curEnh + 1, 0, 0, false, false);
    }
    if (soloEnabled) {
      int baseMisses = Math.max(0, misses);
      int nextMisses = baseMisses == Integer.MAX_VALUE ? Integer.MAX_VALUE : baseMisses + 1;
      return new Outcome(curEnh, nextMisses, Math.min(10, nextMisses), false, hasProtection);
    }
    boolean downgraded = !hasProtection && curEnh >= 10;
    int nextLevel = downgraded ? curEnh - 1 : curEnh;
    return new Outcome(nextLevel, 0, 0, downgraded, hasProtection);
  }

  /** Matches resource-minimal/Common/Script/Formula/Enhance.lua + GetPrice.lua + PriceTable.lua. */
  public static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel) {
    return VanillaEnhancement.vanillaEnhanceFee(itemLevel, grade, enhanceLevel);
  }

  public static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel, int equipPart) {
    return VanillaEnhancement.vanillaEnhanceFee(itemLevel, grade, enhanceLevel, equipPart);
  }

  public static long vanillaLightEnhanceFee() {
    return VanillaEnhancement.vanillaLightEnhanceFee();
  }

  public static int vanillaChanceBps(Connection connection, int curEnh) throws SQLException {
    return VanillaEnhancement.vanillaChanceBps(connection, curEnh);
  }

  static int parseSdbEnhanceChanceBps(double raw, int level) {
    return VanillaEnhancement.parseSdbEnhanceChanceBps(raw, level);
  }

  public record Attempt(
      long item, int level, int losses, boolean improved, int fee, long gold,
      int materialTab, int materialSlot, String wornSlot,
      EnhancementPrd.Forecast forecast, java.util.Set<String> changedQuests, boolean downgraded) {
    public Attempt(
        long item, int level, int losses, boolean improved, int fee, long gold, int materialTab,
        int materialSlot, String wornSlot, EnhancementPrd.Forecast forecast,
        java.util.Set<String> changedQuests) {
      this(item, level, losses, improved, fee, gold, materialTab, materialSlot, wornSlot,
          forecast, changedQuests, false);
    }
    public Attempt(
        long item, int level, int losses, boolean improved, int fee, long gold, int materialTab,
        int materialSlot, String wornSlot, EnhancementPrd.Forecast forecast) {
      this(item, level, losses, improved, fee, gold, materialTab, materialSlot, wornSlot,
          forecast, java.util.Set.of(), false);
    }
    public Attempt(
        long item, int level, int losses, boolean improved, int fee, long gold,
        int materialTab, int materialSlot, String wornSlot) {
      this(item, level, losses, improved, fee, gold, materialTab, materialSlot, wornSlot,
          null, java.util.Set.of(), false);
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

  public Attempt apply(long id, int tab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, tab, slot, -1, stoneSlot, stoneId, false);
  }

  public Attempt apply(
      long id, int tab, int slot, int materialTab, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, tab, slot, materialTab, stoneSlot, stoneId, false);
  }

  /**
   * A worn and a bag item can have the same numeric slot. The caller must explicitly resolve a
   * proven source namespace.
   */
  public Attempt applyWorn(long id, int equipTab, int slot, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, equipTab, slot, -1, stoneSlot, stoneId, true);
  }

  public Attempt applyWorn(
      long id, int equipTab, int slot, int materialTab, int stoneSlot, String stoneId)
      throws SQLException {
    return apply(id, equipTab, slot, materialTab, stoneSlot, stoneId, true);
  }

  private Attempt apply(
      long id, int tab, int slot, int materialTab, int stoneSlot, String stoneId, boolean worn)
      throws SQLException {
    if (id < 1
        || tab < 0
        || (!worn && tab != EnhancementInventory.EQUIPMENT_TAB)
        || slot < 0
        || stoneSlot < 0
        || stoneId == null
        || stoneId.isBlank()) {
      throw new IllegalArgumentException("Unsupported local enhancement selection");
    }
    try (var connection = db.open();
        var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        return applyLocked(connection, tx, id, tab, slot, materialTab, stoneSlot, stoneId, worn);
      } catch (Exception ex) {
        TransactionRollback.statement(tx, ex);
        if (ex instanceof BusinessRejectionException) {
          throw new IllegalArgumentException("Stock identity rejected", ex);
        }
        throw ex;
      }
    }
  }

  public static void assertNoActiveTradeEscrow(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_trade_escrow")) {
      return;
    }
    String sql =
        "SELECT 1 FROM p12_trade_escrow"
            + " WHERE state IN ('OPEN','LOCKED') AND (initiator_id=? OR partner_id=?) LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalArgumentException("Active trade escrow blocks enhancement");
        }
      }
    }
  }

  private Attempt applyLocked(
      Connection connection,
      Statement tx,
      long id,
      int tab,
      int slot,
      int materialTab,
      int stoneSlot,
      String stoneId,
      boolean worn)
      throws SQLException {
    assertNoActiveTradeEscrow(connection, id);
    boolean soloEnabled = db.solo().enabled();
    EnhanceTarget target = readTarget(connection, id, tab, slot, worn);
    EarnedMaterial material =
        readMaterial(connection, id, materialTab, stoneSlot, stoneId, target);
    int misses = misses(connection, target.item(), id);
    int fee = soloEnabled
        ? SoloEconomy.enhanceFee(target.itemLevel(), target.enhancement())
        : vanillaEnhanceFee(
            target.itemLevel(), target.grade(), target.enhancement(), equipPartCode(target.equipPart()));
    if (target.gold() < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }
    EnhancementJournal journal = null;
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      journal =
          new EnhancementJournal(
              connection,
              id,
              target.item(),
              material.item(),
              material.itemId(),
              material.quantity(),
              java.util.List.of());
      misses = journal.prior(target.enhancement(), misses);
    }
    boolean improved =
        rollEnhanceOutcome(connection, soloEnabled, journal != null, target.enhancement(), misses, 0, random)
            .improved();
    Outcome outcome = settleOutcome(soloEnabled, target.enhancement(), misses, improved, false);
    debitGold(connection, id, fee);
    consumeMaterial(connection, id, material.item(), material.quantity());
    updateEnhancement(connection, id, target.item(), target.enhancement(), outcome.nextLevel());
    saveBlessing(connection, id, target.item(), outcome.legacyBlessing());
    if (journal != null) {
      journal.apply(outcome.nextLevel(), outcome.blessing(), fee, target.gold() - fee);
    } else {
      verifyLegacySettlement(connection, id, target, material, outcome.nextLevel(), fee);
    }
    EnhancementPrd.Forecast forecast =
        resolveSoloForecast(
            soloEnabled, journal != null, outcome.nextLevel(), outcome.blessing(), improved, outcome.downgraded());
    var changedQuests = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        connection, id, target.item(), target.enhancement(), outcome.nextLevel(), questGrades);
    tx.execute("COMMIT");
    int reportedLosses = reportedBlessing(outcome, journal != null);
    return new Attempt(
        target.item(), outcome.nextLevel(), reportedLosses, improved, fee, target.gold() - fee,
        material.tab(), stoneSlot, target.wornSlot(), forecast, changedQuests, outcome.downgraded());
  }


  public static String gradeColumnExpr(Connection connection) throws SQLException {
    return EnhancementInventory.gradeColumnExpr(connection);
  }

  public static EnhanceTarget readTarget(
      Connection connection, long id, int tab, int slot, boolean worn) throws SQLException {
    return EnhancementInventory.readTarget(connection, id, tab, slot, worn);
  }

  public static void validateEnhanceablePart(String part, String flag, int enhancement) {
    EnhancementInventory.validateEnhanceablePart(part, flag, enhancement);
  }

  public static boolean isEnhanceStone(
      Connection conn, long itemRowId, String itemId, int targetItemLevel, String targetEquipPart)
      throws SQLException {
    return EnhanceConsumables.isEnhanceStone(conn, itemRowId, itemId, targetItemLevel, targetEquipPart);
  }

  public static int resolveRuneBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    return EnhanceConsumables.resolveRuneBonusBps(conn, itemRowId, itemId, targetItemLevel, curEnh, targetEquipPart);
  }

  public static boolean resolveProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    return EnhanceConsumables.resolveProtectionItem(conn, itemRowId, itemId, targetItemLevel, curEnh, targetEquipPart);
  }

  static boolean matchesStrictRange(String rawRange, int value) {
    return EnhanceConsumables.matchesStrictRange(rawRange, value);
  }

  public static boolean isOfficialEnhanceStoneId(String itemId) {
    return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
  }

  public static String expireFilter(Connection connection, String prefix) throws SQLException {
    return EnhancementInventory.expireFilter(connection, prefix);
  }

}
