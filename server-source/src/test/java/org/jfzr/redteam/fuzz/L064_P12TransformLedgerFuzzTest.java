/* 【模块职责】独立复现与回归验证 L064_P12TransformLedgerGuard 的双录账本一致性、堆叠身份校验、原子回滚与降级兼容行为。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveStateDao.runAtomic 模拟 ReforgeDice、StarEngrave 与 JewelSocket 扣金耗材路径，核验 economy_ledger_tx 与 economy_double_entry_journal。
 * 【线程模型与不变量】每次运行独占临时目录并在 finally 清理，恢复系统属性；任一断言失败即抛 AssertionError 非零退出。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 java -ea -cp server-source/build/test-classes:server-source/build/classes:app/lib/* org.jfzr.redteam.fuzz.L064_P12TransformLedgerFuzzTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.redteam.guards.L064_P12TransformLedgerGuard;

public final class L064_P12TransformLedgerFuzzTest {
  private static int assertions;

  private L064_P12TransformLedgerFuzzTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L064_P12TransformLedgerFuzzTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l064-p12-transform-ledger-");
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    try {
      System.clearProperty("jfzr.ledger.legacyFallback");
      verifyPartBProbeEquivalentThreeTx(tempDir.resolve("probe-equivalent.db"));
      verifyCrossStackAndJewelSocketPaths(tempDir.resolve("cross-stack-jewel.db"));
      verifyRejectionAndAtomicRollbacks(tempDir.resolve("rollback-cases.db"));
      verifyLegacyFallbackAndIsolatedSchema(tempDir);
      System.out.println(
          "{\"suite\":\"L064_P12TransformLedgerFuzzTest\",\"assertions\":"
              + assertions
              + ",\"status\":\"PASS\"}");
    } finally {
      if (prevFallback == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
      }
      deleteRecursively(tempDir);
    }
  }

  /**
   * Mirrors part-b-probe.log (3 deductions totaling 8000 gold + 4 materials across ReforgeDice
   * 0xC843, StarEngrave MakePiece 0x1BF1, and StarEngrave LevelUp 0xD7DA) and verifies exact
   * economy_ledger_tx, economy_double_entry_journal, and wallet/stack balance parity.
   */
  private static void verifyPartBProbeEquivalentThreeTx(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Tx 1: ReforgeDice (0xC843) -> 5000 gold + 2 Mat_Dice_Stone (partial deduction 5 -> 3)
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 5000L, true);
            check(journal != null, "tx1 journal opened");
            long[] after =
                L064_P12TransformLedgerGuard.deductGoldAndRecord(
                    conn, journal, 101, L064_P12TransformLedgerGuard.SINK_REFORGE_DICE, 5000L);
            check(after != null && after[0] == 15000L && after[1] == 500L, "tx1 wallet after");
            List<P12StockSaveBridge.InventorySlotSync> synced =
                L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                    conn,
                    journal,
                    101,
                    L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                    1000L,
                    "Mat_Dice_Stone",
                    2);
            check(synced.size() == 1 && synced.get(0).slot() == 1, "tx1 synced slot");
            return null;
          });

      // Tx 2: StarEngrave MakePiece (0x1BF1) -> 1000 gold + 1 Mat_Star_Piece (full stack delete 1 -> 0)
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE, 1000L, 1);
            check(journal != null, "tx2 journal opened");
            L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                conn,
                journal,
                101,
                L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                1000L,
                "Mat_Star_Piece",
                1);
            L064_P12TransformLedgerGuard.deductGoldAndRecord(
                conn, journal, 101, L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE, 1000L);
            return null;
          });

      // Tx 3: StarEngrave LevelUp (0xD7DA) -> 2000 gold + 1 Mat_Star_Level (full stack delete 1 -> 0)
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP, 2000L, 1);
            check(journal != null, "tx3 journal opened");
            L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                conn,
                journal,
                101,
                L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                1000L,
                "Mat_Star_Level",
                1);
            L064_P12TransformLedgerGuard.deductGoldAndRecord(
                conn, journal, 101, L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE, 2000L);
            return null;
          });

      try (Connection conn = db.open()) {
        check(queryLong(conn, "SELECT gold FROM game_character WHERE id = 101") == 12000L,
            "final gold == 12000 after 8000 deducted");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1001") == 3L,
            "Mat_Dice_Stone remaining == 3");
        check(queryLong(conn, "SELECT count(*) FROM character_inventory WHERE id = 1002") == 0L,
            "Mat_Star_Piece first stack deleted");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1003") == 3L,
            "Mat_Star_Piece second stack untouched");
        check(queryLong(conn, "SELECT count(*) FROM character_inventory WHERE id = 1004") == 0L,
            "Mat_Star_Level stack deleted");

        check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx") == 3L,
            "economy_ledger_tx has exactly 3 rows");
        check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 12L,
            "economy_double_entry_journal has 12 rows (6 pairs)");
        assertDoubleEntryBalanced(conn);

        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE reason_opcode = ? AND asset_type = 'GOLD' AND side = -1",
                    P12InventoryTransformService.OP_REFORGE_DICE_WIRE)
                == 15000L,
            "tx1 gold balance_after == 15000");
        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE reason_opcode = ? AND asset_type = 'ITEM:Mat_Dice_Stone' AND side = -1",
                    P12InventoryTransformService.OP_REFORGE_DICE_WIRE)
                == 3L,
            "tx1 item balance_after == 3");
        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE reason_opcode = ? AND asset_type = 'GOLD' AND side = -1",
                    P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP)
                == 12000L,
            "tx3 gold balance_after == 12000");
        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE reason_opcode = ? AND asset_type = 'ITEM:Mat_Star_Level' AND side = -1",
                    P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP)
                == 0L,
            "tx3 deleted stack balance_after == 0");
        check(
            queryLong(
                    conn,
                    "SELECT balance FROM economy_system_account "
                        + "WHERE account = 'system:reforge_dice' AND asset = 'GOLD'")
                == 5000L,
            "system:reforge_dice GOLD == 5000");
        check(
            queryLong(
                    conn,
                    "SELECT balance FROM economy_system_account "
                        + "WHERE account = 'system:star_engrave' AND asset = 'GOLD'")
                == 3000L,
            "system:star_engrave GOLD == 3000");
      }
    }
  }

  private static void verifyCrossStackAndJewelSocketPaths(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Cross-stack deduction: Mat_Star_Piece has row 1002 (stack=1) + row 1003 (stack=3); deduct 3 -> deletes 1002, reduces 1003 to 1.
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_REFORGE_DICE, 0L, true);
            check(journal != null, "cross-stack journal opened with 0 gold and material cost");
            List<P12StockSaveBridge.InventorySlotSync> synced =
                L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                    conn,
                    journal,
                    101,
                    L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                    1000L,
                    "Mat_Star_Piece",
                    3);
            check(synced.size() == 2, "cross-stack syncs 2 slots");
            return null;
          });

      // JewelSocket path (0x0459): single stack row + gold
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, 1500L, true);
            int remaining =
                L064_P12TransformLedgerGuard.deductStackRowAndRecord(
                    conn,
                    journal,
                    101,
                    L064_P12TransformLedgerGuard.SINK_JEWEL_SOCKET,
                    1001L,
                    "Mat_Dice_Stone",
                    5,
                    2);
            check(remaining == 3, "jewel socket remaining == 3");
            L064_P12TransformLedgerGuard.deductGoldAndRecord(
                conn, journal, 101, L064_P12TransformLedgerGuard.SINK_JEWEL_SOCKET, 1500L);
            return null;
          });

      try (Connection conn = db.open()) {
        check(queryLong(conn, "SELECT count(*) FROM character_inventory WHERE id = 1002") == 0L,
            "cross-stack row 1002 deleted");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1003") == 1L,
            "cross-stack row 1003 reduced to 1");
        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE item_uid = 90002 AND side = -1")
                == 0L,
            "cross-stack uid 90002 balance_after == 0");
        check(
            queryLong(
                    conn,
                    "SELECT balance_after FROM economy_double_entry_journal "
                        + "WHERE item_uid = 90003 AND side = -1")
                == 1L,
            "cross-stack uid 90003 balance_after == 1");
        check(
            queryLong(
                    conn,
                    "SELECT balance FROM economy_system_account "
                        + "WHERE account = 'system:jewel_socket' AND asset = 'GOLD'")
                == 1500L,
            "system:jewel_socket GOLD == 1500");
        assertDoubleEntryBalanced(conn);
      }
    }
  }

  private static void verifyRejectionAndAtomicRollbacks(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Insufficient gold -> full rollback
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 999_999L, false);
                    L064_P12TransformLedgerGuard.deductGoldAndRecord(
                        conn, journal, 101, L064_P12TransformLedgerGuard.SINK_REFORGE_DICE, 999_999L);
                    return null;
                  }),
          "insufficient gold rejected");

      // 2. Gold deducted then insufficient material -> both gold and ledger rolled back
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 5000L, true);
                    L064_P12TransformLedgerGuard.deductGoldAndRecord(
                        conn, journal, 101, L064_P12TransformLedgerGuard.SINK_REFORGE_DICE, 5000L);
                    L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                        conn,
                        journal,
                        101,
                        L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                        1000L,
                        "Mat_Dice_Stone",
                        99);
                    return null;
                  }),
          "insufficient material rolls back prior gold deduction and ledger");

      // 3. Stale/concurrent stack count mismatch -> rolled back
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE, 0L, true);
                    L064_P12TransformLedgerGuard.deductStackRowAndRecord(
                        conn,
                        journal,
                        101,
                        L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                        1001L,
                        "Mat_Dice_Stone",
                        9,
                        2);
                    return null;
                  }),
          "concurrent stack count mismatch rejected");

      // 4. Ownership mismatch (char 202 trying to consume char 101 row) -> rolled back
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE, 0L, true);
                    L064_P12TransformLedgerGuard.deductStackRowAndRecord(
                        conn,
                        journal,
                        202,
                        L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                        1001L,
                        "Mat_Dice_Stone",
                        5,
                        1);
                    return null;
                  }),
          "ownership mismatch rejected");

      // 5. Mismatched itemId on full-stack delete -> rolled back
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP, 0L, true);
                    L064_P12TransformLedgerGuard.deductStackRowAndRecord(
                        conn,
                        journal,
                        101,
                        L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                        1004L,
                        "Wrong_Item_Id",
                        1,
                        1);
                    return null;
                  }),
          "itemId mismatch on full-stack delete rejected");

      // 6. Invalid/diverged walletAfter passed to recordGoldConsume -> rolled back
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 1000L, false);
                    L064_P12TransformLedgerGuard.recordGoldConsume(
                        conn,
                        journal,
                        101,
                        L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                        1000L,
                        new long[] {19000L, 500L});
                    return null;
                  }),
          "diverged walletAfter rejected by StockIdentity.assertWallet");

      // 7. Active custody conflict in trade_escrow_items -> StockIdentity.owned rejects
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO trade_escrow_items(state, item_uid) VALUES ('HELD', 90001)");
      }
      expectRejection(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    UnifiedGameLedgerRepository journal =
                        L064_P12TransformLedgerGuard.openLedgerIfActive(
                            conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 0L, true);
                    L064_P12TransformLedgerGuard.deductStackRowAndRecord(
                        conn,
                        journal,
                        101,
                        L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                        1001L,
                        "Mat_Dice_Stone",
                        5,
                        1);
                    return null;
                  }),
          "duplicate custody in trade_escrow_items rejected");

      // Verify zero dirty writes across wallet, inventory, and ledger tables
      try (Connection conn = db.open()) {
        check(queryLong(conn, "SELECT gold FROM game_character WHERE id = 101") == 20000L,
            "wallet gold untouched after all rollbacks");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1001") == 5L,
            "Mat_Dice_Stone untouched after all rollbacks");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1004") == 1L,
            "Mat_Star_Level untouched after all rollbacks");
        check(tableRowCountOrZero(conn, "economy_ledger_tx") == 0L,
            "zero economy_ledger_tx rows after all rollbacks");
        check(tableRowCountOrZero(conn, "economy_double_entry_journal") == 0L,
            "zero economy_double_entry_journal rows after all rollbacks");
      }
    }
  }

  private static void verifyLegacyFallbackAndIsolatedSchema(Path tempDir) throws Exception {
    // Part A: jfzr.ledger.legacyFallback=true silently degrades while preserving deductions
    Path fallbackDb = tempDir.resolve("legacy-fallback.db");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try (Database db = new Database(fallbackDb.toString())) {
      seedFullStockSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_REFORGE_DICE_WIRE, 5000L, true);
            check(journal == null, "legacyFallback=true returns null journal");
            L064_P12TransformLedgerGuard.deductGoldAndRecord(
                conn, journal, 101, L064_P12TransformLedgerGuard.SINK_REFORGE_DICE, 5000L);
            L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                conn,
                journal,
                101,
                L064_P12TransformLedgerGuard.SINK_REFORGE_DICE,
                1000L,
                "Mat_Dice_Stone",
                2);
            return null;
          });
      try (Connection conn = db.open()) {
        check(queryLong(conn, "SELECT gold FROM game_character WHERE id = 101") == 15000L,
            "legacy fallback still deducts gold");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1001") == 3L,
            "legacy fallback still deducts material");
        check(tableRowCountOrZero(conn, "economy_ledger_tx") == 0L,
            "legacy fallback writes 0 ledger tx rows");
      }
    } finally {
      System.clearProperty("jfzr.ledger.legacyFallback");
    }

    // Part B: Minimal isolated schema missing StockIdentity columns degrades cleanly
    Path minimalDb = tempDir.resolve("minimal-schema.db");
    try (Database db = new Database(minimalDb.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, gold INTEGER, dia INTEGER)");
        st.execute("INSERT INTO game_character(id, gold, dia) VALUES (101, 10000, 0)");
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY, character_id INTEGER, slot_index INTEGER, "
                + "item_id TEXT, stack_count INTEGER, equipped INTEGER DEFAULT 0)");
        st.execute(
            "INSERT INTO character_inventory(id, character_id, slot_index, item_id, stack_count, equipped) "
                + "VALUES (1001, 101, 1, 'Mat_Dice_Stone', 4, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      dao.runAtomic(
          true,
          conn -> {
            UnifiedGameLedgerRepository journal =
                L064_P12TransformLedgerGuard.openLedgerIfActive(
                    conn, P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE, 1000L, true);
            check(journal == null, "minimal schema without StockIdentity columns returns null journal");
            L064_P12TransformLedgerGuard.deductGoldAndRecord(
                conn, journal, 101, L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE, 1000L);
            L064_P12TransformLedgerGuard.deductMaterialStacksAndRecord(
                conn,
                journal,
                101,
                L064_P12TransformLedgerGuard.SINK_STAR_ENGRAVE,
                0L,
                "Mat_Dice_Stone",
                1);
            return null;
          });
      try (Connection conn = db.open()) {
        check(queryLong(conn, "SELECT gold FROM game_character WHERE id = 101") == 9000L,
            "minimal schema still deducts gold");
        check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id = 1001") == 3L,
            "minimal schema still deducts material");
      }
    }
  }

  private static void seedFullStockSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL, "
              + "updated_at TEXT DEFAULT (datetime('now')))");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (101, 20000, 500)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (202, 20000, 500)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, slot_key TEXT NOT NULL, item_id TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "expire_time TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE trade_escrow_items ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, slot_key, item_id, stack_count, equipped, item_serial, item_serial_hi) "
              + "VALUES (1000, 101, 0, 0, '0:0', 'Dice_Target', 1, 0, 90000, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, slot_key, item_id, stack_count, equipped, item_serial, item_serial_hi) "
              + "VALUES (1001, 101, 0, 1, '0:1', 'Mat_Dice_Stone', 5, 0, 90001, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, slot_key, item_id, stack_count, equipped, item_serial, item_serial_hi) "
              + "VALUES (1002, 101, 0, 2, '0:2', 'Mat_Star_Piece', 1, 0, 90002, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, slot_key, item_id, stack_count, equipped, item_serial, item_serial_hi) "
              + "VALUES (1003, 101, 0, 3, '0:3', 'Mat_Star_Piece', 3, 0, 90003, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, tab, slot_index, slot_key, item_id, stack_count, equipped, item_serial, item_serial_hi) "
              + "VALUES (1004, 101, 0, 4, '0:4', 'Mat_Star_Level', 1, 0, 90004, 0)");
    }
  }

  private static void assertDoubleEntryBalanced(Connection conn) throws SQLException {
    check(
        queryLong(conn, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal")
            == 0L,
        "global SUM(delta_amount) == 0");
    check(
        queryLong(
                conn,
                "SELECT count(*) FROM ("
                    + "SELECT tx_id, pair_no FROM economy_double_entry_journal "
                    + "GROUP BY tx_id, pair_no "
                    + "HAVING count(*) <> 2 OR SUM(delta_amount) <> 0 OR SUM(side) <> 0)")
            == 0L,
        "every (tx_id, pair_no) has balanced debit/credit pair");
  }

  private static void expectRejection(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      check(true, label);
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static long tableRowCountOrZero(Connection conn, String tableName) throws SQLException {
    long exists =
        queryLong(
            conn, "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = ?", tableName);
    if (exists == 0L) {
      return 0L;
    }
    return queryLong(conn, "SELECT count(*) FROM " + tableName);
  }

  private static long queryLong(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "query returned row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
