/* 【模块职责】L124 深度资产逐行指纹、R4 增量迁移、SaveGuardian 损坏恢复与真实 GameplayMigration 契约回归。
 * 【上游入口与下游输出】独立 main(args) 入口；只读复用存量夹具并叠加最小 SDB 骨架，输出模块 A/B/C 逐项 PASS 与总耗时。
 * 【线程模型与不变量】所有测试在独占临时目录中串行隔离执行，finally 递归彻底清理；严禁触碰真实存档或静默吞错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅追加新契约断言，勿改存量 PR1533 或生产源码；总耗时须 <= 5000ms。
 */
package org.jfzr.contract;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GameplayMigration;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.MailService;
import org.jfzr.feature.BaseStatusSchema;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.zenith.ReturneeWishlistService;
import org.jfzr.pvp.PvpMatchService;

public final class L124DeepAssetAndR4MigrationCompatTest {
  private static final long MAX_ELAPSED_MS = 5_000L;
  private static final String SKELETON_FIXTURE = "l124_r4_minimal_sdb_skeleton.sql";

  private record DeepAssetFingerprint(
      List<String> equipmentCore,
      List<String> equipmentFull,
      List<String> inventoryRows,
      List<String> skillRows,
      List<String> characterVipRows,
      List<String> accountVipRows,
      List<String> cashStorageRows) {
    boolean matchesCoreAssets(DeepAssetFingerprint other) {
      return equipmentCore.equals(other.equipmentCore)
          && inventoryRows.equals(other.inventoryRows)
          && skillRows.equals(other.skillRows)
          && characterVipRows.equals(other.characterVipRows)
          && accountVipRows.equals(other.accountVipRows)
          && cashStorageRows.equals(other.cashStorageRows);
    }
  }

