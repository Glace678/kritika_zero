// 【模块职责】验证公会金库分钻（0xDABA）、位掩码权限矩阵（0xCA1A）与 GuildSync 快照同步。
// 【上游入口与下游输出】通过 GuildExpeditionService、P12WaveRouter 与 GuildSync 验证原子扣减、在线 0x976E 回包及边界拒绝。
// 【线程模型与不变量】隔离临时 SQLite 库与独立 LocalChannel 事件循环；并发测试覆盖无超扣不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会金库、权限位掩码或快照字段后运行本回归与 PhaseEPvpRaidRegression。

package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildTreasuryAuthorityRegression {
  private static int passed = 0;

  private GuildTreasuryAuthorityRegression() {}

  public static void main(String[] args) throws Exception {
    verifyOpcodeRegistration();
    Path tempDir = Files.createTempDirectory("guild-treasury-auth-reg-");
    try {
      verifyEmptyAndReadOnlySafety(tempDir.resolve("readonly.db"));
      verifyTreasuryDistributionAndConcurrency(tempDir.resolve("treasury.db"));
      verifyOnlineAuthorityUpdateAndSnapshot(tempDir.resolve("authority.db"));
      System.out.println("PASS GuildTreasuryAuthorityRegression checks=" + passed);
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyOpcodeRegistration() {
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6,
        "SUPPORTED_OPCODES keeps 6 expedition opcodes");
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.contains(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA)
        && GuildExpeditionService.ADVANCED_GUILD_OPCODES.contains(GuildExpeditionService.OP_GUILD_UPDATE_AUTH),
        "ADVANCED_GUILD_OPCODES includes 0xDABA and 0xCA1A");
    check(GuildExpeditionService.supports(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA)
        && GuildExpeditionService.supports(GuildExpeditionService.OP_GUILD_UPDATE_AUTH),
        "supports() returns union of both opcode sets");
  }

  private static void verifyEmptyAndReadOnlySafety(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      Map<String, Object> diaOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 1, null,
          new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, new byte[0]), diaOv);
      check("INVALID_PAYLOAD".equals(diaOv.get("Result")), "empty 0xDABA returns INVALID_PAYLOAD");

      Map<String, Object> authOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 1, null,
          new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, new byte[0]), authOv);
      check(Integer.valueOf(1).equals(authOv.get("Result"))
          && Boolean.TRUE.equals(authOv.get("zenith.suppressUnresolvedReply")),
          "empty 0xCA1A preserves Result=1 and suppressUnresolvedReply=true");

      try (Connection conn = db.open()) {
        check(!PvpMatchService.hasTable(conn, "guild_treasury_wallet")
            && !PvpMatchService.hasTable(conn, "guild_dia_transfer_audit")
            && !PvpMatchService.hasTable(conn, "guild_authority_mask"),
            "empty payloads do not create tables");
      }

      check(GuildExpeditionService.readTreasuryBalance(db, 1L) == 0L, "read-only treasury defaults 0");
      check(GuildExpeditionService.readMemberReceivedDia(db, 1L, 1L) == 0L, "read-only received dia defaults 0");
      check(GuildExpeditionService.readAuthoritySnapshotList(db, 1L).isEmpty(), "read-only authority defaults empty");
      try (Connection conn = db.open()) {
        check(!PvpMatchService.hasTable(conn, "guild_treasury_wallet")
            && !PvpMatchService.hasTable(conn, "guild_dia_transfer_audit")
            && !PvpMatchService.hasTable(conn, "guild_authority_mask"),
            "read-only snapshot queries create no tables");
      }
    }
  }

  private static void verifyTreasuryDistributionAndConcurrency(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedTwoGuilds(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      long seeded = GuildExpeditionService.depositTreasury(dao, 100, 150L);
      check(seeded == 150L, "depositTreasury initializes guild 100 balance=150");

      // Valid compact binary 0xDABA: master(1) -> member(3), amount=40
      Map<String, Object> okOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 1, null,
          new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, encodeCompactDia(3, 40)), okOv);
      check("OK".equals(okOv.get("Result")), "master distributes 40 dia via compact 0xDABA");
      check(GuildExpeditionService.readTreasuryBalance(db, 100L) == 110L, "treasury deducted to 110");
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=3") == 40L, "target char dia credited 40");
      check(GuildExpeditionService.readMemberReceivedDia(db, 100L, 3L) == 40L, "audit received dia is 40");

      // Valid wide-string 0xDABA: master(1) -> "MemberA"(3), amount=10
      Map<String, Object> wstrOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, 1, null,
          new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, encodeWstrDia("MemberA", 10)), wstrOv);
      check("OK".equals(wstrOv.get("Result")), "master distributes 10 dia via wstring 0xDABA");
      check(GuildExpeditionService.readTreasuryBalance(db, 100L) == 100L, "treasury deducted to 100");
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=3") == 50L, "target char dia credited 50");

      // Reject negative/zero, overdraft, unauthorized, cross-guild target
      checkRejectDia(dao, 1, encodeCompactDia(3, 0), "INVALID_PAYLOAD", "zero amount rejected");
      checkRejectDia(dao, 1, encodeCompactDia(3, -5), "INVALID_PAYLOAD", "negative amount rejected");
      checkRejectDia(dao, 1, encodeCompactDia(3, 101), "INSUFFICIENT_TREASURY", "overdraft rejected");
      checkRejectDia(dao, 3, encodeCompactDia(2, 10), "NO_AUTHORITY", "normal member rejected");
      checkRejectDia(dao, 2, encodeCompactDia(3, 10), "NO_AUTHORITY", "manager without bit rejected");
      checkRejectDia(dao, 4, encodeCompactDia(3, 10), "TARGET_NOT_IN_GUILD", "other-guild master cannot pay guild 100");
      checkRejectDia(dao, 1, encodeCompactDia(4, 10), "TARGET_NOT_IN_GUILD", "cross-guild target rejected");
      check(GuildExpeditionService.readTreasuryBalance(db, 100L) == 100L, "rejected ops keep treasury at 100");

      // Concurrency check: 8 threads x 25 dia against remaining 100 dia -> exactly 4 succeed
      int threads = 8;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger failCount = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              go.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
              return;
            }
            Map<String, Object> ov = new LinkedHashMap<>();
            GuildExpeditionService.handlePacket(dao, 1, null,
                new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, encodeCompactDia(3, 25)), ov);
            if ("OK".equals(ov.get("Result"))) {
              okCount.incrementAndGet();
            } else {
              failCount.incrementAndGet();
            }
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "all concurrent threads ready");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(10, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      check(okCount.get() == 4 && failCount.get() == 4,
          "concurrent distribution allows exactly 4 of 8 (ok=" + okCount.get() + ")");
      check(GuildExpeditionService.readTreasuryBalance(db, 100L) == 0L, "concurrent treasury reaches exact 0");
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=3") == 150L, "target char dia reaches exact 150");
      check(GuildExpeditionService.readMemberReceivedDia(db, 100L, 3L) == 150L, "audit total equals 150");
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyOnlineAuthorityUpdateAndSnapshot(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      var accounts = new AccountDao(db);
      var characters = new CharacterDao(db);
      var acc = accounts.findOrCreate("guild_auth_owner", "");
      var master = characters.create(acc.id(), 0, "MasterAuth", 1);
      var manager = characters.create(acc.id(), 1, "ManagerAuth", 1);
      var normal = characters.create(acc.id(), 2, "NormalAuth", 1);
      seedGuildSchema(db, dbPath.getParent().resolve("res"));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET dia=0");
        st.execute("INSERT INTO game_guild VALUES(200,'AuthGuild',''," + master.id()
            + ",1,20,0,0,'','','',0)");
        st.execute("INSERT INTO guild_member VALUES"
            + "(" + master.id() + ",200,'MASTER','','',0,0,0),"
            + "(" + manager.id() + ",200,'MANAGER','','',0,0,0),"
            + "(" + normal.id() + ",200,'NORMAL','','',0,0,0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      GuildExpeditionService.depositTreasury(dao, 200, 300L);

      var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
      var channel = new LocalChannel();
      loop.register(channel).syncUninterruptibly();
      try {
        Session session = new Session("guild-auth-online", channel, Stage.GAME);
        session.account("guild_auth_owner");

        // 1. Empty 0xCA1A on online session -> suppressed (no reply)
        session.selectCharacter(master);
        List<Packet> emptyReplies = new ArrayList<>();
        check(P12WaveRouter.dispatch(db, session,
            new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, new byte[0]), emptyReplies::add),
            "empty 0xCA1A dispatched");
        check(emptyReplies.isEmpty(), "empty 0xCA1A suppresses online reply");

        // 2. Unauthorized NORMAL member -> suppressed (no reply, no DB rows)
        session.selectCharacter(normal);
        int managerMask = GuildExpeditionService.AUTH_INVITE
            | GuildExpeditionService.AUTH_EXPEL
            | GuildExpeditionService.AUTH_DISTRIBUTE_DIA;
        byte[] authPayload = encodeNativeMapAuth(Map.of(2, managerMask, 3, GuildExpeditionService.AUTH_INVITE));
        List<Packet> unauthReplies = new ArrayList<>();
        P12WaveRouter.dispatch(db, session,
            new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, authPayload), unauthReplies::add);
        check(unauthReplies.isEmpty(), "unauthorized 0xCA1A suppresses online reply");
        check(GuildExpeditionService.readAuthoritySnapshotList(db, 200L).isEmpty(),
            "unauthorized 0xCA1A writes nothing");

        // 3. Authorized MASTER -> emits 0x976E online reply with ManagementAuthorityList|map
        session.selectCharacter(master);
        List<Packet> replies = new ArrayList<>();
        check(P12WaveRouter.dispatch(db, session,
            new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, authPayload), replies::add),
            "master 0xCA1A dispatched");
        P12WaveRouter.flushBatchEngine(db);
        check(replies.size() == 1 && replies.get(0).opcode() == 0x976E,
            "online master 0xCA1A emits 0x976E reply");
        Map<Integer, Integer> decodedWire = decodeAuthorityReply(replies.get(0).body());
        check(decodedWire.size() == 2
            && Integer.valueOf(managerMask).equals(decodedWire.get(2))
            && Integer.valueOf(GuildExpeditionService.AUTH_INVITE).equals(decodedWire.get(3)),
            "0x976E ManagementAuthorityList|map round-trips exact bitmasks");

        // 4. Manager now has AUTH_DISTRIBUTE_DIA bit -> can distribute 75 dia via online 0xDABA
        session.selectCharacter(manager);
        List<Packet> diaReplies = new ArrayList<>();
        P12WaveRouter.dispatch(db, session,
            new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
                encodeCompactDia((int) normal.id(), 75)),
            diaReplies::add);
        P12WaveRouter.flushBatchEngine(db);
        check(diaReplies.size() == 1 && diaReplies.get(0).opcode() == 0x614E,
            "online manager 0xDABA emits 0x614E reply");
        Map<String, Object> diaReplyFields = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA),
            diaReplies.get(0).body());
        check("OK".equals(diaReplyFields.get("Result")), "authorized manager 0xDABA returns OK");

        // 5. Verify GuildSync snapshot carries real Dia, GuildManagementAuthorityList, ReceivedDia
        Path resDir = dbPath.getParent().resolve("res");
        Files.createDirectories(resDir);
        ServerConfig cfg = new ServerConfig(
            "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resDir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
            "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
            SoloBalance.VANILLA);
        try (GameContext ctx = new GameContext(
            cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resDir.toString()))) {
          session.selectCharacter(master);
          Packet infoPkt = GuildSync.info(ctx, session);
          var decoded = GuildCodec.decode(21060, infoPkt.body()).values();
          Map<String, Object> myGuild = (Map<String, Object>) decoded.get("MyGuild");
          check(((Number) myGuild.get("Dia")).longValue() == 225L,
              "GuildSync MyGuild.Dia reflects remaining treasury 225");
          List<Map<String, Object>> authList =
              (List<Map<String, Object>>) myGuild.get("GuildManagementAuthorityList");
          check(authList.size() == 2
              && ((Number) authList.get(0).get("Key")).intValue() == 2
              && ((Number) authList.get(0).get("Value")).intValue() == managerMask
              && ((Number) authList.get(1).get("Key")).intValue() == 3
              && ((Number) authList.get(1).get("Value")).intValue() == GuildExpeditionService.AUTH_INVITE,
              "GuildSync MyGuild.GuildManagementAuthorityList reflects persisted bitmasks");

          GuildDao guildDao = new GuildDao(db);
          long normalReceived = -1L;
          for (GuildDao.Member m : guildDao.members(200L)) {
            Map<String, Object> projected = GuildSync.member(ctx, m);
            if (m.character() == normal.id()) {
              normalReceived = ((Number) projected.get("ReceivedDia")).longValue();
            }
          }
          check(normalReceived == 75L, "GuildSync.member ReceivedDia reflects 75");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        channel.close().syncUninterruptibly();
        loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static void seedTwoGuilds(Database db) throws Exception {
    var acc = new AccountDao(db).findOrCreate("u1", "");
    var chars = new CharacterDao(db);
    chars.create(acc.id(), 0, "MasterA", 1);
    chars.create(acc.id(), 1, "ManagerA", 1);
    chars.create(acc.id(), 2, "MemberA", 1);
    chars.create(acc.id(), 3, "MasterB", 1);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,"
          + "master_character_id,level,capacity,novice,hidden,notice_title,notice_content,"
          + "notice_writer,notice_time)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER,grade TEXT,title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',"
          + "joined_at INTEGER NOT NULL DEFAULT 0,contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0)");
      st.execute("UPDATE game_character SET dia=0");
      st.execute("INSERT INTO game_guild VALUES"
          + "(100,'GuildA','',1,1,20,0,0,'','','',0),"
          + "(101,'GuildB','',4,1,20,0,0,'','','',0)");
      st.execute("INSERT INTO guild_member VALUES"
          + "(1,100,'MASTER','','',0,0,0),"
          + "(2,100,'MANAGER','','',0,0,0),"
          + "(3,100,'NORMAL','','',0,0,0),"
          + "(4,101,'MASTER','','',0,0,0)");
    }
  }

  private static void seedGuildSchema(Database db, Path resDir) throws Exception {
    Path lua = resDir.resolve("Common/Script/Formula");
    Files.createDirectories(lua);
    Files.writeString(lua.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\n"
            + "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(lua.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\n"
            + "function CommonStatusInit(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n"
            + "function CalculatePlayerStatus(actor)\nactor:SetFloat(\"AttackPower\", 100);\nend\n");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
              + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade TEXT,"
              + "title TEXT NOT NULL DEFAULT '',memo TEXT NOT NULL DEFAULT '',joined_at INTEGER NOT NULL DEFAULT 0,"
              + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER,character_id INTEGER,memo,created_at)",
          "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER,character_id INTEGER,inviter_id INTEGER,created_at)",
          "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state,updated_at)",
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT,source TEXT)",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT,ActionListId TEXT)",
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
          "INSERT OR IGNORE INTO ClassInfo VALUES(1,1,'WARRIOR','','')",
          "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(1,100.0)",
          "INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),"
              + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
              + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')",
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','20','test'),('novice_join_level','1','test')")) {
        st.execute(sql);
      }
    }
  }

  private static void checkRejectDia(
      P12WaveStateDao dao, int actorId, byte[] body, String expected, String label) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, actorId, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, body), ov);
    check(expected.equals(ov.get("Result")),
        label + " (expected=" + expected + ", got=" + ov.get("Result") + ")");
  }

  private static byte[] encodeCompactDia(int targetCharacterId, int amount) {
    return new PacketWriter().u32(targetCharacterId).u32(amount).toByteArray();
  }

  private static byte[] encodeWstrDia(String targetName, int amount) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(targetName)).u32(amount).toByteArray();
  }

  private static byte[] encodeNativeMapAuth(Map<Integer, Integer> entries) {
    PacketWriter w = new PacketWriter();
    w.u16(53856).u16(P12BinaryWireCodec.MAP_TYPE_TAG).u32(entries.size());
    for (Map.Entry<Integer, Integer> e : entries.entrySet()) {
      w.u32(e.getKey()).u32(e.getValue());
    }
    return w.toByteArray();
  }

  private static Map<Integer, Integer> decodeAuthorityReply(byte[] body) {
    PacketReader r = new PacketReader(body);
    int fieldTag = r.u16();
    int typeTag = r.u16();
    check(fieldTag == 53856 && typeTag == P12BinaryWireCodec.MAP_TYPE_TAG,
        "0x976E map header tags match schema (53856/52878)");
    int count = (int) r.u32();
    Map<Integer, Integer> result = new LinkedHashMap<>(count);
    for (int i = 0; i < count; i++) {
      int k = (int) r.u32();
      int v = (int) r.u32();
      result.put(k, v);
    }
    check(r.remaining() == 0, "0x976E reply body fully consumed");
    return result;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
    passed++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
