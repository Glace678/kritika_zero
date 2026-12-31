// 【模块职责】验证 L065 限时宝石禁洗白守卫单测、Probe 2 实弹复现与四类准入矩阵回归。
// 【上游入口与下游输出】通过 P12WaveRouter 驱动 0x0459/0x8CA4/0xF1D8/0xCC18，并核验 L065_TimedJewelGuard 拦截与零副作用。
// 【线程模型与不变量】每组用例使用独立临时 SQLite 库与 XML 规则夹具；结束后清理系统属性、批引擎与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅验证守卫与基线行为，不改动存量业务文件；以 java -ea 运行本类即可。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L065_TimedJewelGuard;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class JewelImprintCraftFuzzTest_PR1163 {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static final String FUTURE_EXPIRE = "2099-12-31T23:59:59Z";
  private static final String PAST_EXPIRE = "2020-01-01T00:00:00Z";
  private static int assertions;

  private JewelImprintCraftFuzzTest_PR1163() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyGuardUnitAndFuzzMatrix();
      verifyProbe2LiveLaunderingAndGuardBlock();
      verifyExpiredJewelRejectedEndToEnd();
      verifyPermanentJewelAllowedAndSameUidReplayBlocked();
      System.out.println("PASS JewelImprintCraftFuzzTest assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      P12WaveRouter.shutdownAllBatchEngines();
    }
  }

  private static void verifyGuardUnitAndFuzzMatrix() {
    String[] permanentInputs = {null, "", "   ", "\t\n"};
    for (String perm : permanentInputs) {
      check(!L065_TimedJewelGuard.isTimedAsset(perm), "永久 expire_time 不应被识别为限时资产");
      L065_TimedJewelGuard.requirePermanentJewel(perm);
      L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(perm, perm);
    }
    L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(null);
    L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(null, null);
    L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(null, null, (String[]) null);

    String[] timedFuzzInputs = {
      FUTURE_EXPIRE,
      PAST_EXPIRE,
      "2099-06-15 12:30:00",
      "2030-01-01T00:00:00+08:00",
      "1970-01-01T00:00:01Z",
      "not-a-timestamp",
      " 2099-01-01T00:00:00Z "
    };
    for (String timed : timedFuzzInputs) {
      check(L065_TimedJewelGuard.isTimedAsset(timed), "非空 expire_time 必须识别为限时资产: " + timed);
      assertRejects(() -> L065_TimedJewelGuard.requirePermanentJewel(timed), "单参数拒绝限时: " + timed);
      assertRejects(
          () -> L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(timed, null),
          "合成主宝石限时被拒: " + timed);
      assertRejects(
          () -> L065_TimedJewelGuard.assertCombineAndInsertInputsPermanent(null, timed),
          "合成材料限时被拒: " + timed);
    }
  }

  private static void verifyProbe2LiveLaunderingAndGuardBlock() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-probe2-");
    try (Database db = openFixtureDb(dir, "probe2.db")) {
      seedProbe2Characters(db);
      Session guardedHero = makeSession(1001, "GuardedHero");
      Session liveProbeHero = makeSession(1002, "ProbeHero");

      // 1. 守卫路径：未过期限时宝石进入 0xCC18（作为主宝石或材料）与 0xF1D8 100% 被拒且零副作用
      Map<String, Object> blockedCombine = guardedCombine(db, guardedHero, JEWEL_TAB, 0, MATERIAL_TAB, 1);
      check(intVal(blockedCombine, "Result") == 1, "守卫拒绝未过期限时宝石 0xCC18 合成");
      check(longVal(blockedCombine, "StackCount") == 0L, "守卫拒绝 0xCC18 返回 StackCount=0");

      Map<String, Object> blockedMatCombine = guardedCombine(db, guardedHero, JEWEL_TAB, 1, MATERIAL_TAB, 2);
      check(intVal(blockedMatCombine, "Result") == 1, "守卫拒绝未过期限时材料参与 0xCC18 合成");

      Map<String, Object> blockedInsert = guardedInsert(db, guardedHero, EQUIP_TAB, 0, 0, JEWEL_TAB, 2);
      check(intVal(blockedInsert, "Result") == 1, "守卫拒绝未过期限时宝石 0xF1D8 镶嵌");
      check(queryGold(db, 1001) == 20_000L, "守卫拒绝后金币零扣减");
      check(queryStack(db, 1001, "Jewel_Ruby_Lv1") == 4, "守卫拒绝后 Lv1 宝石零扣减");
      check(queryStack(db, 1001, "Jewel_Ruby_Lv2") == 1, "守卫拒绝后 Lv2 限时宝石零扣减");
      check(countPermanentRows(db, 1001, "Jewel_Ruby_Lv2") == 0, "守卫拒绝后未产出永久高阶宝石");
      long guardedEquipId = findItemRowId(db, 1001, EQUIP_TAB, 0);
      check(readPrimaryJewel(db, 1001, guardedEquipId).isEmpty(), "守卫拒绝后装备孔位保持空置");

      // 2. 基线未接线实弹复现（Probe 2）：确认未接线前限时宝石会被洗白为永久产出与永久孔位
      Map<String, Object> liveCombine = dispatchReply(db, liveProbeHero,
          P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 1));
      check(intVal(liveCombine, "Result") == 0, "Probe 2 复现：未接线 0xCC18 放行未过期限时宝石");
      check(countPermanentRows(db, 1002, "Jewel_Ruby_Lv2") == 1,
          "Probe 2 复现：限时输入洗白产出 expire_time=NULL 永久 Jewel_Ruby_Lv2");

      Map<String, Object> liveInsert = dispatchReply(db, liveProbeHero,
          P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 2));
      check(intVal(liveInsert, "Result") == 0, "Probe 2 复现：未接线 0xF1D8 放行未过期限时宝石");
      long probeEquipId = findItemRowId(db, 1002, EQUIP_TAB, 0);
      check("Jewel_Ruby_Lv2".equals(readPrimaryJewel(db, 1002, probeEquipId)),
          "Probe 2 复现：限时宝石永久写入无 expire_time 列的 p12_item_jewel_sockets");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyExpiredJewelRejectedEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-expired-");
    try (Database db = openFixtureDb(dir, "expired.db")) {
      insertCharacter(db, 2001, "ExpiredHero", 15_000L);
      long equipId = insertItem(db, 2001, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 2001, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, null);
      insertItem(db, 2001, MATERIAL_TAB, 1, "Mat_Catalyst_01", 2, 0, null);
      insertItem(db, 2001, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, PAST_EXPIRE);
      insertItem(db, 2001, JEWEL_TAB, 1, "Jewel_Ruby_Compat", 1, 0, PAST_EXPIRE);

      Session hero = makeSession(2001, "ExpiredHero");
      openSocket(db, hero, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      long goldAfterOpen = queryGold(db, 2001);

      check(intVal(guardedCombine(db, hero, JEWEL_TAB, 0, MATERIAL_TAB, 1), "Result") == 1,
          "守卫拒绝已过期宝石 0xCC18");
      check(intVal(guardedInsert(db, hero, EQUIP_TAB, 0, 0, JEWEL_TAB, 1), "Result") == 1,
          "守卫拒绝已过期宝石 0xF1D8");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 1)), "Result") == 1,
          "基线服务拒绝已过期宝石 0xCC18");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 1)), "Result") == 1,
          "基线服务拒绝已过期宝石 0xF1D8");

      check(queryGold(db, 2001) == goldAfterOpen, "已过期宝石被拒后金币零变更");
      check(readPrimaryJewel(db, 2001, equipId).isEmpty(), "已过期宝石被拒后孔位为空");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyPermanentJewelAllowedAndSameUidReplayBlocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-perm-replay-");
    try (Database db = openFixtureDb(dir, "perm.db")) {
      insertCharacter(db, 3001, "PermHero", 20_000L);
      long equipId = insertItem(db, 3001, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1, null);
      insertItem(db, 3001, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0, null);
      insertItem(db, 3001, MATERIAL_TAB, 1, "Mat_Polish_01", 1, 0, null);
      insertItem(db, 3001, MATERIAL_TAB, 2, "Mat_Catalyst_01", 1, 0, null);
      insertItem(db, 3001, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, null);
      insertItem(db, 3001, JEWEL_TAB, 1, "Jewel_Ruby_Dual", 1, 0, null);

      Session hero = makeSession(3001, "PermHero");
      openSocket(db, hero, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      openSocket(db, hero, EQUIP_TAB, 0, 1, MATERIAL_TAB, 0);
      Map<String, Object> upg = dispatchReply(db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1));
      check(intVal(upg, "Result") == 0, "永久装备 0 号孔位升级成功");

      // 永久宝石合成通过守卫并产出永久高阶宝石
      Map<String, Object> combine = guardedCombine(db, hero, JEWEL_TAB, 0, MATERIAL_TAB, 2);
      check(intVal(combine, "Result") == 0 && "Jewel_Ruby_Lv2".equals(combine.get("OutputJewelId")),
          "永久宝石通过守卫并成功完成 0xCC18 合成");
      check(countPermanentRows(db, 3001, "Jewel_Ruby_Lv2") == 1, "永久合成产出 1 条永久 Jewel_Ruby_Lv2");

      // 阴性对照：单堆叠永久宝石 UID 连续镶嵌 0 号孔与 1 号孔
      Map<String, Object> firstInsert = guardedInsert(db, hero, EQUIP_TAB, 0, 0, JEWEL_TAB, 1);
      check(intVal(firstInsert, "Result") == 0, "永久单堆叠宝石首次镶嵌 0 号孔成功");
      long goldAfterFirstInsert = queryGold(db, 3001);
      check(queryStack(db, 3001, "Jewel_Ruby_Dual") == 0, "首次镶嵌后单宝石 UID 行已被原子删除");

      Map<String, Object> replayInsert = guardedInsert(db, hero, EQUIP_TAB, 0, 1, JEWEL_TAB, 1);
      check(intVal(replayInsert, "Result") == 1, "同一宝石 UID 重放镶嵌 1 号孔被严格拒绝");
      check(queryGold(db, 3001) == goldAfterFirstInsert, "重放被拒后金币未重复扣减");

      P12WaveRouter.flushBatchEngine(db);
      JewelSocketService.ItemSocketState st =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 3001, equipId).orElseThrow();
      check("Jewel_Ruby_Dual".equals(st.primaryJewelId()) && st.secondaryJewelId().isEmpty(),
          "0 号孔保留首次镶嵌宝石且 1 号孔保持空置");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void seedProbe2Characters(Database db) throws Exception {
    for (int charId : new int[] {1001, 1002}) {
      insertCharacter(db, charId, "Hero" + charId, 20_000L);
      insertItem(db, charId, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, charId, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, null);
      insertItem(db, charId, MATERIAL_TAB, 1, "Mat_Catalyst_01", 2, 0, null);
      insertItem(db, charId, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0, FUTURE_EXPIRE);
      insertItem(db, charId, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, FUTURE_EXPIRE);
      insertItem(db, charId, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 2, 0, null);
      insertItem(db, charId, JEWEL_TAB, 2, "Jewel_Ruby_Lv2", 1, 0, FUTURE_EXPIRE);
      Session session = makeSession(charId, "Hero" + charId);
      openSocket(db, session, EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      insertItem(db, charId, MATERIAL_TAB, 3, "Mat_Polish_01", 1, 0, null);
      Map<String, Object> upg = dispatchReply(db, session, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 3));
      check(intVal(upg, "Result") == 0, "预置孔位升级成功 charId=" + charId);
      resetGold(db, charId, 20_000L);
    }
  }

  private static Map<String, Object> guardedCombine(
      Database db, Session session, int jewelTab, int jewelSlot, int matTab, int matSlot)
      throws Exception {
    try (Connection conn = db.open()) {
      L065_TimedJewelGuard.assertSlotPermanent(conn, session.characterId(), jewelTab, jewelSlot, "jewel");
      if (matTab >= 0 && matSlot >= 0) {
        L065_TimedJewelGuard.assertSlotPermanent(conn, session.characterId(), matTab, matSlot, "material");
      }
    } catch (BusinessRejectionException rejected) {
      Map<String, Object> reply = new LinkedHashMap<>();
      reply.put("Result", 1);
      reply.put("OutputJewelId", "");
      reply.put("StackCount", 0L);
      return reply;
    }
    return dispatchReply(db, session, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
        JewelSocketService.encodeCombineRequest(jewelTab, jewelSlot, matTab, matSlot));
  }

  private static Map<String, Object> guardedInsert(
      Database db, Session session, int equipTab, int equipSlot, int socketIdx, int jewelTab, int jewelSlot)
      throws Exception {
    try (Connection conn = db.open()) {
      L065_TimedJewelGuard.assertSlotPermanent(conn, session.characterId(), jewelTab, jewelSlot, "jewel");
    } catch (BusinessRejectionException rejected) {
      Map<String, Object> reply = new LinkedHashMap<>();
      reply.put("Result", 1);
      return reply;
    }
    return dispatchReply(db, session, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
        JewelSocketService.encodeInsertRequest(equipTab, equipSlot, socketIdx, jewelTab, jewelSlot));
  }

  private static void openSocket(
      Database db, Session session, int equipTab, int equipSlot, int socketIdx, int matTab, int matSlot) {
    Map<String, Object> reply = dispatchReply(db, session, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(equipTab, equipSlot, socketIdx, matTab, matSlot));
    check(intVal(reply, "Result") == 0, "开孔前置步骤成功 socketIndex=" + socketIdx);
  }

  private static Database openFixtureDb(Path dir, String fileName) throws Exception {
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    Database db = new Database(dir.resolve(fileName).toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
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
    return db;
  }

  private static Path writeXmlFixture(Path baseDir) throws Exception {
    Path itemDir = baseDir.resolve("Database/Item");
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
          <Jewel JewelId="Jewel_Ruby_Dual" CompatibleShapes="Shape_Circle_Lv2,Shape_Square_Lv1"
                 CompatibleEquipIds="Weapon_Test_01" InsertGoldCost="250"/>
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
    return baseDir.resolve("Database");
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

  private static void resetGold(Database db, int charId, long gold) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static long insertItem(
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped, String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + slot + 1);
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

  private static Map<String, Object> dispatchReply(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "派发应产出 1 条回包 opcode=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("l065-fuzz-" + charId, null, null);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static long queryGold(Database db, int charId) throws Exception {
    return queryScalar(db, "SELECT gold FROM game_character WHERE id = ?", -1L, charId);
  }

  private static int queryStack(Database db, int charId, String itemId) throws Exception {
    return (int) queryScalar(
        db,
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?",
        0L,
        charId,
        itemId);
  }

  private static int countPermanentRows(Database db, int charId, String itemId) throws Exception {
    return (int) queryScalar(
        db,
        "SELECT COUNT(*) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND COALESCE(expire_time, '') = ''",
        0L,
        charId,
        itemId);
  }

  private static long findItemRowId(Database db, int charId, int tab, int slot) throws Exception {
    return queryScalar(
        db,
        "SELECT id FROM character_inventory WHERE character_id = ? AND tab = ? AND slot_index = ?",
        0L,
        charId,
        tab,
        slot);
  }

  private static long queryScalar(Database db, String sql, long fallback, Object... params)
      throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : fallback;
      }
    }
  }

  private static String readPrimaryJewel(Database db, int charId, long equipRowId) {
    P12WaveRouter.flushBatchEngine(db);
    Optional<JewelSocketService.ItemSocketState> state =
        JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), charId, equipRowId);
    return state.map(JewelSocketService.ItemSocketState::primaryJewelId).orElse("");
  }

  private static void assertRejects(Runnable action, String label) {
    boolean rejected = false;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, label);
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number n ? n.intValue() : -1;
  }

  private static long longVal(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number n ? n.longValue() : -1L;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("JewelImprintCraftFuzzTest 失败: " + label);
    }
  }

  private static void cleanupDir(Path dir) {
    P12WaveRouter.shutdownAllBatchEngines();
    JewelRuleCatalog.clearTestOverride();
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          System.err.println("cleanup skip: " + path);
        }
      });
    } catch (Exception ignored) {
      System.err.println("cleanup walk skip: " + dir);
    }
  }
}
