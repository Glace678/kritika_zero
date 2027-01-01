// 【模块职责】对抗回归公会孤儿惰性清理、断头自愈递补、空壳解散与软删角色过滤。
// 【上游入口与下游输出】构造独立 SQLite 数据库与最小 GameContext，直接驱动 GuildDao 与 GuildSync 验证状态收敛。
// 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；每组用例独立建会并校验数据库落盘行。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增公会写入口或修改存活谓词后必须复跑本回归与 ZenithGuildStageRegression。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildExpeditionService;

public final class GuildLifecycleAdversarialRegression {
  private GuildLifecycleAdversarialRegression() {}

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

  private static int rawCount(Database db, String table, long guildId) throws Exception {
    String col = "game_guild".equals(table) ? "id" : "guild_id";
    return rawCountByColumn(db, table, col, guildId);
  }

  private static int rawCountByColumn(Database db, String table, String col, long id) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement q = conn.prepareStatement("SELECT count(*) FROM " + table + " WHERE " + col + "=?")) {
      q.setLong(1, id);
      try (ResultSet rows = q.executeQuery()) {
        require(rows.next(), "missing raw count");
        return rows.getInt(1);
      }
    }
  }

  private static void seedSchema(Path dir, Database db) throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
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
        "INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(1,'adv-test','x')",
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

  // Case A: Orphan member cleanup & capacity recovery
  private static void verifyCaseAOrphanMemberCleanup(Database db, GuildDao dao) throws Exception {
    addChar(db, 101, 1, "CaseAMaster");
    addChar(db, 102, 2, "CaseAManager");
    addChar(db, 103, 3, "CaseANormal");
    addChar(db, 104, 4, "CaseAApplicant");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(1001,'CaseAGuild',101,3)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(101,1001,'MASTER',1),(102,1001,'MANAGER',2),(103,1001,'NORMAL',3)");

    // Physically delete normal member 103 without touching guild_member
    exec(db, "DELETE FROM game_character WHERE id=103");

    require(dao.memberCount(1001) == 2, "Case A: memberCount must exclude physically deleted member");
    require(dao.members(1001).size() == 2, "Case A: visible members must match memberCount");
    require(rawCount(db, "guild_member", 1001) == 3, "Case A: raw orphan exists before write");

    GuildDao.Change apply = dao.apply(104, 1001, "CaseAGuild", "Let me in");
    require(apply.result() == 0 && apply.changed(), "Case A: apply must succeed (not 6) after orphan cleanup");
    require(rawCount(db, "guild_member", 1001) == 2, "Case A: orphan member row must be pruned on write");

    GuildDao.Change approve = dao.approve(101, "CaseAGuild", 104, true);
    require(approve.result() == 0 && approve.changed(), "Case A: approve must succeed into freed slot");
    require(dao.memberCount(1001) == 3, "Case A: memberCount must be 3 after approving new member");
    System.out.println("PASS Case A: orphan member cleanup & capacity recovery");
  }

  // Case B: Orphan applicant cleanup & MaxApplicantCount recovery
  private static void verifyCaseBOrphanApplicantCleanup(Database db, GuildDao dao) throws Exception {
    addChar(db, 201, 5, "CaseBMaster");
    addChar(db, 202, 6, "CaseBApp1");
    addChar(db, 203, 7, "CaseBApp2");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(2001,'CaseBGuild',201,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(201,2001,'MASTER',1)");
    exec(db, "UPDATE guild_rule SET value='1' WHERE key='MaxApplicantCount'");

    require(dao.apply(202, 2001, "CaseBGuild", "first").result() == 0, "Case B: first apply succeeds");
    // Physically delete applicant 202
    exec(db, "DELETE FROM game_character WHERE id=202");
    require(dao.applicants(2001).isEmpty(), "Case B: deleted applicant must be hidden");

    GuildDao.Change second = dao.apply(203, 2001, "CaseBGuild", "second");
    require(second.result() == 0 && second.changed(), "Case B: second apply must succeed (not 4)");
    List<GuildDao.Applicant> visible = dao.applicants(2001);
    require(visible.size() == 1 && visible.getFirst().character() == 203,
        "Case B: applicants must contain only new applicant 203");
    require(rawCount(db, "guild_application", 2001) == 1,
        "Case B: orphan application row must be pruned on write");
    exec(db, "UPDATE guild_rule SET value='5' WHERE key='MaxApplicantCount'");
    System.out.println("PASS Case B: orphan applicant cleanup & MaxApplicantCount recovery");
  }

  // Case C: Master physical deletion -> deterministic succession, unlock breakup/delegate, empty-shell dissolution & name reuse
  private static void verifyCaseCMasterSelfHeal(Database db, GuildDao dao, GameContext ctx) throws Exception {
    // C1: reconcile promotes MANAGER over earlier-joined NORMAL and revokes old master's invitations
    addChar(db, 301, 10, "C1Master");
    addChar(db, 302, 11, "C1NormalEarly");
    addChar(db, 303, 12, "C1ManagerLate");
    addChar(db, 304, 13, "C1Invitee");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(3001,'C1Guild',301,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(301,3001,'MASTER',1),(302,3001,'NORMAL',10),(303,3001,'MANAGER',20)");
    exec(db, "INSERT INTO guild_invitation VALUES(3001,304,301,100)");

    exec(db, "DELETE FROM game_character WHERE id=301");
    GuildDao.Transition tr = dao.reconcile(303);
    require(tr.changed() && tr.after() != null && tr.after().master() == 303,
        "Case C1: reconcile must promote MANAGER 303 to MASTER");
    require(rawCount(db, "guild_invitation", 3001) == 0,
        "Case C1: stale invitation from deleted master must be revoked");

    // C2: delegate directly after master deletion succeeds (not result 1)
    addChar(db, 311, 14, "C2Master");
    addChar(db, 312, 15, "C2Manager");
    addChar(db, 313, 16, "C2Normal");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(3002,'C2Guild',311,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(311,3002,'MASTER',1),(312,3002,'MANAGER',2),(313,3002,'NORMAL',3)");
    exec(db, "DELETE FROM game_character WHERE id=311");
    GuildDao.Change del = dao.delegate(312, "C2Guild", "C2Manager", "C2Normal");
    require(del.result() == 0 && del.changed() && del.guild().master() == 313,
        "Case C2: manager delegate after master delete must heal and succeed");

    // C3: breakup directly after master deletion succeeds (not result 2)
    addChar(db, 321, 17, "C3Master");
    addChar(db, 322, 18, "C3Manager");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(3003,'C3Guild',321,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(321,3003,'MASTER',1),(322,3003,'MANAGER',2)");
    exec(db, "DELETE FROM game_character WHERE id=321");
    GuildDao.Dissolution brk = dao.breakup(322, "C3Guild");
    require(brk.result() == 0 && brk.changed() && rawCount(db, "game_guild", 3003) == 0,
        "Case C3: manager breakup after master delete must heal and dissolve guild");

    // C4: NORMAL-only fallback ordering (joined_at ASC, character_id ASC)
    addChar(db, 331, 19, "C4Master");
    addChar(db, 332, 20, "C4NormLate");
    addChar(db, 333, 21, "C4NormTieLow");
    addChar(db, 334, 22, "C4NormTieHigh");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(3004,'C4Guild',331,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(331,3004,'MASTER',1),(332,3004,'NORMAL',50),(334,3004,'NORMAL',20),(333,3004,'NORMAL',20)");
    exec(db, "DELETE FROM game_character WHERE id=331");
    GuildDao.Transition tr4 = dao.reconcile(332);
    require(tr4.after() != null && tr4.after().master() == 333,
        "Case C4: normal succession must pick earliest joined_at then lowest character_id");

    // C5: Empty-shell dissolution, publicData empty master (not novice_master), and guild name reuse
    addChar(db, 341, 23, "C5SoloMaster");
    addChar(db, 342, 24, "C5NewFounder");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(3005,'GhostHall',341,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(341,3005,'MASTER',1)");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity,novice) VALUES(3006,'NoviceHall',0,50,1)");
    exec(db, "DELETE FROM game_character WHERE id=341");

    Map<String, Object> ordinaryPub = GuildSync.publicData(ctx, dao.find(3005, ""));
    require("".equals(ordinaryPub.get("GuildMasterId")),
        "Case C5: ordinary guild with missing master must display empty string, not novice_master");
    Map<String, Object> novicePub = GuildSync.publicData(ctx, dao.find(3006, ""));
    require("NoviceMasterNPC".equals(novicePub.get("GuildMasterId")),
        "Case C5: novice guild must keep novice_master fallback");

    GuildDao.Change recreated = dao.create(342, "GhostHall", "Reborn");
    require(recreated.result() == 0 && recreated.changed() && recreated.guild().master() == 342,
        "Case C5: empty headless guild must dissolve and allow guild name reuse");
    System.out.println("PASS Case C: master deletion self-heal, breakup/delegate unlock & empty-shell name reuse");
  }

  // Case D: Soft-deleted twin name does not pollute character(), invite(), floatingLabels(), or acceptInvite()
  private static void verifyCaseDSoftDeletedTwinName(Database db, GuildDao dao) throws Exception {
    addChar(db, 6, 30, "TwinName");
    addChar(db, 401, 31, "OldGuildMaster");
    addChar(db, 402, 32, "NewGuildMaster");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(4001,'OldGuild',401,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,title,joined_at) VALUES"
        + "(401,4001,'MASTER','',1),(6,4001,'NORMAL','OldTitle',2)");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(4002,'NewGuild',402,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(402,4002,'MASTER',1)");

    // Soft-delete character 6 and create active twin character 7 with same name
    String future = LocalDateTime.now().plusHours(72).toString();
    exec(db, "UPDATE game_character SET delete_at='" + future + "' WHERE id=6");
    addChar(db, 7, 33, "TwinName");

    require(dao.character("TwinName") == 7L, "Case D: GuildDao.character must return active id=7, not soft-deleted 6");
    List<GuildDao.FloatingLabel> labelsBefore = dao.floatingLabels(List.of("TwinName"));
    require(labelsBefore.size() == 1 && "".equals(labelsBefore.getFirst().guild())
            && "".equals(labelsBefore.getFirst().nickname()),
        "Case D: floatingLabels must bind to active id=7 (no guild), not soft-deleted id=6");

    GuildDao.Change inv = dao.invite(402, "NewGuild", "NewGuildMaster", "TwinName");
    require(inv.result() == 0 && inv.changed() && inv.target() == 7L,
        "Case D: invite must target active id=7, not soft-deleted id=6");

    GuildDao.Change acc = dao.acceptInvite(7, "NewGuild", 4002, "NewGuildMaster", 402, "TwinName", true);
    require(acc.result() == 0 && acc.changed() && dao.current(7).oid() == 4002L,
        "Case D: active id=7 must accept invite cleanly");
    exec(db, "UPDATE guild_member SET title='NewTitle' WHERE character_id=7");
    List<GuildDao.FloatingLabel> labelsAfter = dao.floatingLabels(List.of("TwinName"));
    require(labelsAfter.size() == 1 && "NewGuild".equals(labelsAfter.getFirst().guild())
            && "NewTitle".equals(labelsAfter.getFirst().nickname()),
        "Case D: floatingLabels must reflect active id=7 guild and title");

    // Soft-deleted inviter invalidates pending invitation
    addChar(db, 403, 34, "PendingInvitee");
    require(dao.invite(402, "NewGuild", "NewGuildMaster", "PendingInvitee").result() == 0,
        "Case D: setup invite for inviter soft-delete check");
    exec(db, "UPDATE game_character SET delete_at='" + future + "' WHERE id=402");
    GuildDao.Change deadInviterAcc =
        dao.acceptInvite(403, "NewGuild", 4002, "NewGuildMaster", 402, "PendingInvitee", true);
    require(deadInviterAcc.result() == 5 && !deadInviterAcc.changed()
            && rawCount(db, "guild_invitation", 4002) == 0,
        "Case D: soft-deleted inviter invitation must be rejected and cleaned up");
    System.out.println("PASS Case D: soft-deleted twin name isolation for character, invite & floatingLabels");
  }

  // Case E: 72h soft-delete grace period does not block capacity and preserves membership on restore
  private static void verifyCaseEGracePeriodRestore(Database db, GuildDao dao) throws Exception {
    CharacterDao chars = new CharacterDao(db);
    addChar(db, 501, 40, "CaseEMaster");
    addChar(db, 502, 41, "CaseEMemberA");
    addChar(db, 503, 42, "CaseEMemberB");
    addChar(db, 504, 43, "CaseEApplicant");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(5001,'CaseEGuild',501,3)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(501,5001,'MASTER',1),(502,5001,'NORMAL',2),(503,5001,'NORMAL',3)");

    require(chars.markDeleted("adv-test", "CaseEMemberB"), "Case E: markDeleted succeeds");
    require(dao.memberCount(5001) == 2, "Case E: soft-deleted member must not count toward capacity");

    GuildDao.Change apply = dao.apply(504, 5001, "CaseEGuild", "join while grace");
    require(apply.result() == 0 && apply.changed(),
        "Case E: soft-deleted member in grace period must not block new application");
    require(rawCount(db, "guild_member", 5001) == 3,
        "Case E: grace-period member row must NOT be physically pruned");

    require(chars.restore("adv-test", "CaseEMemberB"), "Case E: restore succeeds");
    require(dao.current(503) != null && dao.current(503).oid() == 5001L,
        "Case E: restored member must retain guild membership");
    require(dao.memberCount(5001) == 3 && dao.members(5001).size() == 3,
        "Case E: restored member must reappear in count and roster");
    System.out.println("PASS Case E: 72h grace-period isolation & restore membership preservation");
  }

  // Case F: Full 26-table guild dissolution cleanup & rival/zone isolation
  private static void verifyCaseFDissolveAll26Tables(Database db, GuildDao dao) throws Exception {
    addChar(db, 601, 50, "CaseFMaster");
    addChar(db, 602, 51, "CaseFMember");
    addChar(db, 603, 52, "CaseFApplicant");
    addChar(db, 604, 53, "CaseFInvitee");
    addChar(db, 605, 54, "CaseFRivalMaster");
    ensureAll26GuildSchemas(db);
    seedGuild26Data(db, 6001L, "CaseFGuild", 601L, 602L, 603L, 604L, 6002L, 701L, 91);
    seedGuild26Data(db, 6002L, "CaseFRival", 605L, 605L, 0L, 0L, 6001L, 702L, 92);

    GuildDao.Dissolution broken = dao.breakup(601L, "CaseFGuild");
    require(broken.result() == 0 && broken.changed(), "Case F: breakup must succeed");

    List<String> guildIdTables = List.of(
        "guild_member", "guild_application", "guild_invitation",
        "guild_skill_state", "guild_rename_cooldown",
        "guild_boss_spawn", "guild_boss_member_progress",
        "guild_expedition_run", "guild_expedition_claim_lock",
        "guild_treasury_dia", "guild_dia_distribution",
        "guild_management_authority",
        "guild_siege_bid", "guild_siege_stats", "guild_siege_member_progress",
        "guild_siege_ban_skill", "guild_siege_reward_claim",
        "guild_settlement_idempotency",
        "guild_comp_entry", "guild_comp_round",
        "guild_stage_clear_record", "guild_member_weekly_war",
        "pvp_guild_siege_entry", "pvp_guild_siege_result");
    require(rawCount(db, "game_guild", 6001L) == 0, "Case F: game_guild row must be deleted");
    for (String table : guildIdTables) {
      require(rawCount(db, table, 6001L) == 0, "Case F: residual row in " + table);
    }
    require(rawCountByColumn(db, "guild_expedition_contrib", "run_id", 701L) == 0,
        "Case F: guild_expedition_contrib must be cleaned for dissolved guild run");
    require(rawCountByColumn(db, "guild_siege_zone", "owner_guild_id", 6001L) == 0,
        "Case F: guild_siege_zone owner_guild_id must be reset");
    require(rawCountByColumn(db, "guild_siege_zone", "zone_id", 91L) == 1,
        "Case F: guild_siege_zone row itself must be preserved");
    verifyCaseFRivalPreserved(db);
    System.out.println("PASS Case F: full 26-table dissolve cleanup & rival/zone isolation");
  }

  private static void verifyCaseFRivalPreserved(Database db) throws Exception {
    require(rawCount(db, "game_guild", 6002L) == 1, "Case F: rival game_guild must remain");
    require(rawCount(db, "guild_member", 6002L) == 1, "Case F: rival member must remain");
    require(rawCountByColumn(db, "guild_expedition_contrib", "run_id", 702L) == 1,
        "Case F: rival expedition contrib must remain");
    require(rawCountByColumn(db, "guild_siege_zone", "owner_guild_id", 6002L) == 1,
        "Case F: rival siege zone ownership must remain");
    require(rawCountByColumn(db, "guild_comp_entry", "opponent_guild_id", 6001L) == 0,
        "Case F: rival comp_entry opponent_guild_id must be cleared");
    require(rawCountByColumn(db, "guild_comp_round", "opponent_guild_id", 6001L) == 0,
        "Case F: rival comp_round opponent_guild_id must be cleared");
    require(rawCount(db, "guild_comp_entry", 6002L) == 1,
        "Case F: rival comp_entry row must remain");
  }

  private static void ensureAll26GuildSchemas(Database db) throws Exception {
    try (Connection conn = db.open()) {
      GuildDao.ensureLifecycleSchema(conn);
      GuildExpeditionService.ensureGuildBossSchema(conn);
      GuildExpeditionService.ensureSchema(conn);
      GuildCompetitionStore.ensureSchema(conn);
    }
    exec(db, "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "player_name TEXT NOT NULL, state TEXT NOT NULL, room_serial INTEGER NOT NULL DEFAULT 0, "
        + "is_watch INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (zone_index, character_id))");
    exec(db, "CREATE TABLE IF NOT EXISTS pvp_guild_siege_result ("
        + "zone_index INTEGER NOT NULL, guild_id INTEGER NOT NULL, score INTEGER NOT NULL DEFAULT 0, "
        + "is_winner INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL DEFAULT 'ACTIVE', "
        + "step INTEGER NOT NULL DEFAULT 1, step_started_at INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (zone_index, guild_id))");
  }

  private static void seedGuild26Data(
      Database db, long gid, String gName, long masterId, long memberId, long appId, long inviteeId,
      long opponentGid, long runId, int zoneId) throws Exception {
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES("
        + gid + ",'" + gName + "'," + masterId + ",20)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES("
        + masterId + "," + gid + ",'MASTER',1)");
    if (memberId != masterId) {
      exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES("
          + memberId + "," + gid + ",'NORMAL',2)");
    }
    if (appId > 0L) {
      exec(db, "INSERT INTO guild_application VALUES(" + gid + "," + appId + ",'apply',10)");
    }
    if (inviteeId > 0L) {
      exec(db, "INSERT INTO guild_invitation VALUES(" + gid + "," + inviteeId + "," + masterId + ",10)");
    }
    seedGuild26Extensions(db, gid, gName, masterId, opponentGid, runId, zoneId);
  }

  private static void seedGuild26Extensions(
      Database db, long gid, String gName, long masterId, long opponentGid, long runId, int zoneId)
      throws Exception {
    for (String sql : List.of(
        "INSERT INTO guild_skill_state VALUES(" + gid + ",'GUILD_ATK_01',1,1,9999999,1,100)",
        "INSERT INTO guild_rename_cooldown VALUES(" + gid + ",100,9999999)",
        "INSERT INTO guild_boss_spawn VALUES(" + gid + ",1,'Boss1',1000,500,'ACTIVE',0,'',0,100)",
        "INSERT INTO guild_boss_member_progress VALUES(" + gid + "," + masterId + ",50,1,1,0,100)",
        "INSERT INTO guild_expedition_run(run_id,guild_id,guild_name,stage_hash,boss_max_hp,"
            + "boss_remaining_hp,state,started_at) VALUES(" + runId + "," + gid + ",'" + gName
            + "',1234,1000,500,'ACTIVE',100)",
        "INSERT INTO guild_expedition_contrib VALUES(" + runId + "," + masterId + ",'M',500,10,0,100)",
        "INSERT INTO guild_expedition_claim_lock VALUES(" + masterId + ",1234,'2026-W52',"
            + runId + "," + gid + ",100)",
        "INSERT INTO guild_treasury_dia VALUES(" + gid + ",500,100)",
        "INSERT INTO guild_dia_distribution(request_key,guild_id,actor_character_id,"
            + "target_character_id,amount,created_at) VALUES('req-" + gid + "'," + gid + ","
            + masterId + "," + masterId + ",10,100)",
        "INSERT INTO guild_management_authority VALUES(" + gid + ",'RECRUIT',2,100)",
        "INSERT INTO guild_siege_zone VALUES(" + zoneId + "," + gid + ",100,'OCCUPIED')",
        "INSERT INTO guild_siege_bid VALUES('2026-W52'," + zoneId + "," + gid + ",100,100)",
        "INSERT INTO guild_siege_stats(guild_id,point,attack_win_count,defence_win_count,"
            + "weekly_donate_war_point,weekly_donate_war_point_time) VALUES("
            + gid + ",100,1,1,50,100)",
        "INSERT INTO guild_siege_member_progress(guild_id,character_id,siege_coin,"
            + "total_siege_point,weekly_siege_point,weekly_donate_coin,attended_zones) VALUES("
            + gid + "," + masterId + ",10,20,5,5,'')",
        "INSERT INTO guild_siege_ban_skill VALUES(" + gid + ",'2026-W52','[]',100)",
        "INSERT INTO guild_siege_reward_claim VALUES(" + masterId + ",'2026-W52'," + zoneId + "," + gid + ",100)",
        "INSERT INTO guild_settlement_idempotency(settlement_id,settlement_type,guild_id,"
            + "character_id,result_json,created_at) VALUES('settle-" + gid + "','SIEGE',"
            + gid + "," + masterId + ",'{}',100)",
        "INSERT INTO guild_comp_entry VALUES('2026-S1'," + gid + ",1,1050,20,'[]',"
            + opponentGid + ",0,1,100)",
        "INSERT INTO guild_comp_round(season_key,guild_id,opponent_guild_id,round_no,stage_id,updated_at)"
            + " VALUES('2026-S1'," + gid + "," + opponentGid + ",1,'Stage1',100)",
        "INSERT INTO guild_stage_clear_record VALUES(" + gid + ",1234,'Stage1',5000,'M',100)",
        "INSERT INTO guild_member_weekly_war VALUES('2026-W52'," + gid + "," + masterId + ",30,100)",
        "INSERT INTO pvp_guild_siege_entry VALUES(" + zoneId + "," + gid + "," + masterId
            + ",'M','READY',0,0,100)",
        "INSERT INTO pvp_guild_siege_result VALUES(" + zoneId + "," + gid + ",10,0,'ACTIVE',1,100,100)")) {
      exec(db, sql);
    }
  }

  // Case G: L072 soft-deleted master heal/dissolve, expired orphan prune, 0xDABA soft-delete reject & legacy column migration
  private static void verifyCaseGSoftDeleteLifecycleAndMigration(
      Database db, GuildDao dao, Path dir) throws Exception {
    String future = LocalDateTime.now().plusHours(72).toString();
    String expired = LocalDateTime.now().minusHours(2).toString();

    // G1: Soft-deleted master triggers automatic succession and demotes old master
    addChar(db, 701, 60, "G1SoftMaster");
    addChar(db, 702, 61, "G1AliveManager");
    addChar(db, 703, 62, "G1ExpiredMember");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(7001,'G1Guild',701,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(701,7001,'MASTER',1),(702,7001,'MANAGER',2),(703,7001,'NORMAL',3)");
    exec(db, "UPDATE game_character SET delete_at='" + future + "' WHERE id=701");
    exec(db, "UPDATE game_character SET delete_at='" + expired + "' WHERE id=703");

    GuildDao.Transition g1Tr = dao.reconcile(702);
    require(g1Tr.changed() && g1Tr.after() != null && g1Tr.after().master() == 702L,
        "Case G1: soft-deleted master must trigger succession to living MANAGER 702");
    require(rawCountByColumn(db, "guild_member", "character_id", 703L) == 0,
        "Case G1: expired soft-deleted member 703 must be pruned");
    try (Connection conn = db.open();
        PreparedStatement q = conn.prepareStatement(
            "SELECT grade FROM guild_member WHERE guild_id=7001 AND character_id=701")) {
      try (ResultSet rs = q.executeQuery()) {
        require(rs.next() && "NORMAL".equals(rs.getString(1)),
            "Case G1: grace-period former master must be demoted to NORMAL");
      }
    }

    // G2: Soft-deleted solo master dissolves empty-shell guild and allows name reuse
    addChar(db, 711, 63, "G2SoloSoftMaster");
    addChar(db, 712, 64, "G2NewFounder");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(7002,'G2GhostHall',711,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(711,7002,'MASTER',1)");
    exec(db, "UPDATE game_character SET delete_at='" + future + "' WHERE id=711");
    GuildDao.Change g2Reborn = dao.create(712, "G2GhostHall", "RebornAfterSoftDelete");
    require(g2Reborn.result() == 0 && g2Reborn.changed() && g2Reborn.guild().master() == 712L,
        "Case G2: guild with only soft-deleted master must dissolve and allow name reuse");

    // G3: 0xDABA rejects soft-deleted target without deducting treasury, succeeds for alive target
    addChar(db, 721, 65, "G3Master");
    addChar(db, 722, 66, "G3SoftTarget");
    addChar(db, 723, 67, "G3AliveTarget");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,capacity) VALUES(7010,'G3Treasury',721,10)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
        + "(721,7010,'MASTER',1),(722,7010,'NORMAL',2),(723,7010,'NORMAL',3)");
    exec(db, "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(7010,500,100)");
    exec(db, "UPDATE game_character SET delete_at='" + future + "' WHERE id=722");

    P12WaveStateDao waveDao = new P12WaveStateDao(db);
    Map<String, Object> rejectOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        waveDao, 721, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
            GuildExpeditionService.encodeDistributeDiaRequest(722, 100L, "g3-soft-reject")),
        rejectOv);
    require("TARGET_NOT_IN_GUILD".equals(rejectOv.get("Result")),
        "Case G3: 0xDABA to soft-deleted member must reject with TARGET_NOT_IN_GUILD, got "
            + rejectOv.get("Result"));
    require(GuildExpeditionService.readGuildTreasuryDia(db, 7010) == 500L,
        "Case G3: treasury balance must remain 500 after rejected 0xDABA");

    Map<String, Object> okOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        waveDao, 721, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
            GuildExpeditionService.encodeDistributeDiaRequest(723, 100L, "g3-alive-ok")),
        okOv);
    require("OK".equals(okOv.get("Result")),
        "Case G3: 0xDABA to alive member must succeed, got " + okOv.get("Result"));
    require(GuildExpeditionService.readGuildTreasuryDia(db, 7010) == 400L,
        "Case G3: treasury balance must deduct to 400 after valid 0xDABA");

    // G4: Legacy ensureSchema adds weekly_donate_week_key and weekly_week_key even when weekly_cycle_key exists
    try (Database legacyDb = new Database(dir.resolve("legacy-migration.db").toString())) {
      try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE guild_siege_stats("
            + "guild_id INTEGER PRIMARY KEY, point INTEGER NOT NULL DEFAULT 0, "
            + "attack_win_count INTEGER NOT NULL DEFAULT 0, defence_win_count INTEGER NOT NULL DEFAULT 0, "
            + "weekly_donate_war_point INTEGER NOT NULL DEFAULT 0, "
            + "weekly_donate_war_point_time INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE guild_siege_member_progress("
            + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "siege_coin INTEGER NOT NULL DEFAULT 0, total_siege_point INTEGER NOT NULL DEFAULT 0, "
            + "weekly_siege_point INTEGER NOT NULL DEFAULT 0, weekly_donate_coin INTEGER NOT NULL DEFAULT 0, "
            + "weekly_cycle_key TEXT NOT NULL DEFAULT '', attended_zones TEXT NOT NULL DEFAULT '', "
            + "PRIMARY KEY (guild_id, character_id))");
        GuildExpeditionService.ensureSchema(conn);
        require(hasColumn(conn, "guild_siege_stats", "weekly_donate_week_key"),
            "Case G4: ensureSchema must add guild_siege_stats.weekly_donate_week_key");
        require(hasColumn(conn, "guild_siege_member_progress", "weekly_week_key"),
            "Case G4: ensureSchema must add guild_siege_member_progress.weekly_week_key");
      }
    }
    System.out.println("PASS Case G: L072 soft-delete lifecycle, 0xDABA rejection & legacy column migration");
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-lifecycle-adversarial-");
    ServerConfig cfg = new ServerConfig("127.0.0.1", 39138, 39136, 39135,
        dir.resolve("adv.db").toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    try (Database db = new Database(cfg.databasePath())) {
      seedSchema(dir, db);
      try (GameContext ctx = new GameContext(cfg, db, WaveSpawner.prepareResourceRoot(dir.toString()))) {
        GuildDao dao = new GuildDao(db);
        verifyCaseAOrphanMemberCleanup(db, dao);
        verifyCaseBOrphanApplicantCleanup(db, dao);
        verifyCaseCMasterSelfHeal(db, dao, ctx);
        verifyCaseDSoftDeletedTwinName(db, dao);
        verifyCaseEGracePeriodRestore(db, dao);
        verifyCaseFDissolveAll26Tables(db, dao);
        verifyCaseGSoftDeleteLifecycleAndMigration(db, dao, dir);
      }
    }
    System.out.println("PASS GuildLifecycleAdversarialRegression: all cases A-G verified");
  }
}
