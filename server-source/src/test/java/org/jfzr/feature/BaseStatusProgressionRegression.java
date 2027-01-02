package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class BaseStatusProgressionRegression {
  private static final int CHAR_ID = 1001;
  private static final int OTHER_CHAR_ID = 2002;
  private static final long WEAPON_INSTANCE_ID = 5001L;

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("base-status-progression-reg");
    Path dbPath = tempRoot.resolve("stock.db");
    Path resourceRoot = tempRoot.resolve("Resource");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      writeXmlFixtures(resourceRoot);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        seedStockSchema(db);
        Session session = makeSession(CHAR_ID, "tester");

        verifyCatalogTierIsolation(db, session);
        verifyIndependentDdlAndInsufficientRollback(db, session);
        verifyIncreaseClosedLoopAndCap(db, session, resourceRoot);
        verifyOverrideClosedLoopAndConflictGuard(db, session, resourceRoot);
        verifyChangeCooldownAndWhitelist(db, session);
        verifyEquipmentTierBindingAndRejections(db, session);
        verifyConcurrentIncreaseCap(db, session);
        verifyNonOwnerAndMalformedRejected(db, session);
        verifyNonEquipmentEquippedAndExpiredRejected(db, session);
        verifyOnlineEnvelopeRoundTripAndRejection(db);
        verifyMalformedAndOverflowXmlFailClosed(db, session, tempRoot.resolve("MalformedResource"), resourceRoot);
        verifyExpiredAndInvalidMaterialOrStoneRejected(db, session);
        verifyInventorySyncOverridesAnd60812Push(tempRoot.resolve("SyncRun"), resourceRoot);
        verifyLegacySchemaWithoutExpireOrTab(tempRoot.resolve("LegacyRun"), resourceRoot);
        verifyConcurrentIncreaseNoOverDeduction(db, session);
        verifyCrossStatusResetCapAndSameStatusRejection(db, session);
        verifyMissingXmlFailClosed(db, session, tempRoot.resolve("EmptyResource"));
        verifyInventorySlotSyncAndWire60812(tempRoot.resolve("sync.db"), resourceRoot);
        verifyTownAliveCircuitBreakerAndBindingGuards(tempRoot.resolve("guard.db"), resourceRoot);
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("BaseStatusProgressionRegression PASS");
    } finally {
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
    }
  }

  private static void verifyCatalogTierIsolation(Database db, Session session) throws Exception {
    Map<String, Map<String, BaseStatusXmlCatalog.BaseStatusRule>> catalog =
        BaseStatusXmlCatalog.loadBaseStatusRules(db);
    Map<String, BaseStatusXmlCatalog.BaseStatusRule> lowTier = catalog.get("TIER_LOW");
    Map<String, BaseStatusXmlCatalog.BaseStatusRule> highTier = catalog.get("TIER_HIGH");
    check(lowTier != null && highTier != null, "Both TIER_LOW and TIER_HIGH must exist in catalog");
    BaseStatusXmlCatalog.BaseStatusRule lowStr = lowTier.get("STR");
    BaseStatusXmlCatalog.BaseStatusRule highStr = highTier.get("STR");
    check(lowStr != null && highStr != null, "Both tiers must keep independent STR rules");
    check(Math.abs(lowStr.initialValue() - 10.0f) < 0.001f && Math.abs(lowStr.maxValue() - 20.0f) < 0.001f,
        "TIER_LOW STR must not be overwritten by TIER_HIGH: " + lowStr);
    check(Math.abs(highStr.initialValue() - 100.0f) < 0.001f && Math.abs(highStr.maxValue() - 500.0f) < 0.001f,
        "TIER_HIGH STR must retain (100,500): " + highStr);
    check(!catalog.containsKey(""), "Blank outer Id must be rejected fail-closed");

    Map<String, Object> lowInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 20));
    check(asInt(lowInc.get("Result")) == 0, "TIER_LOW 0x3028 must succeed");
    check(Math.abs(((Number) lowInc.get("Value")).floatValue() - 15.0f) < 0.001f,
        "TIER_LOW first increase must be 15.0, got " + lowInc.get("Value"));

    Map<String, Object> highInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 21));
    check(asInt(highInc.get("Result")) == 0, "TIER_HIGH 0x3028 must succeed");
    check(Math.abs(((Number) highInc.get("Value")).floatValue() - 150.0f) < 0.001f,
        "TIER_HIGH first increase must be 150.0, got " + highInc.get("Value"));

    exec(db, "DELETE FROM p12_base_status_state WHERE instance_id IN (5020, 5021)");
    exec(db, "DELETE FROM equipment_instance_status WHERE instance_id IN (5020, 5021)");
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 5 WHERE id = 5002");
  }

  private static void verifyEquipmentTierBindingAndRejections(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 5 WHERE id = 5002");
    exec(db, "UPDATE character_inventory SET stack_count = 3 WHERE id = 5003");
    exec(db, "UPDATE character_inventory SET stack_count = 2 WHERE id = 5004");

    assertTargetRejectedAllOps(db, session, 5022L, 0, 22, "Plain equipment with NULL BaseStatusId");
    assertTargetRejectedAllOps(db, session, 5023L, 0, 23, "Plain equipment with blank BaseStatusId");

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long chgMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
    long highStrStoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5025");
    long highDexStoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5026");

    Map<String, Object> crossTierChange =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 20, "DEX"));
    check(asInt(crossTierChange.get("Result")) != 0,
        "TIER_LOW 0xEF6B targeting TIER_HIGH-only DEX must fail-closed");

    Map<String, Object> highValStone =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 20, 1, 25));
    check(asInt(highValStone.get("Result")) != 0,
        "TIER_LOW 0x3161 with high-tier STR stone (min=100 > tier max=20) must fail-closed");

    Map<String, Object> highStatStone =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 20, 1, 26));
    check(asInt(highStatStone.get("Result")) != 0,
        "TIER_LOW 0x3161 with TIER_HIGH-only DEX stone must fail-closed");

    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        "Cross-tier rejections must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatBefore,
        "Cross-tier change rejection must not consume change material");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5025") == highStrStoneBefore,
        "High-tier STR stone rejection must not consume stone");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5026") == highDexStoneBefore,
        "High-tier DEX stone rejection must not consume stone");
  }

  private static void verifyConcurrentIncreaseCap(Database db, Session session) throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 10 WHERE id = 5002");

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger failCount = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    start.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  Map<String, Object> reply =
                      dispatchDecode(
                          db,
                          session,
                          P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
                          increaseBody(0, 24));
                  if (asInt(reply.get("Result")) == 0) {
                    okCount.incrementAndGet();
                  } else {
                    failCount.incrementAndGet();
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    check(okCount.get() == 2 && failCount.get() == threads - 2,
        "Concurrent 0x3028 must allow exactly maxSteps=2 successes, got ok=" + okCount.get());
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5024") == 2L,
        "Concurrent 0x3028 must record increase_steps=2");
    check(queryLong(db, "SELECT CAST(current_value AS INTEGER) FROM p12_base_status_state WHERE instance_id = 5024") == 20L,
        "Concurrent 0x3028 final value must not exceed TIER_LOW maxValue=20");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 48000L,
        "Concurrent 0x3028 must deduct gold for exactly 2 successes");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == 8L,
        "Concurrent 0x3028 must deduct material for exactly 2 successes");
  }

  private static void verifyIndependentDdlAndInsufficientRollback(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 100 WHERE id = " + CHAR_ID);
    Map<String, Object> rejected =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(rejected.get("Result")) != 0, "Insufficient gold must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 100L,
        "Gold must roll back on rejection");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == 5L,
        "Material must roll back on rejection");
    check(queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_base_status_state'") == 1L,
        "Independent DDL must survive business rollback");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state") == 0L,
        "No state rows after rolled-back attempt");

    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
  }

  private static void verifyIncreaseClosedLoopAndCap(
      Database db, Session session, Path resourceRoot) throws Exception {
    long revBefore = queryRevision(db, CHAR_ID);
    Map<String, Object> r1 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r1.get("Result")) == 0, "First 0x3028 must succeed");
    check(Math.abs(((Number) r1.get("Value")).floatValue() - 15.0f) < 0.001f,
        "First 0x3028 Value expected 15.0, got " + r1.get("Value"));
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 49000L,
        "0x3028 must deduct 1000 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == 4L,
        "0x3028 must deduct 1 increase material");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND kind = 'BASE'") == 0L,
        "Must never write kind='BASE'");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND kind = 'STATUS' AND source = 'P12_BASE_STATUS' AND status_key = 'STR'") == 1L,
        "Must persist resolved final value as kind='STATUS' source='P12_BASE_STATUS'");

    verifyEquippedSnapshot(db, resourceRoot, "STR", 15.0f, null);
    check(queryRevision(db, CHAR_ID) > revBefore, "GearRevisionSchema trigger must bump p3_status_revision on equip");

    Map<String, Object> r2 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r2.get("Result")) == 0, "Second 0x3028 must succeed");
    check(Math.abs(((Number) r2.get("Value")).floatValue() - 20.0f) < 0.001f,
        "Second 0x3028 Value expected 20.0, got " + r2.get("Value"));

    long goldAtCap = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long matAtCap = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
    Map<String, Object> r3 =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(r3.get("Result")) != 0, "Third 0x3028 exceeding maxSteps=2 must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldAtCap,
        "Cap rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == matAtCap,
        "Cap rejection must not deduct material");
  }

  private static void verifyOverrideClosedLoopAndConflictGuard(
      Database db, Session session, Path resourceRoot) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> res =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2));
    check(asInt(res.get("Result")) == 0, "0x3161 override must succeed");
    check("INT".equals(res.get("StatusId")), "0x3161 StatusId expected INT, got " + res.get("StatusId"));
    check(Math.abs(((Number) res.get("Value")).floatValue() - 40.0f) < 0.001f,
        "0x3161 Value expected 40.0, got " + res.get("Value"));
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore - 1500L,
        "0x3161 must deduct 1500 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == 1L,
        "0x3161 must consume 1 override stone");

    verifyEquippedSnapshot(db, resourceRoot, "INT", 40.0f, "STR");

    exec(
        db,
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
            + "VALUES (5001, 'STATUS', 'VIT', 99.0, 'IDENTIFICATION')");
    long goldBeforeConflict = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> conflict =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 3));
    check(asInt(conflict.get("Result")) != 0,
        "Override colliding with foreign IDENTIFICATION status_key must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBeforeConflict,
        "Conflict rejection must roll back gold");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5001 AND status_key = 'VIT' AND source = 'IDENTIFICATION'") == 1L,
        "Foreign IDENTIFICATION row must remain intact");
  }

  private static void verifyChangeCooldownAndWhitelist(Database db, Session session)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> bad =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "HACK_STAT"));
    check(asInt(bad.get("Result")) != 0, "Non-whitelist BaseStatusId must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        "Non-whitelist rejection must not deduct gold");

    Map<String, Object> ok =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI"));
    check(asInt(ok.get("Result")) == 0, "Whitelisted 0xEF6B AGI must succeed");
    check("AGI".equals(ok.get("ChangedBaseStatusId")),
        "0xEF6B ChangedBaseStatusId expected AGI, got " + ok.get("ChangedBaseStatusId"));
    long blockExp = ((Number) ok.get("BlockExpiration")).longValue();
    check(blockExp > 0L, "0xEF6B BlockExpiration must be > 0, got " + blockExp);
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore - 2000L,
        "0xEF6B must deduct 2000 gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == 2L,
        "0xEF6B must deduct 1 change material");

    long goldAfterChange = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    Map<String, Object> onCooldown =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR"));
    check(asInt(onCooldown.get("Result")) != 0, "0xEF6B during cooldown must fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldAfterChange,
        "Cooldown rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == 2L,
        "Cooldown rejection must not deduct material");
  }

  private static void verifyCrossStatusResetCapAndSameStatusRejection(Database db, Session session)
      throws Exception {
    // 场景 A：跨量纲目录上界收紧与高量纲切低量纲重置初始值及步数
    Map<String, BaseStatusXmlCatalog.BaseStatusRule> mixedTier =
        BaseStatusXmlCatalog.loadBaseStatusRules(db).get("TIER_MIXED_SCALE");
    check(mixedTier != null, "TIER_MIXED_SCALE must exist in catalog");
    BaseStatusXmlCatalog.BaseStatusRule critRule = mixedTier.get("CRIT_RATE");
    BaseStatusXmlCatalog.BaseStatusRule atkRule = mixedTier.get("ATK");
    check(critRule != null && atkRule != null, "TIER_MIXED_SCALE must contain ATK and CRIT_RATE");
    check(Math.abs(critRule.maxValue() - 50.0f) < 0.001f,
        "Outer MaxValue=1000 must not widen CRIT_RATE maxValue beyond 50.0, got " + critRule.maxValue());
    check(Math.abs(atkRule.maxValue() - 1000.0f) < 0.001f,
        "ATK maxValue expected 1000.0, got " + atkRule.maxValue());

    exec(db, "UPDATE game_character SET gold = 100000 WHERE id = " + CHAR_ID);
    exec(
        db,
        "INSERT OR REPLACE INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
            + "VALUES (5002, 1001, 0, 10002, 'MAT_BASE_UP', 30, 0, 1)");
    exec(
        db,
        "INSERT OR REPLACE INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
            + "VALUES (5003, 1001, 1, 10003, 'MAT_BASE_CHG', 10, 0, 1)");

    Map<String, Object> toAtk =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 28, "ATK"));
    check(asInt(toAtk.get("Result")) == 0, "Initial 0xEF6B to ATK must succeed");
    check(Math.abs(queryDouble(db, "SELECT current_value FROM p12_base_status_state WHERE instance_id = 5028") - 500.0) < 0.001,
        "ATK initial current_value expected 500.0");

    // 清除冷却后由高量纲 ATK 切向低量纲 CRIT_RATE
    exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = 5028");
    Map<String, Object> toCrit =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 28, "CRIT_RATE"));
    check(asInt(toCrit.get("Result")) == 0, "Cross-status 0xEF6B ATK -> CRIT_RATE must succeed");
    check(Math.abs(queryDouble(db, "SELECT current_value FROM p12_base_status_state WHERE instance_id = 5028") - 10.0) < 0.001,
        "ATK -> CRIT_RATE must reset current_value to 10.0");
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5028") == 0L,
        "ATK -> CRIT_RATE must reset increase_steps to 0");
    check(Math.abs(queryDouble(db, "SELECT value FROM equipment_instance_status WHERE instance_id = 5028 AND kind = 'STATUS' AND status_key = 'CRIT_RATE'") - 10.0) < 0.001,
        "ATK -> CRIT_RATE must sync equipment_instance_status.value to 10.0");

    // 场景 B：低量纲升满 maxSteps 后反向切换不锁死，后续 0x3028 正常推进
    for (int i = 0; i < 8; i++) {
      Map<String, Object> inc =
          dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 28));
      check(asInt(inc.get("Result")) == 0, "CRIT_RATE 0x3028 step " + (i + 1) + " must succeed");
    }
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5028") == 8L,
        "CRIT_RATE must reach maxSteps=8");
    Map<String, Object> capReject =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 28));
    check(asInt(capReject.get("Result")) != 0, "CRIT_RATE 0x3028 beyond maxSteps=8 must fail-closed");

    exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = 5028");
    Map<String, Object> backToAtk =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 28, "ATK"));
    check(asInt(backToAtk.get("Result")) == 0, "Reverse 0xEF6B CRIT_RATE -> ATK must succeed");
    check(Math.abs(queryDouble(db, "SELECT current_value FROM p12_base_status_state WHERE instance_id = 5028") - 500.0) < 0.001,
        "Reverse CRIT_RATE -> ATK must reset current_value to 500.0");
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5028") == 0L,
        "Reverse CRIT_RATE -> ATK must reset increase_steps to 0");

    Map<String, Object> atkInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 28));
    check(asInt(atkInc.get("Result")) == 0, "0x3028 after reverse switch to ATK must succeed without step lock");
    check(Math.abs(((Number) atkInc.get("Value")).floatValue() - 505.0f) < 0.001f,
        "ATK first 0x3028 Value expected 505.0, got " + atkInc.get("Value"));
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5028") == 1L,
        "ATK increase_steps after first 0x3028 expected 1");

    // 场景 C：冷却结束后同词条重复切换被拒绝，且不扣金币/材料、不刷新冷却
    exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = 5028");
    long goldBeforeSame = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long matBeforeSame = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
    Map<String, Object> sameReject =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 28, "ATK"));
    check(asInt(sameReject.get("Result")) == 1, "Same-status 0xEF6B ATK -> ATK must return Result=1");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBeforeSame,
        "Same-status rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == matBeforeSame,
        "Same-status rejection must not deduct material");
    check(queryLong(db, "SELECT block_expiration_ms FROM p12_base_status_state WHERE instance_id = 5028") == 0L,
        "Same-status rejection must not refresh cooldown");
  }

  private static void verifyNonOwnerAndMalformedRejected(Database db, Session session)
      throws Exception {
    Session other = makeSession(OTHER_CHAR_ID, "intruder");

    Map<String, Object> nonOwner =
        dispatchDecode(db, other, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(nonOwner.get("Result")) != 0, "Non-owner equipment access must fail-closed");

    Map<String, Object> emptyInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, new byte[0]);
    Map<String, Object> truncOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, new byte[] {1, 2, 3});
    Map<String, Object> emptyChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, new byte[0]);
    check(asInt(emptyInc.get("Result")) != 0, "Empty 0x3028 must reject safely");
    check(asInt(truncOvr.get("Result")) != 0, "Truncated 0x3161 must reject safely");
    check(asInt(emptyChg.get("Result")) != 0, "Empty 0xEF6B must reject safely");
  }

  private static void verifyNonEquipmentEquippedAndExpiredRejected(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 5 WHERE id = 5002");
    exec(db, "UPDATE character_inventory SET stack_count = 3 WHERE id = 5003");
    exec(db, "UPDATE character_inventory SET stack_count = 2 WHERE id = 5004");
    exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = 1 WHERE id = 5011");
    exec(
        db,
        "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) "
            + "VALUES (1001, 'SUB_WEAPON', 3, 5011)");

    assertTargetRejectedAllOps(db, session, 5010L, 1, 10, "Consumable stack HP_Potion");
    assertTargetRejectedAllOps(db, session, 5011L, 0, 1, "Equipped weapon");
    assertTargetRejectedAllOps(db, session, 5012L, 0, 2, "Expired weapon");
    assertTargetRejectedAllOps(db, session, 5013L, 0, 3, "Stacked weapon");

    Map<String, Object> futureOk =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 4));
    check(asInt(futureOk.get("Result")) == 0, "Unexpired timed equipment must still succeed for 0x3028");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = 5014") == 1L,
        "Unexpired timed equipment must persist state");
  }

  private static void assertTargetRejectedAllOps(
      Database db, Session session, long instanceId, int tab, int slot, String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long upMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
    long chgMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
    long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004");

    Map<String, Object> rInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(tab, slot));
    Map<String, Object> rOvr =
        dispatchDecode(
            db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(tab, slot, 1, 2));
    Map<String, Object> rChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(tab, slot, "AGI"));

    check(asInt(rInc.get("Result")) != 0, label + " must be rejected by 0x3028");
    check(asInt(rOvr.get("Result")) != 0, label + " must be rejected by 0x3161");
    check(asInt(rChg.get("Result")) != 0, label + " must be rejected by 0xEF6B");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        label + " rejection must not deduct gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == upMatBefore,
        label + " rejection must not consume increase material");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatBefore,
        label + " rejection must not consume change material");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == stoneBefore,
        label + " rejection must not consume override stone");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_base_status_state WHERE instance_id = " + instanceId) == 0L,
        label + " must not write p12_base_status_state");
    check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = " + instanceId) == 0L,
        label + " must not write equipment_instance_status");
  }

  private static void verifyEquippedSnapshot(
      Database db, Path resourceRoot, String expectedKey, float expectedVal, String absentKey)
      throws Exception {
    exec(db, "UPDATE character_inventory SET equipped = 1, slot_index = -1 WHERE id = " + WEAPON_INSTANCE_ID);
    exec(
        db,
        "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id) "
            + "VALUES (1001, 'MAIN_WEAPON', 1, " + WEAPON_INSTANCE_ID + ")");
    try {
      EquipmentDao equipmentDao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot snapshot = equipmentDao.snapshot(CHAR_ID);
      check(snapshot.items().size() == 1, "Snapshot must load 1 equipped weapon without IllegalStateException");
      Float val = snapshot.items().get(0).status().get(expectedKey);
      check(val != null && Math.abs(val - expectedVal) < 0.001f,
          "Snapshot must reflect updated " + expectedKey + "=" + expectedVal + ", got " + val);
      if (absentKey != null) {
        check(snapshot.items().get(0).status().get(absentKey) == null,
            "Old P12_BASE_STATUS " + absentKey + " entry must be cleaned");
      }
    } finally {
      exec(db, "DELETE FROM character_equipment WHERE character_id = 1001 AND instance_id = " + WEAPON_INSTANCE_ID);
      exec(db, "UPDATE character_inventory SET equipped = 0, slot_index = 0 WHERE id = " + WEAPON_INSTANCE_ID);
    }
  }

  private static void verifyMalformedAndOverflowXmlFailClosed(
      Database db, Session session, Path malformedRoot, Path validRoot) throws Exception {
    Path itemUpper = malformedRoot.resolve("Common/Database/Item");
    Path itemLower = malformedRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);

    long overflowSeconds = Long.MAX_VALUE / 1000L + 1L;
    long nearMaxMs = Long.MAX_VALUE - 1000L;
    String badBaseXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="NEG_STEPS"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="-1"/><IncreaseGoldCost value="100"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/><IncreaseMaterialCount value="1"/>
            <CooldownSeconds value="60"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="OVERFLOW_INC_MAT"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/><IncreaseMaterialCount value="4294967296"/>
            <CooldownSeconds value="60"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="OVERFLOW_CHG_MAT"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/><IncreaseMaterialCount value="1"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/><ChangeMaterialCount value="4294967296"/>
            <CooldownSeconds value="60"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="BAD_NUMBER"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="abc"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <CooldownSeconds value="60"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="BAD_GOLD"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="not_a_number"/>
            <CooldownSeconds value="60"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="OVERFLOW_CD_SEC"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <CooldownSeconds value="%d"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="NEG_CD_MS"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <CooldownMs value="-5"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses><item><Id value="HUGE_CD_MS"/><ValueRange value="(10,50)"/></item></Statuses>
            <IncreaseStep value="5"/><MaxSteps value="2"/><IncreaseGoldCost value="100"/>
            <ChangeGoldCost value="200"/><ChangeMaterialItemId value="MAT_BASE_CHG"/><ChangeMaterialCount value="1"/>
            <CooldownMs value="%d"/>
          </item>
        </allm>
        """
            .formatted(overflowSeconds, nearMaxMs);
    Files.writeString(itemUpper.resolve("BaseStatusOptionInfo.xml"), badBaseXml);

    String badOverrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_OVERFLOW_CNT"/><StatusId value="HUGE_CD_MS"/>
            <ValueRange value="(10,50)"/><Value value="30"/><GoldCost value="100"/><MaterialCount value="4294967296"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_ZERO_CNT"/><StatusId value="HUGE_CD_MS"/>
            <ValueRange value="(10,50)"/><Value value="30"/><GoldCost value="100"/><MaterialCount value="0"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_BAD_VAL"/><StatusId value="HUGE_CD_MS"/>
            <ValueRange value="(10,50)"/><Value value="nan_str"/><GoldCost value="100"/><MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemLower.resolve("OverrideItemBaseStatusInfo.xml"), badOverrideXml);

    System.setProperty("jfzr.resourceRoot", malformedRoot.toString());
    try {
      Map<String, BaseStatusXmlCatalog.BaseStatusRule> baseRules =
          BaseStatusXmlCatalog.loadBaseStatusRules(db).getOrDefault("BASE_OPT_MAIN", Map.of());
      check(!baseRules.containsKey("NEG_STEPS"), "Negative MaxSteps must be rejected");
      check(!baseRules.containsKey("OVERFLOW_INC_MAT"), "Overflow IncreaseMaterialCount must be rejected");
      check(!baseRules.containsKey("OVERFLOW_CHG_MAT"), "Overflow ChangeMaterialCount must be rejected");
      check(!baseRules.containsKey("BAD_NUMBER"), "Malformed IncreaseStep must be rejected");
      check(!baseRules.containsKey("BAD_GOLD"), "Malformed GoldCost must be rejected");
      check(!baseRules.containsKey("OVERFLOW_CD_SEC"), "Overflow CooldownSeconds must be rejected");
      check(!baseRules.containsKey("NEG_CD_MS"), "Negative CooldownMs must be rejected");
      check(baseRules.containsKey("HUGE_CD_MS"), "Valid long CooldownMs parses before add-overflow guard");

      Map<String, BaseStatusXmlCatalog.OverrideRule> overrideRules =
          BaseStatusXmlCatalog.loadOverrideRules(db);
      check(overrideRules.isEmpty(), "All malformed/overflow OverrideRules must be rejected");

      exec(db, "UPDATE p12_base_status_state SET block_expiration_ms = 0 WHERE instance_id = 5001");
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
      long chgMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
      Map<String, Object> cdOverflow =
          dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "HUGE_CD_MS"));
      check(asInt(cdOverflow.get("Result")) != 0, "nowMs + cooldownMs overflow must fail-closed");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
          "Cooldown overflow rejection must not deduct gold");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatBefore,
          "Cooldown overflow rejection must not deduct material");
    } finally {
      System.setProperty("jfzr.resourceRoot", validRoot.toString());
    }
  }

  private static void verifyExpiredAndInvalidMaterialOrStoneRejected(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE p12_base_status_state SET increase_steps = 0, current_value = 10.0, base_status_id = 'STR', block_expiration_ms = 0 WHERE instance_id = 5001");
    exec(db, "DELETE FROM character_inventory WHERE id IN (5002, 5003, 5004, 5020, 5021, 5022, 5023, 5024, 5025)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, expire_time, tab) "
        + "VALUES (5020, 1001, 5, 10020, 'MAT_BASE_UP', 5, 0, '2000-01-01 00:00:00', 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, expire_time, tab) "
        + "VALUES (5021, 1001, 6, 10021, 'MAT_BASE_UP', 5, 0, 'not-a-timestamp', 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5022, 1001, 7, 10022, 'MAT_BASE_UP', 0, 0, 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5023, 1001, -1, 10023, 'MAT_BASE_UP', 5, 0, 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, expire_time, tab) "
        + "VALUES (5024, 1001, 8, 10024, 'STONE_INT_40', 2, 0, '2000-01-01 00:00:00', 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5025, 1001, 9, 10025, 'STONE_INT_40', 0, 0, 1)");

    Map<String, Object> badMatInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    check(asInt(badMatInc.get("Result")) != 0,
        "Expired/malformed/zero-stack/negative-slot material must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 50000L,
        "Invalid material rejection must roll back gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5020") == 5L,
        "Expired material row must remain untouched");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5023") == 5L,
        "Negative-slot material row must remain untouched");

    Map<String, Object> expStone =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 8));
    Map<String, Object> zeroStone =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 9));
    check(asInt(expStone.get("Result")) != 0, "Expired override stone must be rejected");
    check(asInt(zeroStone.get("Result")) != 0, "Zero-stack override stone must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 50000L,
        "Invalid override stone rejection must roll back gold");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5024") == 2L,
        "Expired override stone stack must remain untouched");

    exec(db, "DELETE FROM character_inventory WHERE id IN (5020, 5021, 5022, 5023, 5024, 5025)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5002, 1001, 0, 10002, 'MAT_BASE_UP', 5, 0, 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5003, 1001, 1, 10003, 'MAT_BASE_CHG', 3, 0, 1)");
    exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
        + "VALUES (5004, 1001, 2, 10004, 'STONE_INT_40', 2, 0, 1)");
  }

  private static void verifyInventorySyncOverridesAnd60812Push(Path syncRoot, Path validRoot)
      throws Exception {
    Path multiMatRoot = syncRoot.resolve("Resource");
    writeMultiMatXml(multiMatRoot);
    Path dbPath = syncRoot.resolve("sync.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resourceRoot", multiMatRoot.toString());
    System.setProperty("jfzr.resource.root", multiMatRoot.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext context = null;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      context = ctor.newInstance(ServerConfig.load(), db);
      long acctId = context.accounts().findOrCreate("sync_tester", "").id();
      var role = context.characters().create(acctId, 0, "SyncHero", 1);
      int syncCharId = Math.toIntExact(role.id());
      seedSyncSchema(db, syncCharId);
      Session session = new Session("sync-test", channel, Stage.GAME);
      session.account("sync_tester");
      session.accountId(acctId);
      session.selectCharacter(role);
      session.playerSerial(syncCharId);
      session.villageEntry(true);
      session.combatPlayerHp(100.0);
      context.sessions().claimAccountOwnership(session);

      // 1) Direct overrides check for multi-stack deduction (2 slots: tab=1 slot=4 depleted + tab=1 slot=5 decremented)
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Object> incOverrides = new LinkedHashMap<>();
      BaseStatusProgressionService.handleIncrease(
          dao,
          syncCharId,
          session,
          new Packet(
              P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0))),
          incOverrides);
      check(asInt(incOverrides.get("Result")) == 0, "Multi-stack 0x3028 must succeed");
      Object syncObj = incOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(syncObj instanceof List<?> list
          && list.equals(List.of(
              new P12StockSaveBridge.InventorySlotSync(1, 4, 0),
              new P12StockSaveBridge.InventorySlotSync(1, 5, 0))),
          "Multi-stack deduction must populate both mutated slots in STOCK_INVENTORY_SYNC_KEY, got " + syncObj);

      // 2) End-to-end P12WaveRouter.tryHandle -> 60812 push for 0x3028, 0x3161, 0xEF6B
      boolean handledInc = P12WaveRouter.tryHandle(
          context,
          session,
          new Packet(
              P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0))));
      check(handledInc, "P12WaveRouter.tryHandle must handle 0x3028");
      List<Packet> incPackets = drainChannel(channel);
      check(countOpcode(incPackets, 60812) >= 1, "0x3028 via P12WaveRouter must push 60812 inventory sync");

      boolean handledOvr = P12WaveRouter.tryHandle(
          context,
          session,
          new Packet(
              P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
              signedBody(
                  P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                  overrideSlotBody(0, 0, 1, 2))));
      check(handledOvr, "P12WaveRouter.tryHandle must handle 0x3161");
      List<Packet> ovrPackets = drainChannel(channel);
      check(countOpcode(ovrPackets, 60812) == 1, "0x3161 via P12WaveRouter must push 60812 for stone slot");

      boolean handledChg = P12WaveRouter.tryHandle(
          context,
          session,
          new Packet(
              P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
              signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI"))));
      check(handledChg, "P12WaveRouter.tryHandle must handle 0xEF6B");
      List<Packet> chgPackets = drainChannel(channel);
      check(countOpcode(chgPackets, 60812) == 1, "0xEF6B via P12WaveRouter must push 60812 for change material");

      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      channel.finishAndReleaseAll();
      if (context != null) {
        context.close();
      }
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
      if (prevRes == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevRes);
      }
      System.setProperty("jfzr.resourceRoot", validRoot.toString());
    }
  }

  private static void verifyLegacySchemaWithoutExpireOrTab(Path legacyRoot, Path validRoot)
      throws Exception {
    Files.createDirectories(legacyRoot);
    Path dbPath = legacyRoot.resolve("legacy.db");
    System.setProperty("jfzr.resourceRoot", validRoot.toString());
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
        st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
            + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, "
            + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, EquipInfo_EquipPart TEXT, EquipInfo_BaseStatusId TEXT)");
        st.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, "
            + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
        st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 0)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId) VALUES (1, 'WEAPON_TEST_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN')");
        st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_id, item_row_id, stack_count, equipped) VALUES (5001, 1001, 0, 'WEAPON_TEST_01', 1, 1, 0)");
        st.execute("INSERT INTO character_inventory(id, character_id, slot_index, item_id, item_row_id, stack_count, equipped) VALUES (5002, 1001, 3, 'MAT_BASE_UP', 2, 2, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_ID, "legacy");
      Map<String, Object> overrides = new LinkedHashMap<>();
      BaseStatusProgressionService.handleIncrease(
          dao, CHAR_ID, session, new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)), overrides);
      check(asInt(overrides.get("Result")) == 0, "Legacy schema without expire_time/tab must remain compatible");
      check(List.of(new P12StockSaveBridge.InventorySlotSync(0, 3, 0))
              .equals(overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "Legacy schema without tab column must default tab=0 in STOCK_INVENTORY_SYNC_KEY");
    }
  }

  private static void verifyConcurrentIncreaseNoOverDeduction(Database db, Session session)
      throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "DELETE FROM p12_base_status_state WHERE instance_id = 5001");
    exec(db, "UPDATE character_inventory SET stack_count = 2 WHERE id = 5002");

    int threads = 6;
    P12WaveStateDao dao = new P12WaveStateDao(db);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger successCount = new AtomicInteger();
    AtomicInteger syncSlotHits = new AtomicInteger();
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    go.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  Map<String, Object> overrides = new LinkedHashMap<>();
                  BaseStatusProgressionService.handleIncrease(
                      dao,
                      CHAR_ID,
                      session,
                      new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)),
                      overrides);
                  if (asInt(overrides.get("Result")) == 0) {
                    successCount.incrementAndGet();
                    if (overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY) instanceof List<?> slots
                        && !slots.isEmpty()) {
                      syncSlotHits.incrementAndGet();
                    }
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(successCount.get() == 2,
        "Concurrent 0x3028 with 2 materials must succeed exactly 2 times, got " + successCount.get());
    check(syncSlotHits.get() == 2,
        "Every concurrent 0x3028 success must emit STOCK_INVENTORY_SYNC_KEY, got " + syncSlotHits.get());
    check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id = 5002") == 0L,
        "Depleted material stack must be deleted without over-deduction");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == 48000L,
        "Concurrent 0x3028 must deduct exact gold for 2 successes");
    check(queryLong(db, "SELECT increase_steps FROM p12_base_status_state WHERE instance_id = 5001") == 2L,
        "increase_steps must match exact concurrent successes");
  }

  private static void writeMultiMatXml(Path resourceRoot) throws Exception {
    Path itemUpper = resourceRoot.resolve("Common/Database/Item");
    Path itemLower = resourceRoot.resolve("Common/Database/item");
    Files.createDirectories(itemUpper);
    Files.createDirectories(itemLower);
    Files.writeString(
        itemUpper.resolve("BaseStatusOptionInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
              <item><Id value="INT"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="50"/>
            <MaxSteps value="5"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="2"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """);
    Files.writeString(
        itemLower.resolve("OverrideItemBaseStatusInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_INT_40"/>
            <StatusId value="INT"/>
            <ValueRange value="(30,50)"/>
            <Value value="40"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """);
  }

  private static void seedSyncSchema(Database db, int syncCharId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, grade TEXT DEFAULT 'RARE', "
              + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, "
              + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT DEFAULT '', "
              + "InventoryTab TEXT, MaxStackCount INTEGER DEFAULT 99, MaxPossessionLimit INTEGER DEFAULT 0, "
              + "Grade TEXT DEFAULT 'NORMAL', EquipInfo_EquipPart TEXT DEFAULT '', "
              + "EquipInfo_MaxDurability REAL DEFAULT 100, ItemLevel INTEGER DEFAULT 1, "
              + "EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value REAL DEFAULT 0, "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, "
              + "name_key TEXT, name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT, "
              + "equip_category TEXT, equip_part TEXT, base_status_id TEXT, drop_model_category TEXT, "
              + "attack_power REAL, uid_lo INTEGER, uid_mid INTEGER, uid_hi INTEGER, src_file TEXT, note TEXT, "
              + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("UPDATE game_character SET gold = 50000, dia = 100 WHERE id = " + syncCharId);
      st.execute("INSERT OR REPLACE INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) VALUES (1, 'WEAPON_TEST_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', 100)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) VALUES (5001, " + syncCharId + ", 0, 0, 10001, 'WEAPON_TEST_01', 1, 1, 0, 0)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (5002, " + syncCharId + ", 1, 4, 10002, 'MAT_BASE_UP', 1, 0, 1)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (5006, " + syncCharId + ", 1, 5, 10006, 'MAT_BASE_UP', 5, 0, 1)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (5003, " + syncCharId + ", 1, 1, 10003, 'MAT_BASE_CHG', 2, 0, 1)");
      st.execute("INSERT OR REPLACE INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) VALUES (5004, " + syncCharId + ", 1, 2, 10004, 'STONE_INT_40', 2, 0, 1)");
    }
  }

  private static List<Packet> drainChannel(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        byte[] body = new byte[length - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int countOpcode(List<Packet> packets, int opcode) {
    int count = 0;
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  private static void verifyMissingXmlFailClosed(Database db, Session session, Path emptyDir)
      throws Exception {
    Files.createDirectories(emptyDir);
    System.setProperty("jfzr.resourceRoot", emptyDir.toString());
    exec(db, "UPDATE p12_base_status_state SET increase_steps = 0, block_expiration_ms = 0");
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);

    Map<String, Object> rInc =
        dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
    Map<String, Object> rOvr =
        dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2));
    Map<String, Object> rChg =
        dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR"));

    check(asInt(rInc.get("Result")) != 0, "Missing XML must fail-closed for 0x3028");
    check(asInt(rOvr.get("Result")) != 0, "Missing XML must fail-closed for 0x3161");
    check(asInt(rChg.get("Result")) != 0, "Missing XML must fail-closed for 0xEF6B");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        "Missing XML must not deduct gold");
  }

  private static void verifyOnlineEnvelopeRoundTripAndRejection(Database db) throws Exception {
    exec(db, "UPDATE game_character SET gold = 50000 WHERE id = " + CHAR_ID);
    exec(db, "UPDATE character_inventory SET stack_count = 10 WHERE id = 5002");
    exec(db, "UPDATE character_inventory SET stack_count = 10 WHERE id = 5003");
    exec(db, "UPDATE character_inventory SET stack_count = 10 WHERE id = 5004");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = makeOnlineSession(CHAR_ID, "tester", channel);

      byte[] incRaw = increaseBody(0, 27);
      byte[] incSigned = signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, incRaw);
      check(incSigned.length == 15, "Signed 0x3028 packet must be 15 bytes");
      Map<String, Object> incOk =
          dispatchDecode(db, online, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, incSigned);
      check(asInt(incOk.get("Result")) == 0, "Online signed 0x3028 must succeed");
      check(Math.abs(((Number) incOk.get("Value")).floatValue() - 15.0f) < 0.001f,
          "Online 0x3028 Value expected 15.0, got " + incOk.get("Value"));
      check("STR".equals(queryString(db, "SELECT base_status_id FROM p12_base_status_state WHERE instance_id = 5027")),
          "Online 0x3028 must persist STR state");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = 5027 AND kind = 'BASE'") == 0L,
          "Online 0x3028 must never write kind='BASE'");

      byte[] ovrSlotRaw = overrideSlotBody(0, 27, 1, 2);
      byte[] ovrSlotSigned = signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrSlotRaw);
      check(ovrSlotSigned.length == 21, "Signed slot 0x3161 packet must be 21 bytes");
      Map<String, Object> ovrSlotOk =
          dispatchDecode(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrSlotSigned);
      check(asInt(ovrSlotOk.get("Result")) == 0, "Online signed slot 0x3161 must succeed");
      check("INT".equals(ovrSlotOk.get("StatusId")), "Online slot 0x3161 StatusId expected INT");

      byte[] ovrWideRaw = overrideWideStringBody(0, 27, "STONE_INT_40");
      byte[] ovrWideSigned = signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrWideRaw);
      Map<String, Object> ovrWideOk =
          dispatchDecode(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrWideSigned);
      check(asInt(ovrWideOk.get("Result")) == 0, "Online signed wide-string 0x3161 must succeed");
      check("INT".equals(ovrWideOk.get("StatusId")), "Online wide-string 0x3161 StatusId expected INT");

      byte[] chgRaw = changeBody(0, 27, "AGI");
      byte[] chgSigned = signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, chgRaw);
      Map<String, Object> chgOk =
          dispatchDecode(db, online, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, chgSigned);
      check(asInt(chgOk.get("Result")) == 0, "Online signed 0xEF6B must succeed");
      check("AGI".equals(chgOk.get("ChangedBaseStatusId")), "Online 0xEF6B ChangedBaseStatusId expected AGI");

      exec(db, "UPDATE p12_base_status_state SET increase_steps = 0, block_expiration_ms = 0 WHERE instance_id = 5027");
      long goldSnap = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
      long upMatSnap = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
      long chgMatSnap = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
      long stoneSnap = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004");
      long updatedAtSnap = queryLong(db, "SELECT updated_at FROM p12_base_status_state WHERE instance_id = 5027");

      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, incRaw, "Bare 0x3028");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, tamperLastByte(incSigned), "Tampered 0x3028");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrSlotRaw, "Bare slot 0x3161");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, tamperLastByte(ovrSlotSigned), "Tampered slot 0x3161");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrWideRaw, "Bare wide 0x3161");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, tamperLastByte(ovrWideSigned), "Tampered wide 0x3161");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, chgRaw, "Bare 0xEF6B");
      assertOnlineEnvelopeRejected(db, online, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, tamperLastByte(chgSigned), "Tampered 0xEF6B");

      check(queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldSnap,
          "Rejected online envelope must not mutate gold");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == upMatSnap,
          "Rejected online envelope must not mutate increase material");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatSnap,
          "Rejected online envelope must not mutate change material");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == stoneSnap,
          "Rejected online envelope must not mutate override stone");
      check(queryLong(db, "SELECT updated_at FROM p12_base_status_state WHERE instance_id = 5027") == updatedAtSnap,
          "Rejected online envelope must not mutate p12_base_status_state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertOnlineEnvelopeRejected(
      Database db, Session online, int opcode, byte[] body, String label) {
    Map<String, Object> reply = dispatchDecode(db, online, opcode, body);
    check(asInt(reply.get("Result")) == 1, label + " must fail-closed with Result=1");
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
            <Id value="BASE_OPT_MAIN"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
              <item><Id value="INT"/><ValueRange value="(12,60)"/></item>
              <item><Id value="VIT"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="50"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="TIER_LOW"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,20)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="20"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="TIER_HIGH"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(100,500)"/></item>
              <item><Id value="DEX"/><ValueRange value="(120,600)"/></item>
            </Statuses>
            <IncreaseStep value="50"/>
            <MaxValue value="500"/>
            <MaxSteps value="3"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="TIER_MIXED_SCALE"/>
            <Statuses>
              <item><Id value="ATK"/><ValueRange value="(500,1000)"/></item>
              <item><Id value="CRIT_RATE"/><ValueRange value="(10,50)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="1000"/>
            <MaxSteps value="8"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(999,9999)"/></item>
            </Statuses>
            <IncreaseStep value="100"/>
            <MaxValue value="9999"/>
            <MaxSteps value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemUpper.resolve("BaseStatusOptionInfo.xml"), baseXml);

    String overrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_INT_40"/>
            <StatusId value="INT"/>
            <ValueRange value="(30,50)"/>
            <Value value="40"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_VIT_35"/>
            <StatusId value="VIT"/>
            <ValueRange value="(20,40)"/>
            <Value value="35"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_STR_HIGH"/>
            <StatusId value="STR"/>
            <ValueRange value="(100,200)"/>
            <Value value="150"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_DEX_HIGH"/>
            <StatusId value="DEX"/>
            <ValueRange value="(120,300)"/>
            <Value value="200"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemLower.resolve("OverrideItemBaseStatusInfo.xml"), overrideXml);
  }

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, grade TEXT DEFAULT 'RARE', "
              + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, "
              + "equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, "
              + "item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, "
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, "
              + "EquipInfo_MaxDurability TEXT)");
      st.execute(
          "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL)");
      st.execute(
          "CREATE TABLE equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, "
              + "factor REAL NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute(
          "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE character_skill(character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE guild_member(character_id INTEGER NOT NULL, guild_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1)");

      GearRevisionSchema.schema(conn);
      GearRevisionSchema.revisions(conn);

      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 100)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (2002, 50000, 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (1, 'WEAPON_TEST_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart) "
              + "VALUES (2, 'HP_Potion', 'CONSUME_TAB', '')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (3, 'WEAPON_EQUIPPED_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (4, 'WEAPON_EXPIRED_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (5, 'WEAPON_FUTURE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (6, 'WEAPON_TIER_LOW_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_LOW', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (7, 'WEAPON_TIER_HIGH_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_HIGH', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (8, 'WEAPON_NO_BASE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', NULL, '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (9, 'WEAPON_EMPTY_BASE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (10, 'WEAPON_ONLINE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (11, 'WEAPON_MIXED_SCALE_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'TIER_MIXED_SCALE', '100')");
      st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade) VALUES (1, 'WEAPON_TEST_01', 60, 'RARE')");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5001, 1001, 0, 10001, 'WEAPON_TEST_01', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5010, 1001, 10, 10010, 'HP_Potion', 2, 99, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5011, 1001, 1, 10011, 'WEAPON_EQUIPPED_01', 3, 1, 1, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, expire_time, tab) "
              + "VALUES (5012, 1001, 2, 10012, 'WEAPON_EXPIRED_01', 4, 1, 0, '2000-01-01 00:00:00', 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5013, 1001, 3, 10013, 'WEAPON_TEST_01', 1, 2, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, expire_time, tab) "
              + "VALUES (5014, 1001, 4, 10014, 'WEAPON_FUTURE_01', 5, 1, 0, '2099-01-01 00:00:00', 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5020, 1001, 20, 10020, 'WEAPON_TIER_LOW_01', 6, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5021, 1001, 21, 10021, 'WEAPON_TIER_HIGH_01', 7, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5022, 1001, 22, 10022, 'WEAPON_NO_BASE_01', 8, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5023, 1001, 23, 10023, 'WEAPON_EMPTY_BASE_01', 9, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5024, 1001, 24, 10024, 'WEAPON_TIER_LOW_01', 6, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5027, 1001, 27, 10027, 'WEAPON_ONLINE_01', 10, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5028, 1001, 28, 10028, 'WEAPON_MIXED_SCALE_01', 11, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5002, 1001, 0, 10002, 'MAT_BASE_UP', 5, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5003, 1001, 1, 10003, 'MAT_BASE_CHG', 3, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5004, 1001, 2, 10004, 'STONE_INT_40', 2, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5005, 1001, 3, 10005, 'STONE_VIT_35', 1, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5025, 1001, 25, 10025, 'STONE_STR_HIGH', 2, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5026, 1001, 26, 10026, 'STONE_DEX_HIGH', 2, 0, 1)");
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("base-status-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    return session;
  }

  private static Session makeOnlineSession(
      int characterId, String account, EmbeddedChannel channel) {
    Session session = new Session("base-status-online-" + characterId, channel, null);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    return session;
  }

  private static byte[] overrideWideStringBody(int targetTab, int targetSlot, String stoneItemId) {
    return new PacketWriter()
        .u32(0)
        .u16(1)
        .u32(targetTab)
        .u16(targetSlot)
        .bytes(RoleListBuilder.wstr(stoneItemId))
        .toByteArray();
  }

  private static byte[] signedBody(int opcode, byte[] payload) {
    byte[] wire = Arrays.copyOf(payload, payload.length + 3);
    byte[] frame =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + wire.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode)
            .bytes(payload)
            .u8(0)
            .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
        crc = ((crc << 1) ^ poly) & 0xFFFF;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return wire;
  }

  private static byte[] tamperLastByte(byte[] signed) {
    byte[] bad = Arrays.copyOf(signed, signed.length);
    bad[bad.length - 1] ^= (byte) 0xFF;
    return bad;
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
    check(handled && sink.size() == 1, "Expected 1 reply for opcode 0x" + Integer.toHexString(opcode));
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

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static double queryDouble(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getDouble(1) : Double.NaN;
    }
  }

  private static long queryRevision(Database db, int characterId) throws Exception {
    long rev = queryLong(db, "SELECT revision FROM p3_status_revision WHERE character_id = " + characterId);
    return Math.max(0L, rev);
  }

  private static int asInt(Object value) {
    return ((Number) value).intValue();
  }

  private static void verifyInventorySlotSyncAndWire60812(Path dbPath, Path resourceRoot)
      throws Exception {
    Path syncResourceRoot = dbPath.getParent().resolve("sync-resources");
    writeXmlFixtures(syncResourceRoot);
    Path baseXmlPath = syncResourceRoot.resolve("Common/Database/Item/BaseStatusOptionInfo.xml");
    String updatedXml = Files.readString(baseXmlPath)
        .replaceFirst("<ChangeMaterialCount value=\"1\"/>", "<ChangeMaterialCount value=\"2\"/>");
    Files.writeString(baseXmlPath, updatedXml);
    System.setProperty("jfzr.resourceRoot", syncResourceRoot.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        GameContext ctx = openGameContext(dbPath, db)) {
      try {
        seedStockSchema(db);
        exec(db, "DROP TABLE game_character");
        exec(db, "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
            + "name TEXT DEFAULT 'tester', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
            + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
            + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
            + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
            + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
            + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
            + "updated_at TEXT)");
        exec(db, "INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 100)");
        exec(db, "ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
        exec(db, "ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER");
        exec(db, "UPDATE character_inventory SET stack_count = 1 WHERE id = 5003");
        exec(db, "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
            + "VALUES (5006, 1001, 6, 10006, 'MAT_BASE_CHG', 2, 0, 1)");
        Session online = new Session("base-online-1001", channel, Stage.GAME);
        online.characterId(CHAR_ID);
        online.playerSerial(CHAR_ID);
        online.account("tester");
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        ctx.sessions().claimAccountOwnership(online);

        // 1. 0x3028 increase: partial deduction at (tab=1, slot=0: 5 -> 4)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_INCREASE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)))),
            "online 0x3028 tryHandle succeeds");
        List<Packet> incInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(incInv.size() == 1, "0x3028 emits 1 60812 frame");
        assertSlotSync60812(incInv.get(0), 1, 0, 4);

        // 2. 0x3161 override by slot: partial deduction at (tab=1, slot=2: 2 -> 1)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2)))),
            "online 0x3161 slot override tryHandle succeeds");
        List<Packet> ovSlotInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(ovSlotInv.size() == 1, "0x3161 slot override emits 1 60812 frame");
        assertSlotSync60812(ovSlotInv.get(0), 1, 2, 1);

        // 3. 0x3161 override by itemId: full depletion at (tab=1, slot=3: 1 -> deleted)
        byte[] overrideById = new PacketWriter()
            .u32(0).u16(1).u32(0).u16(0).bytes(RoleListBuilder.wstr("STONE_VIT_35")).toByteArray();
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideById))),
            "online 0x3161 itemId override tryHandle succeeds");
        List<Packet> ovIdInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(ovIdInv.size() == 1, "0x3161 itemId override emits 1 60812 empty frame");
        assertSlotSync60812(ovIdInv.get(0), 1, 3, 0);

        // 4. 0xEF6B change: cross-slot deduction (tab=1, slot=1: 1->deleted, tab=1, slot=6: 2->1)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "STR")))),
            "online 0xEF6B cross-slot tryHandle succeeds");
        List<Packet> chgInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(chgInv.size() == 2, "0xEF6B cross-slot emits 2 60812 frames");
        assertSlotSync60812(chgInv.get(0), 1, 1, 0);
        assertSlotSync60812(chgInv.get(1), 1, 6, 1);

        // 5. Cooldown rejection emits no STOCK_INVENTORY_SYNC_KEY and zero 60812 frames
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Map<String, Object> failOverrides = new LinkedHashMap<>();
        BaseStatusProgressionService.handleChange(
            dao, CHAR_ID, online,
            new Packet(
                P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "INT"))),
            failOverrides);
        check(Integer.valueOf(1).equals(failOverrides.get("Result")), "cooldown 0xEF6B fails");
        check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "failed 0xEF6B omits STOCK_INVENTORY_SYNC_KEY");
        drainPackets(channel);
        P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
                signedBody(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "INT"))));
        check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
            "failed 0xEF6B emits zero 60812 frames");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTownAliveCircuitBreakerAndBindingGuards(
      Path dbPath, Path resourceRoot) throws Exception {
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedStockSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);

        byte[] incSigned =
            signedBody(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0));
        byte[] ovrSigned =
            signedBody(
                P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                overrideSlotBody(0, 0, 1, 2));
        byte[] chgSigned =
            signedBody(
                P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI"));

        // 1) Online non-town (villageEntry = false, combatPlayerHp = 100.0)
        Session nonTown = makeOnlineSession(CHAR_ID, "tester", channel);
        nonTown.villageEntry(false);
        assertAllThreeOpsRejectedWithoutSideEffects(
            db, dao, CHAR_ID, nonTown, incSigned, ovrSigned, chgSigned, true, "online non-town");

        // 2) Online dead (combatPlayerHp = 0.0 and -1.0)
        Session deadZero = makeOnlineSession(CHAR_ID, "tester", channel);
        deadZero.combatPlayerHp(0.0);
        assertAllThreeOpsRejectedWithoutSideEffects(
            db, dao, CHAR_ID, deadZero, incSigned, ovrSigned, chgSigned, true, "online dead hp=0");

        Session deadNeg = makeOnlineSession(CHAR_ID, "tester", channel);
        deadNeg.combatPlayerHp(-1.0);
        assertAllThreeOpsRejectedWithoutSideEffects(
            db, dao, CHAR_ID, deadNeg, incSigned, ovrSigned, chgSigned, true, "online dead hp=-1");

        // 3) Circuit breaker disabled (jfzr.p12.stockSync = false)
        String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
        try {
          Session onlineTownAlive = makeOnlineSession(CHAR_ID, "tester", channel);
          assertAllThreeOpsRejectedWithoutSideEffects(
              db,
              dao,
              CHAR_ID,
              onlineTownAlive,
              incSigned,
              ovrSigned,
              chgSigned,
              true,
              "circuit breaker disabled (online)");

          Session offline = makeSession(CHAR_ID, "tester");
          assertAllThreeOpsRejectedWithoutSideEffects(
              db,
              dao,
              CHAR_ID,
              offline,
              increaseBody(0, 0),
              overrideSlotBody(0, 0, 1, 2),
              changeBody(0, 0, "AGI"),
              true,
              "circuit breaker disabled (offline)");
        } finally {
          if (prevStockSync == null) {
            System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
          } else {
            System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
          }
        }

        // 4) Session characterId mismatch (session bound to OTHER_CHAR_ID, service called with CHAR_ID)
        Session mismatchedOnline = makeOnlineSession(OTHER_CHAR_ID, "other", channel);
        assertAllThreeOpsRejectedWithoutSideEffects(
            db,
            dao,
            CHAR_ID,
            mismatchedOnline,
            incSigned,
            ovrSigned,
            chgSigned,
            false,
            "session character mismatch (online)");

        Session mismatchedOffline = makeSession(OTHER_CHAR_ID, "other");
        assertAllThreeOpsRejectedWithoutSideEffects(
            db,
            dao,
            CHAR_ID,
            mismatchedOffline,
            increaseBody(0, 0),
            overrideSlotBody(0, 0, 1, 2),
            changeBody(0, 0, "AGI"),
            false,
            "session character mismatch (offline)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertAllThreeOpsRejectedWithoutSideEffects(
      Database db,
      P12WaveStateDao dao,
      int characterId,
      Session session,
      byte[] incBody,
      byte[] ovrBody,
      byte[] chgBody,
      boolean checkRouterDispatch,
      String label)
      throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID);
    long incMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002");
    long chgMatBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003");
    long stoneBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004");

    if (checkRouterDispatch) {
      Map<String, Object> rInc =
          dispatchDecode(db, session, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, incBody);
      Map<String, Object> rOvr =
          dispatchDecode(db, session, P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrBody);
      Map<String, Object> rChg =
          dispatchDecode(db, session, P12InventoryTransformService.OP_CHANGE_BASE_STATUS, chgBody);
      check(asInt(rInc.get("Result")) == 1, label + " router 0x3028 must return Result=1");
      check(asInt(rOvr.get("Result")) == 1, label + " router 0x3161 must return Result=1");
      check(asInt(rChg.get("Result")) == 1, label + " router 0xEF6B must return Result=1");
    }

    Map<String, Object> dInc = new LinkedHashMap<>();
    BaseStatusProgressionService.handleIncrease(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, incBody),
        dInc);
    check(Integer.valueOf(1).equals(dInc.get("Result")), label + " service 0x3028 must return Result=1");

    Map<String, Object> dOvr = new LinkedHashMap<>();
    BaseStatusProgressionService.handleOverride(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, ovrBody),
        dOvr);
    check(Integer.valueOf(1).equals(dOvr.get("Result")), label + " service 0x3161 must return Result=1");

    Map<String, Object> dChg = new LinkedHashMap<>();
    BaseStatusProgressionService.handleChange(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, chgBody),
        dChg);
    check(Integer.valueOf(1).equals(dChg.get("Result")), label + " service 0xEF6B must return Result=1");

    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'p12_base_status_state'")
            == 0L,
        label + " must not execute ensureBaseStatusSchema DDL");
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id = " + CHAR_ID) == goldBefore,
        label + " must not deduct gold");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5002") == incMatBefore,
        label + " must not deduct increase material");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5003") == chgMatBefore,
        label + " must not deduct change material");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id = 5004") == stoneBefore,
        label + " must not deduct override stone");
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER, quest_id TEXT, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER)");
    }
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static void assertSlotSync60812(Packet packet, int expectedTab, int expectedSlot, int expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    check(((Number) decoded.get("TabIndex")).intValue() == expectedTab, "60812 TabIndex=" + expectedTab);
    check(((Number) decoded.get("SlotIndex")).intValue() == expectedSlot, "60812 SlotIndex=" + expectedSlot);
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot ItemHash=0");
    } else {
      check(((Number) itemInfo.get("StackCount")).intValue() == expectedStack, "60812 StackCount=" + expectedStack);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
