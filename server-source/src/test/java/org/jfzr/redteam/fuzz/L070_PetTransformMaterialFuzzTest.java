/* 【模块职责】实弹红队边界压测套件，验证 L070 宠物变换材料防线胶囊阻断过期/负槽位材料并保留基线探针。
 * 【上游入口与下游输出】独立创建临时 SQLite 库，直调 L070_PetTransformMaterialGuard 与 P12WaveRouter/P12PetTransformBridge 校验交易与同步结果。
 * 【线程模型与不变量】独占临时库并在 finally 清理 .db/-wal/-shm 与测试钩子；任何失败路径保证金币与材料零部分扣减。
 * 【安全修改指南（供人类与轻量 AI 阅读）】使用 JDK 21 编译运行本类；次日 1 行接线合入后探针将自动观测到基线阻断生效。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12PetTransformBridge;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L070_PetTransformMaterialGuard;
import org.jfzr.redteam.guards.L070_PetTransformMaterialGuard.MaterialStack;
import org.jfzr.session.Session;

public final class L070_PetTransformMaterialFuzzTest {
  private static final int CHAR_ID = 3001;
  private static final long PET_EVOLVE_VALID = 920001L;
  private static final long PET_TALENT_SELF = 920002L;
  private static final long PET_PROBE_VB1 = 920003L;
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String EXPIRED_TIME = "2020-01-01 00:00:00";
  private static final String FUTURE_TIME = "2099-12-31 23:59:59";
  private static int assertions;

  private L070_PetTransformMaterialFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l070-pet-transform-fuzz-", ".db");
    Path legacyDbFile = Files.createTempFile("l070-pet-transform-legacy-", ".db");
    try {
      runAll(dbFile, legacyDbFile);
      System.out.println("L070_PetTransformMaterialFuzzTest PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      P12PetTransformBridge.resetPercentageRollerForTest();
      cleanupDbFiles(dbFile);
      cleanupDbFiles(legacyDbFile);
    }
  }

  private static void runAll(Path dbFile, Path legacyDbFile) throws Exception {
    LifecycleRules rules = buildTestRules();
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 125);

    verifyGuardInMemoryAssertions();
    verifyLegacySchemaWithoutExpireOrTabColumns(legacyDbFile);

    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedSchemaWithExpireTime(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        seedPets(lifecycle);

        Session session = makeSession(CHAR_ID, 60001, "RedTeamTester");
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

        verifyGuardRejectsExpiredPositiveMaterial(db, dao);
        verifyGuardRejectsNegativeSlotMaterial(db, dao);
        verifyGuardMixedStacksDeductsOnlyValidAndRollsBackWhenShort(db, dao);
        verifySelfTalentTransferRejectedControl(db, session);
        verifyPositiveEvolveWithValidNonNegativeMaterial(db, dao, session, lifecycle);
        verifyBaselineBridgeProbeVb1(db, dao, session, lifecycle);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyGuardInMemoryAssertions() {
    long nowSec = 1_767_139_200L; // 2025-12-31T00:00:00Z
    L070_PetTransformMaterialGuard.assertSafeStackDeduction(0, null, nowSec);
    L070_PetTransformMaterialGuard.assertSafeStackDeduction(3, "", nowSec);
    L070_PetTransformMaterialGuard.assertSafeStackDeduction(5, FUTURE_TIME, nowSec);
    L070_PetTransformMaterialGuard.assertSafeStackDeduction(5, "2099-12-31T23:59:59Z", nowSec);

    requireRejected(
        () -> L070_PetTransformMaterialGuard.assertSafeStackDeduction(-5, null, nowSec),
        "negative slot_index=-5 rejected");
    requireRejected(
        () -> L070_PetTransformMaterialGuard.assertSafeStackDeduction(-1, FUTURE_TIME, nowSec),
        "negative slot_index=-1 with future expire rejected");
    requireRejected(
        () -> L070_PetTransformMaterialGuard.assertSafeStackDeduction(2, EXPIRED_TIME, nowSec),
        "expired SQLite timestamp rejected");
    requireRejected(
        () ->
            L070_PetTransformMaterialGuard.assertSafeStackDeduction(
                2, "2025-12-31 00:00:00", nowSec),
        "boundary expire_time == now rejected");
    requireRejected(
        () ->
            L070_PetTransformMaterialGuard.assertSafeStackDeduction(2, "not-a-timestamp", nowSec),
        "malformed expire_time fails closed");
  }

  private static void verifyLegacySchemaWithoutExpireOrTabColumns(Path legacyDbFile)
      throws Exception {
    try (Database legacyDb = new Database(legacyDbFile.toString(), SoloBalance.VANILLA);
        Connection conn = legacyDb.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, slot_index) "
              + "VALUES (3001, 'Pet_Evolve_Stone_T1', 5, 0, -5), "
              + "(3001, 'Pet_Evolve_Stone_T1', 3, 0, 2)");

      String filter = L070_PetTransformMaterialGuard.buildValidMaterialFilterSql(conn);
      require(filter.contains("slot_index >= 0"), "legacy filter enforces slot_index >= 0");
      require(!filter.contains("expire_time"), "legacy filter omits expire_time when column absent");

      List<MaterialStack> stacks =
          L070_PetTransformMaterialGuard.loadValidMaterialStacks(conn, CHAR_ID, EVOLVE_STONE);
      require(stacks.size() == 1, "legacy load skips negative slot");
      require(stacks.get(0).slot() == 2, "legacy load keeps positive slot=2");
      require(
          stacks.get(0).tab() == PetAndServantLifecycleService.PET_MATERIAL_TAB,
          "legacy load falls back to PET_MATERIAL_TAB=8");
    }
  }

  private static void verifyGuardRejectsExpiredPositiveMaterial(Database db, P12WaveStateDao dao)
      throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, 1, EVOLVE_STONE, 5, 0, EXPIRED_TIME);

    try (Connection conn = db.open()) {
      String filter = L070_PetTransformMaterialGuard.buildValidMaterialFilterSql(conn);
      require(filter.contains("slot_index >= 0"), "filter checks slot_index >= 0");
      require(filter.contains("julianday(expire_time)"), "filter checks expire_time");
      List<MaterialStack> valid =
          L070_PetTransformMaterialGuard.loadValidMaterialStacks(conn, CHAR_ID, EVOLVE_STONE);
      require(valid.isEmpty(), "expired positive-slot material excluded");
    }

    boolean rejected = runGuardedCostTx(dao, CHAR_ID, 1000L, EVOLVE_STONE, 2);
    require(rejected, "expired material deduction rejected");
    require(readGold(db, CHAR_ID) == 10_000L, "gold rolled back on expired material rejection");
    require(countAllStacks(db, CHAR_ID, EVOLVE_STONE) == 5, "expired stack untouched on rollback");
  }

  private static void verifyGuardRejectsNegativeSlotMaterial(Database db, P12WaveStateDao dao)
      throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, -5, EVOLVE_STONE, 4, 0, "");
    insertMaterial(db, CHAR_ID, 8, -2, EVOLVE_STONE, 4, 0, EXPIRED_TIME);

    try (Connection conn = db.open()) {
      List<MaterialStack> valid =
          L070_PetTransformMaterialGuard.loadValidMaterialStacks(conn, CHAR_ID, EVOLVE_STONE);
      require(valid.isEmpty(), "negative-slot materials excluded regardless of expiry");
    }

    boolean rejected = runGuardedCostTx(dao, CHAR_ID, 1000L, EVOLVE_STONE, 2);
    require(rejected, "negative-slot material deduction rejected");
    require(readGold(db, CHAR_ID) == 10_000L, "gold rolled back on negative-slot rejection");
    require(countAllStacks(db, CHAR_ID, EVOLVE_STONE) == 8, "negative-slot rows untouched");
  }

  private static void verifyGuardMixedStacksDeductsOnlyValidAndRollsBackWhenShort(
      Database db, P12WaveStateDao dao) throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, -5, EVOLVE_STONE, 10, 0, "");
    insertMaterial(db, CHAR_ID, 8, 0, EVOLVE_STONE, 10, 0, EXPIRED_TIME);
    insertMaterial(db, CHAR_ID, 8, 2, EVOLVE_STONE, 1, 0, "");
    insertMaterial(db, CHAR_ID, 8, 4, EVOLVE_STONE, 2, 0, FUTURE_TIME);

    // Valid total is 3 (slot=2 has 1, slot=4 has 2); asking for 4 must fail atomically.
    boolean shortRejected = runGuardedCostTx(dao, CHAR_ID, 1000L, EVOLVE_STONE, 4);
    require(shortRejected, "mixed stacks with insufficient valid count rejected");
    require(readGold(db, CHAR_ID) == 10_000L, "gold rolled back when valid count short");
    require(readSlotStack(db, CHAR_ID, 2) == 1, "slot=2 untouched after rollback");
    require(readSlotStack(db, CHAR_ID, 4) == 2, "slot=4 untouched after rollback");

    // Asking for 2 must deduct slot=2 (1) and slot=4 (1), never touching slot=-5 or slot=0.
    List<InventorySlotSync> synced =
        dao.runAtomic(
            true,
            conn -> L070_PetTransformMaterialGuard.deductValidMaterial(conn, CHAR_ID, EVOLVE_STONE, 2));
    require(synced.size() == 2, "deducted across two valid positive slots");
    require(synced.get(0).slot() == 2 && synced.get(1).slot() == 4, "synced slots are 2 and 4");
    require(readSlotStack(db, CHAR_ID, -5) == 10, "negative slot=-5 untouched");
    require(readSlotStack(db, CHAR_ID, 0) == 10, "expired slot=0 untouched");
    require(readSlotStack(db, CHAR_ID, 2) == 0, "valid slot=2 fully consumed");
    require(readSlotStack(db, CHAR_ID, 4) == 1, "valid slot=4 decremented to 1");
  }

  private static void verifySelfTalentTransferRejectedControl(Database db, Session session)
      throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, 1, TALENT_STONE, 2, 0, FUTURE_TIME);

    Map<String, Object> reply =
        dispatchAndDecode(
            db,
            session,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(
                PET_TALENT_SELF, PET_TALENT_SELF));
    require(((Number) reply.get("Result")).intValue() == 1, "0xF92D self transfer rejected");
    require(readGold(db, CHAR_ID) == 10_000L, "gold untouched on self talent transfer");
    require(countAllStacks(db, CHAR_ID, TALENT_STONE) == 2, "talent stone untouched");
  }

  private static void verifyPositiveEvolveWithValidNonNegativeMaterial(
      Database db, P12WaveStateDao dao, Session session, PetAndServantLifecycleService lifecycle)
      throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, 3, EVOLVE_STONE, 2, 0, FUTURE_TIME);

    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_EVOLVE_VALID, "Shape_Valid_S1"));
    P12InventoryTransformService.handle(dao, CHAR_ID, session, "ItemTransformSystem", pkt, overrides);

    require(((Number) overrides.get("Result")).intValue() == 0, "valid evolve succeeded");
    require(readGold(db, CHAR_ID) == 9_000L, "valid evolve deducted 1000 gold");
    require(readSlotStack(db, CHAR_ID, 3) == 0, "valid slot=3 material consumed");
    List<?> synced = (List<?>) overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    require(synced != null && synced.size() == 1, "valid evolve published 1 inventory sync");
    InventorySlotSync slotSync = (InventorySlotSync) synced.get(0);
    require(slotSync.tab() == 8 && slotSync.slot() == 3, "valid evolve synced non-negative slot=3");
    require(
        lifecycle.getPet(CHAR_ID, PET_EVOLVE_VALID).orElseThrow().evolveStage() == 1,
        "pet evolved to stage 1");
  }

  private static void verifyBaselineBridgeProbeVb1(
      Database db, P12WaveStateDao dao, Session session, PetAndServantLifecycleService lifecycle)
      throws Exception {
    clearInventory(db, CHAR_ID);
    setGold(db, CHAR_ID, 10_000L);
    insertMaterial(db, CHAR_ID, 8, -5, EVOLVE_STONE, 2, 0, EXPIRED_TIME);

    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet pkt =
        new Packet(
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_PROBE_VB1, "Shape_Probe_S1"));
    P12InventoryTransformService.handle(dao, CHAR_ID, session, "ItemTransformSystem", pkt, overrides);

    int result = ((Number) overrides.get("Result")).intValue();
    if (result == 0) {
      // Pre-wiring baseline observation (commit 7762519c): documents V-B1 until 1-line bridge patch lands.
      List<?> synced = (List<?>) overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      require(synced != null && !synced.isEmpty(), "baseline V-B1 probe observed inventory sync");
      InventorySlotSync leaked = (InventorySlotSync) synced.get(0);
      require(
          leaked.tab() == 8 && leaked.slot() == -5 && leaked.acquiredDelta() == 0,
          "baseline V-B1 probe reproduced InventorySlotSync[tab=8, slot=-5, acquiredDelta=0]");
      System.out.println(
          "PROBE[V-B1][UNWIRED_BASELINE]: Result=0 leaked=" + leaked + " (awaiting 1-line wiring)");
    } else {
      // Post-wiring gate: once P12PetTransformBridge calls L070_PetTransformMaterialGuard, V-B1 is blocked.
      require(result == 1, "wired bridge blocked V-B1 with Result=1");
      require(readGold(db, CHAR_ID) == 10_000L, "wired bridge preserved gold on V-B1 rejection");
      require(readSlotStack(db, CHAR_ID, -5) == 2, "wired bridge preserved slot=-5 row");
      require(
          lifecycle.getPet(CHAR_ID, PET_PROBE_VB1).orElseThrow().evolveStage() == 0,
          "wired bridge kept pet at stage 0");
      System.out.println("PROBE[V-B1][WIRED_GUARD_ACTIVE]: Result=1 blocked cleanly");
    }
  }

  private static boolean runGuardedCostTx(
      P12WaveStateDao dao, int characterId, long goldCost, String itemId, int count) {
    try {
      dao.runAtomic(
          true,
          conn -> {
            try (PreparedStatement ps =
                conn.prepareStatement(
                    "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?")) {
              ps.setLong(1, goldCost);
              ps.setInt(2, characterId);
              ps.setLong(3, goldCost);
              if (ps.executeUpdate() != 1) {
                throw new BusinessRejectionException("Insufficient gold");
              }
            }
            L070_PetTransformMaterialGuard.deductValidMaterial(conn, characterId, itemId, count);
            return null;
          });
      return false;
    } catch (BusinessRejectionException rejected) {
      return true;
    }
  }

  private static LifecycleRules buildTestRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 2, 1000L)),
        new TransformRules(
            TALENT_STONE, 1, 600L,
            "Pet_Shape_Change_Stone", 1, 400L,
            "Pet_Shape_Restore_Stone", 1, 200L,
            "Pet_Stat_Reroll_Stone", 1, 500L,
            50, 150));
  }

  private static void seedSchemaWithExpireTime(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia) "
              + "VALUES (3001, 8001, 'RedTeamTester', 10000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, expire_time TEXT DEFAULT '',"
              + "item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + "character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + "pet_serial INTEGER NOT NULL PRIMARY KEY)");
    }
  }

  private static void seedPets(PetAndServantLifecycleService lifecycle) {
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_EVOLVE_VALID, "Pet_Wolf", 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_ID, PET_EVOLVE_VALID, 150L);
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_TALENT_SELF, "Pet_Fox", 80, 100, "Shape_Fox_Orig");
    lifecycle.setPetTalent(CHAR_ID, PET_TALENT_SELF, "Talent_Crit");
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_PROBE_VB1, "Pet_Hawk", 80, 100, "Shape_Hawk_Orig");
    lifecycle.addExperience(CHAR_ID, PET_PROBE_VB1, 150L);
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    require(handled && sink.size() == 1, "dispatched single reply for op=" + opcode);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    require(decoded != null, "wire decode succeeded");
    return decoded;
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session s = new Session("l070-fuzz-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(serial);
    s.account(accountName);
    return s;
  }

  private static void insertMaterial(
      Database db,
      int characterId,
      int tab,
      int slotIndex,
      String itemId,
      int stackCount,
      int equipped,
      String expireTime)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, tab, slot_index, expire_time) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.setInt(3, stackCount);
      ps.setInt(4, equipped);
      ps.setInt(5, tab);
      ps.setInt(6, slotIndex);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void clearInventory(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM character_inventory WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  private static void setGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countAllStacks(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readSlotStack(Database db, int characterId, int slotIndex) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND slot_index = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void requireRejected(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void require(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L070_PetTransformMaterialFuzzTest failed: " + label);
    }
  }

  private static void cleanupDbFiles(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }
}
