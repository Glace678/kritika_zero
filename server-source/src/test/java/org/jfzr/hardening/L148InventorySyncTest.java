/* 【模块职责】验证骰子洗练、星纹强化与宝石服务的 STOCK_INVENTORY_SYNC_KEY 增量同步与回滚零推送。
 * 【上游入口与下游输出】直接调用 ReforgeDiceService、StarEngraveService 与 JewelSocketService，核对 overrides 与 SQLite 实态。
 * 【线程模型与不变量】每次运行独占临时 SQLite 目录并在 finally 清理测试覆盖与系统属性，不污染仓库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动上述三项服务的背包同步逻辑后以 java -ea 运行本测试。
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
import java.util.Set;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class L148InventorySyncTest {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");

  private static int assertions;

  private L148InventorySyncTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyReforgeDiceInventorySync();
      verifyStarEngraveInventorySync();
      verifyJewelSocketInventorySync();
      System.out.println("{\"l148InventorySyncAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148InventorySyncTest failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("l148-sync-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  @SuppressWarnings("unchecked")
  private static List<InventorySlotSync> readSyncedSlots(Map<String, Object> overrides) {
    Object raw = overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    check(raw instanceof List<?>, "STOCK_INVENTORY_SYNC_KEY must be a List");
    return (List<InventorySlotSync>) raw;
  }

  // ==================== 1. 骰子洗练 ====================

  private static void verifyReforgeDiceInventorySync() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-dice-");
    Path resourceDir = tempDir.resolve("Resource");
    String prevProp = System.getProperty("jfzr.resourceRoot");
    try {
      writeDiceXmlFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      try (Database db = new Database(tempDir.resolve("dice.db").toString())) {
        seedStockSchema(db);
        insertCharacter(db, 101, "DiceSyncHero", 50_000L);
        insertItem(db, 1001L, 101, EQUIP_TAB, 19, "Item_Dice_Mythic_01", 1, 1);
        insertItem(db, 2001L, 101, MATERIAL_TAB, 0, "Mat_Dice_Stone", 2, 0);
        insertItem(db, 2002L, 101, MATERIAL_TAB, 1, "Mat_Dice_Stone", 4, 0);

        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session player = makeSession(101, "DiceSyncHero");
        byte[] body = new PacketWriter().u32(EQUIP_TAB).u32(19).u64(1001L).toByteArray();
        Packet pkt = new Packet(P12InventoryTransformService.OP_REFORGE_DICE, body);

        // 成功跨槽扣减：槽 0 整行删除（2 -> 0），槽 1 部分扣减（4 -> 3）
        Map<String, Object> okOverrides = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 101, player, pkt, okOverrides);
        check(Integer.valueOf(0).equals(okOverrides.get("Result")), "骰子洗练成功 Result=0");
        check(Boolean.TRUE.equals(okOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
            "骰子洗练成功写入 STOCK_GOLD_SYNC_KEY");
        List<InventorySlotSync> synced = readSyncedSlots(okOverrides);
        check(synced.size() == 2, "骰子洗练跨槽扣减返回 2 个槽位同步");
        check(synced.contains(new InventorySlotSync(MATERIAL_TAB, 0, 0)), "包含整行删除的槽 0");
        check(synced.contains(new InventorySlotSync(MATERIAL_TAB, 1, 0)), "包含部分扣减的槽 1");
        check(querySlotStack(db, 101, MATERIAL_TAB, 0) == 0, "槽 0 已被删除");
        check(querySlotStack(db, 101, MATERIAL_TAB, 1) == 3, "槽 1 剩余 3");

        // 回滚场景 1：金币不足（材料足够 3 个，但金币不足 5000）
        setGold(db, 101, 100L);
        Map<String, Object> poorGold = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 101, player, pkt, poorGold);
        check(Integer.valueOf(1).equals(poorGold.get("Result")), "骰子洗练金币不足 Result=1");
        check(!poorGold.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "骰子洗练金币不足回滚不推送 STOCK_INVENTORY_SYNC_KEY");
        check(querySlotStack(db, 101, MATERIAL_TAB, 1) == 3, "金币不足回滚后材料不变");

        // 回滚场景 2：材料不足（金币恢复，材料降为 2）
        setGold(db, 101, 50_000L);
        setStack(db, 2002L, 2);
        Map<String, Object> poorMat = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(dao, 101, player, pkt, poorMat);
        check(Integer.valueOf(1).equals(poorMat.get("Result")), "骰子洗练材料不足 Result=1");
        check(!poorMat.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "骰子洗练材料不足回滚不推送 STOCK_INVENTORY_SYNC_KEY");
        check(queryGold(db, 101) == 50_000L, "材料不足回滚后金币不变");
        check(querySlotStack(db, 101, MATERIAL_TAB, 1) == 2, "材料不足回滚后材料不变");
      }
    } finally {
      restoreProp("jfzr.resourceRoot", prevProp);
      deleteRecursively(tempDir);
    }
  }

  // ==================== 2. 星纹刻印与升星 ====================

  private static void verifyStarEngraveInventorySync() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-star-");
    // 第 1 次尝试 baseSuccessRate=0.0 必败（仍扣材料），第 2 次尝试 guaranteedAttempt=2 必成
    StarEngraveRuleCatalog.PieceRule pieceRule =
        new StarEngraveRuleCatalog.PieceRule(
            1,
            1_000L,
            List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_PIECE", 3)),
            0.0,
            0.0,
            2);
    StarEngraveRuleCatalog.LevelUpRule levelUpRule =
        new StarEngraveRuleCatalog.LevelUpRule(
            2_500L,
            List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_UP", 2)));
    StarEngraveRuleCatalog.RuleSet rules =
        new StarEngraveRuleCatalog.RuleSet(
            1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, pieceRule, levelUpRule)));
    StarEngraveRuleCatalog.setTestOverride(rules);
    try (Database db = new Database(tempDir.resolve("star.db").toString())) {
      seedStockSchema(db);
      insertCharacter(db, 201, "StarSyncHero", 20_000L);
      insertItem(db, 50001L, 201, EQUIP_TAB, -1, "Weapon_Star_01", 1, 1);
      insertItem(db, 60001L, 201, MATERIAL_TAB, 0, "MAT_STAR_PIECE", 2, 0);
      insertItem(db, 60002L, 201, MATERIAL_TAB, 1, "MAT_STAR_PIECE", 5, 0);
      insertItem(db, 60003L, 201, MATERIAL_TAB, 2, "MAT_STAR_UP", 2, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(201, "StarSyncHero");
      Packet piecePkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(50001L, 0));
      Packet upPkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(50001L));

      // 场景 A：makePiece 概率失败但真实扣料（槽 0 删除 2->0，槽 1 扣减 5->4）
      Map<String, Object> missOverrides = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 201, player, piecePkt, missOverrides);
      check(Integer.valueOf(0).equals(missOverrides.get("Result")), "星纹刻印概率失败 Result=0");
      check(Boolean.FALSE.equals(missOverrides.get("IsMakeSuccess")), "星纹刻印第 1 次概率失败");
      List<InventorySlotSync> missSync = readSyncedSlots(missOverrides);
      check(missSync.size() == 2, "星纹概率失败扣料推送 2 个受影响槽位");
      check(missSync.contains(new InventorySlotSync(MATERIAL_TAB, 0, 0)), "概率失败包含删除槽 0");
      check(missSync.contains(new InventorySlotSync(MATERIAL_TAB, 1, 0)), "概率失败包含扣减槽 1");
      check(querySlotStack(db, 201, MATERIAL_TAB, 0) == 0, "概率失败后槽 0 已删除");
      check(querySlotStack(db, 201, MATERIAL_TAB, 1) == 4, "概率失败后槽 1 剩余 4");

      // 场景 B：未激活全部碎片时 levelUp 回滚，不推送 STOCK_INVENTORY_SYNC_KEY
      Map<String, Object> earlyUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 201, player, upPkt, earlyUp);
      check(Integer.valueOf(1).equals(earlyUp.get("Result")), "碎片未激活时升星拒绝 Result=1");
      check(!earlyUp.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "升星回滚不推送 STOCK_INVENTORY_SYNC_KEY");
      check(querySlotStack(db, 201, MATERIAL_TAB, 2) == 2, "升星回滚后升星材料不变");

      // 场景 C：makePiece 第 2 次保底成功（槽 1 扣减 4->1）
      Map<String, Object> hitOverrides = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 201, player, piecePkt, hitOverrides);
      check(Integer.valueOf(0).equals(hitOverrides.get("Result")), "星纹刻印第 2 次 Result=0");
      check(Boolean.TRUE.equals(hitOverrides.get("IsMakeSuccess")), "星纹刻印第 2 次保底成功");
      List<InventorySlotSync> hitSync = readSyncedSlots(hitOverrides);
      check(hitSync.equals(List.of(new InventorySlotSync(MATERIAL_TAB, 1, 0))),
          "保底成功推送槽 1 增量同步");
      check(querySlotStack(db, 201, MATERIAL_TAB, 1) == 1, "保底成功后槽 1 剩余 1");

      // 场景 D：levelUp 成功升星（槽 2 整行删除 2->0）
      Map<String, Object> upOk = new LinkedHashMap<>();
      StarEngraveService.levelUp(dao, 201, player, upPkt, upOk);
      check(Integer.valueOf(0).equals(upOk.get("Result")), "星纹升星成功 Result=0");
      List<InventorySlotSync> upSync = readSyncedSlots(upOk);
      check(upSync.equals(List.of(new InventorySlotSync(MATERIAL_TAB, 2, 0))),
          "升星成功推送整行删除的槽 2 增量同步");
      check(querySlotStack(db, 201, MATERIAL_TAB, 2) == 0, "升星成功后槽 2 已删除");

      // 场景 E：满级后再次刻印回滚，不推送 STOCK_INVENTORY_SYNC_KEY
      Map<String, Object> maxLevelReject = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, 201, player, piecePkt, maxLevelReject);
      check(Integer.valueOf(1).equals(maxLevelReject.get("Result")), "满级刻印拒绝 Result=1");
      check(!maxLevelReject.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "满级刻印回滚不推送 STOCK_INVENTORY_SYNC_KEY");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      deleteRecursively(tempDir);
    }
  }

  // ==================== 3. 宝石打孔、升孔、镶嵌与合成 ====================

  private static void verifyJewelSocketInventorySync() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l148-jewel-");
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
                    "REC_RUBY_LV2", "Jewel_Ruby_Lv1", 2, "Mat_Catalyst_01", 1, 1_200L,
                    "Jewel_Ruby_Lv2", 1, JEWEL_TAB)));
    JewelRuleCatalog.setTestOverride(rules);
    try (Database db = new Database(tempDir.resolve("jewel.db").toString())) {
      seedStockSchema(db);
      insertCharacter(db, 301, "JewelSyncHero", 20_000L);
      insertItem(db, 70001L, 301, EQUIP_TAB, 0, "Weapon_Jewel_01", 1, 1);
      insertItem(db, 70002L, 301, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0);
      insertItem(db, 70003L, 301, MATERIAL_TAB, 1, "Mat_Polish_01", 1, 0);
      insertItem(db, 70004L, 301, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0);
      insertItem(db, 70005L, 301, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 4, 0);

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session player = makeSession(301, "JewelSyncHero");

      // 3.1 打孔扣材料（部分扣减 2 -> 1）
      Map<String, Object> makeOv = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
          makeOv);
      check(Integer.valueOf(0).equals(makeOv.get("Result")), "宝石打孔成功 Result=0");
      check(readSyncedSlots(makeOv).equals(List.of(new InventorySlotSync(MATERIAL_TAB, 0, 0))),
          "打孔同步钻头材料槽");
      check(querySlotStack(db, 301, MATERIAL_TAB, 0) == 1, "打孔后钻头剩余 1");

      // 3.2 升孔扣材料（整行删除 1 -> 0）
      Map<String, Object> upSocketOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelSocket(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1)),
          upSocketOv);
      check(Integer.valueOf(0).equals(upSocketOv.get("Result")), "宝石升孔成功 Result=0");
      check(readSyncedSlots(upSocketOv).equals(List.of(new InventorySlotSync(MATERIAL_TAB, 1, 0))),
          "升孔同步抛光材料槽");
      check(querySlotStack(db, 301, MATERIAL_TAB, 1) == 0, "升孔后抛光材料行已删除");

      // 3.3 宝石合成（产出新槽位：slot 0 为空，Jewel_Ruby_Lv1 在 slot 1 剩 2，Mat_Catalyst_01 在 slot 2 剩 1）
      Map<String, Object> combineNewOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelItem(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 2)),
          combineNewOv);
      check(Integer.valueOf(0).equals(combineNewOv.get("Result")), "宝石合成新槽入包 Result=0");
      List<InventorySlotSync> combineNewSync = readSyncedSlots(combineNewOv);
      check(combineNewSync.size() == 3, "合成同步包含原料宝石+触媒+新产出宝石共 3 项");
      check(combineNewSync.contains(new InventorySlotSync(JEWEL_TAB, 1, 0)), "合成同步包含原料宝石槽");
      check(combineNewSync.contains(new InventorySlotSync(MATERIAL_TAB, 2, 0)), "合成同步包含触媒槽");
      check(combineNewSync.contains(new InventorySlotSync(JEWEL_TAB, 0, 1)),
          "合成同步包含新占用的产出宝石槽 (acquiredDelta=1)");
      check(querySlotStack(db, 301, JEWEL_TAB, 0) == 1, "新产出 Jewel_Ruby_Lv2 落入槽 0");

      // 3.4 宝石合成（产出叠加到已有槽 0，同时原料槽 1 和触媒槽 2 全部耗尽删除）
      Map<String, Object> combineStackOv = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelItem(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 2)),
          combineStackOv);
      check(Integer.valueOf(0).equals(combineStackOv.get("Result")), "宝石合成叠加已有槽 Result=0");
      List<InventorySlotSync> combineStackSync = readSyncedSlots(combineStackOv);
      check(combineStackSync.size() == 3, "叠加合成同样返回 3 项槽位同步");
      check(combineStackSync.contains(new InventorySlotSync(JEWEL_TAB, 1, 0)), "包含删除的原料槽 1");
      check(combineStackSync.contains(new InventorySlotSync(MATERIAL_TAB, 2, 0)), "包含删除的触媒槽 2");
      check(combineStackSync.contains(new InventorySlotSync(JEWEL_TAB, 0, 1)),
          "包含叠加产出的已有宝石槽 0 (acquiredDelta=1)");
      check(querySlotStack(db, 301, JEWEL_TAB, 0) == 2, "槽 0 叠加后数量为 2");
      check(querySlotStack(db, 301, JEWEL_TAB, 1) == 0, "原料槽 1 已删除");
      check(querySlotStack(db, 301, MATERIAL_TAB, 2) == 0, "触媒槽 2 已删除");

      // 3.5 宝石镶嵌（槽 0 扣减 2 -> 1）
      Map<String, Object> insertOv = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
          insertOv);
      check(Integer.valueOf(0).equals(insertOv.get("Result")), "宝石镶嵌成功 Result=0");
      check(readSyncedSlots(insertOv).equals(List.of(new InventorySlotSync(JEWEL_TAB, 0, 0))),
          "镶嵌同步宝石槽 0");
      check(querySlotStack(db, 301, JEWEL_TAB, 0) == 1, "镶嵌后槽 0 剩余 1");

      // 3.6 回滚场景：已镶嵌孔位再次镶嵌被拒绝，不推送 STOCK_INVENTORY_SYNC_KEY
      Map<String, Object> dupInsert = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
          dupInsert);
      check(Integer.valueOf(1).equals(dupInsert.get("Result")), "重复镶嵌拒绝 Result=1");
      check(!dupInsert.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "重复镶嵌回滚不推送 STOCK_INVENTORY_SYNC_KEY");
      check(querySlotStack(db, 301, JEWEL_TAB, 0) == 1, "重复镶嵌回滚后宝石数量不变");

      // 3.7 回滚场景：金币不足导致合成回滚，不推送 STOCK_INVENTORY_SYNC_KEY
      insertItem(db, 70010L, 301, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 2, 0);
      insertItem(db, 70011L, 301, MATERIAL_TAB, 2, "Mat_Catalyst_01", 1, 0);
      setGold(db, 301, 100L);
      Map<String, Object> poorCombine = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelItem(
          dao, 301, player,
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 2)),
          poorCombine);
      check(Integer.valueOf(1).equals(poorCombine.get("Result")), "合成金币不足拒绝 Result=1");
      check(!poorCombine.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "合成回滚不推送 STOCK_INVENTORY_SYNC_KEY");
      check(querySlotStack(db, 301, JEWEL_TAB, 1) == 2, "合成回滚后原料宝石未扣");
      check(querySlotStack(db, 301, MATERIAL_TAB, 2) == 1, "合成回滚后触媒未扣");
      check(querySlotStack(db, 301, JEWEL_TAB, 0) == 1, "合成回滚后目标槽位未变");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      deleteRecursively(tempDir);
    }
  }

  // ==================== SQLite & 夹具辅助 ====================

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

  private static long queryGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void setGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static void setStack(Database db, long rowId, int stackCount) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE character_inventory SET stack_count = ? WHERE id = ?")) {
      ps.setInt(1, stackCount);
      ps.setLong(2, rowId);
      ps.executeUpdate();
    }
  }

  private static int querySlotStack(Database db, int characterId, int tab, int slotIndex)
      throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slotIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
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
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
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
