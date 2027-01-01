// 【模块职责】验证 L011 多槽灵魂装备页、同系列唯一性守卫、套装共鸣、版本化缓存失效与零误差战力增量闭环。
// 【上下游】在隔离临时 SQLite 与最小公式资源目录中驱动 L011SoulEquipSetStore、L011SoulPassiveBonusEngine、L011SoulBonusCache、PlayerStatusCalculator 与 StageCombatPowerCalculator。
// 【线程模型与不变量】单线程隔离临时库，不触碰生产库；校验属性增量与面板战力误差严格为 0，结束后清理临时目录。
// 【安全修改指南】先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译运行本测试类。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l011.L011SoulBonusCache;
import org.jfzr.expansion.l011.L011SoulEquipSetStore;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;

public final class L011SoulEquipResonanceAndCombatPowerTest {
  private static final long ACCOUNT_ID = 1L;
  private static final long OWNER_ID = 101L;
  private static final String CLASS_CODE = "WARRIOR";
  private static final int CHAR_LEVEL = 60;
  private static final double EPS = 1e-9;

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private L011SoulEquipResonanceAndCombatPowerTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkApprox(double actual, double expected, String message) {
    if (Math.abs(actual - expected) > EPS) {
      throw new AssertionError(
          "FAIL: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
    assertions++;
  }

  private static void rejects(Action action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + message + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + message);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-soul-test-");
    try {
      Path resRoot = prepareMinimalResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l011.db").toString();
      SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 1, 0);
      try (Database db = new Database(dbPath, solo)) {
        seedFixture(db);
        L011SoulBonusCache.invalidateAll();
        L011SoulPassiveBonusEngine.setEnabled(true);

        PlayerStatusCalculator statusCalc = new PlayerStatusCalculator(db, resRoot.toString());
        StageCombatPowerCalculator cpCalc = new StageCombatPowerCalculator(db);
        EquipmentSnapshot emptyEquip = new EquipmentSnapshot(OWNER_ID, List.of(), "empty-v1");

        testGradeBaseStatsMonotonicityAndAliases();
        testMultiSlotEquipAndResonanceZeroError(db, statusCalc, cpCalc, emptyEquip);
        testUniquenessAndBoundsGuards(db, statusCalc, cpCalc, emptyEquip);
        testEnhanceOptionUnequipPageSwitchAndRollback(
            db, resRoot.toString(), statusCalc, cpCalc, emptyEquip);
      }
      System.out.println("PASS L011SoulEquipResonanceAndCombatPowerTest assertions=" + assertions);
    } finally {
      L011SoulPassiveBonusEngine.setEnabled(true);
      L011SoulBonusCache.invalidateAll();
      deleteRecursive(tmpDir);
    }
  }

