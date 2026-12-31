// 【模块职责】固化 L082 32 线程×150 轮并发爆破套件（单宝石抢双孔、五系统抢同堆叠材料）与 CAS 胶囊单测。
// 【上游入口与下游输出】独立临时 SQLite 库驱动真实服务与 L082_AtomicStackAndSocketGuard，输出守恒与互斥统计。
// 【线程模型与不变量】32 并发线程由 CountDownLatch 同步齐射；零偏差、零互斥破坏、零负堆叠、零超发、零未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后执行 java -ea -cp ... org.jfzr.redteam.race.JewelImprintCraftRaceTest 验证全量断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.CraftingService;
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
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class JewelImprintCraftRaceTest_PR1265 {
  private static final int THREADS = 32;
  private static final int ROUNDS = 150;
  private static final int CHAR_ID = 8201;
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

  private JewelImprintCraftRaceTest_PR1265() {}

  private record RaceStats(
      int volleys,
      int successes,
      int conservationDrift,
      int socketMutexViolation,
      int negStack,
      int overProduced,
      int unhandledEx) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l082-race-suite-");
    try {
      verifyGuardUnitTests(tempDir.resolve("guard-unit.db"));
      RaceStats s1 = runScenario1SingleJewelDualSockets(tempDir.resolve("scenario1.db"));
      assertZeroViolations("Scenario1(SingleJewelDualSockets)", s1, ROUNDS);
      RaceStats s2 = runScenario2FiveSystemsSharedMaterial(tempDir);
      assertZeroViolations("Scenario2(FiveSystemsSharedMat)", s2, ROUNDS * SCENARIO2_INITIAL_MAT);
      System.out.println(
          "PASS JewelImprintCraftRaceTest scenario1=" + s1 + " scenario2=" + s2);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      StarEngraveRuleCatalog.clearTestOverride();
      P12WaveRouter.shutdownAllBatchEngines();
      deleteRecursively(tempDir);
    }
  }

  private static void assertZeroViolations(String label, RaceStats stats, int expectedSuccesses) {
    check(stats.volleys() == THREADS * ROUNDS, label + " volleys mismatch: " + stats);
    check(stats.conservationDrift() == 0, label + " conservationDrift != 0: " + stats);
    check(stats.socketMutexViolation() == 0, label + " socketMutexViolation != 0: " + stats);
    check(stats.negStack() == 0, label + " negStack != 0: " + stats);
    check(stats.overProduced() == 0, label + " overProduced != 0: " + stats);
    check(stats.unhandledEx() == 0, label + " unhandledEx != 0: " + stats);
    check(stats.successes() == expectedSuccesses, label + " expected successes=" + expectedSuccesses + " got " + stats);
  }

  private static void verifyGuardUnitTests(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedGuardUnitSchema(db);
      verifyDeductExactStackCases(db);
      verifyCasUpdateJewelSocketCases(db);
      verifyResolveUniquePackageCases(db);
    }
  }

  private static void verifyDeductExactStackCases(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long rowA = insertInvRow(db, CHAR_ID, MATERIAL_TAB, 0, SHARED_MAT, 5, 0);
    long rowEquipped = insertInvRow(db, CHAR_ID, MATERIAL_TAB, 1, SHARED_MAT, 3, 1);

    int rem = dao.runAtomic(true, c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowA, 5, 2));
    check(rem == 3 && queryStackById(db, rowA) == 3, "partial CAS deduct should leave 3");

    long goldBefore = queryGold(db, CHAR_ID);
    boolean rolledBack = false;
    try {
      dao.runAtomic(true, c -> {
        execUpdate(c, "UPDATE game_character SET gold = gold - 500 WHERE id = ?", CHAR_ID);
        return L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowA, 5, 1);
      });
    } catch (BusinessRejectionException expected) {
      rolledBack = true;
    }
    check(rolledBack && queryGold(db, CHAR_ID) == goldBefore && queryStackById(db, rowA) == 3,
        "stale expectedStack CAS conflict must roll back same-tx gold debit");

    expectBusinessRejection(() -> dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID, rowEquipped, 3, 1)),
        "equipped=1 row must be rejected");
    expectBusinessRejection(() -> dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTx(c, CHAR_ID + 1, rowA, 3, 1)),
        "wrong characterId must be rejected");

    int afterDel = dao.runAtomic(true,
        c -> L082_AtomicStackAndSocketGuard.deductExactStackInTabInTx(c, CHAR_ID, rowA, MATERIAL_TAB, 3, 3));
    check(afterDel == 0 && queryStackById(db, rowA) == 0, "exact delete CAS must remove row");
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
    }), "duplicate initial socket insert must fail CAS");

    dao.runAtomic(true, c -> {
      L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
          c, CHAR_ID, equipId, 2, "", "", 2, "Shape_Circle", "Shape_Circle", JEWEL_ID, "");
      return null;
    });

    long goldBefore = queryGold(db, CHAR_ID);
    boolean casRolledBack = false;
    try {
      dao.runAtomic(true, c -> {
        execUpdate(c, "UPDATE game_character SET gold = gold - 777 WHERE id = ?", CHAR_ID);
        L082_AtomicStackAndSocketGuard.casUpdateJewelSocketInTx(
            c, CHAR_ID, equipId, 2, "", "", 2, "Shape_Circle", "Shape_Circle", "", JEWEL_ID);
        return null;
      });
    } catch (BusinessRejectionException expected) {
      casRolledBack = true;
    }
    check(casRolledBack && queryGold(db, CHAR_ID) == goldBefore,
        "stale jewel socket CAS conflict must roll back same-tx gold debit");
    check(JEWEL_ID.equals(queryPrimaryJewel(db, CHAR_ID, equipId)),
        "stale CAS must not overwrite existing primary jewel");
  }

  private static void verifyResolveUniquePackageCases(Database db) throws Exception {
    try (Connection conn = db.open()) {
      PackageResolution none =
          L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(!none.ok() && L082_AtomicStackAndSocketGuard.ERR_PACKAGE_SOURCE_NOT_UNIQUE.equals(none.errorCode()),
          "0 rows must return PACKAGE_SOURCE_NOT_UNIQUE");
    }

    long r1 = insertInvRow(db, CHAR_ID, CONSUME_TAB, 0, PKG_BOX, 2, 0);
    insertInvRow(db, CHAR_ID, CONSUME_TAB, 1, PKG_BOX, 1, 1);
    try (Connection conn = db.open()) {
      PackageResolution unique =
          L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(unique.ok() && unique.slot().rowId() == r1 && unique.slot().tab() == CONSUME_TAB
              && unique.slot().slot() == 0 && unique.slot().stackCount() == 2,
          "unique unequipped row should resolve while ignoring equipped row");
    }

    insertInvRow(db, CHAR_ID, CONSUME_TAB, 2, PKG_BOX, 3, 0);
    try (Connection conn = db.open()) {
      PackageResolution dup =
          L082_AtomicStackAndSocketGuard.resolveUniquePackageSlotInTx(conn, CHAR_ID, PKG_BOX);
      check(!dup.ok() && L082_AtomicStackAndSocketGuard.ERR_PACKAGE_SOURCE_NOT_UNIQUE.equals(dup.errorCode()),
          "2 unequipped rows must return PACKAGE_SOURCE_NOT_UNIQUE");
    }
  }

  private static RaceStats runScenario1SingleJewelDualSockets(Path dbPath) throws Exception {
    JewelRuleCatalog.setTestOverride(buildJewelRules());
    try (Database db = new Database(dbPath.toString())) {
      seedFullRaceSchema(db);
      long equipRowId = insertInvRow(db, CHAR_ID, EQUIP_TAB, 0, EQUIP_ID, 1, 1);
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

  private record RoundOutcome(int successes, int unhandledEx) {}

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
          Packet pkt = new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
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

  private static RaceStats runScenario2FiveSystemsSharedMaterial(Path tempDir) throws Exception {
    JewelRuleCatalog.setTestOverride(buildJewelRules());
    StarEngraveRuleCatalog.setTestOverride(buildStarRules());
    Path dbPath = tempDir.resolve("scenario2.db");
    Path craftRes = writeCraftingFixture(tempDir.resolve("craft-res"));
    try (Database db = new Database(dbPath.toString())) {
      seedFullRaceSchema(db);
      long[] equipRowIds = new long[7];
      for (int i = 0; i < 7; i++) {
        equipRowIds[i] = insertInvRow(db, CHAR_ID, EQUIP_TAB, i, EQUIP_ID, 1, i == 0 ? 1 : 0);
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
      Packet pkt = new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, tid, 0, MATERIAL_TAB, 0));
      JewelSocketService.makeJewelSocket(dao, CHAR_ID, session, pkt, ov);
      return Integer.valueOf(0).equals(ov.get("Result"));
    }
    if (tid < 14) {
      Map<String, Object> ov = new HashMap<>();
      Packet pkt = new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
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

  private static void seedGuardUnitSchema(Database db) throws Exception {
    execBatch(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)",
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
    insertInvRow(db, CHAR_ID, JEWEL_TAB, 0, JEWEL_ID, 1, 0);
  }

  private static void resetScenario2Round(Database db) throws Exception {
    execBatch(db,
        "UPDATE game_character SET gold = 10000000 WHERE id = " + CHAR_ID,
        "DELETE FROM character_inventory WHERE character_id = " + CHAR_ID
            + " AND item_id IN ('" + SHARED_MAT + "','" + CRAFT_OUT + "','" + PKG_BOX + "','" + PKG_REWARD + "')",
        "DELETE FROM p12_item_jewel_sockets WHERE character_id = " + CHAR_ID);
    deleteIfTableExists(db, "p12_item_star_engrave_pieces");
    deleteIfTableExists(db, "p12_item_star_engrave");
    insertInvRow(db, CHAR_ID, MATERIAL_TAB, 0, SHARED_MAT, SCENARIO2_INITIAL_MAT, 0);
    insertInvRow(db, CHAR_ID, CONSUME_TAB, 0, PKG_BOX, SCENARIO2_INITIAL_MAT, 0);
  }

  private static void deleteIfTableExists(Database db, String table) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      try (ResultSet rs = st.executeQuery(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
        if (rs.next()) {
          st.execute("DELETE FROM " + table);
        }
      }
    }
  }

  private static long insertInvRow(
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped)
      throws Exception {
    String sql = "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial,"
        + " item_serial_hi, item_id, item_row_id, stack_count, equipped, tab)"
        + " VALUES(?,?,?,?,0,?,0,?,?,?)";
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, System.nanoTime() & 0x7FFF_FFFFL);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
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
    Session s = new Session("l082-race-" + charId, null, null);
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
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("JewelImprintCraftRaceTest failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp directory cleanup best-effort
        }
      });
    } catch (Exception ignored) {
      // temp directory cleanup best-effort
    }
  }
}
