package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

/**
 * L149 基础属性养成加固测试：
 * 1. 跨量纲高切低重置目标初值并清零步数（阻断免费拉满上限）；
 * 2. 满步数低切高清零步数并允许后续 0x3028 升阶；
 * 3. 满步数装备低值覆写后清零步数并允许继续升阶，满值覆写同步步数上限；
 * 4. 同属性原地切换 0xEF6B 拒绝且不扣金币/材料/不写冷却；
 * 5. 18 字节宽串与槽位模式精确区分（含边界槽位与未 NUL 终止畸形包）；
 * 6. 重复 stoneItemId 的 XML 触发 IllegalStateException 且 0x3161 派发 fail-closed。
 */
public final class L149BaseStatusProgressionTest {
  private static final int CHAR_ID = 7001;
  private static final long WEAPON_SCALE_ID = 9001L;
  private static final long WEAPON_OVERRIDE_ID = 9002L;
  private static final long WEAPON_SAME_STAT_ID = 9003L;
  private static final long WEAPON_WIRE_ID = 9004L;

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l149-base-status-test");
    Path dbPath = tempRoot.resolve("l149.db");
    Path resourceRoot = tempRoot.resolve("Resource");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      writeXmlFixtures(resourceRoot);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        seedSchema(db);
        Session session = makeSession(CHAR_ID, "l149_tester");

