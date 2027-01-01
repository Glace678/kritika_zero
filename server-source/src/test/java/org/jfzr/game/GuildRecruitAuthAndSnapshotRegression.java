// 【模块职责】回归验证 RECRUIT 权限矩阵在单写事务邀请/接受链路与单连接申请快照读中的一致性。
// 【上游入口与下游输出】直接调用 GuildDao、GuildApplications 与 0xCA1A 处理器，校验数据库落盘与回包帧。
// 【线程模型与不变量】独立临时 SQLite 库与本地 EmbeddedChannel，不触碰真实存档；事务提交后才发包。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GuildDao/GuildInvitations/GuildApplications 后执行本回归。
package org.jfzr.game;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildRecruitAuthAndSnapshotRegression {
  private static int checks = 0;

  private GuildRecruitAuthAndSnapshotRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-recruit-snapshot-reg-");
    Path dbPath = dir.resolve("guild_recruit.db");
    seedGuildXml(dir);
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, dir);
      runAllScenarios(db, dir);
    } finally {
      Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
    System.out.println("PASS GuildRecruitAuthAndSnapshotRegression (" + checks + " checks)");
  }

  private static void runAllScenarios(Database db, Path resDir) throws Exception {
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    GuildDao guildDao = new GuildDao(db);
    P12WaveStateDao waveDao = new P12WaveStateDao(db);

    var master = createCharacter(accounts, characters, "master_acc", "RecruitMaster");
    var manager = createCharacter(accounts, characters, "manager_acc", "RecruitManager");
    var normal = createCharacter(accounts, characters, "normal_acc", "RecruitNormal");
    var inviteeA = createCharacter(accounts, characters, "inv_a_acc", "InviteeAlpha");
    var inviteeB = createCharacter(accounts, characters, "inv_b_acc", "InviteeBeta");
    var inviteeC = createCharacter(accounts, characters, "inv_c_acc", "InviteeGamma");
    var applicant = createCharacter(accounts, characters, "app_acc", "GuildApplicantOne");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET level=30, gold=5000000");
    }

    var created = guildDao.create(master.id(), "RecruitGuild", "Recruit Test");
    check(created.result() == 0 && created.guild() != null, "create guild succeeds");
    long guildOid = created.guild().oid();
    insertMember(db, manager.id(), guildOid, "MANAGER");
    insertMember(db, normal.id(), guildOid, "NORMAL");

    // 1. Default matrix: NORMAL denied invite, MANAGER allowed invite.
    var normalDenied = guildDao.invite(normal.id(), "RecruitGuild", "RecruitNormal", "InviteeAlpha");
    check(normalDenied.result() == 5 && !normalDenied.changed(),
        "default NORMAL invite denied with result=5");

    // 2. Grant RECRUIT to NORMAL via 0xCA1A -> NORMAL can invite & invitee can accept and join.
    updateRecruitMask(waveDao, (int) master.id(),
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_NORMAL);
    var normalInvite = guildDao.invite(normal.id(), "RecruitGuild", "RecruitNormal", "InviteeAlpha");
    check(normalInvite.result() == 0 && normalInvite.changed(),
        "NORMAL with RECRUIT grant succeeds in invite");
    var acceptFromNormal = guildDao.acceptInvite(
        inviteeA.id(), "RecruitGuild", guildOid, "RecruitNormal", normal.id(), "InviteeAlpha", true);
    check(acceptFromNormal.result() == 0 && acceptFromNormal.changed(),
        "invitee accepts invitation from RECRUIT-granted NORMAL member");
    check(guildDao.current(inviteeA.id()) != null
        && guildDao.current(inviteeA.id()).oid() == guildOid,
        "invitee joined guild after accepting NORMAL member invitation");

    // 3. MANAGER revoked RECRUIT -> invite immediately rejected in single write tx.
    var mgrDenied = guildDao.invite(manager.id(), "RecruitGuild", "RecruitManager", "InviteeBeta");
    check(mgrDenied.result() == 5 && !mgrDenied.changed(),
        "MANAGER without RECRUIT denied on invite");
    check(invitationCount(db, guildOid, inviteeB.id()) == 0,
        "denied MANAGER invite writes zero guild_invitation rows");

    // 4. MANAGER invites while granted, then RECRUIT revoked -> acceptInvite rejects & deletes row.
    updateRecruitMask(waveDao, (int) master.id(),
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_MANAGER);
    var mgrInvite = guildDao.invite(manager.id(), "RecruitGuild", "RecruitManager", "InviteeBeta");
    check(mgrInvite.result() == 0 && mgrInvite.changed(),
        "MANAGER with RECRUIT grant succeeds in invite");
    updateRecruitMask(waveDao, (int) master.id(), GuildExpeditionService.AUTH_MASK_MASTER);
    var staleAccept = guildDao.acceptInvite(
        inviteeB.id(), "RecruitGuild", guildOid, "RecruitManager", manager.id(), "InviteeBeta", true);
    check(staleAccept.result() == 5 && !staleAccept.changed(),
        "acceptInvite rejects pending invite after inviter MANAGER loses RECRUIT");
    check(invitationCount(db, guildOid, inviteeB.id()) == 0,
        "rejected stale invitation deleted in single write tx");
    check(guildDao.current(inviteeB.id()) == null,
        "invitee does not join guild after stale invitation rejection");

    // 5. MASTER always retains RECRUIT fallback even when only NORMAL bit is set.
    updateRecruitMask(waveDao, (int) master.id(),
        GuildExpeditionService.AUTH_MASK_MASTER | GuildExpeditionService.AUTH_MASK_NORMAL);
    var masterInvite = guildDao.invite(master.id(), "RecruitGuild", "RecruitMaster", "InviteeGamma");
    check(masterInvite.result() == 0 && masterInvite.changed(), "MASTER invite always allowed");
    var acceptMaster = guildDao.acceptInvite(
        inviteeC.id(), "RecruitGuild", guildOid, "RecruitMaster", master.id(), "InviteeGamma", true);
    check(acceptMaster.result() == 0 && acceptMaster.changed(), "acceptInvite from MASTER allowed");

    // 6. Single-connection snapshot reads for GuildApplications.applicants & notifyApplicants.
    verifyApplicantSnapshots(db, resDir, guildDao, guildOid, master, manager, normal, applicant);
  }

  private static void verifyApplicantSnapshots(
      Database db,
      Path resDir,
      GuildDao guildDao,
      long guildOid,
      CharacterDao.Character master,
      CharacterDao.Character manager,
      CharacterDao.Character normal,
      CharacterDao.Character applicant) throws Exception {
    ServerConfig cfg = new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, db.file().toString(),
        resDir.toString(), ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    try (GameContext ctx = new GameContext(
        cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(resDir.toString()))) {
      GuildApplications apps = new GuildApplications(ctx, guildDao);
      EmbeddedChannel masterCh = new EmbeddedChannel();
      EmbeddedChannel managerCh = new EmbeddedChannel();
      EmbeddedChannel normalCh = new EmbeddedChannel();
      EmbeddedChannel appCh = new EmbeddedChannel();

      Session masterSess = bindSession(ctx, "s-master", masterCh, "master_acc", master);
      Session mgrSess = bindSession(ctx, "s-mgr", managerCh, "manager_acc", manager);
      Session normalSess = bindSession(ctx, "s-normal", normalCh, "normal_acc", normal);
      Session appSess = new Session("s-app", appCh, Stage.GAME);
      appSess.account("app_acc");
      appSess.selectCharacter(applicant);

      try {
        // Currently RECRUIT mask = MASTER | NORMAL (MANAGER revoked).
        apps.submitGuildApplication(appSess, applicant.id(),
            GuildSync.m("OidGuild", guildOid, "TargetGuildID", "RecruitGuild", "Memo", "Hello"));
        check(drainChannel(masterCh) > 0, "MASTER receives notifyApplicants push");
        check(drainChannel(normalCh) > 0, "RECRUIT-granted NORMAL receives notifyApplicants push");
        check(drainChannel(managerCh) == 0, "revoked MANAGER receives no notifyApplicants push");

        var normalSnap = guildDao.readApplicantsForReviewer(normal.id(), "RecruitGuild");
        check(normalSnap.authorized() && normalSnap.applicants().size() == 1
            && normalSnap.applicants().getFirst().character() == applicant.id(),
            "readApplicantsForReviewer returns consistent snapshot for RECRUIT-granted NORMAL");

        var mgrSnap = guildDao.readApplicantsForReviewer(manager.id(), "RecruitGuild");
        check(!mgrSnap.authorized() && mgrSnap.applicants().isEmpty(),
            "readApplicantsForReviewer denies revoked MANAGER");

        var notifySnap = guildDao.readApplicantNotificationSnapshot(guildOid);
        check(notifySnap.reviewers().contains(master.id())
            && notifySnap.reviewers().contains(normal.id())
            && !notifySnap.reviewers().contains(manager.id())
            && notifySnap.applicants().size() == 1,
            "readApplicantNotificationSnapshot returns consistent reviewer set and applicants");

        apps.publishGuildApplicants(normalSess, GuildSync.m("GuildId", "RecruitGuild"));
        check(drainChannel(normalCh) > 0, "publishGuildApplicants sends frame to NORMAL reviewer");
        apps.publishGuildApplicants(mgrSess, GuildSync.m("GuildId", "RecruitGuild"));
        check(drainChannel(managerCh) > 0, "publishGuildApplicants sends denial frame to MANAGER");
        apps.publishGuildApplicants(masterSess, GuildSync.m("GuildId", "RecruitGuild"));
        check(drainChannel(masterCh) > 0, "publishGuildApplicants sends frame to MASTER");
      } finally {
        ctx.sessions().remove(masterSess);
        ctx.sessions().remove(mgrSess);
        ctx.sessions().remove(normalSess);
        masterCh.finishAndReleaseAll();
        managerCh.finishAndReleaseAll();
        normalCh.finishAndReleaseAll();
        appCh.finishAndReleaseAll();
      }
    }
  }

  private static Session bindSession(
      GameContext ctx, String id, EmbeddedChannel ch, String acc, CharacterDao.Character chInfo) {
    Session session = new Session(id, ch, Stage.GAME);
    session.account(acc);
    session.selectCharacter(chInfo);
    ctx.sessions().add(session);
    return session;
  }

  private static CharacterDao.Character createCharacter(
      AccountDao accounts, CharacterDao characters, String accName, String charName) {
    var acc = accounts.findOrCreate(accName, "");
    return characters.create(acc.id(), 0, charName, 11);
  }

  private static void insertMember(Database db, long charId, long guildOid, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      ps.setLong(1, charId);
      ps.setLong(2, guildOid);
      ps.setString(3, grade);
      ps.setLong(4, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
    }
  }

  private static void updateRecruitMask(P12WaveStateDao dao, int masterId, int mask) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterId, null,
        new Packet(GuildExpeditionService.OP_GUILD_UPDATE_AUTH,
            GuildExpeditionService.encodeUpdateAuthorityRequest(
                Map.of(GuildExpeditionService.AUTH_KEY_RECRUIT, mask))),
        ov);
    check(Integer.valueOf(0).equals(ov.get("Result")), "0xCA1A RECRUIT mask update succeeds");
  }

  private static int invitationCount(Database db, long guildOid, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT count(*) FROM guild_invitation WHERE guild_id=? AND character_id=?")) {
      ps.setLong(1, guildOid);
      ps.setLong(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int drainChannel(EmbeddedChannel ch) {
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      ReferenceCountUtil.release(msg);
      count++;
    }
    return count;
  }

  private static void seedBaseSchema(Database db, Path dir) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS locale_text(key TEXT PRIMARY KEY, zh TEXT NOT NULL)",
          "INSERT OR IGNORE INTO locale_text VALUES('NoviceGuild','NoviceGuild'),"
              + "('NoviceMaster','NoviceMaster'),('Welcome','Welcome'),"
              + "('Welcome to Novice Guild','Welcome to Novice Guild')",
          "CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1),"
              + "fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)",
          "CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS p3_guild_skill(gid INTEGER NOT NULL, skill TEXT NOT NULL,"
              + "level INTEGER NOT NULL, PRIMARY KEY(gid, skill))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER,"
              + "Id TEXT NOT NULL, BaseStatusId TEXT NOT NULL DEFAULT '')",
          "INSERT OR IGNORE INTO ClassInfo VALUES(1, 11, 'WARRIOR', '')",
          "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)",
          "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)",
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)",
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)",
          "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1)",
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT,"
              + "EquipInfo_MaxDurability TEXT, EquipInfo_PetInfoId TEXT, EquipInfo_EquipmentSetInfoId TEXT)",
          "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(30, 100.0)",
          "INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),"
              + "('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),"
              + "('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),"
              + "('critical_Min','0'),('critical_Max','1')")) {
        st.execute(sql);
      }
    }
    org.jfzr.data.EquipmentMigration.apply(db, dir.toString());
    org.jfzr.data.GuildMigration.apply(db, dir.toString());
  }

  private static void seedGuildXml(Path dir) throws Exception {
    Path itemDir = dir.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1.0, 1.0, 1.0, 1.0)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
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
    Files.writeString(dir.resolve("Common/Database/GuildInfo.xml"), """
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

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    checks++;
  }
}
