// 【模块职责】在 R4（c76e293b7）更新后的 GuildDao（含 ACTIVE_DATABASE 缓存）与 CharacterDao 基线上，验收 L055_GuildMasterDeleteGuard 的阻断与自愈兼容性。
// 【上游入口与下游输出】构造隔离临时 SQLite 库，覆盖软删会长阻断、副会长继任、空公会解散及多库缓存隔离，输出确定性验收结果。
// 【线程模型与不变量】单线程隔离临时库执行，结束时清理临时目录；不修改任何存量业务文件或真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GuildDao 缓存或 L055 守卫逻辑后，须运行本测试与 L055_GuildMasterDeleteFuzzTest 均返回退出码 0。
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
import org.jfzr.economy.EscrowGuard;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard.HealAction;
import org.jfzr.redteam.guards.L055_GuildMasterDeleteGuard.HealOutcome;

public final class L055_GuildMasterWiringFuzzTest {
  private static final String LOGIN = "l055-wiring-audit";

  private L055_GuildMasterWiringFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l055-guild-wiring-fuzz-");
    boolean ownDir = args.length == 0;
    try {
      runAll(workDir);
    } finally {
      if (ownDir) {
        deleteTree(workDir);
      }
    }
  }

  public static void runAll(Path workDir) throws Exception {
    Files.createDirectories(workDir);
    verifyR4BaselineDeadlockAndCacheCompat(workDir.resolve("case1-r4-baseline.db"));
    verifySoftDeleteMasterBlockingWiring(workDir.resolve("case2-wiring-block.db"));
    verifyViceMasterSuccessionWithR4GuildDao(workDir.resolve("case3-vice-succession.db"));
    verifyEmptyGuildDissolutionWithR4GuildDao(workDir.resolve("case4-empty-dissolve.db"));
    verifyMultiDbActiveDatabaseIsolation(
        workDir.resolve("case5-full.db"), workDir.resolve("case5-legacy.db"));
    verifySeededWiringFuzz(workDir.resolve("case6-seeded-fuzz.db"));
    System.out.println(
        "L055_GUILD_MASTER_WIRING_FUZZ_OK: r4-baseline-deadlock, char-dao-L375-L413-wiring, "
            + "vice-master-succession, empty-guild-dissolve, active-db-cache-isolation, "
            + "seeded-fuzz");
  }

  private static void verifyR4BaselineDeadlockAndCacheCompat(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      addCharacter(db, 11L, 0, "R4MasterA");
      addCharacter(db, 12L, 1, "R4ViceA");
      insertGuild(db, 6001L, "R4DeadlockA", 11L, false);
      insertMember(db, 11L, 6001L, "MASTER", 10L);
      insertMember(db, 12L, 6001L, "MANAGER", 20L);

      CharacterDao charDao = new CharacterDao(db);
      GuildDao guildDao = new GuildDao(db);
      require(charDao.markDeletedById(11L), "R4 基线：L375 未接线前 markDeletedById 仍放行会长软删");

      guildDao.reconcile(12L);
      guildDao.reconcile(12L);
      require(
          queryGuildMaster(db, 6001L) == 11L,
          "R4 基线：GuildDao.java:L116 缺失 alivePredicate 时 reconcile 应保持死锁于 11");
      List<GuildDao.Guild> searched = guildDao.search("R4DeadlockA", 0, 0, 0, 0);
      require(searched.size() == 1, "R4 GuildDao.search 在 ACTIVE_DATABASE 缓存下应返回 1 条公会");

      addCharacter(db, 13L, 2, "R4MasterB");
      insertGuild(db, 6002L, "R4DeadlockB", 13L, false);
      insertMember(db, 13L, 6002L, "MASTER", 10L);
      require(charDao.markDeleted(LOGIN, "R4MasterB"), "R4 基线：L413 未接线前 markDeleted 仍放行会长软删");

      try (Connection conn = db.open()) {
        require(
            !L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 6001L, 11L),
            "胶囊判定：软删会长 11 必须返回 false");
        require(
            !L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 6002L, 13L),
            "胶囊判定：单人软删会长 13 必须返回 false");
      }
    }
  }

  private static void verifySoftDeleteMasterBlockingWiring(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      addCharacter(db, 101L, 0, "WireMaster");
      addCharacter(db, 102L, 1, "WireVice");
      addCharacter(db, 103L, 2, "WireNormal");
      addCharacter(db, 104L, 3, "WireFree");
      addCharacter(db, 105L, 4, "NoviceFlagM");
      addCharacter(db, 106L, 5, "NoviceCfgM");
      addCharacter(db, 107L, 6, "BreakupMaster");

      insertGuild(db, 7001L, "WireOrder", 101L, false);
      insertMember(db, 101L, 7001L, "MASTER", 10L);
      insertMember(db, 102L, 7001L, "MANAGER", 20L);
      insertMember(db, 103L, 7001L, "NORMAL", 30L);
      insertGuild(db, 7002L, "NoviceFlag", 105L, true);
      insertMember(db, 105L, 7002L, "MASTER", 10L);
      insertGuild(db, 7003L, "NOVICE_CFG_ID", 106L, false);
      insertMember(db, 106L, 7003L, "MASTER", 10L);
      insertGuild(db, 7004L, "TempBreakup", 107L, false);
      insertMember(db, 107L, 7004L, "MASTER", 10L);

      require(!wiredMarkDeletedById(db, 101L), "L375 接线模拟：普通公会会长按 ID 软删必须被拦截");
      require(!wiredMarkDeletedByName(db, "WireMaster"), "L413 接线模拟：普通公会会长按名软删必须被拦截");
      require(queryDeleteAt(db, 101L) == null, "被拦截会长 delete_at 必须保持 NULL");

      require(wiredMarkDeletedById(db, 103L), "普通成员按 ID 软删必须放行");
      require(wiredMarkDeletedByName(db, "WireFree"), "无公会角色按名软删必须放行");
      require(wiredMarkDeletedById(db, 105L), "novice=1 新手公会会长不得被误拦截");
      require(wiredMarkDeletedByName(db, "NoviceCfgM"), "novice_id 配置新手公会不得被误拦截");

      GuildDao guildDao = new GuildDao(db);
      GuildDao.Change delegated = guildDao.delegate(101L, "WireOrder", "WireMaster", "WireVice");
      require(delegated.result() == 0 && delegated.changed(), "会长转让给副会长应成功");
      require(wiredMarkDeletedById(db, 101L), "转让后的前会长软删必须放行");
      require(!wiredMarkDeletedByName(db, "WireVice"), "接任会长后的新会长软删必须被拦截");

      GuildDao.Dissolution broken = guildDao.breakup(107L, "TempBreakup");
      require(broken.result() == 0 && broken.changed(), "会长解散公会应成功");
      require(wiredMarkDeletedById(db, 107L), "解散公会后的前会长软删必须放行");
    }
  }

  private static void verifyViceMasterSuccessionWithR4GuildDao(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      addCharacter(db, 201L, 0, "DeadMaster");
      addCharacter(db, 202L, 1, "DeadVice");
      addCharacter(db, 203L, 2, "EarlyNormal");
      addCharacter(db, 204L, 3, "AliveVice");
      addCharacter(db, 205L, 4, "PendingInvitee");

      insertGuild(db, 7101L, "SuccessionClan", 201L, false);
      insertMember(db, 201L, 7101L, "MASTER", 10L);
      insertMember(db, 202L, 7101L, "MANAGER", 15L);
      insertMember(db, 203L, 7101L, "NORMAL", 20L);
      insertMember(db, 204L, 7101L, "MANAGER", 50L);
      exec(db, "INSERT INTO guild_invitation VALUES(7101,205,201,100)");

      markSoftDeletedDirect(db, 201L);
      markSoftDeletedDirect(db, 202L);

      HealOutcome outcome = runHealInTx(db, 7101L);
      require(outcome.action() == HealAction.PROMOTED_SUCCESSOR, "应触发继任副会长自愈");
      require(outcome.currentMasterId() == 204L, "应跳过软删副会长 202 与普通成员 203，提拔存活副会长 204");
      require("MASTER".equals(queryMemberGrade(db, 7101L, 204L)), "204 职级必须为 MASTER");
      require("NORMAL".equals(queryMemberGrade(db, 7101L, 201L)), "旧会长 201 残留行必须降级为 NORMAL");
      require(countRows(db, "guild_invitation", "guild_id", 7101L) == 0, "旧会长邀请必须被吊销");

      GuildDao guildDao = new GuildDao(db);
      GuildDao.Guild current = guildDao.current(204L);
      require(current != null && current.master() == 204L, "R4 GuildDao.current 应看到新会长 204");
      guildDao.reconcile(204L);
      require(queryGuildMaster(db, 7101L) == 204L, "R4 GuildDao.reconcile 幂等且不覆盖新会长");
      require(guildDao.search("SuccessionClan", 0, 0, 0, 0).size() == 1, "R4 GuildDao.search 零回归");
      require(!wiredMarkDeletedById(db, 204L), "继任后的新会长 204 软删必须被阻断");
    }
  }

  private static void verifyEmptyGuildDissolutionWithR4GuildDao(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
      }
      addCharacter(db, 301L, 0, "SoloDeadMaster");
      addCharacter(db, 302L, 1, "SoloDeadMember");
      addCharacter(db, 303L, 2, "RebornFounder");

      insertGuild(db, 7201L, "HollowShell", 301L, false);
      insertMember(db, 301L, 7201L, "MASTER", 10L);
      insertMember(db, 302L, 7201L, "NORMAL", 20L);
      exec(db, "INSERT INTO guild_application VALUES(7201,303,'apply',100)");
      exec(db, "INSERT INTO guild_invitation VALUES(7201,303,301,100)");
      exec(db, "INSERT INTO guild_skill_state VALUES(7201,'BUFF_HP',1,5,999999,1,100)");
      exec(db, "INSERT INTO guild_rename_cooldown VALUES(7201,100,999999)");

      markSoftDeletedDirect(db, 301L);
      markSoftDeletedDirect(db, 302L);

      try (Connection conn = db.open()) {
        require(!L055_GuildMasterDeleteGuard.hasValidAliveMaster(conn, 7201L, 301L), "全员软删时会长无效");
        require(!L055_GuildMasterDeleteGuard.hasAnyAliveMember(conn, 7201L), "全员软删时无存活成员");
      }

      HealOutcome outcome = runHealInTx(db, 7201L);
      require(outcome.action() == HealAction.DISSOLVED_EMPTY_GUILD, "全员软删空公会必须触发解散");
      require(outcome.guildDissolved(), "guildDissolved 必须为 true");
      require(countRows(db, "game_guild", "id", 7201L) == 0, "game_guild 必须归零");
      require(countRows(db, "guild_member", "guild_id", 7201L) == 0, "guild_member 必须归零");
      require(countRows(db, "guild_application", "guild_id", 7201L) == 0, "guild_application 必须归零");
      require(countRows(db, "guild_invitation", "guild_id", 7201L) == 0, "guild_invitation 必须归零");
      require(countRows(db, "guild_skill_state", "guild_id", 7201L) == 0, "guild_skill_state 必须归零");
      require(
          countRows(db, "guild_rename_cooldown", "guild_id", 7201L) == 0,
          "guild_rename_cooldown 必须归零");

      GuildDao guildDao = new GuildDao(db);
      GuildDao.Change recreated = guildDao.create(303L, "HollowShell", "FreshStart");
      require(recreated.result() == 0 && recreated.guild() != null, "空公会解散后必须可立即重建同名公会");
      require(guildDao.current(303L).master() == 303L, "R4 GuildDao.current 应指向重建公会会长 303");
    }
  }

  private static void verifyMultiDbActiveDatabaseIsolation(Path fullDbPath, Path legacyDbPath)
      throws Exception {
    try (Database fullDb = new Database(fullDbPath.toString());
        Database legacyDb = new Database(legacyDbPath.toString())) {
      seedSchema(fullDb);
      addCharacter(fullDb, 401L, 0, "FullMaster");
      insertGuild(fullDb, 7301L, "FullClan", 401L, false);
      insertMember(fullDb, 401L, 7301L, "MASTER", 10L);
      markSoftDeletedDirect(fullDb, 401L);

      exec(legacyDb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      exec(
          legacyDb,
          "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT UNIQUE, "
              + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER NOT NULL DEFAULT 0,"
              + " level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 20,"
              + " novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0,"
              + " notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',"
              + " notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      exec(
          legacyDb,
          "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
              + " grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      exec(legacyDb, "INSERT INTO game_character VALUES(1, 'LegacyMaster')");
      exec(legacyDb, "INSERT INTO game_guild(id,guild_id,master_character_id) VALUES(10,'LegClan',1)");
      exec(legacyDb, "INSERT INTO guild_member VALUES(1, 10, 'MASTER', 1)");

      GuildDao fullDao = new GuildDao(fullDb);
      GuildDao legacyDao = new GuildDao(legacyDb);
      require(fullDao.search("FullClan", 0, 0, 0, 0).size() == 1, "满表库写入 ACTIVE_DATABASE 缓存");
      require(
          legacyDao.search("LegClan", 0, 0, 0, 0).size() == 1,
          "无 delete_at 旧库不得受前序 fullDb 的 ACTIVE_DATABASE 缓存污染");
      try (Connection fullConn = fullDb.open(); Connection legacyConn = legacyDb.open()) {
        require(
            !L055_GuildMasterDeleteGuard.hasValidAliveMaster(fullConn, 7301L, 401L),
            "满表库软删会长必须判定无效");
        require(
            L055_GuildMasterDeleteGuard.hasValidAliveMaster(legacyConn, 10L, 1L),
            "无 delete_at 旧库会长必须兼容返回 true");
      }
    }
  }

  private static void verifySeededWiringFuzz(Path dbPath) throws Exception {
    Random rng = new Random(20260551L);
    try (Database db = new Database(dbPath.toString())) {
      seedSchema(db);
      GuildDao guildDao = new GuildDao(db);
      long nextChar = 5000L;
      for (int round = 0; round < 20; round++) {
        long guildId = 9000L + round;
        String guildName = "WireFuzz" + round;
        long masterId = nextChar++;
        addCharacter(db, masterId, (int) masterId, "FM" + masterId);
        insertGuild(db, guildId, guildName, masterId, false);
        insertMember(db, masterId, guildId, "MASTER", 10L);
        int aliveOthers = seedFuzzMembers(db, rng, guildId, nextChar);
        nextChar += 3;

        boolean blocked =
            (round % 2 == 0)
                ? !wiredMarkDeletedById(db, masterId)
                : !wiredMarkDeletedByName(db, "FM" + masterId);
        require(blocked, "模糊第 " + round + " 轮：会长软删阻断失效");
        markSoftDeletedDirect(db, masterId);
        HealOutcome outcome = runHealInTx(db, guildId);
        verifyFuzzRoundOutcome(db, guildDao, round, guildId, guildName, aliveOthers, outcome);
      }
    }
  }

  private static int seedFuzzMembers(Database db, Random rng, long guildId, long startCharId)
      throws Exception {
    int alive = 0;
    int extra = rng.nextInt(4);
    for (int i = 0; i < extra; i++) {
      long cid = startCharId + i;
      addCharacter(db, cid, (int) cid, "FC" + cid);
      String grade = rng.nextBoolean() ? "MANAGER" : "NORMAL";
      insertMember(db, cid, guildId, grade, 20L + i * 10L);
      if (rng.nextInt(3) == 0) {
        markSoftDeletedDirect(db, cid);
      } else {
        alive++;
      }
    }
    return alive;
  }

  private static void verifyFuzzRoundOutcome(
      Database db,
      GuildDao guildDao,
      int round,
      long guildId,
      String guildName,
      int aliveOthers,
      HealOutcome outcome)
      throws Exception {
    if (aliveOthers == 0) {
      require(
          outcome.action() == HealAction.DISSOLVED_EMPTY_GUILD
              && countRows(db, "game_guild", "id", guildId) == 0,
          "模糊第 " + round + " 轮：空公会必须解散");
      require(guildDao.search(guildName, 0, 0, 0, 0).isEmpty(), "模糊第 " + round + " 轮：已解散公会不可搜出");
      return;
    }
    require(outcome.action() == HealAction.PROMOTED_SUCCESSOR, "模糊第 " + round + " 轮：应提拔继任者");
    require(!wiredMarkDeletedById(db, outcome.currentMasterId()), "模糊第 " + round + " 轮：新会长必须受阻断保护");
    require(guildDao.search(guildName, 0, 0, 0, 0).size() == 1, "模糊第 " + round + " 轮：继任后检索零回归");
  }

  private static boolean wiredMarkDeletedById(Database db, long characterId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (!EscrowGuard.listActiveEscrowSources(conn, characterId).isEmpty()
          || L055_GuildMasterDeleteGuard.isBlockingGuildMaster(conn, characterId)) {
        tx.rollback();
        return false;
      }
      boolean updated = updateDeleteAt(conn, characterId);
      tx.commit();
      return updated;
    }
  }

  private static boolean wiredMarkDeletedByName(Database db, String charName) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      long characterId = findDeletableCharacterId(conn, charName);
      if (characterId <= 0L
          || !EscrowGuard.listActiveEscrowSources(conn, characterId).isEmpty()
          || L055_GuildMasterDeleteGuard.isBlockingGuildMaster(conn, characterId)) {
        tx.rollback();
        return false;
      }
      boolean updated = updateDeleteAt(conn, characterId);
      tx.commit();
      return updated;
    }
  }

  private static long findDeletableCharacterId(Connection conn, String name) throws SQLException {
    String sql =
        "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id "
            + "WHERE a.login = ? AND ch.name = ? "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, LOGIN);
      query.setString(2, name);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static boolean updateDeleteAt(Connection conn, long characterId) throws SQLException {
    String sql =
        "UPDATE game_character SET delete_at = ?, updated_at = ? "
            + "WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '')";
    LocalDateTime now = LocalDateTime.now();
    try (PreparedStatement up = conn.prepareStatement(sql)) {
      up.setString(1, now.plusHours(CharacterDao.DELETE_GRACE_HOURS).toString());
      up.setString(2, now.toString());
      up.setLong(3, characterId);
      return up.executeUpdate() > 0;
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
