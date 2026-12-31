/* 【模块职责】全量回归验证 L055_PurgeBindingOrphanGuard 的精确 delete_at 绑定硬删与非外键表 0 孤儿清理契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中覆盖恰好到期、已过期、未到期、活跃角色、非外键资产及在途托管场景。
 * 【线程模型与不变量】仅使用临时目录并在 finally 清理，零接触真实存档；验证到期删除数 100% 准确且非外键孤儿数为 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后执行 java -ea org.jfzr.redteam.fuzz.L055_PurgeRegressionFuzzTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.redteam.guards.L055_PurgeBindingOrphanGuard;
import org.jfzr.redteam.guards.L055_PurgeBindingOrphanGuard.BatchPurgeSummary;
import org.jfzr.redteam.guards.L055_PurgeBindingOrphanGuard.PurgeStatus;
import org.jfzr.redteam.guards.L055_PurgeBindingOrphanGuard.SinglePurgeResult;

public final class L055_PurgeRegressionFuzzTest {
  private L055_PurgeRegressionFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l055-purge-regression-");
    Path matrixDb = workDir.resolve("five_scenarios.db");
    Path slotReclaimDb = workDir.resolve("slot_reclaim.db");
    Path escrowDb = workDir.resolve("non_mail_escrow.db");
    try {
      verifyFiveCoreScenariosAndOrphanZero(matrixDb);
      verifyFullSlotReclaimAndOptimisticLock(slotReclaimDb);
      verifyNonMailEscrowSkipThenRelease(escrowDb);
      System.out.println(
          "L055_PURGE_REGRESSION_FUZZ_OK: exact-due, past-expired, pending-future, "
              + "active-retained, non-fk-0-orphans, 8-slot-reclaim, optimistic-lock, escrow-skip");
    } finally {
      deleteDbFiles(matrixDb);
      deleteDbFiles(slotReclaimDb);
      deleteDbFiles(escrowDb);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyFiveCoreScenariosAndOrphanZero(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createNonFkAssetTables(db);
      String login = "l055_matrix_acc";
      long accId = new AccountDao(db).findOrCreate(login, "").id();
      CharacterDao dao = new CharacterDao(db);
      LocalDateTime now = LocalDateTime.of(2026, 12, 31, 12, 0, 0, 500_000_000);

      CharacterDao.Character exactDue = dao.create(accId, 0, "exact_due_hero", 1);
      CharacterDao.Character pastExpired = dao.create(accId, 1, "past_expired_hero", 1);
      CharacterDao.Character pendingFuture = dao.create(accId, 2, "pending_future_hero", 1);
      CharacterDao.Character activeNull = dao.create(accId, 3, "active_null_hero", 1);
      CharacterDao.Character activeBlank = dao.create(accId, 4, "active_blank_hero", 1);
      CharacterDao.Character expiredWithAssets = dao.create(accId, 5, "expired_assets_hero", 1);
      require(
          exactDue != null
              && pastExpired != null
              && pendingFuture != null
              && activeNull != null
              && activeBlank != null
              && expiredWithAssets != null,
          "seed 5-scenario characters failed");

      setDeleteAt(db, exactDue.id(), now.toString());
      setDeleteAt(db, pastExpired.id(), now.minusHours(72).minusMinutes(5).toString());
      setDeleteAt(db, pendingFuture.id(), now.plusNanos(1).toString());
      setDeleteAt(db, activeBlank.id(), "   ");
      setDeleteAt(db, expiredWithAssets.id(), now.minusHours(2).toString());

      seedNonFkAssets(db, expiredWithAssets.id(), 910001L, 7101L, 31001L);
      seedNonFkAssets(db, pendingFuture.id(), 910002L, 7102L, 31002L);
      seedNonFkAssets(db, activeNull.id(), 910003L, 7103L, 31003L);

      BatchPurgeSummary summary = runBatchPurgeTx(db, login, now);
      require(
          summary.expiredCandidates() == 3 && summary.purgedCount() == 3,
          "expected 3 expired rows purged (exactDue + pastExpired + expiredWithAssets), got "
              + summary);
      require(summary.skippedEscrowCount() == 0, "expected 0 skipped escrow rows");
      require(summary.totalCleanedOrphans() >= 3, "expected cleaned non-FK orphan rows >= 3");

      assertCharacterDeletedAndZeroOrphans(db, exactDue.id());
      assertCharacterDeletedAndZeroOrphans(db, pastExpired.id());
      assertCharacterDeletedAndZeroOrphans(db, expiredWithAssets.id());

      assertCharacterAndAssetsIntact(db, pendingFuture.id(), 910002L, 7102L);
      assertCharacterAndAssetsIntact(db, activeNull.id(), 910003L, 7103L);
      require(
          queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", activeBlank.id()) == 1,
          "blank delete_at active character must remain intact");
    }
  }

  private static void verifyFullSlotReclaimAndOptimisticLock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createNonFkAssetTables(db);
      String login = "l055_reclaim_acc";
      long accId = new AccountDao(db).findOrCreate(login, "").id();
      CharacterDao dao = new CharacterDao(db);
      LocalDateTime now = LocalDateTime.of(2026, 12, 31, 15, 0, 0);
      String expiredAt = now.minusHours(73).toString();

      for (int slot = 0; slot < CharacterDao.MAX_ROLE_PER_ACCOUNT; slot++) {
        CharacterDao.Character ch = dao.create(accId, slot, "reclaim_role_" + slot, 1);
        require(ch != null, "seed slot " + slot + " failed");
        setDeleteAt(db, ch.id(), expiredAt);
        seedNonFkAssets(db, ch.id(), 920000L + slot, 7200L + slot, 32000L + slot);
      }
      require(dao.nextFreeSlot(login) == -1, "all 8 slots must be occupied before purge");

      // Optimistic lock mismatch: wrong expectedDeleteAt (now.toString()) must NOT delete or clean
      CharacterDao.Character firstRole = dao.findByName(login, "reclaim_role_0");
      require(firstRole != null, "reclaim_role_0 must exist before purge");
      SinglePurgeResult mismatch =
          runSinglePurgeTx(db, login, firstRole.id(), accId, now.toString(), now);
      require(
          mismatch.status() == PurgeStatus.NOT_MATCHED_OR_NOT_EXPIRED
              && mismatch.deletedRows() == 0,
          "mismatched expectedDeleteAt must not delete row");
      assertCharacterAndAssetsIntact(db, firstRole.id(), 920000L, 7200L);

      // Exact row.deleteAt() binding purges all 8 slots and frees slot 0 + character name
      BatchPurgeSummary summary = runBatchPurgeTx(db, login, now);
      require(
          summary.purgedCount() == CharacterDao.MAX_ROLE_PER_ACCOUNT,
          "expected 8 purged characters, got " + summary.purgedCount());
      require(dao.nextFreeSlot(login) == 0, "slot 0 must be reclaimed after 8-slot purge");
      CharacterDao.Character recreated = dao.create(accId, 0, "reclaim_role_0", 1);
      require(recreated != null && "reclaim_role_0".equals(recreated.name()),
          "reusing reclaimed character name must succeed");
    }
  }

  private static void verifyNonMailEscrowSkipThenRelease(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createNonFkAssetTables(db);
      createAuctionEscrowTable(db);
      String login = "l055_escrow_acc";
      long accId = new AccountDao(db).findOrCreate(login, "").id();
      CharacterDao dao = new CharacterDao(db);
      LocalDateTime now = LocalDateTime.of(2026, 12, 31, 18, 0, 0);

      CharacterDao.Character escrowed = dao.create(accId, 0, "escrow_hero", 1);
      require(escrowed != null, "seed escrow_hero failed");
      setDeleteAt(db, escrowed.id(), now.minusHours(80).toString());
      seedNonFkAssets(db, escrowed.id(), 930001L, 7301L, 33001L);
      execUpdate(
          db,
          "INSERT INTO auction_listings(seller_id, status) VALUES(?, 'ACTIVE')",
          escrowed.id());

      BatchPurgeSummary blocked = runBatchPurgeTx(db, login, now);
      require(
          blocked.expiredCandidates() == 1
              && blocked.purgedCount() == 0
              && blocked.skippedEscrowCount() == 1,
          "active non-mail escrow must skip expired character purge, got " + blocked);
      assertCharacterAndAssetsIntact(db, escrowed.id(), 930001L, 7301L);
      require(
          queryCount(
                  db,
                  "SELECT COUNT(*) FROM auction_listings WHERE seller_id = ? AND status = 'ACTIVE'",
                  escrowed.id())
              == 1,
          "active auction escrow must remain untouched");

      // Once auction settles, purge succeeds with 0 non-FK orphans
      execUpdate(
          db,
          "UPDATE auction_listings SET status = 'COMPLETED' WHERE seller_id = ?",
          escrowed.id());
      BatchPurgeSummary released = runBatchPurgeTx(db, login, now);
      require(
          released.purgedCount() == 1 && released.skippedEscrowCount() == 0,
          "settled escrow role must purge cleanly, got " + released);
      assertCharacterDeletedAndZeroOrphans(db, escrowed.id());
    }
  }

  private static void assertCharacterDeletedAndZeroOrphans(Database db, long charId)
      throws SQLException {
    require(
        queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", charId) == 0,
        "expired game_character must be physically deleted: id=" + charId);
    require(
        queryCount(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?", charId)
            == 0,
        "character_inventory orphan count must be 0: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_protocol_customizing WHERE character_id = ?",
                charId)
            == 0,
        "character_protocol_customizing orphan count must be 0: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_protocol_customizing_state WHERE character_id = ?",
                charId)
            == 0,
        "character_protocol_customizing_state orphan count must be 0: id=" + charId);
    try (Connection conn = db.open()) {
      Map<String, Integer> audit = L055_PurgeBindingOrphanGuard.auditNonFkOrphanRows(conn, charId);
      for (Map.Entry<String, Integer> entry : audit.entrySet()) {
        require(
            entry.getValue() == 0,
            "non-FK orphan count must be 0 for " + entry.getKey() + ", got " + entry.getValue());
      }
    }
  }

  private static void assertCharacterAndAssetsIntact(
      Database db, long charId, long itemSerial, long instanceId) throws SQLException {
    require(
        queryCount(db, "SELECT COUNT(*) FROM game_character WHERE id = ?", charId) == 1,
        "retained game_character must exist: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_inventory WHERE character_id = ? AND item_serial = ?",
                charId,
                itemSerial)
            == 1,
        "retained character_inventory must stay intact: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_protocol_customizing WHERE character_id = ?",
                charId)
            == 1,
        "retained character_protocol_customizing must stay intact: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM character_protocol_customizing_state WHERE character_id = ?",
                charId)
            == 1,
        "retained character_protocol_customizing_state must stay intact: id=" + charId);
    require(
        queryCount(
                db,
                "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id = ?",
                instanceId)
            == 1,
        "retained equipment_instance_status must stay intact: id=" + charId);
  }

  private static BatchPurgeSummary runBatchPurgeTx(Database db, String login, LocalDateTime now)
      throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        BatchPurgeSummary summary =
            L055_PurgeBindingOrphanGuard.purgeExpiredByLogin(conn, tx, login, now);
        tx.execute("COMMIT");
        return summary;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static SinglePurgeResult runSinglePurgeTx(
      Database db,
      String login,
      long charId,
      long accId,
      String expectedDeleteAt,
      LocalDateTime now)
      throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        SinglePurgeResult result =
            L055_PurgeBindingOrphanGuard.purgeSingleExpiredRowInSavepoint(
                conn, tx, login, charId, accId, expectedDeleteAt, now);
        tx.execute("COMMIT");
        return result;
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  private static void seedNonFkAssets(
      Database db, long charId, long itemSerial, long instanceId, long playerSerial)
      throws SQLException {
    execUpdate(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id) "
            + "VALUES(?, ?, 1, 0, ?, 'ITM_L055_SWORD')",
        instanceId,
        charId,
        itemSerial);
    execUpdate(
        db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) "
            + "VALUES(?, 'WEAPON', 1001, ?)",
        charId,
        instanceId);
    execUpdate(
        db,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
            + "VALUES(?, 'BASE', 'ATK', 150.0, 'l055')",
        instanceId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_identity(character_id,player_serial,source) "
            + "VALUES(?, ?, 'l055')",
        charId,
        playerSerial);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing(character_id,part_type,mesh_index,color1_index,color2_index,source) "
            + "VALUES(?, 'HEAD', 1, 2, 3, 'l055')",
        charId);
    execUpdate(
        db,
        "INSERT INTO character_protocol_customizing_state(character_id,skin_index,source) "
            + "VALUES(?, 1, 'l055')",
        charId);
  }

  private static void createNonFkAssetTables(Database db) throws SQLException {
    execDdl(
        db,
        "CREATE TABLE IF NOT EXISTS character_equipment ("
            + "character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,"
            + "instance_id INTEGER,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status ("
            + "instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity ("
            + "character_id INTEGER PRIMARY KEY,player_serial INTEGER NOT NULL UNIQUE,"
            + "source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing ("
            + "character_id INTEGER NOT NULL,part_type TEXT NOT NULL,mesh_index INTEGER NOT NULL,"
            + "color1_index INTEGER NOT NULL,color2_index INTEGER NOT NULL,source TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,part_type))",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state ("
            + "character_id INTEGER PRIMARY KEY,skin_index INTEGER NOT NULL,source TEXT NOT NULL)");
  }

  private static void createAuctionEscrowTable(Database db) throws SQLException {
    execDdl(
        db,
        "CREATE TABLE IF NOT EXISTS auction_listings ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,seller_id INTEGER NOT NULL,status TEXT NOT NULL)");
  }

  private static void execDdl(Database db, String... statements) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void execUpdate(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    execUpdate(db, "UPDATE game_character SET delete_at = ? WHERE id = ?", deleteAt, charId);
  }

  private static int queryCount(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void require(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L055_PurgeRegressionFuzzTest failed: " + message);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }
}
