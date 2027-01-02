/* 【模块职责】验证 JewelSocketService、StarEngraveService 与 ReforgeDiceService 统一拒绝限时材料并仅消耗永久材料。
 * 【上游入口与下游输出】通过独立临时 SQLite 与规则夹具直接驱动三项锻造服务，核对返回码、金币、库存与持久化状态。
 * 【线程模型与不变量】每组用例独占临时目录与数据库；finally 必清理规则覆盖、系统属性与临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更三项锻造服务的 expire_time 校验或扣料逻辑后以 java -ea 运行本测试。
 */

package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class L148TempMaterialGuardTest {
  private static final int CHAR_ID = 3001;
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static int assertions;

  private L148TempMaterialGuardTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyJewelSocketPermanentMaterialGuard();
      verifyStarEngravePermanentMaterialGuard();
      verifyReforgeDicePermanentMaterialGuard();
      System.out.println("{\"l148TempMaterialGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      StarEngraveRuleCatalog.clearTestOverride();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148TempMaterialGuardTest failed: " + label);
    }
  }

  private static void verifyJewelSocketPermanentMaterialGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-jewel-mat-");
    Path xmlDir = writeJewelXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlDir));
    try (Database db = new Database(dir.resolve("jewel.db").toString())) {
      seedStockTables(db, 20_000L);
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(1001, 3001, " + EQUIP_TAB + ", 0, 'Weapon_Test_01', 1, 0, NULL),"
              + "(2001, 3001, " + MATERIAL_TAB + ", 0, 'Mat_Drill_01', 3, 0, datetime('now', '+1 day')),"
              + "(2002, 3001, " + MATERIAL_TAB + ", 1, 'Mat_Drill_01', 2, 0, NULL),"
              + "(2003, 3001, " + MATERIAL_TAB + ", 2, 'Mat_Polish_01', 3, 0, datetime('now', '+1 day')),"
              + "(2004, 3001, " + MATERIAL_TAB + ", 3, 'Mat_Polish_01', 2, 0, '')");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      // 限时打孔石被拒绝，金币、材料与孔位均不变
      Map<String, Object> tempMake = callJewelMake(dao, session, 0, 0);
      check(Integer.valueOf(1).equals(tempMake.get("Result")), "限时打孔石应被拒绝");
      check(readGold(db, CHAR_ID) == 20_000L, "限时打孔石拒单后金币不变");
      check(readRowStack(db, 2001L) == 3, "限时打孔石拒单后材料零扣减");
      check(JewelSocketService.loadItemSocketState(dao, CHAR_ID, 1001L).isEmpty(), "限时打孔石拒单后无孔位写入");

      // 永久打孔石（expire_time IS NULL）正常打孔
      Map<String, Object> permMake = callJewelMake(dao, session, 0, 1);
      check(Integer.valueOf(0).equals(permMake.get("Result")), "永久打孔石(NULL)应正常打孔");
      check(readGold(db, CHAR_ID) == 19_000L, "永久打孔正常扣除金币");
      check(readRowStack(db, 2001L) == 3, "限时打孔石未被触碰");
      check(readRowStack(db, 2002L) == 1, "永久打孔石扣减 1");
      var opened = JewelSocketService.loadItemSocketState(dao, CHAR_ID, 1001L).orElseThrow();
      check("Shape_Circle_Lv1".equals(opened.primarySocketShapeId()), "孔位初始形状已落库");

      // 限时升孔石被拒绝，金币、材料与孔位形状不变
      Map<String, Object> tempUp = callJewelUpgrade(dao, session, 0, 2);
      check(Integer.valueOf(1).equals(tempUp.get("Result")), "限时升孔石应被拒绝");
      check(readGold(db, CHAR_ID) == 19_000L, "限时升孔石拒单后金币不变");
      check(readRowStack(db, 2003L) == 3, "限时升孔石拒单后材料零扣减");
      var unchanged = JewelSocketService.loadItemSocketState(dao, CHAR_ID, 1001L).orElseThrow();
      check("Shape_Circle_Lv1".equals(unchanged.primarySocketShapeId()), "限时升孔石拒单后孔位形状不变");

      // 永久升孔石（expire_time = ''）正常升孔
      Map<String, Object> permUp = callJewelUpgrade(dao, session, 0, 3);
      check(Integer.valueOf(0).equals(permUp.get("Result")), "永久升孔石(空串)应正常升孔");
      check(readGold(db, CHAR_ID) == 17_500L, "永久升孔正常扣除金币");
      check(readRowStack(db, 2003L) == 3, "限时升孔石未被触碰");
      check(readRowStack(db, 2004L) == 1, "永久升孔石扣减 1");
      var upgraded = JewelSocketService.loadItemSocketState(dao, CHAR_ID, 1001L).orElseThrow();
      check("Shape_Circle_Lv2".equals(upgraded.primarySocketShapeId()), "孔位升级形状已落库");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      deleteTree(dir);
    }
  }

  private static void verifyStarEngravePermanentMaterialGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-star-mat-");
    StarEngraveRuleCatalog.setTestOverride(starRuleSet());
    try (Database db = new Database(dir.resolve("star.db").toString())) {
      seedStockTables(db, 20_000L);
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(1001, 3001, " + EQUIP_TAB + ", 0, 'Weapon_Star_01', 1, 0, NULL),"
              + "(3001, 3001, " + MATERIAL_TAB + ", 0, 'Mat_Star_Piece', 5, 0, datetime('now', '+1 day')),"
              + "(3101, 3001, " + MATERIAL_TAB + ", 3, 'Mat_Star_Up', 5, 0, datetime('now', '+1 day'))");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      // 1. 仅有限时碎片材料 -> 拒绝且金币/材料零扣减
      Map<String, Object> onlyTempPiece = callStarMakePiece(dao, session, 1001L, 0);
      check(Integer.valueOf(1).equals(onlyTempPiece.get("Result")), "仅有限时星纹碎片材料应拒绝");
      check(readGold(db, CHAR_ID) == 20_000L, "限时星纹拒单后金币不变");
      check(readRowStack(db, 3001L) == 5, "限时星纹碎片材料零扣减");

      // 2. 混合堆叠：永久(1)不足需求(2)，虽含限时(5)总数足够 -> 原子回滚拒单
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(3002, 3001, " + MATERIAL_TAB + ", 1, 'Mat_Star_Piece', 1, 0, NULL)");
      Map<String, Object> mixedShort = callStarMakePiece(dao, session, 1001L, 0);
      check(Integer.valueOf(1).equals(mixedShort.get("Result")), "永久材料不足时不得混扣限时材料");
      check(readGold(db, CHAR_ID) == 20_000L, "混合堆叠回滚后金币不变");
      check(readRowStack(db, 3001L) == 5, "混合堆叠回滚后限时行不变");
      check(readRowStack(db, 3002L) == 1, "混合堆叠回滚后永久行恢复完整");

      // 3. 补足永久行(空串) -> 跳过限时行，跨槽扣减 NULL + 空串永久行并激活碎片
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(3003, 3001, " + MATERIAL_TAB + ", 2, 'Mat_Star_Piece', 1, 0, '')");
      Map<String, Object> permPiece = callStarMakePiece(dao, session, 1001L, 0);
      check(Integer.valueOf(0).equals(permPiece.get("Result")), "永久材料(NULL+空串)应正常刻印");
      check(Boolean.TRUE.equals(permPiece.get("IsMakeSuccess")), "100% 规则下碎片激活成功");
      check(readGold(db, CHAR_ID) == 19_000L, "正常刻印扣除 1000 金币");
      check(readRowStack(db, 3001L) == 5, "限时碎片行完全跳过");
      check(readRowStack(db, 3002L) == 0 && readRowStack(db, 3003L) == 0, "永久碎片行均被消耗");

      // 4. 星纹升级：仅限时 / 混合不足回滚 / 永久充足落库
      verifyStarLevelUpCases(db, dao, session);
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      deleteTree(dir);
    }
  }

  private static void verifyStarLevelUpCases(
      Database db, P12WaveStateDao dao, Session session) throws Exception {
    Map<String, Object> tempUp = callStarLevelUp(dao, session, 1001L);
    check(Integer.valueOf(1).equals(tempUp.get("Result")), "仅有限时星纹升级材料应拒绝");
    check(readGold(db, CHAR_ID) == 19_000L, "限时星纹升级拒单后金币不变");
    check(readRowStack(db, 3101L) == 5, "限时星纹升级材料零扣减");

    execSql(db,
        "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(3102, 3001, " + MATERIAL_TAB + ", 4, 'Mat_Star_Up', 2, 0, NULL)");
    Map<String, Object> mixedShortUp = callStarLevelUp(dao, session, 1001L);
    check(Integer.valueOf(1).equals(mixedShortUp.get("Result")), "升级永久材料不足(2<3)时原子回滚");
    check(readGold(db, CHAR_ID) == 19_000L, "升级混合回滚后金币不变");
    check(readRowStack(db, 3101L) == 5 && readRowStack(db, 3102L) == 2, "升级混合回滚后材料均不变");

    execSql(db,
        "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
            + "(3103, 3001, " + MATERIAL_TAB + ", 5, 'Mat_Star_Up', 2, 0, '')");
    Map<String, Object> permUp = callStarLevelUp(dao, session, 1001L);
    check(Integer.valueOf(0).equals(permUp.get("Result")), "永久升级材料充足时成功升级");
    check(readGold(db, CHAR_ID) == 17_000L, "正常升级扣除 2000 金币");
    check(readRowStack(db, 3101L) == 5, "升级跳过限时行");
    check(readRowStack(db, 3102L) == 0 && readRowStack(db, 3103L) == 1, "升级跨槽扣减永久行 3 个");
    check(StarEngraveService.loadStarEngraveData(dao, CHAR_ID, 1001L).level() == 1, "星纹等级已落库为 1");
  }

  private static void verifyReforgeDicePermanentMaterialGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l148-dice-mat-");
    Path resourceDir = dir.resolve("Resource");
    writeDiceXmlFixture(resourceDir);
    String prevProp = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    try (Database db = new Database(dir.resolve("dice.db").toString())) {
      seedStockTables(db, 20_000L);
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(1001, 3001, " + EQUIP_TAB + ", 19, 'Item_Dice_Mythic_01', 1, 1, NULL),"
              + "(4001, 3001, " + MATERIAL_TAB + ", 0, 'Mat_Dice_Stone', 10, 0, datetime('now', '+1 day'))");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID);

      // 1. 仅有限时洗练石 -> 拒绝且金币/材料/状态均不变
      Map<String, Object> onlyTemp = callReforgeDice(dao, session, 1001L);
      check(Integer.valueOf(1).equals(onlyTemp.get("Result")), "仅有限时洗练石应拒绝");
      check(readGold(db, CHAR_ID) == 20_000L, "限时洗练石拒单后金币不变");
      check(readRowStack(db, 4001L) == 10, "限时洗练石拒单后材料零扣减");
      check(loadDiceOptions(db, CHAR_ID, 1001L).isEmpty(), "限时洗练石拒单后无词条落库");

      // 2. 混合堆叠：永久(1)不足需求(3)，虽含限时(10)总数足够 -> 原子回滚拒单
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(4002, 3001, " + MATERIAL_TAB + ", 1, 'Mat_Dice_Stone', 1, 0, NULL)");
      Map<String, Object> mixedShort = callReforgeDice(dao, session, 1001L);
      check(Integer.valueOf(1).equals(mixedShort.get("Result")), "永久洗练石不足时不得混扣限时行");
      check(readGold(db, CHAR_ID) == 20_000L, "洗练混合回滚后金币完整恢复");
      check(readRowStack(db, 4001L) == 10 && readRowStack(db, 4002L) == 1, "洗练混合回滚后材料均不变");
      check(loadDiceOptions(db, CHAR_ID, 1001L).isEmpty(), "洗练混合回滚后无词条落库");

      // 3. 补足永久洗练石(空串) -> 跳过限时行，跨槽扣减 NULL + 空串永久行并落库
      execSql(db,
          "INSERT INTO character_inventory (id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
              + "(4003, 3001, " + MATERIAL_TAB + ", 2, 'Mat_Dice_Stone', 3, 0, '')");
      Map<String, Object> permOk = callReforgeDice(dao, session, 1001L);
      check(Integer.valueOf(0).equals(permOk.get("Result")), "永久洗练石(NULL+空串)应正常洗练");
      check(readGold(db, CHAR_ID) == 15_000L, "正常洗练扣除 5000 金币");
      check(readRowStack(db, 4001L) == 10, "洗练跳过限时行");
      check(readRowStack(db, 4002L) == 0 && readRowStack(db, 4003L) == 1, "洗练跨槽扣减永久行 3 个");
      check(loadDiceOptions(db, CHAR_ID, 1001L).size() == 2, "洗练词条已持久化落库");
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevProp);
      }
      deleteTree(dir);
    }
  }

  private static Map<String, Object> callJewelMake(
      P12WaveStateDao dao, Session session, int socketIndex, int matSlot) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt = new Packet(
        P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, socketIndex, MATERIAL_TAB, matSlot));
    JewelSocketService.makeJewelSocket(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Map<String, Object> callJewelUpgrade(
      P12WaveStateDao dao, Session session, int socketIndex, int matSlot) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt = new Packet(
        P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, socketIndex, MATERIAL_TAB, matSlot));
    JewelSocketService.upgradeJewelSocket(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Map<String, Object> callStarMakePiece(
      P12WaveStateDao dao, Session session, long itemRowId, int pieceSlot) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt = new Packet(
        P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
        StarEngraveService.encodeMakePieceRequest(itemRowId, pieceSlot));
    StarEngraveService.makePiece(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Map<String, Object> callStarLevelUp(
      P12WaveStateDao dao, Session session, long itemRowId) {
    Map<String, Object> out = new LinkedHashMap<>();
    Packet pkt = new Packet(
        P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
        StarEngraveService.encodeLevelUpRequest(itemRowId));
    StarEngraveService.levelUp(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static Map<String, Object> callReforgeDice(
      P12WaveStateDao dao, Session session, long instanceId) {
    Map<String, Object> out = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u32(EQUIP_TAB).u32(19).u64(instanceId).toByteArray();
    Packet pkt = new Packet(P12InventoryTransformService.OP_REFORGE_DICE, body);
    ReforgeDiceService.handleReforgeDice(dao, CHAR_ID, session, pkt, out);
    return out;
  }

  private static StarEngraveRuleCatalog.RuleSet starRuleSet() {
    StarEngraveRuleCatalog.PieceRule piece = new StarEngraveRuleCatalog.PieceRule(
        1, 1000L, List.of(new StarEngraveRuleCatalog.MaterialCost("Mat_Star_Piece", 2)),
        1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule levelUp = new StarEngraveRuleCatalog.LevelUpRule(
        2000L, List.of(new StarEngraveRuleCatalog.MaterialCost("Mat_Star_Up", 3)));
    StarEngraveRuleCatalog.LevelRule level0 = new StarEngraveRuleCatalog.LevelRule(0, piece, levelUp);
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, level0));
  }

  private static Path writeJewelXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        """
        <EquipmentJewelSocketInfo>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketUpgradeRule FromShapeId="Shape_Circle_Lv1" ToShapeId="Shape_Circle_Lv2"
                             MaterialItemId="Mat_Polish_01" MaterialCount="1" GoldCost="1500"/>
        </EquipmentJewelSocketInfo>
        """,
        StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("JewelInfo.xml"), "<JewelInfo/>", StandardCharsets.UTF_8);
    Files.writeString(
        itemDir.resolve("EnchantJewelCombineInfo.xml"),
        "<EnchantJewelCombineInfo/>",
        StandardCharsets.UTF_8);
    return dbDir;
  }

  private static void writeDiceXmlFixture(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        dbDir.resolve("EventOptionInfoList.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
        </EventOptionInfoList>
        """,
        StandardCharsets.UTF_8);
    Files.writeString(
        itemDir.resolve("DiceInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Mythic_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="3"/>
            <GoldCost value="5000"/>
            <OptionSlotCount value="2"/>
            <AllowLock value="false"/>
            <MaxLockCount value="0"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """,
        StandardCharsets.UTF_8);
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("l148-temp-mat-" + characterId, null, null);
    session.characterId(characterId);
    session.account("L148TempMatTester");
    return session;
  }

  private static void seedStockTables(Database db, long gold) throws Exception {
    execSql(db,
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
            + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
    execSql(db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
            + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
    execSql(db,
        "INSERT INTO game_character (id, gold, dia, updated_at) VALUES ("
            + CHAR_ID + ", " + gold + ", 0, datetime('now'))");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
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

  private static int readRowStack(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static Map<Integer, String> loadDiceOptions(Database db, int characterId, long instanceId)
      throws Exception {
    try (Connection conn = db.open()) {
      return ReforgeDiceService.loadDiceEventOptions(conn, characterId, instanceId);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
