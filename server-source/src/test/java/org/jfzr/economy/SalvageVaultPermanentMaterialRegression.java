/* 【模块职责】离线对抗回归验证 SalvageRecoveryVault.returnMaterial 仅接受永久堆叠且与 UID 扫描完全对齐。
 * 【上游入口与下游输出】构建隔离临时 SQLite 库，在 EconomyTransaction.write 内驱动 returnMaterial 验证三类对抗场景。
 * 【线程模型与不变量】单进程独占临时库；限时材料不可抵扣永久补偿，低槽过期堆叠不锁死恢复，账本双分录守恒，旧库无列兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SalvageRecoveryVault.returnMaterial 或 boundMaterialUids 后须重跑本回归。
 */

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class SalvageVaultPermanentMaterialRegression {
  private static final long OWNER = 1L;
  private static final int ORIGINAL_SALVAGE_REASON = 0x6F6B;
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String EXPIRED_AT = "2020-01-01 00:00:00";
  private static final String FUTURE_AT = "2099-12-31 23:59:59";

  private record MaterialStack(int slotIndex, int count, long serial, String expireTime) {}

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private SalvageVaultPermanentMaterialRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-salvage-perm-");
    verifyTimeLimitedOnlyRejected(tempDir.resolve("time-limited-only.db"));
    verifyExpiredAndTimeLimitedSkippedForPermanent(tempDir.resolve("skip-non-perm.db"));
    verifyLegacyDbWithoutExpireColumn(tempDir.resolve("legacy-no-expire.db"));
    System.out.println("PASS SalvageVaultPermanentMaterialRegression "
        + "timeLimitedRejected=true expiredSkippedPermanentDeducted=true legacyNoExpireColumn=true");
  }

  private static void verifyTimeLimitedOnlyRejected(Path dbFile) throws Exception {
    try (Database db = openModernDb(dbFile)) {
      replaceShards(db, List.of(new MaterialStack(0, 10, 400001L, FUTURE_AT)));
      expectRejected(() -> runReturnMaterial(db, "salvage-return:1:1", 2),
          "Missing granted materials to return");
      require(shardCountAt(db, 0) == 10, "time-limited stack must not be consumed");
      require(ledgerTxCount(db) == 0,
          "rejected return must not commit ledger transaction");

      // Insufficient permanent (1) + ample time-limited (10) when 2 are required must also reject.
      replaceShards(db, List.of(
          new MaterialStack(0, 1, 400002L, ""),
          new MaterialStack(1, 10, 400003L, FUTURE_AT)));
      expectRejected(() -> runReturnMaterial(db, "salvage-return:1:2", 2),
          "Missing granted materials to return");
      require(shardCountAt(db, 0) == 1 && shardCountAt(db, 1) == 10,
          "partial permanent and time-limited stacks must remain untouched on rollback");
      require(ledgerTxCount(db) == 0,
          "shortage rollback must not commit ledger transaction");
    }
  }

  private static void verifyExpiredAndTimeLimitedSkippedForPermanent(Path dbFile) throws Exception {
    try (Database db = openModernDb(dbFile)) {
      replaceShards(db, List.of(
          new MaterialStack(0, 5, 410001L, EXPIRED_AT),
          new MaterialStack(1, 5, 410002L, FUTURE_AT),
          new MaterialStack(2, 1, 410003L, ""),
          new MaterialStack(3, 4, 410004L, null)));

      List<RewardInventory.Removed> removed = runReturnMaterial(db, "salvage-return:1:3", 2);
      require(removed.size() == 2, "expected deduction across 2 permanent stacks");
      require(shardCountAt(db, 0) == 5, "expired low-slot stack must remain untouched");
      require(shardCountAt(db, 1) == 5, "time-limited mid-slot stack must remain untouched");
      require(shardRowsAt(db, 2) == 0, "permanent empty-expire stack at slot 2 should be consumed");
      require(shardCountAt(db, 3) == 3, "permanent null-expire stack at slot 3 should drop from 4 to 3");
      verifyLedgerConservation(db, 410001L, 410002L, 410003L, 410004L);
    }
  }

  private static void verifyLedgerConservation(
      Database db, long expiredUid, long futureUid, long permUid1, long permUid2)
      throws SQLException {
    require(scalar(db, "SELECT count(*) FROM economy_double_entry_journal WHERE item_uid IN (?,?)",
        expiredUid, futureUid) == 0, "ledger must never reference expired or time-limited UIDs");
    require(scalar(db, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE source_account='character:1' AND sink_account='system:salvage'
          AND asset_type='ITEM:material_Lapisium_Shard' AND side=-1
          AND item_uid=? AND delta_amount=-1 AND balance_after=0
        """, permUid1) == 1, "ledger debit missing for permanent empty-expire UID");
    require(scalar(db, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE source_account='character:1' AND sink_account='system:salvage'
          AND asset_type='ITEM:material_Lapisium_Shard' AND side=-1
          AND item_uid=? AND delta_amount=-1 AND balance_after=3
        """, permUid2) == 1, "ledger debit missing for permanent null-expire UID");
    require(scalar(db, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0,
        "double-entry journal must conserve zero-sum across all entries");
  }

  private static void verifyLegacyDbWithoutExpireColumn(Path dbFile) throws Exception {
    try (Database db = openLegacyDb(dbFile)) {
      try (Connection conn = db.open()) {
        require(!TradeModels.columnExists(conn, "character_inventory", "expire_time"),
            "legacy schema must omit expire_time column");
      }
      List<RewardInventory.Removed> removed = runReturnMaterial(db, "salvage-return:1:4", 2);
      require(removed.size() == 1, "legacy return should deduct from permanent stack");
      require(shardCountAt(db, 0) == 3, "legacy stack should drop from 5 to 3");
      require(scalar(db, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0,
          "legacy double-entry journal must conserve zero-sum");
    }
  }

  private static List<RewardInventory.Removed> runReturnMaterial(
      Database db, String requestId, int qty) throws Exception {
    return EconomyTransaction.write(db, conn -> {
      var ledger = new UnifiedGameLedgerRepository(conn, ORIGINAL_SALVAGE_REASON, requestId);
      return SalvageRecoveryVault.returnMaterial(conn, ledger, OWNER, SHARD, qty);
    });
  }

  private static Database openModernDb(Path dbFile) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    db.applySchema();
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createBaseTables(sql, true);
    }
    seedCatalogAndCharacter(db, true);
    return db;
  }

  private static Database openLegacyDb(Path dbFile) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createBaseTables(sql, false);
    }
    seedCatalogAndCharacter(db, false);
    return db;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return SoloBalance.from(props);
  }

  private static void createBaseTables(Statement sql, boolean withExpireTime) throws SQLException {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    sql.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT)");
    sql.execute("""
        CREATE TABLE IF NOT EXISTS game_character(
          id INTEGER PRIMARY KEY,account_id INTEGER,slot_index INTEGER,
          name TEXT,class_id INTEGER,level INTEGER,gold INTEGER,dia INTEGER DEFAULT 0)
        """);
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
        + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,"
        + "enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
        + expireDef + "tab INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedCatalogAndCharacter(Database db, boolean withExpireTime) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'perm-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'PermHero',0,75,500000)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,
            InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,
            MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,
            src_file TEXT)
          """);
      sql.execute("""
          INSERT INTO ItemInfo VALUES
            (2,'material_Lapisium_Shard',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml')
          """);
      if (!withExpireTime) {
        sql.execute("""
            INSERT INTO character_inventory(
              character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
            VALUES(1,0,0,420001,0,'material_Lapisium_Shard',2,'LOW',100.0,5,0,0,3)
            """);
      }
    }
  }

  private static void replaceShards(Database db, List<MaterialStack> stacks) throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM character_inventory WHERE character_id=1 AND item_id=?")) {
        del.setString(1, SHARD);
        del.executeUpdate();
      }
      try (PreparedStatement ins = conn.prepareStatement("""
          INSERT INTO character_inventory(
            character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
          VALUES(1,?,?,?,0,?,2,'LOW',100.0,?,0,0,?,3)
          """)) {
        for (MaterialStack stack : stacks) {
          ins.setInt(1, stack.slotIndex());
          ins.setInt(2, stack.slotIndex());
          ins.setLong(3, stack.serial());
          ins.setString(4, SHARD);
          ins.setInt(5, stack.count());
          ins.setString(6, stack.expireTime());
          ins.executeUpdate();
        }
      }
    }
  }

  private static long shardCountAt(Database db, int slot) throws SQLException {
    return scalar(db,
        "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=? AND item_id=?",
        slot, SHARD);
  }

  private static long ledgerTxCount(Database db) throws SQLException {
    if (scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0) {
      return 0;
    }
    return scalar(db, "SELECT count(*) FROM economy_ledger_tx");
  }

  private static long shardRowsAt(Database db, int slot) throws SQLException {
    return scalar(db,
        "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=? AND item_id=?",
        slot, SHARD);
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "scalar query returned no rows: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "unexpected rejection message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
