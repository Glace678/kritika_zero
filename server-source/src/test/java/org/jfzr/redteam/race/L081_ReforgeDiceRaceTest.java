/* 【模块职责】复现 L081 骰子洗练 PoC-3 五重非法边界绕过，并验证 L081_ReforgeDiceBoundaryGuard 100% 拦截、32 线程并发版本 CAS 互斥与复式账本双录守恒。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库与临时 XML 夹具驱动 ReforgeDiceService 与 L081_ReforgeDiceBoundaryGuard，输出 JSON 验收报告。
 * 【线程模型与不变量】32 线程经 CyclicBarrier 同步触发 runAtomic 写事务；finally 释放 P12WaveRouter 批处理引擎并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L081_ReforgeDiceBoundaryGuard 后执行 javac 与 java -ea 运行本测试套件。
 */

package org.jfzr.redteam.race;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L081_ReforgeDiceBoundaryGuard;
import org.jfzr.redteam.guards.L081_ReforgeDiceBoundaryGuard.ConsumedMat;
import org.jfzr.session.Session;

public final class L081_ReforgeDiceRaceTest {
  private static final int CONCURRENCY_THREADS = 32;
  private static final long GOLD_COST = 5000L;
  private static final int MAT_COST = 3;
  private static final String DICE_ITEM_ID = "Item_Dice_Mythic_01";
  private static final String NON_DURABILITY_DICE_ID = "Item_Dice_NoDur_01";
  private static final String MAT_ITEM_ID = "Mat_Dice_Stone";

  private static int assertions;

  private L081_ReforgeDiceRaceTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L081_ReforgeDiceRaceTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l081-reforge-dice-race-");
    Path resourceDir = tempDir.resolve("Resource");
    String prevResourceProp = System.getProperty("jfzr.resourceRoot");
    String prevLedgerFallback = System.getProperty("jfzr.ledger.legacyFallback");
    try {
      writeXmlFixtures(resourceDir);
      System.setProperty("jfzr.resourceRoot", resourceDir.toString());
      System.clearProperty("jfzr.ledger.legacyFallback");

      boolean baselineBypassed = verifyBaselinePoc3Bypass(tempDir.resolve("poc3-baseline.db"));
      verifyFiveBoundaryGuards(tempDir.resolve("five-boundaries.db"));
      verify32ThreadCasAndLedgerConservation(tempDir.resolve("cas-32threads.db"));
      verifyCompatModeAndLegacyFallbackToggle(tempDir.resolve("compat-toggle.db"));

      System.out.println(
          "{\"suite\":\"L081_ReforgeDiceRaceTest\",\"baselinePoc3Bypassed\":"
              + baselineBypassed
              + ",\"assertions\":"
              + assertions
              + ",\"threads\":"
              + CONCURRENCY_THREADS
              + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty("jfzr.resourceRoot", prevResourceProp);
      restoreProperty("jfzr.ledger.legacyFallback", prevLedgerFallback);
      deleteRecursively(tempDir);
    }
  }

