// 【模块职责】公会 Boss 六条线协议路由、开战互斥锁、分级领奖与 BossPoint 投影全链路离线回归。
// 【上游入口与下游输出】通过正式 P12WaveRouter -> P12SocialService -> GuildExpeditionService 及 GuildSync 验证。
// 【线程模型与不变量】独占临时 SQLite 库，测试完毕清理临时目录；绝不触碰线上存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会 Boss 门槛、锁租约或投影逻辑后运行本回归与既有五套回归。
package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildBossEndToEndRegression {
  private static final int TAG_SPAWN_INFOS = 8234;

  private GuildBossEndToEndRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-boss-e2e-");
    Path dbPath = dir.resolve("guild_boss_e2e.db");
    Path emptyDbPath = dir.resolve("guild_boss_empty.db");
    try {
      verifyOpcodeContracts();
      verifyReadOnlyOnEmptyDb(emptyDbPath);
      try (Database db = new Database(dbPath.toString())) {
        try {
          db.applySchema();
          seedGuildWorld(db);
          verifySummonGuardsAndSuccess(db);
          verifyInfosMutexAndTimeout(db);
          verifyBattleSettlementRewardsAndStage2(db);
          verifyGuildSyncBossPointProjection(db, dir);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      try (Database db = new Database(dbPath.toString())) {
        try {
          verifyCrossGuildWeeklyLockAndZeroContribution(db);
          verifySequentialUnlockAndAntiResummon(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      System.out.println("PASS: GuildBossEndToEndRegression");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyOpcodeContracts() {
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "SUPPORTED_OPCODES must remain 6");
    var bossOps = java.util.Set.of(
        GuildExpeditionService.OP_SUMMON_GUILD_BOSS,
        GuildExpeditionService.OP_START_BOSS_STAGE,
        GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS,
        GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE,
        GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO);
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.containsAll(bossOps),
        "ADVANCED_GUILD_OPCODES must contain all 6 guild boss opcodes");
    for (int op : GuildExpeditionService.ADVANCED_GUILD_OPCODES) {
      check(GuildExpeditionService.supports(op), "supports(0x" + Integer.toHexString(op) + ")");
    }
  }

  private static void verifyReadOnlyOnEmptyDb(Path emptyDbPath) throws Exception {
    try (Database db = new Database(emptyDbPath.toString())) {
      GuildDao guildDao = new GuildDao(db);
      check(guildDao.bossPoint(100L, 1L) == 0L, "empty db bossPoint returns 0L");
      check(!hasTable(db, "guild_boss_member_progress"), "bossPoint must not create tables");
      check(!hasTable(db, "guild_boss_spawn"), "boss_spawn must not be created on empty db");
      check(!hasTable(db, "guild_boss_cycle_progress"), "cycle_progress must not be created on empty db");
      check(!hasTable(db, "guild_boss_reward_claim_lock"), "reward_claim_lock must not be created on empty db");
    }
  }

  private static void seedGuildWorld(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO guild_rule VALUES"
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
      st.execute("INSERT INTO ClassInfo VALUES(1,1,'WARRIOR','','WARRIOR')");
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
      st.execute("INSERT INTO account(id,login) VALUES(1,'acc_master'),(2,'acc_member'),(3,'acc_novice'),(4,'acc_outsider'),(5,'acc_zero'),(6,'acc_guildb')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES"
          + "(101,1,0,'GuildMasterA',1,70,0,500000,10),"
          + "(102,2,0,'GuildMemberB',1,70,0,500000,10),"
          + "(103,3,0,'NoviceLeader',1,20,0,500000,10),"
          + "(104,4,0,'OutsiderD',1,70,0,500000,10),"
          + "(105,5,0,'ZeroContribC',1,70,0,500000,10),"
          + "(106,6,0,'GuildMasterB',1,70,0,1000000,10)");
      st.execute("INSERT INTO character_protocol_identity VALUES(101,10001),(102,10002),(103,10003),(104,10004),(105,10005),(106,10006)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
          + "(777,'AetherVanguard',101,1,30,0),"
          + "(778,'NoviceGuild',103,5,100,1),"
          + "(779,'CrimsonOrder',106,4,30,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(101,777,'MASTER',1000),(102,777,'NORMAL',1001),(105,777,'NORMAL',1001),"
          + "(103,778,'MASTER',1002),(106,779,'MASTER',1003)");
    }
  }

  private static void verifySummonGuardsAndSuccess(Database db) throws Exception {
    Session master = session(101, "acc_master");
    Session member = session(102, "acc_member");
    Session novice = session(103, "acc_novice");
    Session outsider = session(104, "acc_outsider");

    // 1. Outsider rejected
    Map<String, Object> outReply = dispatchDecode(db, outsider, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) outReply.get("Result")).intValue() == 1, "outsider summon rejected");
    check(gold(db, 104) == 500_000L, "outsider gold unchanged");

    // 2. Novice guild rejected
    Map<String, Object> novReply = dispatchDecode(db, novice, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) novReply.get("Result")).intValue() == 2, "novice guild summon rejected");
    check(gold(db, 103) == 500_000L, "novice gold unchanged");

    // 3. Normal member rejected
    Map<String, Object> normReply = dispatchDecode(db, member, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) normReply.get("Result")).intValue() == 5, "normal member summon rejected");
    check(gold(db, 102) == 500_000L, "normal member gold unchanged");

    // 4. Low-level guild (level 1 < stage 1 min level 2) rejected
    Map<String, Object> lowLvlReply = dispatchDecode(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) lowLvlReply.get("Result")).intValue() == 3, "low-level guild summon rejected");
    check(gold(db, 101) == 500_000L, "master gold unchanged on low guild level");

    // 5. Upgrade guild to level 2, test insufficient gold rejection
    exec(db, "UPDATE game_guild SET level=2 WHERE id=777");
    exec(db, "UPDATE game_character SET gold=50000 WHERE id=101");
    Map<String, Object> poorReply = dispatchDecode(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) poorReply.get("Result")).intValue() == 4, "insufficient gold summon rejected");
    check(gold(db, 101) == 50_000L, "insufficient gold unchanged");

    // 6. Fund master and summon stage 1 -> succeeds
    exec(db, "UPDATE game_character SET gold=500000 WHERE id=101");
    Map<String, Object> okReply = dispatchDecode(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) okReply.get("Result")).intValue() == 0, "eligible master summon succeeds");
    check(gold(db, 101) == 400_000L, "stage 1 summon cost 100000 debited");

    // Verify OidGuild override is real guildId (777), NOT characterId (101)
    Map<String, Object> directOverrides = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(
        new P12WaveStateDao(db), 101, master,
        new Packet(GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]), directOverrides);
    check(Long.valueOf(777L).equals(directOverrides.get("OidGuild")), "OidGuild must be real guildId 777");

    // 7. Duplicate summon while active rejected
    Map<String, Object> dupReply = dispatchDecode(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) dupReply.get("Result")).intValue() == 6, "duplicate active summon rejected");
    check(gold(db, 101) == 400_000L, "gold unchanged on duplicate summon");
  }

  private static void verifyInfosMutexAndTimeout(Database db) throws Exception {
    Session master = session(101, "acc_master");
    Session member = session(102, "acc_member");

    // 0x9186 returns non-empty SpawnInfos and empty PlayingPlayerId
    Packet infoPkt = dispatchRaw(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]);
    DecodedBossInfos infos = decodeBossInfos(infoPkt.body());
    check(infos.result() == 0, "0x9186 Result=0");
    check(infos.playingPlayerId().isEmpty(), "0x9186 PlayingPlayerId empty before start");
    check(infos.spawnCount() == 1 && infos.stageLevel() == 1
        && "GuildBoss_Stage01".equals(infos.bossId())
        && infos.maxHp() == 1_000_000L && infos.remainingHp() == 1_000_000L,
        "0x9186 SpawnInfos decoded accurately");

    // Member A checks 0x99F7 -> Startable=true, then starts 0x1F32
    Map<String, Object> startableA = dispatchDecode(db, master, GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE, new byte[0]);
    check(Boolean.TRUE.equals(startableA.get("Startable")), "Member A Startable=true");
    dispatchNoReply(db, master, GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0]);

    DecodedBossInfos afterStartA = decodeBossInfos(
        dispatchRaw(db, member, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check("GuildMasterA".equals(afterStartA.playingPlayerId()), "PlayingPlayerId set to GuildMasterA");

    // Member B checks 0x99F7 -> Startable=false, and 0x1F32 cannot overwrite PlayingPlayerId
    Map<String, Object> startableB = dispatchDecode(db, member, GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE, new byte[0]);
    check(Boolean.FALSE.equals(startableB.get("Startable")), "Member B Startable=false while A locked");
    dispatchNoReply(db, member, GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0]);

    DecodedBossInfos afterContendB = decodeBossInfos(
        dispatchRaw(db, member, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check("GuildMasterA".equals(afterContendB.playingPlayerId()), "Member B could not overwrite PlayingPlayerId");

    // Simulate lock expiration -> 0x9186 cleans expired lock, Member B can enter
    exec(db, "UPDATE guild_boss_spawn SET lock_expires_at=1 WHERE guild_id=777");
    DecodedBossInfos afterExpire = decodeBossInfos(
        dispatchRaw(db, member, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check(afterExpire.playingPlayerId().isEmpty(), "expired lock cleaned by 0x9186");

    Map<String, Object> startableBAfterExpire =
        dispatchDecode(db, member, GuildExpeditionService.OP_IS_BOSS_STAGE_STARTABLE, new byte[0]);
    check(Boolean.TRUE.equals(startableBAfterExpire.get("Startable")), "Member B Startable=true after expire");
    dispatchNoReply(db, member, GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0]);

    DecodedBossInfos afterStartB = decodeBossInfos(
        dispatchRaw(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check("GuildMemberB".equals(afterStartB.playingPlayerId()), "Member B acquired lock after expire");
  }

  private static void verifyBattleSettlementRewardsAndStage2(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session master = session(101, "acc_master");
    Session member = session(102, "acc_member");
    long now = System.currentTimeMillis();

    // Member B deals 500,000 damage (partial) -> releases lock, earns 50 BossPoint
    var part = GuildExpeditionService.recordGuildBossBattleResult(dao, 777, 102, 500_000L, now);
    check(!part.defeated() && part.remainingHp() == 500_000L && part.bossPointDelta() == 50L,
        "partial battle settlement updates HP and BossPoint");

    // Member A enters and finishes boss (500,000 damage) -> defeated, earns 50 + 100 = 150 BossPoint
    dispatchNoReply(db, master, GuildExpeditionService.OP_START_BOSS_STAGE, new byte[0]);
    var kill = GuildExpeditionService.recordGuildBossBattleResult(dao, 777, 101, 500_000L, now + 1000L);
    check(kill.defeated() && kill.remainingHp() == 0L && kill.bossPointDelta() == 150L,
        "kill settlement marks defeated and awards clear BossPoint");

    // Query 0xF67E for Member A
    Map<String, Object> rewardInfoA = dispatchDecode(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]);
    check(Long.valueOf(0L).equals(rewardInfoA.get("RewardedLevel")), "RewardedLevel=0 before claim");
    check(Long.valueOf(150L).equals(rewardInfoA.get("BossPoint")), "BossPoint=150 for A");
    check(Long.valueOf(1L).equals(rewardInfoA.get("HighestClearedStageLevel")), "HighestClearedStageLevel=1");
    check(Boolean.FALSE.equals(rewardInfoA.get("LastRewardReacquisitionable")), "LastRewardReacquisitionable=false");

    // Claim stage 1 reward via 0x8C54 -> gold +20000, dia unchanged
    long goldBeforeClaim = gold(db, 101);
    long diaBeforeClaim = dia(db, 101);
    dispatchNoReply(db, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    check(gold(db, 101) == goldBeforeClaim + 20_000L, "stage 1 reward gold credited");
    check(dia(db, 101) == diaBeforeClaim, "no extra diamonds minted");

    Map<String, Object> rewardInfoAfter = dispatchDecode(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]);
    check(Long.valueOf(1L).equals(rewardInfoAfter.get("RewardedLevel")), "RewardedLevel=1 after claim");

    // Second claim is idempotent (no duplicate reward)
    dispatchNoReply(db, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    check(gold(db, 101) == goldBeforeClaim + 20_000L, "duplicate claim does not grant gold");

    // Uncleared stage 2 claim rejected
    byte[] reqStage2 = new PacketWriter().u32(2).toByteArray();
    dispatchNoReply(db, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS, reqStage2);
    check(gold(db, 101) == goldBeforeClaim + 20_000L, "uncleared stage 2 claim rejected");

    // Teammate B also sees HighestClearedStageLevel=1 and BossPoint=50
    Map<String, Object> rewardInfoB = dispatchDecode(db, member, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]);
    check(Long.valueOf(50L).equals(rewardInfoB.get("BossPoint")), "BossPoint=50 for B");
    check(Long.valueOf(1L).equals(rewardInfoB.get("HighestClearedStageLevel")), "B sees cleared stage 1");

    // Upgrade guild to level 4 and summon stage 2
    exec(db, "UPDATE game_guild SET level=4 WHERE id=777");
    Map<String, Object> stage2Summon = dispatchDecode(db, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) stage2Summon.get("Result")).intValue() == 0, "stage 2 summon succeeds after stage 1 clear");
    DecodedBossInfos stage2Infos = decodeBossInfos(
        dispatchRaw(db, master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check(stage2Infos.stageLevel() == 2 && "GuildBoss_Stage02".equals(stage2Infos.bossId()),
        "stage 2 active boss reflected in 0x9186");
  }

  private static void verifyGuildSyncBossPointProjection(Database db, Path dir) throws Exception {
    GuildDao guildDao = new GuildDao(db);
    check(guildDao.bossPoint(777L, 101L) == 150L, "GuildDao.bossPoint returns 150L for A");
    check(guildDao.bossPoint(777L, 102L) == 50L, "GuildDao.bossPoint returns 50L for B");

    Path resCandidate = Path.of("resource-minimal");
    String resRoot = (Files.isDirectory(resCandidate) ? resCandidate : dir).toAbsolutePath().toString();
    ServerConfig config = new ServerConfig("127.0.0.1", 39138, 39136, 39135, db.file().toString(),
        resRoot, ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (GameContext ctx = new GameContext(
        config, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resRoot))) {
      List<GuildDao.Member> members = guildDao.members(777L);
      check(members.size() == 3, "three guild members loaded");
      for (GuildDao.Member m : members) {
        Map<String, Object> projected = GuildSync.member(ctx, m);
        long expected = m.character() == 101L ? 150L : (m.character() == 102L ? 50L : 0L);
        check(Long.valueOf(expected).equals(projected.get("BossPoint")),
            "GuildSync.member projects real BossPoint=" + expected + " for char " + m.character());
      }

      Session master = session(101, "acc_master");
      Packet infoPacket = GuildSync.info(ctx, master);
      check(infoPacket.opcode() == 21060, "GuildSync.info emits opcode 21060");
      Map<String, Object> decoded = GuildCodec.decode(21060, infoPacket.body()).values();
      @SuppressWarnings("unchecked")
      Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> memberList = (List<Map<String, Object>>) myGuild.get("MemberList");
      check(memberList.size() == 3, "GuildSync.info MemberList has 3 members");
      for (Map<String, Object> entry : memberList) {
        @SuppressWarnings("unchecked")
        Map<String, Object> val = (Map<String, Object>) entry.get("Value");
        String playerId = (String) val.get("PlayerId");
        long bossPoint = ((Number) val.get("BossPoint")).longValue();
        long expected = "GuildMasterA".equals(playerId) ? 150L
            : ("GuildMemberB".equals(playerId) ? 50L : 0L);
        check(bossPoint == expected, "GuildSync.info wire BossPoint matches DB for " + playerId);
      }
    }
  }

  private static void verifyCrossGuildWeeklyLockAndZeroContribution(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Session zeroMember = session(105, "acc_zero");
    Session hopper = session(101, "acc_master");
    Session masterB = session(106, "acc_guildb");
    long now = System.currentTimeMillis();

    // 1. Zero-contribution member (105) in guild 777 did not inherit stage 1 clear and cannot claim reward
    Map<String, Object> zeroInfo =
        dispatchDecode(db, zeroMember, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]);
    check(Long.valueOf(0L).equals(zeroInfo.get("BossPoint")), "zero-contrib member BossPoint == 0");
    check(Long.valueOf(0L).equals(zeroInfo.get("HighestClearedStageLevel")),
        "zero-contrib member does not inherit HighestClearedStageLevel");
    long zeroGoldBefore = gold(db, 105);
    dispatchNoReply(db, zeroMember, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    check(gold(db, 105) == zeroGoldBefore, "zero-contrib member cannot claim guild boss reward");

    // 2. Player 101 (already claimed stage 1 in guild 777) hops to guild 779
    exec(db, "UPDATE guild_member SET guild_id=779, grade='NORMAL' WHERE character_id=101");

    // Guild 779 summons and clears stage 1 with Player 101 participating
    Map<String, Object> bSummon1 =
        dispatchDecode(db, masterB, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) bSummon1.get("Result")).intValue() == 0, "Guild 779 summons stage 1");
    var bKill1 = GuildExpeditionService.recordGuildBossBattleResult(dao, 779, 101, 1_000_000L, now + 2000L);
    check(bKill1.defeated(), "Guild 779 stage 1 cleared by hopper");

    // Hopper sees RewardedLevel == 1 from character-level weekly lock and cannot re-claim stage 1
    Map<String, Object> hopperInfo1 =
        dispatchDecode(db, hopper, GuildExpeditionService.OP_GET_GUILD_BOSS_REWARD_INFO, new byte[0]);
    check(Long.valueOf(1L).equals(hopperInfo1.get("RewardedLevel")),
        "hopper RewardedLevel reflects cross-guild weekly lock == 1");
    long hopperGoldBefore = gold(db, 101);
    dispatchNoReply(db, hopper, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    dispatchNoReply(db, hopper, GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        new PacketWriter().u32(1).toByteArray());
    check(gold(db, 101) == hopperGoldBefore,
        "hopper cannot re-claim stage 1 reward in Guild 779 within same week");

    // 3. Guild 779 summons and clears stage 2 -> hopper can claim ONLY stage 2 delta reward (+40,000 gold)
    Map<String, Object> bSummon2 =
        dispatchDecode(db, masterB, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) bSummon2.get("Result")).intValue() == 0, "Guild 779 summons stage 2");
    var bKill2 = GuildExpeditionService.recordGuildBossBattleResult(dao, 779, 101, 2_500_000L, now + 3000L);
    check(bKill2.defeated(), "Guild 779 stage 2 cleared by hopper");

    dispatchNoReply(db, hopper, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    check(gold(db, 101) == hopperGoldBefore + 40_000L,
        "hopper claims only higher stage 2 reward (+40,000 gold)");

    // Re-claiming stage 2 is blocked
    dispatchNoReply(db, hopper, GuildExpeditionService.OP_REWARD_GUILD_BOSS, new byte[0]);
    check(gold(db, 101) == hopperGoldBefore + 40_000L,
        "hopper cannot re-claim stage 2 reward");

    // Verify per-stage cross-guild claim lock table recorded both stage 1 (guild 777) and stage 2 (guild 779)
    check(queryLong(db,
        "SELECT COUNT(*) FROM guild_boss_reward_claim_lock WHERE character_id=101 AND stage_level=1 AND guild_id=777") == 1L,
        "claim lock recorded for character 101 stage 1 in guild 777");
    check(queryLong(db,
        "SELECT COUNT(*) FROM guild_boss_reward_claim_lock WHERE character_id=101 AND stage_level=2 AND guild_id=779") == 1L,
        "claim lock recorded for character 101 stage 2 in guild 779");
  }

  private static void verifySequentialUnlockAndAntiResummon(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    exec(db, "INSERT INTO account(id,login) VALUES(7,'acc_lv10')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) "
        + "VALUES(107,7,0,'GuildMasterLv10',1,70,0,2000000,10)");
    exec(db, "INSERT INTO character_protocol_identity VALUES(107,10007)");
    exec(db, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
        + "VALUES(780,'ObsidianCitadel',107,10,30,0)");
    exec(db, "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) "
        + "VALUES(107,780,'MASTER',1004)");

    Session lv10Master = session(107, "acc_lv10");
    byte[] reqStage1 = new PacketWriter().u32(1).toByteArray();
    byte[] reqStage2 = new PacketWriter().u32(2).toByteArray();
    byte[] reqStage3 = new PacketWriter().u32(3).toByteArray();
    byte[] reqStage5 = new PacketWriter().u32(5).toByteArray();

    // 1. Level-10 guild before clearing stage 1 cannot skip directly to stage 5
    long goldStart = gold(db, 107);
    Map<String, Object> skipStage5 =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage5);
    check(((Number) skipStage5.get("Result")).intValue() == 6,
        "skipping directly to stage 5 before clearing stage 1 is rejected");
    check(gold(db, 107) == goldStart, "officer gold unchanged when stage 5 skip is rejected");
    check(queryLong(db,
        "SELECT COUNT(*) FROM guild_boss_spawn WHERE guild_id=780 AND state='ACTIVE'") == 0L,
        "no active stage 5 boss spawned on rejected skip");

    // 2. Summon and clear stage 1
    Map<String, Object> summon1 =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage1);
    check(((Number) summon1.get("Result")).intValue() == 0, "stage 1 summon succeeds");
    long goldAfterStage1 = gold(db, 107);
    check(goldAfterStage1 == goldStart - 100_000L, "stage 1 summon debits 100000 gold");
    var kill1 = GuildExpeditionService.recordGuildBossBattleResult(
        dao, 780, 107, 1_000_000L, System.currentTimeMillis());
    check(kill1.defeated(), "guild 780 stage 1 defeated");

    // 3. Same-cycle re-summon of cleared stage 1 is rejected without charging gold
    Map<String, Object> resummon1 =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage1);
    check(((Number) resummon1.get("Result")).intValue() == 6,
        "same-cycle re-summon of cleared stage 1 is rejected");
    check(gold(db, 107) == goldAfterStage1, "gold unchanged on rejected stage 1 re-summon");

    // 4. Skipping stage 2 to summon stage 3 is also rejected
    Map<String, Object> skipStage3 =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage3);
    check(((Number) skipStage3.get("Result")).intValue() == 6,
        "skipping stage 2 to stage 3 is rejected");
    check(gold(db, 107) == goldAfterStage1, "gold unchanged on rejected stage 3 skip");

    // 5. Explicit stage 2 summon succeeds and spawns GuildBoss_Stage02
    Map<String, Object> summon2 =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage2);
    check(((Number) summon2.get("Result")).intValue() == 0, "explicit stage 2 summon succeeds");
    check(gold(db, 107) == goldAfterStage1 - 200_000L, "stage 2 summon debits 200000 gold");
    DecodedBossInfos stage2Infos = decodeBossInfos(
        dispatchRaw(db, lv10Master, GuildExpeditionService.OP_GET_GUILD_BOSS_INFOS, new byte[0]).body());
    check(stage2Infos.stageLevel() == 2 && "GuildBoss_Stage02".equals(stage2Infos.bossId()),
        "explicit stage 2 active boss reflected in 0x9186");

    // 6. After clearing all 5 stages in this cycle, further summons (parameterless or explicit) are rejected
    var kill2 = GuildExpeditionService.recordGuildBossBattleResult(
        dao, 780, 107, 2_500_000L, System.currentTimeMillis());
    check(kill2.defeated(), "guild 780 stage 2 defeated");
    exec(db, "UPDATE guild_boss_cycle_progress SET highest_cleared_stage=5 WHERE guild_id=780");
    long goldAfterAllClear = gold(db, 107);
    Map<String, Object> afterAllClearAuto =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(((Number) afterAllClearAuto.get("Result")).intValue() == 6,
        "parameterless summon rejected after clearing all 5 stages in cycle");
    Map<String, Object> afterAllClearExplicit =
        dispatchDecode(db, lv10Master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, reqStage1);
    check(((Number) afterAllClearExplicit.get("Result")).intValue() == 6,
        "explicit stage 1 summon rejected after clearing all 5 stages in cycle");
    check(gold(db, 107) == goldAfterAllClear, "gold unchanged after all-clear summon rejections");
  }

  private record DecodedBossInfos(
      int result, String playingPlayerId, int spawnCount,
      int stageLevel, String bossId, long maxHp, long remainingHp, long spawnedAt) {}

  private static DecodedBossInfos decodeBossInfos(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    String playing = readWideString(r);
    int arrayTag = r.u16();
    int arrayType = r.u16();
    check(arrayTag == TAG_SPAWN_INFOS && arrayType == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "SpawnInfos container header matches schema");
    int count = (int) r.u32();
    int stageLevel = 0;
    String bossId = "";
    long maxHp = 0L;
    long remHp = 0L;
    long spawnedAt = 0L;
    for (int i = 0; i < count; i++) {
      int itemTag = r.u16();
      int elemType = r.u16();
      check(itemTag == P12BinaryWireCodec.itemTag16(i)
          && elemType == GuildExpeditionService.SPAWN_INFO_TYPE16,
          "SpawnInfos item header matches");
      stageLevel = (int) r.u32();
      bossId = readWideString(r);
      maxHp = r.u64();
      remHp = r.u64();
      spawnedAt = r.u64();
    }
    check(r.remaining() == 0, "0xB5B2 decoded with 0 unread bytes");
    return new DecodedBossInfos(result, playing, count, stageLevel, bossId, maxHp, remHp, spawnedAt);
  }

  private static String readWideString(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Map<String, Object> dispatchDecode(Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, session, opcode, body);
    var schema = P12BinaryWireCodec.route(opcode);
    check(reply.opcode() == schema.s2cOpcode(), "reply opcode matches schema");
    return P12BinaryWireCodec.decodeReply(schema, reply.body());
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add), "dispatch handled");
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return replies.get(0);
  }

  private static void dispatchNoReply(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add), "dispatch handled");
    P12WaveRouter.flushBatchEngine(db);
    check(replies.isEmpty(), "stateful_ack emits no direct reply");
  }

  private static Session session(int characterId, String account) {
    Session s = new Session("gb-test-" + characterId, null, Stage.GAME);
    s.characterId(characterId);
    s.account(account);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long gold(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId);
  }

  private static long dia(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT dia FROM game_character WHERE id=" + charId);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static boolean hasTable(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("GuildBossEndToEndRegression failed: " + message);
    }
  }
}
