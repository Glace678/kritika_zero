// 【模块职责】验证公会邀请与接受邀请在同一 WriteTxn 内执行动态 AUTH_KEY_RECRUIT 权限校验。
// 【上游入口与下游输出】在隔离临时 SQLite 库中覆盖默认权限、动态授/撤权、原子删邀请行及并发撤销场景。
// 【线程模型与不变量】主线程顺序验证权限契约，并发场景在 WAL+WriteTxn 下校验无越权入会与数据一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildDao.invite/acceptInvite 或 GuildInvitations 权限逻辑后必须复跑本测试。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.WriteTxn;

public final class L132GuildInvitationAuthorityTest {
  private static final long GUILD_OID = 10L;
  private static final String GUILD_ID = "AlphaGuild";
  private static final long MASTER_ID = 101L;
  private static final long MANAGER_ID = 102L;
  private static final long NORMAL_ID = 103L;
  private static final long TARGET_A_ID = 104L;
  private static final long TARGET_B_ID = 105L;
  private static final long TARGET_C_ID = 106L;

  private L132GuildInvitationAuthorityTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-guild-invite-auth-");
    try {
      verifyDefaultAuthorityWithoutTable(tempDir.resolve("default.db"));
      verifyDynamicNormalGrantAndRevoke(tempDir.resolve("dynamic.db"));
      verifyManagerRevokeAndErrorCodes(tempDir.resolve("manager-revoke.db"));
      verifyConcurrentRevokeAndAcceptAtomicity(tempDir.resolve("concurrent.db"));
      System.out.println("L132GuildInvitationAuthorityTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyDefaultAuthorityWithoutTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false);
      GuildDao dao = new GuildDao(db);

      GuildDao.Change normalDenied = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", "TargetA");
      require(normalDenied.result() == 5 && !normalDenied.changed(),
          "默认权限下普通成员邀请应返回码 5, actual=" + normalDenied);
      require(countInvitations(db, GUILD_OID, TARGET_A_ID) == 0,
          "普通成员被拒后不应写入 guild_invitation");

      GuildDao.Change managerInvite = dao.invite(MANAGER_ID, GUILD_ID, "ManagerOne", "TargetA");
      require(managerInvite.result() == 0 && managerInvite.changed() && managerInvite.target() == TARGET_A_ID,
          "默认权限下副会长邀请应成功, actual=" + managerInvite);

      GuildDao.Change acceptOk = dao.acceptInvite(
          TARGET_A_ID, GUILD_ID, GUILD_OID, "ManagerOne", MANAGER_ID, "TargetA", true);
      require(acceptOk.result() == 0 && acceptOk.changed(),
          "默认权限下接受副会长邀请应成功, actual=" + acceptOk);
      require(isGuildMember(db, GUILD_OID, TARGET_A_ID), "接受邀请后 TargetA 应成为公会成员");
    }
  }

  private static void verifyDynamicNormalGrantAndRevoke(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true);
      GuildDao dao = new GuildDao(db);

      GuildDao.Change beforeGrant = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", "TargetA");
      require(beforeGrant.result() == 5 && !beforeGrant.changed(),
          "未配置 RECRUIT 行时普通成员邀请应返回码 5, actual=" + beforeGrant);

