/* 【模块职责】验证 0x5722 装备槽解锁的静态校验、外部配置 fail-closed、原子扣费与权威表生效。
 * 【上游入口与下游输出】通过 P12WaveRouter 驱动 EquipSlotUnlockService，并交叉检验 EquipmentActionDao 与 QuestEquipUnlockSnapshot。
 * 【线程模型与不变量】每个测试独占临时 SQLite 库与临时资源目录；并发竞态下仅允许一次成功且 WAL 零错误。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.feature.EquipSlotUnlockRegression 运行全部正反例与并发校验。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestEquipUnlockSnapshot;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EquipSlotUnlockRegression {
  private static final int CHAR_ID = 8101;
  private static final int VALIDATION_CHAR_ID = 8102;
  private static final String BELT_TICKET = "Item_Belt_Unlock_Ticket";
  private static final String BELTACC_TICKET = "Item_BeltAcc_Unlock_Ticket";
  private static int assertions;

  private EquipSlotUnlockRegression() {}

  public static void main(String[] args) throws Exception {
    String previousDir = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    String previousCamelRoot =
        System.getProperty(EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP);
    String previousDotRoot = System.getProperty(EquipSlotUnlockService.RESOURCE_ROOT_DOT_PROP);
    Path tempDir = Files.createTempDirectory("jfzr-equip-slot-unlock-");
    Path resourceDir = tempDir.resolve("resources");
    Path emptyResourceDir = tempDir.resolve("empty-resources");
    Files.createDirectories(resourceDir);
    Files.createDirectories(emptyResourceDir);
    Path dbPath = tempDir.resolve("stock-unlock.db");
    Path isolatedDbPath = tempDir.resolve("isolated-live.db");
    try {
      verifyStockUnlockLifecycle(dbPath, resourceDir, emptyResourceDir);
      verifyProductionResourceRootFallbacks(tempDir, emptyResourceDir);
      verifyLiveSessionEnvelopeEnforcement(tempDir, resourceDir);
      verifyEntryGuardsTownAliveStockSwitchAndCrossChar(tempDir, resourceDir);
      verifyLiveSessionMissingTablesFailClosed(isolatedDbPath);
      verifyInventorySlotSyncAndWire60812(tempDir.resolve("sync-unlock.db"), resourceDir);
      System.out.println(
          "{\"equipSlotUnlockAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, previousDir);
      restoreProperty(EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP, previousCamelRoot);
      restoreProperty(EquipSlotUnlockService.RESOURCE_ROOT_DOT_PROP, previousDotRoot);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyStockUnlockLifecycle(
      Path dbPath, Path resourceDir, Path emptyResourceDir) throws Exception {
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedStockDatabase(db);
        Session session = makeSession(CHAR_ID, null);

        verifyMissingConfigFailClosed(db, engine, session, emptyResourceDir);
        writeExternalCostConfig(resourceDir);
        clearResourceProperties();
        System.setProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, resourceDir.toString());

        verifyInsufficientResourcesRollbackAndDdlSurvival(db, engine, session);
        verifyLockedBeforeUnlock(db);
        verifyPositiveUnlockAndVisibility(db, engine, session);
        verifyDuplicateAndInvalidSlotRejections(db, engine, session);
        verifyConcurrentUnlockRace(db, engine, session);
        verifyGoldSyncOverrideFlag(db, engine, session);
        verifyExpiredNegativeSlotAndInventorySync(db, engine);
        check(engine.errors() == 0, "SqliteWriteBatchEngine must record zero errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyMissingConfigFailClosed(
      Database db, SqliteWriteBatchEngine engine, Session session, Path emptyResourceDir)
      throws Exception {
    clearResourceProperties();
    System.setProperty(
        EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP, emptyResourceDir.toString());
    Map<String, Object> reply = sendUnlock(db, engine, session, 0, 20);
    check(intField(reply, "Result") != 0, "Missing external config must fail closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 10000L,
        "Missing config must not deduct gold");
    check(countUnlocks(db, CHAR_ID, "BELT") == 0, "Missing config must not insert unlock");
  }

  private static void verifyInsufficientResourcesRollbackAndDdlSurvival(
      Database db, SqliteWriteBatchEngine engine, Session session) throws Exception {
    // Gold is 10000 < 50000; first stock access commits p12_equip_slot_unlock_audit DDL independently.
    Map<String, Object> lowGold = sendUnlock(db, engine, session, 0, 20);
    check(intField(lowGold, "Result") != 0, "Insufficient gold must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 10000L,
        "Gold unchanged on insufficient gold");
    check(countTickets(db, CHAR_ID, BELT_TICKET) == 2, "Tickets unchanged on insufficient gold");

    // Top up gold to 200000, drop tickets to 1 (< 2): gold deduction must roll back atomically.
    execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
    execSql(db, "DELETE FROM character_inventory WHERE id = 202");
    Map<String, Object> lowTickets = sendUnlock(db, engine, session, 0, 20);
    check(intField(lowTickets, "Result") != 0, "Insufficient tickets must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 200000L,
        "Gold deduction must roll back when ticket deduction fails");
    check(countTickets(db, CHAR_ID, BELT_TICKET) == 1, "Ticket stack unchanged on rollback");
    check(countUnlocks(db, CHAR_ID, "BELT") == 0, "Unlock table unchanged on rollback");

    // Restore tickets to 3 (1 + 2), lower level to 39 (< 40): level check must reject.
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(202," + CHAR_ID + ",11,11,9002,'" + BELT_TICKET + "',10,2,0,0)");
    execSql(db, "UPDATE game_character SET level = 39 WHERE id = " + CHAR_ID);
    Map<String, Object> lowLevel = sendUnlock(db, engine, session, 0, 20);
    check(intField(lowLevel, "Result") != 0, "Level below requirement must be rejected");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 200000L,
        "Gold unchanged on low level rejection");
    execSql(db, "UPDATE game_character SET level = 60 WHERE id = " + CHAR_ID);
  }

  private static void verifyLockedBeforeUnlock(Database db) {
    EquipmentActionDao equipDao = new EquipmentActionDao(db);
    boolean lockedRejected = false;
    try {
      equipDao.change(CHAR_ID, new EquipmentActionCodec.Request("BASIC", 20, "EQUIPMENT_TAB", 0), true);
    } catch (IllegalStateException expected) {
      Throwable cause = expected.getCause();
      lockedRejected =
          cause instanceof IllegalArgumentException
              && cause.getMessage() != null
              && cause.getMessage().contains("Equipment slot is locked");
    }
    check(lockedRejected, "EquipmentActionDao must reject equipping locked BELT slot before unlock");
  }

  private static void verifyPositiveUnlockAndVisibility(
      Database db, SqliteWriteBatchEngine engine, Session session) throws Exception {
    Map<String, Object> reply = sendUnlock(db, engine, session, 0, 20);
    check(intField(reply, "Result") == 0, "Valid BELT unlock must succeed with Result=0");
    check(intField(reply, "TabIndex") == 0 && intField(reply, "SlotIndex") == 20,
        "Reply must echo TabIndex=0 and SlotIndex=20");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 150000L,
        "Gold must be deducted atomically (200000 -> 150000)");
    check(countTickets(db, CHAR_ID, BELT_TICKET) == 1,
        "Tickets must be deducted across stacks (3 -> 1)");
    check(countUnlocks(db, CHAR_ID, "BELT") == 1,
        "Authoritative character_quest_equip_unlock must contain BELT");
    check(
        queryLong(
                db,
                "SELECT gold_cost FROM p12_equip_slot_unlock_audit WHERE character_id="
                    + CHAR_ID
                    + " AND equip_part='BELT'")
            == 50000L,
        "Audit row must persist after prior business rejections");

    // Verify EquipmentActionDao now allows equipping BELT.
    EquipmentActionDao equipDao = new EquipmentActionDao(db);
    EquipmentActionDao.Change change =
        equipDao.change(CHAR_ID, new EquipmentActionCodec.Request("BASIC", 20, "EQUIPMENT_TAB", 0), true);
    check(change.equippedInstance() == 101L, "EquipmentActionDao must allow equipping unlocked BELT");

    // Verify login snapshot 0x3D6C includes slot 20.
    Map<String, Integer> unlocked = new QuestAuxiliaryDao(db).unlocked(CHAR_ID);
    check(Integer.valueOf(20).equals(unlocked.get("BELT")), "QuestAuxiliaryDao must return BELT=20");
    byte[] baseFrame = buildDynamicFrame();
    byte[] merged = QuestEquipUnlockSnapshot.merge(baseFrame, unlocked.values());
    Map<Integer, List<Integer>> snapshotSlots = QuestEquipUnlockSnapshot.read(merged);
    check(snapshotSlots.getOrDefault(0, List.of()).contains(20),
        "QuestEquipUnlockSnapshot.merge must include unlocked slot 20 on tab 0");
  }

  private static void verifyDuplicateAndInvalidSlotRejections(
      Database db, SqliteWriteBatchEngine engine, Session session) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID);
    int ticketsBefore = countTickets(db, CHAR_ID, BELT_TICKET);

    check(intField(sendUnlock(db, engine, session, 0, 20), "Result") != 0,
        "Duplicate BELT unlock must be rejected");
    check(intField(sendUnlock(db, engine, session, 0, 0), "Result") != 0,
        "Default-open MAIN_WEAPON slot (0,0) must be rejected");
    check(intField(sendUnlock(db, engine, session, 0, 9), "Result") != 0,
        "Disabled slot (0,9) must be rejected");
    check(intField(sendUnlock(db, engine, session, 3, 7), "Result") != 0,
        "Out-of-bounds slot (3,7) must be rejected in stock DB");

    // Short malformed payload, trailing garbage bytes, & negative indices.
    Map<String, Object> shortReply = sendRawUnlock(db, engine, session, new byte[] {0, 0, 0, 0});
    check(intField(shortReply, "Result") != 0, "Short payload must be rejected in stock DB");
    byte[] trailingOffline = Arrays.copyOf(encodeUnlockBody(0, 21), 16);
    trailingOffline[12] = 0x5A;
    Map<String, Object> trailingReply = sendRawUnlock(db, engine, session, trailingOffline);
    check(intField(trailingReply, "Result") != 0, "Offline trailing bytes must be rejected");
    check(intField(sendUnlock(db, engine, session, -1, 20), "Result") != 0,
        "Negative tabIndex must be rejected");

    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == goldBefore,
        "Rejections must not change gold");
    check(countTickets(db, CHAR_ID, BELT_TICKET) == ticketsBefore,
        "Rejections must not change ticket count");
  }

  private static void verifyConcurrentUnlockRace(
      Database db, SqliteWriteBatchEngine engine, Session session) throws Exception {
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    start.await(5, TimeUnit.SECONDS);
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  Map<String, Object> reply = sendUnlock(db, engine, session, 0, 21);
                  if (intField(reply, "Result") == 0) {
                    successes.incrementAndGet();
                  } else {
                    rejections.incrementAndGet();
                  }
                }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "Concurrent workers ready");
      start.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    check(successes.get() == 1 && rejections.get() == threads - 1,
        "Exactly one concurrent BELTACC unlock may succeed (got ok="
            + successes.get()
            + ", rej="
            + rejections.get()
            + ")");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 75000L,
        "Concurrent race must deduct BELTACC gold exactly once (150000 -> 75000)");
    check(countTickets(db, CHAR_ID, BELTACC_TICKET) == 1,
        "Concurrent race must deduct BELTACC ticket exactly once (2 -> 1)");
    check(countUnlocks(db, CHAR_ID, "BELTACC") == 1,
        "Authoritative table must contain BELTACC unlock");
  }

  private static void verifyGoldSyncOverrideFlag(
      Database db, SqliteWriteBatchEngine engine, Session session) throws Exception {
    // Enable DICE (0,19) with a temporary rule only to verify STOCK_GOLD_SYNC_KEY on a fresh gold spend.
    execSql(db, "UPDATE equipment_slot_map SET enabled = 1, required_unlock = 'DICE' WHERE tab_index = 0 AND slot_index = 19");
    Path dir = Path.of(System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP));
    String updated =
        Files.readString(dir.resolve(EquipSlotUnlockService.COST_TABLE_FILE), StandardCharsets.UTF_8)
            + "DICE\t1\t\t0\t1000\n";
    Files.writeString(dir.resolve(EquipSlotUnlockService.COST_TABLE_FILE), updated, StandardCharsets.UTF_8);
    // Bump mtime by 2s to guarantee cache refresh on coarse filesystems.
    Files.setLastModifiedTime(
        dir.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000L));

    P12WaveStateDao dao = new P12WaveStateDao(db, engine);
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 19));
    EquipSlotUnlockService.handleUnlockEquipSlot(dao, CHAR_ID, session, packet, overrides);
    check(Integer.valueOf(0).equals(overrides.get("Result")), "Gold-only DICE unlock must succeed");
    check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "Gold spend must set STOCK_GOLD_SYNC_KEY for client sync");
    check(!overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "Gold-only unlock (ticketCount=0) must not write STOCK_INVENTORY_SYNC_KEY");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 74000L,
        "Gold-only unlock deducted 1000 gold");
  }

  private static void verifyProductionResourceRootFallbacks(Path tempDir, Path emptyResourceDir)
      throws Exception {
    Path camelRoot = tempDir.resolve("prod-camel-root");
    Path dotRoot = tempDir.resolve("prod-dot-root");
    writeNestedExternalCostConfig(camelRoot);
    writeNestedExternalCostConfig(dotRoot);

    verifyUnlockWithSingleProperty(
        tempDir.resolve("prod-camel.db"),
        EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP,
        camelRoot);
    verifyUnlockWithSingleProperty(
        tempDir.resolve("prod-dot.db"),
        EquipSlotUnlockService.RESOURCE_ROOT_DOT_PROP,
        dotRoot);
    verifyFailClosedWithEmptyProperty(
        tempDir.resolve("prod-empty.db"),
        EquipSlotUnlockService.RESOURCE_ROOT_DOT_PROP,
        emptyResourceDir);

    String envRoot = System.getenv(EquipSlotUnlockService.RESOURCE_ROOT_ENV);
    if (envRoot == null || envRoot.isBlank()) {
      Path layoutRoot = tempDir.resolve("db-relative-layout");
      Path dbDir = layoutRoot.resolve("app/data");
      Files.createDirectories(dbDir);
      writeNestedExternalCostConfig(layoutRoot.resolve("Resource"));
      verifyUnlockWithDbRelativeResource(dbDir.resolve("relative.db"));
    }
  }

  private static void verifyUnlockWithSingleProperty(Path dbPath, String propKey, Path rootDir)
      throws Exception {
    clearResourceProperties();
    System.setProperty(propKey, rootDir.toString());
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
        Session session = makeSession(CHAR_ID, null);
        Map<String, Object> reply = sendUnlock(db, engine, session, 0, 20);
        check(intField(reply, "Result") == 0, propKey + " must load Common/Database TSV and unlock");
        check(countUnlocks(db, CHAR_ID, "BELT") == 1, propKey + " must persist BELT unlock");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyFailClosedWithEmptyProperty(
      Path dbPath, String propKey, Path emptyDir) throws Exception {
    clearResourceProperties();
    System.setProperty(propKey, emptyDir.toString());
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
        Session session = makeSession(CHAR_ID, null);
        Map<String, Object> reply = sendUnlock(db, engine, session, 0, 20);
        check(intField(reply, "Result") != 0, propKey + " empty dir must fail closed");
        check(
            queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 200000L,
            propKey + " fail-closed must keep gold intact");
        check(countUnlocks(db, CHAR_ID, "BELT") == 0, propKey + " fail-closed must not unlock");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyUnlockWithDbRelativeResource(Path dbPath) throws Exception {
    clearResourceProperties();
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
        Session session = makeSession(CHAR_ID, null);
        Map<String, Object> reply = sendUnlock(db, engine, session, 0, 20);
        check(intField(reply, "Result") == 0, "DB-relative ../../Resource must unlock BELT");
        check(countUnlocks(db, CHAR_ID, "BELT") == 1, "DB-relative unlock must persist BELT");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyLiveSessionEnvelopeEnforcement(Path tempDir, Path resourceDir)
      throws Exception {
    clearResourceProperties();
    System.setProperty(EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP, resourceDir.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    Path liveDbPath = tempDir.resolve("live-envelope.db");
    try (Database db = new Database(liveDbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
        Session liveSession = makeSession(CHAR_ID, channel);

        byte[] rawPayload = encodeUnlockBody(0, 20);
        Map<String, Object> bareReply = sendRawUnlock(db, engine, liveSession, rawPayload);
        check(intField(bareReply, "Result") != 0, "Online 12B bare packet must be rejected");

        byte[] tampered =
            wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, rawPayload, 1);
        tampered[tampered.length - 1] ^= 0x01;
        Map<String, Object> badCrcReply = sendRawUnlock(db, engine, liveSession, tampered);
        check(intField(badCrcReply, "Result") != 0, "Online tampered CRC16 packet must be rejected");

        byte[] extra16 =
            wrapNativeEnvelope(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                Arrays.copyOf(rawPayload, 13),
                2);
        Map<String, Object> extra16Reply = sendRawUnlock(db, engine, liveSession, extra16);
        check(intField(extra16Reply, "Result") != 0, "Online 16B trailing packet must be rejected");

        byte[] extra20 =
            wrapNativeEnvelope(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                Arrays.copyOf(rawPayload, 17),
                3);
        Map<String, Object> extra20Reply = sendRawUnlock(db, engine, liveSession, extra20);
        check(intField(extra20Reply, "Result") != 0, "Online 20B trailing packet must be rejected");

        check(
            queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 200000L,
            "Invalid online packets must not deduct gold");
        check(
            countTickets(db, CHAR_ID, BELT_TICKET) == 2,
            "Invalid online packets must not deduct tickets");
        check(
            countUnlocks(db, CHAR_ID, "BELT") == 0,
            "Invalid online packets must not insert unlock");

        byte[] validEnvelope =
            wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, rawPayload, 4);
        check(validEnvelope.length == 15, "Valid online 0x5722 packet must be 15 bytes");
        Map<String, Object> okReply = sendRawUnlock(db, engine, liveSession, validEnvelope);
        check(intField(okReply, "Result") == 0, "Valid 15B online envelope must unlock BELT");
        check(
            intField(okReply, "TabIndex") == 0 && intField(okReply, "SlotIndex") == 20,
            "Valid online unlock must echo TabIndex=0 and SlotIndex=20");
        check(
            queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 150000L,
            "Valid online unlock must deduct 50000 gold");
        check(
            countTickets(db, CHAR_ID, BELT_TICKET) == 0,
            "Valid online unlock must deduct 2 BELT tickets");
        check(
            countUnlocks(db, CHAR_ID, "BELT") == 1,
            "Valid online unlock must persist BELT in character_quest_equip_unlock");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInventorySlotSyncAndWire60812(Path dbPath, Path resourceDir)
      throws Exception {
    writeExternalCostConfig(resourceDir);
    System.setProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, resourceDir.toString());
    Files.setLastModifiedTime(
        resourceDir.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 4000L));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedStockDatabase(db);
      execSql(db,
          "UPDATE game_character SET gold = 500000 WHERE id = " + CHAR_ID,
          "ALTER TABLE ItemInfo ADD COLUMN ItemLevel INTEGER",
          "ALTER TABLE ItemInfo ADD COLUMN src_file TEXT",
          "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_key TEXT",
          "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Status_value TEXT",
          "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability TEXT",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)",
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL)");
      try (GameContext ctx = openGameContext(dbPath, db)) {
        Session online = new Session("unlock-online-" + CHAR_ID, channel, Stage.GAME);
        online.characterId(CHAR_ID);
        online.account("unlock_tester");
        online.villageEntry(true);
        online.combatPlayerHp(100.0);
        ctx.sessions().claimAccountOwnership(online);

        // 1. BELT consumes 2 tickets across 2 stacks (slot 10 & slot 11, both depleted -> 2 empty 60812)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20), 1))),
            "online BELT unlock tryHandle succeeds");
        List<Packet> beltInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(beltInv.size() == 2, "BELT cross-slot unlock emits 2 60812 empty frames");
        assertSlotSync60812(beltInv.get(0), 0, 10, 0);
        assertSlotSync60812(beltInv.get(1), 0, 11, 0);

        // 2. BELTACC consumes 1 of 2 tickets at slot 12 (partial deduction -> 1 60812 remaining=1)
        drainPackets(channel);
        check(P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 21), 2))),
            "online BELTACC unlock tryHandle succeeds");
        List<Packet> accInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
        check(accInv.size() == 1, "BELTACC partial unlock emits 1 60812 frame");
        assertSlotSync60812(accInv.get(0), 0, 12, 1);

        // 3. Duplicate unlock rejection omits STOCK_INVENTORY_SYNC_KEY and emits 0 60812 frames
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Map<String, Object> failOverrides = new LinkedHashMap<>();
        EquipSlotUnlockService.handleUnlockEquipSlot(
            dao, CHAR_ID, online,
            new Packet(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 21), 3)),
            failOverrides);
        check(Integer.valueOf(1).equals(failOverrides.get("Result")), "duplicate unlock fails");
        check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
            "failed unlock must omit STOCK_INVENTORY_SYNC_KEY");
        drainPackets(channel);
        P12WaveRouter.tryHandle(ctx, online,
            new Packet(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT,
                wrapNativeEnvelope(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 21), 4)));
        check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
            "failed unlock must emit zero 60812 frames");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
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

  private static void verifyExpiredNegativeSlotAndInventorySync(
      Database db, SqliteWriteBatchEngine engine) throws Exception {
    Session guardSession = makeSession(VALIDATION_CHAR_ID, null);
    verifyExpiredAndNegativeSlotRejections(db, engine, guardSession);
    verifyMixedStackDeductionAndInventorySync(db, engine, guardSession);
  }

  private static void verifyExpiredAndNegativeSlotRejections(
      Database db, SqliteWriteBatchEngine engine, Session guardSession) throws Exception {
    execSql(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
            + "VALUES(" + VALIDATION_CHAR_ID + ",9001,1,'TicketGuardHero',1,60,300000,0)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,expire_time,tab) "
            + "VALUES(301," + VALIDATION_CHAR_ID + ",10,10,9101,'" + BELT_TICKET
            + "',10,2,0,'2000-01-01 00:00:00',0)");

    // (a) Expired-only unlock ticket must be rejected fail-closed.
    Map<String, Object> expiredReply = sendUnlock(db, engine, guardSession, 0, 20);
    check(intField(expiredReply, "Result") != 0,
        "Expired-only unlock ticket must be rejected fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + VALIDATION_CHAR_ID) == 300000L,
        "Expired ticket rejection must not deduct gold");
    check(countTickets(db, VALIDATION_CHAR_ID, BELT_TICKET) == 2,
        "Expired ticket rejection must not consume expired ticket");
    check(countUnlocks(db, VALIDATION_CHAR_ID, "BELT") == 0,
        "Expired ticket rejection must not insert unlock row");

    // (b) Negative slot_index (-1) ticket must be rejected fail-closed.
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,expire_time,tab) "
            + "VALUES(302," + VALIDATION_CHAR_ID + ",-1,-1,9102,'" + BELT_TICKET
            + "',10,2,0,NULL,0)");
    Map<String, Object> negativeSlotReply = sendUnlock(db, engine, guardSession, 0, 20);
    check(intField(negativeSlotReply, "Result") != 0,
        "Negative slot_index ticket must be rejected fail-closed");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + VALIDATION_CHAR_ID) == 300000L,
        "Negative slot rejection must not deduct gold");
    check(countTickets(db, VALIDATION_CHAR_ID, BELT_TICKET) == 4,
        "Negative slot rejection must not consume tickets");
    check(countUnlocks(db, VALIDATION_CHAR_ID, "BELT") == 0,
        "Negative slot rejection must not insert unlock row");
  }

  private static void verifyMixedStackDeductionAndInventorySync(
      Database db, SqliteWriteBatchEngine engine, Session guardSession) throws Exception {
    // (c) + (d) Coexisting expired, negative-slot, and valid multi-stack tickets:
    // Only valid stacks are deducted (row 303 deleted completely, row 304 decremented 3 -> 2),
    // and overrides receives both slots in STOCK_INVENTORY_SYNC_KEY.
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,expire_time,tab) "
            + "VALUES(303," + VALIDATION_CHAR_ID + ",5,5,9103,'" + BELT_TICKET
            + "',10,1,0,'2099-12-31 23:59:59',2)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,expire_time,tab) "
            + "VALUES(304," + VALIDATION_CHAR_ID + ",6,6,9104,'" + BELT_TICKET
            + "',10,3,0,NULL,2)");
    P12WaveStateDao dao = new P12WaveStateDao(db, engine);
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet =
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20));
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao, VALIDATION_CHAR_ID, guardSession, packet, overrides);
    check(Integer.valueOf(0).equals(overrides.get("Result")),
        "Unlock with mixed expired/negative/valid stacks must succeed using valid stacks");
    check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "Mixed-stack unlock must set STOCK_GOLD_SYNC_KEY");
    List<P12StockSaveBridge.InventorySlotSync> expectedSync =
        List.of(
            new P12StockSaveBridge.InventorySlotSync(2, 5, 0),
            new P12StockSaveBridge.InventorySlotSync(2, 6, 0));
    check(expectedSync.equals(overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
        "Mixed-stack unlock must populate STOCK_INVENTORY_SYNC_KEY with deleted and decremented slots");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=301") == 2L,
        "Expired ticket stack must remain untouched");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=302") == 2L,
        "Negative slot ticket stack must remain untouched");
    check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=303") == 0L,
        "Exhausted valid ticket stack must be deleted");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=304") == 2L,
        "Partially consumed valid ticket stack must decrement 3 -> 2");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + VALIDATION_CHAR_ID) == 250000L,
        "Mixed-stack unlock must deduct 50000 gold");
    check(countUnlocks(db, VALIDATION_CHAR_ID, "BELT") == 1,
        "Mixed-stack unlock must persist BELT unlock");

    // Malformed expire_time must evaluate false safely and fail closed.
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,expire_time,tab) "
            + "VALUES(305," + VALIDATION_CHAR_ID + ",7,7,9105,'" + BELTACC_TICKET
            + "',11,2,0,'not-a-valid-timestamp',0)");
    Map<String, Object> badExpireOverrides = new LinkedHashMap<>();
    Packet badExpirePacket =
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 21));
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao, VALIDATION_CHAR_ID, guardSession, badExpirePacket, badExpireOverrides);
    check(Integer.valueOf(1).equals(badExpireOverrides.get("Result")),
        "Malformed expire_time ticket must be rejected fail-closed");
    check(!badExpireOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        "Rejected unlock must not set STOCK_INVENTORY_SYNC_KEY");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=305") == 2L,
        "Malformed expire_time ticket must remain untouched");
  }

  private static void verifyEntryGuardsTownAliveStockSwitchAndCrossChar(
      Path tempDir, Path resourceDir) throws Exception {
    clearResourceProperties();
    System.setProperty(EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP, resourceDir.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    Path guardDbPath = tempDir.resolve("entry-guards.db");
    try (Database db = new Database(guardDbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1)) {
      try {
        seedStockDatabase(db);
        execSql(db, "UPDATE game_character SET gold = 200000 WHERE id = " + CHAR_ID);
        byte[] validEnvelope =
            wrapNativeEnvelope(
                P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, encodeUnlockBody(0, 20), 1);

        // 1) 在线副本态 (villageEntry=false) 拒单，并同步回填 TabIndex=0, SlotIndex=0
        Session dungeonSession = makeSession(CHAR_ID, channel);
        dungeonSession.villageEntry(false);
        dungeonSession.combatPlayerHp(100.0);
        Map<String, Object> dungeonReply = sendRawUnlock(db, engine, dungeonSession, validEnvelope);
        check(intField(dungeonReply, "Result") == 1, "Dungeon state 0x5722 must return Result=1");
        check(intField(dungeonReply, "TabIndex") == 0 && intField(dungeonReply, "SlotIndex") == 0,
            "Dungeon state 0x5722 must echo TabIndex=0 and SlotIndex=0");

        // 2) 在线死亡态 (combatPlayerHp <= 0.0) 拒单
        Session deadSession = makeSession(CHAR_ID, channel);
        deadSession.villageEntry(true);
        deadSession.combatPlayerHp(0.0);
        Map<String, Object> deadZeroReply = sendRawUnlock(db, engine, deadSession, validEnvelope);
        check(intField(deadZeroReply, "Result") == 1, "Dead state hp=0 0x5722 must return Result=1");
        check(intField(deadZeroReply, "TabIndex") == 0 && intField(deadZeroReply, "SlotIndex") == 0,
            "Dead state hp=0 0x5722 must echo TabIndex=0 and SlotIndex=0");

        deadSession.combatPlayerHp(-1.0);
        Map<String, Object> deadNegReply = sendRawUnlock(db, engine, deadSession, validEnvelope);
        check(intField(deadNegReply, "Result") == 1, "Dead state hp=-1 0x5722 must return Result=1");

        // 3) P12StockSaveBridge 关闭时拒单
        Session townAlive = makeSession(CHAR_ID, channel);
        String prevSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
        try {
          Map<String, Object> disabledReply = sendRawUnlock(db, engine, townAlive, validEnvelope);
          check(intField(disabledReply, "Result") == 1, "StockSync disabled 0x5722 must return Result=1");
        } finally {
          restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevSync);
        }

        // 4) 跨 characterId 会话伪造拒单
        Session spoofedSession = makeSession(VALIDATION_CHAR_ID, channel);
        P12WaveStateDao dao = new P12WaveStateDao(db, engine);
        Map<String, Object> spoofOverrides = new LinkedHashMap<>();
        P12InventoryTransformService.handle(
            dao,
            CHAR_ID,
            spoofedSession,
            "InventorySystem",
            new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, validEnvelope),
            spoofOverrides);
        check(Integer.valueOf(1).equals(spoofOverrides.get("Result")),
            "Spoofed characterId 0x5722 must return Result=1");

        check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == 200000L,
            "Entry guard rejections must not deduct gold");
        check(countTickets(db, CHAR_ID, BELT_TICKET) == 2,
            "Entry guard rejections must not consume tickets");
        check(countUnlocks(db, CHAR_ID, "BELT") == 0,
            "Entry guard rejections must not insert unlock row");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLiveSessionMissingTablesFailClosed(Path isolatedDbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database isolatedDb = new Database(isolatedDbPath.toString());
        SqliteWriteBatchEngine isolatedEngine = new SqliteWriteBatchEngine(isolatedDb, 5, 1)) {
      try {
        Session liveSession = makeSession(CHAR_ID, channel);
        Map<String, Object> reply = sendUnlock(isolatedDb, isolatedEngine, liveSession, 0, 20);
        check(intField(reply, "Result") != 0,
            "Live session with missing stock tables must fail closed");
      } finally {
        P12WaveRouter.shutdownBatchEngine(isolatedDb);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void seedStockDatabase(Database db) throws Exception {
    executeSqlResource(db, "/schema.sql");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_slot_map("
            + "slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,tab_index INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,"
            + "enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
            + "instance_id INTEGER NOT NULL,source TEXT NOT NULL,"
            + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(ClassType TEXT,EquipCategories TEXT)");
    executeSqlResource(db, "/equipment_slot_defaults.sql");
    executeSqlResource(db, "/quest_auxiliary_defaults.sql");
    execSql(
        db,
        "INSERT INTO account(id,login) VALUES(9001,'unlock_tester')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
            + "VALUES(" + CHAR_ID + ",9001,0,'UnlockHero',1,60,10000,0)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,16,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO ItemInfo VALUES(501,'HeroBelt_01','BELT','ARMOR','(1,99)','')",
        "INSERT INTO ClassInfo VALUES('1','ARMOR')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(101," + CHAR_ID + ",0,0,9000,'HeroBelt_01',501,1,0,4)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(201," + CHAR_ID + ",10,10,9001,'" + BELT_TICKET + "',10,1,0,0)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(202," + CHAR_ID + ",11,11,9002,'" + BELT_TICKET + "',10,1,0,0)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(203," + CHAR_ID + ",12,12,9003,'" + BELTACC_TICKET + "',11,2,0,0)");
  }

  private static void writeExternalCostConfig(Path resourceDir) throws Exception {
    String content =
        "# required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "BELT\t40\t" + BELT_TICKET + "\t2\t50000\n"
            + "BELTACC\t50\t" + BELTACC_TICKET + "\t1\t75000\n";
    Files.writeString(
        resourceDir.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        content,
        StandardCharsets.UTF_8);
  }

  private static void writeNestedExternalCostConfig(Path resourceRoot) throws Exception {
    Path nestedDir = resourceRoot.resolve("Common/Database");
    Files.createDirectories(nestedDir);
    writeExternalCostConfig(nestedDir);
  }

  private static void clearResourceProperties() {
    System.clearProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    System.clearProperty(EquipSlotUnlockService.RESOURCE_ROOT_CAMEL_PROP);
    System.clearProperty(EquipSlotUnlockService.RESOURCE_ROOT_DOT_PROP);
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static Map<String, Object> sendUnlock(
      Database db, SqliteWriteBatchEngine engine, Session session, int tab, int slot) {
    return sendRawUnlock(db, engine, session, encodeUnlockBody(tab, slot));
  }

  private static Map<String, Object> sendRawUnlock(
      Database db, SqliteWriteBatchEngine engine, Session session, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    Packet request = new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, body);
    boolean handled = P12WaveRouter.dispatch(db, engine, session, request, sink::add);
    check(handled && sink.size() == 1, "0x5722 must dispatch and produce one 0xF35E reply");
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT),
        sink.get(0).body());
  }

  private static byte[] encodeUnlockBody(int tab, int slot) {
    return new PacketWriter().u32(1).u16(2).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] buildDynamicFrame() {
    Map<String, Object> source =
        RoleProtocolDefaults.map(
            "AccountId", "unlock_tester",
            "PlayerId", "UnlockHero",
            "DynamicInfo", RoleProtocolDefaults.dynamic());
    return RoleDynamicNativeCodec.encode(source);
  }

  private static Session makeSession(int characterId, EmbeddedChannel channel) {
    Session session = new Session("unlock-test-" + characterId, channel, null);
    session.characterId(characterId);
    session.account("unlock_tester");
    if (channel != null) {
      session.villageEntry(true);
      session.combatPlayerHp(100.0);
    }
    return session;
  }

  private static int countUnlocks(Database db, int charId, String part) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM character_quest_equip_unlock "
                    + "WHERE character_id = ? AND equip_part = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, part);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countTickets(Database db, int charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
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
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void executeSqlResource(Database db, String resourcePath) throws Exception {
    String script;
    try (InputStream stream = EquipSlotUnlockRegression.class.getResourceAsStream(resourcePath)) {
      if (stream == null) {
        throw new IllegalStateException("Missing SQL resource: " + resourcePath);
      }
      script = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder buffer = new StringBuilder();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String line : script.split("\n")) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("--")) {
          continue;
        }
        buffer.append(line).append('\n');
        if (trimmed.endsWith(";")) {
          st.execute(buffer.toString());
          buffer.setLength(0);
        }
      }
      if (!buffer.toString().isBlank()) {
        st.execute(buffer.toString());
      }
    }
  }

  private static int intField(Map<String, Object> map, String key) {
    Object value = map.get(key);
    check(value instanceof Number, "Expected numeric field " + key + " in reply");
    return ((Number) value).intValue();
  }

  private static void restoreProperty(String key, String previous) {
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
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static synchronized void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("EquipSlotUnlockRegression failed: " + label);
    }
  }
}