        verifyCrossScaleHighToLowAndReverse(db, session);
        verifyOverrideStepResetAndCapSync(db, session);
        verifySameStatusChangeRejectedWithoutSideEffects(db, session);
        verify18ByteOverrideDecodeDisambiguation(db, session);
        verifyDuplicateOverrideStoneXmlThrowsIllegalState(db, session, tempRoot.resolve("DupResource"), resourceRoot);
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("L149BaseStatusProgressionTest PASS");
    } finally {
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
    }
  }

  private static void verifyCrossScaleHighToLowAndReverse(Database db, Session session) throws Exception {
    // 1) 初始高量纲 FLAT_ATK (100.0 -> 200.0, 2步满级)，先升1步到 150.0
    Map<String, Object> incHigh =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(incHigh.get("Result")) == 0, "高量纲初始 0x3028 应成功");
    checkNear(((Number) incHigh.get("Value")).floatValue(), 150.0f, "高量纲升阶后应为 150.0");

    // 2) 高量纲 (150.0) 切换至低量纲比率属性 CRIT_RATE [0.01, 0.05]：必须重置为 0.01 且步数清零
    Map<String, Object> chgToLow =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "CRIT_RATE"));
    check(asInt(chgToLow.get("Result")) == 0, "高量纲切至低量纲 0xEF6B 应成功");
    check("CRIT_RATE".equals(chgToLow.get("ChangedBaseStatusId")), "目标属性应为 CRIT_RATE");
    checkNear(
        queryFloat(db, "SELECT current_value FROM p12_base_status_state WHERE instance_id = " + WEAPON_SCALE_ID),
        0.01f,
        "高量纲切低量纲必须重置为目标初值 0.01，禁止免费满值 0.05");
    check(
        queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = " + WEAPON_SCALE_ID) == 0L,
        "高量纲切低量纲必须清零 increase_steps");
    checkNear(
        queryFloat(
            db,
            "SELECT value FROM equipment_instance_status WHERE instance_id = "
                + WEAPON_SCALE_ID
                + " AND kind = 'STATUS' AND source = 'P12_BASE_STATUS' AND status_key = 'CRIT_RATE'"),
        0.01f,
        "equipment_instance_status 必须同步为 0.01");

    // 3) 将低量纲 CRIT_RATE 升阶至满步数 (maxSteps=2: 0.01 -> 0.03 -> 0.05)
    Map<String, Object> lowStep1 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    Map<String, Object> lowStep2 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(lowStep1.get("Result")) == 0 && asInt(lowStep2.get("Result")) == 0, "低量纲 2 步升阶应成功");
    checkNear(((Number) lowStep2.get("Value")).floatValue(), 0.05f, "低量纲满步数终值应为 0.05");
    check(
        queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = " + WEAPON_SCALE_ID) == 2L,
        "低量纲满步数后 increase_steps 应为 2");

    // 清除冷却后反向从满步数低量纲切回高量纲 FLAT_ATK
    exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = " + WEAPON_SCALE_ID);
    Map<String, Object> chgBackHigh =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "FLAT_ATK"));
    check(asInt(chgBackHigh.get("Result")) == 0, "满步数低量纲切回高量纲 0xEF6B 应成功");
    checkNear(
        queryFloat(db, "SELECT current_value FROM p12_base_status_state WHERE instance_id = " + WEAPON_SCALE_ID),
        100.0f,
        "低量纲切回高量纲应重置为目标初值 100.0");
    check(
        queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = " + WEAPON_SCALE_ID) == 0L,
        "低量纲切回高量纲必须清零 increase_steps，避免锁死升阶");

    // 4) 切回后 0x3028 升阶必须正常成功
    Map<String, Object> incAfterReverse =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(incAfterReverse.get("Result")) == 0, "满步数反向切换后 0x3028 升阶应正常成功");
    checkNear(((Number) incAfterReverse.get("Value")).floatValue(), 150.0f, "反向切换后首次升阶应为 150.0");
  }

  private static void verifyOverrideStepResetAndCapSync(Database db, Session session) throws Exception {
    // 先把 WEAPON_OVERRIDE_ID (slot 1) 升满 2 步 (100 -> 150 -> 200)
    Map<String, Object> s1 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 1));
    Map<String, Object> s2 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 1));
    check(asInt(s1.get("Result")) == 0 && asInt(s2.get("Result")) == 0, "装备应成功升至满步数");
    Map<String, Object> capped =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 1));
    check(asInt(capped.get("Result")) != 0, "满步数时继续 0x3028 应被拒绝");

    // 使用低值覆写石 STONE_LOW_120 (value=120 < maxValue=200)
    Map<String, Object> lowOvr =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 1, 1, 10));
    check(asInt(lowOvr.get("Result")) == 0, "低值覆写石 0x3161 应成功");
    checkNear(((Number) lowOvr.get("Value")).floatValue(), 120.0f, "覆写后数值应为 120.0");
    check(
        queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = " + WEAPON_OVERRIDE_ID)
            == 0L,
        "低值覆写后 increase_steps 必须清零");

    // 低值覆写后 0x3028 升阶不再被步数上限锁死
    Map<String, Object> incAfterLowOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 1));
    check(asInt(incAfterLowOvr.get("Result")) == 0, "满步数装备低值覆写后 0x3028 应正常成功");
    checkNear(((Number) incAfterLowOvr.get("Value")).floatValue(), 170.0f, "低值覆写后升阶应为 170.0");

    // 使用满值覆写石 STONE_MAX_200 (value=200 == maxValue=200)
    Map<String, Object> maxOvr =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 1, 1, 11));
    check(asInt(maxOvr.get("Result")) == 0, "满值覆写石 0x3161 应成功");
    check(
        queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = " + WEAPON_OVERRIDE_ID)
            == 2L,
        "满值覆写后 increase_steps 应同步为 maxSteps=2");
    Map<String, Object> incAfterMaxOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 1));
    check(asInt(incAfterMaxOvr.get("Result")) != 0, "满值覆写后继续 0x3028 应被拒绝");
  }

  private static void verifySameStatusChangeRejectedWithoutSideEffects(Database db, Session session)
      throws Exception {
    // 1) 未建立 state 时，默认激活属性为 FLAT_ATK，直接切 FLAT_ATK 应被拒绝且无副作用
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long matBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9102");
    Map<String, Object> sameDefault =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 2, "FLAT_ATK"));
    check(asInt(sameDefault.get("Result")) != 0, "默认激活属性的同属性 0xEF6B 必须被拒绝");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore, "同属性拒绝不得扣金币");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9102") == matBefore, "同属性拒绝不得扣材料");
    check(
        queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + WEAPON_SAME_STAT_ID) == 0L,
        "同属性拒绝不得写入冷却或状态");

    // 2) 合法切到 CRIT_RATE 并清掉冷却后，再次请求 CRIT_RATE 应被拒绝且金币/材料/冷却均无变化
    Map<String, Object> toCrit =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 2, "CRIT_RATE"));
    check(asInt(toCrit.get("Result")) == 0, "切换至 CRIT_RATE 应成功");
    exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = " + WEAPON_SAME_STAT_ID);

    long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long matAfter = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9102");
    Map<String, Object> sameActive =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 2, "CRIT_RATE"));
    check(asInt(sameActive.get("Result")) != 0, "已激活属性的同属性 0xEF6B 必须被拒绝");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldAfter, "同属性拒绝不得扣金币");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9102") == matAfter, "同属性拒绝不得扣材料");
    check(
        queryLong(db, "SELECT block_expiration_ms FROM p12_base_status_state WHERE instance_id = " + WEAPON_SAME_STAT_ID)
            == 0L,
        "同属性拒绝不得写入冷却");
  }

  private static void verify18ByteOverrideDecodeDisambiguation(Database db, Session session) throws Exception {
    // 1) 1 字符 UTF-16LE 宽串 "S"：包长恰好 18 字节，必须走宽串模式并消耗物品 ID="S"
    byte[] oneCharWide = overrideWideBody(0, 3, "S");
    check(oneCharWide.length == 18, "1 字符宽串 0x3161 包体应恰好为 18 字节");
    Map<String, Object> wideRes =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, oneCharWide);
    check(asInt(wideRes.get("Result")) == 0, "18 字节 1 字符宽串 0x3161 应成功解析并执行");
    checkNear(((Number) wideRes.get("Value")).floatValue(), 130.0f, "1 字符宽串覆写石 S 应写入 130.0");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9112") == 1L, "应消耗 1 个物品 S");

    // 2) 边界槽位模式 (stoneTab=2, stoneSlot=0)：字节 [02 00 00 00 00 00] 恰好 18 字节且 codeUnits=2，必须走槽位模式
    byte[] tab2Slot0 = overrideSlotBody(0, 3, 2, 0);
    check(tab2Slot0.length == 18, "槽位模式 0x3161 包体应恰好为 18 字节");
    Map<String, Object> slotRes =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, tab2Slot0);
    check(asInt(slotRes.get("Result")) == 0, "边界槽位 (tab=2, slot=0) 0x3161 应按槽位模式成功执行");
    checkNear(((Number) slotRes.get("Value")).floatValue(), 140.0f, "槽位 (2,0) 覆写石应写入 140.0");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 9113") == 1L, "应消耗槽位 (2,0) 覆写石");

    // 3) 未 NUL 终止的畸形 18 字节负载 (codeUnits=2, char='S', tail=5 != 0) 必须被拒绝
    byte[] nonNulWide =
        new PacketWriter().u32(0).u16(1).u32(0).u16(3).u16(2).u16('S').u16(5).toByteArray();
    check(nonNulWide.length == 18, "畸形包体长度应为 18 字节");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> badRes =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, nonNulWide);
    check(asInt(badRes.get("Result")) != 0, "未 NUL 终止且非法 tab 的 18 字节 0x3161 必须拒绝");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore, "畸形包拒绝不得扣金币");
  }

  private static void verifyDuplicateOverrideStoneXmlThrowsIllegalState(
      Database db, Session session, Path dupRoot, Path validRoot) throws Exception {
    Path itemUpper = dupRoot.resolve("Common/Database/Item");
    Path itemLower = dupRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);
    Files.copy(
        validRoot.resolve("Common/Database/Item/BaseStatusOptionInfo.xml"),
        itemUpper.resolve("BaseStatusOptionInfo.xml"));
    Files.writeString(
        itemLower.resolve("OverrideItemBaseStatusInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_DUP"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="120"/>
            <GoldCost value="1000"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_DUP"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="199"/>
            <GoldCost value="1000"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """);

    System.setProperty("jfzr.resourceRoot", dupRoot.toString());
    try {
      // 1) 直接调用 BaseStatusXmlCatalog.loadOverrideRules 必须抛出 IllegalStateException
      Class<?> catalogClass = Class.forName("org.jfzr.feature.BaseStatusXmlCatalog");
      Method loadOverrideRules = catalogClass.getDeclaredMethod("loadOverrideRules", Database.class);
      loadOverrideRules.setAccessible(true);
      boolean threwIllegalState = false;
      try {
        loadOverrideRules.invoke(null, db);
      } catch (InvocationTargetException wrapped) {
        threwIllegalState = wrapped.getCause() instanceof IllegalStateException;
      }
      check(threwIllegalState, "重复 stoneItemId 的 XML 必须触发 IllegalStateException");

      // 2) 通过 0x3161 协议派发时必须安全 fail-closed 返回 Result!=0 且不扣金币
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
      Map<String, Object> ovrReply =
          dispatchDecode(
              db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 3, 1, 10));
      check(asInt(ovrReply.get("Result")) == 1, "存在重复 stoneItemId XML 时 0x3161 必须 fail-closed 返回 Result=1");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore, "fail-closed 拒绝不得扣金币");
    } finally {
      System.setProperty("jfzr.resourceRoot", validRoot.toString());
    }
  }

  private static void writeXmlFixtures(Path resourceRoot) throws Exception {
    Path itemUpper = resourceRoot.resolve("Common/Database/Item");
    Path itemLower = resourceRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);

    String baseXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="L149_TIER"/>
            <Statuses>
              <item><Id value="FLAT_ATK"/><ValueRange value="(100,200)"/></item>
            </Statuses>
            <IncreaseStep value="50"/>
            <MaxValue value="200"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="L149_TIER"/>
            <Statuses>
              <item><Id value="CRIT_RATE"/><ValueRange value="(0.01,0.05)"/></item>
            </Statuses>
            <IncreaseStep value="0.02"/>
            <MaxValue value="0.05"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """;
    Files.writeString(itemUpper.resolve("BaseStatusOptionInfo.xml"), baseXml);

    String overrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_LOW_120"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="120"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_MAX_200"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="200"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="S"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="130"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_SLOT_140"/>
            <StatusId value="FLAT_ATK"/>
            <ValueRange value="(100,200)"/>
            <Value value="140"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemLower.resolve("OverrideItemBaseStatusInfo.xml"), overrideXml);
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL DEFAULT 1, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, "
              + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, EquipInfo_BaseStatusId TEXT)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");

      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (7001, 200000, 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId) "
              + "VALUES (1, 'WEAPON_L149', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'L149_TIER')");

      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (" + WEAPON_SCALE_ID + ", 7001, 0, 90001, 'WEAPON_L149', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (" + WEAPON_OVERRIDE_ID + ", 7001, 1, 90002, 'WEAPON_L149', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (" + WEAPON_SAME_STAT_ID + ", 7001, 2, 90003, 'WEAPON_L149', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (" + WEAPON_WIRE_ID + ", 7001, 3, 90004, 'WEAPON_L149', 1, 1, 0, 0)");

      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9101, 7001, 0, 91001, 'MAT_UP', 20, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9102, 7001, 1, 91002, 'MAT_CHG', 10, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9110, 7001, 10, 91010, 'STONE_LOW_120', 3, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9111, 7001, 11, 91011, 'STONE_MAX_200', 3, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9112, 7001, 12, 91012, 'S', 2, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (9113, 7001, 0, 91013, 'STONE_SLOT_140', 2, 0, 2)");
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l149-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    return session;
  }

  private static byte[] increaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] overrideSlotBody(int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .u32(stoneTab)
        .u16(stoneSlot)
        .toByteArray();
  }

  private static byte[] overrideWideBody(int targetTab, int targetSlot, String stoneItemId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .bytes(RoleListBuilder.wstr(stoneItemId))
        .toByteArray();
  }

  private static byte[] changeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(tab)
        .u16(slot)
        .bytes(RoleListBuilder.wstr(statusId))
        .toByteArray();
  }

  private static Map<String, Object> dispatchDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "预期派发返回 1 个响应包，opcode=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static float queryFloat(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getFloat(1) : Float.NaN;
    }
  }

  private static int asInt(Object value) {
    return ((Number) value).intValue();
  }

  private static void checkNear(float actual, float expected, String message) {
    if (!Float.isFinite(actual) || Math.abs(actual - expected) > 0.0001f) {
      throw new AssertionError("FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
