// 【模块职责】验证 L148 宝石槽位穿戴态确定性消歧、跨角色会话一致校验以及材料负槽/限时拦截。
// 【上游入口与下游输出】直接调用 JewelSocketService 四大入口，核对 SQLite 角色金币、库存与 p12_item_jewel_sockets 实态。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 库与 XML 夹具；结束时清理规则缓存与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 JewelSocketSchema 或 JewelSocketService 后运行 java -ea org.jfzr.hardening.L148JewelSlotAndSessionGuardTest。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.InventoryTabIndex;

public final class L148JewelSlotAndSessionGuardTest {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static int assertions;

  private L148JewelSlotAndSessionGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l148-jewel-slot-session-");
    try {
      Path xmlRoot = writeXmlFixture(tempDir);
      JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
      verifyEquippedAndBagCollisionDisambiguation(tempDir.resolve("collision.db"));
      verifySameEquippedDuplicateStillRejected(tempDir.resolve("dup-same-equipped.db"));
      verifyCrossCharacterSessionGuard(tempDir.resolve("cross-char.db"));
      verifySingleEquippedAndSingleBagFullFlows(tempDir.resolve("single-flows.db"));
      verifyMaterialSlotAndExpiryGuards(tempDir.resolve("material-guards.db"));
      System.out.println("PASS: L148JewelSlotAndSessionGuardTest assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      P12WaveRouter.shutdownAllBatchEngines();
      deleteRecursively(tempDir);
    }
  }

