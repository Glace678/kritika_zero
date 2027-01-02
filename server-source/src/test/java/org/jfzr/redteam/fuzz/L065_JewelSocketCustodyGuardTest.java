// 【模块职责】实弹验证 L065_JewelSocketCustodyGuard 的同槽穿戴消歧、6 张托管表拒单、旧库降级边界与双式账本借贷守恒。
// 【上游入口与下游输出】独立临时 SQLite 库直驱 L065_JewelSocketCustodyGuard 全静态契约；退出码 0 代表全矩阵断言通过。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 文件并启用 foreign_keys；测试结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整胶囊契约或托管表清单时同步补齐本测试矩阵并用 java -ea 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.redteam.guards.L065_JewelSocketCustodyGuard;
import org.jfzr.redteam.guards.L065_JewelSocketCustodyGuard.DisambiguatedItem;

public final class L065_JewelSocketCustodyGuardTest {
  private static final int CHAR_ID = 7001;
  private static final long EQUIP_UID = 0x00000002_00001001L;
  private static final long MAT_UID = 0x00000002_00002002L;
  private static final long JEWEL_IN_UID = 0x00000002_00003003L;
  private static final long JEWEL_OUT_UID = 0x00000002_00004004L;
  private static int checks;

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private L065_JewelSocketCustodyGuardTest() {}

  public static void main(String[] args) throws Exception {
    testSlotDisambiguationAndDirtyDuplicateRejection();
    testTimedAndExpiredItemRejection();
    testCustodyRejectionAcrossAllSixEscrowTables();
    testPostConsumeAndPostWalletInvariants();
    testLegacyMinimalSchemaCompatibility();
    testDoubleEntryLedgerConservationAndRollback();
    System.out.println("PASS L065_JewelSocketCustodyGuardTest checks=" + checks);
  }

  private static void testSlotDisambiguationAndDirtyDuplicateRejection() throws Exception {
    Path dir = Files.createTempDirectory("l065-disambig-");
    try (Connection conn = openTempDb(dir.resolve("disambig.db"))) {
      createFullSchema(conn);
      insertItem(conn, 10L, CHAR_ID, 0, 0, 1, EQUIP_UID, "Weapon_Worn_01", 1, null);
      insertItem(conn, 11L, CHAR_ID, 0, 0, 0, EQUIP_UID + 1, "Weapon_Bag_01", 1, null);

      DisambiguatedItem picked = L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 0, false, false);
      check(picked.id() == 11L && picked.equipped() == 0 && "Weapon_Bag_01".equals(picked.itemId()),
          "same (tab=0,slot=0) equipped+bag disambiguates to unequipped bag row");

      DisambiguatedItem bagOnly = L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 0, true, false);
      check(bagOnly.id() == 11L, "requireUnequipped=true returns bag row");

