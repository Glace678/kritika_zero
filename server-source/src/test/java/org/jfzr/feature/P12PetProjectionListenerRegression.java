/* 【模块职责】验证 P12PetTransformBridge 宠物投影监听器注册中心、overrides 类型安全提取、未接线告警与自动喂食节拍回调契约。
 * 【上游入口与下游输出】通过 P12InventoryTransformService 与 P12PetTransformBridge 驱动领养/进化/换形/复原/传天赋/洗属性/自动喂食并核对回调与落库一致。
 * 【线程模型与不变量】独占临时 SQLite 文件并在 finally 清理临时库与测试钩子；监听器异常绝不阻断已提交事务与 S2C 回包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 P12PetTransformBridge 监听器或自动喂食钩子后运行本回归、PetAutoFeedRegression 与 StockPetAdoptLifecycleRegression。
 */

package org.jfzr.feature;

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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12PetTransformBridge.PetProjectionSyncListener;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedStatus;
import org.jfzr.feature.PetAndServantLifecycleService.AutoFeedTickResult;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12PetProjectionListenerRegression {
  private static final int CHAR_ID = 3001;
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static final String FOOD_ID = "Pet_Consume_Food";
  private static int assertions;

  private record ProjectionEvent(int charId, int opCode, PetProjection projection) {}

  private P12PetProjectionListenerRegression() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("p12-pet-projection-listener-", ".db");
    try {
      runAll(dbPath);
      System.out.println("P12PetProjectionListenerRegression PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetProjectionListenersForTest();
      P12PetTransformBridge.resetRulesForTest();
      P12PetTransformBridge.resetPercentageRollerForTest();
      deleteDbFiles(dbPath);
    }
  }

  private static void runAll(Path dbPath) throws Exception {
    LifecycleRules rules = testRules();
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 137);
    P12PetTransformBridge.resetProjectionListenersForTest();

    verifyExtractProjectionSafety();
    verifyRegisterUnregisterContract();

    try (Database db = openDatabase(dbPath)) {
      try {
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        Session session = makeSession(CHAR_ID, "ListenerHero");

        long pet1 = verifyUnwiredWarningAndAdopt(db, dao, session);
        long pet2 = adoptPet(db, dao, session, 47);
        verifyTransformCallbacks(db, dao, session, lifecycle, pet1, pet2);
        verifyAutoFeedTickCallback(db, dao, session, lifecycle, pet1);
        verifyExceptionIsolationAndUnregister(db, dao, session, pet1);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyExtractProjectionSafety() {
    require(
        P12PetTransformBridge.extractProjectionFromOverrides(null).isEmpty(),
        "null overrides 应返回 Optional.empty()");
    Map<String, Object> empty = new LinkedHashMap<>();
    require(
        P12PetTransformBridge.extractProjectionFromOverrides(empty).isEmpty(),
        "缺失键时应返回 Optional.empty()");
    Map<String, Object> wrongType = new LinkedHashMap<>();
    wrongType.put(P12PetTransformBridge.STOCK_PET_PROJECTION_SYNC_KEY, "invalid-type");
    require(
        P12PetTransformBridge.extractProjectionFromOverrides(wrongType).isEmpty(),
        "非 PetProjection 类型值应安全返回 Optional.empty()");
  }

  private static void verifyRegisterUnregisterContract() {
    require(!P12PetTransformBridge.registerProjectionListener(null), "null 监听器注册应返回 false");
    require(!P12PetTransformBridge.unregisterProjectionListener(null), "null 监听器注销应返回 false");
    PetProjectionSyncListener noop = (c, op, p) -> {};
    require(P12PetTransformBridge.registerProjectionListener(noop), "首次注册应返回 true");
    require(!P12PetTransformBridge.registerProjectionListener(noop), "重复注册同一实例应去重返回 false");
    require(P12PetTransformBridge.registeredProjectionListenerCount() == 1, "已注册计数应为 1");
    require(P12PetTransformBridge.unregisterProjectionListener(noop), "首次注销应返回 true");
    require(!P12PetTransformBridge.unregisterProjectionListener(noop), "重复注销应返回 false");
    require(P12PetTransformBridge.registeredProjectionListenerCount() == 0, "注销后计数应为 0");
  }

  private static long verifyUnwiredWarningAndAdopt(
      Database db, P12WaveStateDao dao, Session session) throws Exception {
    require(!P12PetTransformBridge.hasWarnedMissingProjectionListener(), "初始未触发缺失消费者告警");
    require(P12PetTransformBridge.unconsumedProjectionDropCount() == 0L, "初始未消费计数应为 0");

    long petSerial = adoptPet(db, dao, session, 47);
    Map<String, Object> adoptOverrides = new LinkedHashMap<>();
    Optional<PetProjection> published =
        P12PetTransformBridge.publishPetProjection(
            dao, CHAR_ID, petSerial, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptOverrides);
    require(published.isPresent(), "领养后 publishPetProjection 应加载到投影");
    require(
        published.equals(P12PetTransformBridge.extractProjectionFromOverrides(adoptOverrides)),
        "extractProjectionFromOverrides 应与 publishPetProjection 一致");
    require(P12PetTransformBridge.hasWarnedMissingProjectionListener(), "首次无监听器变更应置位去重告警标志");
    require(P12PetTransformBridge.unconsumedProjectionDropCount() == 1L, "首次无监听器变更应累计 1 次未消费");

    P12PetTransformBridge.publishPetProjection(
        dao, CHAR_ID, petSerial, P12InventoryTransformService.OP_SHOP_ADOPT_PET, null);
    require(P12PetTransformBridge.hasWarnedMissingProjectionListener(), "第二次无监听器变更保持已告警态");
    require(P12PetTransformBridge.unconsumedProjectionDropCount() == 2L, "第二次无监听器变更应累计 2 次未消费");
    return petSerial;
  }

  private static void verifyTransformCallbacks(
      Database db,
      P12WaveStateDao dao,
      Session session,
      PetAndServantLifecycleService lifecycle,
      long pet1,
      long pet2)
      throws Exception {
    List<ProjectionEvent> events = new ArrayList<>();
    PetProjectionSyncListener recorder = (c, op, p) -> events.add(new ProjectionEvent(c, op, p));
    require(P12PetTransformBridge.registerProjectionListener(recorder), "注册录制监听器应成功");
    try {
      // 1. Adopt notification
      Map<String, Object> adoptOverrides = new LinkedHashMap<>();
      P12PetTransformBridge.publishPetProjection(
          dao, CHAR_ID, pet1, P12InventoryTransformService.OP_SHOP_ADOPT_PET, adoptOverrides);
      assertLastEvent(
          events, dao, adoptOverrides, pet1, P12InventoryTransformService.OP_SHOP_ADOPT_PET);

      // 2. Evolve (0xF6D6)
      lifecycle.addExperience(CHAR_ID, pet1, 150L);
      lifecycle.setPetTalent(CHAR_ID, pet1, "Talent_Crit_Boost");
      seedItem(db, CHAR_ID, 1, EVOLVE_STONE, 2, 0);
      Map<String, Object> evolveOverrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_EVOLVE_PET,
              P12PetTransformBridge.encodeEvolvePetRequest(pet1, "Shape_Wolf_Stage1"));
      require(((Number) evolveOverrides.get("Result")).intValue() == 0, "进化应成功");
      ProjectionEvent evolveEv =
          assertLastEvent(
              events, dao, evolveOverrides, pet1, P12InventoryTransformService.OP_EVOLVE_PET);
      require(evolveEv.projection().evolveStage() == 1, "进化投影阶段应为 1");
      require("Shape_Wolf_Stage1".equals(evolveEv.projection().shapeId()), "进化投影外形应更新");

      // 3. Change Shape (0x27CF)
      seedItem(db, CHAR_ID, 2, SHAPE_STONE, 1, 0);
      Map<String, Object> shapeOverrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
              P12PetTransformBridge.encodeChangePetShapeRequest(pet1, "Shape_Dragon_Aura"));
      require(((Number) shapeOverrides.get("Result")).intValue() == 0, "换形应成功");
      ProjectionEvent shapeEv =
          assertLastEvent(
              events, dao, shapeOverrides, pet1, P12InventoryTransformService.OP_CHANGE_PET_SHAPE);
      require("Shape_Dragon_Aura".equals(shapeEv.projection().shapeId()), "换形投影外形应更新");
      require(shapeEv.projection().shapeApplied(), "换形后 shapeApplied 应为 true");

      // 4. Restore Shape (0x0EC0)
      seedItem(db, CHAR_ID, 3, RESTORE_STONE, 1, 0);
      Map<String, Object> restoreOverrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
              P12PetTransformBridge.encodeRestorePetShapeRequest(pet1));
      require(((Number) restoreOverrides.get("Result")).intValue() == 0, "复原外形应成功");
      ProjectionEvent restoreEv =
          assertLastEvent(
              events,
              dao,
              restoreOverrides,
              pet1,
              P12InventoryTransformService.OP_RESTORE_PET_SHAPE);
      require(!restoreEv.projection().shapeApplied(), "复原后 shapeApplied 应为 false");

      // 5. Rejected duplicate restore must NOT notify listener
      int countBeforeReject = events.size();
      Map<String, Object> rejected =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
              P12PetTransformBridge.encodeRestorePetShapeRequest(pet1));
      require(((Number) rejected.get("Result")).intValue() == 1, "重复复原应被拒绝");
      require(events.size() == countBeforeReject, "失败回滚事务不得触发投影监听器");
      require(
          P12PetTransformBridge.extractProjectionFromOverrides(rejected).isEmpty(),
          "失败回滚 overrides 不得包含投影");

      // 6. Transfer Talent (0xF92D)
      seedItem(db, CHAR_ID, 4, TALENT_STONE, 1, 0);
      Map<String, Object> talentOverrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
              P12PetTransformBridge.encodeTransferPetTalentRequest(pet1, pet2));
      require(((Number) talentOverrides.get("Result")).intValue() == 0, "天赋转移应成功");
      ProjectionEvent talentEv =
          assertLastEvent(
              events,
              dao,
              talentOverrides,
              pet2,
              P12InventoryTransformService.OP_TRANSFER_PET_TALENT);
      require("Talent_Crit_Boost".equals(talentEv.projection().talentId()), "目标宠物投影应包含转移后天赋");

      // 7. Reroll Stat Percentage (0xB1D5)
      seedItem(db, CHAR_ID, 5, REROLL_STONE, 1, 0);
      Map<String, Object> statOverrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(pet1));
      require(((Number) statOverrides.get("Result")).intValue() == 0, "洗属性应成功");
      ProjectionEvent statEv =
          assertLastEvent(
              events,
              dao,
              statOverrides,
              pet1,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT);
      require(statEv.projection().statusPercentage() == 137, "洗属性投影百分比应为 137");
      require(Math.abs(statEv.projection().statMultiplier() - 1.37) < 1e-6, "洗属性倍率应为 1.37");
    } finally {
      P12PetTransformBridge.unregisterProjectionListener(recorder);
    }
  }

  private static void verifyAutoFeedTickCallback(
      Database db,
      P12WaveStateDao dao,
      Session session,
      PetAndServantLifecycleService lifecycle,
      long pet1)
      throws Exception {
    lifecycle.setSummoned(CHAR_ID, pet1, true);
    seedItem(db, CHAR_ID, 2, FOOD_ID, 2, 9);
    Map<String, Object> setFoodOverrides =
        invokeTransform(
            dao, session, P12InventoryTransformService.OP_SET_AUTO_PET_FOOD, RoleListBuilder.wstr(FOOD_ID));
    require(((Number) setFoodOverrides.get("Result")).intValue() == 0, "设置自动口粮应成功");

    List<ProjectionEvent> events = new ArrayList<>();
    PetProjectionSyncListener recorder = (c, op, p) -> events.add(new ProjectionEvent(c, op, p));
    P12PetTransformBridge.registerProjectionListener(recorder);
    try {
      // Above threshold: 80 -> 60 (>= 40) -> no auto-feed callback
      Map<String, Object> aboveOverrides = new LinkedHashMap<>();
      AutoFeedTickResult above =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(
              dao, CHAR_ID, 20, 30, 25L, aboveOverrides);
      require(above.autoFeed().status() == AutoFeedStatus.ABOVE_THRESHOLD, "高于阈值不触发自动喂食");
      require(events.isEmpty(), "未触发自动喂食时不应回调监听器");
      require(
          P12PetTransformBridge.extractProjectionFromOverrides(aboveOverrides).isEmpty(),
          "未触发自动喂食时 overrides 不应写入投影");

      // Below threshold: 80 -> 35 (< 40) -> auto-feed restores +30 -> 65 and deducts slot 2
      long expBefore =
          P12PetTransformBridge.loadPetProjection(dao, CHAR_ID, pet1).orElseThrow().exp();
      Map<String, Object> fedOverrides = new LinkedHashMap<>();
      AutoFeedTickResult fed =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(
              dao, CHAR_ID, 45, 30, 25L, fedOverrides);
      require(fed.autoFeed().status() == AutoFeedStatus.FED, "低于阈值应触发自动喂食");
      require(
          fed.syncedSlots().equals(List.of(new InventorySlotSync(9, 2, 0))),
          "口粮扣减应返回准确背包同步槽位");
      require(
          fed.syncedSlots().equals(fedOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "自动喂食 overrides 应写入背包扣减同步键");
      ProjectionEvent fedEv =
          assertLastEvent(events, dao, fedOverrides, pet1, P12PetTransformBridge.OP_AUTO_FEED_TICK);
      require(fedEv.projection().satiety() == 65, "自动喂食回调投影饱食度应为 65");
      require(fedEv.projection().exp() == expBefore + 25L, "自动喂食回调投影经验应增加 25");
    } finally {
      P12PetTransformBridge.unregisterProjectionListener(recorder);
    }
  }

  private static void verifyExceptionIsolationAndUnregister(
      Database db, P12WaveStateDao dao, Session session, long pet1) throws Exception {
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 142);
    seedItem(db, CHAR_ID, 6, REROLL_STONE, 1, 0);

    AtomicInteger healthyHits = new AtomicInteger();
    PetProjectionSyncListener throwing =
        (c, op, p) -> {
          throw new IllegalStateException("simulated listener failure");
        };
    PetProjectionSyncListener healthy = (c, op, p) -> healthyHits.incrementAndGet();
    P12PetTransformBridge.registerProjectionListener(throwing);
    P12PetTransformBridge.registerProjectionListener(healthy);
    try {
      Map<String, Object> overrides =
          invokeTransform(
              dao,
              session,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(pet1));
      require(((Number) overrides.get("Result")).intValue() == 0, "监听器抛异常不得影响洗属性回包 Result=0");
      require(((Number) overrides.get("NewPercentage")).intValue() == 142, "监听器抛异常不得影响 NewPercentage");
      require(healthyHits.get() == 1, "前置监听器抛异常不得阻断后续健康监听器");
      require(
          P12PetTransformBridge.loadPetProjection(dao, CHAR_ID, pet1).orElseThrow().statusPercentage()
              == 142,
          "监听器抛异常不得回滚已提交事务");

      // Auto-feed tick also isolates throwing listener
      AutoFeedTickResult fed =
          P12PetTransformBridge.tickSummonedPetSatietyAndAutoFeed(dao, CHAR_ID, 30, 20, 0L);
      require(fed.autoFeed().status() == AutoFeedStatus.FED, "监听器抛异常不得阻断自动喂食落库");
      require(healthyHits.get() == 2, "自动喂食场景下后续健康监听器仍应收到回调");
    } finally {
      P12PetTransformBridge.unregisterProjectionListener(throwing);
      P12PetTransformBridge.unregisterProjectionListener(healthy);
    }
    require(P12PetTransformBridge.registeredProjectionListenerCount() == 0, "全部注销后监听器数应为 0");
  }

  private static ProjectionEvent assertLastEvent(
      List<ProjectionEvent> events,
      P12WaveStateDao dao,
      Map<String, Object> overrides,
      long expectedSerial,
      int expectedOpCode) {
    require(!events.isEmpty(), "监听器应至少收到 1 条回调");
    ProjectionEvent ev = events.get(events.size() - 1);
    PetProjection dbProj = P12PetTransformBridge.loadPetProjection(dao, CHAR_ID, expectedSerial).orElseThrow();
    PetProjection overrideProj =
        P12PetTransformBridge.extractProjectionFromOverrides(overrides).orElseThrow();
    require(ev.charId() == CHAR_ID, "回调 charId 应匹配");
    require(ev.opCode() == expectedOpCode, "回调 opCode 应匹配 0x" + Integer.toHexString(expectedOpCode));
    require(ev.projection().equals(dbProj), "回调 PetProjection 应与数据库一致");
    require(ev.projection().equals(overrideProj), "回调 PetProjection 应与 overrides 提取值一致");
    return ev;
  }

  private static Map<String, Object> invokeTransform(
      P12WaveStateDao dao, Session session, int opCode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    String systemName = P12BinaryWireCodec.route(opCode).systemName();
    P12InventoryTransformService.handle(
        dao, CHAR_ID, session, systemName, new Packet(opCode, body), overrides);
    return overrides;
  }

  private static long adoptPet(
      Database db, P12WaveStateDao dao, Session session, int itemHash) throws Exception {
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12InventoryTransformService.handle(
        dao,
        CHAR_ID,
        session,
        "ShopSystem",
        new Packet(
            P12InventoryTransformService.OP_SHOP_ADOPT_PET,
            new PacketWriter().u32(itemHash).toByteArray()),
        overrides);
    require(overrides.get("Result") == null || ((Number) overrides.get("Result")).intValue() == 0, "领养应成功");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT MAX(item_serial) FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, CHAR_ID);
      ps.setString(2, "P12_Pet_" + itemHash);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next() && rs.getLong(1) > 0L, "领养后应产生有效宠物 serial");
        return rs.getLong(1);
      }
    }
  }

  private static LifecycleRules testRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 2, 1000L)),
        40,
        new TransformRules(
            TALENT_STONE, 1, 600L,
            SHAPE_STONE, 1, 400L,
            RESTORE_STONE, 1, 200L,
            REROLL_STONE, 1, 500L,
            50, 150),
        Set.of());
  }

  private static Database openDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    P12ContentCatalogDao.applyContentSchema(db);
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
            + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL, dia INTEGER NOT NULL, "
            + "updated_at TEXT, delete_at TEXT)");
    exec(
        db,
        "INSERT INTO game_character(id, name, account_id, level, gold, dia) "
            + "VALUES (" + CHAR_ID + ", 'ListenerHero', 301, 60, 1000000, 10000)");
    exec(
        db,
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, "
            + "paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
            + "CashInventoryNumber INTEGER, src_file TEXT)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) "
            + "VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    exec(db, "INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (6, 'PET_TAB', 'ROLE')");
    exec(
        db,
        "INSERT INTO p12_content_shop_item(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
            + "VALUES ('pet:47', 'fixture', 'P12_Pet_47', 'PET', 500, 1, 'test.xml')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
            + "Grade TEXT DEFAULT 'RARE', InventoryTab TEXT, "
            + "UsableInfo_CooldownCategory TEXT, UsableInfo_UseEffect TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id, Id, Grade, InventoryTab, UsableInfo_CooldownCategory, UsableInfo_UseEffect) "
            + "VALUES (5, 'Pet_Consume_Food', 'MIDDLE', 'PET_CONSUME_TAB', 'PET_Food', 'RESTORE_DURABILITY')");
    return db;
  }

  private static void seedItem(
      Database db, int charId, int slot, String itemId, int count, int tab) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, 40000 + tab * 100 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, 800_000L + tab * 100L + slot);
      ps.setString(5, itemId);
      ps.setInt(6, FOOD_ID.equals(itemId) ? 5 : 0);
      ps.setInt(7, count);
      ps.setInt(8, tab);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("p12-listener-" + charId, null, null);
    s.account(name);
    s.accountId(301L);
    s.characterId(charId);
    s.villageEntry(true);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("P12PetProjectionListenerRegression failed: " + message);
    }
    assertions++;
  }
}
