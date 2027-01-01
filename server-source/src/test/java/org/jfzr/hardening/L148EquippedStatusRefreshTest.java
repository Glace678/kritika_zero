/* 【模块职责】验证星纹刻印/升星、宝石打孔/升孔/镶嵌与洗练骰子在修改已穿戴装备时触发 STOCK_EQUIP_STATUS_REFRESH_KEY。
 * 【上游入口与下游输出】直接调用 StarEngraveService、JewelSocketService 与 ReforgeDiceService，核对 equipped=1/0 与回滚场景的 overrides。
 * 【线程模型与不变量】每次运行独占临时 SQLite 目录并在 finally 清理规则覆盖与系统属性，不污染仓库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更三项服务的装备状态刷新标记后以 java -ea 运行本测试。
 */

package org.jfzr.hardening;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class L148EquippedStatusRefreshTest {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");

  private static int assertions;

  private L148EquippedStatusRefreshTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyStarEngraveEquipRefresh();
      verifyJewelSocketEquipRefresh();
      verifyReforgeDiceEquipRefresh();
      System.out.println(
          "{\"l148EquippedStatusRefreshAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148EquippedStatusRefreshTest failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l148-equip-refresh-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  // ==================== 1. StarEngraveService ====================

  private static void verifyStarEngraveEquipRefresh() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-equip-star-");
    // Attempt 1 fails (rate=0.0), attempt 2 succeeds (guaranteedAttempt=2).
    StarEngraveRuleCatalog.PieceRule pieceRule =
        new StarEngraveRuleCatalog.PieceRule(
            1,
            1_000L,
            List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_PIECE", 1)),
            0.0,
            0.0,
            2);
    StarEngraveRuleCatalog.LevelUpRule levelUpRule =
        new StarEngraveRuleCatalog.LevelUpRule(
            2_000L,
            List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_UP", 1)));
    StarEngraveRuleCatalog.RuleSet rules =
        new StarEngraveRuleCatalog.RuleSet(
            1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, pieceRule, levelUpRule)));
    StarEngraveRuleCatalog.setTestOverride(rules);

    try (Database db = new Database(tempDir.resolve("star.db").toString())) {
      seedStockSchema(db);
      insertCharacter(db, 101, "StarEquipHero", 50_000L);
      insertItem(db, 50001L, 101, EQUIP_TAB, -1, "Weapon_Star_Equipped", 1, 1);
      insertItem(db, 50002L, 101, EQUIP_TAB, 0, "Weapon_Star_Bag", 1, 0);
      insertItem(db, 60001L, 101, MATERIAL_TAB, 0, "MAT_STAR_PIECE", 10, 0);
      insertItem(db, 60002L, 101, MATERIAL_TAB, 1, "MAT_STAR_UP", 10, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(101, "StarEquipHero");

      Packet eqPiecePkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(50001L, 0));
      Packet eqUpPkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(50001L));

      // equipped=1: makePiece RNG miss -> Result=0, IsMakeSuccess=false, no equip refresh
      Map<String, Object> missOv = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 101, player, eqPiecePkt, missOv);
      check(Integer.valueOf(0).equals(missOv.get("Result")), "equipped makePiece miss Result=0");
      check(Boolean.FALSE.equals(missOv.get("IsMakeSuccess")), "equipped makePiece miss IsMakeSuccess=false");
      check(
          !missOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "equipped makePiece miss must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      // equipped=1: levelUp rollback (piece not active) -> Result=1, no equip refresh
      Map<String, Object> earlyUpOv = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 101, player, eqUpPkt, earlyUpOv);
      check(Integer.valueOf(1).equals(earlyUpOv.get("Result")), "equipped early levelUp Result=1");
      check(
          !earlyUpOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "equipped levelUp rollback must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      // equipped=1: makePiece guaranteed hit -> Result=0, IsMakeSuccess=true, refresh=TRUE
      Map<String, Object> hitOv = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 101, player, eqPiecePkt, hitOv);
      check(Integer.valueOf(0).equals(hitOv.get("Result")), "equipped makePiece hit Result=0");
      check(Boolean.TRUE.equals(hitOv.get("IsMakeSuccess")), "equipped makePiece hit IsMakeSuccess=true");
      check(
          Boolean.TRUE.equals(hitOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped makePiece hit sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

      // equipped=1: levelUp rollback (insufficient gold) -> Result=1, no equip refresh
      setGold(db, 101, 100L);
      Map<String, Object> poorUpOv = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 101, player, eqUpPkt, poorUpOv);
      check(Integer.valueOf(1).equals(poorUpOv.get("Result")), "equipped poor levelUp Result=1");
      check(
          !poorUpOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "equipped poor levelUp rollback must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      // equipped=1: levelUp success -> Result=0, refresh=TRUE
      setGold(db, 101, 50_000L);
      Map<String, Object> upOkOv = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 101, player, eqUpPkt, upOkOv);
      check(Integer.valueOf(0).equals(upOkOv.get("Result")), "equipped levelUp success Result=0");
      check(
          Boolean.TRUE.equals(upOkOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped levelUp success sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

      // equipped=0: makePiece miss + hit + levelUp success -> never sets equip refresh
      Packet bagPiecePkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(50002L, 0));
      Packet bagUpPkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(50002L));

      Map<String, Object> bagMissOv = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 101, player, bagPiecePkt, bagMissOv);
      check(Integer.valueOf(0).equals(bagMissOv.get("Result")), "bag makePiece miss Result=0");
      check(
          !bagMissOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag makePiece miss must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      Map<String, Object> bagHitOv = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 101, player, bagPiecePkt, bagHitOv);
      check(Integer.valueOf(0).equals(bagHitOv.get("Result")), "bag makePiece hit Result=0");
      check(Boolean.TRUE.equals(bagHitOv.get("IsMakeSuccess")), "bag makePiece hit IsMakeSuccess=true");
      check(
          !bagHitOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag makePiece hit must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      Map<String, Object> bagUpOv = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 101, player, bagUpPkt, bagUpOv);
      check(Integer.valueOf(0).equals(bagUpOv.get("Result")), "bag levelUp success Result=0");
      check(
          !bagUpOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag levelUp success must not set STOCK_EQUIP_STATUS_REFRESH_KEY");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      deleteRecursively(tempDir);
    }
  }

  // ==================== 2. JewelSocketService ====================

  private static void verifyJewelSocketEquipRefresh() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-equip-jewel-");
    JewelRuleCatalog.Rules rules =
        new JewelRuleCatalog.Rules(
            Map.of(
                JewelRuleCatalog.socketKey("Weapon_Jewel_01", 0),
                new JewelRuleCatalog.SocketRule(
                    "Weapon_Jewel_01", 0, "Shape_Circle_Lv1", "Mat_Drill_01", 1, 1_000L)),
            Map.of(
                "Shape_Circle_Lv1",
                new JewelRuleCatalog.SocketUpgradeRule(
                    "Shape_Circle_Lv1", "Shape_Circle_Lv2", "Mat_Polish_01", 1, 1_500L)),
            Map.of(
                "Jewel_Ruby_Lv2",
                new JewelRuleCatalog.JewelSpec(
                    "Jewel_Ruby_Lv2", Set.of("Shape_Circle_Lv2"), Set.of("Weapon_Jewel_01"), 300L)),
            Map.of(
                "Jewel_Ruby_Lv1",
                new JewelRuleCatalog.CombineRecipe(
                    "REC_RUBY_LV2", "Jewel_Ruby_Lv1", 2, "Mat_Catalyst_01", 1, 500L,
                    "Jewel_Ruby_Lv2", 1, JEWEL_TAB)));
    JewelRuleCatalog.setTestOverride(rules);

    try (Database db = new Database(tempDir.resolve("jewel.db").toString())) {
      seedStockSchema(db);
      insertCharacter(db, 201, "JewelEquipHero", 50_000L);
      insertItem(db, 70001L, 201, EQUIP_TAB, 0, "Weapon_Jewel_01", 1, 1);
      insertItem(db, 70002L, 201, EQUIP_TAB, 1, "Weapon_Jewel_01", 1, 0);
      insertItem(db, 70003L, 201, MATERIAL_TAB, 0, "Mat_Drill_01", 5, 0);
      insertItem(db, 70004L, 201, MATERIAL_TAB, 1, "Mat_Polish_01", 5, 0);
      insertItem(db, 70005L, 201, MATERIAL_TAB, 2, "Mat_Catalyst_01", 5, 0);
      insertItem(db, 70006L, 201, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 5, 0);
      insertItem(db, 70007L, 201, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 4, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(201, "JewelEquipHero");

      // equipped=1: makeJewelSocket success -> refresh=TRUE
      Map<String, Object> eqMakeOv = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
          eqMakeOv);
      check(Integer.valueOf(0).equals(eqMakeOv.get("Result")), "equipped makeJewelSocket Result=0");
      check(
          Boolean.TRUE.equals(eqMakeOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped makeJewelSocket sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

      // equipped=1: upgradeJewelSocket success -> refresh=TRUE
      Map<String, Object> eqUpOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelSocket(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1)),
          eqUpOv);
      check(Integer.valueOf(0).equals(eqUpOv.get("Result")), "equipped upgradeJewelSocket Result=0");
      check(
          Boolean.TRUE.equals(eqUpOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped upgradeJewelSocket sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

      // equipped=1: insertJewelItem success -> refresh=TRUE
      Map<String, Object> eqInsertOv = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
          eqInsertOv);
      check(Integer.valueOf(0).equals(eqInsertOv.get("Result")), "equipped insertJewelItem Result=0");
      check(
          Boolean.TRUE.equals(eqInsertOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped insertJewelItem sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

      // equipped=1: duplicate insertJewelItem rollback -> Result=1, no refresh
      Map<String, Object> eqDupInsertOv = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
          eqDupInsertOv);
      check(Integer.valueOf(1).equals(eqDupInsertOv.get("Result")), "equipped dup insert Result=1");
      check(
          !eqDupInsertOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "equipped dup insert rollback must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      // equipped=0: makeJewelSocket, upgradeJewelSocket, insertJewelItem -> never sets refresh
      Map<String, Object> bagMakeOv = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 0)),
          bagMakeOv);
      check(Integer.valueOf(0).equals(bagMakeOv.get("Result")), "bag makeJewelSocket Result=0");
      check(
          !bagMakeOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag makeJewelSocket must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      Map<String, Object> bagUpOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelSocket(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 1)),
          bagUpOv);
      check(Integer.valueOf(0).equals(bagUpOv.get("Result")), "bag upgradeJewelSocket Result=0");
      check(
          !bagUpOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag upgradeJewelSocket must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      Map<String, Object> bagInsertOv = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 1, 0, JEWEL_TAB, 0)),
          bagInsertOv);
      check(Integer.valueOf(0).equals(bagInsertOv.get("Result")), "bag insertJewelItem Result=0");
      check(
          !bagInsertOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "bag insertJewelItem must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

      // upgradeJewelItem (combine) -> never sets equip refresh
      Map<String, Object> combineOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelItem(
          dao, 201, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 2)),
          combineOv);
      check(Integer.valueOf(0).equals(combineOv.get("Result")), "combine jewel Result=0");
      check(
          !combineOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "combine jewel must not set STOCK_EQUIP_STATUS_REFRESH_KEY");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      deleteRecursively(tempDir);
    }
  }

  // ==================== 3. ReforgeDiceService ====================

  private static void verifyReforgeDiceEquipRefresh() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-equip-dice-");
    Path resourceDir = tempDir.resolve("Resource");
    String prevProp = System.getProperty("jfzr.resourceRoot");
    try {
      writeDiceXmlFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      try (Database db = new Database(tempDir.resolve("dice.db").toString())) {
        seedStockSchema(db);
        insertCharacter(db, 301, "DiceEquipHero", 100_000L);
        insertItem(db, 1001L, 301, EQUIP_TAB, 19, "Item_Dice_Mythic_01", 1, 1);
        insertItem(db, 1002L, 301, EQUIP_TAB, 5, "Item_Dice_Mythic_01", 1, 0);
        insertItem(db, 2001L, 301, MATERIAL_TAB, 0, "Mat_Dice_Stone", 20, 0);

        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session player = makeSession(301, "DiceEquipHero");

        // equipped=1 by instanceId -> Result=0, refresh=TRUE
        Packet eqByIdPkt =
            new Packet(
                P12InventoryTransformService.OP_REFORGE_DICE,
                new PacketWriter().u32(EQUIP_TAB).u32(19).u64(1001L).toByteArray());
        Map<String, Object> eqByIdOv = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 301, player, eqByIdPkt, eqByIdOv);
        check(Integer.valueOf(0).equals(eqByIdOv.get("Result")), "equipped dice by id Result=0");
        check(
            Boolean.TRUE.equals(eqByIdOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
            "equipped dice by id sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

        // equipped=1 by tab/slot (instanceId=0) -> Result=0, refresh=TRUE
        Packet eqBySlotPkt =
            new Packet(
                P12InventoryTransformService.OP_REFORGE_DICE,
                new PacketWriter().u32(EQUIP_TAB).u32(19).u64(0L).toByteArray());
        Map<String, Object> eqBySlotOv = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 301, player, eqBySlotPkt, eqBySlotOv);
        check(Integer.valueOf(0).equals(eqBySlotOv.get("Result")), "equipped dice by slot Result=0");
        check(
            Boolean.TRUE.equals(eqBySlotOv.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
            "equipped dice by slot sets STOCK_EQUIP_STATUS_REFRESH_KEY=TRUE");

        // equipped=0 by instanceId -> Result=0, no refresh
        Packet bagByIdPkt =
            new Packet(
                P12InventoryTransformService.OP_REFORGE_DICE,
                new PacketWriter().u32(EQUIP_TAB).u32(5).u64(1002L).toByteArray());
        Map<String, Object> bagByIdOv = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 301, player, bagByIdPkt, bagByIdOv);
        check(Integer.valueOf(0).equals(bagByIdOv.get("Result")), "bag dice by id Result=0");
        check(
            !bagByIdOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
            "bag dice by id must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

        // equipped=0 by tab/slot (instanceId=0) -> Result=0, no refresh
        Packet bagBySlotPkt =
            new Packet(
                P12InventoryTransformService.OP_REFORGE_DICE,
                new PacketWriter().u32(EQUIP_TAB).u32(5).u64(0L).toByteArray());
        Map<String, Object> bagBySlotOv = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 301, player, bagBySlotPkt, bagBySlotOv);
        check(Integer.valueOf(0).equals(bagBySlotOv.get("Result")), "bag dice by slot Result=0");
        check(
            !bagBySlotOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
            "bag dice by slot must not set STOCK_EQUIP_STATUS_REFRESH_KEY");

        // equipped=1 rollback (insufficient gold) -> Result=1, no refresh
        setGold(db, 301, 100L);
        Map<String, Object> poorOv = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 301, player, eqByIdPkt, poorOv);
        check(Integer.valueOf(1).equals(poorOv.get("Result")), "equipped dice poor gold Result=1");
        check(
            !poorOv.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
            "equipped dice rollback must not set STOCK_EQUIP_STATUS_REFRESH_KEY");
      }
    } finally {
      restoreProp("jfzr.resourceRoot", prevProp);
      deleteRecursively(tempDir);
    }
  }

  // ==================== SQLite & Fixture Helpers ====================

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "expire_time TEXT)");
    }
  }

  private static void insertCharacter(Database db, int id, String name, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(id, name, gold, dia, updated_at) "
                    + "VALUES (?, ?, ?, 0, datetime('now'))")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setLong(3, gold);
      ps.executeUpdate();
    }
  }

  private static void insertItem(
      Database db, long id, int characterId, int tab, int slotIndex,
      String itemId, int stackCount, int equipped) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory "
                    + "(id, character_id, tab, slot_index, item_id, stack_count, equipped) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setInt(2, characterId);
      ps.setInt(3, tab);
      ps.setInt(4, slotIndex);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setInt(7, equipped);
      ps.executeUpdate();
    }
  }

  private static void setGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static void writeDiceXmlFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
        </EventOptionInfoList>
        """;
    String diceInfoXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <DiceInfoList>
          <DiceInfo>
            <ItemId value="Item_Dice_Mythic_01"/>
            <MaterialItemId value="Mat_Dice_Stone"/>
            <MaterialCount value="3"/>
            <GoldCost value="5000"/>
            <OptionSlotCount value="2"/>
            <AllowLock value="true"/>
            <MaxLockCount value="1"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="50"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="50"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    Files.writeString(
        dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响测试结果
        }
      });
    }
  }
}
