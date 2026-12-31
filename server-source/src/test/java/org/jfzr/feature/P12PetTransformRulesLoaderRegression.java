/* 【模块职责】验证 P12PetTransformBridge 外部 LifecycleRules 加载器、默认 fail-closed 兜底与非法配置原子回退。
 * 【上游入口与下游输出】通过生产配置入口与 P12WaveRouter.dispatch 校验 0xF92D/0x27CF/0x0EC0/0xB1D5/0xF6D6 扣费、落库与重开一致性。
 * 【线程模型与不变量】独占临时 SQLite 与临时 properties 文件；结束时关闭批引擎并清理系统属性与临时文件，不依赖 setRulesForTest。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 TransformRules.fromProperties 或 P12PetTransformBridge 配置加载后运行本回归及 --verify-cold-start。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class P12PetTransformRulesLoaderRegression {
  private static final int CHAR_ID = 3101;
  private static final long PET_1 = 930001L;
  private static final long PET_2 = 930002L;
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static final String EVOLVE_T1 = "Pet_Evolve_Stone_T1";
  private static int assertions;

  private P12PetTransformRulesLoaderRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && "--verify-cold-start".equals(args[0])) {
      verifyColdStartAutoLoad();
      System.out.println("P12PetTransformRulesLoaderRegression COLD_START PASS assertions=" + assertions);
      return;
    }
    String previousProp = System.getProperty(P12PetTransformBridge.RULES_PATH_PROPERTY);
    try {
      verifyDefaultFailClosedWithoutTestSetter();
      verifyValidExternalFileAndReopen();
      verifySystemPropertyReloadAndZeroCostToggle();
      verifyInvalidConfigsAtomicallyFallbackToFailClosed();
      System.out.println("P12PetTransformRulesLoaderRegression PASS assertions=" + assertions);
    } finally {
      restoreProperty(previousProp);
      P12PetTransformBridge.loadConfiguredRules();
      P12PetTransformBridge.resetPercentageRollerForTest();
    }
  }

  private static void verifyDefaultFailClosedWithoutTestSetter() throws Exception {
    // 确认未配置外部路径且未调用 setRulesForTest 时，初始 activeRules 严格 fail-closed
    require(
        !P12PetTransformBridge.rules().transformRules().zeroCostAllowed(),
        "default activeRules has zeroCostAllowed=false");
    Path dbFile = Files.createTempFile("p12-pet-rules-default-", ".db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        PetAndServantLifecycleService lifecycle = seedBaseState(db, LifecycleRules.defaultRules());
        Session session = makeSession(CHAR_ID, 71001, "RulesDefault");
        long goldBefore = readGold(db, CHAR_ID);
        assertAllFourTransformsRejected(db, session, "default fail-closed");
        require(readGold(db, CHAR_ID) == goldBefore, "gold untouched on default fail-closed");
        PetInstance pet1 = lifecycle.getPet(CHAR_ID, PET_1).orElseThrow();
        require("Shape_Wolf_Alt".equals(pet1.shapeId()), "shape untouched on default fail-closed");
        require("Talent_Fire_Core".equals(pet1.talentId()), "talent untouched on default fail-closed");
        require(pet1.statusPercentage() == 100, "statusPercentage untouched on default fail-closed");

        // 0xF6D6 进化仍使用内置 LifecycleRules.defaultRules() 正常工作
        Map<String, Object> evolveReply =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_EVOLVE_PET,
                P12PetTransformBridge.encodeEvolvePetRequest(PET_1));
        require(((Number) evolveReply.get("Result")).intValue() == 0, "0xF6D6 still works under default rules");
        require(((Number) evolveReply.get("EvolveType")).intValue() == 1, "0xF6D6 evolveStage=1");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private static void verifyValidExternalFileAndReopen() throws Exception {
    Path rulesFile = Files.createTempFile("pet_lifecycle_rules-", ".properties");
    Path dbFile = Files.createTempFile("p12-pet-rules-valid-", ".db");
    try {
      Files.writeString(rulesFile, validRulesContent(), StandardCharsets.UTF_8);
      boolean loaded = P12PetTransformBridge.loadRulesFromPath(rulesFile);
      require(loaded, "loadRulesFromPath succeeds for valid rules");
      LifecycleRules active = P12PetTransformBridge.rules();
      require(active.evolveRuleForStage(1).isPresent(), "0xF6D6 stage 1 evolve rule preserved");
      require(active.evolveRuleForStage(2).isPresent(), "0xF6D6 stage 2 evolve rule preserved");
      require(active.transformRules().allowedShapeIds().equals(Set.of("Shape_Wolf_Nova", "Shape_Wolf_Prime")),
          "allowedShapeIds parsed");

      P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 124);
      executeAllFourProtocolsAndVerifyReopen(dbFile, active);
    } finally {
      Files.deleteIfExists(rulesFile);
      cleanupDb(dbFile);
    }
  }

  private static void verifyColdStartAutoLoad() throws Exception {
    // 进程启动时已携带 -Djfzr.pet.lifecycle.rules.path，类初始化自动加载且无需调用 setRulesForTest
    LifecycleRules active = P12PetTransformBridge.rules();
    TransformRules tr = active.transformRules();
    require(tr.talentTransferGoldCost() == 600L, "cold-start talentTransferGoldCost=600");
    require(tr.changeShapeGoldCost() == 400L, "cold-start changeShapeGoldCost=400");
    require(tr.restoreShapeGoldCost() == 200L, "cold-start restoreShapeGoldCost=200");
    require(tr.rerollStatGoldCost() == 500L, "cold-start rerollStatGoldCost=500");
    require(active.evolveRuleForStage(1).isPresent(), "cold-start preserves evolve stage 1");

    Path dbFile = Files.createTempFile("p12-pet-rules-cold-", ".db");
    try {
      P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 124);
      executeAllFourProtocolsAndVerifyReopen(dbFile, active);
    } finally {
      P12PetTransformBridge.resetPercentageRollerForTest();
      cleanupDb(dbFile);
    }
  }

  private static void executeAllFourProtocolsAndVerifyReopen(Path dbFile, LifecycleRules rules)
      throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedBaseState(db, rules);
        Session session = makeSession(CHAR_ID, 71002, "RulesValid");

        Map<String, Object> talentReply =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
                P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
        require(((Number) talentReply.get("Result")).intValue() == 0, "0xF92D succeeds via loaded rules");

        Map<String, Object> blockedShape =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
                P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Not_Allowed"));
        require(((Number) blockedShape.get("Result")).intValue() == 1, "allowlist blocks unlisted shape");

        Map<String, Object> shapeReply =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
                P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Wolf_Nova"));
        require(((Number) shapeReply.get("Result")).intValue() == 0, "0x27CF succeeds via loaded rules");

        Map<String, Object> restoreReply =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
                P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
        require(((Number) restoreReply.get("Result")).intValue() == 0, "0x0EC0 succeeds via loaded rules");

        Map<String, Object> pctReply =
            dispatchAndDecode(
                db,
                session,
                P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
                P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
        require(((Number) pctReply.get("Result")).intValue() == 0, "0xB1D5 succeeds via loaded rules");
        require(((Number) pctReply.get("NewPercentage")).intValue() == 124, "0xB1D5 NewPercentage=124");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }

    // 重开 SQLite 复核持久一致性
    try (Database reopened = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      PetAndServantLifecycleService svc = new PetAndServantLifecycleService(reopened, rules);
      PetInstance pet1 = svc.getPet(CHAR_ID, PET_1).orElseThrow();
      PetInstance pet2 = svc.getPet(CHAR_ID, PET_2).orElseThrow();
      require("".equals(pet1.talentId()), "reopen pet1 talent cleared");
      require("Talent_Fire_Core".equals(pet2.talentId()), "reopen pet2 talent persisted");
      require("Shape_Wolf_Orig".equals(pet1.shapeId()), "reopen pet1 shape restored");
      require(pet1.statusPercentage() == 124, "reopen pet1 statusPercentage=124");
      require(readGold(reopened, CHAR_ID) == 8_300L, "reopen gold=8300 (10000 - 600 - 400 - 200 - 500)");
      require(countItem(reopened, CHAR_ID, TALENT_STONE) == 1, "reopen talent stone consumed");
      require(countItem(reopened, CHAR_ID, SHAPE_STONE) == 1, "reopen shape stone consumed");
      require(countItem(reopened, CHAR_ID, RESTORE_STONE) == 1, "reopen restore stone consumed");
      require(countItem(reopened, CHAR_ID, REROLL_STONE) == 1, "reopen reroll stone consumed");
    }
  }

  private static void verifySystemPropertyReloadAndZeroCostToggle() throws Exception {
    Path zeroCostFile = Files.createTempFile("pet_lifecycle_zero-", ".properties");
    Path dbFile = Files.createTempFile("p12-pet-rules-zero-", ".db");
    try {
      Files.writeString(
          zeroCostFile,
          "transform.zeroCostAllowed=true\n"
              + "transform.minStatusPercentage=80\n"
              + "transform.maxStatusPercentage=120\n",
          StandardCharsets.UTF_8);
      System.setProperty(P12PetTransformBridge.RULES_PATH_PROPERTY, zeroCostFile.toString());
      require(P12PetTransformBridge.loadConfiguredRules(), "loadConfiguredRules reads system property");
      require(P12PetTransformBridge.rules().transformRules().zeroCostAllowed(), "zeroCostAllowed=true applied");

      P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 115);
      try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
        try {
          seedBaseState(db, P12PetTransformBridge.rules());
          Session session = makeSession(CHAR_ID, 71003, "ZeroCost");
          long goldBefore = readGold(db, CHAR_ID);
          Map<String, Object> reply =
              dispatchAndDecode(
                  db,
                  session,
                  P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
                  P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
          require(((Number) reply.get("Result")).intValue() == 0, "explicit zeroCostAllowed=true permits 0xB1D5");
          require(((Number) reply.get("NewPercentage")).intValue() == 115, "zero-cost NewPercentage=115");
          require(readGold(db, CHAR_ID) == goldBefore, "zero-cost keeps gold unchanged");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      System.clearProperty(P12PetTransformBridge.RULES_PATH_PROPERTY);
      Files.deleteIfExists(zeroCostFile);
      cleanupDb(dbFile);
    }
  }

  private static void verifyInvalidConfigsAtomicallyFallbackToFailClosed() throws Exception {
    Path validFile = Files.createTempFile("pet_lifecycle_valid_seed-", ".properties");
    Path badFile = Files.createTempFile("pet_lifecycle_bad-", ".properties");
    Path dbFile = Files.createTempFile("p12-pet-rules-bad-", ".db");
    String[] invalidPayloads = {
      // 负数金币
      validRulesContent().replace("transform.talentTransfer.goldCost=600", "transform.talentTransfer.goldCost=-1"),
      // 负数材料数
      validRulesContent().replace("transform.changeShape.materialCount=1", "transform.changeShape.materialCount=-2"),
      // 未显式 zeroCostAllowed=true 的全零成本项（半配置）
      "transform.talentTransfer.goldCost=600\n"
          + "transform.changeShape.goldCost=400\n"
          + "transform.restoreShape.goldCost=200\n",
      // 未知键名拼写
      validRulesContent() + "\ntransform.talentTransfer.gold_cost=999\n",
      // 材料数量 > 0 但缺失 materialItemId
      validRulesContent().replace("transform.restoreShape.materialItemId=" + RESTORE_STONE,
          "transform.restoreShape.materialItemId="),
      // materialItemId 非空但 materialCount == 0
      validRulesContent().replace("transform.resetOptions.materialCount=1",
          "transform.resetOptions.materialCount=0"),
      // 非法数字格式
      validRulesContent().replace("transform.changeShape.goldCost=400", "transform.changeShape.goldCost=abc"),
      // 非法布尔值
      validRulesContent() + "\ntransform.zeroCostAllowed=yes\n",
      // 非法 Unicode 转义
      "transform.talentTransfer.materialItemId=\\uZZZZ\n",
      // 非法 shape allowlist
      validRulesContent().replace("Shape_Wolf_Nova,Shape_Wolf_Prime", "Shape_Wolf_Nova,'; DROP TABLE p19_pet_instance;--")
    };

    try {
      Files.writeString(validFile, validRulesContent(), StandardCharsets.UTF_8);
      try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
        try {
          seedBaseState(db, LifecycleRules.defaultRules());
          Session session = makeSession(CHAR_ID, 71004, "BadConfig");
          for (int i = 0; i < invalidPayloads.length; i++) {
            // 先加载合法规则，再尝试加载非法配置，验证失败时原子回退为 fail-closed 而非残留半加载态
            require(P12PetTransformBridge.loadRulesFromPath(validFile), "seed valid rules before bad #" + i);
            Files.writeString(badFile, invalidPayloads[i], StandardCharsets.UTF_8);
            require(!P12PetTransformBridge.loadRulesFromPath(badFile), "invalid config rejected #" + i);
            require(
                !P12PetTransformBridge.rules().transformRules().zeroCostAllowed(),
                "fallback zeroCostAllowed=false #" + i);
            assertAllFourTransformsRejected(db, session, "invalid config #" + i);
          }

          // 缺失文件与 null 路径同样原子回退 fail-closed
          require(P12PetTransformBridge.loadRulesFromPath(validFile), "seed valid rules before missing file");
          require(
              !P12PetTransformBridge.loadRulesFromPath(Path.of("/tmp/nonexistent-pet-rules-99999.properties")),
              "missing file rejected");
          assertAllFourTransformsRejected(db, session, "missing file");

          require(P12PetTransformBridge.loadRulesFromPath(validFile), "seed valid rules before null path");
          require(!P12PetTransformBridge.loadRulesFromPath(null), "null path rejected");
          assertAllFourTransformsRejected(db, session, "null path");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    } finally {
      Files.deleteIfExists(validFile);
      Files.deleteIfExists(badFile);
      cleanupDb(dbFile);
    }
  }

  private static String validRulesContent() {
    return "transform.talentTransfer.goldCost=600\n"
        + "transform.talentTransfer.materialItemId=" + TALENT_STONE + "\n"
        + "transform.talentTransfer.materialCount=1\n"
        + "transform.changeShape.goldCost=400\n"
        + "transform.changeShape.materialItemId=" + SHAPE_STONE + "\n"
        + "transform.changeShape.materialCount=1\n"
        + "transform.restoreShape.goldCost=200\n"
        + "transform.restoreShape.materialItemId=" + RESTORE_STONE + "\n"
        + "transform.restoreShape.materialCount=1\n"
        + "transform.resetOptions.goldCost=500\n"
        + "transform.resetOptions.materialItemId=" + REROLL_STONE + "\n"
        + "transform.resetOptions.materialCount=1\n"
        + "transform.zeroCostAllowed=false\n"
        + "transform.minStatusPercentage=50\n"
        + "transform.maxStatusPercentage=150\n"
        + "transform.allowedShapeIds=Shape_Wolf_Nova,Shape_Wolf_Prime\n";
  }

  private static void assertAllFourTransformsRejected(Database db, Session session, String label) {
    Map<String, Object> r1 =
        dispatchAndDecode(
            db,
            session,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
    Map<String, Object> r2 =
        dispatchAndDecode(
            db,
            session,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Wolf_Nova"));
    Map<String, Object> r3 =
        dispatchAndDecode(
            db,
            session,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
    Map<String, Object> r4 =
        dispatchAndDecode(
            db,
            session,
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
    require(((Number) r1.get("Result")).intValue() == 1, label + " rejects 0xF92D");
    require(((Number) r2.get("Result")).intValue() == 1, label + " rejects 0x27CF");
    require(((Number) r3.get("Result")).intValue() == 1, label + " rejects 0x0EC0");
    require(((Number) r4.get("Result")).intValue() == 1, label + " rejects 0xB1D5");
  }

  private static PetAndServantLifecycleService seedBaseState(Database db, LifecycleRules rules)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia) VALUES "
              + "(" + CHAR_ID + ", 8101, 'RulesTester', 10000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0, expire_time TEXT)");
    }
    PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
    PetAndServantLifecycleService.ensureSchema(db);
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_1, "Pet_Wolf_Alpha", 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_ID, PET_1, 2000L);
    lifecycle.setPetTalent(CHAR_ID, PET_1, "Talent_Fire_Core");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE p19_pet_instance SET shape_id = 'Shape_Wolf_Alt' WHERE pet_serial = ?")) {
      ps.setLong(1, PET_1);
      ps.executeUpdate();
    }
    lifecycle.hatchOrAdoptPet(CHAR_ID, PET_2, "Pet_Fox_Beta", 80, 100, "Shape_Fox_Orig");
    insertMaterial(db, CHAR_ID, 1, EVOLVE_T1, 2);
    insertMaterial(db, CHAR_ID, 2, TALENT_STONE, 2);
    insertMaterial(db, CHAR_ID, 3, SHAPE_STONE, 2);
    insertMaterial(db, CHAR_ID, 4, RESTORE_STONE, 2);
    insertMaterial(db, CHAR_ID, 5, REROLL_STONE, 2);
    return lifecycle;
  }

  private static void insertMaterial(
      Database db, int characterId, int slotIndex, String itemId, int stackCount) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, tab, slot_index) "
                    + "VALUES (?, ?, ?, 0, ?, ?)")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.setInt(3, stackCount);
      ps.setInt(4, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.setInt(5, slotIndex);
      ps.executeUpdate();
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    require(handled && sink.size() == 1, "dispatched single reply for op=" + opcode);
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    require(sink.get(0).opcode() == schema.s2cOpcode(), "S2C opcode matches schema");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, sink.get(0).body());
    require(decoded != null, "wire decode with 0 unread bytes");
    return decoded;
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session s = new Session("pet-rules-loader-test-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(serial);
    s.account(accountName);
    return s;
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
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void restoreProperty(String previous) {
    if (previous == null) {
      System.clearProperty(P12PetTransformBridge.RULES_PATH_PROPERTY);
    } else {
      System.setProperty(P12PetTransformBridge.RULES_PATH_PROPERTY, previous);
    }
  }

  private static void cleanupDb(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void require(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12PetTransformRulesLoaderRegression failed: " + label);
    }
  }
}
