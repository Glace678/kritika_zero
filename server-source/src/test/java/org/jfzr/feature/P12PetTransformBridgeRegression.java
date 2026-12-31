/* 【模块职责】端到端对抗回归验证 P12PetTransformBridge 5 条宠物协议单事务落库、异常回滚与重登一致性。
 * 【上游入口与下游输出】经 P12WaveRouter.dispatch 与 P12InventoryTransformService 派发协议，校验 S2C 编解码、SQLite 持久化与只读投影。
 * 【线程模型与不变量】独占临时 SQLite 文件并关闭批引擎后重开复核；任何失败路径零部分写入且 p12_progression_state 零假计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库，测试结束后清理临时文件并重置 P12PetTransformBridge 测试钩子。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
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
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class P12PetTransformBridgeRegression {
  private static final int CHAR_A = 2001;
  private static final int CHAR_B = 2002;
  private static final long PET_1 = 910001L;
  private static final long PET_2 = 910002L;
  private static final long PET_LOW = 910003L;
  private static final String EVOLVE_T1 = "Pet_Evolve_Stone_T1";
  private static final String EVOLVE_T2 = "Pet_Evolve_Stone_T2";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static final int[] CHECKSUM_TABLE = buildChecksumTable();
  private static int assertions;

  private P12PetTransformBridgeRegression() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("p12-pet-transform-bridge-", ".db");
    try {
      runAll(dbFile);
      System.out.println("P12PetTransformBridgeRegression PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      P12PetTransformBridge.resetPercentageRollerForTest();
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void runAll(Path dbFile) throws Exception {
    LifecycleRules rules =
        new LifecycleRules(
            5,
            List.of(100L, 200L, 300L, 400L),
            100,
            80,
            2,
            Map.of(
                1, new EvolveRule(1, 2, EVOLVE_T1, 2, 1000L),
                2, new EvolveRule(2, 5, EVOLVE_T2, 1, 2500L)),
            new TransformRules(
                TALENT_STONE, 1, 600L,
                SHAPE_STONE, 1, 400L,
                RESTORE_STONE, 1, 200L,
                REROLL_STONE, 1, 500L,
                50, 150));
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 137);

    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedStockSchema(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_Alpha", 80, 100, "Shape_Wolf_Orig");
        lifecycle.addExperience(CHAR_A, PET_1, 150L);
        lifecycle.setPetTalent(CHAR_A, PET_1, "Talent_Crit_Boost");
        lifecycle.setSummoned(CHAR_A, PET_1, true);

        lifecycle.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_Beta", 80, 100, "Shape_Fox_Orig");
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_LOW, "Pet_Slime_Lv1", 80, 100, "Shape_Slime_Orig");
        insertPetInventoryRow(db, CHAR_A, PET_2, PetAndServantLifecycleService.PET_TAB, 3);

        Session sessionA = makeSession(CHAR_A, 50001, "OwnerA");
        Session sessionB = makeSession(CHAR_B, 50002, "ForeignB");

        verifyMalformedAndInvalidPayloads(db, sessionA);
        verifyEvolveFlowAndRollbacks(db, sessionA, sessionB, lifecycle);
        verifyTalentTransferFlowAndRollbacks(db, sessionA, sessionB, lifecycle);
        verifyShapeChangeAndRestoreFlow(db, sessionA, sessionB, lifecycle);
        verifyStatPercentageFlowAndProjection(db, sessionA, sessionB, lifecycle);
        verifyExpeditionMutexBlocksAllFiveOps(db, sessionA, lifecycle);
        verifyExpiredAndNegativeSlotGuards(db, sessionA, lifecycle);
        verifyMalformedShapeIdAndAllowlist(db, sessionA, lifecycle, rules);
        verifyUnconfiguredCostFailClosed(db, sessionA, lifecycle, rules);
        verifyNoFakeProgressionCounters(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }

    verifyReopenPersistence(dbFile, rules);
    verifyOnlineEnvelopeAndTownGate(rules);
    verifyCollectionExpeditionMutexProbe5(rules);
  }

  private static void verifyMalformedAndInvalidPayloads(Database db, Session sessionA) {
    int[] ops = {
      P12InventoryTransformService.OP_EVOLVE_PET,
      P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
      P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
      P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
      P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT
    };
    byte[][] badBodies = {new byte[0], new byte[] {1, 2, 3}, new byte[8]};
    for (int op : ops) {
      for (byte[] body : badBodies) {
        Map<String, Object> reply = dispatchAndDecode(db, sessionA, op, body);
        require(((Number) reply.get("Result")).intValue() == 1, "bad payload rejected op=" + op);
        if (op == P12InventoryTransformService.OP_EVOLVE_PET) {
          require(((Number) reply.get("EvolveType")).intValue() == 0, "default EvolveType=0");
          require(((Number) reply.get("RdbSerial")).longValue() == 0L, "default RdbSerial=0");
        } else if (op == P12InventoryTransformService.OP_TRANSFER_PET_TALENT) {
          require(((Number) reply.get("InvenTab")).intValue() == 0, "default InvenTab=0");
          require(((Number) reply.get("SlotIndex")).intValue() == 0, "default SlotIndex=0");
        } else if (op == P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT) {
          require(((Number) reply.get("NewPercentage")).intValue() == 0, "default NewPercentage=0");
        }
      }
    }
  }

  private static void verifyEvolveFlowAndRollbacks(
      Database db, Session sessionA, Session sessionB, PetAndServantLifecycleService lifecycle)
      throws Exception {
    // Level not met
    insertMaterial(db, CHAR_A, 1, EVOLVE_T1, 2);
    long goldBefore = readGold(db, CHAR_A);
    Map<String, Object> lowReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_LOW));
    require(((Number) lowReply.get("Result")).intValue() == 1, "under-level evolve rejected");
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched on under-level evolve");
    require(countItem(db, CHAR_A, EVOLVE_T1) == 2, "material untouched on under-level evolve");

    // Foreign owner rejected
    Map<String, Object> foreignReply =
        dispatchAndDecode(
            db,
            sessionB,
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_1));
    require(((Number) foreignReply.get("Result")).intValue() == 1, "foreign evolve rejected");

    // Insufficient gold rollback (materials intact)
    setGold(db, CHAR_A, 500L);
    Map<String, Object> poorReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_1));
    require(((Number) poorReply.get("Result")).intValue() == 1, "insufficient gold rejected");
    require(readGold(db, CHAR_A) == 500L, "gold unchanged on rollback");
    require(countItem(db, CHAR_A, EVOLVE_T1) == 2, "material unchanged on gold rollback");

    // Insufficient material rollback (gold intact)
    setGold(db, CHAR_A, 10_000L);
    deleteMaterial(db, CHAR_A, EVOLVE_T1);
    insertMaterial(db, CHAR_A, 1, EVOLVE_T1, 1);
    Map<String, Object> shortMatReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_1));
    require(((Number) shortMatReply.get("Result")).intValue() == 1, "insufficient mat rejected");
    require(readGold(db, CHAR_A) == 10_000L, "gold rolled back when material insufficient");
    require(countItem(db, CHAR_A, EVOLVE_T1) == 1, "short material untouched on rollback");

    // Valid evolution + verify sync keys directly via handle
    insertMaterial(db, CHAR_A, 2, EVOLVE_T1, 2);
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Packet evolvePkt =
        new Packet(
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_1, "Shape_Wolf_Stage1"));
    P12InventoryTransformService.handle(dao, CHAR_A, sessionA, "ItemTransformSystem", evolvePkt, overrides);
    require(((Number) overrides.get("Result")).intValue() == 0, "valid evolve succeeded");
    require(((Number) overrides.get("EvolveType")).intValue() == 1, "EvolveType=1");
    require(((Number) overrides.get("RdbSerial")).longValue() == PET_1, "RdbSerial=PET_1");
    require(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)), "gold sync key set");
    List<?> synced = (List<?>) overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    require(synced != null && synced.size() == 2 && synced.get(0) instanceof InventorySlotSync, "inv sync slots set");
    PetProjection evolveProj =
        (PetProjection) overrides.get(P12PetTransformBridge.STOCK_PET_PROJECTION_SYNC_KEY);
    PetProjection evolveDbProj = P12PetTransformBridge.loadPetProjection(dao, CHAR_A, PET_1).orElseThrow();
    require(evolveProj != null && evolveProj.equals(evolveDbProj), "evolve projection sync matches DB");
    require(readGold(db, CHAR_A) == 9_000L, "1000 gold deducted on evolve");
    require(countItem(db, CHAR_A, EVOLVE_T1) == 1, "2 evolve stones deducted across stacks");

    PetInstance pet1 = lifecycle.getPet(CHAR_A, PET_1).orElseThrow();
    require(pet1.evolveStage() == 1, "persisted evolveStage=1");
    require("Shape_Wolf_Stage1".equals(pet1.shapeId()), "persisted evolved shape");
    require("Shape_Wolf_Stage1".equals(pet1.originalShapeId()), "evolved base shape synced");
  }

  private static void verifyTalentTransferFlowAndRollbacks(
      Database db, Session sessionA, Session sessionB, PetAndServantLifecycleService lifecycle)
      throws Exception {
    insertMaterial(db, CHAR_A, 10, TALENT_STONE, 2);
    long goldBefore = readGold(db, CHAR_A);

    // Same pet rejected
    Map<String, Object> sameReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_1));
    require(((Number) sameReply.get("Result")).intValue() == 1, "self talent transfer rejected");

    // Source without talent rejected
    Map<String, Object> emptyReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_2, PET_1));
    require(((Number) emptyReply.get("Result")).intValue() == 1, "empty source talent rejected");
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched on empty talent rejection");

    // Foreign owner rejected
    Map<String, Object> foreignReply =
        dispatchAndDecode(
            db,
            sessionB,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
    require(((Number) foreignReply.get("Result")).intValue() == 1, "foreign talent transfer rejected");

    // Valid transfer PET_1 -> PET_2 (PET_2 is at tab=6, slot=3)
    Map<String, Object> okReply =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
    require(((Number) okReply.get("Result")).intValue() == 0, "talent transfer succeeded");
    require(
        ((Number) okReply.get("InvenTab")).intValue() == PetAndServantLifecycleService.PET_TAB,
        "InvenTab=6");
    require(((Number) okReply.get("SlotIndex")).intValue() == 3, "SlotIndex=3 from inventory");
    require(readGold(db, CHAR_A) == goldBefore - 600L, "600 gold deducted on talent transfer");
    require(countItem(db, CHAR_A, TALENT_STONE) == 1, "1 talent stone deducted");
    require("".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().talentId()), "source talent cleared");
    require(
        "Talent_Crit_Boost".equals(lifecycle.getPet(CHAR_A, PET_2).orElseThrow().talentId()),
        "target talent applied");
  }

  private static void verifyShapeChangeAndRestoreFlow(
      Database db, Session sessionA, Session sessionB, PetAndServantLifecycleService lifecycle)
      throws Exception {
    insertMaterial(db, CHAR_A, 11, SHAPE_STONE, 2);
    insertMaterial(db, CHAR_A, 12, RESTORE_STONE, 2);
    long goldBefore = readGold(db, CHAR_A);

    // Change shape PET_1 -> Shape_Dragon_Aura (verify projection sync key in overrides)
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Map<String, Object> changeOverrides = new LinkedHashMap<>();
    P12InventoryTransformService.handle(
        dao,
        CHAR_A,
        sessionA,
        "ItemTransformSystem",
        new Packet(
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Dragon_Aura")),
        changeOverrides);
    require(((Number) changeOverrides.get("Result")).intValue() == 0, "change shape succeeded");
    PetProjection changeProj =
        (PetProjection) changeOverrides.get(P12PetTransformBridge.STOCK_PET_PROJECTION_SYNC_KEY);
    PetProjection changeDbProj = P12PetTransformBridge.loadPetProjection(dao, CHAR_A, PET_1).orElseThrow();
    require(changeProj != null && changeProj.equals(changeDbProj), "change shape projection sync matches DB");
    require(readGold(db, CHAR_A) == goldBefore - 400L, "400 gold deducted on change shape");
    require(countItem(db, CHAR_A, SHAPE_STONE) == 1, "1 shape stone deducted");
    require(
        "Shape_Dragon_Aura".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
        "shape updated to Shape_Dragon_Aura");

    // Duplicate same shape rejected
    Map<String, Object> sameShape =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Dragon_Aura"));
    require(((Number) sameShape.get("Result")).intValue() == 1, "duplicate shape rejected");
    require(countItem(db, CHAR_A, SHAPE_STONE) == 1, "shape stone untouched on dup reject");

    // Foreign restore rejected
    Map<String, Object> foreignRestore =
        dispatchAndDecode(
            db,
            sessionB,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
    require(((Number) foreignRestore.get("Result")).intValue() == 1, "foreign restore rejected");

    // Restore shape back to evolved base shape Shape_Wolf_Stage1 (verify projection sync key in overrides)
    long goldBeforeRestore = readGold(db, CHAR_A);
    Map<String, Object> restoreOverrides = new LinkedHashMap<>();
    P12InventoryTransformService.handle(
        dao,
        CHAR_A,
        sessionA,
        "ItemTransformSystem",
        new Packet(
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1)),
        restoreOverrides);
    require(((Number) restoreOverrides.get("Result")).intValue() == 0, "restore shape succeeded");
    PetProjection restoreProj =
        (PetProjection) restoreOverrides.get(P12PetTransformBridge.STOCK_PET_PROJECTION_SYNC_KEY);
    PetProjection restoreDbProj = P12PetTransformBridge.loadPetProjection(dao, CHAR_A, PET_1).orElseThrow();
    require(restoreProj != null && restoreProj.equals(restoreDbProj), "restore shape projection sync matches DB");
    require(readGold(db, CHAR_A) == goldBeforeRestore - 200L, "200 gold deducted on restore");
    require(countItem(db, CHAR_A, RESTORE_STONE) == 1, "1 restore stone deducted");
    require(
        "Shape_Wolf_Stage1".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
        "shape restored to evolved base shape");

    // Duplicate restore rejected (already original)
    long goldAfterRestore = readGold(db, CHAR_A);
    Map<String, Object> dupRestore =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
    require(((Number) dupRestore.get("Result")).intValue() == 1, "duplicate restore rejected");
    require(readGold(db, CHAR_A) == goldAfterRestore, "gold untouched on duplicate restore");
    require(countItem(db, CHAR_A, RESTORE_STONE) == 1, "restore stone untouched on duplicate restore");
  }

  private static void verifyStatPercentageFlowAndProjection(
      Database db, Session sessionA, Session sessionB, PetAndServantLifecycleService lifecycle)
      throws Exception {
    insertMaterial(db, CHAR_A, 13, REROLL_STONE, 2);
    long goldBefore = readGold(db, CHAR_A);

    Map<String, Object> foreignReroll =
        dispatchAndDecode(
            db,
            sessionB,
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
    require(((Number) foreignReroll.get("Result")).intValue() == 1, "foreign stat reroll rejected");
    require(((Number) foreignReroll.get("NewPercentage")).intValue() == 0, "foreign NewPercentage=0");

    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Map<String, Object> rerollOverrides = new LinkedHashMap<>();
    P12InventoryTransformService.handle(
        dao,
        CHAR_A,
        sessionA,
        P12BinaryWireCodec.route(P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT).systemName(),
        new Packet(
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1)),
        rerollOverrides);
    require(((Number) rerollOverrides.get("Result")).intValue() == 0, "stat percentage reroll succeeded");
    require(((Number) rerollOverrides.get("NewPercentage")).intValue() == 137, "NewPercentage=137 (non-hardcoded)");
    PetProjection rerollProj =
        (PetProjection) rerollOverrides.get(P12PetTransformBridge.STOCK_PET_PROJECTION_SYNC_KEY);
    PetProjection rerollDbProj = P12PetTransformBridge.loadPetProjection(dao, CHAR_A, PET_1).orElseThrow();
    require(rerollProj != null && rerollProj.equals(rerollDbProj), "stat reroll projection sync matches DB");
    require(readGold(db, CHAR_A) == goldBefore - 500L, "500 gold deducted on stat reroll");
    require(countItem(db, CHAR_A, REROLL_STONE) == 1, "1 reroll stone deducted");
    require(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().statusPercentage() == 137, "persisted pct=137");

    // Verify read-only projection
    PetProjection activeProj = P12PetTransformBridge.loadActivePetProjection(dao, CHAR_A).orElseThrow();
    require(activeProj.petSerial() == PET_1, "active projection petSerial");
    require("Shape_Wolf_Stage1".equals(activeProj.effectiveShapeId()), "active projection shape");
    require(activeProj.statusPercentage() == 137, "active projection pct=137");
    require(Math.abs(activeProj.statMultiplier() - 1.37) < 1e-6, "active projection multiplier=1.37");
    PetProjection pet2Proj = P12PetTransformBridge.loadPetProjection(dao, CHAR_A, PET_2).orElseThrow();
    require("Talent_Crit_Boost".equals(pet2Proj.talentId()), "pet2 projection talent");
  }

  private static void verifyExpeditionMutexBlocksAllFiveOps(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle) throws Exception {
    lifecycle.addExperience(CHAR_A, PET_2, 200L);
    bindPetToExpedition(db, CHAR_A, 0, PET_2);
    long goldBefore = readGold(db, CHAR_A);

    Map<String, Object> r1 = dispatchAndDecode(db, sessionA,
        P12InventoryTransformService.OP_EVOLVE_PET, P12PetTransformBridge.encodeEvolvePetRequest(PET_2));
    Map<String, Object> r2 = dispatchAndDecode(db, sessionA,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        P12PetTransformBridge.encodeTransferPetTalentRequest(PET_2, PET_1));
    Map<String, Object> r3 = dispatchAndDecode(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
        P12PetTransformBridge.encodeChangePetShapeRequest(PET_2, "Shape_Locked"));
    Map<String, Object> r4 = dispatchAndDecode(db, sessionA,
        P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
        P12PetTransformBridge.encodeRestorePetShapeRequest(PET_2));
    Map<String, Object> r5 = dispatchAndDecode(db, sessionA,
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        P12PetTransformBridge.encodeChangePetStatPctRequest(PET_2));

    require(((Number) r1.get("Result")).intValue() == 1, "expedition blocks evolve");
    require(((Number) r2.get("Result")).intValue() == 1, "expedition blocks talent transfer");
    require(((Number) r3.get("Result")).intValue() == 1, "expedition blocks change shape");
    require(((Number) r4.get("Result")).intValue() == 1, "expedition blocks restore shape");
    require(((Number) r5.get("Result")).intValue() == 1, "expedition blocks stat reroll");
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched across expedition rejections");
  }

  private static void verifyExpiredAndNegativeSlotGuards(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle) throws Exception {
    long goldBefore = readGold(db, CHAR_A);
    int validShapeBefore = countItem(db, CHAR_A, SHAPE_STONE);
    deleteMaterial(db, CHAR_A, SHAPE_STONE);
    insertMaterialWithExpiry(db, CHAR_A, 30, SHAPE_STONE, 3, "2000-01-01 00:00:00");
    insertMaterialWithExpiry(db, CHAR_A, -5, SHAPE_STONE, 4, null);

    Map<String, Object> shapeReject =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Should_Fail"));
    require(((Number) shapeReject.get("Result")).intValue() == 1, "expired/negative-slot shape stone rejected");
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched on expired/negative-slot reject");
    require(countItem(db, CHAR_A, SHAPE_STONE) == 7, "expired/negative-slot stacks untouched");

    // PROBE4 on 0xF6D6 evolve: seed expired + negative slot EVOLVE_T2 for stage 2
    lifecycle.addExperience(CHAR_A, PET_1, 1000L);
    insertMaterialWithExpiry(db, CHAR_A, 31, EVOLVE_T2, 2, "2000-01-01 00:00:00");
    insertMaterialWithExpiry(db, CHAR_A, -5, EVOLVE_T2, 2, null);
    Map<String, Object> evolveReject =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(PET_1, "Shape_Wolf_Stage2"));
    require(((Number) evolveReject.get("Result")).intValue() == 1, "expired/negative-slot evolve stone rejected");
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched on expired/negative-slot evolve reject");
    require(countItem(db, CHAR_A, EVOLVE_T2) == 4, "expired/negative-slot evolve stacks untouched");
    require(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().evolveStage() == 1, "evolveStage unchanged");

    // Adding a valid non-expired stack at slot >= 0 allows deduction of ONLY the valid stack
    insertMaterialWithExpiry(db, CHAR_A, 32, SHAPE_STONE, 1, "2099-01-01 00:00:00");
    Map<String, Object> shapeOk =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Valid_Slot"));
    require(((Number) shapeOk.get("Result")).intValue() == 0, "valid non-expired stack consumed");
    require(countItem(db, CHAR_A, SHAPE_STONE) == 7, "expired & negative-slot stacks still intact after valid consume");

    // Restore PET_1 shape & test fixtures for reopen check
    insertMaterial(db, CHAR_A, 33, RESTORE_STONE, 1);
    Map<String, Object> restoreBack =
        dispatchAndDecode(
            db,
            sessionA,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
    require(((Number) restoreBack.get("Result")).intValue() == 0, "restore shape after guard test");
    deleteMaterial(db, CHAR_A, EVOLVE_T2);
    deleteMaterial(db, CHAR_A, SHAPE_STONE);
    insertMaterial(db, CHAR_A, 11, SHAPE_STONE, validShapeBefore);
    setGold(db, CHAR_A, goldBefore);
  }

  private static void verifyMalformedShapeIdAndAllowlist(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle, LifecycleRules baseRules)
      throws Exception {
    long goldBefore = readGold(db, CHAR_A);
    String[] malformedShapes = {
      "'; DROP TABLE p19_pet_instance;--",
      "Shape Wolf",
      " Shape_Wolf",
      "Shape_Wolf ",
      "Shape_Wolf\nInject",
      "Shape_Wolf\0Null",
      "_LeadingUnderscore",
      "A".repeat(129)
    };
    for (String bad : malformedShapes) {
      Map<String, Object> shapeReply =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
              P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, bad));
      require(((Number) shapeReply.get("Result")).intValue() == 1, "0x27CF rejects malformed shape: " + bad);

      Map<String, Object> evolveReply =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_EVOLVE_PET,
              P12PetTransformBridge.encodeEvolvePetRequest(PET_1, bad));
      require(((Number) evolveReply.get("Result")).intValue() == 1, "0xF6D6 rejects malformed shape: " + bad);
    }
    require(readGold(db, CHAR_A) == goldBefore, "gold untouched after malformed shape rejections");
    require(
        "Shape_Wolf_Stage1".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
        "pet shape untouched after malformed shape rejections");

    // Direct transaction layer guard in PetAndServantLifecycleService.changePetShapeInTx
    try (Connection conn = db.open()) {
      boolean threw = false;
      try {
        PetAndServantLifecycleService.changePetShapeInTx(
            conn, CHAR_A, PET_1, "'; DROP TABLE p19_pet_instance;--", 1_760_000_000L);
      } catch (LifecycleException expected) {
        threw = expected.reason() == Reason.INVALID_ARGUMENT;
      }
      require(threw, "changePetShapeInTx rejects SQL-injection shapeId with INVALID_ARGUMENT");
    }

    // Optional allowlist via TransformRules.withAllowedShapeIds
    LifecycleRules allowlistRules =
        new LifecycleRules(
            baseRules.maxLevel(),
            baseRules.levelExpThresholds(),
            baseRules.defaultMaxSatiety(),
            baseRules.defaultInitialSatiety(),
            baseRules.maxEvolveStage(),
            baseRules.evolveRules(),
            baseRules.transformRules().withAllowedShapeIds(Set.of("Shape_Allowed_01")));
    P12PetTransformBridge.setRulesForTest(allowlistRules);
    try {
      Map<String, Object> blocked =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
              P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Disallowed_99"));
      require(((Number) blocked.get("Result")).intValue() == 1, "disallowed shape rejected by allowlist");
    } finally {
      P12PetTransformBridge.setRulesForTest(baseRules);
    }
  }

  private static void verifyUnconfiguredCostFailClosed(
      Database db, Session sessionA, PetAndServantLifecycleService lifecycle, LifecycleRules baseRules)
      throws Exception {
    P12PetTransformBridge.setRulesForTest(LifecycleRules.defaultRules());
    try {
      // Production default (TransformRules.unconfiguredFailClosed) must reject all 4 transforms
      Map<String, Object> rTalent =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
              P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
      Map<String, Object> rShape =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
              P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Free_Exploit"));
      Map<String, Object> rRestore =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
              P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
      Map<String, Object> rPct =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
      require(((Number) rTalent.get("Result")).intValue() == 1, "fail-closed rejects unconfigured 0xF92D");
      require(((Number) rShape.get("Result")).intValue() == 1, "fail-closed rejects unconfigured 0x27CF");
      require(((Number) rRestore.get("Result")).intValue() == 1, "fail-closed rejects unconfigured 0x0EC0");
      require(((Number) rPct.get("Result")).intValue() == 1, "fail-closed rejects unconfigured 0xB1D5");
      require(
          "Shape_Wolf_Stage1".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
          "pet shape unchanged under fail-closed default");

      // Direct service call with defaultRules also fails closed
      PetAndServantLifecycleService defaultSvc =
          new PetAndServantLifecycleService(db, LifecycleRules.defaultRules());
      boolean directRejected = false;
      try {
        defaultSvc.changePetShape(CHAR_A, PET_1, "Shape_Direct_Free");
      } catch (LifecycleException expected) {
        directRejected = expected.reason() == Reason.TRANSFORM_REQUIREMENT_NOT_MET;
      }
      require(directRejected, "direct service changePetShape fails closed without configured cost");

      // Explicit zeroCostAllowedForTest permits zero-cost transform for test harnesses
      LifecycleRules zeroCostRules =
          new LifecycleRules(
              baseRules.maxLevel(),
              baseRules.levelExpThresholds(),
              baseRules.defaultMaxSatiety(),
              baseRules.defaultInitialSatiety(),
              baseRules.maxEvolveStage(),
              baseRules.evolveRules(),
              TransformRules.zeroCostAllowedForTest());
      P12PetTransformBridge.setRulesForTest(zeroCostRules);
      P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 88);
      Map<String, Object> zeroOk =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
      require(((Number) zeroOk.get("Result")).intValue() == 0, "explicit zeroCostAllowedForTest permits 0xB1D5");
      require(((Number) zeroOk.get("NewPercentage")).intValue() == 88, "zero-cost rolled pct=88");
    } finally {
      P12PetTransformBridge.setRulesForTest(baseRules);
      P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 137);
      // Restore PET_1 statusPercentage back to 137 for reopen assertion
      long goldNow = readGold(db, CHAR_A);
      insertMaterial(db, CHAR_A, 34, REROLL_STONE, 1);
      Map<String, Object> restorePct =
          dispatchAndDecode(
              db,
              sessionA,
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));
      require(((Number) restorePct.get("Result")).intValue() == 0, "restored pct=137 for reopen check");
      setGold(db, CHAR_A, goldNow);
    }
  }

  private static void verifyNoFakeProgressionCounters(Database db) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    String sql =
        "SELECT COUNT(*) FROM p12_progression_state WHERE state_key IN ("
            + "'pet_evolve_stage','pet_talent_transfers','item_transform_ec0',"
            + "'item_transform_27cf','pet_stat_percentage')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      require(rs.next() && rs.getInt(1) == 0, "zero fake progression counters written");
    }
  }

  private static void verifyReopenPersistence(Path dbFile, LifecycleRules rules) throws Exception {
    try (Database reopened = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      PetAndServantLifecycleService svc = new PetAndServantLifecycleService(reopened, rules);
      PetInstance pet1 = svc.getPet(CHAR_A, PET_1).orElseThrow();
      PetInstance pet2 = svc.getPet(CHAR_A, PET_2).orElseThrow();
      require(pet1.evolveStage() == 1, "reopen pet1 evolveStage=1");
      require("Shape_Wolf_Stage1".equals(pet1.shapeId()), "reopen pet1 shape restored");
      require("Shape_Wolf_Stage1".equals(pet1.originalShapeId()), "reopen pet1 originalShapeId");
      require("".equals(pet1.talentId()), "reopen pet1 talent cleared");
      require(pet1.statusPercentage() == 137, "reopen pet1 statusPercentage=137");
      require("Talent_Crit_Boost".equals(pet2.talentId()), "reopen pet2 talent persisted");
      require(readGold(reopened, CHAR_A) == 7_300L, "reopen gold=7300 persisted");
      require(countItem(reopened, CHAR_A, EVOLVE_T1) == 1, "reopen evolve stone=1");
      require(countItem(reopened, CHAR_A, TALENT_STONE) == 1, "reopen talent stone=1");
      require(countItem(reopened, CHAR_A, SHAPE_STONE) == 1, "reopen shape stone=1");
      require(countItem(reopened, CHAR_A, RESTORE_STONE) == 1, "reopen restore stone=1");
      require(countItem(reopened, CHAR_A, REROLL_STONE) == 1, "reopen reroll stone=1");
    }
  }

  private static void verifyOnlineEnvelopeAndTownGate(LifecycleRules rules) throws Exception {
    Path onlineDbFile = Files.createTempFile("p12-pet-transform-online-", ".db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(onlineDbFile.toString(), SoloBalance.VANILLA)) {
      try {
        seedStockSchema(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_Alpha", 80, 100, "Shape_Wolf_Orig");
        lifecycle.addExperience(CHAR_A, PET_1, 150L);
        lifecycle.setPetTalent(CHAR_A, PET_1, "Talent_Crit_Boost");
        lifecycle.setSummoned(CHAR_A, PET_1, true);
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_Beta", 80, 100, "Shape_Fox_Orig");
        insertPetInventoryRow(db, CHAR_A, PET_2, PetAndServantLifecycleService.PET_TAB, 3);
        insertMaterial(db, CHAR_A, 1, EVOLVE_T1, 2);
        insertMaterial(db, CHAR_A, 2, TALENT_STONE, 1);
        insertMaterial(db, CHAR_A, 3, SHAPE_STONE, 1);
        insertMaterial(db, CHAR_A, 4, RESTORE_STONE, 1);
        insertMaterial(db, CHAR_A, 5, REROLL_STONE, 1);

        Session alive = makeOnlineSession(channel, CHAR_A, 60001, "OwnerA", true, 100.0);
        Session dead = makeOnlineSession(channel, CHAR_A, 60001, "OwnerA", true, 0.0);
        Session nonTown = makeOnlineSession(channel, CHAR_A, 60001, "OwnerA", false, 100.0);
        Session unselected = makeOnlineSession(channel, 0, 60001, "OwnerA", true, 100.0);

        int[] ops = {
          P12InventoryTransformService.OP_EVOLVE_PET,
          P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
          P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
          P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
          P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT
        };
        String[] systems = {
          "ItemTransformSystem",
          "ItemTransformSystem",
          "ItemTransformSystem",
          "ItemTransformSystem",
          "InventorySystem"
        };
        byte[][] rawBodies = {
          P12PetTransformBridge.encodeEvolvePetRequest(PET_1, "Shape_Wolf_Online"),
          P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2),
          P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Online_Aura"),
          P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1),
          P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1)
        };

        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        for (int i = 0; i < ops.length; i++) {
          int op = ops[i];
          byte[] raw = rawBodies[i];
          byte[] framed = wrapNativeEnvelope(op, raw, i + 1);
          byte[] badCrc = corruptEnvelopeCrc(framed);

          assertOnlineRejected(dispatchAndDecode(db, alive, op, raw), op, "online raw");
          assertOnlineRejected(dispatchAndDecode(db, alive, op, badCrc), op, "online bad CRC");
          assertOnlineRejected(dispatchAndDecode(db, dead, op, framed), op, "online dead");
          assertOnlineRejected(dispatchAndDecode(db, nonTown, op, framed), op, "online non-town");

          Map<String, Object> unselectedOverrides = new LinkedHashMap<>();
          P12InventoryTransformService.handle(
              dao, CHAR_A, unselected, systems[i], new Packet(op, framed), unselectedOverrides);
          assertOnlineRejected(unselectedOverrides, op, "online unselected char");
        }

        require(readGold(db, CHAR_A) == 10_000L, "online rejections leave gold unchanged");
        require(countItem(db, CHAR_A, EVOLVE_T1) == 2, "online rejections leave evolve stone");
        require(countItem(db, CHAR_A, TALENT_STONE) == 1, "online rejections leave talent stone");
        require(countItem(db, CHAR_A, SHAPE_STONE) == 1, "online rejections leave shape stone");
        require(countItem(db, CHAR_A, RESTORE_STONE) == 1, "online rejections leave restore stone");
        require(countItem(db, CHAR_A, REROLL_STONE) == 1, "online rejections leave reroll stone");
        PetInstance untouched = lifecycle.getPet(CHAR_A, PET_1).orElseThrow();
        require(untouched.evolveStage() == 0, "online rejections leave evolveStage=0");
        require("Shape_Wolf_Orig".equals(untouched.shapeId()), "online rejections leave shape");
        require("Talent_Crit_Boost".equals(untouched.talentId()), "online rejections leave talent");
        require(untouched.statusPercentage() == 100, "online rejections leave pct=100");

        // Positive online town-alive framed requests for all 5 protocols
        Map<String, Object> evolveOk =
            dispatchAndDecode(
                db, alive, ops[0], wrapNativeEnvelope(ops[0], rawBodies[0], 21));
        require(((Number) evolveOk.get("Result")).intValue() == 0, "online evolve Result=0");
        require(((Number) evolveOk.get("EvolveType")).intValue() == 1, "online evolve EvolveType=1");
        require(((Number) evolveOk.get("RdbSerial")).longValue() == PET_1, "online evolve RdbSerial");

        Map<String, Object> talentOk =
            dispatchAndDecode(
                db, alive, ops[1], wrapNativeEnvelope(ops[1], rawBodies[1], 22));
        require(((Number) talentOk.get("Result")).intValue() == 0, "online talent Result=0");
        require(
            ((Number) talentOk.get("InvenTab")).intValue()
                == PetAndServantLifecycleService.PET_TAB,
            "online talent InvenTab=6");
        require(((Number) talentOk.get("SlotIndex")).intValue() == 3, "online talent SlotIndex=3");

        Map<String, Object> changeOk =
            dispatchAndDecode(
                db, alive, ops[2], wrapNativeEnvelope(ops[2], rawBodies[2], 23));
        require(((Number) changeOk.get("Result")).intValue() == 0, "online changeShape Result=0");
        require(
            "Shape_Online_Aura".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
            "online changeShape persisted");

        Map<String, Object> restoreOk =
            dispatchAndDecode(
                db, alive, ops[3], wrapNativeEnvelope(ops[3], rawBodies[3], 24));
        require(((Number) restoreOk.get("Result")).intValue() == 0, "online restoreShape Result=0");
        require(
            "Shape_Wolf_Online".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
            "online restoreShape persisted");

        Map<String, Object> pctOk =
            dispatchAndDecode(
                db, alive, ops[4], wrapNativeEnvelope(ops[4], rawBodies[4], 25));
        require(((Number) pctOk.get("Result")).intValue() == 0, "online statPct Result=0");
        require(((Number) pctOk.get("NewPercentage")).intValue() == 137, "online statPct=137");

        PetInstance finalPet1 = lifecycle.getPet(CHAR_A, PET_1).orElseThrow();
        require(finalPet1.evolveStage() == 1, "online persisted evolveStage=1");
        require("".equals(finalPet1.talentId()), "online persisted source talent cleared");
        require(
            "Talent_Crit_Boost".equals(lifecycle.getPet(CHAR_A, PET_2).orElseThrow().talentId()),
            "online persisted target talent");
        require(finalPet1.statusPercentage() == 137, "online persisted statPct=137");
        require(readGold(db, CHAR_A) == 7_300L, "online persisted gold=7300");
        require(countItem(db, CHAR_A, EVOLVE_T1) == 0, "online evolve stone consumed");
        require(countItem(db, CHAR_A, TALENT_STONE) == 0, "online talent stone consumed");
        require(countItem(db, CHAR_A, SHAPE_STONE) == 0, "online shape stone consumed");
        require(countItem(db, CHAR_A, RESTORE_STONE) == 0, "online restore stone consumed");
        require(countItem(db, CHAR_A, REROLL_STONE) == 0, "online reroll stone consumed");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
      Files.deleteIfExists(onlineDbFile);
      Files.deleteIfExists(Path.of(onlineDbFile + "-wal"));
      Files.deleteIfExists(Path.of(onlineDbFile + "-shm"));
    }
  }

  private static void verifyCollectionExpeditionMutexProbe5(LifecycleRules rules) throws Exception {
    Path probeDb = Files.createTempFile("p12-pet-probe5-", ".db");
    try (Database db = new Database(probeDb.toString(), SoloBalance.VANILLA)) {
      try {
        seedProbe5Schema(db);
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetAndServantLifecycleService.ensureSchema(db);
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Col_Wolf", 80, 100, "Shape_Col_Orig");
        lifecycle.addExperience(CHAR_A, PET_1, 150L);
        lifecycle.setPetTalent(CHAR_A, PET_1, "Talent_Col_Boost");
        insertMaterial(db, CHAR_A, 1, EVOLVE_T1, 2);
        insertMaterial(db, CHAR_A, 2, TALENT_STONE, 1);
        insertMaterial(db, CHAR_A, 3, SHAPE_STONE, 2);
        insertMaterial(db, CHAR_A, 4, RESTORE_STONE, 1);
        insertMaterial(db, CHAR_A, 5, REROLL_STONE, 1);
        lifecycle.changePetShape(CHAR_A, PET_1, "Shape_Col_Alt");
        lifecycle.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Col_Target", 80, 100, "Shape_Target_Orig");

        try (Connection conn = db.open();
            PreparedStatement ps =
                conn.prepareStatement(
                    "INSERT INTO p9_explore_pet_binding(owner_character_id, pet_id, pet_serial, state) "
                        + "VALUES (?, ?, 0, 'ACTIVE')")) {
          ps.setInt(1, CHAR_A);
          ps.setString(2, "Pet_Col_Wolf");
          ps.executeUpdate();
        }

        Session sessionA = makeSession(CHAR_A, 50011, "OwnerA");
        long goldBefore = readGold(db, CHAR_A);
        PetInstance before = lifecycle.getPet(CHAR_A, PET_1).orElseThrow();

        Map<String, Object> r1 = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_EVOLVE_PET, P12PetTransformBridge.encodeEvolvePetRequest(PET_1));
        Map<String, Object> r2 = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(PET_1, PET_2));
        Map<String, Object> r3 = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Col_Blocked"));
        Map<String, Object> r4 = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(PET_1));
        Map<String, Object> r5 = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            P12PetTransformBridge.encodeChangePetStatPctRequest(PET_1));

        require(((Number) r1.get("Result")).intValue() == 1, "PROBE5 blocks evolve");
        require(((Number) r2.get("Result")).intValue() == 1, "PROBE5 blocks talent transfer");
        require(((Number) r3.get("Result")).intValue() == 1, "PROBE5 blocks change shape");
        require(((Number) r4.get("Result")).intValue() == 1, "PROBE5 blocks restore shape");
        require(((Number) r5.get("Result")).intValue() == 1, "PROBE5 blocks stat reroll");
        require(readGold(db, CHAR_A) == goldBefore, "PROBE5 zero gold deducted");
        require(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().equals(before), "PROBE5 zero pet mutation");

        // COMPLETED state and foreign owner ACTIVE row must not block CHAR_A
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("UPDATE p9_explore_pet_binding SET state = 'COMPLETED'");
          st.execute(
              "INSERT INTO p9_explore_pet_binding(owner_character_id, pet_id, pet_serial, state) "
                  + "VALUES (2002, 'Pet_Col_Wolf', 0, 'ACTIVE')");
        }
        Map<String, Object> unblocked = dispatchAndDecode(db, sessionA,
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(PET_1, "Shape_Col_Unblocked"));
        require(((Number) unblocked.get("Result")).intValue() == 0, "COMPLETED/other-owner does not block");
        require(
            "Shape_Col_Unblocked".equals(lifecycle.getPet(CHAR_A, PET_1).orElseThrow().shapeId()),
            "shape updated after expedition completed");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(probeDb);
      Files.deleteIfExists(Path.of(probeDb + "-wal"));
      Files.deleteIfExists(Path.of(probeDb + "-shm"));
    }
  }

  private static void assertOnlineRejected(Map<String, Object> reply, int op, String reason) {
    require(((Number) reply.get("Result")).intValue() == 1, reason + " rejected op=" + op);
    if (op == P12InventoryTransformService.OP_EVOLVE_PET) {
      require(((Number) reply.get("EvolveType")).intValue() == 0, reason + " EvolveType=0");
      require(((Number) reply.get("RdbSerial")).longValue() == 0L, reason + " RdbSerial=0");
    } else if (op == P12InventoryTransformService.OP_TRANSFER_PET_TALENT) {
      require(((Number) reply.get("InvenTab")).intValue() == 0, reason + " InvenTab=0");
      require(((Number) reply.get("SlotIndex")).intValue() == 0, reason + " SlotIndex=0");
    } else if (op == P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT) {
      require(((Number) reply.get("NewPercentage")).intValue() == 0, reason + " NewPercentage=0");
    }
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel,
      int characterId,
      int serial,
      String accountName,
      boolean villageEntry,
      double hp) {
    Session s = new Session("pet-bridge-online-" + characterId, channel, null);
    s.characterId(characterId);
    s.playerSerial(serial);
    s.account(accountName);
    s.villageEntry(villageEntry);
    s.combatPlayerHp(hp);
    return s;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (sequence & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static byte[] corruptEnvelopeCrc(byte[] enveloped) {
    byte[] copy = enveloped.clone();
    copy[copy.length - 1] ^= (byte) 0xFF;
    return copy;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CHECKSUM_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildChecksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void seedProbe5Schema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia) VALUES "
              + "(2001, 7001, 'OwnerA', 10000, 0), (2002, 7002, 'ForeignB', 10000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0, expire_time TEXT)");
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "owner_character_id INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "state TEXT NOT NULL)");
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
    Session s = new Session("pet-bridge-test-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(serial);
    s.account(accountName);
    return s;
  }

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia) VALUES "
              + "(2001, 7001, 'OwnerA', 10000, 0), (2002, 7002, 'ForeignB', 10000, 0)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0, expire_time TEXT)");
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + "character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + "pet_serial INTEGER NOT NULL PRIMARY KEY)");
    }
  }

  private static void insertPetInventoryRow(
      Database db, int characterId, long petSerial, int tab, int slotIndex) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, tab, slot_index, item_serial, item_serial_hi) "
            + "VALUES (?, 'Pet_Fox_Beta', 1, 0, ?, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slotIndex);
      ps.setInt(4, (int) (petSerial & 0xFFFFFFFFL));
      ps.setInt(5, (int) (petSerial >>> 32));
      ps.executeUpdate();
    }
  }

  private static void insertMaterial(
      Database db, int characterId, int slotIndex, String itemId, int stackCount) throws Exception {
    insertMaterialWithExpiry(db, characterId, slotIndex, itemId, stackCount, null);
  }

  private static void insertMaterialWithExpiry(
      Database db, int characterId, int slotIndex, String itemId, int stackCount, String expireTime)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped, tab, slot_index, expire_time) "
            + "VALUES (?, ?, ?, 0, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.setInt(3, stackCount);
      ps.setInt(4, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.setInt(5, slotIndex);
      ps.setString(6, expireTime);
      ps.executeUpdate();
    }
  }

  private static void deleteMaterial(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("DELETE FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
  }

  private static void bindPetToExpedition(
      Database db, int characterId, int slotIndex, long petSerial) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p9_explore_pet_binding(character_id, slot_index, pet_serial) VALUES (?, ?, ?)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setLong(3, petSerial);
      ps.executeUpdate();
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
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12PetTransformBridgeRegression failed: " + label);
    }
  }
}
