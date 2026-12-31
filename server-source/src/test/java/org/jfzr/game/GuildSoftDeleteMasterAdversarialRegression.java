// 【模块职责】对抗回归会长软删除后的自愈继任、单一会长原子降级、旧会长宽限期恢复与零存活空壳解散复用。
// 【上游入口与下游输出】构造隔离 SQLite 库，直接驱动 CharacterDao 与 GuildDao 验证数据库落盘状态与权限收敛。
// 【线程模型与不变量】单线程临时库运行，不触碰真实存档；校验单一 MASTER 行、邀请撤销与普通成员宽限期契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GuildDao 存活谓词、自愈顺序或继任降级逻辑后必须复跑本回归。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;

public final class GuildSoftDeleteMasterAdversarialRegression {
  private GuildSoftDeleteMasterAdversarialRegression() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql, long... params) throws Exception {
    try (Connection conn = db.open(); PreparedStatement q = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        q.setLong(i + 1, params[i]);
      }
      try (ResultSet rows = q.executeQuery()) {
        require(rows.next(), "missing int result for " + sql);
        return rows.getInt(1);
      }
    }
  }

  private static String queryString(Database db, String sql, long... params) throws Exception {
    try (Connection conn = db.open(); PreparedStatement q = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        q.setLong(i + 1, params[i]);
      }
      try (ResultSet rows = q.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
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
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT,updated_at INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "INSERT OR REPLACE INTO ClassInfo VALUES(1,1,'WARRIOR','')",
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'softdel-test','x')",
        "INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
            + "('novice_leave_level','20','test'),"
            + "('novice_join_level','1','test'),"
            + "('novice_master','NoviceMasterNPC','test'),"
            + "('novice_name','NoviceGuildDisplay','test'),"
            + "('MaxApplicantCount','5','test'),"
            + "('DefaultMaxGuildMember','20','test'),"
            + "('GuildCreatableLevel','15','test'),"
            + "('CostToCreateGuild','100','test'),"
            + "('MaxGuildIdLength','24','test'),"
            + "('MaxNoticeTitle','32','test'),"
            + "('MaxNoticeContent','256','test'),"
            + "('MaxPromotion','64','test')")) {
      exec(db, sql);
    }
  }

  private static void addChar(Database db, long id, int slot, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ins = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                + " VALUES(?,1,?,?,1,99,0,5000)")) {
      ins.setLong(1, id);
      ins.setInt(2, slot);
      ins.setString(3, name);
      ins.executeUpdate();
    }
  }

  // Case 1: Soft-deleted master -> edit triggers succession, atomic demotion, invite revocation & restore as NORMAL
  private static void verifySoftDeletedMasterEditSuccessionAndRestore(
      Database db, CharacterDao chars, GuildDao dao) throws Exception {
    addChar(db, 10, 1, "SoftMaster");
    addChar(db, 11, 2, "EarlyNormal");
    addChar(db, 12, 3, "LateManager");
    addChar(db, 13, 4, "PendingInvitee");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(101,'AliveMasterGuild',10,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(10,101,'MASTER',1),(11,101,'NORMAL',5),(12,101,'MANAGER',20)");
    exec(db, "INSERT INTO guild_invitation VALUES(101,13,10,100)");

    require(chars.markDeleted("softdel-test", "SoftMaster"), "Case 1: markDeleted master succeeds");

    // Manager performs a master-only grade edit; must heal master to manager (12) and succeed
    GuildDao.Change editGrade = dao.edit(12, "AliveMasterGuild", "EarlyNormal", "grade", "MANAGER", "Officer");
    require(editGrade.result() == 0 && editGrade.changed(),
        "Case 1: manager master-only grade edit must heal master and succeed, got result=" + editGrade.result());
    require(editGrade.guild() != null && editGrade.guild().master() == 12L,
        "Case 1: game_guild.master_character_id must switch to manager 12");

    int masterCount = queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=? AND grade='MASTER'", 101L);
    require(masterCount == 1, "Case 1: strictly 1 MASTER row must exist, got " + masterCount);
    String oldMasterGrade = queryString(db, "SELECT grade FROM guild_member WHERE guild_id=? AND character_id=?", 101L, 10L);
    require("NORMAL".equals(oldMasterGrade),
        "Case 1: soft-deleted old master must be atomically demoted to NORMAL, got " + oldMasterGrade);
    int pendingInvites = queryInt(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND inviter_id=?", 101L, 10L);
    require(pendingInvites == 0, "Case 1: old master pending invitations must be revoked");

    // Old master restores within 72h grace period -> reappears as NORMAL, still strictly 1 MASTER
    require(chars.restore("softdel-test", "SoftMaster"), "Case 1: restore old master succeeds");
    List<GuildDao.Member> roster = dao.members(101L);
    GuildDao.Member restored = roster.stream().filter(m -> m.character() == 10L).findFirst().orElse(null);
    require(restored != null && "NORMAL".equals(restored.grade()),
        "Case 1: restored old master must appear in roster as NORMAL");
    long visibleMasters = roster.stream().filter(m -> "MASTER".equals(m.grade())).count();
    require(visibleMasters == 1L, "Case 1: visible roster must have strictly 1 MASTER after restore");
    int masterCountAfterRestore = queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=? AND grade='MASTER'", 101L);
    require(masterCountAfterRestore == 1, "Case 1: DB must still have strictly 1 MASTER after restore");

    // New master (12) can dissolve the guild (master-only operation)
    GuildDao.Dissolution brk = dao.breakup(12L, "AliveMasterGuild");
    require(brk.result() == 0 && brk.changed(), "Case 1: promoted successor must be able to breakup guild");
    System.out.println("PASS Case 1: soft-deleted master edit succession, atomic demotion, invite revoke & NORMAL restore");
  }

  // Case 2: Reconcile triggers succession when master is soft-deleted, prioritizing MANAGER over earlier NORMAL
  private static void verifySoftDeletedMasterReconcileSuccession(
      Database db, CharacterDao chars, GuildDao dao) throws Exception {
    addChar(db, 20, 10, "RecMaster");
    addChar(db, 21, 11, "RecNormalLow");
    addChar(db, 22, 12, "RecNormalHigh");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(201,'ReconcileGuild',20,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(20,201,'MASTER',1),(22,201,'NORMAL',10),(21,201,'NORMAL',10)");

    require(chars.markDeleted("softdel-test", "RecMaster"), "Case 2: markDeleted master succeeds");
    GuildDao.Transition tr = dao.reconcile(22L);
    require(tr.changed() && tr.after() != null && tr.after().master() == 21L,
        "Case 2: reconcile must promote earliest joined_at then lowest character_id (21)");
    int masterCount = queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=? AND grade='MASTER'", 201L);
    require(masterCount == 1, "Case 2: strictly 1 MASTER row must exist");
    String oldGrade = queryString(db, "SELECT grade FROM guild_member WHERE guild_id=? AND character_id=?", 201L, 20L);
    require("NORMAL".equals(oldGrade), "Case 2: old master must be demoted to NORMAL");
    System.out.println("PASS Case 2: soft-deleted master reconcile succession & tie-break ordering");
  }

  // Case 3: Solo guild & all-soft-deleted multi-member guild dissolve automatically and release guild name
  private static void verifyZeroAliveMembersDissolveAndNameReuse(
      Database db, CharacterDao chars, GuildDao dao) throws Exception {
    // 3a: Solo master soft-deleted -> another player reuses guild name
    addChar(db, 30, 20, "SoloMaster");
    addChar(db, 31, 21, "NewFounderA");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(301,'ZombieSolo',30,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(30,301,'MASTER',1)");
    exec(db, "INSERT INTO guild_invitation VALUES(301,31,30,100)");

    require(chars.markDeleted("softdel-test", "SoloMaster"), "Case 3a: markDeleted solo master succeeds");
    GuildDao.Change createdA = dao.create(31L, "ZombieSolo", "RebornA");
    require(createdA.result() == 0 && createdA.changed() && createdA.guild() != null,
        "Case 3a: create must dissolve zero-alive solo guild and reuse name, got result=" + createdA.result());
    require(createdA.guild().master() == 31L && createdA.guild().oid() != 301L,
        "Case 3a: recreated guild must have new oid and new master 31");
    require(queryInt(db, "SELECT count(*) FROM game_guild WHERE id=?", 301L) == 0,
        "Case 3a: old solo game_guild row must be removed");
    require(queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=?", 301L) == 0,
        "Case 3a: old solo guild_member rows must be removed");
    require(queryInt(db, "SELECT count(*) FROM guild_invitation WHERE guild_id=?", 301L) == 0,
        "Case 3a: old solo guild_invitation rows must be removed");

    // 3b: Multi-member guild where ALL members are soft-deleted -> dissolves and releases name
    addChar(db, 32, 22, "AllDeadMaster");
    addChar(db, 33, 23, "AllDeadMember");
    addChar(db, 34, 24, "NewFounderB");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(350,'ZombieDuo',32,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(32,350,'MASTER',1),(33,350,'NORMAL',2)");
    require(chars.markDeleted("softdel-test", "AllDeadMaster"), "Case 3b: markDeleted master succeeds");
    require(chars.markDeleted("softdel-test", "AllDeadMember"), "Case 3b: markDeleted member succeeds");

    GuildDao.Change createdB = dao.create(34L, "ZombieDuo", "RebornB");
    require(createdB.result() == 0 && createdB.changed() && createdB.guild() != null,
        "Case 3b: create must dissolve all-soft-deleted guild and reuse name, got result=" + createdB.result());
    require(queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=?", 350L) == 0,
        "Case 3b: old duo guild_member rows must be removed");
    System.out.println("PASS Case 3: zero-alive-member guild dissolution & guild name reuse");
  }

  // Case 4: Corrupted non-MASTER master_character_id triggers self-heal and converges to single MASTER
  private static void verifyNonMasterGradeSelfHeal(Database db, GuildDao dao) throws Exception {
    addChar(db, 40, 30, "CorruptMaster");
    addChar(db, 41, 31, "RealManager");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(401,'CorruptGuild',40,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(40,401,'NORMAL',10),(41,401,'MANAGER',20)");

    GuildDao.Transition tr = dao.reconcile(41L);
    require(tr.changed() && tr.after() != null && tr.after().master() == 41L,
        "Case 4: hasValidMaster must reject non-MASTER grade and promote MANAGER 41");
    int masterCount = queryInt(db, "SELECT count(*) FROM guild_member WHERE guild_id=? AND grade='MASTER'", 401L);
    require(masterCount == 1, "Case 4: strictly 1 MASTER row must exist after self-heal");
    System.out.println("PASS Case 4: non-MASTER master_character_id self-heal");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-soft-delete-master-adv-");
    try (Database db = new Database(dir.resolve("softdel.db").toString())) {
      seedSchema(db);
      CharacterDao chars = new CharacterDao(db);
      GuildDao dao = new GuildDao(db);
      verifySoftDeletedMasterEditSuccessionAndRestore(db, chars, dao);
      verifySoftDeletedMasterReconcileSuccession(db, chars, dao);
      verifyZeroAliveMembersDissolveAndNameReuse(db, chars, dao);
      verifyNonMasterGradeSelfHeal(db, dao);
    }
    System.out.println("PASS GuildSoftDeleteMasterAdversarialRegression: all cases verified");
  }
}
