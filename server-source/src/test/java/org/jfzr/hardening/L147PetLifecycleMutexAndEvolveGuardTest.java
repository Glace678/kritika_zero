/* 【模块职责】定向回归验证 PetAndServantLifecycleService 的同名多实例远征/乘骑互斥、投影一致性、静态 6 参 evolvePetInTx 基准外观同步与 dismountServantInTx 缺表守卫。
 * 【上游入口与下游输出】直接调用 PetAndServantLifecycleService 实例与静态方法，在独立临时 SQLite 库中核对远征绑定表、乘骑状态表与宠物改造状态表。
 * 【线程模型与不变量】正数 serial 绑定仅锁定对应实例，serial=0 按图鉴/servant_id 兜底拦截；静态进化对未换形宠物同步 base_shape_id；缺表下马返回幂等未乘骑状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 文件，修改后通过 javac/java 直接运行本类及相邻宠物回归验证。 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MaterialCost;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;

public final class L147PetLifecycleMutexAndEvolveGuardTest {
  private static final long CHAR_A = 3001L;
  private static final long PET_A = 920001L;
  private static final long PET_B = 920002L;
  private static final String DUP_PET_ID = "Pet_Wolf_Dup";
  private static final String FOOD_ITEM = "Pet_Food_L147";
  private static final String EVOLVE_MAT = "Pet_Evolve_Stone_L147";
  private static final String SHAPE_MAT = "Pet_Shape_Scroll_L147";
  private static final String RESTORE_MAT = "Pet_Restore_Scroll_L147";

  private L147PetLifecycleMutexAndEvolveGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyMultiInstanceExpeditionOwnerMutexAndProjections();
    verifyMultiInstanceRidingMutex();
    verifyStaticEvolvePetBaseShapeSync();
    verifyDismountServantMissingTableGuard();
    System.out.println("PASS: L147PetLifecycleMutexAndEvolveGuardTest");
  }

  private static void verifyMultiInstanceExpeditionOwnerMutexAndProjections() throws Exception {
    withTempDb("l147-mutex-owner-", db -> {
      initInventoryTable(db);
      PetAndServantLifecycleService svc = newService(db, defaultTestRules());
      PetAndServantLifecycleService.ensureSchema(db);
      createOwnerExploreBindingTable(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A, DUP_PET_ID, 50, 100, "Shape_Base");
      svc.hatchOrAdoptPet(CHAR_A, PET_B, DUP_PET_ID, 50, 100, "Shape_Base");
      svc.addExperience(CHAR_A, PET_A, 150L);
      svc.addExperience(CHAR_A, PET_B, 150L);
      insertMaterial(db, CHAR_A, 0, FOOD_ITEM, 5);
      insertMaterial(db, CHAR_A, 1, EVOLVE_MAT, 5);

      // 仅将 PET_A（正数 pet_serial、state='ACTIVE'）置为远征中
      insertOwnerExploreBinding(db, CHAR_A, DUP_PET_ID, PET_A, "ACTIVE");

      // PET_A 全部受互斥拦截
      expectFailure(
          () -> svc.feedPet(CHAR_A, PET_A, FOOD_ITEM, 1, 10, 0L),
          Reason.PET_ON_EXPEDITION,
          "远征中的 PET_A 应拦截 feedPet");
      expectFailure(
          () -> svc.setSummoned(CHAR_A, PET_A, true),
          Reason.PET_ON_EXPEDITION,
          "远征中的 PET_A 应拦截 setSummoned");
      expectFailure(
          () -> svc.evolvePet(CHAR_A, PET_A, "Shape_EvoA"),
          Reason.PET_ON_EXPEDITION,
          "远征中的 PET_A 应拦截 evolvePet");
      require(!svc.canDispatchToExpedition(CHAR_A, PET_A), "远征中的 PET_A 不可重复派遣");
      expectFailure(
          () -> svc.mountServant(CHAR_A, DUP_PET_ID, PET_A),
          Reason.PET_ON_EXPEDITION,
          "远征中的 PET_A 应拦截 mountServant");

      // 同名空闲实例 PET_B 全部放行
      require(svc.canDispatchToExpedition(CHAR_A, PET_B), "同名空闲 PET_B 应允许派遣");
      PetInstance fedB = svc.feedPet(CHAR_A, PET_B, FOOD_ITEM, 1, 10, 0L);
      require(fedB.satiety() == 60, "同名空闲 PET_B 应允许喂食");
      ServantRideState mountedB = svc.mountServant(CHAR_A, DUP_PET_ID, PET_B);
      require(mountedB.riding() && mountedB.servantSerial() == PET_B, "同名空闲 PET_B 应允许乘骑");
      svc.dismountServant(CHAR_A);
      PetInstance summonedB = svc.setSummoned(CHAR_A, PET_B, true);
      require(summonedB.summoned(), "同名空闲 PET_B 应允许召唤");
      PetInstance evolvedB = svc.evolvePet(CHAR_A, PET_B, "Shape_EvoB");
      require(evolvedB.evolveStage() == 1, "同名空闲 PET_B 应允许进化");

      // 四类投影对 PET_A / PET_B 返回完全一致的 onExpedition 状态
      require(svc.getPetProjection(CHAR_A, PET_A).orElseThrow().onExpedition(), "getPetProjection PET_A=true");
      require(!svc.getPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "getPetProjection PET_B=false");
      require(svc.queryPetProjection(CHAR_A, PET_A).orElseThrow().onExpedition(), "queryPetProjection PET_A=true");
      require(!svc.queryPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "queryPetProjection PET_B=false");
      PetProjection activeProj = svc.getActivePetProjection(CHAR_A).orElseThrow();
      require(activeProj.petSerial() == PET_B && !activeProj.onExpedition(), "getActivePetProjection PET_B=false");

      try (Connection conn = db.open()) {
        List<PetProjection> listed = svc.listPetProjectionsInTx(conn, CHAR_A);
        require(listed.size() == 2, "listPetProjectionsInTx 应返回 2 只宠物");
        PetProjection projA = findProjection(listed, PET_A);
        PetProjection projB = findProjection(listed, PET_B);
        require(projA.onExpedition(), "listPetProjectionsInTx PET_A=true");
        require(!projB.onExpedition(), "listPetProjectionsInTx PET_B=false");
      }

      // 将非 ACTIVE 状态记录写入 PET_B，不得误拦且投影为 false
      insertOwnerExploreBinding(db, CHAR_A, DUP_PET_ID, PET_B, "COMPLETED");
      require(!svc.getPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "state!=ACTIVE 不应判为远征中");
      require(!svc.queryPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "state!=ACTIVE query 应为 false");
      try (Connection conn = db.open()) {
        PetProjection projB = findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_B);
        require(!projB.onExpedition(), "state!=ACTIVE listPetProjectionsInTx 应为 false");
      }
      svc.feedPet(CHAR_A, PET_B, FOOD_ITEM, 1, 5, 0L);

      // 图鉴级 pet_serial = 0 且 state = 'ACTIVE' 仍兜底拦截同 pet_id 实例，且各投影为 true
      insertOwnerExploreBinding(db, CHAR_A, DUP_PET_ID, 0L, "ACTIVE");
      expectFailure(
          () -> svc.feedPet(CHAR_A, PET_B, FOOD_ITEM, 1, 5, 0L),
          Reason.PET_ON_EXPEDITION,
          "图鉴 pet_serial=0 应兜底拦截同 pet_id 实例");
      require(svc.getPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "图鉴远征 getPetProjection=true");
      require(svc.queryPetProjection(CHAR_A, PET_B).orElseThrow().onExpedition(), "图鉴远征 queryPetProjection=true");
      require(svc.getActivePetProjection(CHAR_A).orElseThrow().onExpedition(), "图鉴远征 getActivePetProjection=true");
      try (Connection conn = db.open()) {
        PetProjection projB = findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_B);
        require(projB.onExpedition(), "图鉴远征 listPetProjectionsInTx=true");
      }
    });
  }

  private static void verifyMultiInstanceRidingMutex() throws Exception {
    withTempDb("l147-riding-mutex-", db -> {
      initInventoryTable(db);
      PetAndServantLifecycleService svc = newService(db, defaultTestRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A, DUP_PET_ID, 50, 100, "Shape_Base");
      svc.hatchOrAdoptPet(CHAR_A, PET_B, DUP_PET_ID, 50, 100, "Shape_Base");

      // 正数 servant_serial 乘骑仅拦截 PET_A，放行同名 PET_B
      svc.mountServant(CHAR_A, DUP_PET_ID, PET_A);
      require(!svc.canDispatchToExpedition(CHAR_A, PET_A), "乘骑中的 PET_A 应拦截派遣");
      require(svc.canDispatchToExpedition(CHAR_A, PET_B), "同名空闲 PET_B 应放行派遣");

      // 历史 servant_serial = 0 记录按 servant_id 兜底拦截
      svc.dismountServant(CHAR_A);
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p19_servant_ride_state SET servant_id = ?, servant_serial = 0, riding = 1 WHERE character_id = ?")) {
        ps.setString(1, DUP_PET_ID);
        ps.setLong(2, CHAR_A);
        ps.executeUpdate();
      }
      require(!svc.canDispatchToExpedition(CHAR_A, PET_A), "servant_serial=0 应兜底拦截 PET_A");
      require(!svc.canDispatchToExpedition(CHAR_A, PET_B), "servant_serial=0 应兜底拦截 PET_B");
    });
  }

  private static void verifyStaticEvolvePetBaseShapeSync() throws Exception {
    withTempDb("l147-static-evolve-", db -> {
      initInventoryTable(db);
      LifecycleRules rules = defaultTestRules();
      PetAndServantLifecycleService svc = newService(db, rules);
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A, DUP_PET_ID, 50, 100, "Shape_Base");
      svc.addExperience(CHAR_A, PET_A, 150L);
      insertMaterial(db, CHAR_A, 0, SHAPE_MAT, 5);
      insertMaterial(db, CHAR_A, 1, RESTORE_MAT, 5);

      // 未换形宠物通过静态 6 参 evolvePetInTx 进化，shapeId 与 baseShapeId 同步更新为 Shape_Evo1
      PetInstance evolved1;
      try (Connection conn = db.open()) {
        evolved1 =
            PetAndServantLifecycleService.evolvePetInTx(
                conn, CHAR_A, PET_A, "Shape_Evo1", rules, 1_760_000_100L);
      }
      require("Shape_Evo1".equals(evolved1.shapeId()), "静态进化返回 shapeId 应为 Shape_Evo1");
      require("Shape_Evo1".equals(evolved1.baseShapeId()), "静态进化返回 baseShapeId 应同步为 Shape_Evo1");
      PetInstance persisted1 = svc.getPet(CHAR_A, PET_A).orElseThrow();
      require("Shape_Evo1".equals(persisted1.shapeId()), "落库 shapeId 应为 Shape_Evo1");
      require("Shape_Evo1".equals(persisted1.baseShapeId()), "落库 baseShapeId 应同步为 Shape_Evo1");

      // 直接恢复原形应因已在原形被拒绝
      expectFailure(
          () -> svc.restorePetShape(CHAR_A, PET_A),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未换形宠物静态进化后直接恢复原形应按已在原形拒绝");

      // 换形后再恢复原形，应恢复至 Shape_Evo1 而非进化前外观 Shape_Base
      PetInstance skinned = svc.changePetShape(CHAR_A, PET_A, "Shape_Skin");
      require("Shape_Skin".equals(skinned.shapeId()), "换形后应为 Shape_Skin");
      require("Shape_Evo1".equals(skinned.baseShapeId()), "换形后基准外观仍为 Shape_Evo1");
      PetInstance restored = svc.restorePetShape(CHAR_A, PET_A);
      require("Shape_Evo1".equals(restored.shapeId()), "恢复原形应恢复至进化外观 Shape_Evo1");
      require("Shape_Evo1".equals(restored.baseShapeId()), "恢复后基准外观保持 Shape_Evo1");

      // 已换形宠物调用静态进化时，不得覆盖原有 base_shape_id
      svc.changePetShape(CHAR_A, PET_A, "Shape_Skin2");
      svc.addExperience(CHAR_A, PET_A, 300L);
      PetInstance evolved2;
      try (Connection conn = db.open()) {
        evolved2 =
            PetAndServantLifecycleService.evolvePetInTx(
                conn, CHAR_A, PET_A, "Shape_Evo2", rules, 1_760_000_200L);
      }
      require("Shape_Evo2".equals(evolved2.shapeId()), "二阶静态进化返回 shapeId 应为 Shape_Evo2");
      require("Shape_Evo1".equals(evolved2.baseShapeId()), "已换形宠物静态进化不得覆盖原 baseShapeId");
      PetInstance persisted2 = svc.getPet(CHAR_A, PET_A).orElseThrow();
      require("Shape_Evo2".equals(persisted2.shapeId()), "二阶落库 shapeId 应为 Shape_Evo2");
      require("Shape_Evo1".equals(persisted2.baseShapeId()), "二阶落库 baseShapeId 应保持 Shape_Evo1");
    });
  }

  private static void verifyDismountServantMissingTableGuard() throws Exception {
    withTempDb("l147-dismount-notable-", db -> {
      PetAndServantLifecycleService svc = newService(db, defaultTestRules());
      // 刻意不调用 ensureSchema，验证 p19_servant_ride_state 缺表时安全返回未乘骑状态
      try (Connection conn = db.open()) {
        ServantRideState state = svc.dismountServantInTx(conn, CHAR_A);
        require(state.characterId() == CHAR_A, "characterId 应匹配");
        require("".equals(state.servantId()), "缺表下马 servantId 应为空串");
        require(state.servantSerial() == 0L, "缺表下马 servantSerial 应为 0");
        require(!state.riding(), "缺表下马 riding 应为 false");
      }
    });
  }

  private static LifecycleRules defaultTestRules() {
    TransformRules tr =
        new TransformRules(
            50,
            150,
            100,
            32,
            Optional.of(new MaterialCost(SHAPE_MAT, 1)),
            Optional.of(new MaterialCost(RESTORE_MAT, 1)),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            0L,
            0L,
            0L,
            0L);
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        60,
        2,
        Map.of(
            1, new EvolveRule(1, 2, EVOLVE_MAT, 1, 0L),
            2, new EvolveRule(2, 3, EVOLVE_MAT, 1, 0L)),
        tr);
  }

  private static PetAndServantLifecycleService newService(Database db, LifecycleRules rules) {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
    return new PetAndServantLifecycleService(db, rules, clock, (conn, cid, sid, serial) -> true);
  }

  private static PetProjection findProjection(List<PetProjection> projections, long petSerial) {
    for (PetProjection projection : projections) {
      if (projection.petSerial() == petSerial) {
        return projection;
      }
    }
    throw new AssertionError("Missing projection for petSerial=" + petSerial);
  }

  private static void initInventoryTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT 'LOW',
            durability REAL NOT NULL DEFAULT 100.0,
            stack_count INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
          )
          """);
    }
  }

  private static void createOwnerExploreBindingTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_explore_pet_binding (
            owner INTEGER NOT NULL,
            pet_id TEXT NOT NULL,
            pet_serial INTEGER NOT NULL,
            state TEXT NOT NULL
          )
          """);
    }
  }

  private static void insertOwnerExploreBinding(
      Database db, long owner, String petId, long petSerial, String state) throws Exception {
    String sql =
        "INSERT INTO p9_explore_pet_binding (owner, pet_id, pet_serial, state) VALUES (?, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      ps.setString(4, state);
      ps.executeUpdate();
    }
  }

  private static void insertMaterial(
      Database db, long charId, int slot, String itemId, int count) throws Exception {
    String sql =
        """
        INSERT INTO character_inventory (character_id, slot_index, item_id, stack_count, equipped, tab)
        VALUES (?, ?, ?, ?, 0, ?)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setInt(4, count);
      ps.setInt(5, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface DbConsumer {
    void accept(Database db) throws Exception;
  }

  private static void withTempDb(String prefix, DbConsumer consumer) throws Exception {
    Path dbFile = Files.createTempFile(prefix, ".db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      consumer.accept(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void expectFailure(Runnable action, Reason expected, String msg) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == expected,
          msg
              + " (expected="
              + expected
              + ", actual="
              + ex.reason()
              + ", message="
              + ex.getMessage()
              + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(" + expected + "): " + msg);
  }

  private static void require(boolean condition, String msg) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }
}
