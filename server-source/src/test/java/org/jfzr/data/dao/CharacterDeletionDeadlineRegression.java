/* 【模块职责】验证 CharacterDao 删除截止时间查询在合法值与故障场景下的契约行为。
 * 【上游入口与下游输出】使用临时合成 SQLite 数据库调用 CharacterDao，不触碰真实存档或网络。
 * 【线程模型与不变量】无删除标记与空串保持返回 null 语义；SQL 故障与损坏时间必须抛 IllegalStateException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录创建与清理合成库，不得连接生产数据库。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;

public final class CharacterDeletionDeadlineRegression {
  private CharacterDeletionDeadlineRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("character-deletion-deadline-");
    boolean ownDir = args.length == 0;
    Path fixture = workDir.resolve("character-deletion-deadline.fixture.db");
    Path missingTableFixture = workDir.resolve("character-deletion-missing-table.fixture.db");
    Path lifecycleFixture = workDir.resolve("character-deletion-lifecycle.fixture.db");
    Path boundaryFixture = workDir.resolve("character-deletion-boundary.fixture.db");
    Path shadowingFixture = workDir.resolve("character-deletion-shadowing.fixture.db");
    Path rollbackFixture = workDir.resolve("character-deletion-rollback.fixture.db");
    try {
      checkDeadlineStates(fixture);
      checkMissingTableFault(missingTableFixture);
      checkLifecycleTransitionsAndPurge(lifecycleFixture);
      checkBoundaryAndConcurrentRace(boundaryFixture);
      checkSameAccountCooldownAndShadowingDisambiguation(shadowingFixture);
      checkZeroDeleteSavepointRollback(rollbackFixture);
      System.out.println(
          "CHARACTER_DELETION_DEADLINE_OK: null, blank, missing, future, past, malformed, "
              + "missing-table, lifecycle, purge, 8-slot-reclaim, boundary, concurrent-race, "
              + "same-account-cooldown, shadowing-disambiguation");
    } finally {
      deleteDbFiles(fixture);
      deleteDbFiles(missingTableFixture);
      deleteDbFiles(lifecycleFixture);
      deleteDbFiles(boundaryFixture);
      deleteDbFiles(shadowingFixture);
      deleteDbFiles(rollbackFixture);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void checkDeadlineStates(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      seedSchemaAndRows(db);
      CharacterDao dao = new CharacterDao(db);

      assertNoDeadline(dao, "acc1", "active_null", "NULL delete_at");
      assertNoDeadline(dao, "acc1", "active_blank", "blank delete_at");
      assertNoDeadline(dao, "acc1", "no_such_role", "missing character");

      require(dao.isDeletePending("acc1", "pending_future"), "future delete_at must be pending");
      require(!dao.isDeleteExpired("acc1", "pending_future"), "future delete_at must not be expired");
      long remaining = dao.deleteRemainingSeconds("acc1", "pending_future");
      require(remaining > 0L && remaining <= 7200L, "future remaining seconds out of range: " + remaining);

      require(!dao.isDeletePending("acc1", "expired_past"), "past delete_at must not be pending");
      require(dao.isDeleteExpired("acc1", "expired_past"), "past delete_at must be expired");
      require(dao.deleteRemainingSeconds("acc1", "expired_past") == 0L, "past remaining seconds must be 0");

      assertThrowsIllegalState(
          () -> dao.isDeletePending("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "isDeletePending malformed timestamp");
      assertThrowsIllegalState(
          () -> dao.isDeleteExpired("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "isDeleteExpired malformed timestamp");
      assertThrowsIllegalState(
          () -> dao.deleteRemainingSeconds("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "deleteRemainingSeconds malformed timestamp");
    }
  }

  private static void checkMissingTableFault(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      CharacterDao dao = new CharacterDao(db);
      assertThrowsIllegalState(
          () -> dao.isDeletePending("acc1", "any"),
          SQLException.class,
          "isDeletePending missing table");
      assertThrowsIllegalState(
          () -> dao.isDeleteExpired("acc1", "any"),
          SQLException.class,
          "isDeleteExpired missing table");
      assertThrowsIllegalState(
          () -> dao.deleteRemainingSeconds("acc1", "any"),
          SQLException.class,
          "deleteRemainingSeconds missing table");
      assertThrowsIllegalState(
          () -> dao.purgeExpiredByLogin("acc1"),
          SQLException.class,
          "purgeExpiredByLogin missing table");
    }
  }

  private static void checkLifecycleTransitionsAndPurge(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      db.applySchema();
      long accId = new AccountDao(db).findOrCreate("lifecycle_acc", "").id();
      CharacterDao dao = new CharacterDao(db);

      CharacterDao.Character active = dao.create(accId, 0, "hero_active", 1);
      CharacterDao.Character pending = dao.create(accId, 1, "hero_pending", 1);
      CharacterDao.Character expired = dao.create(accId, 2, "hero_expired", 1);
      require(active != null && pending != null && expired != null, "seed characters failed");

      String future = LocalDateTime.now().plusHours(48).toString();
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(db, pending.id(), future);
      setDeleteAt(db, expired.id(), past);
      seedChildRow(db, active.id());
      seedChildRow(db, pending.id());
      seedChildRow(db, expired.id());

      // markDeleted: succeeds for active, fails without mutating pending or expired
      require(dao.markDeleted("lifecycle_acc", "hero_active"), "markDeleted must succeed for active");
      require(dao.isDeletePending("lifecycle_acc", "hero_active"), "marked active must become pending");
      require(!dao.markDeleted("lifecycle_acc", "hero_pending"), "markDeleted must reject pending");
      require(future.equals(rawDeleteAt(db, pending.id())), "pending delete_at must stay unchanged");
      require(!dao.markDeleted("lifecycle_acc", "hero_expired"), "markDeleted must reject expired");
      require(past.equals(rawDeleteAt(db, expired.id())), "expired delete_at must stay unchanged");

      // restore: succeeds for pending, fails without mutating expired or active
      require(dao.restore("lifecycle_acc", "hero_active"), "restore must succeed for pending");
      require(rawDeleteAt(db, active.id()) == null, "restored character delete_at must be NULL");
      require(!dao.restore("lifecycle_acc", "hero_active"), "restore must return false for active");
      require(!dao.restore("lifecycle_acc", "hero_expired"), "restore must reject expired");
      require(past.equals(rawDeleteAt(db, expired.id())), "expired delete_at must remain unchanged after restore");

      // purgeExpiredByLogin: deletes expired + cascades child rows, keeps active and pending
      int purged = dao.purgeExpiredByLogin("lifecycle_acc");
      require(purged == 1, "purgeExpiredByLogin must delete exactly 1 expired row, got " + purged);
      require(dao.findByName("lifecycle_acc", "hero_expired") == null, "expired row must be physically deleted");
      require(countChildRows(db, expired.id()) == 0, "expired child rows must be cascade deleted");
      require(dao.findByName("lifecycle_acc", "hero_active") != null, "active row must be retained");
      require(dao.findByName("lifecycle_acc", "hero_pending") != null, "pending row must be retained");
      require(countChildRows(db, active.id()) == 1 && countChildRows(db, pending.id()) == 1,
          "non-expired child rows must be retained");

      // malformed delete_at in purgeExpiredByLogin must throw IllegalStateException(DateTimeParseException)
      CharacterDao.Character bad = dao.create(accId, 3, "hero_bad_ts", 1);
      require(bad != null, "seed bad timestamp character failed");
      setDeleteAt(db, bad.id(), "not-a-timestamp");
      assertThrowsIllegalState(
          () -> dao.purgeExpiredByLogin("lifecycle_acc"),
          DateTimeParseException.class,
          "purgeExpiredByLogin malformed timestamp");

      // 8-slot full expiration & reclamation
      long fullAccId = new AccountDao(db).findOrCreate("full8_acc", "").id();
      for (int slot = 0; slot < CharacterDao.MAX_ROLE_PER_ACCOUNT; slot++) {
        CharacterDao.Character ch = dao.create(fullAccId, slot, "slot_hero_" + slot, 1);
        require(ch != null, "create slot " + slot + " failed");
        seedChildRow(db, ch.id());
        setDeleteAt(db, ch.id(), past);
      }
      require(dao.nextFreeSlot("full8_acc") == -1, "all 8 slots must be full before purge");
      int purgedAll = dao.purgeExpiredByLogin("full8_acc");
      require(purgedAll == 8, "purgeExpiredByLogin must purge all 8 expired rows, got " + purgedAll);
      require(dao.nextFreeSlot("full8_acc") == 0, "nextFreeSlot must return 0 after purging all 8 slots");
      CharacterDao.Character recreated = dao.create(fullAccId, 0, "slot_hero_0", 1);
      require(recreated != null && recreated.slot() == 0 && "slot_hero_0".equals(recreated.name()),
          "recreating character with reclaimed slot 0 and reused name must succeed");
    }
  }

  private static void checkBoundaryAndConcurrentRace(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      db.applySchema();
      checkExactBoundaryComplementarity(db);
      checkWholeMinuteIsoPurge(db);
      checkConcurrentRestoreVsPurge(db);
    }
  }

  private static void checkWholeMinuteIsoPurge(Database db) throws Exception {
    String login = "whole_minute_purge_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);
    LocalDateTime wholeMinute = LocalDateTime.of(2026, 12, 30, 12, 0, 0);

    CharacterDao.Character iso16 = dao.create(accId, 0, "wm_iso16", 1);
    CharacterDao.Character iso19 = dao.create(accId, 1, "wm_iso19", 1);
    CharacterDao.Character future16 = dao.create(accId, 2, "wm_future16", 1);
    require(iso16 != null && iso19 != null && future16 != null, "seed whole-minute roles failed");

    setDeleteAt(db, iso16.id(), "2026-12-30T12:00");
    setDeleteAt(db, iso19.id(), "2026-12-30T12:00:00");
    setDeleteAt(db, future16.id(), "2026-12-30T12:01");

    int purged = dao.purgeExpiredByLogin(login, wholeMinute);
    require(purged == 2, "whole-minute purge must delete both 16-char and 19-char rows, got " + purged);
    require(dao.findByName(login, "wm_iso16") == null, "16-char whole-minute row must be purged");
    require(dao.findByName(login, "wm_iso19") == null, "19-char whole-minute row must be purged");
    require(dao.findByName(login, "wm_future16") != null, "future 16-char row must survive purge");
  }

  private static void checkExactBoundaryComplementarity(Database db) throws Exception {
    String login = "boundary_acc";
    long accId = new AccountDao(db).findOrCreate(login, "").id();
    CharacterDao dao = new CharacterDao(db);
    LocalDateTime boundary = LocalDateTime.of(2026, 12, 29, 12, 0, 0, 500_000_000);

    CharacterDao.Character exact = dao.create(accId, 0, "exact_boundary", 1);
    CharacterDao.Character before = dao.create(accId, 1, "just_before", 1);
    CharacterDao.Character past = dao.create(accId, 2, "just_past", 1);
    CharacterDao.Character bad = dao.create(accId, 3, "malformed_ts", 1);
    require(exact != null && before != null && past != null && bad != null, "seed boundary roles failed");

    setDeleteAt(db, exact.id(), boundary.toString());
    setDeleteAt(db, before.id(), boundary.plusNanos(1).toString());
    setDeleteAt(db, past.id(), boundary.minusNanos(1).toString());
    setDeleteAt(db, bad.id(), "not-a-timestamp");
    seedChildRow(db, exact.id());
    seedChildRow(db, before.id());
    seedChildRow(db, past.id());

    // delete_at == now: cannot restore, MUST be purged
    require(!dao.restore(login, "exact_boundary", boundary), "restore must reject delete_at == now");
    require(boundary.toString().equals(rawDeleteAt(db, exact.id())), "exact_boundary delete_at must remain");
    // delete_at == now - 1ns: cannot restore
    require(!dao.restore(login, "just_past", boundary), "restore must reject delete_at < now");
    // malformed timestamp: restore must reject without mutating
    require(!dao.restore(login, "malformed_ts", boundary), "restore must reject malformed delete_at");
    require("not-a-timestamp".equals(rawDeleteAt(db, bad.id())), "malformed delete_at must remain unchanged");
    // delete_at == now + 1ns: restore succeeds, and subsequent purge must NOT delete it
    require(dao.restore(login, "just_before", boundary), "restore must succeed when delete_at > now");
    require(rawDeleteAt(db, before.id()) == null, "restored character must have NULL delete_at");

    // Clear malformed row so purge can verify exact + past deletion cleanly
    setDeleteAt(db, bad.id(), null);
    int purged = dao.purgeExpiredByLogin(login, boundary);
    require(purged == 2, "purgeExpiredByLogin must delete exact_boundary and just_past, got " + purged);
    require(dao.findByName(login, "exact_boundary") == null, "exact_boundary must be purged");
    require(dao.findByName(login, "just_past") == null, "just_past must be purged");
    require(countChildRows(db, exact.id()) == 0 && countChildRows(db, past.id()) == 0,
        "purged boundary child rows must be cascade deleted");
    require(dao.findByName(login, "just_before") != null, "restored character must survive purge");
    require(countChildRows(db, before.id()) == 1, "restored character child row must survive purge");
  }

  private static void checkConcurrentRestoreVsPurge(Database db) throws Exception {
    CharacterDao dao = new CharacterDao(db);
    AccountDao accounts = new AccountDao(db);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int round = 0; round < 30; round++) {
        String login = "race_acc_" + round;
        long accId = accounts.findOrCreate(login, "").id();
        String name = "race_hero_" + round;
        CharacterDao.Character ch = dao.create(accId, 0, name, 1);
        require(ch != null, "seed race hero failed at round " + round);
        seedChildRow(db, ch.id());

        boolean alreadyExpired = (round % 3 == 0);
        long futureNanos = round % 3 == 1 ? 2_000_000L : 25_000_000L;
        LocalDateTime deadline = alreadyExpired
            ? LocalDateTime.now().minusNanos(10_000_000L)
            : LocalDateTime.now().plusNanos(futureNanos);
        setDeleteAt(db, ch.id(), deadline.toString());

        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<Boolean> restoreFuture = pool.submit(() -> {
          barrier.await();
          return dao.restore(login, name);
        });
        Future<Integer> purgeFuture = pool.submit(() -> {
          barrier.await();
          return dao.purgeExpiredByLogin(login);
        });

        boolean restored = restoreFuture.get();
        int purged = purgeFuture.get();
        verifyRaceOutcome(db, dao, login, name, ch.id(), alreadyExpired, restored, purged, round);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyRaceOutcome(
      Database db,
      CharacterDao dao,
      String login,
      String name,
      long charId,
      boolean alreadyExpired,
      boolean restored,
      int purged,
      int round)
      throws Exception {
    if (alreadyExpired) {
      require(!restored, "round " + round + ": expired character must never be restored");
      require(purged == 1, "round " + round + ": expired character must be purged, got " + purged);
    }
    require(!(restored && purged > 0),
        "round " + round + ": restored character must never be concurrently purged");
    if (restored) {
      require(dao.findByName(login, name) != null, "round " + round + ": restored row missing");
      require(rawDeleteAt(db, charId) == null, "round " + round + ": restored delete_at not NULL");
      require(countChildRows(db, charId) == 1, "round " + round + ": restored child row missing");
    } else if (purged > 0) {
      require(dao.findByName(login, name) == null, "round " + round + ": purged row still exists");
      require(countChildRows(db, charId) == 0, "round " + round + ": purged child row remains");
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static String rawDeleteAt(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void seedChildRow(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO character_skill(character_id, skill_id, level) VALUES (?, 'test_skill', 1)")) {
      ps.setLong(1, charId);
      ps.executeUpdate();
    }
  }

  private static int countChildRows(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM character_skill WHERE character_id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedSchemaAndRows(Database db) throws SQLException {
    String future = LocalDateTime.now().plusHours(2).toString();
    String past = LocalDateTime.now().minusHours(2).toString();
    try (var connection = db.open(); Statement sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      sql.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, delete_at TEXT)");
      sql.execute("INSERT INTO account(id, login) VALUES (1, 'acc1')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, name, delete_at) VALUES "
              + "(1, 1, 'active_null', NULL),"
              + "(2, 1, 'active_blank', '   '),"
              + "(3, 1, 'pending_future', '" + future + "'),"
              + "(4, 1, 'expired_past', '" + past + "'),"
              + "(5, 1, 'corrupted_time', 'not-a-timestamp')");
    }
  }

  private static void assertNoDeadline(
      CharacterDao dao, String login, String characterName, String label) {
    require(!dao.isDeletePending(login, characterName), label + " must not be pending");
    require(!dao.isDeleteExpired(login, characterName), label + " must not be expired");
    require(dao.deleteRemainingSeconds(login, characterName) == 0L, label + " remaining seconds must be 0");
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

  private static void checkSameAccountCooldownAndShadowingDisambiguation(Path fixture)
      throws Exception {
    try (var db = new Database(fixture.toString())) {
      db.applySchema();
      String login = "shadow_acc";
      long accId = new AccountDao(db).findOrCreate(login, "").id();
      CharacterDao dao = new CharacterDao(db);

      // 1. 同账号软删冷静期内再次创建同名角色必须被查重与原子插入阻断
      CharacterDao.Character original = dao.create(accId, 0, "Hero", 1);
      require(original != null, "seed Hero failed");
      require(dao.markDeleted(login, "Hero"), "markDeleted Hero must succeed");
      require(dao.nameExistsForAccount(accId, "Hero"), "同账号待删角色名必须被 nameExistsForAccount 拦住");
      require(dao.nameExists(login, "Hero"), "同账号待删角色名必须被 nameExists(login, name) 拦住");
      require(!dao.nameExists("Hero"), "全服活跃查重不应被待删角色阻塞");
      require(dao.create(accId, 1, "Hero", 1) == null, "CharacterDao.create(accountId) 必须拒绝同账号待删重名");
      require(
          dao.create(login, 1, "Hero", 1, 1, null, null) == null,
          "CharacterDao.create(login) 必须拒绝同账号待删重名");

      // 2. 手工构造历史数据：slot=0 软删 Hero + slot=1 活跃 Hero，验证活跃优先与按 ID 消歧
      long activeId = insertRawActiveRow(db, accId, 1, "Hero");
      CharacterDao.Character byLoginAndName = dao.findByLoginAndName(login, "Hero");
      CharacterDao.Character byName = dao.findByName(login, "Hero");
      CharacterDao.Character pendingRow = dao.findPendingDeletedByLoginAndName(login, "Hero");
      require(
          byLoginAndName != null && byLoginAndName.id() == activeId,
          "findByLoginAndName 必须优先返回活跃角色 id=" + activeId);
      require(
          byName != null && byName.id() == activeId,
          "findByName 必须优先返回活跃角色 id=" + activeId);
      require(
          pendingRow != null && pendingRow.id() == original.id(),
          "findPendingDeletedByLoginAndName 必须返回待删角色 id=" + original.id());

      require(!dao.isDeletePendingById(activeId), "新活跃角色按 ID 判定 isDeletePendingById 必须为 false");
      require(!dao.isDeleteExpiredById(activeId), "新活跃角色按 ID 判定 isDeleteExpiredById 必须为 false");
      require(dao.deleteRemainingSecondsById(activeId) == 0L, "新活跃角色剩余删除秒数必须为 0");
      require(dao.isDeletePendingById(original.id()), "旧软删角色按 ID 判定 isDeletePendingById 必须为 true");
      require(!dao.isDeleteExpiredById(original.id()), "旧软删角色未到期时 isDeleteExpiredById 必须为 false");
      require(dao.deleteRemainingSecondsById(original.id()) > 0L, "旧软删角色剩余删除秒数必须大于 0");
    }
  }

  private static long insertRawActiveRow(Database db, long accId, int slot, String name)
      throws SQLException {
    String sql =
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia)"
            + " VALUES (?, ?, ?, 1, 1, 0, 0, 0) RETURNING id";
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accId);
      ps.setInt(2, slot);
      ps.setString(3, name);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "insertRawActiveRow failed");
        return rs.getLong(1);
      }
    }
  }

  private static void checkZeroDeleteSavepointRollback(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      db.applySchema();
      AccountDao accounts = new AccountDao(db);
      CharacterDao dao = new CharacterDao(db);
      MailService mailSvc = new MailService(db);

      long senderAccId = accounts.findOrCreate("rollback_sender_acc", "").id();
      long targetAccId = accounts.findOrCreate("rollback_target_acc", "").id();
      CharacterDao.Character sender = dao.create(senderAccId, 0, "RollbackSender", 1);
      CharacterDao.Character target = dao.create(targetAccId, 0, "RollbackTarget", 1);
      require(sender != null && target != null, "seed rollback characters failed");

      try (var conn = db.open(); var sql = conn.createStatement()) {
        MailService.ensureSchema(conn);
        sql.execute(
            "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
                + "owner INTEGER NOT NULL, source_key TEXT NOT NULL, "
                + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner, source_key))");
        sql.execute("UPDATE game_character SET gold = 5000 WHERE id = " + sender.id());
      }
      var sent = mailSvc.sendMail(sender.id(), "RollbackTarget", "CAS", "gold", 100L, 0L, 0L, List.of());
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(db, target.id(), past);

      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute(
            "CREATE TRIGGER tr_test_cas_mismatch AFTER UPDATE OF deleted ON track2_mail "
                + "WHEN NEW.deleted = 1 BEGIN "
                + "UPDATE game_character SET delete_at = NULL WHERE id = NEW.owner; "
                + "END");
      }

      int purgedOnMismatch = dao.purgeExpiredByLogin("rollback_target_acc");
      require(purgedOnMismatch == 0, "CAS mismatch must return 0, got " + purgedOnMismatch);
      require(past.equals(rawDeleteAt(db, target.id())), "rollback must preserve original delete_at");
      require(countActiveMailById(db, sent.mailId()) == 1, "rollback must keep unclaimed mail active");
      require(mailSvc.listDetailed(sender.id()).isEmpty(), "rollback must revert MAIL_RETURN delivery");

      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("DROP TRIGGER tr_test_cas_mismatch");
      }

      int purgedAfterDrop = dao.purgeExpiredByLogin("rollback_target_acc");
      require(purgedAfterDrop == 1, "purge must delete 1 row after trigger drop, got " + purgedAfterDrop);
      require(dao.findByName("rollback_target_acc", "RollbackTarget") == null, "target must be deleted");
      var returned = mailSvc.listDetailed(sender.id());
      require(
          returned.size() == 1 && "MAIL_RETURN".equals(returned.get(0).mailKind()),
          "sender must receive MAIL_RETURN once purge commits");
    }
  }

  private static int countActiveMailById(Database db, long mailId) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM track2_mail WHERE id = ? AND deleted = 0")) {
      ps.setLong(1, mailId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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
