// 【模块职责】定向回归验证 guild_rule 默认费用初始化、扣金 9317 同步、新手公会过滤、永久技能口径、0x5CBC 成员触发与 GuildSync 溢出裁剪。
// 【上游入口与下游输出】通过 GuildMigration、P12WaveRouter、SoloGuildProgress、GuildDao 与 GuildSync 在独立临时库端到端校验。
// 【线程模型与不变量】每次运行使用独占临时 SQLite 库与 EmbeddedChannel，不触碰正式库，退出前释放上下文与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会费用迁移、9317 同步、技能过滤或同步裁剪后运行本回归与既有公会回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.GuildMigration;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildRuleFeeSyncAndClampRegression {
  private static final int OPCODE_GOLD_SYNC = 9317;
  private static final long OVERFLOW_VALUE = (long) Integer.MAX_VALUE + 9_000_000L;

  private GuildRuleFeeSyncAndClampRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-rule-fee-sync-clamp-");
    try {
      verifyGuildMigrationFeeDefaultsAndIdempotency(dir);
      verifyFeeDebitAnd9317GoldSync(dir);
      verifyNoviceFilterPermanentSkillParityAndMemberExpire(dir);
      verifyGuildSyncWarAndCompetitionClampU31(dir);
      System.out.println("PASS: GuildRuleFeeSyncAndClampRegression");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyGuildMigrationFeeDefaultsAndIdempotency(Path dir) throws Exception {
    Path resDir = dir.resolve("res-migration");
    seedGuildInfoXml(resDir);
    Path dbPath = dir.resolve("migration-fees.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
        st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT NOT NULL)");
        st.execute("INSERT INTO locale_text VALUES"
            + "('NoviceGuild','新手公会'),('NoviceMaster','新手会长'),"
            + "('Welcome','欢迎'),('WelcomeDesc','欢迎加入')");
      }
      GuildMigration.apply(db, resDir.toString());

      long extendFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_skill_extend_gold'");
      long resetFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_skill_reset_gold'");
      long renameFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_rename_gold'");
      check(extendFee > 0L, "guild_skill_extend_gold must be non-zero, got " + extendFee);
      check(resetFee > 0L, "guild_skill_reset_gold must be non-zero, got " + resetFee);
      check(renameFee > 0L, "guild_rename_gold must be non-zero, got " + renameFee);

      try (Connection conn = db.open()) {
        check(GuildDao.skillExtendGoldCost(conn) == extendFee, "GuildDao reads guild_skill_extend_gold");
        check(GuildDao.skillResetGoldCost(conn) == resetFee, "GuildDao reads guild_skill_reset_gold");
        check(GuildDao.renameGoldCost(conn) == renameFee, "GuildDao reads guild_rename_gold");
      }

      // Operator customization must be preserved across re-runs (INSERT OR IGNORE)
      exec(db, "UPDATE guild_rule SET value='77777' WHERE key='guild_rename_gold'");
      GuildMigration.apply(db, resDir.toString());
      check(queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_rename_gold'") == 77777L,
          "re-running GuildMigration must preserve operator-customized guild_rename_gold");
    }
  }

  private static void verifyFeeDebitAnd9317GoldSync(Path dir) throws Exception {
    Path resDir = dir.resolve("res-sync");
    seedGuildInfoXml(resDir);
    Path dbPath = dir.resolve("fee-9317-sync.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY, zh TEXT NOT NULL)");
        st.execute("INSERT OR IGNORE INTO locale_text VALUES"
            + "('NoviceGuild','新手公会'),('NoviceMaster','新手会长'),"
            + "('Welcome','欢迎'),('WelcomeDesc','欢迎加入')");
      }
      GuildMigration.apply(db, resDir.toString());

      long extendFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_skill_extend_gold'");
      long resetFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_skill_reset_gold'");
      long renameFee = queryLong(db, "SELECT CAST(value AS INTEGER) FROM guild_rule WHERE key='guild_rename_gold'");

      try (GameContext ctx = createContext(db, dir)) {
        GuildSync.registerContext(ctx);
        EmbeddedChannel masterCh = new EmbeddedChannel();
        Session master = new Session("master-101", masterCh, Stage.GAME);
        master.characterId(101);
        master.account("acc_master");
        ctx.sessions().add(master);

        try {
          dispatchP12(db, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
          drainPackets(masterCh);

          // 1. 0x3D31 insufficient gold -> rejected, no 9317 emitted, state unchanged
          exec(db, "UPDATE game_character SET gold=" + (extendFee - 1L) + " WHERE id=101");
          long expBefore = queryLong(db,
              "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'");
          Map<String, Object> extFail = decode(
              GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
              dispatchP12(db, master, GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstr("GUILD_ATK_01")));
          check(!Long.valueOf(0L).equals(extFail.get("Result")), "0x3D31 rejects insufficient gold");
          check(goldPackets(drainPackets(masterCh)).isEmpty(), "0x3D31 reject emits no 9317");
          check(gold(db, 101) == extendFee - 1L, "0x3D31 reject keeps gold unchanged");
          check(queryLong(db,
              "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'")
              == expBefore, "0x3D31 reject keeps expiration unchanged");

          // 0x3D31 sufficient gold -> debited & pushes 9317 matching DB
          long startGoldExtend = extendFee + 4321L;
          exec(db, "UPDATE game_character SET gold=" + startGoldExtend + " WHERE id=101");
          Map<String, Object> extOk = decode(
              GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
              dispatchP12(db, master, GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, wstr("GUILD_ATK_01")));
          check(Long.valueOf(0L).equals(extOk.get("Result")), "0x3D31 succeeds");
          check(gold(db, 101) == 4321L, "0x3D31 debits extendFee");
          assertSingleGoldSync(drainPackets(masterCh), "GuildMasterA", 4321L, startGoldExtend, "0x3D31");

          // 2. 0x78E9 insufficient gold -> rejected, no 9317 emitted, skill preserved
          exec(db, "UPDATE game_character SET gold=" + (resetFee - 1L) + " WHERE id=101");
          Map<String, Object> resetFail = decode(
              GuildExpeditionService.OP_RESET_GUILD_SKILL,
              dispatchP12(db, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]));
          check(!Long.valueOf(0L).equals(resetFail.get("Result")), "0x78E9 rejects insufficient gold");
          check(goldPackets(drainPackets(masterCh)).isEmpty(), "0x78E9 reject emits no 9317");
          check(queryLong(db, "SELECT level FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'") == 1L,
              "0x78E9 reject preserves skill level");

          // 0x78E9 sufficient gold -> debited & pushes 9317 matching DB
          long startGoldReset = resetFee + 6543L;
          exec(db, "UPDATE game_character SET gold=" + startGoldReset + " WHERE id=101");
          Map<String, Object> resetOk = decode(
              GuildExpeditionService.OP_RESET_GUILD_SKILL,
              dispatchP12(db, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]));
          check(Long.valueOf(0L).equals(resetOk.get("Result")), "0x78E9 succeeds");
          check(gold(db, 101) == 6543L, "0x78E9 debits resetFee");
          assertSingleGoldSync(drainPackets(masterCh), "GuildMasterA", 6543L, startGoldReset, "0x78E9");

          // 3. 0xD288 insufficient gold -> rejected, no 9317 emitted, name unchanged
          exec(db, "UPDATE game_character SET gold=" + (renameFee - 1L) + " WHERE id=101");
          Map<String, Object> renameFail = decode(
              GuildExpeditionService.OP_CHANGE_GUILD_ID,
              dispatchP12(db, master, GuildExpeditionService.OP_CHANGE_GUILD_ID, wstr("NewVanguard")));
          check(!Long.valueOf(0L).equals(renameFail.get("Result")), "0xD288 rejects insufficient gold");
          check(goldPackets(drainPackets(masterCh)).isEmpty(), "0xD288 reject emits no 9317");
          check("AetherVanguard".equals(new GuildDao(db).find(777L, "").id()),
              "0xD288 reject preserves guild name");

          // 0xD288 sufficient gold -> debited & pushes 9317 matching DB
          long startGoldRename = renameFee + 8765L;
          exec(db, "UPDATE game_character SET gold=" + startGoldRename + " WHERE id=101");
          Map<String, Object> renameOk = decode(
              GuildExpeditionService.OP_CHANGE_GUILD_ID,
              dispatchP12(db, master, GuildExpeditionService.OP_CHANGE_GUILD_ID, wstr("NewVanguard")));
          check(Long.valueOf(0L).equals(renameOk.get("Result")), "0xD288 succeeds");
          check(gold(db, 101) == 8765L, "0xD288 debits renameFee");
          check("NewVanguard".equals(new GuildDao(db).find(777L, "").id()), "0xD288 updates guild name");
          assertSingleGoldSync(drainPackets(masterCh), "GuildMasterA", 8765L, startGoldRename, "0xD288");
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
          masterCh.finishAndReleaseAll();
        }
      }
    }
  }

  private static void verifyNoviceFilterPermanentSkillParityAndMemberExpire(Path dir) throws Exception {
    Path dbPath = dir.resolve("novice-perm-expire.db");
    long nowMs = 1_750_000_000_000L;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        try (Statement st = conn.createStatement()) {
          // Add a novice guild (id=888, novice=1) with a member (104) and an active skill state row
          st.execute("INSERT INTO account(id,login) VALUES(3,'acc_novice'),(4,'acc_other')");
          st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES"
              + "(104,3,0,'NoviceMember',1,10,0,1000,0),"
              + "(105,4,0,'OtherMaster',1,70,0,1000,0)");
          st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
              + "(888,'NoviceGuild',0,5,100,1),(999,'OtherGuild',105,5,30,0)");
          st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
              + "(104,888,'NORMAL',1002),(105,999,'MASTER',1003)");
          // Seed active skill row for novice guild 888
          st.execute("INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
              + "VALUES(888,'GUILD_ATK_01',2,2," + (nowMs + 86_400_000L) + ",1," + nowMs + ")");
          // Seed permanent skill (expiration_time_ms=0, buff_active=1) for formal guild 777
          st.execute("INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
              + "VALUES(777,'GUILD_ATK_01',1,1,0,1," + nowMs + ")");
          // Seed timed skill (already expired) for formal guild 777
          st.execute("INSERT INTO Skill VALUES(2,'Skill/Guild.xml','GUILD_DEF_01',2,1,2,1)");
          st.execute("INSERT INTO IncreaseStatusInfo VALUES(12,'Skill','2','(1,2)')");
          st.execute("INSERT INTO IncreaseStatus VALUES(102,'IncreaseStatusInfo','12','Defense','ADD',80.0)");
          st.execute("INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
              + "VALUES(777,'GUILD_DEF_01',1,1," + (nowMs - 5_000L) + ",1," + (nowMs - 10_000L) + ")");
        }

        // 1. Novice guild member must get empty bonuses even if guild_skill_state has rows
        check(SoloGuildProgress.bonuses(db, 104L, nowMs).isEmpty(),
            "novice guild member must receive empty bonuses");

        // 2. Permanent skill (expirationTimeMs==0L) must be active in BOTH bonuses() and skillSnapshot()
        Map<String, Double> formalBonuses = SoloGuildProgress.bonuses(db, 102L, nowMs);
        check(Double.valueOf(120.0).equals(formalBonuses.get("AttackPower")),
            "permanent skill active in bonuses(): " + formalBonuses);
        check(!formalBonuses.containsKey("Defense"), "expired timed skill excluded from bonuses()");

        var snap = SoloGuildProgress.skillSnapshot(db, 777L, nowMs);
        check(snap.buffs().size() == 1,
            "permanent skill must appear in buildSkillSnapshot buffs, got " + snap.buffs());
        @SuppressWarnings("unchecked")
        Map<String, Object> buffVal = (Map<String, Object>) snap.buffs().get(0).get("Value");
        check(Long.valueOf(1L).equals(buffVal.get("Level")), "permanent buff level=1");
        check(Long.valueOf(0L).equals(buffVal.get("ExpirationDate")),
            "permanent buff ExpirationDate=0");

        // 3. Normal (non-officer) member 102 triggers 0x5CBC expireGuildSkills
        var normalRes = SoloGuildProgress.expireGuildSkills(conn, 102L, "AetherVanguard", "", nowMs);
        check(normalRes.result() == 0, "normal member 0x5CBC succeeds");
        check(queryLong(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_DEF_01'") == 0L,
            "normal member 0x5CBC clears expired timed skill");
        check(queryLong(db, "SELECT buff_active FROM guild_skill_state WHERE guild_id=777 AND skill_id='GUILD_ATK_01'") == 1L,
            "normal member 0x5CBC preserves permanent skill");

        // Cross-guild and novice attempts are rejected
        check(SoloGuildProgress.expireGuildSkills(conn, 105L, "AetherVanguard", "", nowMs).result() != 0,
            "cross-guild 0x5CBC rejected");
        check(SoloGuildProgress.expireGuildSkills(conn, 104L, "NoviceGuild", "", nowMs).result() != 0,
            "novice guild 0x5CBC rejected");
      }
    }
  }

  private static void verifyGuildSyncWarAndCompetitionClampU31(Path dir) throws Exception {
    Path dbPath = dir.resolve("clamp-war-comp.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedFullGuildWorld(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS guild_comp_entry("
            + "season_key TEXT NOT NULL, guild_id INTEGER NOT NULL, "
            + "rating_point INTEGER NOT NULL, war_point INTEGER NOT NULL, "
            + "PRIMARY KEY(season_key, guild_id))");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member_weekly_war("
            + "week_key TEXT NOT NULL, guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "weekly_contribution_war_point INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(week_key, guild_id, character_id))");
        st.execute("INSERT INTO guild_comp_entry(season_key,guild_id,rating_point,war_point) VALUES('"
            + GuildCompetitionStore.DEFAULT_SEASON_KEY + "',777," + OVERFLOW_VALUE + "," + OVERFLOW_VALUE + ")");
        st.execute("INSERT INTO guild_member_weekly_war(week_key,guild_id,character_id,weekly_contribution_war_point,updated_at) VALUES('"
            + GuildRankStore.currentWeekKey() + "',777,101," + OVERFLOW_VALUE + ",1000)");
        st.execute("INSERT INTO guild_member_weekly_war(week_key,guild_id,character_id,weekly_contribution_war_point,updated_at) VALUES('"
            + GuildRankStore.currentWeekKey() + "',777,102,-500,1000)");
      }

      try (GameContext ctx = createContext(db, dir)) {
        Session master = new Session("clamp-101", null, Stage.GAME);
        master.characterId(101);
        master.account("acc_master");
        Packet infoPacket = GuildSync.info(ctx, master);
        Map<String, Object> decoded = GuildCodec.decode(21060, infoPacket.body()).values();
        @SuppressWarnings("unchecked")
        Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
        @SuppressWarnings("unchecked")
        Map<String, Object> comp = (Map<String, Object>) myGuild.get("GuildCompetition");
        long wireRating = ((Number) comp.get("RatingPoint")).longValue();
        long wireWar = ((Number) comp.get("WarPoint")).longValue();
        check(wireRating == Integer.MAX_VALUE,
            "GuildCompetition.RatingPoint clamped to Integer.MAX_VALUE, got " + wireRating);
        check(wireWar == Integer.MAX_VALUE,
            "GuildCompetition.WarPoint clamped to Integer.MAX_VALUE, got " + wireWar);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> members = (List<Map<String, Object>>) myGuild.get("MemberList");
        boolean checkedMaster = false;
        boolean checkedMember = false;
        for (Map<String, Object> entry : members) {
          @SuppressWarnings("unchecked")
          Map<String, Object> val = (Map<String, Object>) entry.get("Value");
          long wireWeeklyWar = ((Number) val.get("WeeklyContributionWarPoint")).longValue();
          if ("GuildMasterA".equals(val.get("PlayerId"))) {
            checkedMaster = true;
            check(wireWeeklyWar == Integer.MAX_VALUE,
                "WeeklyContributionWarPoint overflow clamped to Integer.MAX_VALUE, got " + wireWeeklyWar);
          } else if ("GuildMemberB".equals(val.get("PlayerId"))) {
            checkedMember = true;
            check(wireWeeklyWar == 0L,
                "WeeklyContributionWarPoint negative clamped to 0, got " + wireWeeklyWar);
          }
        }
        check(checkedMaster && checkedMember, "both members verified in MemberList");
      }
    }
  }

  private static void assertSingleGoldSync(
      List<Packet> outbound, String expectedName, long expectedNewGold, long expectedOldGold, String label) {
    List<Packet> golds = goldPackets(outbound);
    check(golds.size() == 1, label + " must emit exactly one 9317 gold sync packet, got " + golds.size());
    Map<String, Object> decoded = NativeScalarCodec.decode(golds.get(0));
    check(expectedName.equals(decoded.get("PlayerId")), label + " 9317 PlayerId mismatch: " + decoded);
    check(Long.valueOf(3L).equals(((Number) decoded.get("Type")).longValue()),
        label + " 9317 Type must be 3 (gold): " + decoded);
    check(Long.toString(expectedNewGold).equals(decoded.get("Value")),
        label + " 9317 Value must equal DB gold " + expectedNewGold + ", got " + decoded.get("Value"));
    check(Long.toString(expectedOldGold).equals(decoded.get("OldValue")),
        label + " 9317 OldValue must equal pre-debit gold " + expectedOldGold + ", got " + decoded.get("OldValue"));
  }

  private static List<Packet> goldPackets(List<Packet> packets) {
    return packets.stream().filter(p -> p.opcode() == OPCODE_GOLD_SYNC).toList();
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object raw;
    while ((raw = ch.readOutbound()) != null) {
      if (raw instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int len = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(buf.readableBytes(), Math.max(0, len - FrameCodec.HEADER_LEN));
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void seedGuildInfoXml(Path root) throws Exception {
    Path dbDir = root.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(dbDir.resolve("GuildInfo.xml"), """
        <Root><GuildInfo>
          <DefaultMaxGuildMember value="30"/>
          <CostToCreateGuild value="10000"/>
          <GuildCreatableLevel value="10"/>
          <MaxGuildIdLength value="24"/>
          <MaxPromotion value="128"/>
          <MaxApplicantCount value="30"/>
          <MaxNoticeTitle value="64"/>
          <MaxNoticeContent value="512"/>
          <NoviceGuild>
            <GuildId value="NOVICE_TEST"/>
            <MaxGuildMember value="100"/>
            <DefaultLevel value="1"/>
            <GuildName value="NoviceGuild"/>
            <GuildMasterName value="NoviceMaster"/>
            <NoticeTitle value="Welcome"/>
            <NoticeDesc value="WelcomeDesc"/>
          </NoviceGuild>
        </GuildInfo></Root>
        """);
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

  private static byte[] wstr(String... values) {
    PacketWriter w = new PacketWriter();
    for (String v : values) {
      w.bytes(RoleListBuilder.wstr(v));
    }
    return w.toByteArray();
  }

  private static Packet dispatchP12(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add);
    check(handled, "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    return replies.isEmpty() ? null : replies.get(0);
  }

  private static Map<String, Object> decode(int reqOpcode, Packet reply) {
    check(reply != null, "expected non-null reply for op=0x" + Integer.toHexString(reqOpcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(reqOpcode), reply.body());
  }

  private static long gold(Database db, long charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("GuildRuleFeeSyncAndClampRegression failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
