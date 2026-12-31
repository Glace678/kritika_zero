// 【模块职责】阶段⑧团本真实 TCP 入场、结算持久化、SAVEPOINT 满包回滚、冷重启核对与未接线哨兵契约测试。
// 【上游入口与下游输出】启动隔离 TcpService+GameHandler 与临时 SQLite，经真实 Socket 驱动 0x685A/0xC4F9/0x437E/0xA177 并核对 RaidInstanceService 落库。
// 【线程模型与不变量】严禁改生产源码；使用临时隔离库，角色严格满足 STRICT 门槛，结束时彻底回收监听、批写引擎与静态会话表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更团本协议路由、准入门槛、结算事务或断线策略后，运行 build.py 并连跑本测试 3 次校验零抖动。
package org.jfzr.contract;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.data.Database;
import org.jfzr.data.LoginProtocolMigration;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.net.TcpService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L123RaidJourneyContractTest {
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int S2C_CREATE_RAID = 46760;
  private static final int S2C_REQ_JOIN_RAID = 39482;
  private static final int S2C_ANSWER_JOIN = 51593;
  private static final int S2C_JOIN_WAITING = 8593;
  private static final int S2C_START_RAID_REPLY = 25251;
  private static final int S2C_REQ_RAID_LIST = 27334;
  private static final String REGION_PRIMARY = "RgRd01";
  private static final String REGION_OTHER = "RgRd02";
  private static final String BOSS_ITEM = "BossCore";

  private record Actors(
      Actor lowLvl, Actor lowCp, Actor leader, Actor mate, Actor fullBag, Actor probe) {}

  private record Actor(String login, long accountId, int charId, String name) {}

  private record SettlementReceipt(
      int raidSerial, String weekKey, long leaderGold, long leaderDia, long mateGold, long mateDia) {}

  private L123RaidJourneyContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    Path tempDir = Files.createTempDirectory("l123-raid-journey-");
    Path dbPath = tempDir.resolve("raid_journey.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    System.setProperty("jfzr.bind.address", "127.0.0.1");
    System.setProperty("jfzr.advertise.host", "127.0.0.1");

    Actors actors;
    SettlementReceipt receipt;
    try {
      ServerConfig config = ServerConfig.load();
      try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
        bootstrapDatabase(db, resRoot);
        actors = seedActors(db);
        receipt = runLiveTcpAndSettlementPhase(config, db, actors);
      } finally {
        NpcClassifier.bindDatabase(null);
      }
      verifyColdRestartPersistence(dbPath, actors, receipt);
    } finally {
      cleanupDirectory(tempDir);
    }
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    System.out.println("PASS: L123RaidJourneyContractTest (" + elapsedMs + " ms)");
  }

  private static SettlementReceipt runLiveTcpAndSettlementPhase(
      ServerConfig config, Database db, Actors actors) throws Exception {
    try (GameContext ctx = openGameContext(config, db)) {
      GameHandler handler = new GameHandler(ctx);
      TcpService tcp = new TcpService("127.0.0.1", 0, Stage.GAME, handler, ctx);
      tcp.start();
      try {
        int port = tcp.port();
        verifyStrictEntryRejections(ctx, port, actors);
        try (TcpClient leaderCli = connectAndSelect(ctx, port, actors.leader());
            TcpClient mateCli = connectAndSelect(ctx, port, actors.mate());
            TcpClient fullBagCli = connectAndSelect(ctx, port, actors.fullBag())) {
          int raidSerial = runTcpCreateJoinStart(leaderCli, mateCli, fullBagCli, actors);
          P12WaveRouter.flushBatchEngine(db);
          P12WaveStateDao dao = new P12WaveStateDao(db);
          verifyWiringGapSentinels(dao, leaderCli, actors, raidSerial);
          return verifySettlementAndSavepoint(dao, actors, raidSerial);
        }
      } finally {
        disconnectTestActors(db, actors);
        tcp.close();
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyStrictEntryRejections(GameContext ctx, int port, Actors actors)
      throws Exception {
    byte[] createBody = encodeCreateRaidBody("LowGateRaid", REGION_PRIMARY, true);
    try (TcpClient lowLvlCli = connectAndSelect(ctx, port, actors.lowLvl())) {
      lowLvlCli.send(RaidInstanceService.OP_CREATE_RAID, createBody);
      int[] hdr = parseCreateRaidHeader(lowLvlCli.awaitOpcode(S2C_CREATE_RAID, 2000).body());
      check(hdr[0] == 1 && hdr[1] == RaidInstanceService.COND_LEVEL_TOO_LOW,
          "low level must fail with COND_LEVEL_TOO_LOW");
    }
    try (TcpClient lowCpCli = connectAndSelect(ctx, port, actors.lowCp())) {
      lowCpCli.send(RaidInstanceService.OP_CREATE_RAID, createBody);
      int[] hdr = parseCreateRaidHeader(lowCpCli.awaitOpcode(S2C_CREATE_RAID, 2000).body());
      check(hdr[0] == 1 && hdr[1] == RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "low cp must fail with COND_OVERPOWER_TOO_LOW");
    }
  }

  private static int runTcpCreateJoinStart(
      TcpClient leaderCli, TcpClient mateCli, TcpClient fullBagCli, Actors actors)
      throws Exception {
    byte[] createBody = encodeCreateRaidBody("L123Raid", REGION_PRIMARY, true);
    leaderCli.send(RaidInstanceService.OP_CREATE_RAID, createBody);
    Packet createReply = leaderCli.awaitOpcode(S2C_CREATE_RAID, 2000);
    int[] hdr = parseCreateRaidHeader(createReply.body());
    check(hdr[0] == 0 && hdr[1] == 0 && hdr[2] > 0, "leader create raid ok with positive serial");
    check(containsUtf16Le(createReply.body(), REGION_PRIMARY), "create reply contains RgRd01");
    int raidSerial = hdr[2];

    approveMemberOverTcp(leaderCli, mateCli, actors.mate().charId(), raidSerial);
    approveMemberOverTcp(leaderCli, fullBagCli, actors.fullBag().charId(), raidSerial);
    readyAndEnterWaiting(leaderCli, mateCli);
    readyAndEnterWaiting(leaderCli, fullBagCli);

    mateCli.drainAvailable(20);
    leaderCli.send(RaidInstanceService.OP_START_RAID, new byte[0]);
    Packet startReply = leaderCli.awaitOpcode(S2C_START_RAID_REPLY, 2000);
    Map<String, Object> startFields = decodeReply(RaidInstanceService.OP_START_RAID, startReply);
    check(Long.valueOf(0L).equals(asLong(startFields.get("Result"))), "0xC4F9 start raid ok");

    Packet s2cStart = mateCli.awaitOpcode(RaidInstanceService.S2C_START_RAID, 2000);
    check(s2cStart.opcode() == RaidInstanceService.S2C_START_RAID, "mate received S2C_START_RAID");
    Packet s2cInfo = mateCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
    Map<String, Object> info = P12BinaryWireCodec.decodeS2c(
        RaidInstanceService.S2C_SET_RAID_INFO, s2cInfo.body());
    check(Long.valueOf(raidSerial).equals(asLong(info.get("Serial"))), "SetRaidInfo serial match");
    check(Long.valueOf(1L).equals(asLong(info.get("RaidState"))), "SetRaidInfo IN_PROGRESS");
    check(Long.valueOf(1L).equals(asLong(info.get("StepNumber"))), "SetRaidInfo step 1");
    return raidSerial;
  }

  private static int[] parseCreateRaidHeader(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    int cond = (int) r.u32();
    r.u16();
    r.u16();
    int serial = (int) r.u32();
    return new int[] {result, cond, serial};
  }

  private static void approveMemberOverTcp(
      TcpClient leaderCli, TcpClient memberCli, int memberCharId, int raidSerial) throws Exception {
    memberCli.send(RaidInstanceService.OP_REQ_JOIN_RAID,
        new PacketWriter().u32(raidSerial).toByteArray());
    Packet joinReply = memberCli.awaitOpcode(S2C_REQ_JOIN_RAID, 2000);
    check(Long.valueOf(0L).equals(
        asLong(decodeReply(RaidInstanceService.OP_REQ_JOIN_RAID, joinReply).get("Result"))),
        "member join request accepted");
    leaderCli.send(RaidInstanceService.OP_ANSWER_JOIN,
        new PacketWriter().u64(memberCharId).u32(1).toByteArray());
    Packet answerReply = leaderCli.awaitOpcode(S2C_ANSWER_JOIN, 2000);
    check(Long.valueOf(0L).equals(
        asLong(decodeReply(RaidInstanceService.OP_ANSWER_JOIN, answerReply).get("Result"))),
        "leader approve join accepted");
    Packet info = leaderCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
    check(info.opcode() == RaidInstanceService.S2C_SET_RAID_INFO, "leader received SetRaidInfo");
  }

  private static void readyAndEnterWaiting(TcpClient leaderCli, TcpClient memberCli)
      throws Exception {
    memberCli.send(RaidInstanceService.OP_CHANGE_READY, new byte[0]);
    memberCli.awaitOpcode(RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, 2000);
    leaderCli.awaitOpcode(RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, 2000);
    memberCli.send(RaidInstanceService.OP_JOIN_WAITING, new byte[0]);
    memberCli.awaitOpcode(S2C_JOIN_WAITING, 2000);
    leaderCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
  }

  private static void verifyWiringGapSentinels(
      P12WaveStateDao dao, TcpClient leaderCli, Actors actors, int raidSerial) throws Exception {
    // 哨兵 1：0x437E 在 progress_point=0 时触发 zenith.suppressUnresolvedReply=true 静默抑包
    leaderCli.send(RaidInstanceService.OP_UPDATE_STAGE_STATE,
        new PacketWriter().u32(raidSerial).toByteArray());
    check(leaderCli.pollOpcode(RaidInstanceService.S2C_UPDATE_ALL_RAID_STAGE_STATE, 150) == null,
        "0x437E sentinel: progress_point=0 suppresses S2C_UPDATE_ALL_RAID_STAGE_STATE");

    // 哨兵 2：0xA177 经 P12WaveRouter.respondRaidQuery 丢弃请求体，忽略客户端传入的区域过滤参数
    int otherRaid = RaidInstanceService.createRaid(
        dao, actors.probe().charId(), actors.probe().accountId(), actors.probe().name(),
        "FilterProbe", REGION_OTHER, 3);
    check(otherRaid > 0, "probe raid in RgRd02 created");
    byte[] filterBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr(REGION_OTHER)).u32(1).toByteArray();
    leaderCli.send(RaidInstanceService.OP_REQ_RAID_LIST, filterBody);
    Packet listReply = leaderCli.awaitOpcode(S2C_REQ_RAID_LIST, 2000);
    check(listReply.body().length > 0 && listReply.body()[0] == 1, "0xA177 IsSuccess=true");
    check(containsUtf16Le(listReply.body(), REGION_PRIMARY)
        && containsUtf16Le(listReply.body(), REGION_OTHER),
        "0xA177 sentinel: request body dropped so RgRd01 leaks despite RgRd02 filter");

    // 哨兵 3：onDisconnect 直接 removeMember 并在空团时判 FAILED，从未置 is_delayed=1
    String wk = RaidInstanceService.weekKey(Instant.now());
    check(RaidInstanceService.startRaid(dao, otherRaid, actors.probe().charId(), wk),
        "probe raid started");
    RaidInstanceService.onDisconnect(dao, actors.probe().charId());
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + otherRaid) == 0,
        "onDisconnect sentinel: member removed instead of marked delayed");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + otherRaid
        + " AND is_delayed=1") == 0, "onDisconnect sentinel: is_delayed never set");
    check("FAILED".equals(queryStr(dao,
        "SELECT state FROM raid_instance WHERE raid_serial=" + otherRaid)),
        "onDisconnect sentinel: empty IN_PROGRESS raid marked FAILED");
  }

  private static SettlementReceipt verifySettlementAndSavepoint(
      P12WaveStateDao dao, Actors actors, int raidSerial) throws Exception {
    fillConsumeTab(dao, actors.fullBag().charId());
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.leader().charId(), 9000L),
        "leader combat damage recorded");
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.mate().charId(), 7000L),
        "mate combat damage recorded");
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.fullBag().charId(), 5000L),
        "fullBag combat damage recorded");

    int maxPhases = queryInt(dao, "SELECT max_phases FROM raid_instance WHERE raid_serial=" + raidSerial);
    for (int step = 1; step < maxPhases; step++) {
      var snap = RaidInstanceService.completeCurrentStage(dao, raidSerial, "Stg" + step, 35);
      check(snap != null && snap.currentPhase() == step + 1, "stage advanced to " + (step + 1));
    }

    var clear = RaidInstanceService.settleCombatClear(
        dao, raidSerial, weekKey, 1001L, 101L, BOSS_ITEM);
    check(clear.grants().size() == 2, "two non-full members granted");
    check(clear.inventoryFullMembers().equals(List.of(actors.fullBag().charId())),
        "full-bag member isolated by SAVEPOINT");
    var leaderGrant = findGrant(clear.grants(), actors.leader().charId());
    var mateGrant = findGrant(clear.grants(), actors.mate().charId());
    verifyDbSettlementState(dao, actors, raidSerial, weekKey, leaderGrant, mateGrant);
    verifyAntiDoubleClaim(dao, actors, raidSerial, weekKey);
    return new SettlementReceipt(
        raidSerial, weekKey, leaderGrant.goldReward(), leaderGrant.diaReward(),
        mateGrant.goldReward(), mateGrant.diaReward());
  }

  private static void verifyDbSettlementState(
      P12WaveStateDao dao, Actors actors, int raidSerial, String weekKey,
      RaidInstanceService.RaidLootGrant leaderGrant, RaidInstanceService.RaidLootGrant mateGrant)
      throws Exception {
    check("CLEARED".equals(queryStr(dao,
        "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)), "raid CLEARED");
    assertMemberSettled(dao, actors.leader().charId(), raidSerial, weekKey,
        leaderGrant.goldReward(), leaderGrant.diaReward());
    assertMemberSettled(dao, actors.mate().charId(), raidSerial, weekKey,
        mateGrant.goldReward(), mateGrant.diaReward());
    assertFullBagRolledBack(dao, actors.fullBag().charId(), raidSerial, weekKey);
  }

  private static void verifyAntiDoubleClaim(
      P12WaveStateDao dao, Actors actors, int raidSerial, String weekKey) {
    boolean rejected = false;
    try {
      RaidInstanceService.completeRaidClear(dao, raidSerial, weekKey, 100L, 10L, BOSS_ITEM);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "double settlement must be rejected");
    int freshRaid = RaidInstanceService.createRaid(
        dao, actors.probe().charId(), actors.probe().accountId(), actors.probe().name(),
        "LockCheck", REGION_PRIMARY, 3);
    check(freshRaid > 0, "fresh raid for lockout check created");
    check(!RaidInstanceService.joinRaid(dao, freshRaid, actors.leader().charId(),
        actors.leader().accountId(), actors.leader().name(), 11, weekKey),
        "locked leader blocked from re-entering same week region");
    RaidInstanceService.onDisconnect(dao, actors.probe().charId());
  }

  private static void verifyColdRestartPersistence(
      Path dbPath, Actors actors, SettlementReceipt receipt) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(reopened);
      check("CLEARED".equals(queryStr(dao,
          "SELECT state FROM raid_instance WHERE raid_serial=" + receipt.raidSerial())),
          "cold restart: raid_instance stays CLEARED");
      check(queryInt(dao, "SELECT progress_point FROM raid_instance WHERE raid_serial="
          + receipt.raidSerial()) > 0, "cold restart: progress_point persisted");
      assertMemberSettled(dao, actors.leader().charId(), receipt.raidSerial(), receipt.weekKey(),
          receipt.leaderGold(), receipt.leaderDia());
      assertMemberSettled(dao, actors.mate().charId(), receipt.raidSerial(), receipt.weekKey(),
          receipt.mateGold(), receipt.mateDia());
      assertFullBagRolledBack(dao, actors.fullBag().charId(), receipt.raidSerial(), receipt.weekKey());
      check(RaidInstanceService.isLockedOut(dao, actors.leader().charId(), REGION_PRIMARY,
          receipt.weekKey()), "cold restart: leader still locked out");
      check(RaidInstanceService.isLockedOut(dao, actors.mate().charId(), REGION_PRIMARY,
          receipt.weekKey()), "cold restart: mate still locked out");
      check(!RaidInstanceService.isLockedOut(dao, actors.fullBag().charId(), REGION_PRIMARY,
          receipt.weekKey()), "cold restart: full-bag member remains unlocked");
    }
  }

  private static void assertMemberSettled(
      P12WaveStateDao dao, int charId, int raidSerial, String weekKey, long gold, long dia)
      throws Exception {
    check(queryInt(dao, "SELECT clear_count FROM raid_weekly_lockout WHERE character_id=" + charId
        + " AND region_id='" + REGION_PRIMARY + "' AND week_key='" + weekKey + "'") == 1,
        "raid_weekly_lockout persisted for " + charId);
    check(queryInt(dao, "SELECT COUNT(*) FROM p9_solo_raid_weekly_lock WHERE character_id=" + charId
        + " AND region_id='" + REGION_PRIMARY + "' AND week_key='" + weekKey + "'") == 1,
        "p9_solo_raid_weekly_lock persisted for " + charId);
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + raidSerial
        + " AND character_id=" + charId + " AND gold_reward=" + gold + " AND dia_reward=" + dia
        + " AND item_id='" + BOSS_ITEM + "'") == 1, "raid_loot_log matches for " + charId);
    check(queryLong(dao, "SELECT gold FROM game_character WHERE id=" + charId) == gold
        && queryLong(dao, "SELECT dia FROM game_character WHERE id=" + charId) == dia,
        "wallet gold/dia matches for " + charId);
    check(queryLong(dao, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=" + charId + " AND item_id='" + BOSS_ITEM + "'") == 1L,
        "inventory BossCore persisted for " + charId);
  }

  private static void assertFullBagRolledBack(
      P12WaveStateDao dao, int charId, int raidSerial, String weekKey) throws Exception {
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_weekly_lockout WHERE character_id=" + charId
        + " AND region_id='" + REGION_PRIMARY + "' AND week_key='" + weekKey + "'") == 0,
        "full-bag member has no raid_weekly_lockout");
    check(queryInt(dao, "SELECT COUNT(*) FROM p9_solo_raid_weekly_lock WHERE character_id=" + charId
        + " AND region_id='" + REGION_PRIMARY + "' AND week_key='" + weekKey + "'") == 0,
        "full-bag member has no p9_solo_raid_weekly_lock");
    check(queryInt(dao, "SELECT COUNT(*) FROM raid_loot_log WHERE raid_serial=" + raidSerial
        + " AND character_id=" + charId) == 0, "full-bag member has no raid_loot_log");
    check(queryLong(dao, "SELECT gold + dia FROM game_character WHERE id=" + charId) == 0L,
        "full-bag member wallet unchanged");
    check(queryLong(dao, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=" + charId + " AND item_id='" + BOSS_ITEM + "'") == 0L,
        "full-bag member received zero BossCore");
  }

  private static void bootstrapDatabase(Database db, Path resRoot) throws Exception {
    db.applySchema();
    LoginProtocolMigration.apply(db, resRoot.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo("
          + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, DefaultStage) "
          + "VALUES (1, '11', 'WARRIOR', 'FixtureStage')");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT, "
          + "DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Quest("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value) "
          + "VALUES ('default_village', 'FixtureVillage')");
      st.execute("CREATE TABLE IF NOT EXISTS class_skill("
          + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Skill("
          + "Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
          + "class_id TEXT, slot INTEGER, skill_id TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, "
          + "item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW', "
          + "durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1, "
          + "equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS rank_combat_power("
          + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, "
          + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
          + "guild_name TEXT NOT NULL, combat_power INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
          + "(201, '" + BOSS_ITEM + "', 'CONSUME_TAB', 99, 0, 'HIGH', 0),"
          + "(205, 'FillerItem', 'CONSUME_TAB', 1, 0, 'LOW', 0)");
    }
  }

  private static Actors seedActors(Database db) throws Exception {
    Actor lowLvl = createActor(db, "l123_low_lvl", "LowLvlHero", 45, 25000L);
    Actor lowCp = createActor(db, "l123_low_cp", "LowCpHero", 70, 5000L);
    Actor leader = createActor(db, "l123_leader", "RaidLeader", 70, 25000L);
    Actor mate = createActor(db, "l123_mate", "RaidMate", 68, 22000L);
    Actor fullBag = createActor(db, "l123_fullbag", "FullBagMate", 65, 18000L);
    Actor probe = createActor(db, "l123_probe", "ProbeLeader", 70, 20000L);
    return new Actors(lowLvl, lowCp, leader, mate, fullBag, probe);
  }

  private static Actor createActor(
      Database db, String login, String name, int level, long combatPower) throws Exception {
    var acc = new AccountDao(db).findOrCreate(login, "");
    var ch = new CharacterDao(db).create(acc.id(), 0, name, 11);
    int charId = Math.toIntExact(ch.id());
    try (Connection conn = db.open()) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE game_character SET level=?, gold=0, dia=0 WHERE id=?")) {
        up.setInt(1, level);
        up.setInt(2, charId);
        up.executeUpdate();
      }
      try (PreparedStatement cp = conn.prepareStatement(
          "INSERT INTO rank_combat_power(character_id, player_name, class_type, level, "
              + "guild_name, combat_power, updated_at) VALUES(?,?,?,?,?,?,?)")) {
        cp.setInt(1, charId);
        cp.setString(2, name);
        cp.setInt(3, 11);
        cp.setInt(4, level);
        cp.setString(5, "L123Guild");
        cp.setLong(6, combatPower);
        cp.setLong(7, System.currentTimeMillis());
        cp.executeUpdate();
      }
    }
    return new Actor(login, acc.id(), charId, name);
  }

  private static void fillConsumeTab(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
                + "VALUES(?,?,?,?,0,'FillerItem',205,'LOW',0,1,0,1)")) {
      for (int slot = 0; slot < 32; slot++) {
        ps.setInt(1, characterId);
        ps.setInt(2, 1000 + slot);
        ps.setInt(3, slot);
        ps.setLong(4, 900_000L + slot);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static TcpClient connectAndSelect(GameContext ctx, int port, Actor actor)
      throws Exception {
    Session ticketSession = new Session("ticket-" + actor.login(), null, Stage.GATEWAY);
    ticketSession.account(actor.login());
    Packet allow = ctx.loginFrames().allowSwitchChannel(ticketSession);
    PacketReader reader = new PacketReader(allow.body());
    reader.u32();
    String channelId = readWideString(reader);
    String account = readWideString(reader);
    String key = readWideString(reader);

    TcpClient client = new TcpClient("127.0.0.1", port);
    client.handshake();
    byte[] switchBody = new PacketWriter()
        .bytes(RoleListBuilder.wstr(channelId))
        .bytes(RoleListBuilder.wstr(account))
        .bytes(RoleListBuilder.wstr(key))
        .toByteArray();
    client.send(OP_SWITCH_CHANNEL, switchBody);
    client.send(OP_SELECT_PLAYER, encodeSelectName(actor.name()));
    waitForCharacterSelected(ctx, actor.charId());
    client.drainAvailable(60);
    return client;
  }

  private static void waitForCharacterSelected(GameContext ctx, int charId) throws Exception {
    long deadline = System.nanoTime() + 2_000_000_000L;
    while (System.nanoTime() < deadline) {
      for (Session s : ctx.sessions().byStage(Stage.GAME)) {
        if (s.characterId() == charId) {
          return;
        }
      }
      Thread.sleep(10);
    }
    throw new AssertionError("Timed out waiting for character selection: " + charId);
  }

  private static GameContext openGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void disconnectTestActors(Database db, Actors actors) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    for (Actor a : List.of(
        actors.lowLvl(), actors.lowCp(), actors.leader(), actors.mate(),
        actors.fullBag(), actors.probe())) {
      RaidInstanceService.onDisconnect(dao, a.charId());
    }
  }

  private static byte[] encodeCreateRaidBody(String title, String regionId, boolean isRecruit) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title))
        .bytes(RoleListBuilder.wstr(regionId))
        .u8(isRecruit ? 1 : 0)
        .toByteArray();
  }

  private static byte[] encodeSelectName(String name) {
    byte[] utf16 = name.getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer buf = ByteBuffer.allocate(2 + utf16.length).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) name.length());
    buf.put(utf16);
    return buf.array();
  }

  private static String readWideString(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Map<String, Object> decodeReply(int c2sOpcode, Packet reply) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && reply.opcode() == schema.s2cOpcode(),
        "unexpected reply opcode 0x" + Integer.toHexString(reply.opcode()));
    return P12BinaryWireCodec.decodeReply(schema, reply.body());
  }

  private static RaidInstanceService.RaidLootGrant findGrant(
      List<RaidInstanceService.RaidLootGrant> grants, int charId) {
    for (var g : grants) {
      if (g.characterId() == charId) {
        return g;
      }
    }
    throw new AssertionError("Missing loot grant for characterId=" + charId);
  }

  private static long asLong(Object val) {
    check(val instanceof Number, "expected numeric field but got " + val);
    return ((Number) val).longValue();
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void cleanupDirectory(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = new ArrayList<>();
      stream.forEach(paths::add);
      for (int i = paths.size() - 1; i >= 0; i--) {
        Files.deleteIfExists(paths.get(i));
      }
    }
  }

  private static boolean containsUtf16Le(byte[] haystack, String needle) {
    byte[] pat = needle.getBytes(StandardCharsets.UTF_16LE);
    for (int i = 0; i <= haystack.length - pat.length; i++) {
      boolean match = true;
      for (int j = 0; j < pat.length; j++) {
        if (haystack[i + j] != pat[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return true;
      }
    }
    return false;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class TcpClient implements AutoCloseable {
    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final List<Packet> backlog = new ArrayList<>();
    private ICryptor enc;
    private ICryptor dec;

    TcpClient(String host, int port) throws Exception {
      this.socket = new Socket();
      this.socket.setTcpNoDelay(true);
      this.socket.connect(new InetSocketAddress(host, port), 2000);
      this.in = new DataInputStream(socket.getInputStream());
      this.out = socket.getOutputStream();
    }

    void handshake() throws Exception {
      Packet who = readFrame(2000);
      check(who.opcode() == WhoAreYou.OPCODE, "first server frame must be WhoAreYou");
      WhoAreYou.Parsed parsed = WhoAreYou.parse(who.body());
      this.enc = CryptorFactory.serverDownlink(parsed.encKey());
      this.dec = CryptorFactory.clientUplink(parsed.decKey());
    }

    void send(int opcode, byte[] body) throws Exception {
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      if (enc != null) {
        enc.encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
      out.write(frame);
      out.flush();
    }

    Packet awaitOpcode(int targetOpcode, int timeoutMs) throws Exception {
      Packet found = pollOpcode(targetOpcode, timeoutMs);
      check(found != null, "Timed out waiting for opcode " + targetOpcode);
      return found;
    }

    Packet pollOpcode(int targetOpcode, int timeoutMs) throws Exception {
      for (int i = 0; i < backlog.size(); i++) {
        if (backlog.get(i).opcode() == targetOpcode) {
          return backlog.remove(i);
        }
      }
      long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
      while (System.nanoTime() < deadline) {
        int remainMs = Math.max(1, (int) ((deadline - System.nanoTime()) / 1_000_000L));
        try {
          Packet pkt = readFrame(remainMs);
          if (pkt.opcode() == targetOpcode) {
            return pkt;
          }
          backlog.add(pkt);
        } catch (SocketTimeoutException timeout) {
          return null;
        }
      }
      return null;
    }

    void drainAvailable(int quietMs) throws Exception {
      while (pollOpcode(-1, quietMs) != null) {
        // Drain until quiet window expires.
      }
      backlog.clear();
    }

    private Packet readFrame(int timeoutMs) throws Exception {
      socket.setSoTimeout(timeoutMs);
      byte[] header = new byte[4];
      in.readFully(header);
      int totalLen = FrameCodec.peekTotalLength(header);
      check(totalLen >= FrameCodec.HEADER_LEN, "invalid frame len=" + totalLen);
      byte[] tail = new byte[totalLen - 4];
      in.readFully(tail);
      if (dec != null) {
        dec.decodeInPlace(tail, 0, tail.length);
      }
      int opcode = (tail[0] & 0xFF) | ((tail[1] & 0xFF) << 8);
      byte[] body = new byte[tail.length - 2];
      System.arraycopy(tail, 2, body, 0, body.length);
      return new Packet(opcode, body);
    }

    @Override
    public void close() throws Exception {
      try {
        socket.close();
      } catch (EOFException ignored) {
        // Socket already closed by peer.
      }
    }
  }
}
