/* 【模块职责】验证宝石、星刻、骰子与刻印四类写事务在 p12_trade_escrow 托管期间全部拒绝，释放后正常放行。
 * 【上游入口与下游输出】直接驱动 JewelSocketService、StarEngraveService、ReforgeDiceService 与 Phase8GameplayRouter，核验 SQLite 实态。
 * 【线程模型与不变量】每个用例使用独立临时目录与 SQLite 库，在 finally 中清理夹具与系统属性，绝不污染仓库。
 * 【修改后的验证入口】编译 server-source 后以 java -ea org.jfzr.feature.P12TradeEscrowProgressionGuardRegression 执行。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class P12TradeEscrowProgressionGuardRegression {
  private static final int CHAR_INITIATOR = 1001;
  private static final int CHAR_PARTNER = 1002;
  private static final int CHAR_UNRELATED = 1003;
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");

  private static int assertions;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private P12TradeEscrowProgressionGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-p12-escrow-guard-");
    String prevDiceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      verifyJewelSocketEscrowGuard(tempDir.resolve("jewel.db"));
      verifyStarEngraveEscrowGuard(tempDir.resolve("star.db"));
      verifyReforgeDiceEscrowGuard(tempDir.resolve("dice.db"), tempDir.resolve("dice-res"));
      verifyImprintingEscrowGuard(tempDir.resolve("imprint.db"));
      System.out.println(
          "{\"p12TradeEscrowGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      if (prevDiceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevDiceRoot);
      }
      deleteRecursively(tempDir);
    }
  }

  private static void verifyJewelSocketEscrowGuard(Path dbPath) throws Exception {
    JewelRuleCatalog.setTestOverride(sampleJewelRules());
    try (Database db = new Database(dbPath.toString())) {
      seedCommonStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedJewelItems(db, CHAR_INITIATOR);
      seedJewelItems(db, CHAR_PARTNER);
      seedJewelItems(db, CHAR_UNRELATED);

      Session initiator = makeSession(CHAR_INITIATOR, "InitA");
      Session partner = makeSession(CHAR_PARTNER, "PartB");
      Session unrelated = makeSession(CHAR_UNRELATED, "FreeC");

      upsertEscrow(db, "T-JEWEL-1", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      assertAllJewelOpsRejected(dao, db, initiator, CHAR_INITIATOR, "LOCKED 发起方");
      assertAllJewelOpsRejected(dao, db, partner, CHAR_PARTNER, "LOCKED 接收方");

      // 无关角色在他人 LOCKED 期间不受误拦截。
      Map<String, Object> freeRes = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(
          dao, CHAR_UNRELATED, unrelated,
          new Packet(0x0459, JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
          freeRes);
      check(Integer.valueOf(0).equals(freeRes.get("Result")), "无关角色宝石打孔不应受他人托管锁阻塞");

      // 交易 CANCELLED 释放托管后，打孔 -> 升孔 -> 镶嵌 -> 合成全部恢复正常。
      updateEscrowState(db, "T-JEWEL-1", "CANCELLED");
      assertFullJewelLifecycleAllowed(dao, db, initiator, CHAR_INITIATOR, "CANCELLED 释放后");

      // 再次进入 OPEN 状态验证阻断，随后 COMPLETED 放行接收方。
      upsertEscrow(db, "T-JEWEL-2", CHAR_INITIATOR, CHAR_PARTNER, "OPEN");
      assertAllJewelOpsRejected(dao, db, partner, CHAR_PARTNER, "OPEN 接收方");
      updateEscrowState(db, "T-JEWEL-2", "COMPLETED");
      assertFullJewelLifecycleAllowed(dao, db, partner, CHAR_PARTNER, "COMPLETED 释放后");
    } finally {
      JewelRuleCatalog.clearTestOverride();
    }
  }

  private static void assertAllJewelOpsRejected(
      P12WaveStateDao dao, Database db, Session session, int charId, String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
    int drillBefore = queryStack(db, charId, "Mat_Drill");
    int jewelBefore = queryStack(db, charId, "Jewel_Lv1");

    Map<String, Object> rMake = new LinkedHashMap<>();
    JewelSocketService.makeJewelSocket(
        dao, charId, session,
        new Packet(0x0459, JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
        rMake);
    check(Integer.valueOf(1).equals(rMake.get("Result")), label + " 打孔必须拒绝");

    Map<String, Object> rUpgrade = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelSocket(
        dao, charId, session,
        new Packet(0x8CA4, JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
        rUpgrade);
    check(Integer.valueOf(1).equals(rUpgrade.get("Result")), label + " 升孔必须拒绝");

    Map<String, Object> rInsert = new LinkedHashMap<>();
    JewelSocketService.insertJewelItem(
        dao, charId, session,
        new Packet(0xF1D8, JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
        rInsert);
    check(Integer.valueOf(1).equals(rInsert.get("Result")), label + " 镶嵌必须拒绝");

    Map<String, Object> rCombine = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelItem(
        dao, charId, session,
        new Packet(0xCC18, JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0)),
        rCombine);
    check(Integer.valueOf(1).equals(rCombine.get("Result")), label + " 合成必须拒绝");
    check("".equals(rCombine.get("OutputJewelId")), label + " 合成拒绝应返回空 OutputJewelId");

    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId) == goldBefore,
        label + " 拒绝后金币零变更");
    check(queryStack(db, charId, "Mat_Drill") == drillBefore, label + " 拒绝后打孔材料零变更");
    check(queryStack(db, charId, "Jewel_Lv1") == jewelBefore, label + " 拒绝后宝石数量零变更");
  }

  private static void assertFullJewelLifecycleAllowed(
      P12WaveStateDao dao, Database db, Session session, int charId, String label)
      throws Exception {
    Map<String, Object> rMake = new LinkedHashMap<>();
    JewelSocketService.makeJewelSocket(
        dao, charId, session,
        new Packet(0x0459, JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
        rMake);
    check(Integer.valueOf(0).equals(rMake.get("Result")), label + " 打孔应放行");

    Map<String, Object> rUpgrade = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelSocket(
        dao, charId, session,
        new Packet(0x8CA4, JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)),
        rUpgrade);
    check(Integer.valueOf(0).equals(rUpgrade.get("Result")), label + " 升孔应放行");

    Map<String, Object> rInsert = new LinkedHashMap<>();
    JewelSocketService.insertJewelItem(
        dao, charId, session,
        new Packet(0xF1D8, JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)),
        rInsert);
    check(Integer.valueOf(0).equals(rInsert.get("Result")), label + " 镶嵌应放行");

    Map<String, Object> rCombine = new LinkedHashMap<>();
    JewelSocketService.upgradeJewelItem(
        dao, charId, session,
        new Packet(0xCC18, JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0)),
        rCombine);
    check(Integer.valueOf(0).equals(rCombine.get("Result")), label + " 合成应放行");
    check("Jewel_Lv2".equals(rCombine.get("OutputJewelId")), label + " 合成应产出 Jewel_Lv2");
    check(queryStack(db, charId, "Jewel_Lv2") == 1, label + " 合成后背包应存在 Jewel_Lv2");
  }

  private static void verifyStarEngraveEscrowGuard(Path dbPath) throws Exception {
    StarEngraveRuleCatalog.setTestOverride(sampleStarRules());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbPath.toString())) {
      seedCommonStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long gearA = insertInvRow(db, CHAR_INITIATOR, EQUIP_TAB, 0, "Star_Weapon_A", 1, 1);
      insertInvRow(db, CHAR_INITIATOR, MATERIAL_TAB, 0, "Mat_Star_Piece", 5, 0);
      insertInvRow(db, CHAR_INITIATOR, MATERIAL_TAB, 1, "Mat_Star_Up", 5, 0);
      long gearB = insertInvRow(db, CHAR_PARTNER, EQUIP_TAB, 0, "Star_Weapon_B", 1, 1);
      insertInvRow(db, CHAR_PARTNER, MATERIAL_TAB, 0, "Mat_Star_Piece", 5, 0);
      insertInvRow(db, CHAR_PARTNER, MATERIAL_TAB, 1, "Mat_Star_Up", 5, 0);

      Session initiator = makeSession(CHAR_INITIATOR, "InitA");
      Session partner = makeSession(CHAR_PARTNER, "PartB");

      upsertEscrow(db, "T-STAR-1", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      assertStarMakePieceBlocked(dao, db, initiator, CHAR_INITIATOR, gearA, "LOCKED 发起方");
      assertStarMakePieceBlocked(dao, db, partner, CHAR_PARTNER, gearB, "LOCKED 接收方");

      // CANCELLED 释放后，完成碎片刻印，再锁仓验证 levelUp 拦截，最后 COMPLETED 放行升级。
      updateEscrowState(db, "T-STAR-1", "CANCELLED");
      Map<String, Object> mk = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_INITIATOR, initiator,
          new Packet(0x1BF1, StarEngraveService.encodeMakePieceRequest(gearA, 0)), mk);
      check(Integer.valueOf(0).equals(mk.get("Result")), "CANCELLED 后星刻碎片制作应放行");
      check(Boolean.TRUE.equals(mk.get("IsMakeSuccess")), "CANCELLED 后星刻碎片制作应成功");

      upsertEscrow(db, "T-STAR-2", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      long goldBeforeUp = queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_INITIATOR);
      int upMatBefore = queryStack(db, CHAR_INITIATOR, "Mat_Star_Up");
      Map<String, Object> blockedUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_INITIATOR, initiator,
          new Packet(0xD7DA, StarEngraveService.encodeLevelUpRequest(gearA)), blockedUp);
      check(Integer.valueOf(1).equals(blockedUp.get("Result")), "LOCKED 期间星刻升级必须返回 Result=1");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_INITIATOR) == goldBeforeUp,
          "星刻升级拒绝后金币零变更");
      check(queryStack(db, CHAR_INITIATOR, "Mat_Star_Up") == upMatBefore, "星刻升级拒绝后材料零变更");

      updateEscrowState(db, "T-STAR-2", "COMPLETED");
      Map<String, Object> okUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_INITIATOR, initiator,
          new Packet(0xD7DA, StarEngraveService.encodeLevelUpRequest(gearA)), okUp);
      check(Integer.valueOf(0).equals(okUp.get("Result")), "COMPLETED 后星刻升级应放行");
      check(StarEngraveService.loadStarEngraveData(dao, CHAR_INITIATOR, gearA).level() == 1,
          "星刻升级成功后 level 应为 1");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
    }
  }

  private static void assertStarMakePieceBlocked(
      P12WaveStateDao dao, Database db, Session session, int charId, long gearId, String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
    int matBefore = queryStack(db, charId, "Mat_Star_Piece");
    Map<String, Object> res = new LinkedHashMap<>();
    StarEngraveService.makePiece(
        dao, charId, session,
        new Packet(0x1BF1, StarEngraveService.encodeMakePieceRequest(gearId, 0)), res);
    check(Integer.valueOf(1).equals(res.get("Result")), label + " 星刻制作必须返回 Result=1");
    check(Boolean.FALSE.equals(res.get("IsMakeSuccess")), label + " 星刻制作拒绝时 IsMakeSuccess=false");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId) == goldBefore,
        label + " 星刻制作拒绝后金币零变更");
    check(queryStack(db, charId, "Mat_Star_Piece") == matBefore, label + " 星刻制作拒绝后材料零变更");
  }

  private static void verifyReforgeDiceEscrowGuard(Path dbPath, Path resourceDir) throws Exception {
    writeDiceXmlFixtures(resourceDir);
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    try (Database db = new Database(dbPath.toString())) {
      seedCommonStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long diceA = insertInvRow(db, CHAR_INITIATOR, EQUIP_TAB, 0, "Item_Dice_Mythic_01", 1, 0);
      insertInvRow(db, CHAR_INITIATOR, MATERIAL_TAB, 0, "Mat_Dice_Stone", 6, 0);
      long diceB = insertInvRow(db, CHAR_PARTNER, EQUIP_TAB, 0, "Item_Dice_Mythic_01", 1, 0);
      insertInvRow(db, CHAR_PARTNER, MATERIAL_TAB, 0, "Mat_Dice_Stone", 6, 0);

      Session initiator = makeSession(CHAR_INITIATOR, "InitA");
      Session partner = makeSession(CHAR_PARTNER, "PartB");

      upsertEscrow(db, "T-DICE-1", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      assertDiceBlocked(dao, db, initiator, CHAR_INITIATOR, diceA, "LOCKED 发起方");
      assertDiceBlocked(dao, db, partner, CHAR_PARTNER, diceB, "LOCKED 接收方");

      updateEscrowState(db, "T-DICE-1", "CANCELLED");
      Map<String, Object> okA = new LinkedHashMap<>();
      ReforgeDiceService.handleReforgeDice(
          dao, CHAR_INITIATOR, initiator, encodeReforgePacket(EQUIP_TAB, 0, diceA), okA);
      check(Integer.valueOf(0).equals(okA.get("Result")), "CANCELLED 后发起方骰子重铸应放行");
      check(queryStack(db, CHAR_INITIATOR, "Mat_Dice_Stone") == 4, "骰子重铸放行后应扣除 2 个材料");

      upsertEscrow(db, "T-DICE-2", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      assertDiceBlocked(dao, db, partner, CHAR_PARTNER, diceB, "二次 LOCKED 接收方");
      updateEscrowState(db, "T-DICE-2", "COMPLETED");
      Map<String, Object> okB = new LinkedHashMap<>();
      ReforgeDiceService.handleReforgeDice(
          dao, CHAR_PARTNER, partner, encodeReforgePacket(EQUIP_TAB, 0, diceB), okB);
      check(Integer.valueOf(0).equals(okB.get("Result")), "COMPLETED 后接收方骰子重铸应放行");
    }
  }

  private static void assertDiceBlocked(
      P12WaveStateDao dao, Database db, Session session, int charId, long diceId, String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
    int matBefore = queryStack(db, charId, "Mat_Dice_Stone");
    Map<String, Object> res = new LinkedHashMap<>();
    ReforgeDiceService.handleReforgeDice(
        dao, charId, session, encodeReforgePacket(EQUIP_TAB, 0, diceId), res);
    check(Integer.valueOf(1).equals(res.get("Result")), label + " 骰子重铸必须返回 Result=1");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId) == goldBefore,
        label + " 骰子重铸拒绝后金币零变更");
    check(queryStack(db, charId, "Mat_Dice_Stone") == matBefore, label + " 骰子重铸拒绝后材料零变更");
    check(ReforgeDiceService.loadCharacterDiceEventOptions(dao, charId).isEmpty(),
        label + " 骰子重铸拒绝后不得写入词条状态");
  }

  private static void verifyImprintingEscrowGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedCommonStockTables(db);
      new P12WaveStateDao(db).ensureSchema(db.open());
      seedImprintingItems(db, CHAR_INITIATOR);
      seedImprintingItems(db, CHAR_PARTNER);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_INITIATOR, 1000);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_PARTNER, 1000);

      // 预装配一枚印记，用于验证 LOCKED 期间 unequip 同样被拦截。
      int preSlot = Phase8GameplayRouter.equipImprinting(db, CHAR_PARTNER, 0, "Imp_Guard_Test", 0);
      check(preSlot == 0, "前置验证：接收方正常装配印记应成功");

      upsertEscrow(db, "T-IMP-1", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      assertImprintingBlocked(db, CHAR_INITIATOR, false, "LOCKED 发起方");
      assertImprintingBlocked(db, CHAR_PARTNER, true, "LOCKED 接收方");

      // CANCELLED 后发起方全部 4 项操作恢复正常。
      updateEscrowState(db, "T-IMP-1", "CANCELLED");
      int equippedSlot = Phase8GameplayRouter.equipImprinting(db, CHAR_INITIATOR, 0, "Imp_Guard_Test", 0);
      check(equippedSlot == 0, "CANCELLED 后刻印装配应放行");
      Phase8GameplayRouter.unequipImprinting(db, CHAR_INITIATOR, 0);
      check(queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + CHAR_INITIATOR) == 0,
          "CANCELLED 后刻印卸下应放行");
      Phase8GameplayRouter.composeImprinting(db, CHAR_INITIATOR, "Imp_Guard_Test", 1, 1);
      check(queryStack(db, CHAR_INITIATOR, "Imp_Guard_Test") == 3, "CANCELLED 后刻印合成应消耗2枚并产出1枚");
      Phase8GameplayRouter.disassembleImprinting(db, CHAR_INITIATOR, "Imp_Guard_Test", 0, 1);
      check(queryStack(db, CHAR_INITIATOR, "Imp_Guard_Test") == 2, "CANCELLED 后刻印分解应扣除1枚");

      // COMPLETED 后接收方卸下应恢复正常。
      upsertEscrow(db, "T-IMP-2", CHAR_INITIATOR, CHAR_PARTNER, "LOCKED");
      expectIllegalArgument(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_PARTNER, 0),
          "二次 LOCKED 期间接收方卸下印记必须被拒绝");
      updateEscrowState(db, "T-IMP-2", "COMPLETED");
      Phase8GameplayRouter.unequipImprinting(db, CHAR_PARTNER, 0);
      check(queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + CHAR_PARTNER) == 0,
          "COMPLETED 后接收方卸下印记应放行");
    }
  }

  private static void assertImprintingBlocked(
      Database db, long charId, boolean hasEquippedSlot, String label) throws Exception {
    int stackBefore = queryStack(db, (int) charId, "Imp_Guard_Test");
    long slotsBefore = queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + charId);
    expectIllegalArgument(
        () -> Phase8GameplayRouter.equipImprinting(db, charId, 0, "Imp_Guard_Test", 0),
        label + " 刻印装配必须拒绝");
    expectIllegalArgument(
        () -> Phase8GameplayRouter.unequipImprinting(db, charId, 0),
        label + " 刻印卸下必须拒绝");
    expectIllegalArgument(
        () -> Phase8GameplayRouter.composeImprinting(db, charId, "Imp_Guard_Test", 1, 1),
        label + " 刻印合成必须拒绝");
    expectIllegalArgument(
        () -> Phase8GameplayRouter.disassembleImprinting(db, charId, "Imp_Guard_Test", 0, 1),
        label + " 刻印分解必须拒绝");
    check(queryStack(db, (int) charId, "Imp_Guard_Test") == stackBefore, label + " 刻印拒绝后背包零变更");
    check(queryLong(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + charId) == slotsBefore,
        label + " 刻印拒绝后槽位表零变更");
    check(!hasEquippedSlot || slotsBefore == 1L, label + " 已装配槽位保持完整");
  }

  private static void expectIllegalArgument(ThrowingAction action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("期望抛出 IllegalArgumentException: " + label);
  }

  private static JewelRuleCatalog.Rules sampleJewelRules() {
    var socketRule = new JewelRuleCatalog.SocketRule("Weapon_Guard_01", 0, "SHAPE_A", "Mat_Drill", 1, 100L);
    var upgradeRule = new JewelRuleCatalog.SocketUpgradeRule("SHAPE_A", "SHAPE_B", "Mat_Drill", 1, 200L);
    var jewelSpec = new JewelRuleCatalog.JewelSpec("Jewel_Lv1", Set.of("SHAPE_B"), Set.of(), 50L);
    var combine = new JewelRuleCatalog.CombineRecipe(
        "R1", "Jewel_Lv1", 2, "Mat_Drill", 1, 300L, "Jewel_Lv2", 1, JEWEL_TAB);
    return new JewelRuleCatalog.Rules(
        Map.of(JewelRuleCatalog.socketKey("Weapon_Guard_01", 0), socketRule),
        Map.of("SHAPE_A", upgradeRule),
        Map.of("Jewel_Lv1", jewelSpec),
        Map.of("Jewel_Lv1", combine));
  }

  private static StarEngraveRuleCatalog.RuleSet sampleStarRules() {
    var pieceRule = new StarEngraveRuleCatalog.PieceRule(
        1, 500L, List.of(new StarEngraveRuleCatalog.MaterialCost("Mat_Star_Piece", 1)), 1.0, 0.0, 1);
    var upRule = new StarEngraveRuleCatalog.LevelUpRule(
        1000L, List.of(new StarEngraveRuleCatalog.MaterialCost("Mat_Star_Up", 2)));
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, pieceRule, upRule)));
  }

  private static void writeDiceXmlFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String optionsXml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<EventOptionInfoList>\n"
            + "  <EventOptionInfo><EventOptionId value=\"EVT_OPT_ATK_01\"/></EventOptionInfo>\n"
            + "</EventOptionInfoList>\n";
    String diceXml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<DiceInfoList>\n"
            + "  <DiceInfo>\n"
            + "    <ItemId value=\"Item_Dice_Mythic_01\"/>\n"
            + "    <MaterialItemId value=\"Mat_Dice_Stone\"/>\n"
            + "    <MaterialCount value=\"2\"/>\n"
            + "    <GoldCost value=\"500\"/>\n"
            + "    <OptionSlotCount value=\"1\"/>\n"
            + "    <AllowLock value=\"false\"/>\n"
            + "    <MaxLockCount value=\"0\"/>\n"
            + "    <EventOptionPool><Option EventOptionId=\"EVT_OPT_ATK_01\" Weight=\"100\"/></EventOptionPool>\n"
            + "  </DiceInfo>\n"
            + "</DiceInfoList>\n";
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), optionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceXml, StandardCharsets.UTF_8);
  }

  private static Packet encodeReforgePacket(int tab, int slot, long instanceId) {
    byte[] body = new PacketWriter().u32(tab).u32(slot).u64(instanceId).toByteArray();
    return new Packet(P12InventoryTransformService.OP_REFORGE_DICE, body);
  }

  private static void seedCommonStockTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 60,"
              + " gold INTEGER NOT NULL DEFAULT 50000, dia INTEGER NOT NULL DEFAULT 0,"
              + " delete_at TEXT, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character (id, level, gold, dia, delete_at, updated_at) VALUES "
              + "(1001, 60, 50000, 0, NULL, datetime('now')),"
              + "(1002, 60, 50000, 0, NULL, datetime('now')),"
              + "(1003, 60, 50000, 0, NULL, datetime('now'))");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "grade TEXT,"
              + "durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo ("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1, 20, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map (code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INTEGER, Grade TEXT,"
              + " EquipInfo_MaxDurability REAL, InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES "
              + "(1, 'Weapon_Guard_01', 1, 'LEGEND', 100.0, 'EQUIPMENT_TAB', 'WEAPON'),"
              + "(2, 'Star_Weapon_A', 1, 'LEGEND', 100.0, 'EQUIPMENT_TAB', 'WEAPON'),"
              + "(3, 'Star_Weapon_B', 1, 'LEGEND', 100.0, 'EQUIPMENT_TAB', 'WEAPON'),"
              + "(4, 'Imp_Guard_Test', 99, 'LOW', 100.0, 'MATERIAL_TAB', '')");
      st.execute("CREATE TABLE ImprintingInfo (Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute("INSERT INTO ImprintingInfo VALUES ('Imp_Guard_Test', '')");
    }
  }

  private static void seedJewelItems(Database db, int charId) throws Exception {
    insertInvRow(db, charId, EQUIP_TAB, 0, "Weapon_Guard_01", 1, 0);
    insertInvRow(db, charId, MATERIAL_TAB, 0, "Mat_Drill", 10, 0);
    insertInvRow(db, charId, JEWEL_TAB, 0, "Jewel_Lv1", 5, 0);
  }

  private static void seedImprintingItems(Database db, int charId) throws Exception {
    insertInvRow(db, charId, MATERIAL_TAB, 0, "Imp_Guard_Test", 4, 0);
  }

  private static long insertInvRow(
      Database db, int charId, int tab, int slotIndex, String itemId, int stackCount, int equipped)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_id, stack_count, equipped, tab, enhance_level) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, 0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, SlotKey.of(slotIndex));
      ps.setInt(3, slotIndex);
      ps.setString(4, itemId);
      ps.setInt(5, stackCount);
      ps.setInt(6, equipped);
      ps.setInt(7, tab);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static void upsertEscrow(
      Database db, String tradeId, int initiatorId, int partnerId, String state) throws Exception {
    try (Connection conn = db.open()) {
      new P12WaveStateDao(db).ensureSchema(conn);
      String sql =
          "INSERT INTO p12_trade_escrow "
              + "(trade_id, initiator_id, partner_id, gold_a, gold_b, dia_a, dia_b, items_a, items_b, state, updated_at) "
              + "VALUES (?, ?, ?, 0, 0, 0, 0, '', '', ?, ?) "
              + "ON CONFLICT(trade_id) DO UPDATE SET state = excluded.state, updated_at = excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, tradeId);
        ps.setInt(2, initiatorId);
        ps.setInt(3, partnerId);
        ps.setString(4, state);
        ps.setLong(5, System.currentTimeMillis());
        ps.executeUpdate();
      }
    }
  }

  private static void updateEscrowState(Database db, String tradeId, String state) throws Exception {
    String sql = "UPDATE p12_trade_escrow SET state = ?, updated_at = ? WHERE trade_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, state);
      ps.setLong(2, System.currentTimeMillis());
      ps.setString(3, tradeId);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("escrow-test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static int queryStack(Database db, int charId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12TradeEscrowProgressionGuardRegression failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
