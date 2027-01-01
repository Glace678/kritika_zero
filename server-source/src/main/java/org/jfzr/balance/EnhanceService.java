/* 【模块职责】处理普通装备安全强化；+1 至 +15 与 +15 至 +20 均采用单调递减线性 PRD 与连续硬保底预报。
 * 【上游入口与下游输出】EnhanceSync 接收 0xE61E，主表、强化进度及双录提交后才发布 0x18AE。
 * 【线程模型与不变量】同一 IMMEDIATE 事务先核对所有权再扣费；失败不掉级、不销毁装备，+15~+20 首抽不高于 +14 且不超原版上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更综合成功率须同步校验 EnhancementPrd、ZenithPrdOracle 及高阶单调性回归测试。
 */

package org.jfzr.balance;

import java.sql.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.economy.EconomyTransaction;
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
  private static final int EQUIPMENT_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final Set<String> ENHANCEABLE_PARTS = Set.of(
      "MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
      "SHOULDER", "BELT", "EAR", "NECK", "FINGER", "RING", "BRACELET");
  private static final int[] VANILLA_CHANCE_BPS = {
      10000, 9500, 9000, 8500, 8000, 7000, 6000, 5000, 4000, 3000,
      2000, 1500, 1000, 800, 500, 300, 300, 300, 300, 300
  };
  private static final double[] ARTIFACT_ENHANCE_RATES = {
      1.0, 1.2, 1.4, 1.5, 1.7, 1.9, 2.0, 2.1, 2.2, 2.4, 2.6, 2.7,
      3.7, 4.9, 6.1, 7.3, 9.5, 11.7, 13.9, 16.1, 18.3, 20.5, 22.7, 24.9, 27.0
  };
  private static final long VANILLA_LIGHT_ENHANCE_FEE = 400L;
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
      double vanillaCap = VANILLA_CHANCE_BPS[15 + i] / 10000.0;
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
    if (curEnh < 0 || curEnh >= VANILLA_CHANCE_BPS.length) {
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
        || nextLevel >= VANILLA_CHANCE_BPS.length) {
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
      return new Outcome(curEnh, nextMisses, Math.min(10, nextMisses), false, false);
    }
    boolean downgraded = !hasProtection && curEnh >= 10;
    boolean protectedApplied = hasProtection && curEnh >= 10;
    int nextLevel = downgraded ? curEnh - 1 : curEnh;
    return new Outcome(nextLevel, 0, 0, downgraded, protectedApplied);
  }

  /** Matches resource-minimal/Common/Script/Formula/Enhance.lua + GetPrice.lua + PriceTable.lua. */
  public static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel) {
    return vanillaEnhanceFee(itemLevel, grade, enhanceLevel, 0);
  }

  /** 原版 Enhance.lua 费用公式：覆盖神器/卡塔拉皮斯(15/17/21 且 lv>69)、宠物装备(27..32)与普通装备。 */
  public static int vanillaEnhanceFee(int itemLevel, String grade, int enhanceLevel, int equipPart) {
    String gradeKey = grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
    if ((equipPart == 15 || equipPart == 17 || equipPart == 21) && itemLevel > 69) {
      double enhFactor =
          (enhanceLevel >= 1 && enhanceLevel < ARTIFACT_ENHANCE_RATES.length)
              ? ARTIFACT_ENHANCE_RATES[enhanceLevel]
              : 1.0;
      return Math.max(1, (int) Math.floor(16000.0 * vanillaArtifactGrade(gradeKey) * enhFactor));
    }
    int e = Math.clamp(enhanceLevel, 0, 20);
    if (equipPart >= 27 && equipPart <= 32) {
      double petFee = (8000.0 + 2000.0 * (e + 1)) * vanillaPetGrade(gradeKey);
      return Math.max(1, (int) Math.floor(petFee));
    }
    int lv = Math.clamp(itemLevel, 1, 150);
    double gradeRate = vanillaGradeRate(gradeKey);
    double sellPrice = 1.0;
    if (lv >= 65 && !"RARE".equals(gradeKey)) {
      sellPrice = Math.floor((19.0 * lv) * 2.5 * 1.2);
    }
    double poly = ((double) e * e * e) / 5.0 + 10.0;
    double result = sellPrice / 1.2 * gradeRate / 2.5 * poly * 0.8 * 0.95 * 0.8 * 0.5;
    return Math.max(1, (int) Math.floor(result));
  }

  /** 对齐 Enhance.lua GetLightEnhanceFee 固定返回 400 金币。 */
  public static long vanillaLightEnhanceFee() {
    return VANILLA_LIGHT_ENHANCE_FEE;
  }

  private static double vanillaArtifactGrade(String gradeKey) {
    return switch (gradeKey) {
      case "LOW", "MIDDLE" -> 1.0;
      case "HIGH" -> 1.5;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 2.0;
      case "LEGENDARY" -> 2.5;
      default -> 5.0;
    };
  }

  private static double vanillaPetGrade(String gradeKey) {
    return switch (gradeKey) {
      case "LOW", "MIDDLE", "HIGH" -> 1.0;
      case "RARE", "RARE1", "RARE2", "RARE3" -> 2.0;
      case "LEGENDARY" -> 4.0;
      default -> 8.0;
    };
  }

  public static int equipPartCode(String equipPart) {
    if (equipPart == null || equipPart.isBlank()) {
      return 0;
    }
    String key = equipPart.trim().toUpperCase(Locale.ROOT);
    return switch (key) {
      case "AETHERARTIFACT", "ARTIFACT" -> 15;
      case "CATALAPIS" -> 17;
      case "TALISMAN" -> 21;
      default -> parseNumericEquipPart(key);
    };
  }

  private static int parseNumericEquipPart(String key) {
    if (key.startsWith("PET_")) {
      return 27;
    }
    for (int i = 0; i < key.length(); i++) {
      if (!Character.isDigit(key.charAt(i))) {
        return 0;
      }
    }
    try {
      return Integer.parseInt(key);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static double vanillaGradeRate(String gradeKey) {
    return switch (gradeKey) {
      case "LOW" -> 1.0;
      case "MIDDLE" -> 1.2;
      case "HIGH" -> 1.5;
      case "RARE" -> 2.0;
      case "RARE1" -> 2.1;
      case "RARE2" -> 2.3;
      default -> 2.5;
    };
  }

  /** Reads SDB enhance success rate if present; falls back to strict vanilla rate table without pity. */
  public static int vanillaChanceBps(Connection connection, int curEnh) throws SQLException {
    int level = Math.clamp(curEnh, 0, VANILLA_CHANCE_BPS.length - 1);
    Integer sdbRate = readSdbEnhanceChanceBps(connection, level);
    return sdbRate != null ? sdbRate : VANILLA_CHANCE_BPS[level];
  }

  private static Integer readSdbEnhanceChanceBps(Connection connection, int level) throws SQLException {
    for (String table : java.util.List.of("EnhanceInfo", "ItemEnhanceInfo")) {
      String col = findRateColumn(connection, table);
      if (col == null || !TradeModels.columnExists(connection, table, "EnhanceLevel")) {
        continue;
      }
      String sql = "SELECT " + col + " FROM " + table + " WHERE CAST(EnhanceLevel AS INTEGER)=? LIMIT 1";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setInt(1, level);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            double raw = rs.getDouble(1);
            if (!rs.wasNull() && Double.isFinite(raw) && raw > 0.0) {
              return Math.max(1, EnhanceItemCatalog.rateToBps(col, raw));
            }
          }
        }
      }
    }
    return null;
  }

  static int parseSdbEnhanceChanceBps(double raw, int level) {
    if (!Double.isFinite(raw) || raw < 0.0) {
      throw new IllegalArgumentException(
          "Invalid SDB enhance success rate for level " + level + ": " + raw);
    }
    if (raw == 0.0) {
      return 0;
    }
    double scaled = raw <= 1.0 ? raw * 10000.0 : raw;
    if (scaled >= 10000.0) {
      return 10000;
    }
    return Math.clamp((int) Math.round(scaled), 1, 10000);
  }

  private static String findRateColumn(Connection connection, String table) throws SQLException {
    if (TradeModels.columnExists(connection, table, "SuccessRate")) {
      return "SuccessRate";
    }
    if (TradeModels.columnExists(connection, table, "SuccessProbability")) {
      return "SuccessProbability";
    }
    return null;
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
        || (!worn && tab != EQUIPMENT_TAB)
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

  public static boolean hasPityOrFreshLedger(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "economy_enhance_pity")
        || !TradeModels.tableExists(connection, "economy_ledger_version");
  }

  public static void assertNoActiveTradeEscrow(Connection connection, long characterId)
      throws SQLException {
    if (hasActiveP12TradeEscrow(connection, characterId)) {
      throw new IllegalArgumentException("Active trade escrow blocks enhancement");
    }
    if (hasActiveTradeSession(connection, characterId)) {
      throw new IllegalArgumentException("Active trade session blocks enhancement");
    }
    if (hasHeldTradeEscrowItem(connection, characterId)) {
      throw new IllegalArgumentException("Active trade escrow items block enhancement");
    }
  }

  private static boolean hasActiveP12TradeEscrow(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_trade_escrow")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_trade_escrow"
            + " WHERE state IN ('OPEN','LOCKED') AND (initiator_id=? OR partner_id=?) LIMIT 1";
    return existsByTwoIds(connection, sql, characterId);
  }

  private static boolean hasActiveTradeSession(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_sessions")) {
      return false;
    }
    String statusCol = resolveTradeSessionStatusColumn(connection);
    if (statusCol == null) {
      return false;
    }
    String byIdSql =
        "SELECT 1 FROM trade_sessions WHERE "
            + statusCol
            + " IN ('PENDING','OPEN','FIRST_CONFIRMED') AND (initiator_id=? OR partner_id=?) LIMIT 1";
    if (existsByTwoIds(connection, byIdSql, characterId)) {
      return true;
    }
    if (!TradeModels.columnExists(connection, "trade_sessions", "target_name")
        || !TradeModels.columnExists(connection, "game_character", "name")) {
      return false;
    }
    String byTargetSql =
        "SELECT 1 FROM trade_sessions t JOIN game_character c ON c.id=?"
            + EconomyTransaction.activeCharacterClause(connection, "c")
            + " WHERE t."
            + statusCol
            + "='PENDING' AND TRIM(t.target_name)=TRIM(c.name) LIMIT 1";
    return existsByOneId(connection, byTargetSql, characterId);
  }

  private static String resolveTradeSessionStatusColumn(Connection connection) throws SQLException {
    if (TradeModels.columnExists(connection, "trade_sessions", "status")) {
      return "status";
    }
    if (TradeModels.columnExists(connection, "trade_sessions", "state")) {
      return "state";
    }
    return null;
  }

  private static boolean hasHeldTradeEscrowItem(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_escrow_items")
        || !TradeModels.columnExists(connection, "trade_escrow_items", "owner_id")) {
      return false;
    }
    String sql = "SELECT 1 FROM trade_escrow_items WHERE owner_id=? AND state='HELD' LIMIT 1";
    return existsByOneId(connection, sql, characterId);
  }

  private static boolean existsByOneId(Connection connection, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean existsByTwoIds(Connection connection, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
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
    if (UnifiedGameLedgerRepository.enabled()
        && StockIdentity.hasIdentityColumns(connection)
        && hasPityOrFreshLedger(connection)) {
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

  private boolean rollAttempt(
      Connection connection, boolean soloEnabled, boolean usePrd, int curEnh, int misses)
      throws SQLException {
    if (!soloEnabled) {
      return random.nextInt(10000) < vanillaChanceBps(connection, curEnh);
    }
    if (curEnh < 0 || curEnh >= SoloEconomy.MAX_ENHANCE_LEVEL || misses < 0) {
      throw new IllegalArgumentException(
          "Invalid enhancement state: curEnh=" + curEnh + ", misses=" + misses);
    }
    if (usePrd) {
      return random.nextDouble() < soloPrdChance(curEnh, misses);
    }
    return random.nextInt(10000) < SoloEconomy.enhanceChance(curEnh, misses);
  }

  private record EarnedMaterial(long item, String itemId, int quantity, int tab) {}

  public static String gradeColumnExpr(Connection connection) throws SQLException {
    boolean hasInvGrade = TradeModels.columnExists(connection, "character_inventory", "grade");
    boolean hasItemGrade = TradeModels.columnExists(connection, "ItemInfo", "Grade");
    if (hasInvGrade && hasItemGrade) {
      return "COALESCE(NULLIF(v.grade,''),NULLIF(i.Grade,''),'LOW')";
    }
    if (hasItemGrade) {
      return "COALESCE(NULLIF(i.Grade,''),'LOW')";
    }
    if (hasInvGrade) {
      return "COALESCE(NULLIF(v.grade,''),'LOW')";
    }
    return "'LOW'";
  }

  public static EnhanceTarget readTarget(
      Connection connection, long id, int tab, int slot, boolean worn) throws SQLException {
    if (!worn && tab != EQUIPMENT_TAB) {
      throw new IllegalArgumentException("Unsupported enhance target tab: " + tab);
    }
    String target =
        worn
            ? " JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id"
                + " JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC'"
                + " WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1"
            : " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    String projection =
        "SELECT v.id,v.enhance_level,CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
            + "i.EquipInfo_EquipPart,i.EnhanceInfo_Enable,ch.gold,"
            + (worn ? "m.slot," : "NULL,")
            + gradeColumnExpr(connection);
    String inventoryTabFilter =
        TradeModels.columnExists(connection, "ItemInfo", "InventoryTab")
            ? " AND i.InventoryTab='EQUIPMENT_TAB'"
            : "";
    String expireFilter = expireFilter(connection, "v.");
    try (var findCharacterInventory =
        connection.prepareStatement(
            projection
                + " FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id"
                + EconomyTransaction.activeCharacterClause(connection, "ch")
                + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
                + target
                + inventoryTabFilter
                + " AND v.stack_count=1"
                + expireFilter)) {
      findCharacterInventory.setLong(1, id);
      findCharacterInventory.setInt(2, worn ? tab : EQUIPMENT_TAB);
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
        String grade = rows.getString(8);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous equipment location");
        }

        validateEnhanceablePart(part, flag, enhancement);
        return new EnhanceTarget(item, enhancement, itemLevel, grade, gold, wornSlot, part);
      }
    }
  }

  public static void validateEnhanceablePart(String part, String flag, int enhancement) {
    String normalizedFlag = flag == null ? null : flag.trim();
    if (part == null
        || !ENHANCEABLE_PARTS.contains(part)
        || "false".equalsIgnoreCase(normalizedFlag)
        || "0".equals(normalizedFlag)
        || enhancement < 0
        || enhancement >= 20) {
      throw new IllegalArgumentException("Unsupported part or at cap");
    }
  }

  private static EarnedMaterial readMaterial(
      Connection connection, long id, int materialTab, int stoneSlot, String stoneId,
      EnhanceTarget target) throws SQLException {
    if (materialTab >= 0 && materialTab != CONSUME_TAB && materialTab != MATERIAL_TAB) {
      throw new IllegalArgumentException("Unsupported material tab");
    }
    String tabFilter = materialTab >= 0 ? " AND tab=?" : " AND tab IN (?,?)";
    String sql =
        "SELECT id,item_id,stack_count,tab,item_row_id FROM character_inventory"
            + " WHERE character_id=? AND item_id=?"
            + tabFilter
            + " AND slot_index=? AND equipped=0"
            + expireFilter(connection, "");
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setString(2, stoneId);
      int idx = 3;
      if (materialTab >= 0) {
        ps.setInt(idx++, materialTab);
      } else {
        ps.setInt(idx++, CONSUME_TAB);
        ps.setInt(idx++, MATERIAL_TAB);
      }
      ps.setInt(idx, stoneSlot);
      try (var currentRows = ps.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("No earned material");
        }
        long stone = currentRows.getLong(1);
        String actualItemId = currentRows.getString(2);
        int qty = currentRows.getInt(3);
        int stoneTab = currentRows.getInt(4);
        long itemRowId = currentRows.getLong(5);
        if (currentRows.next() || stone == target.item() || qty < 1) {
          throw new IllegalArgumentException("Invalid material");
        }
        if (!isEnhanceStone(
            connection, itemRowId, actualItemId, target.itemLevel(), target.equipPart())) {
          throw new IllegalArgumentException("Unsupported enhance stone: " + actualItemId);
        }
        return new EarnedMaterial(stone, actualItemId, qty, stoneTab);
      }
    }
  }

  private static final Set<String> PROTECTION_EFFECTS =
      Set.of(
          "ENHANCE_PROTECT",
          "ENHANCE_DESTROY_SHIELD",
          "PREVENT_ENHANCE_DESTROY",
          "PREVENT_ENHANCE_DOWNGRADE",
          "ENHANCE_FUSE",
          "ENHANCE_SHIELD",
          "PROTECT_ENHANCE",
          "ENHANCE_PREVENT_DESTROY");

  private static final Set<String> RUNE_EFFECTS =
      Set.of(
          "ENHANCE_RUNE",
          "ENHANCE_LUCKY_RUNE",
          "ENHANCE_ADD_RATE",
          "ENHANCE_SUCCESS_RATE",
          "INCREASE_ENHANCE_RATE",
          "ENHANCE_BONUS_RATE",
          "LUCKY_RUNE");

  private static final List<String> BONUS_RATE_KEYS =
      List.of(
          "bonusbps",
          "successratebps",
          "addsuccessrate",
          "successrate",
          "bonusrate",
          "enhancerate",
          "increaserate",
          "addrate");

  private static final List<String> PROTECTION_PARAM_KEYS =
      List.of(
          "preventdestroy",
          "preventdowngrade",
          "protectenhance",
          "enhanceprotect",
          "destroyshield");

  private record GuardItemMeta(
      String tab, String equipPart, String effect, Map<String, String> params, String levelRange) {}

  // C01 boundary fail-closed pre-guard; TODO(post-C01): sync fail-closed range/part guards
  // and MATERIAL_TAB support into EnhanceItemCatalog.java once outside C01 file boundary.
  public static boolean isEnhanceStone(
      Connection conn, long itemRowId, String itemId, int targetItemLevel, String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    GuardItemMeta meta = readGuardItemMeta(conn, itemRowId, itemId, false);
    if (meta != null && !passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)) {
      return false;
    }
    return EnhanceItemCatalog.isEnhanceStone(
        conn, itemRowId, itemId, targetItemLevel, targetEquipPart);
  }

  // C01 boundary fail-closed pre-guard allowing CONSUME_TAB and MATERIAL_TAB lucky runes.
  // TODO(post-C01): sync fail-closed range/part guards and MATERIAL_TAB support into EnhanceItemCatalog.java.
  public static int resolveRuneBonusBps(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return 0;
    }
    GuardItemMeta meta = readGuardItemMeta(conn, itemRowId, itemId, true);
    if (meta == null) {
      return EnhanceItemCatalog.runeBonusBps(itemId);
    }
    if (!passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesStrictEnhanceRange(meta.params(), curEnh)) {
      return 0;
    }
    if (!"MATERIAL_TAB".equals(meta.tab())) {
      return EnhanceItemCatalog.runeBonusBps(
          conn, itemRowId, itemId, targetItemLevel, curEnh, targetEquipPart);
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      if (!RUNE_EFFECTS.contains(meta.effect())) {
        return 0;
      }
      int sdbBps = parseGuardBonusBps(meta.params());
      return sdbBps > 0 ? sdbBps : EnhanceItemCatalog.runeBonusBps(itemId);
    }
    if (hasGuardProtectionParam(meta.params()) || meta.params().containsKey("itempackageid")) {
      return 0;
    }
    int sdbBps = parseGuardBonusBps(meta.params());
    return sdbBps > 0 ? sdbBps : EnhanceItemCatalog.runeBonusBps(itemId);
  }

  // C01 boundary fail-closed pre-guard allowing CONSUME_TAB and MATERIAL_TAB protection fuses.
  // TODO(post-C01): sync fail-closed range/part guards and MATERIAL_TAB support into EnhanceItemCatalog.java.
  public static boolean resolveProtectionItem(
      Connection conn,
      long itemRowId,
      String itemId,
      int targetItemLevel,
      int curEnh,
      String targetEquipPart)
      throws SQLException {
    if (itemId == null || itemId.isBlank() || targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    GuardItemMeta meta = readGuardItemMeta(conn, itemRowId, itemId, true);
    if (meta == null) {
      return EnhanceItemCatalog.isProtectionItem(itemId);
    }
    if (!passesCommonMetaGuard(meta, targetItemLevel, targetEquipPart)
        || !matchesStrictEnhanceRange(meta.params(), curEnh)) {
      return false;
    }
    if (!"MATERIAL_TAB".equals(meta.tab())) {
      return EnhanceItemCatalog.isProtectionItem(
          conn, itemRowId, itemId, targetItemLevel, curEnh, targetEquipPart);
    }
    if (!meta.effect().isEmpty() && !"NONE".equals(meta.effect())) {
      return PROTECTION_EFFECTS.contains(meta.effect());
    }
    if (hasGuardProtectionParam(meta.params())) {
      return true;
    }
    if (parseGuardBonusBps(meta.params()) > 0 || meta.params().containsKey("itempackageid")) {
      return false;
    }
    return EnhanceItemCatalog.isProtectionItem(itemId);
  }

  private static boolean passesCommonMetaGuard(
      GuardItemMeta meta, int targetItemLevel, String targetEquipPart) {
    if (!meta.equipPart().isEmpty()) {
      return false;
    }
    if (!meta.tab().isEmpty()
        && !"CONSUME_TAB".equals(meta.tab())
        && !"MATERIAL_TAB".equals(meta.tab())) {
      return false;
    }
    if (!matchesStrictRange(meta.levelRange(), targetItemLevel)) {
      return false;
    }
    String partRule =
        meta.params().getOrDefault("targetequippart", meta.params().getOrDefault("equippart", ""));
    return matchesStrictEquipPart(partRule, targetEquipPart);
  }

  static boolean matchesStrictRange(String rawRange, int value) {
    if (rawRange == null || rawRange.isBlank()) {
      return true;
    }
    String cleaned = rawRange.trim().replace("(", "").replace(")", "").replace(" ", "");
    if (cleaned.isEmpty()) {
      return false;
    }
    String[] parts = cleaned.split("[,~\\-]", -1);
    if (parts.length == 1) {
      return parseSingleRangeValue(parts[0], value);
    }
    if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
      return false;
    }
    try {
      int min = Integer.parseInt(parts[0]);
      int max = Integer.parseInt(parts[1]);
      if (min < 0 || max < 0 || (max > 0 && min > max)) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      return value >= min && (max <= 0 || value <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean parseSingleRangeValue(String token, int value) {
    try {
      int exact = Integer.parseInt(token);
      return exact >= 0 && value == exact;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean matchesStrictEnhanceRange(Map<String, String> params, int curEnh) {
    String range =
        params.getOrDefault(
            "enhancelevelrange",
            params.getOrDefault("targetenhancelevel", params.getOrDefault("limitenhancelevel", "")));
    if (!range.isEmpty() && !matchesStrictRange(range, curEnh)) {
      return false;
    }
    String minStr = params.getOrDefault("minenhancelevel", "");
    String maxStr = params.getOrDefault("maxenhancelevel", "");
    if (minStr.isEmpty() && maxStr.isEmpty()) {
      return true;
    }
    try {
      int min = minStr.isEmpty() ? 0 : Integer.parseInt(minStr);
      int max = maxStr.isEmpty() ? 0 : Integer.parseInt(maxStr);
      if (min < 0 || max < 0 || (max > 0 && min > max)) {
        return false;
      }
      if (min == 0 && max == 0) {
        return true;
      }
      return curEnh >= min && (max <= 0 || curEnh <= max);
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private static boolean matchesStrictEquipPart(String allowedPart, String targetEquipPart) {
    if (targetEquipPart == null || targetEquipPart.isBlank()) {
      return false;
    }
    if (allowedPart == null
        || allowedPart.isBlank()
        || "ALL".equalsIgnoreCase(allowedPart.trim())) {
      return true;
    }
    String normTarget = targetEquipPart.trim().toUpperCase(Locale.ROOT);
    for (String part : allowedPart.split("[,;/]")) {
      if (normTarget.equals(part.trim().toUpperCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private static GuardItemMeta readGuardItemMeta(
      Connection conn, long itemRowId, String itemId, boolean fallbackById) throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "ItemInfo")) {
      return null;
    }
    boolean hasId = TradeModels.columnExists(conn, "ItemInfo", "Id");
    String cols =
        colOrEmpty(conn, "InventoryTab")
            + "," + colOrEmpty(conn, "EquipInfo_EquipPart")
            + "," + colOrEmpty(conn, "UsableInfo_UseEffect")
            + "," + colOrEmpty(conn, "UsableInfo_Params_key")
            + "," + colOrEmpty(conn, "UsableInfo_Params_value")
            + "," + colOrEmpty(conn, "UsableInfo_TargetLimitItemLevel");
    String where = hasId ? "row_id=? AND Id=? LIMIT 1" : "row_id=? LIMIT 1";
    GuardItemMeta byRow =
        queryGuardItemMeta(conn, "SELECT " + cols + " FROM ItemInfo WHERE " + where, itemRowId, hasId ? itemId : null);
    if (byRow != null || !fallbackById || !hasId) {
      return byRow;
    }
    return queryGuardItemMeta(
        conn, "SELECT " + cols + " FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1", -1L, itemId);
  }

  private static String colOrEmpty(Connection conn, String column) throws SQLException {
    return TradeModels.columnExists(conn, "ItemInfo", column) ? "COALESCE(" + column + ",'')" : "''";
  }

  private static GuardItemMeta queryGuardItemMeta(
      Connection conn, String sql, long rowId, String itemId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (rowId >= 0) {
        ps.setLong(idx++, rowId);
      }
      if (itemId != null) {
        ps.setString(idx, itemId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuardItemMeta(
            rs.getString(1).trim().toUpperCase(Locale.ROOT),
            rs.getString(2).trim(),
            rs.getString(3).trim().toUpperCase(Locale.ROOT),
            parseGuardParams(rs.getString(4), rs.getString(5)),
            rs.getString(6).trim());
      }
    }
  }

  private static Map<String, String> parseGuardParams(String keys, String values) {
    if (keys == null || keys.isBlank()) {
      return Map.of();
    }
    String[] keyArr = keys.split("\\|", -1);
    String[] valArr = values == null ? new String[0] : values.split("\\|", -1);
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < keyArr.length; i++) {
      String k = keyArr[i].trim().toLowerCase(Locale.ROOT);
      if (!k.isEmpty()) {
        map.put(k, i < valArr.length ? valArr[i].trim() : "");
      }
    }
    return map;
  }

  private static boolean hasGuardProtectionParam(Map<String, String> params) {
    for (String key : PROTECTION_PARAM_KEYS) {
      String val = params.get(key);
      if (val != null && !val.isEmpty() && !"false".equalsIgnoreCase(val) && !"0".equals(val)) {
        return true;
      }
    }
    return false;
  }

  private static int parseGuardBonusBps(Map<String, String> params) {
    for (String key : BONUS_RATE_KEYS) {
      String raw = params.get(key);
      if (raw == null || raw.isEmpty()) {
        continue;
      }
      try {
        double val = Double.parseDouble(raw);
        if (val <= 0.0) {
          return 0;
        }
        if (key.endsWith("bps") || val > 100.0) {
          return (int) Math.min(10000L, Math.round(val));
        }
        double scaled = val <= 1.0 ? val * 10000.0 : val * 100.0;
        return (int) Math.min(10000L, Math.round(scaled));
      } catch (NumberFormatException ex) {
        return 0;
      }
    }
    return 0;
  }

  public static boolean isOfficialEnhanceStoneId(String itemId) {
    return EnhanceItemCatalog.isOfficialEnhanceStoneId(itemId);
  }

  public static String expireFilter(Connection connection, String prefix) throws SQLException {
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

  private static void execOneUpdate(
      Connection connection, String sql, String err, boolean sqlEx, Object... args)
      throws SQLException {
    try (var ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      if (ps.executeUpdate() != 1) {
        if (sqlEx) {
          throw new SQLException(err);
        }
        throw new IllegalStateException(err);
      }
    }
  }

  private static void debitGold(Connection connection, long id, int fee) throws SQLException {
    execOneUpdate(
        connection,
        "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?"
            + EconomyTransaction.activeCharacterClause(connection, ""),
        "Gold changed", false, fee, id, fee);
  }

  private static void consumeMaterial(Connection connection, long id, long stone, int qty)
      throws SQLException {
    String sql = qty == 1
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?";
    execOneUpdate(connection, sql, "Material changed", false, stone, id, qty);
  }

  private static void updateEnhancement(Connection connection, long id, long item, int e, int next)
      throws SQLException {
    execOneUpdate(
        connection,
        "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=? AND enhance_level=?",
        "Equipment changed", false, next, item, id, e);
  }

  private static void saveBlessing(Connection connection, long id, long item, int blessing)
      throws SQLException {
    execOneUpdate(
        connection,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        "Enhancement blessing write failed", true, item, id, blessing);
  }
}
