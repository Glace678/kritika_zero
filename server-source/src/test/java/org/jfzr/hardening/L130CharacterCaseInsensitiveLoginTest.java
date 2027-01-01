/* 【模块职责】验证 CharacterDao 全部按登录名访问的 SQL 遵循 LOWER(login) 大小写不敏感匹配契约。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用 AccountDao 与 CharacterDao，不触碰真实存档。
 * 【线程模型与不变量】同一账号的不同大小写及首尾空白登录名命中相同角色集；角色名 ch.name 保持大小写敏感；null/空白不抛 NPE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录创建与清理测试库；验证入口为直接运行 main。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;

public final class L130CharacterCaseInsensitiveLoginTest {
  private L130CharacterCaseInsensitiveLoginTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l130-char-login-nocase-");
    Path dbPath = workDir.resolve("l130.fixture.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      AccountDao accountDao = new AccountDao(db);
      CharacterDao characterDao = new CharacterDao(db);

      AccountDao.Account account = accountDao.findOrCreate("AliceUser", "pw");
      require(account != null && account.id() > 0, "创建混合大小写账号 AliceUser 失败");

      verifyCreateAndLookup(characterDao, account.id());
      verifyLifecycleAndPurge(db, characterDao);
      verifyOwnedPendingAndSlots(db, characterDao, account.id());
      verifyNameExistsAndRestoreConflict(db, accountDao, characterDao, account.id());
      verifyNullAndBlankInputs(characterDao);
      verifyQueryPlanUsesIndex(db);

      System.out.println("L130_CHARACTER_CASE_INSENSITIVE_LOGIN_OK");
    } finally {
      deleteDbFiles(dbPath);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyCreateAndLookup(CharacterDao dao, long expectedAccountId) {
    CharacterDao.Character first = dao.create("aliceuser", 0, "HeroAlpha", 1, 1, null, null);
    require(first != null, "使用全小写登录名 aliceuser 创角必须成功");
    require(first.accountId() == expectedAccountId, "全小写创角必须归属原账号");

    CharacterDao.Character second = dao.create(" ALICEUSER ", 1, "HeroBeta", 2, 1, null, null);
    require(second != null, "使用带空白的大写登录名 ' ALICEUSER ' 创角必须成功");
    require(second.accountId() == expectedAccountId, "大写带空白创角必须归属原账号");

    String[] variants = {"AliceUser", "aliceuser", "ALICEUSER", "  aLiCeUsEr  "};
    for (String login : variants) {
      List<CharacterDao.Character> list = dao.listByLogin(login);
      require(list.size() == 2, "listByLogin(" + login + ") 应返回 2 个角色，实际: " + list.size());
      require(dao.countVisible(login) == 2, "countVisible(" + login + ") 应返回 2");
      require(dao.nextFreeSlot(login) == 2, "nextFreeSlot(" + login + ") 应返回 2");

      CharacterDao.Character byLoginAndName = dao.findByLoginAndName(login, "HeroAlpha");
      require(
          byLoginAndName != null && byLoginAndName.id() == first.id(),
          "findByLoginAndName(" + login + ", HeroAlpha) 必须命中首个角色");

      CharacterDao.Character byName = dao.findByName(login, "HeroBeta");
      require(
          byName != null && byName.id() == second.id(),
          "findByName(" + login + ", HeroBeta) 必须命中第二个角色");
    }

    // 确认角色名 ch.name 保持原有大小写敏感语义
    require(dao.findByName("aliceuser", "heroalpha") == null, "角色名匹配不应变为大小写不敏感");
    require(dao.findByLoginAndName("ALICEUSER", "herobeta") == null, "findByLoginAndName 角色名应保持大小写敏感");
  }

  private static void verifyLifecycleAndPurge(Database db, CharacterDao dao) throws SQLException {
    require(dao.markDeleted("ALICEUSER", "HeroAlpha"), "使用大写登录名 markDeleted 必须成功");
    require(dao.countVisible("aliceuser") == 1, "软删后 countVisible 应为 1");
    require(dao.isDeletePending("  aliceuser  ", "HeroAlpha"), "软删后 isDeletePending 必须为 true");
    require(!dao.isDeleteExpired("AliceUser", "HeroAlpha"), "冷静期内 isDeleteExpired 必须为 false");

    long remaining = dao.deleteRemainingSeconds("aLiCeUsEr", "HeroAlpha");
    require(remaining > 0L, "冷静期内 deleteRemainingSeconds 必须大于 0，实际: " + remaining);

    require(dao.restore(" aliceuser ", "HeroAlpha"), "使用不同大小写登录名 restore 必须成功");
    require(!dao.isDeletePending("ALICEUSER", "HeroAlpha"), "恢复后 isDeletePending 必须为 false");
    require(dao.countVisible("ALICEUSER") == 2, "恢复后 countVisible 应回到 2");

    CharacterDao.Character alpha = dao.findByName("aliceuser", "HeroAlpha");
    require(alpha != null, "恢复后应能查回 HeroAlpha");

    String pastDeadline = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(db, alpha.id(), pastDeadline);
    require(dao.isDeleteExpired("ALICEUSER", "HeroAlpha"), "过期后 isDeleteExpired 必须为 true");
    require(dao.deleteRemainingSeconds(" aliceuser ", "HeroAlpha") == 0L, "过期后剩余秒数应为 0");

    int purged = dao.purgeExpiredByLogin("  ALICEUSER  ");
    require(purged == 1, "purgeExpiredByLogin 应清理 1 个过期角色，实际: " + purged);
    require(dao.findByName("AliceUser", "HeroAlpha") == null, "清理后 HeroAlpha 应不存在");
    require(dao.countVisible("aliceuser") == 1, "清理后剩余可见角色应为 1");
    require(dao.nextFreeSlot("ALICEUSER") == 0, "清理 0 号槽角色后 nextFreeSlot 应回到 0");
  }

  private static void verifyNullAndBlankInputs(CharacterDao dao) {
    String[] emptyLogins = {null, "", "   "};
    for (String login : emptyLogins) {
      require(dao.listByLogin(login).isEmpty(), "空登录名 listByLogin 必须返回空列表");
      require(dao.countVisible(login) == 0, "空登录名 countVisible 必须返回 0");
      require(dao.findByName(login, "HeroBeta") == null, "空登录名 findByName 必须返回 null");
      require(dao.findByLoginAndName(login, "HeroBeta") == null, "空登录名 findByLoginAndName 必须返回 null");
      require(dao.deleteRemainingSeconds(login, "HeroBeta") == 0L, "空登录名 deleteRemainingSeconds 必须返回 0");
      require(!dao.isDeleteExpired(login, "HeroBeta"), "空登录名 isDeleteExpired 必须返回 false");
      require(!dao.isDeletePending(login, "HeroBeta"), "空登录名 isDeletePending 必须返回 false");
      require(!dao.markDeleted(login, "HeroBeta"), "空登录名 markDeleted 必须返回 false");
      require(!dao.restore(login, "HeroBeta"), "空登录名 restore 必须返回 false");
      require(dao.purgeExpiredByLogin(login) == 0, "空登录名 purgeExpiredByLogin 必须返回 0");
      require(dao.nextFreeSlot(login) == 0, "空登录名 nextFreeSlot 必须返回 0");
      require(!dao.isActiveOwned(login, 1L), "空登录名 isActiveOwned 必须返回 false");
      require(
          dao.findPendingDeletedByLoginAndName(login, "HeroBeta") == null,
          "空登录名 findPendingDeletedByLoginAndName 必须返回 null");
      require(
          dao.maxCharacterSlots(login) == CharacterDao.MAX_ROLE_PER_ACCOUNT,
          "空登录名 maxCharacterSlots 必须返回基础上限");
      require(dao.create(login, 3, "GhostHero", 1, 1, null, null) == null, "空登录名 create 必须返回 null");
    }
  }

  private static void verifyOwnedPendingAndSlots(Database db, CharacterDao dao, long accountId)
      throws SQLException {
    CharacterDao.Character beta = dao.findByName("aliceuser", "HeroBeta");
    require(beta != null && beta.accountId() == accountId, "应存在活跃角色 HeroBeta");

    String[] variants = {"AliceUser", "aliceuser", "ALICEUSER", "  aLiCeUsEr  "};
    for (String login : variants) {
      require(dao.isActiveOwned(login, beta.id()), "isActiveOwned(" + login + ") 应命中活跃角色");
    }

    setDeleteAt(db, beta.id(), "   ");
    require(dao.isActiveOwned("ALICEUSER", beta.id()), "空白 delete_at 应视为活跃归属角色");
    setDeleteAt(db, beta.id(), null);

    grantExtraSlots(db, beta.id(), 2);
    for (String login : variants) {
      require(
          dao.maxCharacterSlots(login) == CharacterDao.MAX_ROLE_PER_ACCOUNT + 2,
          "maxCharacterSlots(" + login + ") 应累加已购扩展槽位");
    }

    CharacterDao.Character gamma = dao.create("aliceuser", 0, "HeroGamma", 1, 1, null, null);
    require(gamma != null, "创建 HeroGamma 必须成功");
    require(dao.markDeleted("ALICEUSER", "HeroGamma"), "软删 HeroGamma 必须成功");
    require(!dao.isActiveOwned("ALICEUSER", gamma.id()), "软删后 isActiveOwned 必须返回 false");

    for (String login : variants) {
      CharacterDao.Character pending = dao.findPendingDeletedByLoginAndName(login, "HeroGamma");
      require(
          pending != null && pending.id() == gamma.id(),
          "findPendingDeletedByLoginAndName(" + login + ") 必须命中待删角色");
    }
    require(
        dao.findPendingDeletedByLoginAndName("ALICEUSER", "herogamma") == null,
        "findPendingDeletedByLoginAndName 角色名应保持大小写敏感");
  }

  private static void verifyNameExistsAndRestoreConflict(
      Database db, AccountDao accountDao, CharacterDao dao, long aliceId) throws SQLException {
    AccountDao.Account bob = accountDao.findOrCreate("BobUser", "pw");
    require(bob != null && bob.id() > 0, "创建第二个账号 BobUser 失败");

    String[] aliceVariants = {"AliceUser", "aliceuser", "ALICEUSER", "  aLiCeUsEr  "};
    require(dao.nameExistsForAccount(aliceId, "herobeta"), "nameExistsForAccount 应按大小写无关命中活跃角色");
    require(dao.nameExistsForAccount(bob.id(), "HEROBETA"), "跨账号 nameExistsForAccount 应命中活跃角色");
    require(dao.nameExistsForAccount(aliceId, "herogamma"), "同账号 nameExistsForAccount 应按大小写无关命中待删角色");
    require(!dao.nameExistsForAccount(bob.id(), "herogamma"), "跨账号不应被他人的待删角色名拦截");

    for (String login : aliceVariants) {
      require(dao.nameExists(login, "herobeta"), "nameExists(" + login + ", herobeta) 应命中活跃角色");
      require(dao.nameExists(login, "HEROGAMMA"), "nameExists(" + login + ", HEROGAMMA) 应命中本账号待删角色");
    }
    require(!dao.nameExists("BOBUSER", "herogamma"), "跨账号 nameExists 不应被他人的待删角色名拦截");

    CharacterDao.Character bobHero = dao.create("BOBUSER", 0, "herogamma", 1, 1, null, null);
    require(bobHero != null, "BobUser 创建与 Alice 待删角色仅大小写不同的活跃角色应成功");
    require(!dao.restore("ALICEUSER", "HeroGamma"), "存在大小写不同的活跃同名角色时 restore 必须拒绝");

    setDeleteAt(db, bobHero.id(), "   ");
    require(!dao.restore("ALICEUSER", "HeroGamma"), "存在空白 delete_at 活跃同名角色时 restore 必须拒绝");
    setDeleteAt(db, bobHero.id(), null);

    require(dao.markDeleted("bobuser", "herogamma"), "软删 BobUser 的 herogamma 应成功");
    require(dao.restore("  aLiCeUsEr  ", "HeroGamma"), "活跃冲突解除后 restore 必须成功");
  }

  private static void grantExtraSlots(Database db, long charId, int quantity) throws SQLException {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement ("
              + "character_id INTEGER NOT NULL,"
              + "product_key TEXT NOT NULL,"
              + "quantity INTEGER NOT NULL DEFAULT 1,"
              + "expires_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, product_key))");
      try (var ps =
          conn.prepareStatement(
              "INSERT INTO p12_cashshop_entitlement"
                  + "(character_id, product_key, quantity, expires_at, updated_at)"
                  + " VALUES (?, 'premium_player_slot', ?, 0, 1)")) {
        ps.setLong(1, charId);
        ps.setInt(2, quantity);
        ps.executeUpdate();
      }
    }
  }

  private static void verifyQueryPlanUsesIndex(Database db) throws SQLException {
    String directPlan = explainPlan(db, "SELECT id FROM account WHERE LOWER(login) = ?", "aliceuser");
    require(
        directPlan.contains("idx_account_login_nocase"),
        "直接查询计划未命中 idx_account_login_nocase: " + directPlan);

    String joinPlan =
        explainPlan(
            db,
            "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = ?",
            "aliceuser");
    require(
        joinPlan.contains("idx_account_login_nocase"),
        "JOIN 查询计划未命中 idx_account_login_nocase: " + joinPlan);
  }

  private static String explainPlan(Database db, String sql, String param) throws SQLException {
    StringBuilder plan = new StringBuilder();
    try (var conn = db.open();
        var ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setString(1, param);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString(4)).append('\n');
        }
      }
    }
    return plan.toString();
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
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
