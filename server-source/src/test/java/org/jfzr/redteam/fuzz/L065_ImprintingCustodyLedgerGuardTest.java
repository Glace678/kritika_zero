// 【模块职责】实弹验证 L065 印记跨表托管拦截、非活跃托管免误杀、正常穿戴/卸下/合成/分解与双式账本借贷守恒。
// 【上游入口与下游输出】独立 JVM 入口测试，使用临时 SQLite 文件库驱动 L065_ImprintingCustodyLedgerGuard 与真实双式账本表。
// 【线程模型与不变量】每组用例使用独立临时数据库与 PRAGMA foreign_keys=ON；事务拒绝后必回滚且库存/钱包/账本零残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更托管表或账本科目时同步更新本测试的 6 表矩阵与借贷平账断言。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.redteam.guards.L065_ImprintingCustodyLedgerGuard;
import org.jfzr.redteam.guards.L065_ImprintingCustodyLedgerGuard.StackDelta;

public final class L065_ImprintingCustodyLedgerGuardTest {
  private static final long OWNER_ID = 7001L;
  private static final long BASE_UID = 0x00000007_00004101L;
  private static final long SECOND_UID = 0x00000007_00004102L;
  private static final long OUTPUT_UID = 0x00000007_00005101L;
  private static final String IMP_ITEM = "Imprinting_Atk_01";
  private static int checks;

  private L065_ImprintingCustodyLedgerGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l065-imprinting-custody-ledger-");
    try {
      testAllSixActiveExternalCustodyTablesRejectAllOperations(tempDir);
      testInactiveCustodyRecordsDoNotBlockValidOperations(tempDir);
      testNormalEquipAndUnequipCustodyAndPostMutationAssert(tempDir);
      testComposeDoubleEntryLedgerBalanceAndIdempotency(tempDir);
      testDisassembleDoubleEntryLedgerBalanceAndIdempotency(tempDir);
      testMinimalDbBoundaryAndLegacyFallbackToggle(tempDir);
      System.out.println("PASS L065_ImprintingCustodyLedgerGuardTest checks=" + checks);
    } finally {
      deleteDirectory(tempDir);
    }
  }

  private static void testAllSixActiveExternalCustodyTablesRejectAllOperations(Path tempDir)
      throws Exception {
    long hi = BASE_UID >>> 32;
    long lo = BASE_UID & 0xFFFFFFFFL;

    verifyExternalCustodyRejection(tempDir, "economy_auction_escrow", conn -> {
      exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + BASE_UID + ")");
    });
    verifyExternalCustodyRejection(tempDir, "auction_listings", conn -> {
      exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', " + BASE_UID + ")");
    });
    verifyExternalCustodyRejection(tempDir, "mail_attachments", conn -> {
      exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
    });
    verifyExternalCustodyRejection(tempDir, "trade_escrow_items", conn -> {
      exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
    });
    verifyExternalCustodyRejection(tempDir, "p14_salvage_recovery", conn -> {
      exec(conn, "CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
      exec(conn, "INSERT INTO p14_salvage_recovery(ticket, item_serial, item_serial_hi) VALUES(1, "
          + lo + ", " + hi + ")");
    });
    verifyExternalCustodyRejection(tempDir, "track2_merchant_sale", conn -> {
      exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(1, 1, "
          + lo + ", " + hi + ")");
    });
    System.out.println("PASS 6 external active custody tables rejected equip/unequip/compose/disassemble with rollback");
  }

  private static void verifyExternalCustodyRejection(Path tempDir, String tableName, SqlAction setup)
      throws Exception {
    Path dbPath = tempDir.resolve("custody-" + tableName + ".db");
    try (Connection conn = openTempDb(dbPath)) {
      createBaseSchema(conn);
      insertImprintingRow(conn, 10L, OWNER_ID, BASE_UID, IMP_ITEM, 2, 0, 0, 0);
      insertWallet(conn, OWNER_ID, 50);
      setup.run(conn);

      check(L065_ImprintingCustodyLedgerGuard.isRowExternallyEscrowed(conn, 10L),
          tableName + " 活跃托管行必须被 isRowExternallyEscrowed 识别");

      // Simulate equip (0x2D1E), unequip (0xD823), compose (0xDE4F), disassemble (0x1C9A)
      for (String op : List.of("equip", "unequip", "compose", "disassemble")) {
        exec(conn, "BEGIN IMMEDIATE");
        boolean rejected = false;
        try {
          L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 10L);
        } catch (BusinessRejectionException expected) {
          rejected = true;
        } finally {
          exec(conn, "ROLLBACK");
        }
        check(rejected, tableName + " 必须在 " + op + " 事务内抛出 BusinessRejectionException");
      }

      check(queryLong(conn, "SELECT stack_count FROM character_inventory WHERE id=10") == 2L,
          tableName + " 回滚后背包堆叠数必须不变");
      check(queryLong(conn, "SELECT equipped FROM character_inventory WHERE id=10") == 0L,
          tableName + " 回滚后背包穿戴态必须不变");
      check(queryLong(conn, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=?", OWNER_ID) == 50L,
          tableName + " 回滚后印记币余额必须不变");
      check(!StockIdentity.table(conn, "economy_double_entry_journal"),
          tableName + " 被拒后不得产生双式账本分录");
    }
  }

  private static void testInactiveCustodyRecordsDoNotBlockValidOperations(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("inactive-custody.db");
    long hi = BASE_UID >>> 32;
    long lo = BASE_UID & 0xFFFFFFFFL;
    try (Connection conn = openTempDb(dbPath)) {
      createBaseSchema(conn);
      createAllExternalCustodyTables(conn);
      insertImprintingRow(conn, 20L, OWNER_ID, BASE_UID, IMP_ITEM, 1, 0, 0, 0);
      insertWallet(conn, OWNER_ID, 0);

      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES"
          + "(1, 'SOLD', " + BASE_UID + "),"
          + "(2, 'CANCELLED', " + BASE_UID + "),"
          + "(3, 'EXPIRED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES"
          + "(1, 'CLAIMED', " + BASE_UID + "),"
          + "(2, 'RETURNED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES"
          + "(1, 'SETTLED', " + BASE_UID + "),"
          + "(2, 'RETURNED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES"
          + "(1, 0, " + lo + ", " + hi + ")");

      check(!L065_ImprintingCustodyLedgerGuard.isRowExternallyEscrowed(conn, 20L),
          "历史非活跃托管记录不得被误判为外部托管");
      long uid = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 20L);
      check(uid == BASE_UID, "存在历史非活跃托管记录时应正常放行并返回完整 UID");
    }
    System.out.println("PASS inactive/historical custody records do not falsely block valid imprinting");
  }

  private static void testNormalEquipAndUnequipCustodyAndPostMutationAssert(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("equip-unequip.db");
    try (Connection conn = openTempDb(dbPath)) {
      createBaseSchema(conn);
      createAllExternalCustodyTables(conn);
      insertImprintingRow(conn, 30L, OWNER_ID, BASE_UID, IMP_ITEM, 2, 0, 0, 0);

      exec(conn, "BEGIN IMMEDIATE");
      long uid = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 30L);
      check(uid == BASE_UID, "穿戴前托管校验应返回真实 UID");
      exec(conn, "UPDATE character_inventory SET stack_count=1 WHERE id=30");
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, uid, IMP_ITEM, 1);
      exec(conn, "COMMIT");

      expectRejected(
          () -> L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, uid, IMP_ITEM, 2),
          "剩余堆叠不匹配时 verifyPostMutationStack 必须拒绝");

      // Unequip single equipped row back to bag
      insertImprintingRow(conn, 31L, OWNER_ID, SECOND_UID, IMP_ITEM, 1, 1, -1, 0);
      exec(conn, "BEGIN IMMEDIATE");
      long eqUid = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 31L);
      check(eqUid == SECOND_UID, "卸下前托管校验应放行合法穿戴实例");
      exec(conn, "UPDATE character_inventory SET equipped=0, slot_index=1 WHERE id=31");
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, eqUid, IMP_ITEM, 1);
      exec(conn, "COMMIT");
    }
    System.out.println("PASS normal equip/unequip custody pass & post-mutation stack assertion");
  }

  private static void testComposeDoubleEntryLedgerBalanceAndIdempotency(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("compose-ledger.db");
    try (Connection conn = openTempDb(dbPath)) {
      createBaseSchema(conn);
      createAllExternalCustodyTables(conn);
      insertImprintingRow(conn, 40L, OWNER_ID, BASE_UID, IMP_ITEM, 1, 0, 0, 0);
      insertImprintingRow(conn, 41L, OWNER_ID, SECOND_UID, IMP_ITEM, 2, 0, 1, 0);
      insertWallet(conn, OWNER_ID, 100);

      exec(conn, "BEGIN IMMEDIATE");
      long uid1 = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 40L);
      long uid2 = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 41L);
      exec(conn, "DELETE FROM character_inventory WHERE id=40");
      exec(conn, "UPDATE character_inventory SET stack_count=1 WHERE id=41");
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, uid1, IMP_ITEM, 0);
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, uid2, IMP_ITEM, 1);

      exec(conn, "UPDATE p8_imprinting_wallet SET coin_count=80 WHERE character_id=" + OWNER_ID);
      insertImprintingRow(conn, 42L, OWNER_ID, OUTPUT_UID, IMP_ITEM, 1, 0, 2, 1);
      long outUid = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 42L);
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, outUid, IMP_ITEM, 1);

      boolean written = L065_ImprintingCustodyLedgerGuard.recordComposeLedger(
          conn,
          OWNER_ID,
          "imp:compose:req-1",
          List.of(
              new StackDelta(uid1, IMP_ITEM, 1, 0),
              new StackDelta(uid2, IMP_ITEM, 1, 1)),
          20,
          80,
          List.of(new StackDelta(outUid, IMP_ITEM, 1, 1)));
      check(written, "启用双式账本时合成记账必须返回 true");
      exec(conn, "COMMIT");

      check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=? AND request_key=?",
          L065_ImprintingCustodyLedgerGuard.OPCODE_IMPRINTING_COMPOSE, "imp:compose:req-1") == 1L,
          "economy_ledger_tx 必须记录 0xDE4F 合成事务");
      check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 8L,
          "2 条消耗堆叠 + 1 条印记币扣除 + 1 条产出堆叠应写入 8 条双式分录");
      check(queryLong(conn, "SELECT SUM(delta_amount) FROM economy_double_entry_journal") == 0L,
          "合成双式分录全表借贷净额必须为 0");
      check(queryLong(conn,
          "SELECT balance_after FROM economy_double_entry_journal"
              + " WHERE asset_type=? AND item_uid=? AND side=-1",
          L065_ImprintingCustodyLedgerGuard.IMPRINTING_COIN_ASSET,
          L065_ImprintingCustodyLedgerGuard.imprintingCoinUid(OWNER_ID)) == 80L,
          "印记币扣除分录必须记录真实余额 80");
      check(queryLong(conn,
          "SELECT balance FROM economy_system_account WHERE account=? AND asset=?",
          "system:" + L065_ImprintingCustodyLedgerGuard.LEDGER_ACCOUNT_COMPOSE,
          L065_ImprintingCustodyLedgerGuard.IMPRINTING_COIN_ASSET) == 20L,
          "系统合成账户应累计 20 印记币");

      // Duplicate request_key must be rejected and rolled back
      exec(conn, "BEGIN IMMEDIATE");
      boolean dupRejected = false;
      try {
        L065_ImprintingCustodyLedgerGuard.recordComposeLedger(
            conn,
            OWNER_ID,
            "imp:compose:req-1",
            List.of(new StackDelta(uid2, IMP_ITEM, 1, 0)),
            20,
            60,
            List.of(new StackDelta(outUid, IMP_ITEM, 1, 2)));
      } catch (BusinessRejectionException expected) {
        dupRejected = true;
      } finally {
        exec(conn, "ROLLBACK");
      }
      check(dupRejected, "重复 request_key 合成提交必须抛出 BusinessRejectionException");
      check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 8L,
          "重复提交回滚后双式分录行数不得增加");
    }
    System.out.println("PASS compose (0xDE4F) double-entry ledger balance & request_key idempotency");
  }

  private static void testDisassembleDoubleEntryLedgerBalanceAndIdempotency(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("disassemble-ledger.db");
    try (Connection conn = openTempDb(dbPath)) {
      createBaseSchema(conn);
      createAllExternalCustodyTables(conn);
      insertImprintingRow(conn, 50L, OWNER_ID, BASE_UID, IMP_ITEM, 3, 0, 0, 0);
      insertWallet(conn, OWNER_ID, 10);

      exec(conn, "BEGIN IMMEDIATE");
      long uid = L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 50L);
      exec(conn, "UPDATE character_inventory SET stack_count=1 WHERE id=50");
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, uid, IMP_ITEM, 1);
      exec(conn, "UPDATE p8_imprinting_wallet SET coin_count=12 WHERE character_id=" + OWNER_ID);

      boolean written = L065_ImprintingCustodyLedgerGuard.recordDisassembleLedger(
          conn,
          OWNER_ID,
          "imp:disasm:req-1",
          List.of(new StackDelta(uid, IMP_ITEM, 2, 1)),
          2,
          12);
      check(written, "启用双式账本时分解记账必须返回 true");
      exec(conn, "COMMIT");

      check(queryLong(conn, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=? AND request_key=?",
          L065_ImprintingCustodyLedgerGuard.OPCODE_IMPRINTING_DISASSEMBLE, "imp:disasm:req-1") == 1L,
          "economy_ledger_tx 必须记录 0x1C9A 分解事务");
      check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 4L,
          "1 条消耗堆叠 + 1 条印记币入账应写入 4 条双式分录");
      check(queryLong(conn, "SELECT SUM(delta_amount) FROM economy_double_entry_journal") == 0L,
          "分解双式分录全表借贷净额必须为 0");
      check(queryLong(conn,
          "SELECT balance_after FROM economy_double_entry_journal"
              + " WHERE asset_type=? AND item_uid=? AND side=1",
          L065_ImprintingCustodyLedgerGuard.IMPRINTING_COIN_ASSET,
          L065_ImprintingCustodyLedgerGuard.imprintingCoinUid(OWNER_ID)) == 12L,
          "印记币入账分录必须记录真实余额 12");
      check(queryLong(conn,
          "SELECT balance FROM economy_system_account WHERE account=? AND asset=?",
          "system:" + L065_ImprintingCustodyLedgerGuard.LEDGER_ACCOUNT_DISASSEMBLE,
          L065_ImprintingCustodyLedgerGuard.IMPRINTING_COIN_ASSET) == -2L,
          "系统分解账户应记录 -2 印记币支出");

      // Duplicate request_key must be rejected
      exec(conn, "BEGIN IMMEDIATE");
      boolean dupRejected = false;
      try {
        L065_ImprintingCustodyLedgerGuard.recordDisassembleLedger(
            conn,
            OWNER_ID,
            "imp:disasm:req-1",
            List.of(new StackDelta(uid, IMP_ITEM, 1, 0)),
            1,
            13);
      } catch (BusinessRejectionException expected) {
        dupRejected = true;
      } finally {
        exec(conn, "ROLLBACK");
      }
      check(dupRejected, "重复 request_key 分解提交必须抛出 BusinessRejectionException");
      check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 4L,
          "重复分解回滚后双式分录行数不得增加");
    }
    System.out.println("PASS disassemble (0x1C9A) double-entry ledger balance & request_key idempotency");
  }

  private static void testMinimalDbBoundaryAndLegacyFallbackToggle(Path tempDir) throws Exception {
    // 1. Minimal DB WITHOUT identity columns AND WITH external custody table -> fail-closed
    Path failClosedDb = tempDir.resolve("minimal-fail-closed.db");
    try (Connection conn = openTempDb(failClosedDb)) {
      exec(conn, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL)");
      exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO character_inventory(id, character_id, item_id, stack_count) VALUES(1, "
          + OWNER_ID + ", '" + IMP_ITEM + "', 1)");
      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', 1)");

      check(!StockIdentity.hasIdentityColumns(conn), "最小库应缺少序列身份列");
      expectRejected(() -> L065_ImprintingCustodyLedgerGuard.isRowExternallyEscrowed(conn, 1L),
          "缺身份列且存在外部托管表时 isRowExternallyEscrowed 必须 fail-closed 拒绝");
      expectRejected(() -> L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 1L),
          "缺身份列且存在外部托管表时 requireUnescrowedOwnedUid 必须 fail-closed 拒绝");
    }

    // 2. Minimal DB WITHOUT identity columns AND WITHOUT external custody tables -> explicit safe fallback
    Path minimalSafeDb = tempDir.resolve("minimal-safe.db");
    try (Connection conn = openTempDb(minimalSafeDb)) {
      exec(conn, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL)");
      exec(conn, "INSERT INTO character_inventory(id, character_id, item_id, stack_count) VALUES(7, "
          + OWNER_ID + ", '" + IMP_ITEM + "', 2)");

      check(!L065_ImprintingCustodyLedgerGuard.isRowExternallyEscrowed(conn, 7L),
          "无外部托管表的纯最小库不应误报外部托管");
      check(L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID, 7L) == 7L,
          "无外部托管表的纯最小库应回退返回 rowId");
      L065_ImprintingCustodyLedgerGuard.verifyPostMutationStack(conn, OWNER_ID, 7L, IMP_ITEM, 2);
      checks++;
      expectRejected(() -> L065_ImprintingCustodyLedgerGuard.requireUnescrowedOwnedUid(conn, OWNER_ID + 1L, 7L),
          "跨角色归属在最小库仍必须拒绝");
    }

    // 3. Legacy fallback toggle disables ledger writing cleanly
    String previous = System.getProperty("jfzr.ledger.legacyFallback");
    Path toggleDb = tempDir.resolve("legacy-fallback.db");
    try (Connection conn = openTempDb(toggleDb)) {
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      check(!UnifiedGameLedgerRepository.enabled(), "开启 legacyFallback 后账本应禁用");
      boolean written = L065_ImprintingCustodyLedgerGuard.recordDisassembleLedger(
          conn, OWNER_ID, "imp:legacy:1", List.of(new StackDelta(BASE_UID, IMP_ITEM, 1, 0)), 1, 1);
      check(!written, "legacyFallback 开启时记账应返回 false 且不建表");
      check(!StockIdentity.table(conn, "economy_double_entry_journal"),
          "legacyFallback 开启时不应创建双式账本表");
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", previous);
      }
    }
    System.out.println("PASS minimal-DB fail-closed boundary & legacyFallback toggle");
  }

  private static Connection openTempDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    exec(conn, "PRAGMA foreign_keys=ON");
    return conn;
  }

  private static void createBaseSchema(Connection conn) throws SQLException {
    exec(conn, """
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY,
          character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL DEFAULT 0,
          slot_index INTEGER NOT NULL DEFAULT 0,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL,
          stack_count INTEGER NOT NULL,
          equipped INTEGER NOT NULL DEFAULT 0,
          tab INTEGER NOT NULL DEFAULT 3,
          enhance_level INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(conn, """
        CREATE TABLE p8_imprinting_wallet (
          character_id INTEGER PRIMARY KEY,
          coin_count INTEGER NOT NULL DEFAULT 0
        )
        """);
  }

  private static void createAllExternalCustodyTables(Connection conn) throws SQLException {
    exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
    exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
  }

  private static void insertImprintingRow(
      Connection conn,
      long rowId,
      long owner,
      long uid,
      String itemId,
      int stackCount,
      int equipped,
      int slotIndex,
      int grade)
      throws SQLException {
    String sql = """
        INSERT INTO character_inventory(
          id, character_id, slot_key, slot_index, item_serial, item_serial_hi,
          item_id, stack_count, equipped, tab, enhance_level)
        VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, 3, ?)
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      ps.setInt(3, Math.max(0, slotIndex));
      ps.setInt(4, slotIndex);
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.setString(7, itemId);
      ps.setInt(8, stackCount);
      ps.setInt(9, equipped);
      ps.setInt(10, grade);
      ps.executeUpdate();
    }
  }

  private static void insertWallet(Connection conn, long owner, int coins) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO p8_imprinting_wallet(character_id, coin_count) VALUES(?, ?)")) {
      ps.setLong(1, owner);
      ps.setInt(2, coins);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Expected scalar result for SQL: " + sql);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectRejected(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError(message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }

  private static void deleteDirectory(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run(Connection conn) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
