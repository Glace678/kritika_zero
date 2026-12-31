/* 【模块职责】验证 CharacterDao 在同名软删角色行与新建活跃角色行共存时的全生命周期行为。
 * 【上游入口与下游输出】使用独立临时 SQLite 数据库测试 findByLoginAndName、findByName、删除状态与清理逻辑。
 * 【线程模型与不变量】同名活跃行存在时始终优先命中活跃行；旧软删行到期清理不影响活跃行，独立软删契约不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录建库并回收；修改后运行 L130CharacterSoftDeleteCollisionTest。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;

public final class L130CharacterSoftDeleteCollisionTest {
  private L130CharacterSoftDeleteCollisionTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l130-char-soft-delete-collision-");
    boolean ownDir = args.length == 0;
    Path fixture = workDir.resolve("collision.fixture.db");
    try (Database db = new Database(fixture.toString())) {
      db.applySchema();
      verifyLegacyCollision(db, "collision_low_acc", "HeroA", 0, 1);
      verifyLegacyCollision(db, "collision_high_acc", "HeroHigh", 2, 0);
      verifyCaseFoldedRestore(db);
      verifyPurgeRollbackCause(db);
      verifyStandaloneSoftDeleteContracts(db);
      verifyPurchasedSlotLimit(db);
      System.out.println(
          "L130_CHARACTER_SOFT_DELETE_COLLISION_OK: low-slot, high-slot, expired-purge, "
              + "redelete-active, standalone-lifecycle");
    } finally {
      deleteDbFiles(fixture);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void verifyLegacyCollision(Database db, String login, String name,
      int oldSlot, int activeSlot) throws SQLException {
    long account = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);
    var old = dao.create(account, oldSlot, name, 1);
    require(old != null && old.slot() == oldSlot, "create old role");
    require(dao.markDeleted(login, name) && dao.isDeletePending(login, name), "old role pending");

    // Current registration refuses this historical state. Recreate the stored row without
    // weakening normal creation; its ordinary DAO readers must still choose the active role.
    require(dao.create(account, activeSlot, name, 2) == null, "no duplicate registration in grace");
    var active = dao.create(account, activeSlot, "temporary_" + name, 2);
    require(active != null && active.id() != old.id(), "distinct active role");
    renameLegacyRow(db, active.id(), name);
    assertActivePreferred(dao, login, name, active.id(), activeSlot, "legacy collision");
    require(!dao.restore(login, name), "restore refuses active name");

    setDeleteAt(db, old.id(), LocalDateTime.now().minusHours(2).toString());
    assertActivePreferred(dao, login, name, active.id(), activeSlot, "expired coexistence");
    require(dao.purgeExpiredByLogin(login) == 1 && dao.findById(old.id()) == null, "only old role purged");
    assertActivePreferred(dao, login, name, active.id(), activeSlot, "after purge");
    require(dao.markDeleted(login, name) && dao.isDeletePending(login, name), "active role now pending");
    require(!dao.isDeleteExpired(login, name) && dao.deleteRemainingSeconds(login, name) > 0, "fresh grace");
  }

  private static void renameLegacyRow(Database db, long id, String name) throws SQLException {
    try (var conn = db.open(); var rename = conn.prepareStatement("UPDATE game_character SET name=? WHERE id=?")) {
      rename.setString(1, name);
      rename.setLong(2, id);
      require(rename.executeUpdate() == 1, "historical row renamed");
    }
  }

  private static void verifyCaseFoldedRestore(Database db) throws SQLException {
    long owner = new AccountDao(db).findOrCreate("case_acc", "").id();
    CharacterDao dao = new CharacterDao(db);
    var old = dao.create(owner, 0, "CaseRose", 1);
    require(dao.markDeletedById(old.id()), "pending role");
    var active = dao.create(owner, 1, "CaseNew", 2);
    renameLegacyRow(db, active.id(), "cASERose");
    setDeleteAt(db, active.id(), " ");
    require(!dao.restore("case_acc", "CaseRose"), "name-based restore rejects case-only active collision");
    require(!dao.restoreById(old.id()), "ID-based restore rejects same collision");
    require(dao.isDeletePendingById(old.id()), "failed restore preserves deadline");
  }

  private static void verifyPurgeRollbackCause(Database db) throws SQLException {
    String login = "rollback_acc";
    long owner = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);
    var old = dao.create(owner, 0, "ReturnMail", 1);
    setDeleteAt(db, old.id(), LocalDateTime.now().minusHours(1).toString());
    try (var c = db.open(); var sql = c.createStatement()) {
      sql.execute("CREATE TRIGGER qa_purge_abort BEFORE DELETE ON game_character "
          + "BEGIN SELECT RAISE(ROLLBACK, 'owned purge transaction fault'); END");
      try {
        dao.purgeExpiredByLogin(login);
        throw new AssertionError("transaction rollback must escape the row-level retry");
      } catch (IllegalStateException failed) {
        require(failed.getCause() instanceof SQLException
            && failed.getCause().getMessage().contains("owned purge transaction fault"),
            "preserve original SQLite trigger error");
      } finally {
        sql.execute("DROP TRIGGER qa_purge_abort");
      }
    }
    require(dao.findById(old.id()) != null && dao.purgeExpiredByLogin(login) == 1,
        "the complete role survived rollback and can be retried");
  }

  private static void verifyStandaloneSoftDeleteContracts(Database db) throws SQLException {
    String login = "standalone_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);

    CharacterDao.Character role = dao.create(accId, 0, "HeroB", 1);
    require(role != null, "create HeroB failed");
    require(dao.markDeleted(login, "HeroB"), "markDeleted HeroB failed");

    CharacterDao.Character byLogin = dao.findByLoginAndName(login, "HeroB");
    CharacterDao.Character byName = dao.findByName(login, "HeroB");
    require(byLogin != null && byLogin.id() == role.id(), "standalone findByLoginAndName mismatch");
    require(byName != null && byName.id() == role.id(), "standalone findByName mismatch");
    require(dao.isDeletePending(login, "HeroB"), "standalone HeroB must be pending");
    require(!dao.isDeleteExpired(login, "HeroB"), "standalone HeroB must not be expired");
    require(dao.deleteRemainingSeconds(login, "HeroB") > 0L, "standalone remaining must be > 0");

    require(dao.restore(login, "HeroB"), "standalone restore must succeed");
    assertActivePreferred(dao, login, "HeroB", role.id(), 0, "restored standalone HeroB");

    setDeleteAt(db, role.id(), LocalDateTime.now().minusHours(3).toString());
    require(!dao.isDeletePending(login, "HeroB"), "expired HeroB must not be pending");
    require(dao.isDeleteExpired(login, "HeroB"), "expired HeroB must be expired");
    require(dao.deleteRemainingSeconds(login, "HeroB") == 0L, "expired remaining must be 0");
    require(!dao.restore(login, "HeroB"), "expired HeroB restore must fail");

    setDeleteAt(db, role.id(), "corrupted-timestamp");
    assertThrowsIllegalState(
        () -> dao.isDeletePending(login, "HeroB"),
        DateTimeParseException.class,
        "standalone isDeletePending malformed timestamp");
    assertThrowsIllegalState(
        () -> dao.isDeleteExpired(login, "HeroB"),
        DateTimeParseException.class,
        "standalone isDeleteExpired malformed timestamp");
    assertThrowsIllegalState(
        () -> dao.deleteRemainingSeconds(login, "HeroB"),
        DateTimeParseException.class,
        "standalone deleteRemainingSeconds malformed timestamp");
  }

  private static void verifyPurchasedSlotLimit(Database db) throws SQLException {
    String login = "paid_slots";
    long account = new AccountDao(db).findOrCreate(login, "").id();
    var roles = new CharacterDao(db);
    var starter = roles.create(account, 0, "StarterSlots", 1);
    try (var connection = db.open(); var grant = connection.prepareStatement("""
        INSERT INTO p12_cashshop_entitlement(character_id,product_key,quantity,updated_at)
        VALUES(?,'premium_player_slot',?,0)
        ON CONFLICT(character_id,product_key) DO UPDATE SET quantity=excluded.quantity
        """)) {
      grant.setLong(1, starter.id());
      grant.setLong(2, 2);
      grant.executeUpdate();
      require(roles.maxCharacterSlots(login) == 10, "two purchased slots");
      require(roles.create(account, 9, "LastPaid", 1) != null, "last paid slot");
      require(roles.create(account, 10, "BeyondPaid", 1) == null, "past paid limit");
      require(roles.nextFreeSlot(login) == 1, "find vacancy without reading appearance");
      grant.setLong(2, 2_147_483_648L);
      grant.executeUpdate();
      require(roles.maxCharacterSlots(login) == 16, "64-bit stored quantity clamps to eight extra slots");
    }
  }

  private static void assertActivePreferred(
      CharacterDao dao,
      String login,
      String name,
      long expectedId,
      int expectedSlot,
      String label) {
    CharacterDao.Character byLogin = dao.findByLoginAndName(login, name);
    CharacterDao.Character byName = dao.findByName(login, name);
    require(
        byLogin != null && byLogin.id() == expectedId && byLogin.slot() == expectedSlot,
        label + ": findByLoginAndName did not return active row");
    require(
        byName != null && byName.id() == expectedId && byName.slot() == expectedSlot,
        label + ": findByName did not return active row");
    require(!dao.isDeletePending(login, name), label + ": active row must not be delete pending");
    require(!dao.isDeleteExpired(login, name), label + ": active row must not be delete expired");
    require(
        dao.deleteRemainingSeconds(login, name) == 0L,
        label + ": active row remaining seconds must be 0");
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static void assertThrowsIllegalState(
      Runnable action, Class<? extends Throwable> expectedCause, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      if (!expectedCause.isInstance(expected.getCause())) {
        throw new AssertionError(label + " unexpected cause: " + expected.getCause(), expected);
      }
      return;
    }
    throw new AssertionError(label + " must throw IllegalStateException");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