  private static void verifyEquippedAndBagCollisionDisambiguation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 201, "Hero201", 20_000L);
      long equippedRow = insertItem(db, 201, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1, null);
      long bagRow = insertItem(db, 201, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 201, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0, null);
      insertItem(db, 201, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0, null);
      insertItem(db, 201, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 1, 0, null);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(201, "Hero201");

      Map<String, Object> makeRes = callMakeSocket(dao, 201, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      require(intVal(makeRes, "Result") == 0, "同槽穿戴+背包并存时 makeJewelSocket 应确定性放行");

      Map<String, Object> upgRes = callUpgradeSocket(dao, 201, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 1);
      require(intVal(upgRes, "Result") == 0, "同槽穿戴+背包并存时 upgradeJewelSocket 应确定性放行");

      Map<String, Object> insRes = callInsertJewel(dao, 201, session, EQUIP_TAB, 0, 0, JEWEL_TAB, 0);
      require(intVal(insRes, "Result") == 0, "同槽穿戴+背包并存时 insertJewelItem 应确定性放行");

      Optional<JewelSocketService.ItemSocketState> bagState =
          JewelSocketService.loadItemSocketState(dao, 201, bagRow);
      Optional<JewelSocketService.ItemSocketState> equippedState =
          JewelSocketService.loadItemSocketState(dao, 201, equippedRow);
      require(bagState.isPresent(), "确定性消歧应优先锁定未穿戴背包武器行");
      require(
          bagState.get().socketCount() == 1
              && "Shape_Circle_Lv2".equals(bagState.get().primarySocketShapeId())
              && "Jewel_Ruby_Lv2".equals(bagState.get().primaryJewelId()),
          "背包武器行应持久化开孔、升孔与镶嵌状态");
      require(equippedState.isEmpty(), "已穿戴武器行不应被误改写");
      require(queryGold(db, 201) == 17_200L, "金币应精确扣除 1000 + 1500 + 300 = 2800");
    }
  }

  private static void verifySameEquippedDuplicateStillRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 201, "DupHero", 10_000L);
      insertItem(db, 201, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 201, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 201, EQUIP_TAB, 1, "Weapon_Test_01", 1, 1, null);
      insertItem(db, 201, EQUIP_TAB, 1, "Weapon_Test_01", 1, 1, null);
      insertItem(db, 201, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, null);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(201, "DupHero");

      Map<String, Object> dupBag = callMakeSocket(dao, 201, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      require(intVal(dupBag, "Result") == 1, "同一 equipped=0 重复行必须视为数据异常拒单");

      Map<String, Object> dupWorn = callMakeSocket(dao, 201, session, EQUIP_TAB, 1, 0, MATERIAL_TAB, 0);
      require(intVal(dupWorn, "Result") == 1, "同一 equipped=1 重复行必须视为数据异常拒单");

      require(queryGold(db, 201) == 10_000L, "重复行拒单后金币必须零变化");
      require(queryStack(db, 201, "Mat_Drill_01") == 2, "重复行拒单后材料必须零变化");
      require(countSocketRows(db, 201) == 0, "重复行拒单后不得写入槽位表");
    }
  }

  private static void verifyCrossCharacterSessionGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 201, "Attacker", 10_000L);
      insertCharacter(db, 202, "Victim", 15_000L);
      long victimEquip = insertItem(db, 202, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 202, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0, null);
      insertItem(db, 202, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0, null);
      insertItem(db, 202, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0, null);
      insertItem(db, 202, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, null);
      insertItem(db, 202, JEWEL_TAB, 1, "Jewel_Ruby_Compat", 1, 0, null);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session attacker = makeSession(201, "Attacker");
      Session victim = makeSession(202, "Victim");

      // 先由受害者本人合法开一次孔，以便后续测试跨角色 upgradeJewelSocket 与 insertJewelItem
      require(
          intVal(callMakeSocket(dao, 202, victim, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), "Result") == 0,
          "前置：角色 202 合法开主孔成功");
      long goldSnapshot = queryGold(db, 202);
      int drillSnapshot = queryStack(db, 202, "Mat_Drill_01");
      int polishSnapshot = queryStack(db, 202, "Mat_Polish_01");
      int catalystSnapshot = queryStack(db, 202, "Mat_Catalyst_01");
      int lv1Snapshot = queryStack(db, 202, "Jewel_Ruby_Lv1");
      int compatSnapshot = queryStack(db, 202, "Jewel_Ruby_Compat");

      // 会话 201 跨角色调用角色 202 的全部 4 个宝石入口必须全部返回 Result=1
      Map<String, Object> crossMake =
          callMakeSocket(dao, 202, attacker, EQUIP_TAB, 0, 1, MATERIAL_TAB, 0);
      require(intVal(crossMake, "Result") == 1, "跨角色 makeJewelSocket 必须返回 Result=1");

      Map<String, Object> crossUpgrade =
          callUpgradeSocket(dao, 202, attacker, EQUIP_TAB, 0, 0, MATERIAL_TAB, 1);
      require(intVal(crossUpgrade, "Result") == 1, "跨角色 upgradeJewelSocket 必须返回 Result=1");

      Map<String, Object> crossInsert =
          callInsertJewel(dao, 202, attacker, EQUIP_TAB, 0, 0, JEWEL_TAB, 1);
      require(intVal(crossInsert, "Result") == 1, "跨角色 insertJewelItem 必须返回 Result=1");

      Map<String, Object> crossCombine =
          callCombineJewel(dao, 202, attacker, JEWEL_TAB, 0, MATERIAL_TAB, 2);
      require(
          intVal(crossCombine, "Result") == 1
              && "".equals(crossCombine.get("OutputJewelId"))
              && longVal(crossCombine, "StackCount") == 0L,
          "跨角色 upgradeJewelItem(combineJewel) 必须返回 Result=1 且无产出");

      // 非正 characterId 同样被拒绝
      Map<String, Object> zeroChar =
          callMakeSocket(dao, 0, makeSession(0, "Zero"), EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      require(intVal(zeroChar, "Result") == 1, "characterId<=0 必须返回 Result=1");

      // 核对角色 202 金币、背包与槽位零变化
      require(queryGold(db, 202) == goldSnapshot, "跨角色拦截后角色 202 金币零变化");
      require(queryStack(db, 202, "Mat_Drill_01") == drillSnapshot, "跨角色拦截后钻头库存零变化");
      require(queryStack(db, 202, "Mat_Polish_01") == polishSnapshot, "跨角色拦截后抛光材料零变化");
      require(queryStack(db, 202, "Mat_Catalyst_01") == catalystSnapshot, "跨角色拦截后催化剂零变化");
      require(queryStack(db, 202, "Jewel_Ruby_Lv1") == lv1Snapshot, "跨角色拦截后 Lv1 宝石零变化");
      require(queryStack(db, 202, "Jewel_Ruby_Compat") == compatSnapshot, "跨角色拦截后兼容宝石零变化");
      require(queryStack(db, 202, "Jewel_Ruby_Lv2") == 0, "跨角色拦截后不得产出 Lv2 宝石");
      JewelSocketService.ItemSocketState state =
          JewelSocketService.loadItemSocketState(dao, 202, victimEquip).orElseThrow();
      require(
          state.socketCount() == 1
              && "Shape_Circle_Lv1".equals(state.primarySocketShapeId())
              && "".equals(state.primaryJewelId()),
          "跨角色拦截后角色 202 装备槽位状态零变化");
    }
  }

  private static void verifySingleEquippedAndSingleBagFullFlows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 301, "SingleFlow", 30_000L);
      long wornEquip = insertItem(db, 301, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1, null);
      long bagEquip = insertItem(db, 301, EQUIP_TAB, 1, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 301, MATERIAL_TAB, 0, "Mat_Drill_01", 4, 0, null);
      insertItem(db, 301, MATERIAL_TAB, 1, "Mat_Polish_01", 4, 0, null);
      insertItem(db, 301, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0, null);
      insertItem(db, 301, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 4, 0, null);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(301, "SingleFlow");

      // 合成两颗 Jewel_Ruby_Lv2 分别镶嵌到单行穿戴装备与单行背包装备
      Map<String, Object> c1 = callCombineJewel(dao, 301, session, JEWEL_TAB, 0, MATERIAL_TAB, 2);
      require(
          intVal(c1, "Result") == 0 && "Jewel_Ruby_Lv2".equals(c1.get("OutputJewelId")),
          "第一次宝石合成成功");
      Map<String, Object> c2 = callCombineJewel(dao, 301, session, JEWEL_TAB, 0, MATERIAL_TAB, 2);
      require(
          intVal(c2, "Result") == 0 && "Jewel_Ruby_Lv2".equals(c2.get("OutputJewelId")),
          "第二次宝石合成成功");
      int lv2Slot = findSlot(db, 301, JEWEL_TAB, "Jewel_Ruby_Lv2");
      require(lv2Slot >= 0, "合成产出的 Jewel_Ruby_Lv2 落入 JEWEL_TAB");

      // 单行已穿戴装备：打孔 -> 升级 -> 镶嵌
      require(intVal(callMakeSocket(dao, 301, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), "Result") == 0,
          "单行已穿戴装备打孔返回 Result=0");
      require(intVal(callUpgradeSocket(dao, 301, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 1), "Result") == 0,
          "单行已穿戴装备升孔返回 Result=0");
      require(intVal(callInsertJewel(dao, 301, session, EQUIP_TAB, 0, 0, JEWEL_TAB, lv2Slot), "Result") == 0,
          "单行已穿戴装备镶嵌返回 Result=0");

      // 单行背包装备：打孔 -> 升级 -> 镶嵌
      require(intVal(callMakeSocket(dao, 301, session, EQUIP_TAB, 1, 0, MATERIAL_TAB, 0), "Result") == 0,
          "单行背包装备打孔返回 Result=0");
      require(intVal(callUpgradeSocket(dao, 301, session, EQUIP_TAB, 1, 0, MATERIAL_TAB, 1), "Result") == 0,
          "单行背包装备升孔返回 Result=0");
      require(intVal(callInsertJewel(dao, 301, session, EQUIP_TAB, 1, 0, JEWEL_TAB, lv2Slot), "Result") == 0,
          "单行背包装备镶嵌返回 Result=0");

      JewelSocketService.ItemSocketState wornState =
          JewelSocketService.loadItemSocketState(dao, 301, wornEquip).orElseThrow();
      JewelSocketService.ItemSocketState bagState =
          JewelSocketService.loadItemSocketState(dao, 301, bagEquip).orElseThrow();
      require("Jewel_Ruby_Lv2".equals(wornState.primaryJewelId()), "单行穿戴装备镶嵌结果落库");
      require("Jewel_Ruby_Lv2".equals(bagState.primaryJewelId()), "单行背包装备镶嵌结果落库");
    }
  }

  private static void verifyMaterialSlotAndExpiryGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 401, "MatGuard", 10_000L);
      insertItem(db, 401, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 401, MATERIAL_TAB, -1, "Mat_Drill_01", 2, 0, null);
      insertItem(db, 401, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, "2020-01-01T00:00:00Z");
      insertItem(db, 401, MATERIAL_TAB, 1, "Mat_Drill_01", 2, 0, "2099-01-01T00:00:00Z");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(401, "MatGuard");

      require(
          intVal(callMakeSocket(dao, 401, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, -1), "Result") == 1,
          "负槽位材料(slot_index=-1)必须被拒绝");
      require(
          intVal(callMakeSocket(dao, 401, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), "Result") == 1,
          "已过期材料必须被拒绝");
      require(
          intVal(callMakeSocket(dao, 401, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 1), "Result") == 1,
          "未过期限时材料必须被拒绝");
      require(queryGold(db, 401) == 10_000L, "材料守卫拒单后金币零变化");
      require(countSocketRows(db, 401) == 0, "材料守卫拒单后槽位零写入");
    }
  }

  private static Map<String, Object> callMakeSocket(
      P12WaveStateDao dao, int characterId, Session session,
      int equipTab, int equipSlot, int socketIndex, int matTab, int matSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    JewelSocketService.makeJewelSocket(
        dao,
        characterId,
        session,
        new Packet(
            P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
            JewelSocketService.encodeSocketRequest(equipTab, equipSlot, socketIndex, matTab, matSlot)),
        overrides);
    return overrides;
  }

  private static Map<String, Object> callUpgradeSocket(
      P12WaveStateDao dao, int characterId, Session session,
      int equipTab, int equipSlot, int socketIndex, int matTab, int matSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelSocket(
        dao,
        characterId,
        session,
        new Packet(
            P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
            JewelSocketService.encodeSocketRequest(equipTab, equipSlot, socketIndex, matTab, matSlot)),
        overrides);
    return overrides;
  }

  private static Map<String, Object> callInsertJewel(
      P12WaveStateDao dao, int characterId, Session session,
      int equipTab, int equipSlot, int socketIndex, int jewelTab, int jewelSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    JewelSocketService.insertJewelItem(
        dao,
        characterId,
        session,
        new Packet(
            P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
            JewelSocketService.encodeInsertRequest(equipTab, equipSlot, socketIndex, jewelTab, jewelSlot)),
        overrides);
    return overrides;
  }

  private static Map<String, Object> callCombineJewel(
      P12WaveStateDao dao, int characterId, Session session,
      int jewelTab, int jewelSlot, int matTab, int matSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelItem(
        dao,
        characterId,
        session,
        new Packet(
            P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
            JewelSocketService.encodeCombineRequest(jewelTab, jewelSlot, matTab, matSlot)),
        overrides);
    return overrides;
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("l148-jewel-" + charId, null, Stage.GAME);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static Path writeXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        """
        <EquipmentJewelSocketInfo>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="1" InitialShapeId="Shape_Square_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="2" GoldCost="2000"/>
          <SocketUpgradeRule FromShapeId="Shape_Circle_Lv1" ToShapeId="Shape_Circle_Lv2"
                             MaterialItemId="Mat_Polish_01" MaterialCount="1" GoldCost="1500"/>
        </EquipmentJewelSocketInfo>
        """);
    Files.writeString(
        itemDir.resolve("JewelInfo.xml"),
        """
        <JewelInfo>
          <Jewel JewelId="Jewel_Ruby_Lv2" CompatibleShapes="Shape_Circle_Lv2"
                 CompatibleEquipIds="Weapon_Test_01" InsertGoldCost="300"/>
          <Jewel JewelId="Jewel_Ruby_Compat" CompatibleShapes="Shape_Circle_Lv1,Shape_Circle_Lv2"
                 CompatibleEquipIds="Weapon_Test_01" InsertGoldCost="200"/>
        </JewelInfo>
        """);
    Files.writeString(
        itemDir.resolve("EnchantJewelCombineInfo.xml"),
        """
        <EnchantJewelCombineInfo>
          <Recipe RecipeId="Combine_Ruby_1_to_2" InputJewelId="Jewel_Ruby_Lv1" InputCount="2"
                  MaterialItemId="Mat_Catalyst_01" MaterialCount="1" GoldCost="1200"
                  OutputJewelId="Jewel_Ruby_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
        </EnchantJewelCombineInfo>
        """);
    return dbDir;
  }

  private static void seedStockTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1, "
              + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
    }
  }

  private static void insertCharacter(Database db, int id, String name, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, account_id, gold, dia) VALUES (?, ?, ?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, id);
      ps.setLong(4, gold);
      ps.executeUpdate();
    }
  }

  private static long insertItem(
      Database db, int charId, int tab, int slot, String itemId,
      int stack, int equipped, String expireTime) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + Math.max(0, slot));
      ps.setInt(3, slot);
      ps.setLong(4, charId * 10_000L + tab * 1_000L + (slot + 10L) * 10L + equipped);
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

  private static long queryGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryStack(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int findSlot(Database db, int charId, int tab, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT slot_index FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND item_id = ? AND equipped = 0 LIMIT 1")) {
      ps.setInt(1, charId);
      ps.setInt(2, tab);
      ps.setString(3, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int countSocketRows(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM p12_item_jewel_sockets WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof Number number ? number.intValue() : -1;
  }

  private static long longVal(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof Number number ? number.longValue() : -1L;
  }

  private static void require(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148JewelSlotAndSessionGuardTest failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // temp directory cleanup best-effort
        }
      });
    } catch (Exception ignored) {
      // temp directory cleanup best-effort
    }
  }
}
