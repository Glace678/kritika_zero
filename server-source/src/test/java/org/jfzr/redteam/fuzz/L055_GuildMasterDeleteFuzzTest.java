// 【模块职责】实弹验证 L055 公会会长删角前置阻断、多人公会软删会长自愈继任与单人空壳公会原子解散。
// 【上游入口与下游输出】构造隔离临时 SQLite 库，驱动 CharacterDao、GuildDao 与 L055_GuildMasterDeleteGuard 验证全路径。
// 【线程模型与不变量】单线程独立临时库运行，结束时清理临时文件；绝不触碰真实存档或修改存量业务文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L055 守卫或公会自愈规则后必须重跑本套件与 CharacterCreateDeleteFuzzTest。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard.HealAction;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard.HealOutcome;

public final class L055_GuildMasterDeleteFuzzTest {
  private static final String LOGIN = "l055-audit";

  private L055_GuildMasterDeleteFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l055-guild-master-fuzz-");
    boolean ownDir = args.length == 0;
    try {
      runSuite(workDir);
    } finally {
      if (ownDir) {
        deleteTree(workDir);
      }
    }
  }

  public static void runSuite(Path workDir) throws Exception {
    Files.createDirectories(workDir);
    verifyBaselineVulnerabilityContrast(workDir.resolve("case1-baseline.db"));
    verifyPreDeleteBlockingAndBoundaries(workDir.resolve("case2-blocking.db"));
    verifyMultiMemberSoftDeleteHealing(workDir.resolve("case3-multi-heal.db"));
    verifySoloEmptyGuildDissolutionAndNameReuse(workDir.resolve("case4-solo-dissolve.db"));
    verifyLegacySchemaWithoutDeleteAtColumn(workDir.resolve("case5-legacy-schema.db"));
    verifyDeterministicFuzzInvariants(workDir.resolve("case6-fuzz.db"));
    System.out.println(
        "L055_GUILD_MASTER_DELETE_FUZZ_OK: baseline-contrast, pre-delete-block, "
            + "novice-and-member-allow, multi-member-heal, solo-dissolve-name-reuse, "
            + "legacy-schema, seeded-fuzz");
  }

  private static void verifyBaselineVulnerabilityContrast(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      addCharacter(db, 26L, 0, "G6Master");
      addCharacter(db, 27L, 1, "G6Manager");
      insertGuild(db, 2001L, "G6Deadlock", 26L, false);
      insertMember(db, 26L, 2001L, "MASTER", 10L);
      insertMember(db, 27L, 2001L, "MANAGER", 20L);

      CharacterDao charDao = new CharacterDao(db);
      GuildDao guildDao = new GuildDao(db);
      boolean softDeleted = charDao.markDeleted(LOGIN, "G6Master");
      require(softDeleted, "基线对照：存量 CharacterDao.markDeleted 应允许会长软删");

      guildDao.reconcile(27L);
      long masterAfterBaseline = queryGuildMaster(db, 2001L);
      require(
          masterAfterBaseline == 26L,
          "基线对照：未接线前存量 GuildDao 应维持死锁，期望 26 实际 " + masterAfterBaseline);

      try (Connection conn = db.open()) {
        require(
            !L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 2001L, 26L),
            "胶囊判定：软删会长 26 必须被识别为无效会长");
      }
    }
  }

  private static void verifyPreDeleteBlockingAndBoundaries(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection emptyConn = db.open()) {
        require(
            !L055_GuildMasterDeleteGuard.isBlockingGuildMaster(emptyConn, 100L),
            "缺表防御：game_guild 不存在时必须返回 false");
      }
      seedSchema(db);
      addCharacter(db, 101L, 0, "OrdMaster");
      addCharacter(db, 102L, 1, "OrdManager");
      addCharacter(db, 103L, 2, "OrdNormal");
      addCharacter(db, 104L, 3, "GuildlessHero");
      addCharacter(db, 105L, 4, "NoviceFlagMaster");
      addCharacter(db, 106L, 5, "NoviceIdMaster");

      insertGuild(db, 3001L, "IronOrder", 101L, false);
      insertMember(db, 101L, 3001L, "MASTER", 10L);
      insertMember(db, 102L, 3001L, "MANAGER", 20L);
      insertMember(db, 103L, 3001L, "NORMAL", 30L);

      insertGuild(db, 3002L, "NoviceFlagGuild", 105L, true);
      insertMember(db, 105L, 3002L, "NORMAL", 40L);
      insertGuild(db, 3003L, "NOVICE_CFG_ID", 106L, false);
      insertMember(db, 106L, 3003L, "NORMAL", 50L);

      require(!guardedSoftDelete(db, 101L), "普通公会会长软删必须被事务级前置拦截");
      require(queryDeleteAt(db, 101L) == null, "被拦截的会长 delete_at 必须保持为 NULL");
      require(guardedSoftDelete(db, 102L), "普通公会副会长删角必须放行");
      require(guardedSoftDelete(db, 103L), "普通公会普通成员删角必须放行");
      require(guardedSoftDelete(db, 104L), "无公会角色删角必须放行");
      require(guardedSoftDelete(db, 105L), "novice=1 新手公会关联角色不得被误拦截");
      require(guardedSoftDelete(db, 106L), "novice_id 配置新手公会关联角色不得被误拦截");

      addCharacter(db, 107L, 6, "DelegateTarget");
      insertMember(db, 107L, 3001L, "NORMAL", 60L);
      GuildDao.Change delegated =
          new GuildDao(db).delegate(101L, "IronOrder", "OrdMaster", "DelegateTarget");
      require(delegated.result() == 0 && delegated.changed(), "会长转让给存活成员应成功");
      require(guardedSoftDelete(db, 101L), "已完成转让的前会长删角必须放行");
      require(!guardedSoftDelete(db, 107L), "新任普通公会会长删角必须被阻断");
    }
  }

  private static void verifyMultiMemberSoftDeleteHealing(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      addCharacter(db, 201L, 0, "DeadMasterA");
      addCharacter(db, 202L, 1, "EarlyNormalA");
      addCharacter(db, 203L, 2, "LateManagerA");
      addCharacter(db, 204L, 3, "InviteeA");
      insertGuild(db, 4001L, "OrderAlpha", 201L, false);
      insertMember(db, 201L, 4001L, "MASTER", 10L);
      insertMember(db, 202L, 4001L, "NORMAL", 20L);
      insertMember(db, 203L, 4001L, "MANAGER", 90L);
      exec(db, "INSERT INTO guild_invitation VALUES(4001,204,201,100)");
      markSoftDeletedDirect(db, 201L);

      HealOutcome outcomeA = runHealInTx(db, 4001L);
      require(outcomeA.action() == HealAction.PROMOTED_SUCCESSOR, "多人公会应触发顺位继任");
      require(outcomeA.currentMasterId() == 203L, "应优先提拔存活 MANAGER(203) 而非更早入会的 NORMAL");
      require(queryGuildMaster(db, 4001L) == 203L, "game_guild.master_character_id 应更新为 203");
      require("MASTER".equals(queryMemberGrade(db, 4001L, 203L)), "203 职级应晋升为 MASTER");
      require("NORMAL".equals(queryMemberGrade(db, 4001L, 201L)), "旧会长残留行职级应降级为 NORMAL");
      require(countRows(db, "guild_invitation", "guild_id", 4001L) == 0, "旧会长发出的邀请应被吊销");

      addCharacter(db, 211L, 4, "DeadMasterB");
      addCharacter(db, 212L, 5, "DeadManagerB");
      addCharacter(db, 213L, 6, "EarlierNormalB");
      addCharacter(db, 214L, 7, "LaterNormalB");
      insertGuild(db, 4002L, "OrderBeta", 211L, false);
      insertMember(db, 211L, 4002L, "MASTER", 10L);
      insertMember(db, 212L, 4002L, "MANAGER", 15L);
      insertMember(db, 213L, 4002L, "NORMAL", 30L);
      insertMember(db, 214L, 4002L, "NORMAL", 30L);
      markSoftDeletedDirect(db, 211L);
      markSoftDeletedDirect(db, 212L);

      HealOutcome outcomeB = runHealInTx(db, 4002L);
      require(outcomeB.action() == HealAction.PROMOTED_SUCCESSOR, "软删副会长应被跳过并提拔存活成员");
      require(outcomeB.currentMasterId() == 213L, "同 joined_at 应按 character_id ASC 提拔 213");
    }
  }

  private static void verifySoloEmptyGuildDissolutionAndNameReuse(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
      }
      addCharacter(db, 301L, 0, "SoloMaster");
      addCharacter(db, 302L, 1, "NewFounder");
      insertGuild(db, 5001L, "PhoenixName", 301L, false);
      insertMember(db, 301L, 5001L, "MASTER", 10L);
      exec(db, "INSERT INTO guild_application VALUES(5001,302,'join',100)");
      exec(db, "INSERT INTO guild_invitation VALUES(5001,302,301,100)");
      exec(db, "INSERT INTO guild_skill_state VALUES(5001,'ATK_BUFF',1,10,999999,1,100)");
      exec(db, "INSERT INTO guild_rename_cooldown VALUES(5001,100,999999)");
      markSoftDeletedDirect(db, 301L);

      try (Connection conn = db.open()) {
        require(!L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 5001L, 301L), "单人软删会长无效");
        require(!L055_GuildMasterDeleteGuard.hasAnyAliveMember(conn, 5001L), "单人软删空壳公会无存活成员");
      }

      HealOutcome outcome = runHealInTx(db, 5001L);
      require(outcome.action() == HealAction.DISSOLVED_EMPTY_GUILD, "单人空壳公会必须触发原子解散");
      require(outcome.guildDissolved(), "guildDissolved 标记必须为 true");
      require(countRows(db, "game_guild", "id", 5001L) == 0, "game_guild 行必须被清理");
      require(countRows(db, "guild_member", "guild_id", 5001L) == 0, "guild_member 行必须被清理");
      require(countRows(db, "guild_application", "guild_id", 5001L) == 0, "guild_application 必须被清理");
      require(countRows(db, "guild_invitation", "guild_id", 5001L) == 0, "guild_invitation 必须被清理");
      require(countRows(db, "guild_skill_state", "guild_id", 5001L) == 0, "guild_skill_state 必须被清理");
      require(
          countRows(db, "guild_rename_cooldown", "guild_id", 5001L) == 0,
          "guild_rename_cooldown 必须被清理");

      GuildDao.Change recreated = new GuildDao(db).create(302L, "PhoenixName", "Reborn");
      require(
          recreated.result() == 0 && recreated.guild() != null,
          "空壳公会解散后，同名公会 PhoenixName 必须可立即被新玩家重建，实际 result=" + recreated.result());
    }
  }

  private static void verifyLegacySchemaWithoutDeleteAtColumn(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      exec(db, "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT UNIQUE, "
          + "master_character_id INTEGER NOT NULL DEFAULT 0, novice INTEGER NOT NULL DEFAULT 0)");
      exec(db, "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
          + " grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      exec(db, "INSERT INTO game_character VALUES(1, 'LegacyMaster')");
      exec(db, "INSERT INTO game_guild VALUES(10, 'LegacyGuild', 1, 0)");
      exec(db, "INSERT INTO guild_member VALUES(1, 10, 'MASTER', 1)");

      try (Connection conn = db.open()) {
        require(
            L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 10L, 1L),
            "无 delete_at 列的旧测试库必须保持兼容并返回 true");
        require(
            L055_GuildMasterDeleteGuard.hasAnyAliveMember(conn, 10L),
            "无 delete_at 列的旧测试库 hasAnyAliveMember 必须返回 true");
      }
    }
  }

  private static void verifyDeterministicFuzzInvariants(Path dbPath) throws Exception {
    Random rng = new Random(2026055L);
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      long nextCharId = 1000L;
      for (int round = 0; round < 24; round++) {
        long guildId = 8000L + round;
        String guildName = "FuzzGuild" + round;
        int memberCount = 1 + rng.nextInt(4);
        long masterId = nextCharId++;
        addCharacter(db, masterId, (int) masterId, "FuzzM" + masterId);
        insertGuild(db, guildId, guildName, masterId, false);
        insertMember(db, masterId, guildId, "MASTER", 10L);

        int aliveOthers = 0;
        for (int i = 1; i < memberCount; i++) {
          long cid = nextCharId++;
          addCharacter(db, cid, (int) cid, "FuzzC" + cid);
          String grade = rng.nextBoolean() ? "MANAGER" : "NORMAL";
          insertMember(db, cid, guildId, grade, 20L + i * 5L);
          if (rng.nextInt(3) == 0) {
            markSoftDeletedDirect(db, cid);
          } else {
            aliveOthers++;
          }
        }
        require(!guardedSoftDelete(db, masterId), "模糊测试第 " + round + " 轮：会长前置拦截失效");
        markSoftDeletedDirect(db, masterId);
        HealOutcome outcome = runHealInTx(db, guildId);
        if (aliveOthers == 0) {
          require(
              outcome.action() == HealAction.DISSOLVED_EMPTY_GUILD
                  && countRows(db, "game_guild", "id", guildId) == 0,
              "模糊测试第 " + round + " 轮：无存活成员必须解散");
        } else {
          require(
              outcome.action() == HealAction.PROMOTED_SUCCESSOR,
              "模糊测试第 " + round + " 轮：存在存活成员必须提拔继任者");
          try (Connection conn = db.open()) {
            require(
                L055_GuildMasterDeleteGuard.hasValidAliveMaster(
                    conn, guildId, outcome.currentMasterId()),
                "模糊测试第 " + round + " 轮：新任会长必须处于存活有效状态");
          }
        }
      }
    }
  }

  private static boolean guardedSoftDelete(Database db, long characterId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (L055_GuildMasterDeleteGuard.isBlockingGuildMaster(conn, characterId)) {
        tx.rollback();
        return false;
      }
      String now = LocalDateTime.now().toString();
      String deadline = LocalDateTime.now().plusHours(CharacterDao.DELETE_GRACE_HOURS).toString();
      try (PreparedStatement up =
          conn.prepareStatement(
              "UPDATE game_character SET delete_at = ?, updated_at = ? "
                  + "WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '')")) {
        up.setString(1, deadline);
        up.setString(2, now);
        up.setLong(3, characterId);
        boolean updated = up.executeUpdate() > 0;
        tx.commit();
        return updated;
      }
    }
  }

  private static HealOutcome runHealInTx(Database db, long guildId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      HealOutcome outcome = L055_GuildMasterDeleteGuard.healSoftDeletedMasterInTx(conn, guildId);
      tx.commit();
      return outcome;
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "guild_id TEXT UNIQUE NOT NULL,promotion TEXT NOT NULL DEFAULT '',"
                + "master_character_id INTEGER NOT NULL DEFAULT 0,level INTEGER NOT NULL DEFAULT 1,"
                + "capacity INTEGER NOT NULL DEFAULT 20,novice INTEGER NOT NULL DEFAULT 0,"
                + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
                + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
                + "notice_time INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
                + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,title TEXT NOT NULL DEFAULT '',"
                + "memo TEXT NOT NULL DEFAULT '',joined_at INTEGER NOT NULL DEFAULT 0,"
                + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,"
                + "character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',"
                + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))",
            "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,"
                + "character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,"
                + "created_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(guild_id,character_id))",
            "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
                + "state TEXT,updated_at INTEGER)",
            "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
            "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'" + LOGIN + "','x')",
            "INSERT OR REPLACE INTO guild_rule(key,value,source) VALUES"
                + "('novice_id','NOVICE_CFG_ID','test'),"
                + "('novice_leave_level','20','test'),"
                + "('novice_join_level','1','test'),"
                + "('novice_master','NoviceNPC','test'),"
                + "('novice_name','NoviceDisplay','test'),"
                + "('DefaultMaxGuildMember','20','test'),"
                + "('GuildCreatableLevel','15','test'),"
                + "('CostToCreateGuild','0','test'),"
                + "('MaxGuildIdLength','24','test'),"
                + "('MaxPromotion','64','test')")) {
      exec(db, sql);
    }
  }

  private static void addCharacter(Database db, long id, int slot, String name) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
                    + " VALUES(?,1,?,?,1,60,0,5000)")) {
      ins.setLong(1, id);
      ins.setInt(2, slot);
      ins.setString(3, name);
      ins.executeUpdate();
    }
  }

  private static void insertGuild(
      Database db, long id, String guildKey, long masterId, boolean novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO game_guild(id,guild_id,master_character_id,novice) VALUES(?,?,?,?)")) {
      ins.setLong(1, id);
      ins.setString(2, guildKey);
      ins.setLong(3, masterId);
      ins.setInt(4, novice ? 1 : 0);
      ins.executeUpdate();
    }
  }

  private static void insertMember(
      Database db, long charId, long guildId, String grade, long joinedAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      ins.setLong(1, charId);
      ins.setLong(2, guildId);
      ins.setString(3, grade);
      ins.setLong(4, joinedAt);
      ins.executeUpdate();
    }
  }

  private static void markSoftDeletedDirect(Database db, long charId) throws Exception {
    String deadline = LocalDateTime.now().plusHours(CharacterDao.DELETE_GRACE_HOURS).toString();
    try (Connection conn = db.open();
        PreparedStatement up =
            conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      up.setString(1, deadline);
      up.setLong(2, charId);
      up.executeUpdate();
    }
  }

  private static long queryGuildMaster(Database db, long guildId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement q =
            conn.prepareStatement("SELECT master_character_id FROM game_guild WHERE id = ?")) {
      q.setLong(1, guildId);
      try (ResultSet rs = q.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryMemberGrade(Database db, long guildId, long charId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement q =
            conn.prepareStatement(
                "SELECT grade FROM guild_member WHERE guild_id = ? AND character_id = ?")) {
      q.setLong(1, guildId);
      q.setLong(2, charId);
      try (ResultSet rs = q.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static String queryDeleteAt(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement q =
            conn.prepareStatement("SELECT delete_at FROM game_character WHERE id = ?")) {
      q.setLong(1, charId);
      try (ResultSet rs = q.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int countRows(Database db, String table, String column, long id)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement q =
            conn.prepareStatement("SELECT count(*) FROM " + table + " WHERE " + column + " = ?")) {
      q.setLong(1, id);
      try (ResultSet rs = q.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