  /**
   * Reproduces PoC-3 on unpatched {@link ReforgeDiceService}: a soft-deleted character with a
   * broken, equipped, stacked dice item in a LOCKED trade escrow bypasses baseline validation.
   */
  private static boolean verifyBaselinePoc3Bypass(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, delete_at, updated_at) "
                  + "VALUES (101, 1, 'DeletedCheater', 50000, 0, datetime('now'), datetime('now'))");
          st.execute(
              "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, item_row_id, "
                  + "stack_count, equipped, durability) VALUES "
                  + "(1001, 101, 0, 19, '" + DICE_ITEM_ID + "', 1, 2, 1, 0.0), "
                  + "(2001, 101, 1, 0, '" + MAT_ITEM_ID + "', 3, 20, 0, 0.0)");
          st.execute(
              "INSERT INTO p12_trade_escrow(trade_id, initiator_id, partner_id, state, updated_at) "
                  + "VALUES (9001, 101, 102, 'LOCKED', 1000)");
        }
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session session = makeSession(101, 10001, "DeletedCheater");
        byte[] payload = new PacketWriter().u32(0).u32(19).u64(1001L).toByteArray();
        Map<String, Object> overrides = new LinkedHashMap<>();
        ReforgeDiceService.handleReforgeDice(
            dao,
            101,
            session,
            new Packet(P12InventoryTransformService.OP_REFORGE_DICE, payload),
            overrides);
        boolean bypassed = Integer.valueOf(0).equals(overrides.get("Result"));
        check(bypassed, "baseline PoC-3 reproduces five-boundary bypass (Result=0)");

        // Confirm the guard capsule rejects this exact PoC-3 state with BusinessRejectionException.
        try (Connection conn = db.open()) {
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101),
              "PoC-3 combined state rejected by character/trade guard");
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1001L),
              "PoC-3 combined state rejected by dice item guard");
        }
        return bypassed;
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyFiveBoundaryGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, delete_at, updated_at) VALUES "
                  + "(101, 1, 'AlivePlayer', 50000, 0, NULL, datetime('now')), "
                  + "(102, 2, 'SoftDeletedPlayer', 50000, 0, '2026-01-01 00:00:00', datetime('now')), "
                  + "(103, 3, 'InviteTarget', 50000, 0, NULL, datetime('now'))");
          st.execute(
              "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, item_row_id, "
                  + "stack_count, equipped, durability) VALUES "
                  + "(1001, 101, 0, 0, '" + DICE_ITEM_ID + "', 1, 1, 0, 100.0), "
                  + "(1002, 101, 0, 1, '" + DICE_ITEM_ID + "', 1, 1, 0, 0.0), "
                  + "(1003, 101, 0, 2, '" + DICE_ITEM_ID + "', 1, 1, 0, -5.0), "
                  + "(1004, 101, 0, 3, '" + DICE_ITEM_ID + "', 1, 1, 1, 100.0), "
                  + "(1005, 101, 0, 4, '" + DICE_ITEM_ID + "', 1, 2, 0, 100.0), "
                  + "(1006, 101, 0, 5, '" + NON_DURABILITY_DICE_ID + "', 2, 1, 0, 0.0), "
                  + "(1007, 102, 0, 0, '" + DICE_ITEM_ID + "', 1, 1, 0, 100.0)");
        }

        try (Connection conn = db.open()) {
          // Positive baseline: alive character, no active trade, single unequipped healthy dice.
          L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101);
          L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1001L);
          // Non-durability dice (EquipInfo_MaxDurability <= 0) must be allowed even at durability=0.
          L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1006L);
          check(true, "valid dice and non-durability dice pass guard");

          // Boundary 1: soft-deleted character and non-existent character.
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 102),
              "boundary 1: soft-deleted character rejected");
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 999),
              "boundary 1b: unknown character rejected");

          // Boundary 2: broken dice (durability <= 0 with MaxDurability > 0).
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1002L),
              "boundary 2a: zero durability dice rejected");
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1003L),
              "boundary 2b: negative durability dice rejected");

          // Boundary 3: equipped dice (equipped = 1).
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1004L),
              "boundary 3: equipped dice rejected");

          // Boundary 4: stacked dice (stack_count > 1).
          assertRejected(
              () -> L081_ReforgeDiceBoundaryGuard.assertValidDiceItem(conn, 101, 1005L),
              "boundary 4: stacked dice rejected");

          // Boundary 5a: p12_trade_escrow active states ('OPEN','ESCROW','LOCKED').
          for (String state : List.of("OPEN", "ESCROW", "LOCKED")) {
            setSingleP12Escrow(conn, 101, 103, state);
            assertRejected(
                () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101),
                "boundary 5a: p12_trade_escrow initiator state=" + state + " rejected");
            assertRejected(
                () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 103),
                "boundary 5a: p12_trade_escrow partner state=" + state + " rejected");
          }
          // Terminal p12_trade_escrow states must allow reforge.
          for (String terminal : List.of("COMMITTED", "ROLLED_BACK")) {
            setSingleP12Escrow(conn, 101, 103, terminal);
            L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101);
          }

          // Boundary 5b: trade_sessions active states ('PENDING','OPEN','FIRST_CONFIRMED').
          for (String status : List.of("PENDING", "OPEN", "FIRST_CONFIRMED")) {
            setSingleLiveTrade(conn, 101, 0, "InviteTarget", status);
            assertRejected(
                () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101),
                "boundary 5b: trade_sessions initiator status=" + status + " rejected");
            if ("PENDING".equals(status)) {
              assertRejected(
                  () -> L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 103),
                  "boundary 5b: trade_sessions pending target_name rejected");
            }
          }
          // Terminal live trade status allows reforge.
          setSingleLiveTrade(conn, 101, 103, "InviteTarget", "COMMITTED");
          L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 101);
          L081_ReforgeDiceBoundaryGuard.assertAliveCharacterAndNoActiveTrade(conn, 103);
          check(true, "terminal trade states allow reforge");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  /**
   * 32-thread concurrency race test: all 32 threads submit a locked-slot reforge with the same
   * {@code expectedReforgeCount = 1}. Strictly 1 thread wins, 31 reject with 0 fee and 0 rollback
   * drift, and UnifiedGameLedgerRepository contains exactly 1 balanced double-entry tx.
   */
  private static void verify32ThreadCasAndLedgerConservation(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
                  + "character_id INTEGER NOT NULL,"
                  + "instance_id INTEGER NOT NULL,"
                  + "option_slot INTEGER NOT NULL,"
                  + "event_option_id TEXT NOT NULL,"
                  + "reforge_count INTEGER NOT NULL DEFAULT 1,"
                  + "updated_at INTEGER NOT NULL,"
                  + "PRIMARY KEY (character_id, instance_id, option_slot))");
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, delete_at, updated_at) "
                  + "VALUES (101, 1, 'RacePlayer', 500000, 0, NULL, datetime('now'))");
          st.execute(
              "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, item_row_id, "
                  + "stack_count, equipped, durability) VALUES "
                  + "(1001, 101, 0, 19, '" + DICE_ITEM_ID + "', 1, 1, 0, 100.0), "
                  + "(2001, 101, 1, 0, '" + MAT_ITEM_ID + "', 3, 100, 0, 0.0)");
          st.execute(
              "INSERT INTO p12_dice_reforge_state(character_id, instance_id, option_slot, "
                  + "event_option_id, reforge_count, updated_at) VALUES "
                  + "(101, 1001, 0, 'EVT_OPT_ATK_01', 1, 1000), "
                  + "(101, 1001, 1, 'EVT_OPT_HP_03', 1, 1000), "
                  + "(101, 1001, 2, 'EVT_OPT_DMG_04', 1, 1000)");
        }

        long goldBefore = readGold(db, 101);
        int matBefore = readMaterialCount(db, 101, MAT_ITEM_ID);
        CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unexpectedErrors = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
        try {
          List<Callable<Void>> tasks = new ArrayList<>(CONCURRENCY_THREADS);
          for (int i = 0; i < CONCURRENCY_THREADS; i++) {
            final int workerIdx = i;
            tasks.add(
                () -> {
                  barrier.await();
                  try {
                    executeGuardedReforgeTx(dao, 101, 1001L, 2001L, 1, Set.of(0), workerIdx);
                    wins.incrementAndGet();
                  } catch (BusinessRejectionException expected) {
                    rejected.incrementAndGet();
                  } catch (Throwable err) {
                    unexpectedErrors.incrementAndGet();
                    throw new RuntimeException("Unexpected worker failure", err);
                  }
                  return null;
                });
          }
          List<Future<Void>> futures = pool.invokeAll(tasks);
          for (Future<Void> future : futures) {
            future.get();
          }
        } finally {
          pool.shutdownNow();
        }

        check(wins.get() == 1, "32-thread CAS: strictly 1 winner, actual=" + wins.get());
        check(
            rejected.get() == CONCURRENCY_THREADS - 1,
            "32-thread CAS: strictly 31 rejected, actual=" + rejected.get());
        check(unexpectedErrors.get() == 0, "32-thread CAS: zero unexpected errors");
        check(
            readGold(db, 101) == goldBefore - GOLD_COST,
            "32-thread CAS: gold deducted exactly once");
        check(
            readMaterialCount(db, 101, MAT_ITEM_ID) == matBefore - MAT_COST,
            "32-thread CAS: material deducted exactly once");
        check(
            readMaxReforgeCount(db, 101, 1001L) == 2,
            "32-thread CAS: reforge_count incremented strictly once (1 -> 2)");
        try (Connection conn = db.open()) {
          Map<Integer, String> opts = ReforgeDiceService.loadDiceEventOptions(conn, 101, 1001L);
          check(
              "EVT_OPT_ATK_01".equals(opts.get(0)),
              "32-thread CAS: locked slot 0 option preserved");
          verifyLedgerConservation(conn);
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void executeGuardedReforgeTx(
      P12WaveStateDao dao,
      int characterId,
      long instanceId,
      long matRowId,
      int expectedReforgeCount,
      Set<Integer> lockedSlots,
      int workerIdx) {
    dao.runAtomic(
        true,
        conn -> {
          int actualMaxCount = readMaxReforgeCountInTx(conn, characterId, instanceId);
          L081_ReforgeDiceBoundaryGuard.assertAllBeforeReforge(
              conn, characterId, instanceId, actualMaxCount, expectedReforgeCount);

          // Deduct gold with CAS.
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?")) {
            ps.setLong(1, GOLD_COST);
            ps.setInt(2, characterId);
            ps.setLong(3, GOLD_COST);
            if (ps.executeUpdate() != 1) {
              throw new BusinessRejectionException("Insufficient gold");
            }
          }

          // Deduct material with CAS and read remaining stack.
          int remainingMat = deductMaterialInTx(conn, characterId, matRowId, MAT_COST);

          // Persist new options preserving locked slot 0 and bumping reforge_count.
          Map<Integer, String> existing =
              ReforgeDiceService.loadDiceEventOptions(conn, characterId, instanceId);
          Map<Integer, String> nextOptions = new LinkedHashMap<>();
          nextOptions.put(0, lockedSlots.contains(0) ? existing.get(0) : "EVT_OPT_CRIT_02");
          nextOptions.put(1, "EVT_OPT_CRIT_02");
          nextOptions.put(2, "EVT_OPT_HP_03");
          persistOptionsInTx(
              conn, characterId, instanceId, nextOptions, actualMaxCount + 1, 2000L + workerIdx);

          L081_ReforgeDiceBoundaryGuard.recordDiceReforgeLedgerIfEnabled(
              conn,
              characterId,
              instanceId,
              GOLD_COST,
              List.of(new ConsumedMat(matRowId, MAT_ITEM_ID, MAT_COST, remainingMat)));
          return null;
        });
  }

  private static void verifyCompatModeAndLegacyFallbackToggle(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, delete_at, updated_at) "
                  + "VALUES (101, 1, 'CompatPlayer', 10000, 0, NULL, datetime('now'))");
        }
        // Negative expectedReforgeCount activates legacy 0xC844 compatibility mode.
        L081_ReforgeDiceBoundaryGuard.assertReforgeRevisionCas(5, -1);
        assertRejected(
            () -> L081_ReforgeDiceBoundaryGuard.assertReforgeRevisionCas(5, 4),
            "non-negative mismatch rejected by CAS");
        check(true, "legacy compatibility mode expectedReforgeCount < 0 allowed");

        // When jfzr.ledger.legacyFallback=true, ledger posting must no-op.
        System.setProperty("jfzr.ledger.legacyFallback", "true");
        try (Connection conn = db.open()) {
          L081_ReforgeDiceBoundaryGuard.recordDiceReforgeLedgerIfEnabled(
              conn, 101, 1001L, GOLD_COST, List.of(new ConsumedMat(2001L, MAT_ITEM_ID, 3, 7)));
          check(
              !TradeModels.tableExists(conn, "economy_ledger_tx"),
              "legacyFallback=true skips UnifiedGameLedgerRepository writes");
        } finally {
          System.clearProperty("jfzr.ledger.legacyFallback");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyLedgerConservation(Connection conn) throws SQLException {
    int txCount = scalarInt(conn, "SELECT COUNT(*) FROM economy_ledger_tx");
    int journalRows = scalarInt(conn, "SELECT COUNT(*) FROM economy_double_entry_journal");
    int netDeltaSum =
        scalarInt(conn, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
    int goldRows =
        scalarInt(
            conn,
            "SELECT COUNT(*) FROM economy_double_entry_journal WHERE asset_type = 'GOLD' AND item_uid = 0");
    int matRows =
        scalarInt(
            conn,
            "SELECT COUNT(*) FROM economy_double_entry_journal WHERE asset_type = 'ITEM:"
                + MAT_ITEM_ID
                + "' AND item_uid = 2001");
    check(txCount == 1, "ledger contains strictly 1 economy_ledger_tx, actual=" + txCount);
    check(journalRows == 4, "ledger contains 4 double-entry rows (2 gold + 2 mat), actual=" + journalRows);
    check(netDeltaSum == 0, "double-entry journal net delta sum == 0, actual=" + netDeltaSum);
    check(goldRows == 2, "ledger records balanced GOLD debit/credit pair");
    check(matRows == 2, "ledger records balanced ITEM material debit/credit pair");
  }

  private static void seedSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, delete_at TEXT, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "durability REAL NOT NULL DEFAULT 100.0)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, EquipInfo_MaxDurability TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, EquipInfo_MaxDurability) VALUES "
              + "(1, '" + DICE_ITEM_ID + "', '100'), "
              + "(2, '" + NON_DURABILITY_DICE_ID + "', '0'), "
              + "(3, '" + MAT_ITEM_ID + "', '0')");
      st.execute(
          "CREATE TABLE p12_trade_escrow("
              + "trade_id INTEGER PRIMARY KEY, initiator_id INTEGER NOT NULL, "
              + "partner_id INTEGER NOT NULL, state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE trade_sessions("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL, "
              + "target_name TEXT NOT NULL, status TEXT NOT NULL)");
    }
  }

  private static void setSingleP12Escrow(
      Connection conn, int initiatorId, int partnerId, String state) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_trade_escrow");
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p12_trade_escrow(trade_id, initiator_id, partner_id, state, updated_at) "
                + "VALUES (1, ?, ?, ?, 1000)")) {
      ps.setInt(1, initiatorId);
      ps.setInt(2, partnerId);
      ps.setString(3, state);
      ps.executeUpdate();
    }
  }

  private static void setSingleLiveTrade(
      Connection conn, int initiatorId, int partnerId, String targetName, String status)
      throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("DELETE FROM trade_sessions");
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status) "
                + "VALUES ('T-1', ?, ?, ?, ?)")) {
      ps.setInt(1, initiatorId);
      ps.setInt(2, partnerId);
      ps.setString(3, targetName);
      ps.setString(4, status);
      ps.executeUpdate();
    }
  }

  private static int deductMaterialInTx(
      Connection conn, int characterId, long matRowId, int need) throws SQLException {
    int before;
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0")) {
      ps.setLong(1, matRowId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(1) < need) {
          throw new BusinessRejectionException("Insufficient material");
        }
        before = rs.getInt(1);
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE character_inventory SET stack_count = stack_count - ? "
                + "WHERE id = ? AND character_id = ? AND stack_count = ?")) {
      ps.setInt(1, need);
      ps.setLong(2, matRowId);
      ps.setInt(3, characterId);
      ps.setInt(4, before);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent material update conflict");
      }
    }
    return before - need;
  }

  private static void persistOptionsInTx(
      Connection conn,
      int characterId,
      long instanceId,
      Map<Integer, String> options,
      int nextReforgeCount,
      long updatedAt)
      throws SQLException {
    try (PreparedStatement del =
        conn.prepareStatement(
            "DELETE FROM p12_dice_reforge_state WHERE character_id = ? AND instance_id = ?")) {
      del.setInt(1, characterId);
      del.setLong(2, instanceId);
      del.executeUpdate();
    }
    try (PreparedStatement ins =
        conn.prepareStatement(
            "INSERT INTO p12_dice_reforge_state"
                + "(character_id, instance_id, option_slot, event_option_id, reforge_count, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)")) {
      for (Map.Entry<Integer, String> entry : options.entrySet()) {
        ins.setInt(1, characterId);
        ins.setLong(2, instanceId);
        ins.setInt(3, entry.getKey());
        ins.setString(4, entry.getValue());
        ins.setInt(5, nextReforgeCount);
        ins.setLong(6, updatedAt);
        ins.executeUpdate();
      }
    }
  }

  private static int readMaxReforgeCountInTx(Connection conn, int characterId, long instanceId)
      throws SQLException {
    String sql =
        "SELECT COALESCE(MAX(reforge_count), 0) FROM p12_dice_reforge_state "
            + "WHERE character_id = ? AND instance_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readMaxReforgeCount(Database db, int characterId, long instanceId)
      throws SQLException {
    try (Connection conn = db.open()) {
      return readMaxReforgeCountInTx(conn, characterId, instanceId);
    }
  }

  private static long readGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int readMaterialCount(Database db, int characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int scalarInt(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static Session makeSession(int characterId, int serial, String account) {
    Session session = new Session("l081-dice-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  @FunctionalInterface
  private interface SqlRunnable {
    void run() throws Exception;
  }

  private static void assertRejected(SqlRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      check(true, label);
      return;
    }
    check(false, label + " (expected BusinessRejectionException)");
  }

  private static void writeXmlFixtures(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    String eventOptionsXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <EventOptionInfoList>
          <EventOptionInfo><EventOptionId value="EVT_OPT_ATK_01"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_CRIT_02"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_HP_03"/></EventOptionInfo>
          <EventOptionInfo><EventOptionId value="EVT_OPT_DMG_04"/></EventOptionInfo>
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
            <OptionSlotCount value="3"/>
            <AllowLock value="true"/>
            <MaxLockCount value="2"/>
            <EventOptionPool>
              <Option EventOptionId="EVT_OPT_ATK_01" Weight="30"/>
              <Option EventOptionId="EVT_OPT_CRIT_02" Weight="30"/>
              <Option EventOptionId="EVT_OPT_HP_03" Weight="20"/>
              <Option EventOptionId="EVT_OPT_DMG_04" Weight="20"/>
            </EventOptionPool>
          </DiceInfo>
        </DiceInfoList>
        """;
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"), eventOptionsXml, StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"), diceInfoXml, StandardCharsets.UTF_8);
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
