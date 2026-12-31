/* 【模块职责】定向安全回归验证图鉴远征(pet_serial=0)期间宠物改造互斥、投影关联与跨角色隔离。
 * 【上游入口与下游输出】联动 P12WaveRouter/P12PetTransformBridge 5 条线协议与 PetAndServantLifecycleService 实例/静态方法，校验零扣费回滚与解绑恢复。
 * 【线程模型与不变量】独占临时 SQLite 库并在结束时关闭批引擎与清理临时文件；图鉴远征绑定(pet_serial=0)与实体绑定保持完全一致的互斥语义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库与测试规则钩子，finally 中恢复 P12PetTransformBridge 默认规则与骰子。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12PetTransformBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L147PetExpeditionMutexBypassTest {
  private static final int CHAR_A = 3101;
  private static final int CHAR_B = 3102;
  private static final long PET_A_WOLF = 920001L;
  private static final long PET_A_FOX = 920002L;
  private static final long PET_B_WOLF = 920003L;
  private static final String WOLF_ID = "Pet_Wolf_Alpha";
  private static final String FOX_ID = "Pet_Fox_Beta";
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static int assertions;

  @FunctionalInterface
  private interface ThrowingWork {
    void run() throws Exception;
  }

  private L147PetExpeditionMutexBypassTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l147-pet-expedition-mutex-", ".db");
    try {
      runSuite(dbFile);
      System.out.println("L147PetExpeditionMutexBypassTest PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      P12PetTransformBridge.resetPercentageRollerForTest();
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void runSuite(Path dbFile) throws Exception {
    LifecycleRules rules = buildRules();
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 125);
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedSchema(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        seedPetsAndMaterials(db, lifecycle);

        Session sessionA = makeSession(CHAR_A, 61001, "CharA");
        Session sessionB = makeSession(CHAR_B, 61002, "CharB");

        insertCollectionBinding(db, CHAR_A, 0, WOLF_ID);
        verifyTwoArgCheckAndProjectionsWhileBound(db, lifecycle);
        verifyBridgeRejectsAllFiveOpsWithoutMutation(db, sessionA, lifecycle);
        verifyDomainServiceRejectsAllTransformMethods(db, lifecycle, rules);
        verifyCrossCharacterIsolation(db, sessionB, lifecycle);

        deleteCollectionBindings(db, CHAR_A);
        verifyRecoveryAfterUnbind(db, sessionA, lifecycle);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static LifecycleRules buildRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 1, 1000L)),
        new TransformRules(
            TALENT_STONE, 1, 600L,
            SHAPE_STONE, 1, 400L,
            RESTORE_STONE, 1, 200L,
            REROLL_STONE, 1, 500L,
            50, 150));
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia) VALUES "
              + "(3101, 8101, 'CharA', 20000, 0), (3102, 8102, 'CharB', 20000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + "owner INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL, pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner, slot))");
    }
  }

  private static void seedPetsAndMaterials(Database db, PetAndServantLifecycleService lifecycle)
      throws Exception {
    lifecycle.hatchOrAdoptPet(CHAR_A, PET_A_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_A, PET_A_WOLF, 150L);
    lifecycle.setPetTalent(CHAR_A, PET_A_WOLF, "Talent_Crit_Boost");
    insertMaterial(db, CHAR_A, 99, SHAPE_STONE, 1);
    lifecycle.changePetShape(CHAR_A, PET_A_WOLF, "Shape_Wolf_Alt");

    lifecycle.hatchOrAdoptPet(CHAR_A, PET_A_FOX, FOX_ID, 80, 100, "Shape_Fox_Orig");
    lifecycle.setPetTalent(CHAR_A, PET_A_FOX, "Talent_Fox_Speed");

    lifecycle.hatchOrAdoptPet(CHAR_B, PET_B_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_B, PET_B_WOLF, 150L);
    lifecycle.setPetTalent(CHAR_B, PET_B_WOLF, "Talent_Wolf_B");

    seedAllMaterials(db, CHAR_A);
    seedAllMaterials(db, CHAR_B);
  }

  private static void seedAllMaterials(Database db, int characterId) throws Exception {
    insertMaterial(db, characterId, 1, EVOLVE_STONE, 5);
    insertMaterial(db, characterId, 2, TALENT_STONE, 5);
    insertMaterial(db, characterId, 3, SHAPE_STONE, 5);
    insertMaterial(db, characterId, 4, RESTORE_STONE, 5);
    insertMaterial(db, characterId, 5, REROLL_STONE, 5);
  }

  private static void verifyTwoArgCheckAndProjectionsWhileBound(
      Database db, PetAndServantLifecycleService lifecycle) throws Exception {
    // 插入第二条同 (owner, pet_id) 绑定，验证 listPetProjectionsInTx 不会因多行连接产生重复投影
    insertCollectionBinding(db, CHAR_A, 1, WOLF_ID);
    try (Connection conn = db.open()) {
      require(
          PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A_WOLF),
          "2-arg isPetInExpeditionInTx detects pet_serial=0 binding for CHAR_A");
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A_FOX),
          "2-arg isPetInExpeditionInTx does not flag unrelated pet of CHAR_A");
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_B_WOLF),
          "2-arg isPetInExpeditionInTx isolates CHAR_B same pet_id");

      List<PetProjection> projA = lifecycle.listPetProjectionsInTx(conn, CHAR_A);
      require(projA.size() == 2, "CHAR_A projection list has exact 2 unique rows");
      PetProjection wolfA = findProjection(projA, PET_A_WOLF);
      PetProjection foxA = findProjection(projA, PET_A_FOX);
      require(wolfA.onExpedition(), "CHAR_A Wolf projection onExpedition=true");
      require(!foxA.onExpedition(), "CHAR_A Fox projection onExpedition=false");

      List<PetProjection> projB = lifecycle.listPetProjectionsInTx(conn, CHAR_B);
      require(projB.size() == 1, "CHAR_B projection list has 1 row");
      require(!projB.get(0).onExpedition(), "CHAR_B same pet_id projection onExpedition=false");
    }
    deleteCollectionBindingSlot(db, CHAR_A, 1);
  }

  private static void verifyBridgeRejectsAllFiveOpsWithoutMutation(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle) throws Exception {
    long goldBefore = readGold(db, CHAR_A);
    PetInstance wolfBefore = lifecycle.getPet(CHAR_A, PET_A_WOLF).orElseThrow();
    PetInstance foxBefore = lifecycle.getPet(CHAR_A, PET_A_FOX).orElseThrow();

    Map<String, Object> rEvolve = dispatch(db, sessionA,
        P12InventoryTransformService.OP_EVOLVE_PET,
        P12PetTransformBridge.encodeEvolvePetRequest(PET_A_WOLF, "Shape_Wolf_Evolved"));
    Map<String, Object> rTransferSrc = dispatch(db, sessionA,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        P12PetTransformBridge.encodeTransferPetTalentRequest(PET_A_WOLF, PET_A_FOX));
    Map<String, Object> rTransferDst = dispatch(db, sessionA,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        P12PetTransformBridge.encodeTransferPetTalentRequest(PET_A_FOX, PET_A_WOLF));
    Map<String, Object> rShape = dispatch(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
        P12PetTransformBridge.encodeChangePetShapeRequest(PET_A_WOLF, "Shape_Wolf_New"));
    Map<String, Object> rRestore = dispatch(db, sessionA,
        P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
        P12PetTransformBridge.encodeRestorePetShapeRequest(PET_A_WOLF));
    Map<String, Object> rReroll = dispatch(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        P12PetTransformBridge.encodeChangePetStatPctRequest(PET_A_WOLF));

    require(resultCode(rEvolve) == 1, "0xF6D6 rejected during collection expedition");
    require(resultCode(rTransferSrc) == 1, "0xF92D (source) rejected during collection expedition");
    require(resultCode(rTransferDst) == 1, "0xF92D (target) rejected during collection expedition");
    require(resultCode(rShape) == 1, "0x27CF rejected during collection expedition");
    require(resultCode(rRestore) == 1, "0x0EC0 rejected during collection expedition");
    require(resultCode(rReroll) == 1, "0xB1D5 rejected during collection expedition");

    require(readGold(db, CHAR_A) == goldBefore, "gold untouched across all 5 rejected ops");
    require(countItem(db, CHAR_A, EVOLVE_STONE) == 5, "evolve stone untouched");
    require(countItem(db, CHAR_A, TALENT_STONE) == 5, "talent stone untouched");
    require(countItem(db, CHAR_A, SHAPE_STONE) == 5, "shape stone untouched");
    require(countItem(db, CHAR_A, RESTORE_STONE) == 5, "restore stone untouched");
    require(countItem(db, CHAR_A, REROLL_STONE) == 5, "reroll stone untouched");
    require(lifecycle.getPet(CHAR_A, PET_A_WOLF).orElseThrow().equals(wolfBefore), "wolf state unchanged");
    require(lifecycle.getPet(CHAR_A, PET_A_FOX).orElseThrow().equals(foxBefore), "fox state unchanged");
  }

  private static void verifyDomainServiceRejectsAllTransformMethods(
      Database db, PetAndServantLifecycleService lifecycle, LifecycleRules rules) throws Exception {
    long now = 1_760_000_100L;
    try (Connection conn = db.open()) {
      expectExpeditionError(
          () -> lifecycle.evolvePetInTx(conn, CHAR_A, PET_A_WOLF, "Shape_Wolf_Evolved"),
          "instance evolvePetInTx");
      expectExpeditionError(
          () -> lifecycle.changePetShapeInTx(conn, CHAR_A, PET_A_WOLF, "Shape_Wolf_New"),
          "instance changePetShapeInTx");
      expectExpeditionError(
          () -> lifecycle.restorePetShapeInTx(conn, CHAR_A, PET_A_WOLF),
          "instance restorePetShapeInTx");
      expectExpeditionError(
          () -> lifecycle.transferPetTalentInTx(conn, CHAR_A, PET_A_WOLF, PET_A_FOX),
          "instance transferPetTalentInTx (source on expedition)");
      expectExpeditionError(
          () -> lifecycle.transferPetTalentInTx(conn, CHAR_A, PET_A_FOX, PET_A_WOLF),
          "instance transferPetTalentInTx (target on expedition)");
      expectExpeditionError(
          () -> lifecycle.reidentifyPetInTx(conn, CHAR_A, PET_A_WOLF, "Talent_Rerolled"),
          "instance reidentifyPetInTx");
      expectExpeditionError(
          () -> lifecycle.changePetStatusPercentageInTx(conn, CHAR_A, PET_A_WOLF, 120),
          "instance changePetStatusPercentageInTx");

      expectExpeditionError(
          () -> PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_A, PET_A_WOLF, "Shape_Wolf_Evolved", rules, now),
          "static evolvePetInTx");
      expectExpeditionError(
          () -> PetAndServantLifecycleService.changePetShapeInTx(
              conn, CHAR_A, PET_A_WOLF, "Shape_Wolf_New", now),
          "static changePetShapeInTx");
      expectExpeditionError(
          () -> PetAndServantLifecycleService.restorePetShapeInTx(conn, CHAR_A, PET_A_WOLF, now),
          "static restorePetShapeInTx");
      expectExpeditionError(
          () -> PetAndServantLifecycleService.transferPetTalentInTx(
              conn, CHAR_A, PET_A_WOLF, PET_A_FOX, now),
          "static transferPetTalentInTx (source on expedition)");
      expectExpeditionError(
          () -> PetAndServantLifecycleService.transferPetTalentInTx(
              conn, CHAR_A, PET_A_FOX, PET_A_WOLF, now),
          "static transferPetTalentInTx (target on expedition)");
      expectExpeditionError(
          () -> PetAndServantLifecycleService.changePetStatusPercentageInTx(
              conn, CHAR_A, PET_A_WOLF, 120, rules.transformRules(), now),
          "static changePetStatusPercentageInTx");
    }
  }

  private static void verifyCrossCharacterIsolation(
      Database db, Session sessionB, PetAndServantLifecycleService lifecycle) throws Exception {
    Map<String, Object> shapeB = dispatch(db, sessionB,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
        P12PetTransformBridge.encodeChangePetShapeRequest(PET_B_WOLF, "Shape_Wolf_B_Custom"));
    require(resultCode(shapeB) == 0, "CHAR_B same pet_id changePetShape succeeds while CHAR_A bound");
    require(
        "Shape_Wolf_B_Custom".equals(lifecycle.getPet(CHAR_B, PET_B_WOLF).orElseThrow().shapeId()),
        "CHAR_B pet shape persisted");
  }

  private static void verifyRecoveryAfterUnbind(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle) throws Exception {
    try (Connection conn = db.open()) {
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A_WOLF),
          "2-arg isPetInExpeditionInTx false after unbind");
      PetProjection wolfA = findProjection(lifecycle.listPetProjectionsInTx(conn, CHAR_A), PET_A_WOLF);
      require(!wolfA.onExpedition(), "projection onExpedition=false after unbind");
    }

    Map<String, Object> rRestore = dispatch(db, sessionA,
        P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
        P12PetTransformBridge.encodeRestorePetShapeRequest(PET_A_WOLF));
    Map<String, Object> rShape = dispatch(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
        P12PetTransformBridge.encodeChangePetShapeRequest(PET_A_WOLF, "Shape_Wolf_PostUnbind"));
    Map<String, Object> rReroll = dispatch(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        P12PetTransformBridge.encodeChangePetStatPctRequest(PET_A_WOLF));
    Map<String, Object> rTransfer = dispatch(db, sessionA,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        P12PetTransformBridge.encodeTransferPetTalentRequest(PET_A_WOLF, PET_A_FOX));
    Map<String, Object> rEvolve = dispatch(db, sessionA,
        P12InventoryTransformService.OP_EVOLVE_PET,
        P12PetTransformBridge.encodeEvolvePetRequest(PET_A_WOLF, "Shape_Wolf_Stage1"));

    require(resultCode(rRestore) == 0, "0x0EC0 succeeds after unbind");
    require(resultCode(rShape) == 0, "0x27CF succeeds after unbind");
    require(resultCode(rReroll) == 0, "0xB1D5 succeeds after unbind");
    require(resultCode(rTransfer) == 0, "0xF92D succeeds after unbind");
    require(resultCode(rEvolve) == 0, "0xF6D6 succeeds after unbind");

    PetInstance after = lifecycle.getPet(CHAR_A, PET_A_WOLF).orElseThrow();
    require(after.evolveStage() == 1, "evolveStage=1 after unbind");
    require(after.statusPercentage() == 125, "statusPercentage=125 after unbind");
    require("Shape_Wolf_Stage1".equals(after.shapeId()), "shapeId updated after unbind");
  }

  private static void expectExpeditionError(ThrowingWork work, String label) throws Exception {
    try {
      work.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == Reason.PET_ON_EXPEDITION,
          label + " threw expected PET_ON_EXPEDITION (got " + ex.reason() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(PET_ON_EXPEDITION) for " + label);
  }

  private static PetProjection findProjection(List<PetProjection> list, long petSerial) {
    for (PetProjection proj : list) {
      if (proj.petSerial() == petSerial) {
        return proj;
      }
    }
    throw new AssertionError("Projection not found for petSerial=" + petSerial);
  }

  private static Map<String, Object> dispatch(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    require(handled && sink.size() == 1, "dispatched single reply for op=" + opcode);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    require(decoded != null, "decoded reply for op=" + opcode);
    return decoded;
  }

  private static int resultCode(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static Session makeSession(int characterId, int serial, String account) {
    Session session = new Session("l147-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static void insertCollectionBinding(Database db, int owner, int slot, String petId)
      throws Exception {
    String sql =
        "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count) "
            + "VALUES (?, ?, ?, 0, 0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, owner);
      ps.setInt(2, slot);
      ps.setString(3, petId);
      ps.executeUpdate();
    }
  }

  private static void deleteCollectionBindingSlot(Database db, int owner, int slot)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM p9_explore_pet_binding WHERE owner = ? AND slot = ?")) {
      ps.setInt(1, owner);
      ps.setInt(2, slot);
      ps.executeUpdate();
    }
  }

  private static void deleteCollectionBindings(Database db, int owner) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM p9_explore_pet_binding WHERE owner = ?")) {
      ps.setInt(1, owner);
      ps.executeUpdate();
    }
  }

  private static void insertMaterial(
      Database db, int characterId, int slotIndex, String itemId, int stackCount) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, tab, slot_index) "
            + "VALUES (?, ?, ?, 0, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.setInt(3, stackCount);
      ps.setInt(4, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.setInt(5, slotIndex);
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

  private static int countItem(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L147PetExpeditionMutexBypassTest failed: " + label);
    }
  }
}