      insertItem(conn, 12L, CHAR_ID, 0, 1, 1, EQUIP_UID + 2, "Weapon_Worn_Only", 1, null);
      DisambiguatedItem wornOnly = L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 1, false, false);
      check(wornOnly.id() == 12L && wornOnly.equipped() == 1,
          "only equipped=1 row returns equipped item");
      expectRejected(() -> L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 1, true, false), "requireUnequipped=true rejects equipped-only slot");

      insertItem(conn, 13L, CHAR_ID, 0, 2, 0, EQUIP_UID + 3, "Dirty_Bag_A", 1, null);
      insertItem(conn, 14L, CHAR_ID, 0, 2, 0, EQUIP_UID + 4, "Dirty_Bag_B", 1, null);
      expectRejected(() -> L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 2, false, false), "duplicate unequipped rows must be rejected");

      insertItem(conn, 15L, CHAR_ID, 0, 3, 1, EQUIP_UID + 5, "Dirty_Worn_A", 1, null);
      insertItem(conn, 16L, CHAR_ID, 0, 3, 1, EQUIP_UID + 6, "Dirty_Worn_B", 1, null);
      expectRejected(() -> L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 0, 3, false, false), "duplicate equipped rows must be rejected");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void testTimedAndExpiredItemRejection() throws Exception {
    Path dir = Files.createTempDirectory("l065-timed-");
    try (Connection conn = openTempDb(dir.resolve("timed.db"))) {
      createFullSchema(conn);
      insertItem(conn, 20L, CHAR_ID, 2, 0, 0, JEWEL_IN_UID, "Jewel_Timed", 3, "2099-12-31T23:59:59Z");
      insertItem(conn, 21L, CHAR_ID, 2, 1, 0, JEWEL_IN_UID + 1, "Jewel_Expired", 3, "2020-01-01T00:00:00Z");

      DisambiguatedItem allowedNonPerm = L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 2, 0, true, false);
      check(allowedNonPerm.id() == 20L, "future timed item allowed when requirePermanent=false");

      expectRejected(() -> L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 2, 0, true, true), "timed jewel rejected when requirePermanent=true");
      expectRejected(() -> L065_JewelSocketCustodyGuard.loadDisambiguatedOwnedItem(
          conn, CHAR_ID, 2, 1, true, false), "expired item always rejected");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void testCustodyRejectionAcrossAllSixEscrowTables() throws Exception {
    long hi = EQUIP_UID >>> 32;
    long lo = EQUIP_UID & 0xFFFFFFFFL;

    verifyEscrowTableBlocks("auction_listings(ACTIVE)", conn ->
        exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', " + EQUIP_UID + ")"));
    verifyEscrowTableBlocks("trade_escrow_items(HELD)", conn ->
        exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'HELD', " + EQUIP_UID + ")"));
    verifyEscrowTableBlocks("mail_attachments(HELD)", conn ->
        exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + EQUIP_UID + ")"));
    verifyEscrowTableBlocks("economy_auction_escrow", conn ->
        exec(conn, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + EQUIP_UID + ")"));
    verifyEscrowTableBlocks("p14_salvage_recovery", conn ->
        exec(conn, "INSERT INTO p14_salvage_recovery(ticket, item_serial, item_serial_hi) VALUES(1, " + lo + ", " + hi + ")"));
    verifyEscrowTableBlocks("track2_merchant_sale(was_full=1)", conn ->
        exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(1, 1, " + lo + ", " + hi + ")"));

    Path dir = Files.createTempDirectory("l065-released-");
    try (Connection conn = openTempDb(dir.resolve("released.db"))) {
      createFullSchema(conn);
      insertItem(conn, 30L, CHAR_ID, 0, 0, 0, EQUIP_UID, "Weapon_Clean", 1, null);
      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'CANCELLED', " + EQUIP_UID + ")");
      exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'SETTLED', " + EQUIP_UID + ")");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'CLAIMED', " + EQUIP_UID + ")");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(1, 0, " + lo + ", " + hi + ")");

      long uid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 30L);
      check(uid == EQUIP_UID, "released escrow records do not false-positive block owned item");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyEscrowTableBlocks(String label, SqlConsumer setup) throws Exception {
    Path dir = Files.createTempDirectory("l065-escrow-");
    try (Connection conn = openTempDb(dir.resolve("escrow.db"))) {
      createFullSchema(conn);
      insertItem(conn, 30L, CHAR_ID, 0, 0, 0, EQUIP_UID, "Weapon_Escrowed", 1, null);
      setup.accept(conn);
      expectRejected(() -> L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 30L),
          label + " must trigger BusinessRejectionException");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void testPostConsumeAndPostWalletInvariants() throws Exception {
    Path dir = Files.createTempDirectory("l065-post-");
    try (Connection conn = openTempDb(dir.resolve("post.db"))) {
      createFullSchema(conn);
      insertCharacter(conn, CHAR_ID, 10_000L, 50L);
      insertItem(conn, 40L, CHAR_ID, 1, 0, 0, MAT_UID, "Mat_Drill_01", 5, null);

      long matUid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 40L);
      check(matUid == MAT_UID, "material UID resolved");

      exec(conn, "UPDATE character_inventory SET stack_count = 3 WHERE id = 40");
      L065_JewelSocketCustodyGuard.verifyPostConsumeStack(conn, CHAR_ID, matUid, "Mat_Drill_01", 3);
      checks++;
      expectRejected(() -> L065_JewelSocketCustodyGuard.verifyPostConsumeStack(
          conn, CHAR_ID, matUid, "Mat_Drill_01", 4), "mismatched remaining stack rejected");
      expectRejected(() -> L065_JewelSocketCustodyGuard.verifyPostConsumeStack(
          conn, CHAR_ID, 0L, "Mat_Drill_01", 3), "zero uid on full schema rejected");

      exec(conn, "DELETE FROM character_inventory WHERE id = 40");
      L065_JewelSocketCustodyGuard.verifyPostConsumeStack(conn, CHAR_ID, matUid, "Mat_Drill_01", 0);
      checks++;

      exec(conn, "UPDATE game_character SET gold = 8500 WHERE id = " + CHAR_ID);
      L065_JewelSocketCustodyGuard.verifyPostWallet(conn, CHAR_ID, 8500L, 50L);
      checks++;
      expectRejected(() -> L065_JewelSocketCustodyGuard.verifyPostWallet(conn, CHAR_ID, 8000L, 50L),
          "diverged wallet gold rejected");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void testLegacyMinimalSchemaCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("l065-legacy-");
    try (Connection conn = openTempDb(dir.resolve("legacy.db"))) {
      exec(conn, "CREATE TABLE character_inventory ("
          + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
          + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
      exec(conn, "INSERT INTO character_inventory(id, character_id, slot_index, item_id, stack_count, equipped) "
          + "VALUES(50, " + CHAR_ID + ", 0, 'Legacy_Weapon', 1, 0)");

      check(!L065_JewelSocketCustodyGuard.hasFullStockIdentitySchema(conn),
          "legacy minimal schema detected as non-full identity schema");
      long uid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 50L);
      check(uid == 0L, "legacy schema degrades cleanly to uid=0L after verifying row ownership");
      expectRejected(() -> L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 999L),
          "legacy schema still rejects missing row");
      L065_JewelSocketCustodyGuard.verifyPostConsumeStack(conn, CHAR_ID, 0L, "Legacy_Weapon", 0);
      checks++;
      UnifiedGameLedgerRepository ledger = L065_JewelSocketCustodyGuard.openLedgerIfEnabled(
          conn, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, "legacy-req-1");
      check(ledger == null, "legacy schema skips ledger creation cleanly");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void testDoubleEntryLedgerConservationAndRollback() throws Exception {
    Path dir = Files.createTempDirectory("l065-ledger-");
    try (Connection conn = openTempDb(dir.resolve("ledger.db"))) {
      createFullSchema(conn);
      insertCharacter(conn, CHAR_ID, 50_000L, 100L);
      insertItem(conn, 60L, CHAR_ID, 0, 0, 0, EQUIP_UID, "Weapon_Main_01", 1, null);
      insertItem(conn, 61L, CHAR_ID, 1, 0, 0, MAT_UID, "Mat_Drill_01", 10, null);
      insertItem(conn, 62L, CHAR_ID, 2, 0, 0, JEWEL_IN_UID, "Jewel_Ruby_Lv1", 4, null);

      runInTx(conn, () -> {
        long equipUid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 60L);
        long matUid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 61L);
        check(equipUid == EQUIP_UID && matUid == MAT_UID, "0x0459 custody checks pass");
        exec(conn, "UPDATE character_inventory SET stack_count = 8 WHERE id = 61");
        exec(conn, "UPDATE game_character SET gold = 48000 WHERE id = " + CHAR_ID);
        L065_JewelSocketCustodyGuard.verifyPostConsumeStack(conn, CHAR_ID, matUid, "Mat_Drill_01", 8);
        L065_JewelSocketCustodyGuard.verifyPostWallet(conn, CHAR_ID, 48000L, 100L);
        UnifiedGameLedgerRepository ledger = L065_JewelSocketCustodyGuard.openLedgerIfEnabled(
            conn, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, "l065-tx-0459");
        check(ledger != null, "ledger opened for 0x0459");
        L065_JewelSocketCustodyGuard.recordItemConsume(ledger, CHAR_ID, "Mat_Drill_01", matUid, 2, 8);
        L065_JewelSocketCustodyGuard.recordGoldConsume(ledger, CHAR_ID, 2000L, 48000L);
      });

      runInTx(conn, () -> {
        long jewelInUid = L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 62L);
        exec(conn, "UPDATE character_inventory SET stack_count = 1 WHERE id = 62");
        exec(conn, "UPDATE game_character SET gold = 45000 WHERE id = " + CHAR_ID);
        insertItem(conn, 63L, CHAR_ID, 2, 1, 0, JEWEL_OUT_UID, "Jewel_Ruby_Lv2", 1, null);
        L065_JewelSocketCustodyGuard.verifyPostConsumeStack(conn, CHAR_ID, jewelInUid, "Jewel_Ruby_Lv1", 1);
        L065_JewelSocketCustodyGuard.verifyPostWallet(conn, CHAR_ID, 45000L, 100L);
        UnifiedGameLedgerRepository ledger = L065_JewelSocketCustodyGuard.openLedgerIfEnabled(
            conn, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, "l065-tx-cc18");
        check(ledger != null, "ledger opened for 0xCC18");
        L065_JewelSocketCustodyGuard.recordItemConsume(ledger, CHAR_ID, "Jewel_Ruby_Lv1", jewelInUid, 3, 1);
        L065_JewelSocketCustodyGuard.recordGoldConsume(ledger, CHAR_ID, 3000L, 45000L);
        L065_JewelSocketCustodyGuard.recordItemGrant(ledger, CHAR_ID, "Jewel_Ruby_Lv2", JEWEL_OUT_UID, 1, 1);
      });

      verifyJournalConservation(conn, 2, 5);
      verifyBalanceAfterMatchesState(conn, "l065-tx-0459", "GOLD", 48000L, "system:jewel_socket_sink");
      verifyBalanceAfterMatchesState(conn, "l065-tx-cc18", "GOLD", 45000L, "system:jewel_socket_sink");
      verifyGrantEntry(conn, "l065-tx-cc18", "ITEM:Jewel_Ruby_Lv2", JEWEL_OUT_UID, 1L, "system:jewel_combine_source");

      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(99, 'ACTIVE', " + EQUIP_UID + ")");
      boolean rolledBack = false;
      conn.setAutoCommit(false);
      try {
        L065_JewelSocketCustodyGuard.requireOwnedUnescrowedUid(conn, CHAR_ID, 60L);
        conn.commit();
      } catch (BusinessRejectionException expected) {
        conn.rollback();
        rolledBack = true;
      } finally {
        conn.setAutoCommit(true);
      }
      check(rolledBack, "escrowed equipment rejects and rolls back transaction");
      verifyJournalConservation(conn, 2, 5);
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyJournalConservation(Connection conn, int expectedTxCount, int expectedPairs)
      throws SQLException {
    long txCount = queryLong(conn, "SELECT COUNT(*) FROM economy_ledger_tx");
    check(txCount == expectedTxCount, "economy_ledger_tx count matches " + expectedTxCount);
    long pairCount = queryLong(conn,
        "SELECT COUNT(*) FROM (SELECT tx_id, pair_no FROM economy_double_entry_journal GROUP BY tx_id, pair_no)");
    check(pairCount == expectedPairs, "double-entry pair count matches " + expectedPairs);
    long unbalanced = queryLong(conn,
        "SELECT COUNT(*) FROM ("
            + "SELECT tx_id, pair_no, SUM(delta_amount) AS net "
            + "FROM economy_double_entry_journal GROUP BY tx_id, pair_no HAVING net <> 0)");
    check(unbalanced == 0L, "every (tx_id, pair_no) has SUM(delta_amount) = 0");
  }

  private static void verifyBalanceAfterMatchesState(
      Connection conn, String reqKey, String asset, long expectedBalance, String expectedSink)
      throws SQLException {
    String sql = "SELECT j.balance_after, j.sink_account "
        + "FROM economy_double_entry_journal j "
        + "JOIN economy_ledger_tx t ON t.tx_id = j.tx_id "
        + "WHERE t.request_key = ? AND j.asset_type = ? AND j.side = -1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, reqKey);
      ps.setString(2, asset);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "debit entry exists for " + reqKey + " " + asset);
        check(rs.getLong(1) == expectedBalance, "balance_after matches real state " + expectedBalance);
        check(expectedSink.equals(rs.getString(2)), "sink_account matches " + expectedSink);
      }
    }
  }

  private static void verifyGrantEntry(
      Connection conn, String reqKey, String asset, long uid, long expectedBalance, String expectedSource)
      throws SQLException {
    String sql = "SELECT j.balance_after, j.source_account, j.item_uid "
        + "FROM economy_double_entry_journal j "
        + "JOIN economy_ledger_tx t ON t.tx_id = j.tx_id "
        + "WHERE t.request_key = ? AND j.asset_type = ? AND j.side = 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, reqKey);
      ps.setString(2, asset);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "credit grant entry exists for " + reqKey);
        check(rs.getLong(1) == expectedBalance, "grant balance_after matches " + expectedBalance);
        check(expectedSource.equals(rs.getString(2)), "source_account matches " + expectedSource);
        check(rs.getLong(3) == uid, "grant item_uid matches output jewel UID");
      }
    }
  }

  @FunctionalInterface
  private interface SqlConsumer {
    void accept(Connection conn) throws SQLException;
  }

  private static void runInTx(Connection conn, SqlAction action) throws Exception {
    conn.setAutoCommit(false);
    try {
      action.run();
      conn.commit();
    } catch (Exception failure) {
      conn.rollback();
      throw failure;
    } finally {
      conn.setAutoCommit(true);
    }
  }

  private static Connection openTempDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    exec(conn, "PRAGMA foreign_keys = ON");
    return conn;
  }

  private static void createFullSchema(Connection conn) throws SQLException {
    exec(conn, "CREATE TABLE game_character ("
        + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, account_id INTEGER NOT NULL DEFAULT 1, "
        + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
        + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(conn, "CREATE TABLE character_inventory ("
        + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
        + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
        + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
        + "expire_time TEXT)");
    exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
    exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
  }

  private static void insertCharacter(Connection conn, int id, long gold, long dia) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, name, gold, dia) VALUES(?, ?, ?, ?)")) {
      ps.setInt(1, id);
      ps.setString(2, "Hero_" + id);
      ps.setLong(3, gold);
      ps.setLong(4, dia);
      ps.executeUpdate();
    }
  }

  private static void insertItem(
      Connection conn, long id, int charId, int tab, int slot, int equipped,
      long uid, String itemId, int stack, String expireTime) throws SQLException {
    long hi = uid >>> 32;
    long lo = uid & 0xFFFFFFFFL;
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO character_inventory("
            + "id, character_id, slot_key, slot_index, item_serial, item_serial_hi, "
            + "item_id, stack_count, equipped, tab, expire_time) "
            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setInt(2, charId);
      ps.setInt(3, (tab << 16) | slot);
      ps.setInt(4, slot);
      ps.setLong(5, lo);
      ps.setLong(6, hi);
      ps.setString(7, itemId);
      ps.setInt(8, stack);
      ps.setInt(9, equipped);
      ps.setInt(10, tab);
      ps.setString(11, expireTime);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectRejected(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }

  private static void cleanupDir(Path dir) throws Exception {
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
