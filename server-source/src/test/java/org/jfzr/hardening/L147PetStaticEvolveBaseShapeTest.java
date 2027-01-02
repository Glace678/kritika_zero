/* 【模块职责】定向回归验证 PetAndServantLifecycleService 静态 evolvePetInTx 与实例重载对齐的 base_shape_id 同步语义。
 * 【上游入口与下游输出】直接调用静态 evolvePetInTx / restorePetShapeInTx 并联动 P12WaveRouter/P12PetTransformBridge 0x0EC0 还原路径，核对落库形态与零扣费保护。
 * 【线程模型与不变量】独占临时 SQLite 库并在 finally 释放批引擎、重置测试规则与清理临时文件；未换形宠物进化后 base_shape_id 同步更新，已换形宠物保留原非空 base_shape_id。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库与测试规则钩子，修改后通过 javac/java 直接运行本类及 L147PetExpeditionMutexBypassTest 验证。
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
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L147PetStaticEvolveBaseShapeTest {
  private static final int CHAR_ID = 4101;
  private static final long PET_SHOP_ADOPTED = 930001L;
  private static final long PET_CUSTOM_SHAPED = 930002L;
  private static final long PET_UNSHAPED_SAME = 930003L;
  private static final long PET_BACKFILL_BASE = 930004L;
  private static final long PET_BOTH_EMPTY = 930005L;
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_L147_Static";
  private static final String SHAPE_STONE = "Pet_Shape_Stone_L147_Static";
  private static final String RESTORE_STONE = "Pet_Restore_Stone_L147_Static";
  private static final long NOW_SEC = 1_760_001_000L;
  private static int assertions;

  private L147PetStaticEvolveBaseShapeTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l147-pet-static-evolve-base-shape-", ".db");
    try {
      runSuite(dbFile);
      System.out.println("L147PetStaticEvolveBaseShapeTest PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void runSuite(Path dbFile) throws Exception {
    LifecycleRules rules = buildRules();
    P12PetTransformBridge.setRulesForTest(rules);
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedSchema(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);

        verifyShopAdoptedEmptyBaseShapeSyncAndRestoreGuard(db, lifecycle, rules);
        verifyCustomShapedPetPreservesOriginalBaseShape(db, lifecycle, rules);
        verifySameBaseShapeAndStageOnlyEdgeCases(db, lifecycle, rules);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyShopAdoptedEmptyBaseShapeSyncAndRestoreGuard(
      Database db, PetAndServantLifecycleService lifecycle, LifecycleRules rules) throws Exception {
    // 场景一：商店领养宠物（初始 shape_id="" 且 base_shape_id=""）经静态 evolvePetInTx 进化至新形态
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_SHOP_ADOPTED, "Pet_Shop_Wolf", 80, 100, "");
    lifecycle.addExperience(CHAR_ID, PET_SHOP_ADOPTED, 150L);
    insertMaterial(db, CHAR_ID, 1, RESTORE_STONE, 3);

    PetInstance evolved;
    try (Connection conn = db.open()) {
      evolved =
          PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_ID, PET_SHOP_ADOPTED, "Shape_Wolf_Evolved_T1", rules, NOW_SEC);
    }
    require(evolved.evolveStage() == 1, "商店领养宠物进化阶段应为 1");
    require("Shape_Wolf_Evolved_T1".equals(evolved.shapeId()), "返回对象 shapeId 应更新为进化形态");
    require("Shape_Wolf_Evolved_T1".equals(evolved.baseShapeId()), "返回对象 baseShapeId 应同步更新为进化形态");

    PetInstance persisted = lifecycle.getPet(CHAR_ID, PET_SHOP_ADOPTED).orElseThrow();
    require("Shape_Wolf_Evolved_T1".equals(persisted.shapeId()), "落库 shape_id 应为进化形态");
    require("Shape_Wolf_Evolved_T1".equals(persisted.baseShapeId()), "落库 base_shape_id 应同步为进化形态");

    long goldBefore = readGold(db, CHAR_ID);
    int restoreMatBefore = countItem(db, CHAR_ID, RESTORE_STONE);

    // 直接调用静态 restorePetShapeInTx 必须抛 TRANSFORM_REQUIREMENT_NOT_MET
    try (Connection conn = db.open()) {
      expectTransformNotMet(
          () -> PetAndServantLifecycleService.restorePetShapeInTx(
              conn, CHAR_ID, PET_SHOP_ADOPTED, NOW_SEC + 10L),
          "进化后静态 restorePetShapeInTx 应拒绝还原");
    }

    // 经 0x0EC0 桥接调用还原必须被拒绝且零扣金币、零扣材料、不清空 shape_id
    Session session = makeSession(CHAR_ID, 71001, "CharStaticEvolve");
    Map<String, Object> restoreReply =
        dispatch(
            db,
            session,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_SHOP_ADOPTED));
    require(resultCode(restoreReply) == 1, "0x0EC0 还原应返回失败结果码");
    require(readGold(db, CHAR_ID) == goldBefore, "还原被拒绝时金币不得扣减");
    require(countItem(db, CHAR_ID, RESTORE_STONE) == restoreMatBefore, "还原被拒绝时材料不得扣减");

    PetInstance afterRestoreAttempt = lifecycle.getPet(CHAR_ID, PET_SHOP_ADOPTED).orElseThrow();
    require("Shape_Wolf_Evolved_T1".equals(afterRestoreAttempt.shapeId()), "还原被拒绝后 shape_id 不得清空");
    require("Shape_Wolf_Evolved_T1".equals(afterRestoreAttempt.baseShapeId()), "还原被拒绝后 base_shape_id 不变");
  }

  private static void verifyCustomShapedPetPreservesOriginalBaseShape(
      Database db, PetAndServantLifecycleService lifecycle, LifecycleRules rules) throws Exception {
    // 场景二：已有自定义换形（base_shape_id != shape_id 且非空）的宠物经静态进化后保留原 base_shape_id
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_CUSTOM_SHAPED, "Pet_Custom_Fox", 80, 100, "Shape_Fox_Orig");
    lifecycle.addExperience(CHAR_ID, PET_CUSTOM_SHAPED, 150L);
    insertMaterial(db, CHAR_ID, 2, SHAPE_STONE, 1);
    lifecycle.changePetShape(CHAR_ID, PET_CUSTOM_SHAPED, "Shape_Fox_Custom");

    PetInstance evolved;
    try (Connection conn = db.open()) {
      evolved =
          PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_ID, PET_CUSTOM_SHAPED, "Shape_Fox_Evolved_T1", rules, NOW_SEC + 20L);
    }
    require("Shape_Fox_Evolved_T1".equals(evolved.shapeId()), "已换形宠物进化后 shapeId 应更新");
    require("Shape_Fox_Orig".equals(evolved.baseShapeId()), "已换形宠物进化后应保留原非空 baseShapeId");

    PetInstance persisted = lifecycle.getPet(CHAR_ID, PET_CUSTOM_SHAPED).orElseThrow();
    require("Shape_Fox_Evolved_T1".equals(persisted.shapeId()), "已换形宠物落库 shape_id 应更新");
    require("Shape_Fox_Orig".equals(persisted.baseShapeId()), "已换形宠物落库 base_shape_id 不得被覆盖");

    // 仍可经静态 restorePetShapeInTx 恢复回原始基础形态
    PetInstance restored;
    try (Connection conn = db.open()) {
      restored =
          PetAndServantLifecycleService.restorePetShapeInTx(
              conn, CHAR_ID, PET_CUSTOM_SHAPED, NOW_SEC + 30L);
    }
    require("Shape_Fox_Orig".equals(restored.shapeId()), "已换形宠物进化后还原应回到原 baseShapeId");
    require("Shape_Fox_Orig".equals(restored.baseShapeId()), "还原后 baseShapeId 保持不变");
  }

  private static void verifySameBaseShapeAndStageOnlyEdgeCases(
      Database db, PetAndServantLifecycleService lifecycle, LifecycleRules rules) throws Exception {
    // 边界一：base_shape_id == shape_id（非空且未换形）经静态进化后同步更新为进化形态
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_UNSHAPED_SAME, "Pet_Bear", 80, 100, "Shape_Bear_T0");
    lifecycle.addExperience(CHAR_ID, PET_UNSHAPED_SAME, 150L);
    try (Connection conn = db.open()) {
      PetInstance evolved =
          PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_ID, PET_UNSHAPED_SAME, "Shape_Bear_T1", rules, NOW_SEC + 40L);
      require("Shape_Bear_T1".equals(evolved.shapeId()), "未换形宠物 shapeId 应更新为 T1");
      require("Shape_Bear_T1".equals(evolved.baseShapeId()), "未换形宠物 baseShapeId 应同步更新为 T1");
    }

    // 边界二：仅升阶不换形（newShapeId 为 null），原 base_shape_id 为空串且 shape_id 非空 -> 顺带补齐
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_BACKFILL_BASE, "Pet_Owl", 80, 100, "Shape_Owl_T0");
    lifecycle.addExperience(CHAR_ID, PET_BACKFILL_BASE, 150L);
    clearBaseShapeInDb(db, PET_BACKFILL_BASE);
    try (Connection conn = db.open()) {
      PetInstance evolved =
          PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_ID, PET_BACKFILL_BASE, null, rules, NOW_SEC + 50L);
      require("Shape_Owl_T0".equals(evolved.shapeId()), "仅升阶不换形时 shapeId 保持不变");
      require("Shape_Owl_T0".equals(evolved.baseShapeId()), "仅升阶不换形且原 baseShapeId 为空时应补齐");
    }

    // 边界三：仅升阶不换形（newShapeId 为空串），原 shape_id 与 base_shape_id 皆为空串 -> 保持空串
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_BOTH_EMPTY, "Pet_Slime", 80, 100, "");
    lifecycle.addExperience(CHAR_ID, PET_BOTH_EMPTY, 150L);
    try (Connection conn = db.open()) {
      PetInstance evolved =
          PetAndServantLifecycleService.evolvePetInTx(
              conn, CHAR_ID, PET_BOTH_EMPTY, "", rules, NOW_SEC + 60L);
      require("".equals(evolved.shapeId()), "双空进化后 shapeId 保持空串");
      require("".equals(evolved.baseShapeId()), "双空进化后 baseShapeId 保持空串");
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
            "Pet_Talent_Stone_L147", 1, 600L,
            SHAPE_STONE, 1, 400L,
            RESTORE_STONE, 1, 200L,
            "Pet_Reroll_Stone_L147", 1, 500L,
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
              + "(4101, 9101, 'CharStaticEvolve', 10000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0)");
    }
  }

  private static void clearBaseShapeInDb(Database db, long petSerial) throws Exception {
    String sql =
        "INSERT INTO p19_pet_transform_state "
            + "(pet_serial, base_shape_id, talent_data, status_percentage, updated_at) "
            + "VALUES (?, '', '', 100, ?) "
            + "ON CONFLICT(pet_serial) DO UPDATE SET base_shape_id = ''";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, petSerial);
      ps.setLong(2, NOW_SEC);
      ps.executeUpdate();
    }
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
    Session session = new Session("l147-static-evolve-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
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

  @FunctionalInterface
  private interface ThrowingWork {
    void run() throws Exception;
  }

  private static void expectTransformNotMet(ThrowingWork work, String label) throws Exception {
    try {
      work.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          label + " (actual=" + ex.reason() + ", message=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(TRANSFORM_REQUIREMENT_NOT_MET): " + label);
  }

  private static void require(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L147PetStaticEvolveBaseShapeTest failed: " + label);
    }
  }
}