  private L124DeepAssetAndR4MigrationCompatTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    String resourceRoot = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l124-deep-r4-compat-");
    try {
      DeepAssetFingerprint v10Fingerprint =
          verifyModuleADeepAssetFingerprints(workDir, resourceRoot);
      verifyModuleBR4MigrationsAndSaveGuardian(
          workDir, workDir.resolve("modA_v10.db"), v10Fingerprint);
      verifyModuleCRealGameplayMigrationProbe(workDir, resourceRoot);
    } finally {
      deleteTreeQuietly(workDir);
    }
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    require(
        elapsedMs <= MAX_ELAPSED_MS,
        "L124 deep compat runtime exceeded budget: " + elapsedMs + "ms > " + MAX_ELAPSED_MS + "ms");
    System.out.printf(
        "L124_DEEP_ASSET_R4_COMPAT_OK: modules=A,B,C elapsed_ms=%d%n", elapsedMs);
  }

  private static DeepAssetFingerprint verifyModuleADeepAssetFingerprints(
      Path workDir, String resourceRoot) throws Exception {
    verifyFixtureDeepFingerprint(
        workDir, resourceRoot, "v02", "l124_v02_legacy_inventory_and_equip.sql", 201L,
        true, true, false, false, false, false);
    verifyFixtureDeepFingerprint(
        workDir, resourceRoot, "v04", "l124_v04_legacy_cash_shop_and_vip.sql", 401L,
        false, true, false, true, true, true);
    DeepAssetFingerprint v10Fingerprint =
        verifyFixtureDeepFingerprint(
            workDir, resourceRoot, "v10", "l124_v10_full_veteran_current.sql", 1001L,
            true, true, true, false, false, false);
    System.out.println("[PASS] ModuleA deep asset fingerprints (v02, v04, v10)");
    return v10Fingerprint;
  }

  private static DeepAssetFingerprint verifyFixtureDeepFingerprint(
      Path workDir,
      String resourceRoot,
      String id,
      String fixtureFile,
      long sampleCharId,
      boolean expectEquip,
      boolean expectInv,
      boolean expectSkill,
      boolean expectCharVip,
      boolean expectAccVip,
      boolean expectCashStorage)
      throws Exception {
    Path dbFile = workDir.resolve("modA_" + id + ".db");
    try (Database db = new Database(dbFile.toString())) {
      seedSql(db, loadFixtureSql(fixtureFile));
      DeepAssetFingerprint before = captureDeepFingerprint(db);
      assertExpectedNonEmpty(
          id, before, expectEquip, expectInv, expectSkill, expectCharVip, expectAccVip,
          expectCashStorage);

      runStandardUpgradePass(db, resourceRoot, sampleCharId);
      verifyIntegrityAndForeignKeys(db, "modA/" + id + "/pass1");
      DeepAssetFingerprint afterPass1 = captureDeepFingerprint(db);
      require(
          before.matchesCoreAssets(afterPass1),
          id + " Pass 1 deep asset drift: before=" + before + " after=" + afterPass1);

      runStandardUpgradePass(db, resourceRoot, sampleCharId);
      verifyIntegrityAndForeignKeys(db, "modA/" + id + "/pass2");
      DeepAssetFingerprint afterPass2 = captureDeepFingerprint(db);
      require(
          afterPass1.equals(afterPass2),
          id + " Pass 2 deep asset drift: pass1=" + afterPass1 + " pass2=" + afterPass2);
      return afterPass2;
    }
  }

  private static void assertExpectedNonEmpty(
      String id,
      DeepAssetFingerprint fp,
      boolean expectEquip,
      boolean expectInv,
      boolean expectSkill,
      boolean expectCharVip,
      boolean expectAccVip,
      boolean expectCashStorage) {
    require(!expectEquip || !fp.equipmentCore().isEmpty(), id + " expected equipment rows");
    require(!expectInv || !fp.inventoryRows().isEmpty(), id + " expected inventory rows");
    require(!expectSkill || !fp.skillRows().isEmpty(), id + " expected skill rows");
    require(!expectCharVip || !fp.characterVipRows().isEmpty(), id + " expected character_vip rows");
    require(!expectAccVip || !fp.accountVipRows().isEmpty(), id + " expected account_vip rows");
    require(
        !expectCashStorage || !fp.cashStorageRows().isEmpty(),
        id + " expected character_cash_storage rows");
  }

  private static void verifyModuleBR4MigrationsAndSaveGuardian(
      Path workDir, Path upgradedV10Db, DeepAssetFingerprint expectedV10) throws Exception {
    verifyB1LedgerV1ToV2Migration(workDir.resolve("modB_ledger.db"));
    verifyB2BaseStatusVirtualColumn(workDir.resolve("modB_base_status.db"));
    verifyB3CaseInsensitiveNameConflict(workDir.resolve("modB_nocase_conflict.db"));
    verifyB4CashShopAndReturneeSchemas(
        workDir.resolve("modB_cash_returnee.db"), workDir.resolve("modB_returnee_res"));
    verifyB5SaveGuardianRecoveryLoop(
        upgradedV10Db, workDir.resolve("modB_guardian_v10.db"), expectedV10);
    System.out.println("[PASS] ModuleB R4 incremental migrations & SaveGuardian recovery loop");
  }

  private static void verifyB1LedgerV1ToV2Migration(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      seedLedgerV1(db);
      List<String> rowsBefore = queryLedgerJournalRows(db);
      require(rowsBefore.size() == 2, "B1 expected 2 v1 journal rows");

      invokeLedgerSchemaInstall(db);
      long versionAfterPass1 = queryLong(db, "SELECT version FROM economy_ledger_version WHERE singleton=1");
      List<String> rowsAfterPass1 = queryLedgerJournalRows(db);
      require(versionAfterPass1 == 2L, "B1 expected ledger version=2, got " + versionAfterPass1);
      require(rowsBefore.equals(rowsAfterPass1), "B1 v1->v2 journal rows drifted");
      verifyIntegrityAndForeignKeys(db, "modB/ledger/pass1");
      assertLedgerJournalImmutable(db);

      invokeLedgerSchemaInstall(db);
      long versionAfterPass2 = queryLong(db, "SELECT version FROM economy_ledger_version WHERE singleton=1");
      require(versionAfterPass2 == 2L, "B1 Pass 2 ledger version drifted");
      require(rowsAfterPass1.equals(queryLedgerJournalRows(db)), "B1 Pass 2 journal rows drifted");
    }
    System.out.println("[PASS] ModuleB.B1 LedgerSchema v1->v2 (version=2 rows=2)");
  }

  private static void seedLedgerV1(Database db) throws SQLException {
    String sql = """
        CREATE TABLE economy_ledger_version (
          singleton INTEGER PRIMARY KEY CHECK(singleton=1),
          version INTEGER NOT NULL
        ) STRICT;
        INSERT INTO economy_ledger_version VALUES (1, 1);
        CREATE TABLE economy_ledger_tx (
          tx_id INTEGER PRIMARY KEY AUTOINCREMENT,
          timestamp_ms INTEGER NOT NULL,
          reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
          request_key TEXT UNIQUE,
          UNIQUE(tx_id, timestamp_ms, reason_opcode)
        ) STRICT;
        CREATE TABLE economy_double_entry_journal (
          tx_id INTEGER NOT NULL,
          timestamp_ms INTEGER NOT NULL,
          source_account TEXT NOT NULL,
          sink_account TEXT NOT NULL,
          asset_type TEXT NOT NULL,
          item_uid INTEGER NOT NULL,
          delta_amount INTEGER NOT NULL,
          reason_opcode INTEGER NOT NULL,
          balance_after INTEGER NOT NULL,
          pair_no INTEGER NOT NULL,
          side INTEGER NOT NULL,
          PRIMARY KEY(tx_id, pair_no, side)
        ) STRICT, WITHOUT ROWID;
        INSERT INTO economy_ledger_tx(tx_id, timestamp_ms, reason_opcode, request_key)
        VALUES (1, 1760000000000, 1001, 'req-v1-001');
        INSERT INTO economy_double_entry_journal(
          tx_id, timestamp_ms, source_account, sink_account, asset_type, item_uid,
          delta_amount, reason_opcode, balance_after, pair_no, side)
        VALUES
          (1, 1760000000000, 'char:1001', 'char:1002', 'GOLD', 0, -500, 1001, 9500, 1, -1),
          (1, 1760000000000, 'char:1001', 'char:1002', 'GOLD', 0,  500, 1001, 1500, 1,  1);
        """;
    seedSql(db, sql);
  }

  private static void invokeLedgerSchemaInstall(Database db) throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.economy.zenith.LedgerSchema");
    Method install = clazz.getDeclaredMethod("install", Connection.class);
    install.setAccessible(true);
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA foreign_keys = ON");
      conn.setAutoCommit(false);
      try {
        install.invoke(null, conn);
        conn.commit();
      } catch (InvocationTargetException ex) {
        conn.rollback();
        Throwable cause = ex.getCause();
        if (cause instanceof Exception e) {
          throw e;
        }
        throw new RuntimeException(cause);
      }
    }
  }

  private static void assertLedgerJournalImmutable(Database db) throws SQLException {
    boolean blocked = false;
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("UPDATE economy_double_entry_journal SET delta_amount = 999 WHERE tx_id = 1");
    } catch (SQLException expected) {
      blocked = true;
    }
    require(blocked, "B1 immutable trigger must block UPDATE on economy_double_entry_journal");
  }

  private static List<String> queryLedgerJournalRows(Database db) throws SQLException {
    return queryRows(
        db,
        "SELECT tx_id || '|' || pair_no || '|' || side || '|' || source_account || '|' || "
            + "sink_account || '|' || asset_type || '|' || delta_amount || '|' || balance_after "
            + "FROM economy_double_entry_journal ORDER BY tx_id, pair_no, side");
  }

  private static void verifyB2BaseStatusVirtualColumn(Path dbFile) throws Exception {
    String legacySql = """
        CREATE TABLE p12_base_status_state (
          character_id INTEGER NOT NULL,
          instance_id INTEGER NOT NULL,
          base_status_id TEXT NOT NULL,
          current_value REAL NOT NULL DEFAULT 0,
          increase_steps INTEGER NOT NULL DEFAULT 0,
          override_count INTEGER NOT NULL DEFAULT 0,
          block_expiration_ms INTEGER NOT NULL DEFAULT 0,
          updated_at INTEGER NOT NULL,
          PRIMARY KEY (character_id, instance_id)
        );
        INSERT INTO p12_base_status_state(
          character_id, instance_id, base_status_id, current_value, updated_at)
        VALUES (1001, 5001, 'BS_ATK_01', 123.5, 1760000000);
        """;
    try (Database db = new Database(dbFile.toString())) {
      seedSql(db, legacySql);
      BaseStatusSchema.ensureBaseStatusSchema(new P12WaveStateDao(db));
      assertBaseStatusVirtualValue(db, "pass1");
    }
    try (Database dbPass2 = new Database(dbFile.toString())) {
      BaseStatusSchema.ensureBaseStatusSchema(new P12WaveStateDao(dbPass2));
      assertBaseStatusVirtualValue(dbPass2, "pass2");
    }
    System.out.println("[PASS] ModuleB.B2 BaseStatusSchema virtual column (current_value=123.5 virtual_value=123.5)");
  }

  private static void assertBaseStatusVirtualValue(Database db, String pass) throws SQLException {
    require(
        hasColumnXInfo(db, "p12_base_status_state", "value"),
        "B2 " + pass + " missing virtual column value");
    List<String> rows =
        queryRows(
            db,
            "SELECT current_value || '|' || value FROM p12_base_status_state "
                + "WHERE character_id=1001 AND instance_id=5001");
    require(rows.size() == 1 && "123.5|123.5".equals(rows.getFirst()), "B2 " + pass + " bad value: " + rows);
  }

  private static void verifyB3CaseInsensitiveNameConflict(Path dbFile) throws Exception {
    String sql = """
        CREATE TABLE account (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          login TEXT NOT NULL UNIQUE,
          password_hash TEXT NOT NULL DEFAULT '',
          publisher TEXT NOT NULL DEFAULT 'tencent',
          banned INTEGER NOT NULL DEFAULT 0,
          cash_point INTEGER NOT NULL DEFAULT 0,
          created_at TEXT NOT NULL DEFAULT '2025-01-01 00:00:00'
        );
        CREATE TABLE game_character (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
          slot_index INTEGER NOT NULL,
          name TEXT NOT NULL,
          class_id INTEGER NOT NULL DEFAULT 0,
          level INTEGER NOT NULL DEFAULT 1,
          exp INTEGER NOT NULL DEFAULT 0,
          gold INTEGER NOT NULL DEFAULT 0,
          dia INTEGER NOT NULL DEFAULT 0,
          delete_at TEXT,
          UNIQUE(account_id, slot_index)
        );
        INSERT INTO account(id, login) VALUES (1, 'acc_case_1'), (2, 'acc_case_2');
        INSERT INTO game_character(id, account_id, slot_index, name) VALUES
          (101, 1, 0, 'Hero'),
          (102, 2, 0, 'hero');
        """;
    try (Database db = new Database(dbFile.toString())) {
      seedSql(db, sql);
      db.applySchema();
      assertNocaseDegraded(db, "pass1");
      db.applySchema();
      assertNocaseDegraded(db, "pass2");
    }
    System.out.println("[PASS] ModuleB.B3 Database case-insensitive duplicate name degradation (nocase_index_count=0)");
  }

  private static void assertNocaseDegraded(Database db, String pass) throws SQLException {
    long nocaseCount =
        queryLong(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_character_active_name_nocase'");
    long exactCount =
        queryLong(
            db,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_character_active_name'");
    long charCount = queryLong(db, "SELECT COUNT(*) FROM game_character");
    require(nocaseCount == 0L, "B3 " + pass + " expected nocase index skipped, got " + nocaseCount);
    require(exactCount == 1L, "B3 " + pass + " expected exact active name index present");
    require(charCount == 2L, "B3 " + pass + " expected both characters preserved");
  }

  private static void verifyB4CashShopAndReturneeSchemas(Path dbFile, Path returneeResDir)
      throws Exception {
    String legacySql = """
        CREATE TABLE cash_purchase_log (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          product_id TEXT NOT NULL
        );
        INSERT INTO cash_purchase_log(id, character_id, product_id) VALUES (1, 1001, 'Prod_01');
        CREATE TABLE character_cash_storage (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          item_row_id INTEGER NOT NULL,
          item_id TEXT,
          product_id TEXT,
          status TEXT NOT NULL DEFAULT 'STORED'
        );
        INSERT INTO character_cash_storage(id, character_id, item_row_id, item_id, product_id, status)
        VALUES (1, 1001, 4001, 'Cash_Item_01', 'Prod_01', 'STORED');
        CREATE TABLE p14_returnee_wishlist (
          character_id INTEGER PRIMARY KEY,
          target_item_id TEXT NOT NULL,
          clears INTEGER NOT NULL DEFAULT 0,
          threshold INTEGER NOT NULL DEFAULT 10,
          updated_at_ms INTEGER NOT NULL
        );
        INSERT INTO p14_returnee_wishlist(character_id, target_item_id, clears, threshold, updated_at_ms)
        VALUES (1001, 'Wpn_Mythic_70', 4, 10, 1760000000000);
        """;
    ReturneeWishlistService returneeSvc = loadMinimalReturneeService(returneeResDir);
    try (Database db = new Database(dbFile.toString())) {
      seedSql(db, legacySql);
      invokeCashShopOrderBindingSchema(db);
      try (Connection conn = db.open()) {
        returneeSvc.ensureSchema(conn);
      }
      assertB4ColumnsAndRows(db, "pass1");
    }
    try (Database dbPass2 = new Database(dbFile.toString())) {
      invokeCashShopOrderBindingSchema(dbPass2);
      try (Connection conn = dbPass2.open()) {
        returneeSvc.ensureSchema(conn);
      }
      assertB4ColumnsAndRows(dbPass2, "pass2");
    }
    System.out.println("[PASS] ModuleB.B4 CashShopStore & ReturneeWishlistService legacy column migration");
  }

  private static void assertB4ColumnsAndRows(Database db, String pass) throws SQLException {
    require(hasColumn(db, "cash_purchase_log", "paid_cash_point"), "B4 " + pass + " missing paid_cash_point");
    require(
        hasColumn(db, "cash_purchase_log", "paid_bound_cash_point"),
        "B4 " + pass + " missing paid_bound_cash_point");
    require(
        hasColumn(db, "character_cash_storage", "purchase_log_id"),
        "B4 " + pass + " missing purchase_log_id");
    require(hasColumn(db, "p14_returnee_wishlist", "account_id"), "B4 " + pass + " missing account_id");
    require(tableExists(db, "p14_returnee_wishlist_claim"), "B4 " + pass + " missing claim table");
    require(tableExists(db, "p14_returnee_account_window"), "B4 " + pass + " missing window table");
    require(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log") == 1L, "B4 log row lost");
    require(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage") == 1L, "B4 storage row lost");
    require(
        queryLong(db, "SELECT clears FROM p14_returnee_wishlist WHERE character_id=1001") == 4L,
        "B4 wishlist clears drifted");
  }

  private static void invokeCashShopOrderBindingSchema(Database db) throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.CashShopStore");
    Method ensure = clazz.getDeclaredMethod("ensureOrderBindingSchema", Database.class);
    ensure.setAccessible(true);
    try {
      ensure.invoke(null, db);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw new RuntimeException(cause);
    }
  }

  private static ReturneeWishlistService loadMinimalReturneeService(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("ReturneeInfo.xml"),
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>
            <item>
              <value>
                <Id value="1"/>
                <ReturneePeriod value="14"/>
                <ReturneePreferentialDate value="30"/>
                <ReturneeGift value="Gift_Returnee_Box"/>
                <ReturneeGiftValue value="1"/>
              </value>
            </item>
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """,
        StandardCharsets.UTF_8);
    return ReturneeWishlistService.loadFromResourceRoot(resRoot);
  }

  private static void verifyB5SaveGuardianRecoveryLoop(
      Path sourceUpgradedV10Db, Path dbFile, DeepAssetFingerprint expected) throws Exception {
    copySqliteFiles(sourceUpgradedV10Db, dbFile);

    SaveGuardianService.Inspection inspection;
    boolean recovered;
    try (SaveGuardianService guardian = new SaveGuardianService(dbFile, 4)) {
      Path manifest = guardian.snapshot();
      inspection = SaveGuardianService.inspect(dbFile, manifest.getFileName().toString());
      require(inspection.blocks() >= 1, "B5 snapshot blocks must be >= 1");
      require(inspection.bytes() > 0L, "B5 snapshot bytes must be > 0");
      require(inspection.sha256().length() == 64, "B5 snapshot sha256 must be 64 hex chars");

      corruptDbHeader(dbFile);
      recovered = guardian.recoverIfNeeded();
      require(recovered, "B5 SaveGuardianService.recoverIfNeeded() must return true");
    }

    try (Database dbAfter = new Database(dbFile.toString())) {
      verifyIntegrityAndForeignKeys(dbAfter, "modB/guardian/post-recovery");
      DeepAssetFingerprint restored = captureDeepFingerprint(dbAfter);
      require(
          expected.equals(restored),
          "B5 restored asset fingerprint mismatch: expected=" + expected + " restored=" + restored);
    }
    System.out.printf(
        "[PASS] ModuleB.B5 SaveGuardianService snapshot+inspect+recover (blocks=%d bytes=%d recovered=%s)%n",
        inspection.blocks(), inspection.bytes(), recovered);
  }

  private static void copySqliteFiles(Path sourceDb, Path targetDb) throws IOException {
    for (String suffix : List.of("", "-wal", "-shm")) {
      Path src = Path.of(sourceDb + suffix);
      if (Files.exists(src)) {
        Files.copy(src, Path.of(targetDb + suffix));
      }
    }
  }

  private static void corruptDbHeader(Path dbFile) throws IOException {
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
    byte[] junk = new byte[4096];
    for (int i = 0; i < junk.length; i++) {
      junk[i] = (byte) (0xA5 ^ (i & 0xFF));
    }
    try (FileChannel ch = FileChannel.open(dbFile, StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(junk), 0);
      ch.force(true);
    }
  }

  private static void verifyModuleCRealGameplayMigrationProbe(Path workDir, String resourceRoot)
      throws Exception {
    Path dbFile = workDir.resolve("modC_real_gameplay_migration.db");
    boolean hasGeneralXml =
        Files.isRegularFile(Path.of(resourceRoot, "Common/Database/GeneralInfo_CN.xml"))
            || Files.isRegularFile(Path.of(resourceRoot, "Common/Database/GeneralInfo.xml"));

    try (Database db = new Database(dbFile.toString())) {
      seedSql(db, loadFixtureSql("l124_v10_full_veteran_current.sql"));
      seedSql(db, loadFixtureSql(SKELETON_FIXTURE));
      DeepAssetFingerprint before = captureDeepFingerprint(db);

      db.applySchema();
      SoloQuality.activate(db);
      EquipmentMigration.apply(db, resourceRoot);

      String pass1Outcome = invokeRealGameplayMigration(db, resourceRoot, hasGeneralXml, "pass1");
      verifyIntegrityAndForeignKeys(db, "modC/pass1");
      List<String> questTypesPass1 = captureQuestTypes(db);
      assertQuestTypeBackfilled(db, questTypesPass1, "pass1");
      DeepAssetFingerprint afterPass1 = captureDeepFingerprint(db);
      require(before.matchesCoreAssets(afterPass1), "modC Pass 1 deep asset drift");

      String pass2Outcome = invokeRealGameplayMigration(db, resourceRoot, hasGeneralXml, "pass2");
      verifyIntegrityAndForeignKeys(db, "modC/pass2");
      require(pass1Outcome.equals(pass2Outcome), "modC Pass 2 outcome drifted");
      require(questTypesPass1.equals(captureQuestTypes(db)), "modC Pass 2 quest_type drifted");
      require(afterPass1.equals(captureDeepFingerprint(db)), "modC Pass 2 deep asset drift");

      System.out.printf(
          "[PASS] ModuleC real GameplayMigration.apply() probe (mode=%s quest_types=%d pass2_idempotent=ok)%n",
          pass1Outcome, questTypesPass1.size());
    }
  }

  private static String invokeRealGameplayMigration(
      Database db, String resourceRoot, boolean hasGeneralXml, String passLabel) {
    try {
      GameplayMigration.apply(db, resourceRoot);
      return "full-pass";
    } catch (IllegalStateException ex) {
      String chain = rootCauseChain(ex);
      if (hasGeneralXml) {
        throw new AssertionError("modC " + passLabel + " unexpected failure with GeneralInfo XML: " + chain, ex);
      }
      require(
          chain.contains("Import stage difficulty/license rules failed")
              && chain.contains("GeneralInfo"),
          "modC " + passLabel + " unexpected resource-minimal boundary error: " + chain);
      return "resource-minimal-boundary:GeneralInfo.xml";
    }
  }

  private static List<String> captureQuestTypes(Database db) throws SQLException {
    List<String> active =
        queryRows(
            db,
            "SELECT 'A|' || character_id || '|' || quest_id || '|' || COALESCE(quest_type,'<null>') "
                + "FROM character_quest ORDER BY character_id, quest_id");
    List<String> history =
        queryRows(
            db,
            "SELECT 'H|' || character_id || '|' || quest_id || '|' || COALESCE(quest_type,'<null>') "
                + "FROM character_quest_history ORDER BY character_id, quest_id");
    List<String> combined = new ArrayList<>(active.size() + history.size());
    combined.addAll(active);
    combined.addAll(history);
    return combined;
  }

  private static void assertQuestTypeBackfilled(
      Database db, List<String> questTypes, String passLabel) throws SQLException {
    require(
        questTypes.contains("A|1001|Ep05Stage04_001|主线"),
        "modC " + passLabel + " missing active quest_type backfill: " + questTypes);
    require(
        questTypes.contains("H|1001|Ep01Stage01_001|主线")
            && questTypes.contains("H|1001|Ep02Stage01_001|支线"),
        "modC " + passLabel + " missing history quest_type backfill: " + questTypes);
    require(
        queryLong(db, "SELECT COUNT(*) FROM stage_difficulty_enum") > 0L,
        "modC " + passLabel + " stage_difficulty_enum not seeded");
    require(
        queryLong(
                db,
                "SELECT COUNT(*) FROM sector_frame_segment WHERE source='derived-sector01-return'")
            == 10L,
        "modC " + passLabel + " derived-sector01-return expected 10 rows");
  }

  private static void runStandardUpgradePass(Database db, String resourceRoot, long sampleCharId)
      throws Exception {
    db.applySchema();
    SoloQuality.activate(db);
    EquipmentMigration.apply(db, resourceRoot);
    executeClasspathSql(db, "/gameplay_defaults.sql");
    executeClasspathSql(db, "/quest_auxiliary_defaults.sql");
    ensureFeaturePrerequisiteTables(db);
    FeatureSchema.apply(db, resourceRoot);
    Phase9Auction.installSchema(db);
    P12ContentCatalogDao.applyContentSchema(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
      PvpMatchService.ensureSchema(conn);
    }
    new BankService(db).initialize(sampleCharId, 0);
  }

  private static void ensureFeaturePrerequisiteTables(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0 CHECK(base_spent>=0),"
              + "membership_spent INTEGER NOT NULL DEFAULT 0 CHECK(membership_spent>=0))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
              + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
              + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
              + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
              + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
              + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
              + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
              + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
              + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      stmt.execute("CREATE INDEX IF NOT EXISTS idx_guild_member_guild ON guild_member(guild_id)");
    }
  }

  private static DeepAssetFingerprint captureDeepFingerprint(Database db) throws SQLException {
    List<String> equipCore =
        queryRowsIfTableExists(
            db,
            "character_equipment",
            "SELECT character_id || '|' || slot || '|' || equip_id "
                + "FROM character_equipment ORDER BY character_id, slot");
    String instanceExpr =
        tableExists(db, "character_equipment") && hasColumn(db, "character_equipment", "instance_id")
            ? "COALESCE(instance_id, -1)"
            : "-1";
    List<String> equipFull =
        queryRowsIfTableExists(
            db,
            "character_equipment",
            "SELECT character_id || '|' || slot || '|' || equip_id || '|' || " + instanceExpr
                + " FROM character_equipment ORDER BY character_id, slot");
    String enhanceExpr =
        tableExists(db, "character_inventory") && hasColumn(db, "character_inventory", "enhance_level")
            ? "COALESCE(enhance_level, 0)"
            : "0";
    List<String> invRows =
        queryRowsIfTableExists(
            db,
            "character_inventory",
            "SELECT id || '|' || character_id || '|' || item_serial || '|' || item_id || '|' || "
                + "COALESCE(item_row_id,0) || '|' || COALESCE(grade,'') || '|' || " + enhanceExpr
                + " || '|' || COALESCE(durability,0) || '|' || COALESCE(stack_count,1) || '|' || "
                + "COALESCE(equipped,0) FROM character_inventory ORDER BY id");
    List<String> skillRows =
        queryRowsIfTableExists(
            db,
            "character_skill",
            "SELECT character_id || '|' || skill_id || '|' || level || '|' || COALESCE(slot_order,-1) "
                + "FROM character_skill ORDER BY character_id, skill_id");
    List<String> charVipRows =
        queryRowsIfTableExists(
            db,
            "character_vip",
            "SELECT character_id || '|' || vip_point || '|' || vip_step || '|' || vip_step_level "
                + "FROM character_vip ORDER BY character_id");
    List<String> accVipRows =
        queryRowsIfTableExists(
            db,
            "account_vip",
            "SELECT account_id || '|' || vip_point || '|' || vip_step || '|' || "
                + "COALESCE(membership_expire,'') FROM account_vip ORDER BY account_id");
    List<String> cashStorageRows =
        queryRowsIfTableExists(
            db,
            "character_cash_storage",
            "SELECT id || '|' || character_id || '|' || item_row_id || '|' || COALESCE(item_id,'') "
                + "|| '|' || COALESCE(product_id,'') || '|' || status "
                + "FROM character_cash_storage ORDER BY id");
    return new DeepAssetFingerprint(
        equipCore, equipFull, invRows, skillRows, charVipRows, accVipRows, cashStorageRows);
  }

  private static void verifyIntegrityAndForeignKeys(Database db, String tag) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
        require(rs.next() && "ok".equalsIgnoreCase(rs.getString(1)), tag + " integrity_check failed");
      }
      try (ResultSet fk = stmt.executeQuery("PRAGMA foreign_key_check")) {
        require(!fk.next(), tag + " foreign_key_check violation");
      }
    }
  }

  private static void executeClasspathSql(Database db, String resourcePath) throws Exception {
    try (InputStream in = L124DeepAssetAndR4MigrationCompatTest.class.getResourceAsStream(resourcePath)) {
      require(in != null, "missing classpath SQL resource: " + resourcePath);
      seedSql(db, new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static void seedSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      conn.setAutoCommit(false);
      for (String statement : splitSqlStatements(sql)) {
        stmt.execute(statement);
      }
      conn.commit();
    }
  }

  private static List<String> splitSqlStatements(String sql) {
    StringBuilder cleaned = new StringBuilder();
    for (String line : sql.split("\\R")) {
      if (!line.trim().startsWith("--")) {
        cleaned.append(line).append('\n');
      }
    }
    List<String> out = new ArrayList<>();
    for (String part : cleaned.toString().split(";")) {
      String stmt = part.trim();
      if (!stmt.isEmpty()) {
        out.add(stmt);
      }
    }
    return out;
  }

  private static String loadFixtureSql(String fileName) throws IOException {
    String resourcePath = "/contract/legacy_schemas/" + fileName;
    try (InputStream in = L124DeepAssetAndR4MigrationCompatTest.class.getResourceAsStream(resourcePath)) {
      if (in != null) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    for (Path candidate :
        List.of(
            Path.of("server-source/src/test/resources/contract/legacy_schemas", fileName),
            Path.of("src/test/resources/contract/legacy_schemas", fileName))) {
      if (Files.isRegularFile(candidate)) {
        return Files.readString(candidate, StandardCharsets.UTF_8);
      }
    }
    throw new IllegalStateException("Fixture SQL not found: " + fileName);
  }

  private static String resolveResourceRoot(String[] args) {
    if (args.length > 0 && !args[0].isBlank()) {
      return Path.of(args[0]).toAbsolutePath().normalize().toString();
    }
    for (Path candidate : List.of(Path.of("resource-minimal"), Path.of("../resource-minimal"))) {
      if (Files.isDirectory(candidate)) {
        return candidate.toAbsolutePath().normalize().toString();
      }
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize().toString();
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Database db, String table, String col) throws SQLException {
    return hasColumnViaPragma(db, "PRAGMA table_info(" + table + ")", col);
  }

  private static boolean hasColumnXInfo(Database db, String table, String col) throws SQLException {
    return hasColumnViaPragma(db, "PRAGMA table_xinfo(" + table + ")", col);
  }

  private static boolean hasColumnViaPragma(Database db, String pragma, String col)
      throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(pragma)) {
      while (rs.next()) {
        if (col.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static List<String> queryRowsIfTableExists(Database db, String table, String sql)
      throws SQLException {
    if (!tableExists(db, table)) {
      return List.of();
    }
    return queryRows(db, sql);
  }

  private static List<String> queryRows(Database db, String sql) throws SQLException {
    List<String> rows = new ArrayList<>();
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        rows.add(rs.getString(1));
      }
    }
    return rows;
  }

  private static String rootCauseChain(Throwable error) {
    StringBuilder sb = new StringBuilder();
    Throwable cur = error;
    while (cur != null) {
      if (sb.length() > 0) {
        sb.append(" -> ");
      }
      sb.append(cur.getClass().getSimpleName()).append(": ").append(cur.getMessage());
      cur = cur.getCause();
    }
    return sb.toString();
  }

  private static void deleteTreeQuietly(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
