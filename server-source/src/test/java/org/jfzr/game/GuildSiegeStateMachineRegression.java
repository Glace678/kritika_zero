// 【模块职责】离线回归验证公会攻城 6 条协议的状态机、领奖幂等账本、权限门槛与 GuildSync 快照回写。
// 【上游入口与下游输出】直接调用 P12WaveRouter、GuildExpeditionService 与 GuildSync，验证 SQLite 持久化与原生线协议往返。
// 【线程模型与不变量】每次运行使用全新临时 SQLite 库，验证只读查询不建表、重复领奖不增额且零钻石越权发放。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动攻城协议或快照映射后运行本回归及 PhaseEPvpRaidRegression、P12AllWavesRegression。
package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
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
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSiegeStateMachineRegression {
  private GuildSiegeStateMachineRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-siege-regression-");
    try {
      testOpcodeRegistrationAndReadOnlyEmptyDb(dir);
      testFullSiegeLifecycleAndSync(dir);
      testAuthorizationAndLevelGuards(dir);
      System.out.println("PASS: GuildSiegeStateMachineRegression (all suites passed)");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testOpcodeRegistrationAndReadOnlyEmptyDb(Path dir) throws Exception {
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6, "SUPPORTED_OPCODES remains 6");
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.size() == 6, "ADVANCED_GUILD_OPCODES is 6");
    for (int op : GuildExpeditionService.ADVANCED_GUILD_OPCODES) {
      check(GuildExpeditionService.supports(op), "supports advanced opcode 0x" + Integer.toHexString(op));
    }

    Path emptyDbPath = dir.resolve("empty_readonly.db");
    try (Database db = new Database(emptyDbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Object> ov = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(
          dao, 101, null, new Packet(GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY, new byte[0]), ov);
      check(Long.valueOf(0L).equals(ov.get("OidGuild")), "empty DB GetSiegeEntry OidGuild is 0");
      check(ov.get("RedTeamList") instanceof P12BinaryWireCodec.ContainerPayload p && p.mapEntries().isEmpty(),
          "empty DB RedTeamList empty");
      check(ov.get("BlueTeamList") instanceof P12BinaryWireCodec.ContainerPayload p && p.mapEntries().isEmpty(),
          "empty DB BlueTeamList empty");
      check(ov.get("History") instanceof P12BinaryWireCodec.ContainerPayload p && p.mapEntries().isEmpty(),
          "empty DB History empty");
      check(Float.valueOf(0.0F).equals(ov.get("ElapsedCurrentStepSeconds")),
          "empty DB ElapsedCurrentStepSeconds is 0");

      GuildExpeditionService.GuildSiegeSnapshot gSnap =
          GuildExpeditionService.readGuildSiegeSnapshot(db, 10L);
      GuildExpeditionService.MemberSiegeSnapshot mSnap =
          GuildExpeditionService.readMemberSiegeSnapshot(db, 10L, 101L);
      check(gSnap.point() == 0L && gSnap.occupiedZones().isEmpty(), "empty guild snapshot zeroed");
      check(mSnap.siegeCoin() == 0L && mSnap.receivedRewards().isEmpty(), "empty member snapshot zeroed");

      long siegeTableCount = queryLong(
          db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'guild_siege_%'");
      check(siegeTableCount == 0L, "read-only queries create zero guild_siege tables");
    }
  }

  @SuppressWarnings("unchecked")
  private static void testFullSiegeLifecycleAndSync(Path dir) throws Exception {
    Path dbPath = dir.resolve("siege_lifecycle.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedGuildFixtures(dir, db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session masterSession = makeSession(1, "master_acc");
      Session managerSession = makeSession(2, "manager_acc");
      Session memberSession = makeSession(3, "member_acc");
      try {
        // 1. BidSiege (0x5069 -> 0x7413) via P12WaveRouter (proves P12SocialService auto-delegation)
        byte[] bidBody = new PacketWriter().u32(7L).u32(2500L).toByteArray();
        List<Packet> bidReplies = new ArrayList<>();
        check(P12WaveRouter.dispatch(
            db, masterSession, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, bidBody), bidReplies::add),
            "BidSiege dispatched");
        P12WaveRouter.flushBatchEngine(db);
        check(bidReplies.size() == 1 && bidReplies.get(0).opcode() == 0x7413, "BidSiege S2C 0x7413");
        Map<String, Object> bidDecoded = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_BID_SIEGE), bidReplies.get(0).body());
        check(Long.valueOf(0L).equals(bidDecoded.get("Result")), "BidSiege Result == 0");
        check(queryLong(db, "SELECT bid_point FROM guild_siege_bid WHERE zone_id=7 AND guild_id=100") == 2500L,
            "BidSiege persisted 2500");

        // Rival guild bids lower on zone 7 so GetSiegeEntry has both RedTeamList and BlueTeamList
        byte[] rivalBid = new PacketWriter().u32(7L).u32(1800L).toByteArray();
        Map<String, Object> rivalOv = new LinkedHashMap<>();
        GuildExpeditionService.handlePacket(
            dao, 4, null, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, rivalBid), rivalOv);
        check(Integer.valueOf(0).equals(rivalOv.get("Result"))
            && Long.valueOf(200L).equals(rivalOv.get("OidGuild")), "rival guild bid persisted with real OidGuild");

        // 2. BanSiegeSkills (0xE0A1 -> stateful_ack) by MANAGER
        byte[] banBody = RoleListBuilder.wstr("1001,2002,3003");
        List<Packet> banReplies = new ArrayList<>();
        check(P12WaveRouter.dispatch(
            db, managerSession, new Packet(GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS, banBody), banReplies::add),
            "BanSiegeSkills dispatched");
        P12WaveRouter.flushBatchEngine(db);
        check(banReplies.isEmpty(), "BanSiegeSkills is stateful_ack");
        check("1001,2002,3003".equals(queryStr(db, "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=100")),
            "BanSiegeSkills persisted skill_list");

        // 3. Occupy zone 7 + battle win stats, then query GetSiegeEntry (0x5414 -> 0xB92C)
        GuildExpeditionService.occupySiegeZone(dao, 7, 100, 1735500000L);
        GuildExpeditionService.recordSiegeBattleResult(dao, 100, true, false, 300);
        Map<String, Object> entryOv = new LinkedHashMap<>();
        GuildExpeditionService.handlePacket(
            dao, 1, masterSession,
            new Packet(GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY, new PacketWriter().u32(7L).toByteArray()),
            entryOv);
        check(Long.valueOf(100L).equals(entryOv.get("OidGuild")), "GetSiegeEntry uses real guild_id 100");
        check(((P12BinaryWireCodec.ContainerPayload) entryOv.get("RedTeamList")).mapEntries().size() == 1,
            "RedTeamList has top bidder");
        check(((P12BinaryWireCodec.ContainerPayload) entryOv.get("BlueTeamList")).mapEntries().size() == 1,
            "BlueTeamList has second bidder");
        check(((P12BinaryWireCodec.ContainerPayload) entryOv.get("History")).mapEntries().size() == 1,
            "History has zone 7 record");
        check(((Float) entryOv.get("ElapsedCurrentStepSeconds")) >= 0.0F, "ElapsedCurrentStepSeconds non-negative");

        // 4. DonateSiegePoint_ (0xC7BD -> 0x4BEA) by regular member (char 3)
        byte[] donateBody = new PacketWriter().u32(150L).toByteArray();
        List<Packet> donateReplies = new ArrayList<>();
        check(P12WaveRouter.dispatch(
            db, memberSession, new Packet(GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT, donateBody), donateReplies::add),
            "DonateSiegePoint_ dispatched");
        P12WaveRouter.flushBatchEngine(db);
        check(donateReplies.size() == 1 && donateReplies.get(0).opcode() == 0x4BEA, "DonateSiegePoint_ S2C 0x4BEA");
        Map<String, Object> donateDecoded = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT), donateReplies.get(0).body());
        check(Long.valueOf(0L).equals(donateDecoded.get("Result")), "DonateSiegePoint_ Result == 0");

        // 5. ReceiveSiegeReward (0x021F -> 0xFE2F): rejected before attendance, succeeds once after attendance, idempotent on 2nd call
        byte[] rewardBody = new PacketWriter().u32(7L).toByteArray();
        Map<String, Object> unAttendedOv = new LinkedHashMap<>();
        GuildExpeditionService.handlePacket(
            dao, 3, memberSession, new Packet(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD, rewardBody), unAttendedOv);
        check(Integer.valueOf(GuildExpeditionService.SIEGE_RESULT_NOT_ATTENDED).equals(unAttendedOv.get("Result")),
            "unattended member cannot claim siege reward");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim") == 0L, "no claim row on rejection");

        GuildExpeditionService.recordSiegeAttendance(dao, 100, 3, 7, 1735500100L);
        List<Packet> rewardReplies1 = new ArrayList<>();
        check(P12WaveRouter.dispatch(
            db, memberSession, new Packet(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD, rewardBody), rewardReplies1::add),
            "ReceiveSiegeReward first call dispatched");
        P12WaveRouter.flushBatchEngine(db);
        check(rewardReplies1.size() == 1 && rewardReplies1.get(0).opcode() == 0xFE2F, "ReceiveSiegeReward S2C 0xFE2F");
        Map<String, Object> rewardDecoded1 = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD), rewardReplies1.get(0).body());
        check(Long.valueOf(0L).equals(rewardDecoded1.get("Result")), "first ReceiveSiegeReward succeeds");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim WHERE character_id=3 AND zone_id=7") == 1L,
            "claim lock inserted once");
        long coinsAfterFirst = queryLong(
            db, "SELECT siege_coin FROM guild_siege_member_progress WHERE guild_id=100 AND character_id=3");
        check(coinsAfterFirst == 150L + GuildExpeditionService.SIEGE_REWARD_COINS,
            "siege_coin reflects donation + single reward");

        // Second claim in same cycle+zone must be rejected with ALREADY_CLAIMED and zero extra coins
        List<Packet> rewardReplies2 = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, memberSession, new Packet(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD, rewardBody), rewardReplies2::add);
        P12WaveRouter.flushBatchEngine(db);
        Map<String, Object> rewardDecoded2 = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD), rewardReplies2.get(0).body());
        check(Long.valueOf(GuildExpeditionService.SIEGE_RESULT_ALREADY_CLAIMED).equals(rewardDecoded2.get("Result")),
            "duplicate ReceiveSiegeReward rejected with ALREADY_CLAIMED");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim WHERE character_id=3 AND zone_id=7") == 1L,
            "claim ledger count unchanged after duplicate");
        check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE guild_id=100 AND character_id=3")
            == coinsAfterFirst, "siege_coin unchanged after duplicate claim");

        // 6. Verify GuildSync.guild(...) and GuildSync.member(...) + GuildCodec.encode(21060) round-trip
        ServerConfig cfg = new ServerConfig(
            "127.0.0.1", 39238, 39236, 39235, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK", "127.0.0.1", "INFO",
            false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
            org.jfzr.balance.SoloBalance.VANILLA);
        GameContext ctx = new GameContext(
            cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()));
        try {
          GuildDao guildDao = new GuildDao(db);
          GuildDao.Guild guild100 = guildDao.find(100L, "");
          Map<String, Object> guildSnap = GuildSync.guild(ctx, guild100);
          Map<String, Object> siegeMap = (Map<String, Object>) guildSnap.get("Siege");
          check(Long.valueOf(450L).equals(siegeMap.get("Point")), "GuildSync Siege.Point == 450");
          check(Long.valueOf(1L).equals(siegeMap.get("AttackWinCount")), "GuildSync Siege.AttackWinCount == 1");
          check(Long.valueOf(150L).equals(siegeMap.get("WeeklyDonateWarPoint")),
              "GuildSync Siege.WeeklyDonateWarPoint == 150");
          List<Map<String, Object>> zones = (List<Map<String, Object>>) guildSnap.get("HasSiegeZones");
          check(zones.size() == 1 && "7".equals(zones.get(0).get("Value")), "GuildSync HasSiegeZones contains 7");

          GuildDao.Member member3 = guildDao.members(100L).stream()
              .filter(m -> m.character() == 3L).findFirst().orElseThrow();
          Map<String, Object> memberSnap = GuildSync.member(ctx, member3);
          check(Long.valueOf(150L).equals(memberSnap.get("WeeklyDonateCoinForSiege")),
              "GuildSync member WeeklyDonateCoinForSiege == 150");
          check(Long.valueOf(150L).equals(memberSnap.get("TotalSiegePoint")),
              "GuildSync member TotalSiegePoint == 150");
          check(Long.valueOf(coinsAfterFirst).equals(memberSnap.get("SiegeCoin")),
              "GuildSync member SiegeCoin matches persisted");
          List<Map<String, Object>> received = (List<Map<String, Object>>) memberSnap.get("ReceivedSiegeReward");
          List<Map<String, Object>> attended = (List<Map<String, Object>>) memberSnap.get("AttendedSiege");
          check(received.size() == 1 && Long.valueOf(7L).equals(received.get(0).get("Key")),
              "GuildSync member ReceivedSiegeReward contains zone 7");
          check(attended.size() == 1 && Long.valueOf(7L).equals(attended.get(0).get("Key")),
              "GuildSync member AttendedSiege contains zone 7");

          // Verify native GuildCodec wire round-trip (21060 MyGuildInfo) succeeds without error
          Packet infoPacket = GuildSync.packet(21060, GuildSync.m("Result", 0L, "MyGuild", guildSnap));
          check(infoPacket.bodyLength() > 0 && GuildCodec.decode(21060, infoPacket.body()) != null,
              "GuildSync 21060 wire round-trip succeeded");

          // 7. WithdrawSiegeZone (0x47C9 -> 0x9D6C): empty payload rejected, valid payload succeeds
          Map<String, Object> emptyWithdraw = new LinkedHashMap<>();
          GuildExpeditionService.handlePacket(
              dao, 1, masterSession, new Packet(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, new byte[0]), emptyWithdraw);
          check(emptyWithdraw.get("Result") instanceof String r
              && !"OK".equals(r) && !"SUCCESS".equals(r), "empty WithdrawSiegeZone rejected");

          List<Packet> withdrawReplies = new ArrayList<>();
          check(P12WaveRouter.dispatch(
              db, masterSession,
              new Packet(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, new PacketWriter().u32(7L).toByteArray()),
              withdrawReplies::add), "WithdrawSiegeZone dispatched");
          P12WaveRouter.flushBatchEngine(db);
          check(withdrawReplies.size() == 1 && withdrawReplies.get(0).opcode() == 0x9D6C,
              "WithdrawSiegeZone S2C 0x9D6C");
          Map<String, Object> withdrawDecoded = P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE), withdrawReplies.get(0).body());
          check("OK".equals(withdrawDecoded.get("Result")), "valid WithdrawSiegeZone returns OK");
          check("WITHDRAWN".equals(queryStr(db, "SELECT state FROM guild_siege_zone WHERE zone_id=7")),
              "zone 7 marked WITHDRAWN in DB");
          Map<String, Object> afterWithdrawSnap = GuildSync.guild(ctx, guild100);
          check(((List<?>) afterWithdrawSnap.get("HasSiegeZones")).isEmpty(),
              "HasSiegeZones empty after withdrawal");
        } finally {
          ctx.close();
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testAuthorizationAndLevelGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("siege_auth_guards.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedGuildFixtures(dir, db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      GuildExpeditionService.occupySiegeZone(dao, 9, 100, 1735500000L);

      byte[] bidBody = new PacketWriter().u32(9L).u32(500L).toByteArray();
      byte[] withdrawBody = new PacketWriter().u32(9L).toByteArray();
      byte[] banBody = RoleListBuilder.wstr("9999");

      // Regular NORMAL member (char 3) rejected on all 3 officer actions
      Map<String, Object> ov1 = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 3, null, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, bidBody), ov1);
      check(Integer.valueOf(GuildExpeditionService.SIEGE_RESULT_UNAUTHORIZED).equals(ov1.get("Result")),
          "NORMAL member rejected on BidSiege");

      Map<String, Object> ov2 = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 3, null, new Packet(GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, withdrawBody), ov2);
      check("UNAUTHORIZED".equals(ov2.get("Result")), "NORMAL member rejected on WithdrawSiegeZone");

      Map<String, Object> ov3 = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 3, null, new Packet(GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS, banBody), ov3);
      check(Integer.valueOf(GuildExpeditionService.SIEGE_RESULT_UNAUTHORIZED).equals(ov3.get("Result")),
          "NORMAL member rejected on BanSiegeSkills");

      // Below-level guild MASTER (char 5, guild 300, level 1) rejected
      Map<String, Object> ovLow = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 5, null, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, bidBody), ovLow);
      check(Integer.valueOf(GuildExpeditionService.SIEGE_RESULT_UNAUTHORIZED).equals(ovLow.get("Result")),
          "low-level guild MASTER rejected on BidSiege");

      // Novice guild MASTER (char 6, guild 400, novice=1) rejected
      Map<String, Object> ovNovice = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 6, null, new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, bidBody), ovNovice);
      check(Integer.valueOf(GuildExpeditionService.SIEGE_RESULT_UNAUTHORIZED).equals(ovNovice.get("Result")),
          "novice guild MASTER rejected on BidSiege");

      // Verify zero unauthorized writes occurred
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_bid") == 0L, "zero bids written on auth rejections");
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_ban_skill") == 0L, "zero bans written on auth rejections");
      check("OCCUPIED".equals(queryStr(db, "SELECT state FROM guild_siege_zone WHERE zone_id=9")),
          "zone 9 still OCCUPIED after unauthorized withdrawal");
    }
  }

  private static void seedGuildFixtures(Path dir, Database db) throws Exception {
    Path formula = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
    long accId = new org.jfzr.data.dao.AccountDao(db).findOrCreate("acc1", "").id();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String ddl : List.of(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
              + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
              + "capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
              + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
              + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
              + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
          "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,"
              + "item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,enhance_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)",
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,panel_attack_power INTEGER)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,"
              + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)",
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,required_rating REAL)",
          "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,vip_point INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)",
          "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY,fatigue INTEGER,sp INTEGER,skill TEXT)",
          "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER)",
          "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER)",
          "INSERT OR IGNORE INTO ClassInfo VALUES(1,1,'WARRIOR','')",
          "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(70,100.0)",
          "INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
              + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
              + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')")) {
        st.execute(ddl);
      }
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES"
          + "(1," + accId + ",0,'MasterA',1,70,0,1000),"
          + "(2," + accId + ",1,'ManagerA',1,70,0,1000),"
          + "(3," + accId + ",2,'MemberA',1,70,0,1000),"
          + "(4," + accId + ",3,'MasterB',1,70,0,1000),"
          + "(5," + accId + ",4,'LowMaster',1,70,0,1000),"
          + "(6," + accId + ",5,'NoviceMaster',1,70,0,1000)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
          + "(100,'SiegeAlpha',1,5,30,0),"
          + "(200,'SiegeBeta',4,4,30,0),"
          + "(300,'LowGuild',5,1,30,0),"
          + "(400,'NoviceGuild',6,5,30,1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(1,100,'MASTER',1700000000),"
          + "(2,100,'MANAGER',1700000000),"
          + "(3,100,'NORMAL',1700000000),"
          + "(4,200,'MASTER',1700000000),"
          + "(5,300,'MASTER',1700000000),"
          + "(6,400,'MASTER',1700000000)");
    }
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("siege-test-" + charId, new EmbeddedChannel(), Stage.GAME);
    s.account(account);
    s.characterId(charId);
    return s;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryStr(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }
}
