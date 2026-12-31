// 【模块职责】定向验证公会技能战斗加成生效、续期/重置/改名原子扣费、进阶路由刷新推送与数值裁剪。
// 【上游入口与下游输出】通过 P12WaveRouter、SoloGuildProgress、GuildExpeditionService 与 GuildSync 端到端校验。
// 【线程模型与不变量】每次运行使用独占临时库与 EmbeddedChannel，不触碰真实存档，结束前清理上下文。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会技能加成、扣费规则或同步裁剪后运行本回归与既有六套回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSkillBonusCostSyncRegression {
  private static final long OVERFLOW_VALUE = (long) Integer.MAX_VALUE + 500_000L;

  private GuildSkillBonusCostSyncRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-c07-sync-");
    try {
      verifySkillBonusesExpirationAndReset(dir);
      verifyAtomicCostsOnExtendResetAndRename(dir);
      verifyOnlineSyncPushAndBossPointRefresh(dir);
      verifyClampU31Saturation(dir);
      System.out.println("PASS: GuildSkillBonusCostSyncRegression");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySkillBonusesExpirationAndReset(Path dir) throws Exception {
    Path dbPath = dir.resolve("skill-bonuses.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      Session master = plainSession(101, "acc_master");
      try {
        // Before learning any skill, no guild_skill_state exists -> empty bonuses
        check(SoloGuildProgress.bonuses(db, 101L).isEmpty(), "no bonuses before learning");

        // Learn GUILD_ATK_01 Lv1 (+120 AttackPower)
        dispatchP12(db, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
        long now = System.currentTimeMillis();
        Map<String, Double> activeLv1 = SoloGuildProgress.bonuses(db, 101L, now);
        check(Double.valueOf(120.0).equals(activeLv1.get("AttackPower")),
            "learned Lv1 AttackPower=+120, got " + activeLv1);

        // Learn Lv2 (+250 AttackPower)
        dispatchP12(db, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
        Map<String, Double> activeLv2 = SoloGuildProgress.bonuses(db, 101L, now);
        check(Double.valueOf(250.0).equals(activeLv2.get("AttackPower")),
            "learned Lv2 AttackPower=+250, got " + activeLv2);

        // Advance time past expiration -> bonuses must drop to empty
        long expMs = queryLong(db,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'");
        check(SoloGuildProgress.bonuses(db, 101L, expMs + 1000L).isEmpty(),
            "expired skill must grant zero combat bonuses");

        // Reset via 0x78E9 -> bonuses must stay empty (no soloPassive fallback residue)
        Packet resetReply = dispatchP12(db, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]);
        Map<String, Object> resetDec = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_RESET_GUILD_SKILL), resetReply.body());
        check(Long.valueOf(0L).equals(resetDec.get("Result")), "reset succeeds");
        check(SoloGuildProgress.bonuses(db, 101L, now).isEmpty(),
            "reset guild skills must yield empty bonuses without soloPassive residue");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyAtomicCostsOnExtendResetAndRename(Path dir) throws Exception {
    Path dbPath = dir.resolve("atomic-costs.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      exec(db, "INSERT INTO guild_rule VALUES"
          + "('" + GuildDao.RULE_SKILL_EXTEND_GOLD_COST + "','10000','test'),"
          + "('" + GuildDao.RULE_SKILL_RESET_GOLD_COST + "','20000','test'),"
          + "('" + GuildDao.RULE_RENAME_GOLD_COST + "','50000','test')");
      Session master = plainSession(101, "acc_master");
      try {
        dispatchP12(db, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
        long expBefore = queryLong(db,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'");

        // 1. 0x3D31 insufficient gold -> rejected, expiration unchanged
        exec(db, "UPDATE game_character SET gold=5000 WHERE id=101");
        Map<String, Object> extFail = decode(
            GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
            dispatchP12(db, master, GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstr("GUILD_ATK_01")));
        check(!Long.valueOf(0L).equals(extFail.get("Result")), "0x3D31 rejects insufficient gold");
        check(gold(db, 101) == 5000L, "0x3D31 keeps gold unchanged on reject");
        check(queryLong(db,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'")
            == expBefore, "0x3D31 keeps expiration unchanged on reject");

        // 0x3D31 sufficient gold -> debited & extended
        exec(db, "UPDATE game_character SET gold=15000 WHERE id=101");
        Map<String, Object> extOk = decode(
            GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
            dispatchP12(db, master, GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstr("GUILD_ATK_01")));
        check(Long.valueOf(0L).equals(extOk.get("Result")), "0x3D31 succeeds with sufficient gold");
        check(gold(db, 101) == 5000L, "0x3D31 atomically debits 10000 gold");
        check(queryLong(db,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'")
            > expBefore, "0x3D31 extends expiration");

        // 2. 0x78E9 insufficient gold -> rejected, skill preserved
        Map<String, Object> resetFail = decode(
            GuildExpeditionService.OP_RESET_GUILD_SKILL,
            dispatchP12(db, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]));
        check(!Long.valueOf(0L).equals(resetFail.get("Result")), "0x78E9 rejects insufficient gold");
        check(gold(db, 101) == 5000L, "0x78E9 keeps gold unchanged on reject");
        check(queryLong(db,
            "SELECT level FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'")
            == 1L, "0x78E9 preserves skill level on reject");

        // 0x78E9 sufficient gold -> debited & reset
        exec(db, "UPDATE game_character SET gold=25000 WHERE id=101");
        Map<String, Object> resetOk = decode(
            GuildExpeditionService.OP_RESET_GUILD_SKILL,
            dispatchP12(db, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]));
        check(Long.valueOf(0L).equals(resetOk.get("Result")), "0x78E9 succeeds with sufficient gold");
        check(gold(db, 101) == 5000L, "0x78E9 atomically debits 20000 gold");
        check(queryLong(db,
            "SELECT level FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'")
            == 0L, "0x78E9 resets skill level to 0");

        // 3. 0xD288 insufficient gold -> rejected, name unchanged
        Map<String, Object> renFail = decode(
            GuildExpeditionService.OP_CHANGE_GUILD_ID,
            dispatchP12(db, master, GuildExpeditionService.OP_CHANGE_GUILD_ID, wstr("RenamedHero")));
        check(!Long.valueOf(0L).equals(renFail.get("Result")), "0xD288 rejects insufficient gold");
        check("AetherVanguard".equals(new GuildDao(db).find(777L, "").id()),
            "0xD288 preserves guild name on reject");

        // 0xD288 sufficient gold -> debited & renamed
        exec(db, "UPDATE game_character SET gold=80000 WHERE id=101");
        Map<String, Object> renOk = decode(
            GuildExpeditionService.OP_CHANGE_GUILD_ID,
            dispatchP12(db, master, GuildExpeditionService.OP_CHANGE_GUILD_ID, wstr("RenamedHero")));
        check(Long.valueOf(0L).equals(renOk.get("Result")), "0xD288 succeeds with sufficient gold");
        check(gold(db, 101) == 30000L, "0xD288 atomically debits 50000 gold");
        check("RenamedHero".equals(new GuildDao(db).find(777L, "").id()), "0xD288 updates guild name");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyOnlineSyncPushAndBossPointRefresh(Path dir) throws Exception {
    Path dbPath = dir.resolve("online-sync.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      try (GameContext ctx = createContext(db, dir)) {
        new GuildHandler(ctx);
        EmbeddedChannel memberCh = new EmbeddedChannel();
        Session onlineMember = new Session("online-member-102", memberCh, Stage.GAME);
        onlineMember.characterId(102);
        onlineMember.account("acc_member");
        ctx.sessions().add(onlineMember);

        Session master = plainSession(101, "acc_master");
        try {
          // 1. Learn skill pushes GuildSync refresh to online member 102
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
          check(countOutboundFrames(memberCh) > 0, "0x3C2D pushes GuildSync refresh to online member");

          // 2. Authority update pushes GuildSync refresh
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_GUILD_UPDATE_AUTH,
              GuildExpeditionService.encodeUpdateAuthorityRequest(
                  Map.of(GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA, 3)));
          check(countOutboundFrames(memberCh) > 0, "0xCA1A pushes GuildSync refresh to online member");

          // 3. Dia distribution pushes GuildSync refresh
          P12WaveStateDao p12Dao = new P12WaveStateDao(db);
          GuildExpeditionService.depositGuildTreasuryDia(p12Dao, 777, 1000L);
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
              GuildExpeditionService.encodeDistributeDiaRequest(102, 200L, "sync-test-dist-1"));
          check(countOutboundFrames(memberCh) > 0, "0xDABA pushes GuildSync refresh to online member");

          // 4. Siege donate pushes GuildSync refresh
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
              new PacketWriter().u32(100).toByteArray());
          check(countOutboundFrames(memberCh) > 0, "0xC7BD pushes GuildSync refresh to online member");

          // 5. Boss summon + battle settlement triggers refreshAfterBossPointChange -> pushes to online member
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
          check(countOutboundFrames(memberCh) > 0, "0x12CB pushes GuildSync refresh to online member");

          clearOutbound(memberCh);
          var outcome = GuildExpeditionService.recordGuildBossBattleResult(
              p12Dao, 777, 101, 500_000L, System.currentTimeMillis());
          check(outcome.bossPointDelta() > 0L, "boss battle awards BossPoint");
          check(countOutboundFrames(memberCh) > 0,
              "recordGuildBossBattleResult calls refreshAfterBossPointChange and pushes to online member");

          // 6. Competition apply pushes GuildSync refresh
          exec(db, "INSERT OR REPLACE INTO guild_rule VALUES('GuildCompetitionMinLevel','1','test'),"
              + "('GuildCompetitionMinMembers','1','test')");
          clearOutbound(memberCh);
          dispatchP12(db, master, GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]);
          check(countOutboundFrames(memberCh) > 0, "0x5FFD pushes GuildSync refresh to online member");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
          memberCh.finishAndReleaseAll();
        }
      }
    }
  }

  private static void verifyClampU31Saturation(Path dir) throws Exception {
    check(GuildSync.clampU31(-100L) == 0L, "clampU31 clamps negative to 0");
    check(GuildSync.clampU31(0L) == 0L, "clampU31 keeps 0");
    check(GuildSync.clampU31(OVERFLOW_VALUE) == Integer.MAX_VALUE,
        "clampU31 saturates > Integer.MAX_VALUE to Integer.MAX_VALUE");

    Path dbPath = dir.resolve("clamp-u31.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      p12Dao.runAtomic(true, conn -> {
        GuildExpeditionService.ensureSchema(conn);
        GuildExpeditionService.ensureGuildBossSchema(conn);
        return null;
      });
      exec(db, "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(777,"
          + OVERFLOW_VALUE + ",1000)");
      exec(db, "INSERT INTO guild_dia_distribution(request_key,guild_id,actor_character_id,"
          + "target_character_id,amount,created_at) VALUES('ovf1',777,101,101,"
          + OVERFLOW_VALUE + ",1000)");
      exec(db, "INSERT INTO guild_boss_member_progress(guild_id,character_id,boss_point,"
          + "rewarded_level,highest_cleared_stage_level,last_reward_reacquisitionable,updated_at) "
          + "VALUES(777,101," + OVERFLOW_VALUE + ",0,1,0,1000)");

      try (GameContext ctx = createContext(db, dir)) {
        Session master = plainSession(101, "acc_master");
        Packet infoPacket = GuildSync.info(ctx, master);
        Map<String, Object> decoded = GuildCodec.decode(21060, infoPacket.body()).values();
        @SuppressWarnings("unchecked")
        Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
        long wireDia = ((Number) myGuild.get("Dia")).longValue();
        check(wireDia == Integer.MAX_VALUE, "wire Dia clamped to Integer.MAX_VALUE, got " + wireDia);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> memberList = (List<Map<String, Object>>) myGuild.get("MemberList");
        boolean foundMaster = false;
        for (Map<String, Object> entry : memberList) {
          @SuppressWarnings("unchecked")
          Map<String, Object> val = (Map<String, Object>) entry.get("Value");
          if ("GuildMasterA".equals(val.get("PlayerId"))) {
            foundMaster = true;
            long wireReceivedDia = ((Number) val.get("ReceivedDia")).longValue();
            long wireBossPoint = ((Number) val.get("BossPoint")).longValue();
            check(wireReceivedDia == Integer.MAX_VALUE,
                "wire ReceivedDia clamped to Integer.MAX_VALUE, got " + wireReceivedDia);
            check(wireBossPoint == Integer.MAX_VALUE,
                "wire BossPoint clamped to Integer.MAX_VALUE, got " + wireBossPoint);
          }
        }
        check(foundMaster, "master found in MemberList");
      }
    }
  }

  private static GameContext createContext(Database db, Path dir) throws Exception {
    Path resCandidate = Path.of("resource-minimal");
    String resRoot = (Files.isDirectory(resCandidate) ? resCandidate : dir).toAbsolutePath().toString();
    ServerConfig config = new ServerConfig("127.0.0.1", 39138, 39136, 39135, db.file().toString(),
        resRoot, ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    return new GameContext(config, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resRoot));
  }

  private static void seedFullGuildWorld(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO guild_rule VALUES"
          + "('MaxGuildIdLength','12','test'),"
          + "('novice_master','NoviceMaster','test'),"
          + "('novice_leave_level','50','test'),"
          + "('novice_join_level','1','test')");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',"
          + "master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
          + "capacity INTEGER NOT NULL DEFAULT 30,novice INTEGER NOT NULL DEFAULT 0,"
          + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
          + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
          + "notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
          + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT,ActionListId TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,1,'WARRIOR','','WARRIOR')");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,"
          + "item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,enhance_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,panel_attack_power INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,"
          + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)");
      st.execute("INSERT INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
          + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
          + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,required_rating REAL)");
      st.execute("INSERT INTO stage_combat_power_critical_requirement VALUES(70,100.0)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,vip_point INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO p3_guild_rule VALUES(1,2,1,'GUILD_ATK_01')");
      st.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT OR IGNORE INTO Skill VALUES(1,'Skill/Guild.xml','GUILD_ATK_01',2,1,2,1)");
      st.execute("CREATE TABLE IF NOT EXISTS IncreaseStatusInfo(row_id INTEGER PRIMARY KEY, "
          + "_parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT)");
      st.execute("INSERT OR IGNORE INTO IncreaseStatusInfo VALUES(10,'Skill','1','(1,1)'),(11,'Skill','1','(2,2)')");
      st.execute("CREATE TABLE IF NOT EXISTS IncreaseStatus(row_id INTEGER PRIMARY KEY, "
          + "_parent_table TEXT, _parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)");
      st.execute("INSERT OR IGNORE INTO IncreaseStatus VALUES"
          + "(100,'IncreaseStatusInfo','10','AttackPower','ADD',120.0),"
          + "(101,'IncreaseStatusInfo','11','AttackPower','ADD',250.0)");
      st.execute("INSERT INTO account(id,login) VALUES(1,'acc_master'),(2,'acc_member')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES"
          + "(101,1,0,'GuildMasterA',1,70,0,500000,10),"
          + "(102,2,0,'GuildMemberB',1,70,0,500000,10)");
      st.execute("INSERT INTO character_protocol_identity VALUES(101,10001),(102,10002)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
          + "(777,'AetherVanguard',101,5,30,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(101,777,'MASTER',1000),(102,777,'NORMAL',1001)");
    }
  }

  private static void clearOutbound(EmbeddedChannel ch) {
    ch.runPendingTasks();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static int countOutboundFrames(EmbeddedChannel ch) {
    ch.runPendingTasks();
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      count++;
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
    return count;
  }

  private static Session plainSession(int charId, String account) {
    Session s = new Session("c07-" + charId, null, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static byte[] wstr(String... values) {
    PacketWriter w = new PacketWriter();
    for (String v : values) {
      w.bytes(RoleListBuilder.wstr(v));
    }
    return w.toByteArray();
  }

  private static Packet dispatchP12(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies.isEmpty() ? null : replies.get(0);
  }

  private static Map<String, Object> decode(int opcode, Packet reply) {
    check(reply != null, "non-null reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long gold(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("GuildSkillBonusCostSyncRegression failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