      int grantNormalMask =
          GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_MANAGER | GuildDao.AUTH_MASK_NORMAL;
      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, grantNormalMask);

      GuildDao.Change inviteA = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", "TargetA");
      require(inviteA.result() == 0 && inviteA.changed() && inviteA.target() == TARGET_A_ID,
          "授予 RECRUIT 后普通成员发起邀请应成功(码 0), actual=" + inviteA);
      GuildDao.Change acceptA = dao.acceptInvite(
          TARGET_A_ID, GUILD_ID, GUILD_OID, "NormalOne", NORMAL_ID, "TargetA", true);
      require(acceptA.result() == 0 && acceptA.changed(),
          "授予 RECRUIT 后接受普通成员邀请应成功(码 0), actual=" + acceptA);
      require(isGuildMember(db, GUILD_OID, TARGET_A_ID), "TargetA 应顺利入会");

      GuildDao.Change inviteB = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", "TargetB");
      require(inviteB.result() == 0 && inviteB.changed(),
          "授予 RECRUIT 后普通成员再次邀请 TargetB 应成功, actual=" + inviteB);
      require(countInvitations(db, GUILD_OID, TARGET_B_ID) == 1, "TargetB 邀请行应存在");

      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_MASTER);

      GuildDao.Change acceptAfterRevoke = dao.acceptInvite(
          TARGET_B_ID, GUILD_ID, GUILD_OID, "NormalOne", NORMAL_ID, "TargetB", true);
      require(acceptAfterRevoke.result() == 5 && !acceptAfterRevoke.changed(),
          "撤销 RECRUIT 后接受既有邀请应返回码 5, actual=" + acceptAfterRevoke);
      require(countInvitations(db, GUILD_OID, TARGET_B_ID) == 0,
          "撤销 RECRUIT 后接受失败时应在同一事务内原子删除失效邀请行");
      require(!isGuildMember(db, GUILD_OID, TARGET_B_ID), "TargetB 不应入会");

      GuildDao.Change inviteAfterRevoke = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", "TargetC");
      require(inviteAfterRevoke.result() == 5 && !inviteAfterRevoke.changed(),
          "撤销 RECRUIT 后普通成员再次邀请应立即返回码 5, actual=" + inviteAfterRevoke);
    }
  }

  private static void verifyManagerRevokeAndErrorCodes(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true);
      GuildDao dao = new GuildDao(db);

      GuildDao.Change managerInvite = dao.invite(MANAGER_ID, GUILD_ID, "ManagerOne", "TargetA");
      require(managerInvite.result() == 0 && managerInvite.changed(),
          "撤权前副会长邀请应成功, actual=" + managerInvite);

      upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT, GuildDao.AUTH_MASK_MASTER);

      GuildDao.Change managerDenied = dao.invite(MANAGER_ID, GUILD_ID, "ManagerOne", "TargetB");
      require(managerDenied.result() == 5 && !managerDenied.changed(),
          "撤销副会长 RECRUIT 后邀请应返回码 5, actual=" + managerDenied);

      GuildDao.Change acceptDenied = dao.acceptInvite(
          TARGET_A_ID, GUILD_ID, GUILD_OID, "ManagerOne", MANAGER_ID, "TargetA", true);
      require(acceptDenied.result() == 5 && !acceptDenied.changed(),
          "撤销副会长 RECRUIT 后接受旧邀请应返回码 5, actual=" + acceptDenied);
      require(countInvitations(db, GUILD_OID, TARGET_A_ID) == 0,
          "撤销副会长 RECRUIT 后旧邀请行应被原子删除");

      GuildDao.Change missingTarget = dao.invite(MASTER_ID, GUILD_ID, "MasterOne", "NoSuchPlayer");
      require(missingTarget.result() == 6 && !missingTarget.changed(),
          "不存在的目标应保留错误码 6, actual=" + missingTarget);

      GuildDao.Change alreadyInGuild = dao.invite(MASTER_ID, GUILD_ID, "MasterOne", "NormalOne");
      require(alreadyInGuild.result() == 11 && !alreadyInGuild.changed(),
          "已在公会的成员应保留错误码 11, actual=" + alreadyInGuild);

      GuildDao.Change wrongGuild = dao.invite(MASTER_ID, "OtherGuild", "MasterOne", "TargetB");
      require(wrongGuild.result() == 3 && !wrongGuild.changed(),
          "非本会名义发起邀请应保留错误码 3, actual=" + wrongGuild);
    }
  }

  private static void verifyConcurrentRevokeAndAcceptAtomicity(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true);
      GuildDao dao = new GuildDao(db);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        for (int round = 0; round < 12; round++) {
          long targetId = 200L + round;
          String targetName = "RaceTarget" + round;
          exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
              + " VALUES(" + targetId + ",1," + (10 + round) + ",'" + targetName + "',1,50,NULL)");
          upsertAuthority(db, GUILD_OID, GuildDao.AUTH_KEY_RECRUIT,
              GuildDao.AUTH_MASK_MASTER | GuildDao.AUTH_MASK_NORMAL);
          GuildDao.Change inv = dao.invite(NORMAL_ID, GUILD_ID, "NormalOne", targetName);
          require(inv.result() == 0 && inv.changed(), "并发轮次准备邀请失败: " + inv);

          runConcurrentRound(db, dao, pool, targetId, targetName);
        }
      } finally {
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  private static void runConcurrentRound(
      Database db, GuildDao dao, ExecutorService pool, long targetId, String targetName)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    Future<?> revokeTask = pool.submit(() -> {
      ready.countDown();
      awaitLatch(go);
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask) VALUES(?,?,?) "
                + "ON CONFLICT(guild_id,authority_key) DO UPDATE SET granted_mask=excluded.granted_mask")) {
          ps.setLong(1, GUILD_OID);
          ps.setString(2, GuildDao.AUTH_KEY_RECRUIT);
          ps.setInt(3, GuildDao.AUTH_MASK_MASTER);
          ps.executeUpdate();
        }
        tx.commit();
      } catch (Exception failure) {
        throw new IllegalStateException(failure);
      }
    });
    Future<GuildDao.Change> acceptTask = pool.submit(() -> {
      ready.countDown();
      awaitLatch(go);
      return dao.acceptInvite(
          targetId, GUILD_ID, GUILD_OID, "NormalOne", NORMAL_ID, targetName, true);
    });
    require(ready.await(5, TimeUnit.SECONDS), "并发线程未就绪");
    go.countDown();
    revokeTask.get(5, TimeUnit.SECONDS);
    GuildDao.Change res = acceptTask.get(5, TimeUnit.SECONDS);

    require(res.result() == 0 || res.result() == 5,
        "并发撤权与接受结果只能为 0 或 5, actual=" + res);
    if (res.result() == 0) {
      require(isGuildMember(db, GUILD_OID, targetId), "返回码 0 时目标必须已入会");
    } else {
      require(!isGuildMember(db, GUILD_OID, targetId), "返回码 5 时目标不得入会");
      require(countInvitations(db, GUILD_OID, targetId) == 0, "返回码 5 时失效邀请行必须被删除");
    }
  }

  private static void seedBaseSchema(Database db, boolean withAuthorityTable) throws Exception {
    db.applySchema();
    for (String sql : List.of(
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT UNIQUE NOT NULL,"
            + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER NOT NULL DEFAULT 0,"
            + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL DEFAULT 20,"
            + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
            + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
            + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
            + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
            + "coin INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "inviter_id INTEGER NOT NULL,created_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "INSERT OR REPLACE INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'l132-invite-auth','x')")) {
      exec(db, sql);
    }
    if (withAuthorityTable) {
      exec(db, "CREATE TABLE IF NOT EXISTS guild_management_authority("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, granted_mask INTEGER NOT NULL,"
          + " PRIMARY KEY(guild_id, authority_key))");
    }
    seedCharactersAndGuild(db);
  }

  private static void seedCharactersAndGuild(Database db) throws Exception {
    for (String sql : List.of(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(101,1,1,'MasterOne',1,60,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(102,1,2,'ManagerOne',1,60,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(103,1,3,'NormalOne',1,60,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(104,1,4,'TargetA',1,50,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(105,1,5,'TargetB',1,50,NULL)",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
            + " VALUES(106,1,6,'TargetC',1,50,NULL)",
        "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden)"
            + " VALUES(10,'AlphaGuild',101,3,20,0,0)",
        "INSERT INTO guild_member(character_id,guild_id,grade) VALUES(101,10,'MASTER')",
        "INSERT INTO guild_member(character_id,guild_id,grade) VALUES(102,10,'MANAGER')",
        "INSERT INTO guild_member(character_id,guild_id,grade) VALUES(103,10,'NORMAL')")) {
      exec(db, sql);
    }
  }

  private static void upsertAuthority(Database db, long guildId, String key, int mask)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask) VALUES(?,?,?) "
                + "ON CONFLICT(guild_id,authority_key) DO UPDATE SET granted_mask=excluded.granted_mask")) {
      ps.setLong(1, guildId);
      ps.setString(2, key);
      ps.setInt(3, mask);
      ps.executeUpdate();
    }
  }

  private static int countInvitations(Database db, long guildId, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean isGuildMember(Database db, long guildId, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM guild_member WHERE guild_id=? AND character_id=?")) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