  private static void testGradeBaseStatsMonotonicityAndAliases() {
    String[] orderedGrades = {"LOW", "MIDDLE", "HIGH", "RARE", "LEGEND", "MYTH"};
    double[] expectedAtk = {40.0, 80.0, 110.0, 140.0, 220.0, 320.0};
    double[] expectedCrit = {20.0, 40.0, 55.0, 70.0, 110.0, 160.0};
    double prevAtk = 0.0;
    double prevCrit = 0.0;
    for (int i = 0; i < orderedGrades.length; i++) {
      String grade = orderedGrades[i];
      Map<String, Double> stats = L011SoulPassiveBonusEngine.gradeBaseStats(grade);
      double atk = stats.getOrDefault("AttackPower", 0.0);
      double crit = stats.getOrDefault("CriticalRating", 0.0);
      checkApprox(atk, expectedAtk[i], grade + " AttackPower");
      checkApprox(crit, expectedCrit[i], grade + " CriticalRating");
      check(atk > prevAtk, grade + " AttackPower must strictly increase over previous tier");
      check(crit > prevCrit, grade + " CriticalRating must strictly increase over previous tier");
      prevAtk = atk;
      prevCrit = crit;
    }

    Map<String, Double> lowStats = L011SoulPassiveBonusEngine.gradeBaseStats("LOW");
    Map<String, Double> middleStats = L011SoulPassiveBonusEngine.gradeBaseStats("MIDDLE");
    Map<String, Double> highStats = L011SoulPassiveBonusEngine.gradeBaseStats("HIGH");
    Map<String, Double> rareStats = L011SoulPassiveBonusEngine.gradeBaseStats("RARE");
    Map<String, Double> legendStats = L011SoulPassiveBonusEngine.gradeBaseStats("LEGEND");
    Map<String, Double> mythStats = L011SoulPassiveBonusEngine.gradeBaseStats("MYTH");

    check(highStats.get("AttackPower") > middleStats.get("AttackPower"), "HIGH AttackPower > MIDDLE");
    check(highStats.get("CriticalRating") > middleStats.get("CriticalRating"), "HIGH CriticalRating > MIDDLE");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("LEGENDARY").equals(legendStats), "LEGENDARY == LEGEND");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("EPIC").equals(legendStats), "EPIC == LEGEND");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("MYTHIC").equals(mythStats), "MYTHIC == MYTH");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("UNIQUE").equals(rareStats), "UNIQUE == RARE");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("UNCOMMON").equals(middleStats), "UNCOMMON == MIDDLE");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("MAGIC").equals(middleStats), "MAGIC == MIDDLE");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("NORMAL").equals(lowStats), "NORMAL == LOW");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("COMMON").equals(lowStats), "COMMON == LOW");

    // 大小写混合与前后空白归一化
    check(L011SoulPassiveBonusEngine.gradeBaseStats(" high ").equals(highStats), "mixed-case high");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("Legendary").equals(legendStats), "mixed-case Legendary");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("Mythic").equals(mythStats), "mixed-case Mythic");

    // 未知/空/null 品阶安全降级至 LOW 而不抛异常
    check(L011SoulPassiveBonusEngine.gradeBaseStats(null).equals(lowStats), "null falls back to LOW");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("").equals(lowStats), "empty falls back to LOW");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("   ").equals(lowStats), "blank falls back to LOW");
    check(L011SoulPassiveBonusEngine.gradeBaseStats("UNKNOWN_CUSTOM").equals(lowStats), "unknown falls back to LOW");
  }

  private static void testMultiSlotEquipAndResonanceZeroError(
      Database db,
      PlayerStatusCalculator statusCalc,
      StageCombatPowerCalculator cpCalc,
      EquipmentSnapshot emptyEquip)
      throws Exception {
    Map<String, Double> baseStats = statusCalc.calculate(CLASS_CODE, CHAR_LEVEL, emptyEquip).values();
    float cpBefore = cpCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, baseStats);
    check(cpBefore > 0.0f, "baseline authoritative combat power must be positive");

    // 穿戴第 1 颗（RARE, lvl=0, SERIES_FIRE, SET_ELEMENTAL）与第 2 颗（MIDDLE, lvl=0, SERIES_ICE, SET_ELEMENTAL）
    long rev0 = statusRevision(db, OWNER_ID);
    L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, 1001L, 2, 4);
    L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 1, 1002L, 2, 4);
    check(statusRevision(db, OWNER_ID) > rev0, "equipping souls must increment p3_status_revision");
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1001") == 1L, "oid 1001 equipped=1");
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1002") == 1L, "oid 1002 equipped=1");
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1003") == 0L, "unequipped oid 1003 equipped=0");

    // 校验 2 件套装共鸣与属性精确汇总（RARE: 140/70 + MIDDLE: 80/40 + 2件共鸣: 120 ATK, +0.02 DamagePlusRate）
    long missesBefore = L011SoulBonusCache.misses();
    Map<String, Double> bonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    check(L011SoulBonusCache.misses() == missesBefore + 1, "first read must miss and populate cache");

    long hitsBefore = L011SoulBonusCache.hits();
    Map<String, Double> bonusesCached = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    check(L011SoulBonusCache.hits() == hitsBefore + 1, "second read must hit versioned cache");
    check(bonuses.equals(bonusesCached), "cached bonuses must equal computed bonuses");

    L011SoulPassiveBonusEngine.Breakdown bd =
        L011SoulPassiveBonusEngine.computeBreakdown(db, OWNER_ID);
    check(bd.equippedCount() == 2, "two distinct-series souls equipped on active page");
    check(bd.activeResonanceTiers().contains("SET_ELEMENTAL#2"), "2-piece resonance tier activated");
    check(bd.activeResonanceTiers().size() == 1, "only 2-piece tier active, no duplicate stacking");

    Map<String, Double> expectedBonuses = new LinkedHashMap<>();
    expectedBonuses.put("AttackPower", 140.0 + 80.0 + 120.0);
    expectedBonuses.put("CriticalRating", 70.0 + 40.0);
    expectedBonuses.put("DamagePlusRate", 0.02);
    checkApprox(bonuses.getOrDefault("AttackPower", 0.0), expectedBonuses.get("AttackPower"), "2-soul AttackPower");
    checkApprox(bonuses.getOrDefault("CriticalRating", 0.0), expectedBonuses.get("CriticalRating"), "2-soul CriticalRating");
    checkApprox(bonuses.getOrDefault("DamagePlusRate", 0.0), expectedBonuses.get("DamagePlusRate"), "2-soul DamagePlusRate");

    // 战力误差严格为 0：变更前战力 + 理论属性战力增量 == 变更后面板战力
    Map<String, Double> theoreticalStats = L011SoulPassiveBonusEngine.applyBonuses(baseStats, expectedBonuses);
    float cpExpected = cpCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, theoreticalStats);
    float theoreticalDelta = cpExpected - cpBefore;
    check(theoreticalDelta > 0.0f, "2-soul + resonance must strictly increase combat power");

    Map<String, Double> actualStats = L011SoulPassiveBonusEngine.applyBonuses(baseStats, bonuses);
    float cpAfter = cpCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, actualStats);
    check((cpBefore + theoreticalDelta) - cpAfter == 0.0f,
        "combat power error must be strictly 0 after 2-soul equip + resonance");
  }

  private static void testUniquenessAndBoundsGuards(
      Database db,
      PlayerStatusCalculator statusCalc,
      StageCombatPowerCalculator cpCalc,
      EquipmentSnapshot emptyEquip)
      throws Exception {
    Map<String, Double> baseStats = statusCalc.calculate(CLASS_CODE, CHAR_LEVEL, emptyEquip).values();
    Map<String, Double> bonusesBefore = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    float cpBefore =
        cpCalc.calculateAuthoritative(
            CLASS_CODE, CHAR_LEVEL, L011SoulPassiveBonusEngine.applyBonuses(baseStats, bonusesBefore));

    // 1. 同一 oid 重复镶嵌到第 2 槽 -> 100% 拒绝
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 2, 1001L, 2, 4),
        "duplicate oid on same page");

    // 2. 同系列唯一灵魂石（oid=1003 与 oid=1001 同属 SERIES_FIRE）镶嵌到第 3 槽 -> 100% 拒绝
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 2, 1003L, 2, 4),
        "duplicate series_key on same page");

    // 3. 负槽位 / 越界未解锁槽位 / 负页码 / 未解锁页码 / 未鉴定魂石 -> 100% 拒绝
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, -1, 1004L, 2, 4),
        "negative equip slot");
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 4, 1004L, 2, 4),
        "equip slot >= unlockedEquipSlots");
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, -1, 0, 1004L, 2, 4),
        "negative page index");
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 2, 0, 1004L, 2, 4),
        "page index >= unlockedPages");
    rejects(
        () -> L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 2, 1005L, 2, 4),
        "unidentified soul equip");

    // 4. 数据库层 UNIQUE 约束直写防线校验（即使绕过业务层也 100% 拒绝）
    rejects(
        () ->
            execSql(
                db,
                "INSERT INTO l011_soul_equip_slot(owner,page_index,equip_slot,oid,series_key)"
                    + " VALUES(101,0,2,1001,'SERIES_OTHER')"),
        "DB UNIQUE(owner,page_index,oid) constraint");
    rejects(
        () ->
            execSql(
                db,
                "INSERT INTO l011_soul_equip_slot(owner,page_index,equip_slot,oid,series_key)"
                    + " VALUES(101,0,2,1003,'SERIES_FIRE')"),
        "DB UNIQUE(owner,page_index,series_key) constraint");

    // 确认所有被拒操作后属性与战力零变化、零重复叠加
    Map<String, Double> bonusesAfter = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    float cpAfter =
        cpCalc.calculateAuthoritative(
            CLASS_CODE, CHAR_LEVEL, L011SoulPassiveBonusEngine.applyBonuses(baseStats, bonusesAfter));
    check(bonusesBefore.equals(bonusesAfter), "rejected writes must not alter soul bonuses");
    check(cpAfter == cpBefore, "rejected writes must produce zero combat power delta");
  }

  private static void testEnhanceOptionUnequipPageSwitchAndRollback(
      Database db,
      String resRoot,
      PlayerStatusCalculator statusCalc,
      StageCombatPowerCalculator cpCalc,
      EquipmentSnapshot emptyEquip)
      throws Exception {
    // 预热 CollectionPassiveService 缓存，验证灵魂变更后同步触发账号缓存失效
    CollectionPassiveService.bonuses(db, resRoot, OWNER_ID);
    long colMissBefore = CollectionPassiveService.cacheMisses();

    Map<String, Double> baseStats = statusCalc.calculate(CLASS_CODE, CHAR_LEVEL, emptyEquip).values();
    float cpBeforeEnhance =
        cpCalc.calculateAuthoritative(
            CLASS_CODE,
            CHAR_LEVEL,
            L011SoulPassiveBonusEngine.applyBonuses(
                baseStats, L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID)));

    // 1. 强化已穿戴灵魂石 oid=1001: lvl 0 -> 5（RARE 140/70 * 1.5 = 210/105）
    long revBefore = statusRevision(db, OWNER_ID);
    long cacheMissBefore = L011SoulBonusCache.misses();
    int nextLevel = L011SoulEquipSetStore.enhanceSoul(db, OWNER_ID, 1001L, 5);
    check(nextLevel == 5, "enhanced soul level must be 5");
    check(statusRevision(db, OWNER_ID) > revBefore, "enhance must increment p3_status_revision");

    // 验证 CollectionPassiveService 账号缓存已被失效（再次读取必 miss）
    CollectionPassiveService.bonuses(db, resRoot, OWNER_ID);
    check(
        CollectionPassiveService.cacheMisses() > colMissBefore,
        "soul enhance must invalidate CollectionPassiveService account cache");

    Map<String, Double> enhancedBonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    check(L011SoulBonusCache.misses() == cacheMissBefore + 1, "enhance must invalidate L011 cache");
    Map<String, Double> truthAfterEnhance =
        L011SoulPassiveBonusEngine.computeUncachedBonuses(db, OWNER_ID);
    check(enhancedBonuses.equals(truthAfterEnhance), "cached bonuses must equal DB truth after enhance");

    // 预期：1001(210/105) + 1002(80/40) + 2件共鸣(120 ATK, +0.02 DamagePlusRate)
    checkApprox(enhancedBonuses.get("AttackPower"), 410.0, "enhanced AttackPower");
    checkApprox(enhancedBonuses.get("CriticalRating"), 145.0, "enhanced CriticalRating");
    checkApprox(enhancedBonuses.get("DamagePlusRate"), 0.02, "enhanced DamagePlusRate");

    float cpAfterEnhance =
        cpCalc.calculateAuthoritative(
            CLASS_CODE,
            CHAR_LEVEL,
            L011SoulPassiveBonusEngine.applyBonuses(baseStats, enhancedBonuses));
    float cpTruthEnhance =
        cpCalc.calculateAuthoritative(
            CLASS_CODE,
            CHAR_LEVEL,
            L011SoulPassiveBonusEngine.applyBonuses(baseStats, truthAfterEnhance));
    check(cpAfterEnhance > cpBeforeEnhance, "enhance 0->5 must increase combat power");
    check(cpAfterEnhance - cpTruthEnhance == 0.0f, "enhanced combat power error vs DB truth must be 0");

    // 2. 写入鉴定词条 l011_soul_options（AttackPower +50.0）并验证立即生效与 0 误差
    L011SoulEquipSetStore.upsertSoulOption(db, OWNER_ID, 1001L, 0, "AttackPower", 50.0, true);
    Map<String, Double> withOption = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    checkApprox(withOption.get("AttackPower"), 460.0, "option affix AttackPower +50");
    check(
        withOption.equals(L011SoulPassiveBonusEngine.computeUncachedBonuses(db, OWNER_ID)),
        "option affix cached bonuses must equal DB truth");

    // 3. 卸下 oid=1002 后：仅剩 oid=1001(lvl=5, +50词条)，2件套装共鸣消失，缓存立即失效
    long missBeforeUnequip = L011SoulBonusCache.misses();
    L011SoulEquipSetStore.unequipSlot(db, OWNER_ID, 0, 1, 2, 4);
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1002") == 0L, "unequipped oid 1002 equipped=0");
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1001") == 1L, "remaining oid 1001 still equipped=1");

    Map<String, Double> afterUnequip = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    check(L011SoulBonusCache.misses() == missBeforeUnequip + 1, "unequip must invalidate L011 cache");
    Map<String, Double> truthAfterUnequip =
        L011SoulPassiveBonusEngine.computeUncachedBonuses(db, OWNER_ID);
    check(afterUnequip.equals(truthAfterUnequip), "unequip cached bonuses must equal DB truth");
    checkApprox(afterUnequip.getOrDefault("AttackPower", 0.0), 260.0, "1-soul + option AttackPower");
    checkApprox(afterUnequip.getOrDefault("CriticalRating", 0.0), 105.0, "1-soul CriticalRating");
    checkApprox(afterUnequip.getOrDefault("DamagePlusRate", 0.0), 0.0, "2-piece resonance deactivated");

    float cpAfterUnequip =
        cpCalc.calculateAuthoritative(
            CLASS_CODE,
            CHAR_LEVEL,
            L011SoulPassiveBonusEngine.applyBonuses(baseStats, afterUnequip));
    float cpTruthUnequip =
        cpCalc.calculateAuthoritative(
            CLASS_CODE,
            CHAR_LEVEL,
            L011SoulPassiveBonusEngine.applyBonuses(baseStats, truthAfterUnequip));
    check(cpAfterUnequip < cpAfterEnhance, "unequipping soul must decrease combat power");
    check(cpAfterUnequip - cpTruthUnequip == 0.0f, "unequip combat power error vs DB truth must be 0");

    // 4. 切换到空页 page 1：所有灵魂石 equipped 置 0，属性归零
    L011SoulEquipSetStore.switchActivePage(db, OWNER_ID, 1, 2);
    check(L011SoulEquipSetStore.activePage(db, OWNER_ID) == 1, "active page switched to 1");
    check(scalar(db, "SELECT equipped FROM p9_souls WHERE oid=1001") == 0L, "page switch clears old page equipped");
    check(L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID).isEmpty(), "empty active page yields empty bonuses");

    // 切回 page 0 并验证特性开关秒级关闭回滚
    L011SoulEquipSetStore.switchActivePage(db, OWNER_ID, 0, 2);
    check(!L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID).isEmpty(), "switching back restores page 0 bonuses");
    L011SoulPassiveBonusEngine.setEnabled(false);
    check(L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID).isEmpty(), "feature flag off returns empty bonuses");
    L011SoulPassiveBonusEngine.setEnabled(true);
  }

  private static Path prepareMinimalResources(Path resRoot) throws Exception {
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoFormulaDir)) {
      repoFormulaDir = Path.of("../resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    }
    try (var stream = Files.list(repoFormulaDir)) {
      for (Path src : stream.toList()) {
        if (Files.isRegularFile(src)) {
          Files.copy(src, formulaDir.resolve(src.getFileName()));
        }
      }
    }
    Files.writeString(
        dbDir.resolve("PetCollectionInfo_CN.xml"),
        "<allm><Collections><item><Id value=\"Pet1\"/><TargetItemIds><item value=\"Item_P1\"/></TargetItemIds>"
            + "<RewardStatus><item><key value=\"AttackPower\"/><value value=\"5.0\"/></item></RewardStatus>"
            + "</item></Collections></allm>");
    return resRoot;
  }

  private static void seedFixture(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)",
        "CREATE TABLE IF NOT EXISTS SoulInfo(Id TEXT PRIMARY KEY, Grade TEXT, SeriesKey TEXT, SetId TEXT)",
        "CREATE TABLE IF NOT EXISTS SoulCategorySetList(SetId TEXT NOT NULL, PieceCount INTEGER NOT NULL,"
            + " StatKey TEXT NOT NULL, StatValue REAL NOT NULL)");

    db.applySchema();

    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)",
        "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, class_id INTEGER NOT NULL DEFAULT 1,"
            + " level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)",
        "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL,"
            + " collection_id TEXT NOT NULL, PRIMARY KEY(account_id,category,collection_id))",
        "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, title_id TEXT NOT NULL,"
            + " slot INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
            + " UNIQUE(character_id,title_id))",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,"
            + " status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0,"
            + " PRIMARY KEY(character_id,status_key))",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");

    Phase9Endgame.install(db);
    L011SoulEquipSetStore.ensureSchema(db);

    execSql(
        db,
        "INSERT INTO account(id,login) VALUES(1,'l011_user')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES(101,1,0,'SoulTester',1,60,50000)",
        "INSERT OR REPLACE INTO p3_status_revision(character_id,revision) VALUES(101,1)",
        "INSERT OR REPLACE INTO account_vip(account_id,vip_point,membership_expire) VALUES(1,0,NULL)",
        "INSERT OR REPLACE INTO vip_level_rule(level,min_point,tier,sub) VALUES(1,0,'BRONZE',1)",
        "INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','AttackPower')",
        "INSERT INTO DefaultStatusData VALUES"
            + " (1,'AttackPower','Int','(0,9999999)'),"
            + " (2,'MaxHp','Int','(0,9999999)'),"
            + " (3,'MaxMp','Int','(0,9999999)'),"
            + " (4,'HitRating','Int','(0,9999999)'),"
            + " (5,'EvadeRating','Int','(0,9999999)'),"
            + " (6,'HpRegenerateSpeed','Float','(0,999999)'),"
            + " (7,'MpRegenerateSpeed','Float','(0,999999)'),"
            + " (8,'Armor','Int','(0,9999999)'),"
            + " (9,'MoveSpeed','Float','(0,10)'),"
            + " (10,'AttackSpeed','Float','(0,10)'),"
            + " (11,'RiseSpeed','Float','(0,10)'),"
            + " (12,'HitRecoverySpeed','Float','(0,10)'),"
            + " (13,'Resist_Fire','Float','(-1000,1000)'),"
            + " (14,'Resist_Ice','Float','(-1000,1000)'),"
            + " (15,'Resist_Poison','Float','(-1000,1000)'),"
            + " (16,'Resist_Elec','Float','(-1000,1000)'),"
            + " (17,'Resist_Dark','Float','(-1000,1000)'),"
            + " (18,'CriticalRating','Int','(0,9999999)'),"
            + " (19,'EvadeCriticalRating','Int','(0,9999999)'),"
            + " (20,'DamageFloatingRange','Float','(0,1)'),"
            + " (21,'MaxAp','Int','(0,9999999)'),"
            + " (22,'ApRegenerateSpeed','Float','(0,999999)'),"
            + " (23,'CriticalDamageRate','Float','(0,100)'),"
            + " (24,'CriticalDamageRatePlusToMonster','Float','(0,100)'),"
            + " (25,'CriticalBonusRate','Float','(0,10)'),"
            + " (26,'DamagePlusRate','Float','(-10,100)'),"
            + " (27,'DamagePlus','Float','(0,9999999)'),"
            + " (28,'DamageMinusRate','Float','(-10,10)'),"
            + " (29,'DamageMinus','Float','(0,9999999)'),"
            + " (30,'TierAttackPower','Float','(0,9999999)')",
        "INSERT INTO stage_combat_power_setting VALUES"
            + " ('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
            + " ('primary_step_bonus',0.03),('attack_factor',1.0),"
            + " ('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
            + " ('critical_Min',0.0),('critical_Max',6.0)",
        "INSERT INTO stage_combat_power_critical_requirement VALUES(60,1800.0)",
        "INSERT INTO SoulInfo VALUES"
            + " ('Soul_Fire_Alpha','RARE','SERIES_FIRE','SET_ELEMENTAL'),"
            + " ('Soul_Ice_Alpha','MIDDLE','SERIES_ICE','SET_ELEMENTAL'),"
            + " ('Soul_Fire_Beta','RARE','SERIES_FIRE','SET_ELEMENTAL'),"
            + " ('Soul_Wind_Alpha','LOW','SERIES_WIND','SET_ELEMENTAL')",
        "INSERT INTO SoulCategorySetList VALUES"
            + " ('SET_ELEMENTAL',2,'AttackPower',120.0),"
            + " ('SET_ELEMENTAL',2,'DamagePlusRate',0.02),"
            + " ('SET_ELEMENTAL',4,'AttackPower',260.0),"
            + " ('SET_ELEMENTAL',4,'CriticalDamageRate',0.05)",
        "INSERT INTO p9_souls(oid,owner,kind,identified,equipped,lvl) VALUES"
            + " (1001,101,'Soul_Fire_Alpha',1,0,0),"
            + " (1002,101,'Soul_Ice_Alpha',1,0,0),"
            + " (1003,101,'Soul_Fire_Beta',1,0,0),"
            + " (1004,101,'Soul_Wind_Alpha',1,0,0),"
            + " (1005,101,'Soul_Wind_Alpha',0,0,0)",
        "INSERT INTO p4_account_collection VALUES(1,'PET','Pet1')");
  }

  private static long statusRevision(Database db, long owner) throws Exception {
    return scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=" + owner);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing scalar row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
