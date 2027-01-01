// 【模块职责】验证公会钻石原子双录分钻（0xDABA->0x614E）、持久化权限矩阵（0xCA1A->0x976E）与 GuildSync/GuildGovernance 闭环。
// 【上游入口与下游输出】直接调用 GuildExpeditionService、P12WaveRouter、GuildDao 与 GuildSync，校验 SQLite 双录账本与在线回包。
// 【线程模型与不变量】独立临时 SQLite 库与本地 Netty LocalChannel；并发双线程竞争扣减保证金库非负与总钻石严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 0xDABA、0xCA1A、GuildGovernance 或 GuildSync 后运行本回归。

package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildDiaLedgerAuthorityRegression {
  private static int checks = 0;

  private GuildDiaLedgerAuthorityRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-dia-auth-reg-");
    Path dbPath = dir.resolve("guild_dia_auth.db");
    seedGuildXml(dir);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY, zh TEXT NOT NULL)");
        st.execute("INSERT OR IGNORE INTO locale_text VALUES"
            + "('NoviceGuild','NoviceGuild'),('NoviceMaster','NoviceMaster'),"
            + "('Welcome','Welcome'),('Welcome to Novice Guild','Welcome to Novice Guild')");
        st.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule("
            + "id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
            + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS p3_guild_level("
            + "level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)");
        st.execute("CREATE TABLE IF NOT EXISTS p3_guild_xp("
            + "gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS p3_guild_skill("
            + "gid INTEGER NOT NULL, skill TEXT NOT NULL, level INTEGER NOT NULL, "
            + "PRIMARY KEY(gid, skill))");
        st.execute("CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT NOT NULL, "
            + "BaseStatusId TEXT NOT NULL DEFAULT '')");
        st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1, 11, 'WARRIOR', '')");
        st.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity("
            + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
            + "level INTEGER, required_rating REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule("
            + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
            + "character_id INTEGER, status_key TEXT, value INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS p3_worn("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
            + "slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1)");
        st.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
            + "slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, "
            + "PRIMARY KEY(character_id, tab, slot))");
        st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipInfo_Status_key TEXT, "
            + "EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT, "
            + "EquipInfo_PetInfoId TEXT, EquipInfo_EquipmentSetInfoId TEXT)");
        st.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(30, 100.0)");
        st.execute("INSERT OR IGNORE INTO stage_combat_power_setting VALUES"
            + "('percent','100'),('attack_factor','1'),('primary_step','1'),"
            + "('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),"
            + "('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
      }
      org.jfzr.data.EquipmentMigration.apply(db, dir.toString());
      org.jfzr.data.GuildMigration.apply(db, dir.toString());
      verifySupportsContract();
      verifyDistributeDiaAndAuthorityEndToEnd(db, dir);
    } finally {
      Files.walk(dir).sorted(java.util.Comparator.reverseOrder())
          .forEach(p -> p.toFile().delete());
    }
    System.out.println("PASS GuildDiaLedgerAuthorityRegression (" + checks + " checks)");
  }

  private static void seedGuildXml(Path dir) throws Exception {
    Path itemDir = dir.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"), """
        <Root><AvatarDyeColorInfo>
          <ColorInfoList>
            <item><key value="0"/><value value="(1.0, 1.0, 1.0, 1.0)"/></item>
          </ColorInfoList>
        </AvatarDyeColorInfo></Root>
        """);
    Path formulaDir = dir.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isDirectory(repoFormulaDir)) {
      try (var stream = Files.list(repoFormulaDir)) {
        for (Path lua : stream.toList()) {
          if (Files.isRegularFile(lua)) {
            Files.copy(lua, formulaDir.resolve(lua.getFileName()));
          }
        }
      }
    }
    Path dbDir = dir.resolve("Common/Database");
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
          <MaxLevel value="2"/>
          <XpTable><item value="0"/><item value="100"/></XpTable>
          <ConnectionGainGuildXp value="10"/>
          <SpentFatigueGainGuildXp value="2"/>
          <SpGainPerLevelUp value="1"/>
          <Skills><item><Id value="GUILD_PASSIVE_01"/></item></Skills>
          <NoviceGuild>
            <GuildId value="NOVICE_TEST"/>
            <MaxGuildMember value="100"/>
            <DefaultLevel value="1"/>
            <GuildName value="NoviceGuild"/>
            <GuildMasterName value="NoviceMaster"/>
            <NoticeTitle value="Welcome"/>
            <NoticeDesc value="Welcome to Novice Guild"/>
          </NoviceGuild>
        </GuildInfo></Root>
        """);
  }

  private static void verifySupportsContract() {
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6,
        "SUPPORTED_OPCODES remains 6 expedition opcodes");
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.contains(
            GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA),
        "ADVANCED_GUILD_OPCODES contains 0xDABA");
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.contains(
            GuildExpeditionService.OP_GUILD_UPDATE_AUTH),
        "ADVANCED_GUILD_OPCODES contains 0xCA1A");
    check(GuildExpeditionService.supports(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA),
        "supports(0xDABA) is true");
    check(GuildExpeditionService.supports(GuildExpeditionService.OP_GUILD_UPDATE_AUTH),
        "supports(0xCA1A) is true");
  }

  private static void verifyDistributeDiaAndAuthorityEndToEnd(Database db, Path resDir)
      throws Exception {
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    GuildDao guildDao = new GuildDao(db);

    var accA = accounts.findOrCreate("guild_master_acc", "");
    var accB = accounts.findOrCreate("guild_manager_acc", "");
    var accC = accounts.findOrCreate("guild_member_acc", "");
    var accD = accounts.findOrCreate("guild_outsider_acc", "");

    var master = characters.create(accA.id(), 0, "GuildMaster", 11);
    var manager = characters.create(accB.id(), 0, "GuildManager", 11);
    var member = characters.create(accC.id(), 0, "GuildMember", 11);
    var outsider = characters.create(accD.id(), 0, "GuildOutsider", 11);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET level=30, gold=5000000, dia=100");
    }

    var created = guildDao.create(master.id(), "ZenithGuild", "For Glory");
    check(created.result() == 0 && created.guild() != null, "create guild succeeds");
    int guildId = (int) created.guild().oid();

    // Add manager and normal member to ZenithGuild, and outsider to another guild
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      long nowSec = System.currentTimeMillis() / 1000L;
      ps.setLong(1, manager.id());
      ps.setInt(2, guildId);
      ps.setString(3, "MANAGER");
      ps.setLong(4, nowSec);
      ps.executeUpdate();
      ps.setLong(1, member.id());
      ps.setInt(2, guildId);
      ps.setString(3, "NORMAL");
      ps.setLong(4, nowSec);
      ps.executeUpdate();
    }
    var otherGuild = guildDao.create(outsider.id(), "OtherGuild", "Rivals");
    check(otherGuild.result() == 0, "create second guild succeeds");

    P12WaveStateDao dao = new P12WaveStateDao(db);

    // 0. New guild before first 0xCA1A (even before table exists) returns full default authority matrix
    verifyDefaultAuthorityWireBeforeTable(db, guildId);

    // 1. Empty payload on 0xDABA before treasury exists: rejects with non-OK string and zero DB writes
    Map<String, Object> emptyDia = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) master.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, new byte[0]), emptyDia);
    check(emptyDia.get("Result") instanceof String
        && !"OK".equals(emptyDia.get("Result"))
        && !"SUCCESS".equals(emptyDia.get("Result")),
        "empty 0xDABA returns non-OK string");
    check(tableRowCount(db, "guild_dia_distribution") == 0L, "empty 0xDABA performs zero writes");

    // 2. Seed treasury with 500 dia and distribute 200 dia from MASTER -> member
    long seeded = GuildExpeditionService.depositGuildTreasuryDia(dao, guildId, 500L);
    check(seeded == 500L, "treasury seeded to 500");

    byte[] validDist = GuildExpeditionService.encodeDistributeDiaRequest(
        (int) member.id(), 200L, "req-dist-001");
    Map<String, Object> distOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) master.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, validDist), distOv);
    check("OK".equals(distOv.get("Result")), "MASTER distributes 200 dia -> Result=OK");
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 300L,
        "treasury balance deducted to 300");
    check(queryLong(db, "SELECT dia FROM game_character WHERE id=" + member.id()) == 300L,
        "member game_character.dia increased by 200 (100 -> 300)");
    check(GuildExpeditionService.readMemberReceivedDia(db, guildId, member.id()) == 200L,
        "member ReceivedDia is 200");

    // Verify double-entry journal balanced -200 / +200 pair
    verifyDoubleEntryPair(db, guildId, member.id(), 200L, 300L, 300L);

    // 3. Reject invalid/illegal 0xDABA requests without mutating balances
    assertDiaRejected(dao, (int) master.id(), (int) member.id(), 301L, "req-overdraft",
        "overdraft > 300 rejected");
    assertDiaRejected(dao, (int) master.id(), (int) member.id(), 0L, "req-zero",
        "zero amount rejected");
    assertDiaRejected(dao, (int) master.id(), (int) member.id(), -50L, "req-neg",
        "negative amount rejected");
    assertDiaRejected(dao, (int) master.id(), (int) outsider.id(), 50L, "req-cross-guild",
        "cross-guild target rejected");
    assertDiaRejected(dao, (int) member.id(), (int) member.id(), 50L, "req-normal-unauth",
        "NORMAL member unauthorized rejected");
    assertDiaRejected(dao, (int) manager.id(), (int) member.id(), 50L, "req-mgr-before-grant",
        "MANAGER unauthorized before DISTRIBUTE_DIA grant rejected");
    assertDiaRejected(dao, (int) master.id(), (int) member.id(), 50L, "req-dist-001",
        "duplicate request_key replay rejected");
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 300L,
        "treasury unchanged at 300 after all rejected attempts");
    check(queryLong(db, "SELECT dia FROM game_character WHERE id=" + member.id()) == 300L,
        "member dia unchanged at 300 after all rejected attempts");

    // 4. Concurrent 2-thread race: both request 200 dia from remaining 300 dia -> exactly 1 succeeds
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      Future<Object> f1 = pool.submit(() -> {
        ready.countDown();
        start.await(5, TimeUnit.SECONDS);
        Map<String, Object> ov = new LinkedHashMap<>();
        byte[] body = GuildExpeditionService.encodeDistributeDiaRequest(
            (int) member.id(), 200L, "req-race-1");
        GuildExpeditionService.handlePacket(dao, (int) master.id(), null,
            new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, body), ov);
        return ov.get("Result");
      });
      Future<Object> f2 = pool.submit(() -> {
        ready.countDown();
        start.await(5, TimeUnit.SECONDS);
        Map<String, Object> ov = new LinkedHashMap<>();
        byte[] body = GuildExpeditionService.encodeDistributeDiaRequest(
            (int) member.id(), 200L, "req-race-2");
        GuildExpeditionService.handlePacket(dao, (int) master.id(), null,
            new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, body), ov);
        return ov.get("Result");
      });
      check(ready.await(5, TimeUnit.SECONDS), "both race threads ready");
      start.countDown();
      Object r1 = f1.get(10, TimeUnit.SECONDS);
      Object r2 = f2.get(10, TimeUnit.SECONDS);
      int okCount = ("OK".equals(r1) ? 1 : 0) + ("OK".equals(r2) ? 1 : 0);
      check(okCount == 1, "exactly 1 concurrent 200-dia deduction succeeds, got " + r1 + "/" + r2);
    } finally {
      pool.shutdownNow();
    }
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 100L,
        "treasury balance strictly conserved at 100 after concurrent race");
    check(queryLong(db, "SELECT dia FROM game_character WHERE id=" + member.id()) == 500L,
        "member dia strictly conserved at 500 after concurrent race");
    check(GuildExpeditionService.readMemberReceivedDia(db, guildId, member.id()) == 400L,
        "member ReceivedDia strictly conserved at 400 after concurrent race");

    // 5. 0xCA1A empty payload, non-MASTER, and invalid keyId/mask emit explicit 0x976E without suppression
    Map<String, Object> emptyAuth = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) master.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, new byte[0]), emptyAuth);
    check(Integer.valueOf(1).equals(emptyAuth.get("Result"))
        && !Boolean.TRUE.equals(emptyAuth.get("zenith.suppressUnresolvedReply"))
        && emptyAuth.get("ManagementAuthorityList") != null,
        "empty 0xCA1A returns Result=1 without suppression and includes ManagementAuthorityList");

    Map<Integer, Integer> matrix = new LinkedHashMap<>();
    matrix.put(GuildExpeditionService.AUTH_KEY_KICK, GuildExpeditionService.AUTH_MASK_MASTER);
    matrix.put(GuildExpeditionService.AUTH_KEY_NOTICE, GuildExpeditionService.AUTH_MASK_MASTER);
    matrix.put(GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA,
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER);
    byte[] authBody = GuildExpeditionService.encodeUpdateAuthorityRequest(matrix);

    Map<String, Object> mgrAuth = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) manager.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, authBody), mgrAuth);
    check(Integer.valueOf(1).equals(mgrAuth.get("Result"))
        && !Boolean.TRUE.equals(mgrAuth.get("zenith.suppressUnresolvedReply"))
        && mgrAuth.get("ManagementAuthorityList") != null,
        "non-MASTER 0xCA1A returns Result=1 without suppression and includes ManagementAuthorityList");
    verifyInvalidAuthorityPayloadsRejected(dao, (int) master.id());
    check(tableRowCount(db, "guild_management_authority") == 0L,
        "rejected 0xCA1A performs zero DB writes");

    // 6. Online 0xCA1A via P12WaveRouter with non-null LocalChannel emits 0x976E reply (both fail & success)
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var channel = new LocalChannel();
    loop.register(channel).syncUninterruptibly();
    try {
      Session mgrOnline = new Session("guild-auth-mgr", channel, Stage.GAME);
      mgrOnline.account("guild_manager_acc");
      mgrOnline.characterId((int) manager.id());
      List<Packet> rejectedReplies = new ArrayList<>();
      check(P12WaveRouter.dispatch(
          db, mgrOnline, new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, authBody),
          rejectedReplies::add), "P12WaveRouter handled rejected 0xCA1A");
      check(rejectedReplies.size() == 1 && rejectedReplies.get(0).opcode() == 0x976E,
          "non-MASTER online 0xCA1A explicitly emits 0x976E without suppression");

      Session onlineSession = new Session("guild-auth-online", channel, Stage.GAME);
      onlineSession.account("guild_master_acc");
      onlineSession.characterId((int) master.id());
      List<Packet> replies = new ArrayList<>();
      boolean handled = P12WaveRouter.dispatch(
          db, onlineSession, new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, authBody),
          replies::add);
      check(handled, "P12WaveRouter handled 0xCA1A");
      check(replies.size() == 1 && replies.get(0).opcode() == 0x976E,
          "online 0xCA1A emitted 0x976E reply without suppression");
      var decodedMap = P12BinaryWireCodec.decodeFixedMapS2c(
          0x976E, replies.get(0).body(), 4, 4);
      check(decodedMap.size() == 3, "0x976E ManagementAuthorityList has 3 entries");
      Map<Integer, Integer> decodedAuth = new LinkedHashMap<>();
      for (var entry : decodedMap) {
        decodedAuth.put(leInt(entry.getKey()), leInt(entry.getValue()));
      }
      check(Integer.valueOf(GuildExpeditionService.AUTH_MASK_MASTER)
              .equals(decodedAuth.get(GuildExpeditionService.AUTH_KEY_KICK)),
          "0x976E KICK mask matches persisted");
      check(Integer.valueOf(GuildExpeditionService.AUTH_MASK_MASTER
              | GuildExpeditionService.AUTH_MASK_MANAGER)
              .equals(decodedAuth.get(GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA)),
          "0x976E DISTRIBUTE_DIA mask matches persisted");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      channel.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }

    // 7. GuildGovernance enforces persisted authority matrix
    var mgrNoticeDenied = guildDao.edit(
        manager.id(), "ZenithGuild", "", "notice", "Title", "Blocked Body");
    check(mgrNoticeDenied.result() != 0, "MANAGER notice edit denied after authority revocation");
    var masterNoticeAllowed = guildDao.edit(
        master.id(), "ZenithGuild", "", "notice", "MasterTitle", "Allowed Body");
    check(masterNoticeAllowed.result() == 0, "MASTER retains full notice authority");
    var mgrKickDenied = guildDao.kick(manager.id(), "ZenithGuild", "GuildMember");
    check(mgrKickDenied.result() == 5, "MANAGER kick denied after authority revocation");

    // 8. Granted MANAGER can now distribute dia via 0xDABA
    byte[] mgrDistBody = GuildExpeditionService.encodeDistributeDiaRequest(
        (int) member.id(), 50L, "req-mgr-after-grant");
    Map<String, Object> mgrDistOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) manager.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, mgrDistBody), mgrDistOv);
    check("OK".equals(mgrDistOv.get("Result")),
        "MANAGER distributes 50 dia after DISTRIBUTE_DIA grant");
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 50L,
        "treasury balance now 50");
    check(GuildExpeditionService.readMemberReceivedDia(db, guildId, member.id()) == 450L,
        "member ReceivedDia now 450");

    // 9. GuildSync snapshot reflects real Dia, GuildManagementAuthorityList, and ReceivedDia
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, db.file().toString(),
        resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (GameContext ctx = new GameContext(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resDir.toString()))) {
      GuildDao.Guild loadedGuild = guildDao.current(master.id());
      Map<String, Object> guildWire = GuildSync.guild(ctx, loadedGuild);
      check(Long.valueOf(50L).equals(guildWire.get("Dia")),
          "GuildSync snapshot Dia == 50");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> authList =
          (List<Map<String, Object>>) guildWire.get("GuildManagementAuthorityList");
      check(authList != null && authList.size() == 3,
          "GuildSync GuildManagementAuthorityList has 3 entries");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> members =
          (List<Map<String, Object>>) guildWire.get("MemberList");
      long syncedMemberReceivedDia = -1L;
      for (Map<String, Object> row : members) {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) row.get("Value");
        if ("GuildMember".equals(m.get("PlayerId"))) {
          syncedMemberReceivedDia = ((Number) m.get("ReceivedDia")).longValue();
        }
      }
      check(syncedMemberReceivedDia == 450L, "GuildSync member ReceivedDia == 450");
      byte[] encoded21060 = GuildCodec.encode(
          21060, GuildSync.m("Result", 0L, "MyGuild", guildWire));
      check(encoded21060.length > 0, "GuildSync 21060 packet encodes cleanly with real authority list");

      // 9b. Unmodified guild (OtherGuild) that never called 0xCA1A receives full default matrix in GuildSync
      verifyDefaultGuildSyncSnapshot(ctx, guildDao, outsider.id());

      // 10. Unified authority matrix enforcement across all 6 bypasses, AUTH_MASK_NORMAL, and sync refresh
      verifyUnifiedMatrixEnforcementAndNormalMask(
          db, ctx, guildDao, dao, guildId, master, manager, member, accounts, characters);
    }
  }

  private static void verifyDefaultAuthorityWireBeforeTable(Database db, int guildId)
      throws Exception {
    Map<Integer, Integer> expected = GuildExpeditionService.defaultAuthorityMatrix();
    List<Map<String, Object>> wire =
        GuildExpeditionService.readGuildManagementAuthorityWire(db, guildId);
    check(wire.size() == expected.size(),
        "readGuildManagementAuthorityWire returns full default matrix before table exists");
    for (Map<String, Object> item : wire) {
      int k = ((Number) item.get("Key")).intValue();
      int v = ((Number) item.get("Value")).intValue();
      check(Integer.valueOf(v).equals(expected.get(k)),
          "default wire mask for key " + k + " matches backend default");
    }
    check(tableRowCount(db, "guild_management_authority") == 0L,
        "default authority wire read performs zero DB writes");
  }

  private static void verifyDefaultGuildSyncSnapshot(
      GameContext ctx, GuildDao guildDao, long masterId) {
    GuildDao.Guild untouchedGuild = guildDao.current(masterId);
    Map<String, Object> guildWire = GuildSync.guild(ctx, untouchedGuild);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> authList =
        (List<Map<String, Object>>) guildWire.get("GuildManagementAuthorityList");
    Map<Integer, Integer> expected = GuildExpeditionService.defaultAuthorityMatrix();
    check(authList != null && authList.size() == expected.size(),
        "new guild GuildSync has full default authority matrix (" + expected.size() + " entries)");
    for (Map<String, Object> item : authList) {
      int k = ((Number) item.get("Key")).intValue();
      int v = ((Number) item.get("Value")).intValue();
      check(Integer.valueOf(v).equals(expected.get(k)),
          "default GuildSync mask for key " + k + " matches backend default");
    }
  }

  private static void verifyInvalidAuthorityPayloadsRejected(P12WaveStateDao dao, int masterId) {
    int[][] badPairs = {{0, 1}, {8, 3}, {999, 1}, {1, -1}, {1, 8}, {5, 16}};
    for (int[] pair : badPairs) {
      byte[] body = new PacketWriter().u32(1).u32(pair[0]).u32(pair[1]).toByteArray();
      Map<String, Object> ov = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, masterId, null,
          new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH, body), ov);
      check(Integer.valueOf(1).equals(ov.get("Result"))
          && !Boolean.TRUE.equals(ov.get("zenith.suppressUnresolvedReply"))
          && ov.get("ManagementAuthorityList") != null,
          "invalid 0xCA1A pair (" + pair[0] + "," + pair[1] + ") returns Result=1 without suppression");
    }
  }

  private static void verifyUnifiedMatrixEnforcementAndNormalMask(
      Database db, GameContext ctx, GuildDao guildDao, P12WaveStateDao dao, int guildId,
      CharacterDao.Character master, CharacterDao.Character manager, CharacterDao.Character member,
      AccountDao accounts, CharacterDao characters) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_guild SET level=5 WHERE id=" + guildId);
    }
    var applicantAcc = accounts.findOrCreate("guild_applicant_acc", "");
    var applicant = characters.create(applicantAcc.id(), 0, "GuildApplicant", 11);
    var inviteeAcc = accounts.findOrCreate("guild_invitee_acc", "");
    var invitee = characters.create(inviteeAcc.id(), 0, "GuildInvitee", 11);

    // Revoke MANAGER on RECRUIT, PROMOTION, SIEGE via 0xCA1A
    Map<Integer, Integer> revokeMgr = new LinkedHashMap<>();
    revokeMgr.put(GuildExpeditionService.AUTH_KEY_RECRUIT, GuildExpeditionService.AUTH_MASK_MASTER);
    revokeMgr.put(GuildExpeditionService.AUTH_KEY_PROMOTION, GuildExpeditionService.AUTH_MASK_MASTER);
    revokeMgr.put(GuildExpeditionService.AUTH_KEY_SIEGE, GuildExpeditionService.AUTH_MASK_MASTER);
    updateAuthority(dao, (int) master.id(), revokeMgr);

    // Verify GuildSync.afterPacket(0x976E) refreshes online guild members after 0xCA1A success
    EmbeddedChannel masterCh = new EmbeddedChannel();
    EmbeddedChannel managerCh = new EmbeddedChannel();
    Session masterSess = new Session("sync-master", masterCh, Stage.GAME);
    masterSess.account("guild_master_acc");
    masterSess.selectCharacter(master);
    Session mgrSess = new Session("sync-mgr", managerCh, Stage.GAME);
    mgrSess.account("guild_manager_acc");
    mgrSess.selectCharacter(manager);
    ctx.sessions().add(masterSess);
    ctx.sessions().add(mgrSess);
    try {
      drainChannel(masterCh);
      drainChannel(managerCh);
      GuildSync.afterPacket(ctx, masterSess, new Packet(0x976E, new byte[0]));
      check(drainChannel(managerCh) > 0, "0xCA1A success triggers GuildSync refresh to online members");
      check(drainChannel(masterCh) > 0, "0xCA1A success triggers GuildSync refresh to master");

      // Bypass 1: GuildApplications.applicants & notifyApplicants deny MANAGER after RECRUIT revocation
      GuildApplications apps = new GuildApplications(ctx, guildDao);
      var appAcc = new EmbeddedChannel();
      Session appSess = new Session("sync-app", appAcc, Stage.GAME);
      appSess.account("guild_applicant_acc");
      appSess.selectCharacter(applicant);
      apps.submitGuildApplication(appSess, applicant.id(),
          GuildSync.m("OidGuild", (long) guildId, "TargetGuildID", "ZenithGuild", "Memo", "Hi"));
      check(drainChannel(masterCh) > 0, "MASTER still receives applicant notification");
      check(drainChannel(managerCh) == 0, "MANAGER does NOT receive applicant notification after revoke");
      apps.publishGuildApplicants(mgrSess, GuildSync.m("GuildId", "ZenithGuild"));
      check(drainChannel(managerCh) > 0, "MANAGER receives 48053 denial frame");
      appAcc.finishAndReleaseAll();
    } finally {
      ctx.sessions().remove(masterSess);
      ctx.sessions().remove(mgrSess);
      masterCh.finishAndReleaseAll();
      managerCh.finishAndReleaseAll();
    }

    // Bypass 2: GuildDao.invite & acceptInvite deny MANAGER after RECRUIT revocation
    check(guildDao.invite(manager.id(), "ZenithGuild", "GuildManager", "GuildInvitee").result() == 5,
        "MANAGER invite denied after RECRUIT revocation");
    updateAuthority(dao, (int) master.id(), Map.of(
        GuildExpeditionService.AUTH_KEY_RECRUIT,
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER));
    check(guildDao.invite(manager.id(), "ZenithGuild", "GuildManager", "GuildInvitee").result() == 0,
        "MANAGER invite succeeds when RECRUIT granted");
    updateAuthority(dao, (int) master.id(), Map.of(
        GuildExpeditionService.AUTH_KEY_RECRUIT, GuildExpeditionService.AUTH_MASK_MASTER));
    check(guildDao.acceptInvite(invitee.id(), "ZenithGuild", guildId, "GuildManager",
        manager.id(), "GuildInvitee", true).result() == 5,
        "acceptInvite denied after inviter MANAGER loses RECRUIT authority");

    // Bypass 3: GuildDao.loadOfficerGuild denies MANAGER after PROMOTION revocation
    try (Connection conn = db.open()) {
      check(GuildDao.loadOfficerGuild(conn, manager.id(), "ZenithGuild") == null,
          "loadOfficerGuild returns null for MANAGER after PROMOTION revocation");
      check(GuildDao.loadOfficerGuild(conn, master.id(), "ZenithGuild") != null,
          "loadOfficerGuild still allows MASTER");
    }

    // Bypass 4: GuildCompetitionService denies MANAGER after SIEGE revocation
    Map<String, Object> compOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) manager.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_COMP_APPLY, new byte[0]), compOv);
    check(Integer.valueOf(3).equals(compOv.get("Result")),
        "MANAGER competition apply denied after SIEGE revocation");

    // Bypass 5: GuildExpeditionService.requireGuildOfficer denies MANAGER after SIEGE revocation
    long runId = GuildExpeditionService.startExpedition(dao, guildId, "ZenithGuild", 7771, 100L);
    check(runId > 0L, "expedition started");
    GuildExpeditionService.recordBossDamage(dao, runId, (int) member.id(), "GuildMember", 100L);
    var mgrSettle = GuildExpeditionService.settleExpeditionByOfficer(dao, runId, 50L, (int) manager.id());
    check(mgrSettle.resultCode() == GuildExpeditionService.RESULT_PERMISSION_DENIED,
        "MANAGER expedition settlement denied after SIEGE revocation");

    // Bypass 6: GuildExpeditionService.handleSummonGuildBoss denies MANAGER after SIEGE revocation
    Map<String, Object> bossOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) manager.id(), null,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]), bossOv);
    check(Integer.valueOf(5).equals(bossOv.get("Result")),
        "MANAGER boss summon denied after SIEGE revocation");

    // AUTH_MASK_NORMAL (4) enables NORMAL member for DistributeDia and Siege officer ops
    updateAuthority(dao, (int) master.id(), Map.of(
        GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA,
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_NORMAL,
        GuildExpeditionService.AUTH_KEY_SIEGE,
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_NORMAL));
    Map<String, Object> normalDiaOv = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) member.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
            GuildExpeditionService.encodeDistributeDiaRequest((int) manager.id(), 10L, "req-normal-dia")),
        normalDiaOv);
    check("OK".equals(normalDiaOv.get("Result")),
        "NORMAL member distributes dia after AUTH_MASK_NORMAL grant");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      GuildExpeditionService.ensureSchema(conn);
      st.execute("INSERT INTO guild_siege_stats(guild_id, point) VALUES(" + guildId + ", 1000) "
          + "ON CONFLICT(guild_id) DO UPDATE SET point=1000");
    }
    Map<String, Object> normalSiegeOv = new LinkedHashMap<>();
    byte[] bidBody = new PacketWriter().u32(101).u32(500).toByteArray();
    GuildExpeditionService.handlePacket(dao, (int) member.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE, bidBody), normalSiegeOv);
    check(Integer.valueOf(0).equals(normalSiegeOv.get("Result")),
        "NORMAL member bids siege after AUTH_MASK_NORMAL grant");

    // Revoking AUTH_MASK_NORMAL immediately blocks NORMAL member again
    updateAuthority(dao, (int) master.id(), Map.of(
        GuildExpeditionService.AUTH_KEY_DISTRIBUTE_DIA, GuildExpeditionService.AUTH_MASK_MASTER,
        GuildExpeditionService.AUTH_KEY_SIEGE, GuildExpeditionService.AUTH_MASK_MASTER));
    assertDiaRejected(dao, (int) member.id(), (int) manager.id(), 10L, "req-normal-dia-revoked",
        "NORMAL member rejected on DistributeDia after revoke");
    Map<String, Object> normalSiegeRevoked = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, (int) member.id(), null,
        new Packet(GuildExpeditionService.OP_GUILD_BID_SIEGE,
            new PacketWriter().u32(101).u32(600).toByteArray()),
        normalSiegeRevoked);
    check(!Integer.valueOf(0).equals(normalSiegeRevoked.get("Result")),
        "NORMAL member rejected on BidSiege after revoke");
  }

  private static void updateAuthority(
      P12WaveStateDao dao, int masterId, Map<Integer, Integer> matrix) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterId, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH,
            GuildExpeditionService.encodeUpdateAuthorityRequest(matrix)),
        ov);
    check(Integer.valueOf(0).equals(ov.get("Result")), "MASTER 0xCA1A update succeeds");
  }

  private static int drainChannel(EmbeddedChannel ch) {
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      io.netty.util.ReferenceCountUtil.release(msg);
      count++;
    }
    return count;
  }

  private static void assertDiaRejected(
      P12WaveStateDao dao, int actorId, int targetId, long amount, String reqKey, String label) {
    byte[] body = GuildExpeditionService.encodeDistributeDiaRequest(targetId, amount, reqKey);
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, actorId, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA, body), ov);
    check(ov.get("Result") instanceof String
        && !"OK".equals(ov.get("Result"))
        && !"SUCCESS".equals(ov.get("Result")),
        label + " (got=" + ov.get("Result") + ")");
  }

  private static void verifyDoubleEntryPair(
      Database db, int guildId, long targetId, long amount,
      long expectedTreasuryAfter, long expectedTargetAfter) throws Exception {
    String sql = "SELECT source_account, sink_account, asset_type, delta_amount, "
        + "reason_opcode, balance_after, side FROM economy_double_entry_journal "
        + "WHERE reason_opcode=? ORDER BY side ASC";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "debit row exists");
        check(("guild:" + guildId).equals(rs.getString(1)), "debit source_account");
        check(("character:" + targetId).equals(rs.getString(2)), "debit sink_account");
        check("DIA".equals(rs.getString(3)), "debit asset_type DIA");
        check(rs.getLong(4) == -amount, "debit delta_amount == -" + amount);
        check(rs.getLong(6) == expectedTreasuryAfter, "debit balance_after == " + expectedTreasuryAfter);
        check(rs.getInt(7) == -1, "debit side == -1");

        check(rs.next(), "credit row exists");
        check(rs.getLong(4) == amount, "credit delta_amount == +" + amount);
        check(rs.getLong(6) == expectedTargetAfter, "credit balance_after == " + expectedTargetAfter);
        check(rs.getInt(7) == 1, "credit side == 1");
      }
    }
  }

  private static long tableRowCount(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
      if (!rs.next()) {
        return 0L;
      }
    }
    return queryLong(db, "SELECT COUNT(*) FROM " + table);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static int leInt(byte[] b) {
    return (b[0] & 0xFF)
        | ((b[1] & 0xFF) << 8)
        | ((b[2] & 0xFF) << 16)
        | ((b[3] & 0xFF) << 24);
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
