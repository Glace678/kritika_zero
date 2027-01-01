// 【模块职责】L082 统一压测与胶囊验收入口，汇总 4 枚 L082 防御胶囊核心单测与 32×150 双场景并发压测。
// 【上游入口与下游输出】独立临时 SQLite 库直驱 4 枚 L082 胶囊及五系统真实服务，支持全量串行或按参数分项执行并输出守恒指标。
// 【线程模型与不变量】32 线程屏障齐射 150 轮；所有场景严格满足 conservationDrift=0、socketMutexViolation=0、negStack=0、unhandledEx=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖 server.jar 与 app/lib/*，编译后执行 java -ea org.jfzr.redteam.race.L082_UnifiedRaceTest [all|guards|race|slot|upgrade|cleanup|cas|scenario1|scenario2]。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L082_AtomicStackAndSocketGuard;
import org.jfzr.redteam.guards.L082_AtomicStackAndSocketGuard.PackageResolution;
import org.jfzr.redteam.guards.L082_EquipmentAuxCleanupGuard;
import org.jfzr.redteam.guards.L082_EquipmentAuxCleanupGuard.CleanupReport;
import org.jfzr.redteam.guards.L082_JewelSlotDisambiguationGuard;
import org.jfzr.redteam.guards.L082_JewelSlotDisambiguationGuard.OwnedItemRow;
import org.jfzr.redteam.guards.L082_JewelUpgradeGuard;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class L082_UnifiedRaceTest {
  private static final int THREADS = 32;
  private static final int ROUNDS = 150;
  private static final int CHAR_ID = 8201;
  private static final long UPGRADE_GOLD_COST = 250L;
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final String EQUIP_ID = "L082_Weapon_01";
  private static final String JEWEL_ID = "L082_Jewel_Ruby";
  private static final String SHARED_MAT = "L082_Shared_Mat";
  private static final String CRAFT_OUT = "L082_Craft_Out";
  private static final String PKG_BOX = "L082_Pkg_Box";
  private static final String PKG_REWARD = "L082_Pkg_Reward";
  private static final int SCENARIO2_INITIAL_MAT = 10;

  private static int assertions;

  private L082_UnifiedRaceTest() {}

  private record RaceStats(
      int volleys,
      int successes,
      int conservationDrift,
      int socketMutexViolation,
      int negStack,
      int overProduced,
      int unhandledEx) {
    String toMetricLine(String label) {
      return label
          + " volleys=" + volleys
          + " successes=" + successes
          + " conservationDrift=" + conservationDrift
          + " socketMutexViolation=" + socketMutexViolation
          + " negStack=" + negStack
          + " overProduced=" + overProduced
          + " unhandledEx=" + unhandledEx;
    }
  }

  private record RoundOutcome(int successes, int unhandledEx) {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    if (isHelpRequested(args)) {
      printUsage();
      return;
    }
    Set<String> selected = parseSelectedSuites(args);
    Path tempDir = Files.createTempDirectory("l082-unified-race-");
    List<String> summary = new ArrayList<>();
    try {
      if (selected.contains("slot")) {
        int before = assertions;
        verifySlotDisambiguationGuard(tempDir.resolve("guard-slot.db"));
        summary.add("slot:PASS(assertions=" + (assertions - before) + ")");
      }
      if (selected.contains("upgrade")) {
        int before = assertions;
        verifyJewelUpgradeGuard(tempDir.resolve("guard-upgrade"));
        summary.add("upgrade:PASS(assertions=" + (assertions - before) + ")");
      }
      if (selected.contains("cleanup")) {
        int before = assertions;
        verifyEquipmentAuxCleanupGuard(tempDir.resolve("guard-cleanup"));
        summary.add("cleanup:PASS(assertions=" + (assertions - before) + ")");
      }
      if (selected.contains("cas")) {
        int before = assertions;
        verifyAtomicStackAndSocketGuard(tempDir.resolve("guard-cas.db"));
        summary.add("cas:PASS(assertions=" + (assertions - before) + ")");
      }
      if (selected.contains("scenario1")) {
        RaceStats s1 = runScenario1SingleJewelDualSockets(tempDir.resolve("scenario1.db"));
        System.out.println("[L082] " + s1.toMetricLine("Scenario1(SingleJewelDualSockets)"));
        assertZeroViolations("Scenario1(SingleJewelDualSockets)", s1, ROUNDS);
        summary.add("scenario1:PASS(" + s1.toMetricLine("metrics") + ")");
      }
      if (selected.contains("scenario2")) {
        RaceStats s2 = runScenario2FiveSystemsSharedMaterial(tempDir.resolve("scenario2"));
        System.out.println("[L082] " + s2.toMetricLine("Scenario2(FiveSystemsSharedMat)"));
        assertZeroViolations("Scenario2(FiveSystemsSharedMat)", s2, ROUNDS * SCENARIO2_INITIAL_MAT);
        summary.add("scenario2:PASS(" + s2.toMetricLine("metrics") + ")");
      }
      System.out.println(
          "PASS L082_UnifiedRaceTest suites=" + summary.size() + " assertions=" + assertions);
      for (String line : summary) {
        System.out.println("  - " + line);
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      StarEngraveRuleCatalog.clearTestOverride();
      P12WaveRouter.shutdownAllBatchEngines();
      deleteRecursively(tempDir);
    }
  }

  private static boolean isHelpRequested(String[] args) {
    if (args == null) {
      return false;
    }
    for (String arg : args) {
      if ("--help".equals(arg) || "-h".equals(arg)) {
        return true;
      }
    }
    return false;
  }

  private static void printUsage() {
    System.out.println(
        "Usage: java -ea ... org.jfzr.redteam.race.L082_UnifiedRaceTest "
            + "[all|guards|race|slot|upgrade|cleanup|cas|scenario1|scenario2]");
  }

  private static Set<String> parseSelectedSuites(String[] args) {
    List<String> all = List.of("slot", "upgrade", "cleanup", "cas", "scenario1", "scenario2");
    if (args == null || args.length == 0) {
      return new LinkedHashSet<>(all);
    }
    Set<String> selected = new LinkedHashSet<>();
    for (String raw : args) {
      String token = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
      switch (token) {
        case "all" -> selected.addAll(all);
        case "guards" -> selected.addAll(List.of("slot", "upgrade", "cleanup", "cas"));
        case "race" -> selected.addAll(List.of("scenario1", "scenario2"));
        case "slot", "upgrade", "cleanup", "cas", "scenario1", "scenario2" -> selected.add(token);
        default -> throw new IllegalArgumentException("Unknown L082 suite selector: " + raw);
      }
    }
    return selected;
  }

  // ==================== Guard 1: L082_JewelSlotDisambiguationGuard ====================

  private static void verifySlotDisambiguationGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSlotGuardSchema(db);
      long eqId = insertInvRow(db, 1001, EQUIP_TAB, 0, EQUIP_ID, 1, 1, null);
      long bagId = insertInvRow(db, 1001, EQUIP_TAB, 0, EQUIP_ID, 1, 0, null);
      long onlyEq = insertInvRow(db, 1001, EQUIP_TAB, 1, EQUIP_ID, 1, 1, null);
      long onlyBag = insertInvRow(db, 1001, EQUIP_TAB, 2, EQUIP_ID, 1, 0, null);
      // True duplicates (dirty data)
      insertInvRow(db, 1001, EQUIP_TAB, 3, EQUIP_ID, 1, 0, null);
      insertInvRow(db, 1001, EQUIP_TAB, 3, EQUIP_ID, 1, 0, null);
      insertInvRow(db, 1001, EQUIP_TAB, 4, EQUIP_ID, 1, 1, null);
      insertInvRow(db, 1001, EQUIP_TAB, 4, EQUIP_ID, 1, 1, null);
      // Expiry & stack bounds
      insertInvRow(db, 1001, EQUIP_TAB, 5, EQUIP_ID, 1, 0, Instant.now().minusSeconds(3600).toString());
      insertInvRow(db, 1001, EQUIP_TAB, 6, EQUIP_ID, 1, 0, "bad-timestamp");
      insertInvRow(db, 1001, EQUIP_TAB, 7, EQUIP_ID, 0, 0, null);
      long futureId = insertInvRow(db, 1001, EQUIP_TAB, 8, EQUIP_ID, 1, 0, Instant.now().plusSeconds(3600).toString());

      try (Connection conn = db.open()) {
        OwnedItemRow defRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 0, null);
        OwnedItemRow falseRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 0, Boolean.FALSE);
        OwnedItemRow trueRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 0, Boolean.TRUE);
        check(defRow != null && defRow.id() == bagId && defRow.equipped() == 0, "slot: null policy prefers backpack");
        check(falseRow != null && falseRow.id() == bagId, "slot: FALSE targets backpack");
        check(trueRow != null && trueRow.id() == eqId && trueRow.equipped() == 1, "slot: TRUE targets equipped");

        OwnedItemRow singleEq = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 1, null);
        OwnedItemRow singleBag = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 2, null);
        check(singleEq != null && singleEq.id() == onlyEq, "slot: single equipped-only resolves");
        check(singleBag != null && singleBag.id() == onlyBag, "slot: single backpack-only resolves");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 1, Boolean.FALSE) == null,
            "slot: equipped-only returns null under FALSE");

        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 3, null) == null,
            "slot: 2x backpack dirty data rejected");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 4, null) == null,
            "slot: 2x equipped dirty data rejected");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 5, null) == null,
            "slot: expired item rejected");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 6, null) == null,
            "slot: malformed timestamp rejected");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 7, null) == null,
            "slot: zero stack rejected");
        OwnedItemRow futureRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1001, EQUIP_TAB, 8, null);
        check(futureRow != null && futureRow.id() == futureId, "slot: valid future expiry accepted");
        check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(null, 1001, EQUIP_TAB, 8, null) == null,
            "slot: null conn returns null");
      }
    }
    System.out.println("[L082] Guard1(L082_JewelSlotDisambiguationGuard) PASS");
  }

  // ==================== Guard 2: L082_JewelUpgradeGuard ====================

  private static void verifyJewelUpgradeGuard(Path dir) throws Exception {
    Files.createDirectories(dir);
    verifyUpgradeStackSplit(dir.resolve("split.db"));
    verifyUpgradeExpiredAndMixed(dir.resolve("expired.db"));
    verifyUpgradeFullBagRollback(dir.resolve("fullbag.db"));
    verifyUpgradeFreshGrant(dir.resolve("fresh.db"));
    System.out.println("[L082] Guard2(L082_JewelUpgradeGuard) PASS");
  }

  private static void verifyUpgradeStackSplit(Path dbPath) throws Exception {
    try (Database db = openUpgradeFixture(dbPath, 1_000L)) {
      insertUpgradeJewel(db, 1, 0, 2001L, "Jewel_Tier_1", 10, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid = runGuardedUpgradeTx(dao, 1, 2);
      check(uid > 0L && uid != 2001L, "upgrade: split allocates new UID");
      check(queryItemSum(db, 1, "Jewel_Tier_1") == 9, "upgrade: tier1 decremented to 9");
      check(queryItemSum(db, 1, "Jewel_Tier_2") == 1, "upgrade: tier2 created with stack 1");
      check(queryGold(db, 1) == 750L, "upgrade: 250 gold deducted");
    }
  }

  private static void verifyUpgradeExpiredAndMixed(Path dbPath) throws Exception {
    try (Database db = openUpgradeFixture(dbPath, 1_000L)) {
      insertUpgradeJewel(db, 1, 0, 3001L, "Jewel_Tier_1", 10, "2020-01-01 00:00:00");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      expectBusinessRejection(() -> runGuardedUpgradeTx(dao, 1, 2), "upgrade: expired-only rejected");
      check(queryGold(db, 1) == 1_000L, "upgrade: expired rejection rolls back gold");

      insertUpgradeJewel(db, 1, 1, 3002L, "Jewel_Tier_1", 1, "2099-12-31 23:59:59");
      long uid = runGuardedUpgradeTx(dao, 1, 2);
      check(uid == 3002L, "upgrade: mixed bag skips expired and upgrades unexpired");
      check(queryItemSum(db, 1, "Jewel_Tier_1") == 10, "upgrade: expired stack untouched");
      check(queryItemSum(db, 1, "Jewel_Tier_2") == 1, "upgrade: unexpired jewel upgraded");
      check(queryGold(db, 1) == 750L, "upgrade: single valid upgrade charges 250 gold");
    }
  }

  private static void verifyUpgradeFullBagRollback(Path dbPath) throws Exception {
    try (Database db = openUpgradeFixture(dbPath, 1_000L)) {
      insertUpgradeJewel(db, 1, 0, 4001L, "Jewel_Tier_1", 10, null);
      for (int slot = 1; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertUpgradeJewel(db, 1, slot, 4100L + slot, "Potion", 1, null);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      expectBusinessRejection(() -> runGuardedUpgradeTx(dao, 1, 2), "upgrade: full bag split rejected");
      check(queryGold(db, 1) == 1_000L, "upgrade: full bag rollback preserves gold");
      check(queryItemSum(db, 1, "Jewel_Tier_1") == 10, "upgrade: full bag rollback preserves stack");
    }
  }

  private static void verifyUpgradeFreshGrant(Path dbPath) throws Exception {
    try (Database db = openUpgradeFixture(dbPath, 1_000L)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid = runGuardedUpgradeTx(dao, 1, 1);
      check(uid > 0L, "upgrade: fresh grant returns positive UID");
      check(queryItemSum(db, 1, "Jewel_Tier_1") == 1, "upgrade: fresh grant creates 1 Jewel_Tier_1");
      check(queryGold(db, 1) == 750L, "upgrade: fresh grant charges 250 gold");
    }
  }

  private static long runGuardedUpgradeTx(P12WaveStateDao dao, int characterId, int tier) {
    return dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?")) {
            ps.setLong(1, UPGRADE_GOLD_COST);
            ps.setInt(2, characterId);
            ps.setLong(3, UPGRADE_GOLD_COST);
            if (ps.executeUpdate() != 1) {
              throw new BusinessRejectionException("Insufficient gold");
            }
          }
          return L082_JewelUpgradeGuard.upgradeSingleUnexpiredJewelInTx(conn, characterId, tier);
        });
  }

  // ==================== Guard 3: L082_EquipmentAuxCleanupGuard ====================

  private static void verifyEquipmentAuxCleanupGuard(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (Database fullDb = new Database(dir.resolve("full.db").toString());
        Database emptyDb = new Database(dir.resolve("empty.db").toString())) {
      createAllAuxTables(fullDb);
      seedAuxRows(fullDb, 101L, 5001L);
      seedAuxRows(fullDb, 101L, 5002L);
      seedAuxRows(fullDb, 102L, 5003L);

      CleanupReport report;
      try (Connection conn = fullDb.open()) {
        expectIllegalArg(() -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(null, 101L, 5001L), "cleanup: null conn");
        expectIllegalArg(() -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 0L, 5001L), "cleanup: charId<=0");
        expectIllegalArg(() -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, -1L), "cleanup: rowId<=0");

        conn.setAutoCommit(false);
        CleanupReport preRollback = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        check(preRollback.totalDeleted() == 6, "cleanup: pre-rollback deleted 6 rows");
        conn.rollback();
        check(countAuxTotal(fullDb, 101L, 5001L) == 6, "cleanup: rollback restores all 6 aux rows");

        report = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        conn.commit();
      }
      check(report.totalDeleted() == 6 && report.countsByTable().size() == 6, "cleanup: all 6 aux tables cleaned");
      check(countAuxTotal(fullDb, 101L, 5001L) == 0, "cleanup: target aux rows zeroed");
      check(countAuxTotal(fullDb, 101L, 5002L) == 6, "cleanup: same-char bystander intact");
      check(countAuxTotal(fullDb, 102L, 5003L) == 6, "cleanup: other-char bystander intact");

      try (Connection conn = emptyDb.open()) {
        conn.setAutoCommit(false);
        CleanupReport emptyReport = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        conn.commit();
        check(emptyReport.totalDeleted() == 0, "cleanup: empty schema returns 0 without error");
      }
    }
    System.out.println("[L082] Guard3(L082_EquipmentAuxCleanupGuard) PASS");
  }

  // ==================== Guard 4: L082_AtomicStackAndSocketGuard ====================

  private static void verifyAtomicStackAndSocketGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedCasGuardUnitSchema(db);
      verifyDeductExactStackCases(db);
      verifyCasUpdateJewelSocketCases(db);
      verifyResolveUniquePackageCases(db);
    }
    System.out.println("[L082] Guard4(L082_AtomicStackAndSocketGuard) PASS");
  }

  private static void verifyDeductExactStackCases(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long rowA = insertInvRow(db, CHAR_ID, MATERIAL_TAB, 0, SHARED_MAT, 5, 0, null);
    long rowEquipped = insertInvRow(db, CHAR_ID, MATERIAL_TAB, 1, SHARED_MAT, 3, 1, null);

    int rem = dao.runAtomic(true, c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowA, 5, 2));
    check(rem == 3 && queryStackById(db, rowA) == 3, "cas: partial deduct leaves 3");

    long goldBefore = queryGold(db, CHAR_ID);
    expectBusinessRejection(() -> dao.runAtomic(true, c -> {
      execUpdate(c, "UPDATE game_character SET gold = gold - 500 WHERE id = ?", CHAR_ID);
      return L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowA, 5, 1);
    }), "cas: stale expectedStack rejected");
    check(queryGold(db, CHAR_ID) == goldBefore && queryStackById(db, rowA) == 3,
        "cas: stale stack conflict rolls back same-tx gold debit");

    expectBusinessRejection(() -> dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowEquipped, 3, 1)),
        "cas: equipped=1 rejected");
    expectBusinessRejection(() -> dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID + 1, rowA, 3, 1)),
        "cas: wrong characterId rejected");

    int afterDel = dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTabInTx(c, CHAR_ID, rowA, MATERIAL_TAB, 3, 3));
    check(afterDel == 0 && queryStackById(db, rowA) == 0, "cas: exact tab delete removes row");
  }

  private static void verifyCasUpdateJewelSocketCases(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long equipId = 9001L;

    dao.runAtomic(true, c -> {
      L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
          c, CHAR_ID, equipId, 0, "", "", 2, "Shape_Circle", "Shape_Circle", "", "");
      return null;
    });
    expectBusinessRejection(() -> dao.runAtomic(true, c -> {
      L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
          c, CHAR_ID, equipId, 0, "", "", 1, "Shape_Bad", "", "", "");
      return null;
    }), "cas: duplicate initial socket insert fails CAS");

    dao.runAtomic(true, c -> {
      L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
          c, CHAR_ID, equipId, 2, "", "", 2, "Shape_Circle", "Shape_Circle", JEWEL_ID, "");
      return null;
    });

    long goldBefore = queryGold(db, CHAR_ID);
    expectBusinessRejection(() -> dao.runAtomic(true, c -> {
      execUpdate(c, "UPDATE game_character SET gold = gold - 777 WHERE id = ?", CHAR_ID);
      L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
          c, CHAR_ID, equipId, 2, "", "", 2, "Shape_Circle", "Shape_Circle", "", JEWEL_ID);
      return null;
    }), "cas: stale socket tuple rejected");
    check(queryGold(db, CHAR_ID) == goldBefore, "cas: stale socket conflict rolls back gold");
    check(JEWEL_ID.equals(queryPrimaryJewel(db, CHAR_ID, equipId)), "cas: stale socket does not overwrite primary jewel");
  }

  private static void verifyResolveUniquePackageCases(Database db) throws Exception {
    try (Connection conn = db.open()) {
      PackageResolution none = L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(!none.ok() && L082_AtomicStackAndSocketGuard.ERR_PACKAGE_SOURCE_NOT_UNIQUE.equals(none.errorCode()),
          "cas: 0 package rows -> PACKAGE_SOURCE_NOT_UNIQUE");
    }

    long r1 = insertInvRow(db, CHAR_ID, CONSUME_TAB, 0, PKG_BOX, 2, 0, null);
    insertInvRow(db, CHAR_ID, CONSUME_TAB, 1, PKG_BOX, 1, 1, null);
    try (Connection conn = db.open()) {
      PackageResolution unique = L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(unique.ok() && unique.slot().rowId() == r1 && unique.slot().stackCount() == 2,
          "cas: unique unequipped package resolves while ignoring equipped row");
    }

    insertInvRow(db, CHAR_ID, CONSUME_TAB, 2, PKG_BOX, 3, 0, null);
    try (Connection conn = db.open()) {
      PackageResolution dup = L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(!dup.ok() && L082_AtomicStackAndSocketGuard.ERR_PACKAGE_SOURCE_NOT_UNIQUE.equals(dup.errorCode()),
          "cas: 2 unequipped package rows -> PACKAGE_SOURCE_NOT_UNIQUE");
    }
  }

  // ==================== Scenario 1: 32x150 Single Jewel Dual Sockets ====================

  private static RaceStats runScenario1SingleJewelDualSockets(Path dbPath) throws Exception {
    JewelRuleCatalog.setTestOverride(buildJewelRules());
    try (Database db = new Database(dbPath.toString())) {
      seedFullRaceSchema(db);
      long equipRowId = insertInvRow(db, CHAR_ID, EQUIP_TAB, 0, EQUIP_ID, 1, 1, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      int successes = 0;
      int drift = 0;
      int mutexViolation = 0;
      int negStack = 0;
      int overProduced = 0;
      int unhandledEx = 0;
      try {
        for (int round = 0; round < ROUNDS; round++) {
          resetScenario1Round(db, equipRowId);
          RoundOutcome outcome = fireScenario1Volley(pool, dao, session);
          int filled = countFilledSockets(db, CHAR_ID, equipRowId);
          int remJewel = queryItemSum(db, CHAR_ID, JEWEL_ID);
          successes += outcome.successes();
          unhandledEx += outcome.unhandledEx();
          if (filled + remJewel != 1) {
            drift++;
          }
          if (filled > 1 || filled != outcome.successes()) {
            mutexViolation++;
          }
          if (outcome.successes() > 1 || filled > 1) {
            overProduced++;
          }
          if (countNegativeStacks(db) > 0) {
            negStack++;
          }
        }
      } finally {
        pool.shutdownNow();
      }
      return new RaceStats(THREADS * ROUNDS, successes, drift, mutexViolation, negStack, overProduced, unhandledEx);
    }
  }

  private static RoundOutcome fireScenario1Volley(
      ExecutorService pool, P12WaveStateDao dao, Session session) throws Exception {
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger exCount = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      int socketIndex = i % 2;
      futures.add(pool.submit(() -> {
        ready.countDown();
        awaitLatch(go);
        try {
          Map<String, Object> overrides = new HashMap<>();
          Packet pkt = new Packet(
              P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, socketIndex, JEWEL_TAB, 0));
          JewelSocketService.insertJewelItem(dao, CHAR_ID, session, pkt, overrides);
          if (Integer.valueOf(0).equals(overrides.get("Result"))) {
            okCount.incrementAndGet();
          }
        } catch (Throwable failure) {
          exCount.incrementAndGet();
        }
      }));
    }
    ready.await();
    go.countDown();
    for (Future<?> f : futures) {
      f.get();
    }
    return new RoundOutcome(okCount.get(), exCount.get());
  }

  // ==================== Scenario 2: 32x150 Five Systems Shared Material ====================

  private static RaceStats runScenario2FiveSystemsSharedMaterial(Path dir) throws Exception {
    Files.createDirectories(dir);
    JewelRuleCatalog.setTestOverride(buildJewelRules());
    StarEngraveRuleCatalog.setTestOverride(buildStarRules());
    Path dbPath = dir.resolve("scenario2.db");
    Path craftRes = writeCraftingFixture(dir.resolve("craft-res"));
    try (Database db = new Database(dbPath.toString())) {
      seedFullRaceSchema(db);
      long[] equipRowIds = new long[7];
      for (int i = 0; i < 7; i++) {
        equipRowIds[i] = insertInvRow(db, CHAR_ID, EQUIP_TAB, i, EQUIP_ID, 1, i == 0 ? 1 : 0, null);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      CraftingService crafting = new CraftingService(db, craftRes);
      ConsumableUseDao consumableDao = new ConsumableUseDao(db);
      Session session = makeSession(CHAR_ID);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      int successes = 0;
      int drift = 0;
      int negStack = 0;
      int overProduced = 0;
      int unhandledEx = 0;
      try {
        for (int round = 0; round < ROUNDS; round++) {
          resetScenario2Round(db);
          RoundOutcome outcome =
              fireScenario2Volley(pool, db, dao, crafting, consumableDao, session, equipRowIds[0]);
          int remMat = queryItemSum(db, CHAR_ID, SHARED_MAT);
          successes += outcome.successes();
          unhandledEx += outcome.unhandledEx();
          if (remMat + outcome.successes() != SCENARIO2_INITIAL_MAT) {
            drift++;
          }
          if (outcome.successes() > SCENARIO2_INITIAL_MAT) {
            overProduced++;
          }
          if (countNegativeStacks(db) > 0) {
            negStack++;
          }
        }
      } finally {
        pool.shutdownNow();
      }
      return new RaceStats(THREADS * ROUNDS, successes, drift, 0, negStack, overProduced, unhandledEx);
    }
  }

  private static RoundOutcome fireScenario2Volley(
      ExecutorService pool,
      Database db,
      P12WaveStateDao dao,
      CraftingService crafting,
      ConsumableUseDao consumableDao,
      Session session,
      long starEquipId)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger exCount = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      int tid = i;
      futures.add(pool.submit(() -> {
        ready.countDown();
        awaitLatch(go);
        try {
          if (dispatchScenario2Worker(tid, db, dao, crafting, consumableDao, session, starEquipId)) {
            okCount.incrementAndGet();
          }
        } catch (Throwable failure) {
          exCount.incrementAndGet();
        }
      }));
    }
    ready.await();
    go.countDown();
    for (Future<?> f : futures) {
      f.get();
    }
    return new RoundOutcome(okCount.get(), exCount.get());
  }

  private static boolean dispatchScenario2Worker(
      int tid,
      Database db,
      P12WaveStateDao dao,
      CraftingService crafting,
      ConsumableUseDao consumableDao,
      Session session,
      long starEquipId)
      throws Exception {
    if (tid < 7) {
      Map<String, Object> ov = new HashMap<>();
      Packet pkt = new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, tid, 0, MATERIAL_TAB, 0));
      JewelSocketService.makeJewelSocket(dao, CHAR_ID, session, pkt, ov);
      return Integer.valueOf(0).equals(ov.get("Result"));
    }
    if (tid < 14) {
      Map<String, Object> ov = new HashMap<>();
      Packet pkt = new Packet(
          P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
          StarEngraveService.encodeMakePieceRequest(starEquipId, tid - 7));
      StarEngraveService.makePiece(dao, CHAR_ID, session, pkt, ov);
      return Integer.valueOf(0).equals(ov.get("Result"));
    }
    if (tid < 20) {
      try {
        crafting.craft(CHAR_ID, "L082_NPC", 1, 1, 0.0);
        return true;
      } catch (IllegalArgumentException expectedShortage) {
        return false;
      }
    }
    if (tid < 26) {
      try {
        Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, SHARED_MAT, 0, 1);
        return true;
      } catch (IllegalArgumentException expectedShortage) {
        return false;
      }
    }
    ConsumableUseDao.Outcome out =
        consumableDao.open(CHAR_ID, CONSUME_TAB, 0, true, false, PKG_BOX, 1, Map.of());
    return out.ok();
  }

  // ==================== Fixtures & Schema Builders ====================

  private static void assertZeroViolations(String label, RaceStats stats, int expectedSuccesses) {
    check(stats.volleys() == THREADS * ROUNDS, label + " volleys mismatch: " + stats);
    check(stats.conservationDrift() == 0, label + " conservationDrift != 0: " + stats);
    check(stats.socketMutexViolation() == 0, label + " socketMutexViolation != 0: " + stats);
    check(stats.negStack() == 0, label + " negStack != 0: " + stats);
    check(stats.overProduced() == 0, label + " overProduced != 0: " + stats);
    check(stats.unhandledEx() == 0, label + " unhandledEx != 0: " + stats);
    check(stats.successes() == expectedSuccesses, label + " expected successes=" + expectedSuccesses + " got " + stats);
  }

  private static JewelRuleCatalog.Rules buildJewelRules() {
    JewelRuleCatalog.SocketRule s0 =
        new JewelRuleCatalog.SocketRule(EQUIP_ID, 0, "Shape_Circle", SHARED_MAT, 1, 100L);
    JewelRuleCatalog.JewelSpec jewel =
        new JewelRuleCatalog.JewelSpec(JEWEL_ID, Set.of("Shape_Circle"), Set.of(EQUIP_ID), 100L);
    return new JewelRuleCatalog.Rules(
        Map.of(JewelRuleCatalog.socketKey(EQUIP_ID, 0), s0),
        Map.of(),
        Map.of(JEWEL_ID, jewel),
        Map.of());
  }

  private static StarEngraveRuleCatalog.RuleSet buildStarRules() {
    StarEngraveRuleCatalog.PieceRule piece =
        new StarEngraveRuleCatalog.PieceRule(
            7, 100L, List.of(new StarEngraveRuleCatalog.MaterialCost(SHARED_MAT, 1)), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule up = new StarEngraveRuleCatalog.LevelUpRule(100L, List.of());
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, piece, up)));
  }

  private static Path writeCraftingFixture(Path resDir) throws Exception {
    Path dbDir = resDir.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/L082Shop.xml\"/></list></root>");
    Files.writeString(dbDir.resolve("L082Shop.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"L082_SHOP\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"1\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"" + CRAFT_OUT + "\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"100\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"" + SHARED_MAT + "\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    return resDir;
  }

  private static void seedSlotGuardSchema(Database db) throws Exception {
    execBatch(db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
            + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
  }

  private static Database openUpgradeFixture(Path dbPath, long initialGold) throws Exception {
    Database db = new Database(dbPath.toString());
    execBatch(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,"
            + " gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)",
        "INSERT INTO game_character(id, name, account_id, gold, dia) VALUES (1, 'UpgradeChar', 101, "
            + initialGold + ", 0)",
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER,"
            + " grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0,"
            + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
            + " tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT)",
        "CREATE UNIQUE INDEX idx_inv_slot ON character_inventory(character_id, tab, slot_index) WHERE equipped = 0");
    return db;
  }

  private static void insertUpgradeJewel(
      Database db, int charId, int slot, long serial, String itemId, int stack, String expireTime)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id,"
            + " item_row_id, grade, durability, stack_count, equipped, tab, enhance_level, expire_time)"
            + " VALUES (?, ?, ?, ?, 0, ?, 1, 'RARE', 100.0, ?, 0, 0, 0, ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void createAllAuxTables(Database db) throws Exception {
    execBatch(db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,"
            + " value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
            + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " socket_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id,item_row_id))",
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id,item_row_id))",
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0,"
            + " attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id,item_row_id,piece_slot))");
  }

  private static void seedAuxRows(Database db, long charId, long rowId) throws Exception {
    execBatch(db,
        "INSERT INTO equipment_instance_status VALUES(" + rowId + ",'STATUS','AttackPower',150.0,'BASE')",
        "INSERT INTO solo_enhance_blessing VALUES(" + rowId + "," + charId + ",3)",
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id)"
            + " VALUES(" + charId + "," + rowId + ",0,'Enchant_Attack_Rare')",
        "INSERT INTO p12_item_jewel_sockets VALUES(" + charId + "," + rowId + ",2,1000)",
        "INSERT INTO p12_item_star_engrave VALUES(" + charId + "," + rowId + ",3,1000)",
        "INSERT INTO p12_item_star_engrave_pieces VALUES(" + charId + "," + rowId + ",0,1,2,1000)");
  }

  private static int countAuxTotal(Database db, long charId, long rowId) throws SQLException {
    return countIfExists(db, "equipment_instance_status", "instance_id=" + rowId)
        + countIfExists(db, "solo_enhance_blessing", "instance_id=" + rowId + " AND character_id=" + charId)
        + countIfExists(db, "character_item_enchants", "inventory_id=" + rowId)
        + countIfExists(db, "p12_item_jewel_sockets", "character_id=" + charId + " AND item_row_id=" + rowId)
        + countIfExists(db, "p12_item_star_engrave", "character_id=" + charId + " AND item_row_id=" + rowId)
        + countIfExists(db, "p12_item_star_engrave_pieces", "character_id=" + charId + " AND item_row_id=" + rowId);
  }

  private static void seedCasGuardUnitSchema(Database db) throws Exception {
    execBatch(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
            + " expire_time TEXT)",
        "CREATE TABLE p12_item_jewel_sockets(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + " secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '',"
            + " secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, item_row_id))",
        "INSERT INTO game_character(id, gold, dia) VALUES(" + CHAR_ID + ", 100000, 0)");
  }

  private static void seedFullRaceSchema(Database db) throws Exception {
    String pkgItemXml = "<item><UsableInfo><UseEffect value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/>"
        + "<Params><item type=\"pair\"><key value=\"ItemPackageId\"/><value value=\"" + PKG_BOX
        + "\"/></item></Params></UsableInfo></item>";
    String pkgRuleXml = "<pkg><ItemPackageType value=\"NORMAL\"/><ItemPackageOpenType value=\"NORMAL\"/>"
        + "<PackageLists><item><RequireItemIds><item value=\"" + SHARED_MAT + "\"/></RequireItemIds>"
        + "<RequireItemCount value=\"1\"/><ContainedItems><item><Probability value=\"1\"/>"
        + "<InfoType value=\"DEFAULT\"/><ItemList><item><Id value=\"" + PKG_REWARD
        + "\"/><Count value=\"1\"/></item></ItemList></item></ContainedItems></item></PackageLists></pkg>";
    execBatch(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER DEFAULT 1,"
            + " class_id INTEGER DEFAULT 1, level INTEGER DEFAULT 50, gold INTEGER NOT NULL,"
            + " dia INTEGER DEFAULT 0, updated_at TEXT, delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)",
        "CREATE TABLE ImprintingInfo(row_id INTEGER PRIMARY KEY, Id TEXT)",
        "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)",
        "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT, scope TEXT, tab_value INTEGER)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER,"
            + " MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " grade TEXT DEFAULT 'NORMAL', durability REAL DEFAULT 100.0, stack_count INTEGER NOT NULL DEFAULT 1,"
            + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER DEFAULT 0,"
            + " option_choice TEXT DEFAULT '', expire_time TEXT)",
        "CREATE TABLE gameplay_setting(key TEXT, value TEXT)",
        "CREATE TABLE ItemCooldownInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Cooldown INTEGER, src_file TEXT)",
        "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)",
        "CREATE TABLE consumable_package_definition(package_id TEXT PRIMARY KEY, definition_xml TEXT)",
        "CREATE TABLE character_item_cooldown(character_id INTEGER, category TEXT, expires_ms INTEGER, PRIMARY KEY(character_id, category))",
        "CREATE TABLE character_item_use_event(event_id TEXT, character_id INTEGER, item_id TEXT, inventory_id INTEGER, effect TEXT, result_detail TEXT)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER PRIMARY KEY)",
        "CREATE TABLE solo_enhance_blessing(instance_id INTEGER, character_id INTEGER)",
        "CREATE TABLE p12_item_jewel_sockets(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + " secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '',"
            + " secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))",
        "INSERT INTO game_character(id, name, gold) VALUES(" + CHAR_ID + ", 'L082Tester', 100000000)",
        "INSERT INTO ClassInfo VALUES(1, 'WARRIOR', 1)",
        "INSERT INTO ImprintingInfo VALUES(1, '" + SHARED_MAT + "')",
        "INSERT INTO FixedNpcInfo VALUES('L082_NPC', 'ShopInfo', 1)",
        "INSERT INTO ShopInfo VALUES(1, 'L082_SHOP', 1)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')",
        "INSERT INTO gameplay_setting VALUES('consumable.max_package_open', '10')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',0),('CONSUME_TAB','ROLE',1),('JEWEL_TAB','ROLE',2),('MATERIAL_TAB','ROLE',3)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'" + EQUIP_ID + "','EQUIPMENT_TAB',1,0,'RARE',100,'WEAPON'),"
            + "(2,'" + JEWEL_ID + "','JEWEL_TAB',999,0,'RARE',100,''),"
            + "(3,'" + SHARED_MAT + "','MATERIAL_TAB',999,0,'LOW',100,''),"
            + "(4,'" + CRAFT_OUT + "','MATERIAL_TAB',999,0,'NORMAL',100,''),"
            + "(5,'" + PKG_BOX + "','CONSUME_TAB',999,0,'NORMAL',100,''),"
            + "(6,'" + PKG_REWARD + "','MATERIAL_TAB',999,0,'NORMAL',100,'')",
        "INSERT INTO consumable_item_definition VALUES('" + PKG_BOX + "','" + pkgItemXml + "')",
        "INSERT INTO consumable_package_definition VALUES('" + PKG_BOX + "','" + pkgRuleXml + "')");
  }

  private static void resetScenario1Round(Database db, long equipRowId) throws Exception {
    execBatch(db,
        "UPDATE game_character SET gold = 1000000 WHERE id = " + CHAR_ID,
        "DELETE FROM character_inventory WHERE character_id = " + CHAR_ID + " AND item_id = '" + JEWEL_ID + "'",
        "DELETE FROM p12_item_jewel_sockets WHERE character_id = " + CHAR_ID,
        "INSERT INTO p12_item_jewel_sockets VALUES(" + CHAR_ID + "," + equipRowId
            + ",2,'Shape_Circle','Shape_Circle','',''," + System.currentTimeMillis() + ")");
    insertInvRow(db, CHAR_ID, JEWEL_TAB, 0, JEWEL_ID, 1, 0, null);
  }

  private static void resetScenario2Round(Database db) throws Exception {
    execBatch(db,
        "UPDATE game_character SET gold = 10000000 WHERE id = " + CHAR_ID,
        "DELETE FROM character_inventory WHERE character_id = " + CHAR_ID
            + " AND item_id IN ('" + SHARED_MAT + "','" + CRAFT_OUT + "','" + PKG_BOX + "','" + PKG_REWARD + "')",
        "DELETE FROM p12_item_jewel_sockets WHERE character_id = " + CHAR_ID);
    deleteIfTableExists(db, "p12_item_star_engrave_pieces");
    deleteIfTableExists(db, "p12_item_star_engrave");
    insertInvRow(db, CHAR_ID, MATERIAL_TAB, 0, SHARED_MAT, SCENARIO2_INITIAL_MAT, 0, null);
    insertInvRow(db, CHAR_ID, CONSUME_TAB, 0, PKG_BOX, SCENARIO2_INITIAL_MAT, 0, null);
  }

  // ==================== Low-Level SQL & Assertion Helpers ====================

  private static long insertInvRow(
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped, String expireTime)
      throws Exception {
    String sql = "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial,"
        + " item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time)"
        + " VALUES(?,?,?,?,0,?,0,?,?,?,?)";
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, System.nanoTime() & 0x7FFF_FFFFL);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
      ps.setString(9, expireTime);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static void deleteIfTableExists(Database db, String table) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
      if (rs.next()) {
        st.execute("DELETE FROM " + table);
      }
    }
  }

  private static int countIfExists(Database db, String table, String where) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, table)) {
        return 0;
      }
      try (PreparedStatement ps =
              conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + where);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void execBatch(Database db, String... sqls) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void execUpdate(Connection c, String sql, long param) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      ps.setLong(1, param);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = " + charId);
  }

  private static int queryStackById(Database db, long rowId) throws Exception {
    return (int) queryLong(db, "SELECT COALESCE((SELECT stack_count FROM character_inventory WHERE id=" + rowId + "), 0)");
  }

  private static int queryItemSum(Database db, int charId, String itemId) throws Exception {
    return (int) queryLong(db,
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=" + charId
            + " AND item_id='" + itemId + "'");
  }

  private static int countNegativeStacks(Database db) throws Exception {
    return (int) queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE stack_count < 0");
  }

  private static int countFilledSockets(Database db, int charId, long equipRowId) throws Exception {
    return (int) queryLong(db,
        "SELECT (CASE WHEN primary_jewel_id<>'' THEN 1 ELSE 0 END)"
            + " + (CASE WHEN secondary_jewel_id<>'' THEN 1 ELSE 0 END)"
            + " FROM p12_item_jewel_sockets WHERE character_id=" + charId + " AND item_row_id=" + equipRowId);
  }

  private static String queryPrimaryJewel(Database db, int charId, long equipRowId) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT primary_jewel_id FROM p12_item_jewel_sockets"
            + " WHERE character_id=" + charId + " AND item_row_id=" + equipRowId)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static Session makeSession(int charId) {
    Session s = new Session("l082-unified-" + charId, null, null);
    s.characterId(charId);
    s.account("l082-tester");
    return s;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void expectBusinessRejection(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      check(true, message);
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void expectIllegalArg(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(true, message);
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean cond, String message) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L082_UnifiedRaceTest failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception deleteFailure) {
          System.err.println("Temp file delete warning: " + deleteFailure.getMessage());
        }
      });
    } catch (Exception cleanupFailure) {
      System.err.println("Temp dir cleanup warning: " + cleanupFailure.getMessage());
    }
  }
}
