/* 【模块职责】定向回归验证远征互斥前置（饱食度/经验/自动喂食 tick）、远征投影 ACTIVE 与归属列对齐，以及仅金币改造计费契约。
 * 【上游入口与下游输出】直接调用 PetAndServantLifecycleService 公开实例/事务与静态判定方法，在独立临时 SQLite 库中核对状态与回滚。
 * 【线程模型与不变量】独占临时库并清理 WAL/SHM；远征中宠物不得扣减饱食度或增加经验；历史非 ACTIVE 远征行不得误标 onExpedition；仅金币计费放行且金材双零失败关闭。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 文件，修改后联合 L147PetExpeditionMutexBypassTest 与 L147PetServiceGoldAndTalentGuardTest 一起验证。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.PetFoodSelection;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MaterialCost;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;

public final class L147PetLifecycleExpeditionAndGoldCostTest {
  private static final int CHAR_A = 4101;
  private static final int CHAR_B = 4102;
  private static final long PET_A_1 = 940001L;
  private static final long PET_A_2 = 940002L;
  private static final long PET_B_1 = 940003L;
  private static final String WOLF_ID = "Pet_Wolf_L147";
  private static final String FOX_ID = "Pet_Fox_L147";
  private static final String FOOD_ID = "Pet_Food_L147";
  private static final String SHAPE_MAT = "Pet_Shape_Mat_L147";
  private static int assertions;

  @FunctionalInterface
  private interface DbWork {
    void run(Database db) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private L147PetLifecycleExpeditionAndGoldCostTest() {}

  public static void main(String[] args) throws Exception {
    verifyExpeditionBlocksSatietyExpAndAutoFeedTick();
    verifyExpeditionProjectionActiveStateAndOwnerCharId();
    verifyLegacyExploreTableWithoutStateColumn();
    verifyGoldOnlyTransformContract();
    verifyDualCostAndZeroCostFailClosedContract();
    System.out.println("L147PetLifecycleExpeditionAndGoldCostTest PASS assertions=" + assertions);
  }

  private static void verifyExpeditionBlocksSatietyExpAndAutoFeedTick() throws Exception {
    withTempDb("l147-exp-tick-", db -> {
      initCoreTables(db);
      createExploreTable(db, true, "owner_character_id");
      insertCharacter(db, CHAR_A, 9101L, 10000L);
      PetAndServantLifecycleService svc = newService(db, goldOnlyRules());
      PetAndServantLifecycleService.ensureSchema(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Wolf_Base");
      svc.setSummoned(CHAR_A, PET_A_1, true);
      insertExploreRow(db, "owner_character_id", CHAR_A, WOLF_ID, PET_A_1, "ACTIVE");

      // 1. 直接调用 consumeSatiety / addExperience（含 InTx）必须拒绝且状态不变
      expectReason(
          () -> svc.consumeSatiety(CHAR_A, PET_A_1, 15),
          Reason.PET_ON_EXPEDITION,
          "远征中 consumeSatiety 必须被拒");
      expectReason(
          () -> svc.addExperience(CHAR_A, PET_A_1, 50L),
          Reason.PET_ON_EXPEDITION,
          "远征中 addExperience 必须被拒");
      try (Connection conn = db.open()) {
        expectReason(
            () -> svc.consumeSatietyInTx(conn, CHAR_A, PET_A_1, 10),
            Reason.PET_ON_EXPEDITION,
            "远征中 consumeSatietyInTx 必须被拒");
        expectReason(
            () -> svc.addExperienceInTx(conn, CHAR_A, PET_A_1, 25L),
            Reason.PET_ON_EXPEDITION,
            "远征中 addExperienceInTx 必须被拒");
      }

      // 2. 自动喂食 tick：未配置食物提前返回路径不得扣减饱食度
      expectReason(
          () -> svc.tickSummonedPetSatietyAndAutoFeed(CHAR_A, 20, 30, 10L),
          Reason.PET_ON_EXPEDITION,
          "远征中未配置自动喂食食物时 tick 必须被拒");
      assertSatietyAndExp(svc, CHAR_A, PET_A_1, 80, 0L, "未配置食物 tick 被拒后饱食度与经验不变");

      // 3. 自动喂食 tick：高于阈值提前返回路径不得扣减饱食度
      insertInventory(db, CHAR_A, 1, FOOD_ID, 2, 9);
      require(PetFoodSelection.select(stateDao, CHAR_A, FOOD_ID), "配置自动喂食食物应成功");
      expectReason(
          () -> svc.tickSummonedPetSatietyAndAutoFeed(CHAR_A, 10, 30, 10L),
          Reason.PET_ON_EXPEDITION,
          "远征中高于阈值时 tick 必须被拒");
      assertSatietyAndExp(svc, CHAR_A, PET_A_1, 80, 0L, "高于阈值 tick 被拒后饱食度不变");

      // 4. 自动喂食 tick：satietyLoss=0 与食物不足提前返回路径同样必须被拒
      deleteInventory(db, CHAR_A, FOOD_ID);
      expectReason(
          () -> svc.tickSummonedPetSatietyAndAutoFeed(CHAR_A, 50, 30, 10L),
          Reason.PET_ON_EXPEDITION,
          "远征中食物不足时 tick 必须被拒");
      expectReason(
          () -> svc.tickSummonedPetSatietyAndAutoFeed(CHAR_A, 0, 30, 10L),
          Reason.PET_ON_EXPEDITION,
          "远征中 satietyLoss=0 时 tick 必须被拒");
      assertSatietyAndExp(svc, CHAR_A, PET_A_1, 80, 0L, "所有远征 tick 被拒后饱食度与经验始终不变");
    });
  }

  private static void verifyExpeditionProjectionActiveStateAndOwnerCharId() throws Exception {
    withTempDb("l147-exp-proj-", db -> {
      initCoreTables(db);
      createExploreTable(db, true, "owner_character_id");
      insertCharacter(db, CHAR_A, 9101L, 10000L);
      insertCharacter(db, CHAR_B, 9102L, 10000L);
      PetAndServantLifecycleService svc = newService(db, goldOnlyRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Wolf_Base");
      svc.hatchOrAdoptPet(CHAR_A, PET_A_2, FOX_ID, 80, 100, "Shape_Fox_Base");
      svc.hatchOrAdoptPet(CHAR_B, PET_B_1, WOLF_ID, 80, 100, "Shape_Wolf_Base");

      // 插入已结束的 COMPLETED 历史记录（含实体与图鉴两种形态）
      insertExploreRow(db, "owner_character_id", CHAR_A, WOLF_ID, PET_A_1, "COMPLETED");
      insertExploreRow(db, "owner_character_id", CHAR_A, FOX_ID, 0L, "COMPLETED");

      try (Connection conn = db.open()) {
        require(
            !svc.queryPetProjectionInTx(conn, CHAR_A, PET_A_1).orElseThrow().onExpedition(),
            "COMPLETED 实体远征历史行不得使 queryPetProjectionInTx 误报 onExpedition=true");
        require(
            !findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_A_1).onExpedition(),
            "COMPLETED 实体远征历史行不得使 listPetProjectionsInTx 误报 onExpedition=true");
        require(
            !findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_A_2).onExpedition(),
            "COMPLETED 图鉴远征历史行不得使 listPetProjectionsInTx 误报 onExpedition=true");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A_1),
            "双参 isPetInExpeditionInTx 必须忽略 COMPLETED 记录");
        // 未存在于 p19_pet_instance 的降级分支也必须过滤 COMPLETED
        insertExploreRow(db, "owner_character_id", CHAR_A, "Pet_Ghost", 999999L, "COMPLETED");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, 999999L),
            "双参降级路径必须过滤 COMPLETED 记录");
        insertExploreRow(db, "owner_character_id", CHAR_A, "Pet_Ghost_Act", 999998L, "active");
        require(
            PetAndServantLifecycleService.isPetInExpeditionInTx(conn, 999998L),
            "双参降级路径应识别大小写不敏感的 active 记录");
      }

      // 插入 ACTIVE 图鉴远征（owner_character_id + pet_id, pet_serial=0），校验投影对齐与跨角色隔离
      insertExploreRow(db, "owner_character_id", CHAR_A, WOLF_ID, 0L, "ACTIVE");
      try (Connection conn = db.open()) {
        require(
            svc.queryPetProjectionInTx(conn, CHAR_A, PET_A_1).orElseThrow().onExpedition(),
            "ACTIVE owner_character_id 图鉴绑定应使 queryPetProjectionInTx 返回 onExpedition=true");
        require(
            findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_A_1).onExpedition(),
            "ACTIVE owner_character_id 图鉴绑定应使 listPetProjectionsInTx 返回 onExpedition=true");
        require(
            !findProjection(svc.listPetProjectionsInTx(conn, CHAR_B), PET_B_1).onExpedition(),
            "owner_character_id 投影必须隔离其他角色的同 pet_id 宠物");
      }
    });
  }

  private static void verifyLegacyExploreTableWithoutStateColumn() throws Exception {
    withTempDb("l147-exp-legacy-", db -> {
      initCoreTables(db);
      createExploreTable(db, false, "owner_character_id");
      insertCharacter(db, CHAR_A, 9101L, 10000L);
      PetAndServantLifecycleService svc = newService(db, goldOnlyRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Wolf_Base");
      insertExploreRowWithoutState(db, "owner_character_id", CHAR_A, WOLF_ID, 0L);

      try (Connection conn = db.open()) {
        require(
            findProjection(svc.listPetProjectionsInTx(conn, CHAR_A), PET_A_1).onExpedition(),
            "无 state 列旧表结构应动态降级正常识别远征状态且不抛 no such column");
        require(
            PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A_1),
            "无 state 列旧表结构双参判定应正常返回 true");
      }
    });
  }

  private static void verifyGoldOnlyTransformContract() throws Exception {
    withTempDb("l147-gold-only-", db -> {
      initCoreTables(db);
      insertCharacter(db, CHAR_A, 9101L, 1000L);
      PetAndServantLifecycleService svc = newService(db, goldOnlyRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Base");
      svc.hatchOrAdoptPet(CHAR_A, PET_A_2, FOX_ID, 80, 100, "Shape_Fox");
      svc.setPetTalent(CHAR_A, PET_A_1, "Talent_GoldOnly");

      // 4 个公开改造实例入口在仅配置金币成本、无材料且 zeroCostAllowed=false 时均应正常扣金放行
      PetInstance shaped = svc.changePetShape(CHAR_A, PET_A_1, "Shape_Alt");
      require("Shape_Alt".equals(shaped.shapeId()), "仅金币 changePetShape 应成功");
      require(readGold(db, CHAR_A) == 800L, "仅金币 changePetShape 应扣减 200 金币");

      PetInstance restored = svc.restorePetShape(CHAR_A, PET_A_1);
      require("Shape_Base".equals(restored.shapeId()), "仅金币 restorePetShape 应成功");
      require(readGold(db, CHAR_A) == 650L, "仅金币 restorePetShape 应扣减 150 金币");

      PetInstance transferred = svc.transferPetTalent(CHAR_A, PET_A_1, PET_A_2);
      require("Talent_GoldOnly".equals(transferred.talentData()), "仅金币 transferPetTalent 应成功");
      require(readGold(db, CHAR_A) == 350L, "仅金币 transferPetTalent 应扣减 300 金币");

      PetInstance rerolled = svc.changePetStatusPercentage(CHAR_A, PET_A_2, 120);
      require(rerolled.statusPercentage() == 120, "仅金币 changePetStatusPercentage 应成功");
      require(readGold(db, CHAR_A) == 100L, "仅金币 changePetStatusPercentage 应扣减 250 金币");

      // 金币不足时仍必须拒绝且余额与状态不变
      expectReason(
          () -> svc.changePetStatusPercentage(CHAR_A, PET_A_2, 130),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "仅金币规则下金币不足必须拒绝");
      require(readGold(db, CHAR_A) == 100L, "金币不足拒绝后余额不变");
      require(
          svc.getPet(CHAR_A, PET_A_2).orElseThrow().statusPercentage() == 120,
          "金币不足拒绝后属性百分比不变");
    });
  }

  private static void verifyDualCostAndZeroCostFailClosedContract() throws Exception {
    // 1. 金币 + 材料双配置：材料不足时必须抛 INSUFFICIENT_ITEM 并回滚已扣金币
    withTempDb("l147-dual-cost-", db -> {
      initCoreTables(db);
      insertCharacter(db, CHAR_A, 9101L, 500L);
      TransformRules dualRules =
          new TransformRules(
              50, 150, 100, 64,
              Optional.of(new MaterialCost(SHAPE_MAT, 1)),
              Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
              0L, 200L, 0L, 0L, false, Set.of());
      PetAndServantLifecycleService svc = newService(db, rulesWith(dualRules));
      PetAndServantLifecycleService.ensureSchema(db);
      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Base");

      expectReason(
          () -> svc.changePetShape(CHAR_A, PET_A_1, "Shape_Alt"),
          Reason.INSUFFICIENT_ITEM,
          "金材双配置且缺材料时不得因 goldCost>0 跳过材料扣减");
      require(readGold(db, CHAR_A) == 500L, "材料不足失败后前置已扣金币必须回滚");
      require("Shape_Base".equals(svc.getPet(CHAR_A, PET_A_1).orElseThrow().shapeId()), "外观不变");
    });

    // 2. 金材双零且 zeroCostAllowed=false：全部改造入口必须失败关闭
    withTempDb("l147-zero-failclosed-", db -> {
      initCoreTables(db);
      insertCharacter(db, CHAR_A, 9101L, 5000L);
      PetAndServantLifecycleService svc =
          newService(db, rulesWith(TransformRules.unconfiguredFailClosed()));
      PetAndServantLifecycleService.ensureSchema(db);
      svc.hatchOrAdoptPet(CHAR_A, PET_A_1, WOLF_ID, 80, 100, "Shape_Base");
      svc.hatchOrAdoptPet(CHAR_A, PET_A_2, FOX_ID, 80, 100, "Shape_Fox");
      svc.setPetTalent(CHAR_A, PET_A_1, "Talent_A");

      expectReason(
          () -> svc.changePetShape(CHAR_A, PET_A_1, "Shape_Alt"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "金材双零且 fail-closed 时 changePetShape 必须被拒");
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE p19_pet_instance SET shape_id = 'Shape_Modified' WHERE pet_serial = " + PET_A_1);
      }
      expectReason(
          () -> svc.restorePetShape(CHAR_A, PET_A_1),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "金材双零且 fail-closed 时 restorePetShape 必须被拒");
      expectReason(
          () -> svc.transferPetTalent(CHAR_A, PET_A_1, PET_A_2),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "金材双零且 fail-closed 时 transferPetTalent 必须被拒");
      expectReason(
          () -> svc.reidentifyPet(CHAR_A, PET_A_1, "Talent_B"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "金材双零且 fail-closed 时 reidentifyPet 必须被拒");
      expectReason(
          () -> svc.changePetStatusPercentage(CHAR_A, PET_A_1, 80),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "金材双零且 fail-closed 时 changePetStatusPercentage 必须被拒");
      require(readGold(db, CHAR_A) == 5000L, "fail-closed 拒绝后金币不变");
    });
  }

  private static LifecycleRules goldOnlyRules() {
    TransformRules tr =
        new TransformRules(
            50, 150, 100, 64,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            300L, 200L, 150L, 250L, false, Set.of());
    return rulesWith(tr);
  }

  private static LifecycleRules rulesWith(TransformRules tr) {
    return new LifecycleRules(5, List.of(100L, 200L, 300L, 400L), 100, 60, 2, Map.of(), tr);
  }

  private static PetAndServantLifecycleService newService(Database db, LifecycleRules rules) {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
    return new PetAndServantLifecycleService(db, rules, clock, (c, cid, sid, ser) -> false);
  }

  private static void initCoreTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 1, stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p12_progression_state ("
              + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
              + "state_value TEXT NOT NULL, level_value INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, state_key))");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL,"
              + "UsableInfo_CooldownCategory TEXT NOT NULL, UsableInfo_UseEffect TEXT NOT NULL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "(1, '" + FOOD_ID + "', 'PET_CONSUME_TAB', 'PET_Food', 'RESTORE_DURABILITY')");
    }
  }

  private static void createExploreTable(Database db, boolean withState, String ownerCol)
      throws Exception {
    String stateCol = withState ? ", state TEXT" : "";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + ownerCol + " INTEGER NOT NULL, pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL" + stateCol + ")");
    }
  }

  private static void insertExploreRow(
      Database db, String ownerCol, long owner, String petId, long petSerial, String state)
      throws Exception {
    String sql =
        "INSERT INTO p9_explore_pet_binding (" + ownerCol + ", pet_id, pet_serial, state) "
            + "VALUES (?, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      ps.setString(4, state);
      ps.executeUpdate();
    }
  }

  private static void insertExploreRowWithoutState(
      Database db, String ownerCol, long owner, String petId, long petSerial) throws Exception {
    String sql =
        "INSERT INTO p9_explore_pet_binding (" + ownerCol + ", pet_id, pet_serial) VALUES (?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(Database db, long id, long accountId, long gold)
      throws Exception {
    String sql = "INSERT INTO game_character (id, account_id, gold, delete_at) VALUES (?, ?, ?, NULL)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, accountId);
      ps.setLong(3, gold);
      ps.executeUpdate();
    }
  }

  private static void insertInventory(
      Database db, long charId, int slot, String itemId, int count, int tab) throws Exception {
    String sql =
        "INSERT INTO character_inventory (character_id, slot_index, item_id, stack_count, equipped, tab) "
            + "VALUES (?, ?, ?, ?, 0, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setInt(4, count);
      ps.setInt(5, tab);
      ps.executeUpdate();
    }
  }

  private static void deleteInventory(Database db, long charId, String itemId) throws Exception {
    String sql = "DELETE FROM character_inventory WHERE character_id = ? AND item_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
  }

  private static long readGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "角色行应存在: " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static void assertSatietyAndExp(
      PetAndServantLifecycleService svc, long charId, long petSerial, int satiety, long exp, String msg) {
    PetInstance pet = svc.getPet(charId, petSerial).orElseThrow();
    require(pet.satiety() == satiety && pet.exp() == exp, msg);
  }

  private static PetProjection findProjection(List<PetProjection> list, long petSerial) {
    for (PetProjection proj : list) {
      if (proj.petSerial() == petSerial) {
        return proj;
      }
    }
    throw new AssertionError("未找到宠物投影: petSerial=" + petSerial);
  }

  private static void withTempDb(String prefix, DbWork work) throws Exception {
    Path dbFile = Files.createTempFile(prefix, ".db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      work.run(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void expectReason(ThrowingAction action, Reason expected, String msg)
      throws Exception {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == expected,
          msg + " (expected=" + expected + ", actual=" + ex.reason() + ", detail=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("预期抛出 LifecycleException(" + expected + "): " + msg);
  }

  private static void require(boolean condition, String msg) {
    assertions++;
    if (!condition) {
      throw new AssertionError("断言失败: " + msg);
    }
  }
}
