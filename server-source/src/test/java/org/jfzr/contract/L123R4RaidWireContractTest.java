// 【模块职责】验证 R4 团本真实 TCP 链路、S2C_SET_RAID_INFO 强类型容器解包与结算冷重启契约。
// 【上游入口与下游输出】通过 L123ResourceRootResolver 定位 resource-minimal，驱动隔离 TcpService+GameHandler 并校验 RaidInstanceService 编解码与落库。
// 【线程模型与不变量】使用临时隔离 SQLite 与回环随机端口，try/finally 恢复全部系统属性并清理临时目录，零修改生产代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 S2C_SET_RAID_INFO 字段布局或团本准入/结算逻辑后，在仓库根目录与 server-source 各跑本测试验证。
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
import java.util.Comparator;
import java.util.LinkedHashMap;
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
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WhoAreYou;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L123R4RaidWireContractTest {
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int S2C_CREATE_RAID = 46760;
  private static final int S2C_REQ_JOIN_RAID = 39482;
  private static final int S2C_ANSWER_JOIN = 51593;
  private static final int S2C_JOIN_WAITING = 8593;
  private static final int S2C_START_RAID_REPLY = 25251;
  private static final int TAG_RAID_INFO = 23418;
  private static final int TYPE_RAID_INFO = 801;
  private static final int TAG_MEMBERS = 27739;
  private static final int TYPE_MEMBER_ELEM = 35970;
  private static final int TAG_LOGOUT_TIME = 9145;
  private static final int TAG_CLEAR_LIMIT_TIME = 45820;
  private static final int TAG_STAGE_INFOS = 2695;
  private static final int TYPE_STAGE_INFO_VAL = OpcodeHash.hash16("Apple::Raid::RaidStageInfo");
  private static final String REGION_PRIMARY = "RgRd01";
  private static final String BOSS_ITEM = "BossCore";

  private record Actor(String login, long accountId, int charId, String name) {}
  private record Actors(Actor lowLvl, Actor lowCp, Actor leader, Actor mate, Actor fullBag) {}
  private record StageInfoEntry(int stageNumber, int stageState, int progressPoint) {}
  private record DecodedSetRaidInfo(
      int serial,
      long leaderOidAccount,
      int memberCount,
      String title,
      int raidState,
      String regionId,
      boolean isRecruit,
      int stepNumber,
      List<StageInfoEntry> stageInfos,
      int progressPoint) {}
  private record SettlementReceipt(
      int raidSerial,
      String weekKey,
      long leaderGold,
      long leaderDia,
      long mateGold,
      long mateDia,
      long fullBagGold,
      long fullBagDia) {}

  private L123R4RaidWireContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    verifyResourceRootResolverContract();
    Path tempDir = Files.createTempDirectory("l123-r4-raid-wire-");
    Path dbPath = tempDir.resolve("raid_wire.db");
    Path resRoot = L123ResourceRootResolver.resolve();
    Map<String, String> savedProps = captureProperties(
        "jfzr.db.path", "jfzr.resource.root", "jfzr.keepalive.enabled",
        "jfzr.bind.address", "jfzr.advertise.host");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    System.setProperty("jfzr.bind.address", "127.0.0.1");
    System.setProperty("jfzr.advertise.host", "127.0.0.1");

    try {
      ServerConfig config = ServerConfig.load();
      Actors actors;
      SettlementReceipt receipt;
      try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
        bootstrapDatabase(db, resRoot);
        actors = seedActors(db);
        receipt = runLiveTcpAndSettlementPhase(config, db, actors);
      } finally {
        NpcClassifier.bindDatabase(null);
      }
      verifyColdRestartPersistence(dbPath, actors, receipt);
    } finally {
      restoreProperties(savedProps);
      cleanupDirectory(tempDir);
    }
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    System.out.printf("PASS L123R4RaidWireContractTest elapsedMs=%d%n", elapsedMs);
  }

  private static void verifyResourceRootResolverContract() throws Exception {
    Path tmp = Files.createTempDirectory("l123-res-resolver-");
    try {
      Path envDir = Files.createDirectories(tmp.resolve("env-res"));
      Path propDir = Files.createDirectories(tmp.resolve("prop-res"));
      Path parentRes = Files.createDirectories(tmp.resolve("resource-minimal"));
      Path childCwd = Files.createDirectories(tmp.resolve("server-source"));
      check(envDir.equals(L123ResourceRootResolver.resolve(envDir.toString(), propDir.toString(), childCwd)),
          "env JFZR_RESOURCE_ROOT must take highest priority");
      check(propDir.equals(L123ResourceRootResolver.resolve(null, propDir.toString(), childCwd)),
          "prop jfzr.resource.root must take priority over cwd/parent");
      check(parentRes.equals(L123ResourceRootResolver.resolve(null, null, childCwd)),
          "parent ../resource-minimal must resolve when cwd lacks resource-minimal");
      Path isolated = Files.createDirectories(tmp.resolve("empty-a").resolve("empty-b"));
      boolean threw = false;
      try {
        L123ResourceRootResolver.resolve("/nonexistent/l123-env", "/nonexistent/l123-prop", isolated);
      } catch (IllegalStateException expected) {
        threw = expected.getMessage().contains("env:JFZR_RESOURCE_ROOT")
            && expected.getMessage().contains("prop:jfzr.resource.root")
            && expected.getMessage().contains("cwd:resource-minimal")
            && expected.getMessage().contains("parent:../resource-minimal");
      }
      check(threw, "missing resource root must throw diagnostic exception listing all probed paths");
    } finally {
      cleanupDirectory(tmp);
    }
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
          int raidSerial = runTcpCreateJoinStartAndVerifyWire(leaderCli, mateCli, fullBagCli, actors);
          P12WaveRouter.flushBatchEngine(db);
          return verifySettlementAndSavepoint(new P12WaveStateDao(db), actors, raidSerial);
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

  private static int runTcpCreateJoinStartAndVerifyWire(
      TcpClient leaderCli, TcpClient mateCli, TcpClient fullBagCli, Actors actors)
      throws Exception {
    leaderCli.send(RaidInstanceService.OP_CREATE_RAID, encodeCreateRaidBody("L123R4Raid", REGION_PRIMARY, true));
    int[] hdr = parseCreateRaidHeader(leaderCli.awaitOpcode(S2C_CREATE_RAID, 2000).body());
    check(hdr[0] == 0 && hdr[1] == 0 && hdr[2] > 0, "leader create raid ok with positive serial");
    int raidSerial = hdr[2];

    approveMemberOverTcp(leaderCli, mateCli, actors.mate().charId(), raidSerial);
    approveMemberOverTcp(leaderCli, fullBagCli, actors.fullBag().charId(), raidSerial);
    readyAndEnterWaiting(leaderCli, mateCli);
    readyAndEnterWaiting(leaderCli, fullBagCli);

    mateCli.drainAvailable(20);
    leaderCli.send(RaidInstanceService.OP_START_RAID, new byte[0]);
    Packet startReply = leaderCli.awaitOpcode(S2C_START_RAID_REPLY, 2000);
    check(Long.valueOf(0L).equals(asLong(decodeReply(RaidInstanceService.OP_START_RAID, startReply).get("Result"))),
        "0xC4F9 start raid ok");

    check(mateCli.awaitOpcode(RaidInstanceService.S2C_START_RAID, 2000).opcode() == RaidInstanceService.S2C_START_RAID,
        "mate received S2C_START_RAID");
    Packet s2cInfo = mateCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
    verifyDecodedSetRaidInfo(decodeSetRaidInfo(s2cInfo.body()), raidSerial, actors.leader().accountId());
    return raidSerial;
  }

  private static void verifyDecodedSetRaidInfo(
      DecodedSetRaidInfo info, int expectedSerial, long expectedLeaderAcc) {
    check(info.serial() == expectedSerial, "SetRaidInfo Serial mismatch: " + info.serial());
    check(info.leaderOidAccount() == expectedLeaderAcc, "SetRaidInfo LeaderOidAccount mismatch");
    check(info.memberCount() == 3, "SetRaidInfo Members count expected 3, got " + info.memberCount());
    check("L123R4Raid".equals(info.title())
            && REGION_PRIMARY.equals(info.regionId())
            && !info.isRecruit(),
        "SetRaidInfo Title/RegionId/IsRecruit mismatch: title="
            + info.title() + ", regionId=" + info.regionId() + ", isRecruit=" + info.isRecruit());
    check(info.raidState() == 1, "SetRaidInfo RaidState expected 1 (IN_PROGRESS), got " + info.raidState());
    check(info.stepNumber() == 1, "SetRaidInfo StepNumber expected 1, got " + info.stepNumber());
    check(info.progressPoint() == 0, "SetRaidInfo ProgressPoint expected 0, got " + info.progressPoint());
    check(info.stageInfos().size() == 3,
        "SetRaidInfo StageInfos expected 3 items, got " + info.stageInfos().size());
    for (int i = 0; i < 3; i++) {
      StageInfoEntry entry = info.stageInfos().get(i);
      int expectedStage = i + 1;
      int expectedState = expectedStage == 1 ? 1 : 0;
      check(entry.stageNumber() == expectedStage
              && entry.stageState() == expectedState
              && entry.progressPoint() == 0,
          "StageInfos[" + i + "] mismatch: " + entry);
    }
  }

  private static DecodedSetRaidInfo decodeSetRaidInfo(byte[] body) {
    PacketReader r = new PacketReader(body);
    check(r.u16() == TAG_RAID_INFO && r.u16() == TYPE_RAID_INFO, "RaidInfo struct_hdr mismatch");
    int serial = (int) r.u32();
    long leaderAcc = r.u64();
    int memberCount = readTypedMembers(r);
    String title = readWideString(r);
    int raidState = (int) r.u32();
    String regionId = readWideString(r);
    readWideString(r); // WaitingVillageId
    boolean isRecruit = r.u8() == 1;
    int stepNumber = (int) r.u32();
    check(r.u16() == TAG_CLEAR_LIMIT_TIME && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "ClearLimitTime DateTime header mismatch");
    r.u64();
    List<StageInfoEntry> stageInfos = readTypedStageInfosMap(r);
    int progressPoint = (int) r.u32();
    check(r.remaining() == 0, "Unread bytes after S2C_SET_RAID_INFO: " + r.remaining());
    return new DecodedSetRaidInfo(
        serial, leaderAcc, memberCount, title, raidState, regionId,
        isRecruit, stepNumber, stageInfos, progressPoint);
  }

  private static int readTypedMembers(PacketReader r) {
    check(r.u16() == TAG_MEMBERS && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "Members array header mismatch");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i) && r.u16() == TYPE_MEMBER_ELEM,
          "Members[" + i + "] element tag/type mismatch");
      r.u64();
      r.u64();
      readWideString(r);
      r.u32();
      check(r.u16() == TAG_LOGOUT_TIME && r.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
          "Members[" + i + "] LogoutTime DateTime header mismatch");
      r.u64();
      r.u32();
      r.u32();
      r.u64();
      r.u8();
      r.u8();
      r.u32();
      r.u32();
      r.u8();
    }
    return count;
  }

  private static List<StageInfoEntry> readTypedStageInfosMap(PacketReader r) {
    check(r.u16() == TAG_STAGE_INFOS && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG,
        "StageInfos map header mismatch");
    int count = (int) r.u32();
    List<StageInfoEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int stageNumber = (int) r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i) && r.u16() == TYPE_STAGE_INFO_VAL,
          "StageInfos[" + i + "] value tag/type mismatch");
      int stageState = (int) r.u32();
      int progress = (int) r.u32();
      entries.add(new StageInfoEntry(stageNumber, stageState, progress));
    }
    return List.copyOf(entries);
  }

  private static SettlementReceipt verifySettlementAndSavepoint(
      P12WaveStateDao dao, Actors actors, int raidSerial) throws Exception {
    fillConsumeTab(dao, actors.fullBag().charId());
    String weekKey = RaidInstanceService.weekKey(Instant.now());
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.leader().charId(), 9000L), "leader dmg");
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.mate().charId(), 7000L), "mate dmg");
    check(RaidInstanceService.recordCombatDamage(dao, raidSerial, actors.fullBag().charId(), 5000L), "fullBag dmg");
    int maxPhases = queryInt(dao, "SELECT max_phases FROM raid_instance WHERE raid_serial=" + raidSerial);
    for (int step = 1; step < maxPhases; step++) {
      var snap = RaidInstanceService.completeCurrentStage(dao, raidSerial, "Stg" + step, 35);
      check(snap != null && snap.currentPhase() == step + 1, "stage advanced to " + (step + 1));
    }
    boolean fullBagRejected = false;
    try {
      RaidInstanceService.settleCombatClear(dao, raidSerial, weekKey, 1001L, 101L, BOSS_ITEM);
    } catch (BusinessRejectionException expected) {
      fullBagRejected = "raid_inventory_full".equals(expected.getMessage());
    }
    check(fullBagRejected, "R4 settlement must reject atomically with raid_inventory_full when bag is full");
    check("IN_PROGRESS".equals(queryStr(dao,
        "SELECT state FROM raid_instance WHERE raid_serial=" + raidSerial)),
        "rolled-back settlement must keep raid_instance IN_PROGRESS");
    check(queryLong(dao, "SELECT COALESCE(SUM(gold + dia),0) FROM game_character") == 0L,
        "rolled-back settlement must leave all member wallets unchanged");

    freeOneConsumeSlot(dao, actors.fullBag().charId());
    var clear = RaidInstanceService.settleCombatClear(dao, raidSerial, weekKey, 1001L, 101L, BOSS_ITEM);
    check(clear.grants().size() == 3 && clear.inventoryFullMembers().isEmpty(),
        "after freeing slot, all 3 contributors must settle atomically");
    var leaderGrant = findGrant(clear.grants(), actors.leader().charId());
    var mateGrant = findGrant(clear.grants(), actors.mate().charId());
    var fullBagGrant = findGrant(clear.grants(), actors.fullBag().charId());
    boolean rejected = false;
    try {
      RaidInstanceService.completeRaidClear(dao, raidSerial, weekKey, 100L, 10L, BOSS_ITEM);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "double settlement must be rejected");
    return new SettlementReceipt(
        raidSerial, weekKey,
        leaderGrant.goldReward(), leaderGrant.diaReward(),
        mateGrant.goldReward(), mateGrant.diaReward(),
        fullBagGrant.goldReward(), fullBagGrant.diaReward());
  }

  private static void freeOneConsumeSlot(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "DELETE FROM character_inventory WHERE character_id=? AND tab=1 AND slot_index=31")) {
      ps.setInt(1, characterId);
      check(ps.executeUpdate() == 1, "expected to free 1 consume slot for fullBag actor");
    }
  }

  private static void verifyColdRestartPersistence(
      Path dbPath, Actors actors, SettlementReceipt receipt) throws Exception {
    try (Database reopened = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(reopened);
      check("CLEARED".equals(queryStr(dao,
          "SELECT state FROM raid_instance WHERE raid_serial=" + receipt.raidSerial())),
          "cold restart: raid_instance stays CLEARED");
      check(queryLong(dao, "SELECT gold FROM game_character WHERE id=" + actors.leader().charId()) == receipt.leaderGold()
              && queryLong(dao, "SELECT gold FROM game_character WHERE id=" + actors.mate().charId()) == receipt.mateGold()
              && queryLong(dao, "SELECT gold FROM game_character WHERE id=" + actors.fullBag().charId()) == receipt.fullBagGold(),
          "cold restart: settlement wallets persisted");
      check(RaidInstanceService.isLockedOut(dao, actors.leader().charId(), REGION_PRIMARY, receipt.weekKey())
              && RaidInstanceService.isLockedOut(dao, actors.mate().charId(), REGION_PRIMARY, receipt.weekKey())
              && RaidInstanceService.isLockedOut(dao, actors.fullBag().charId(), REGION_PRIMARY, receipt.weekKey()),
          "cold restart: weekly lockout state persisted for all settled members");
    }
  }

  private static void approveMemberOverTcp(
      TcpClient leaderCli, TcpClient memberCli, int memberCharId, int raidSerial) throws Exception {
    memberCli.send(RaidInstanceService.OP_REQ_JOIN_RAID, new PacketWriter().u32(raidSerial).toByteArray());
    check(Long.valueOf(0L).equals(
        asLong(decodeReply(RaidInstanceService.OP_REQ_JOIN_RAID, memberCli.awaitOpcode(S2C_REQ_JOIN_RAID, 2000)).get("Result"))),
        "member join request accepted");
    leaderCli.send(RaidInstanceService.OP_ANSWER_JOIN, new PacketWriter().u64(memberCharId).u32(1).toByteArray());
    check(Long.valueOf(0L).equals(
        asLong(decodeReply(RaidInstanceService.OP_ANSWER_JOIN, leaderCli.awaitOpcode(S2C_ANSWER_JOIN, 2000)).get("Result"))),
        "leader approve join accepted");
    leaderCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
  }

  private static void readyAndEnterWaiting(TcpClient leaderCli, TcpClient memberCli) throws Exception {
    memberCli.send(RaidInstanceService.OP_CHANGE_READY, new byte[0]);
    memberCli.awaitOpcode(RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, 2000);
    leaderCli.awaitOpcode(RaidInstanceService.S2C_CHANGE_RAID_READY_STATE, 2000);
    memberCli.send(RaidInstanceService.OP_JOIN_WAITING, new byte[0]);
    memberCli.awaitOpcode(S2C_JOIN_WAITING, 2000);
    leaderCli.awaitOpcode(RaidInstanceService.S2C_SET_RAID_INFO, 2000);
  }

  private static void bootstrapDatabase(Database db, Path resRoot) throws Exception {
    db.applySchema();
    LoginProtocolMigration.apply(db, resRoot.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : List.of(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)",
          "INSERT OR IGNORE INTO ClassInfo VALUES (1, '11', 'WARRIOR', 'FixtureStage')",
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT, DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)",
          "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)",
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "INSERT OR IGNORE INTO gameplay_setting VALUES ('default_village', 'FixtureVillage')",
          "CREATE TABLE IF NOT EXISTS class_skill(class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)",
          "CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn INTEGER)",
          "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT, slot INTEGER, skill_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 0, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)",
          "CREATE TABLE IF NOT EXISTS rank_combat_power(character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL, class_type INTEGER NOT NULL, level INTEGER NOT NULL, guild_name TEXT NOT NULL, combat_power INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)",
          "INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "INSERT OR REPLACE INTO ItemInfo VALUES(201, '" + BOSS_ITEM + "', 'CONSUME_TAB', 99, 0, 'HIGH', 0),(205, 'FillerItem', 'CONSUME_TAB', 1, 0, 'LOW', 0)")) {
        st.execute(sql);
      }
    }
  }

  private static Actors seedActors(Database db) throws Exception {
    return new Actors(
        createActor(db, "l123r4_low_lvl", "LowLvlHero", 45, 25000L),
        createActor(db, "l123r4_low_cp", "LowCpHero", 70, 5000L),
        createActor(db, "l123r4_leader", "RaidLeader", 70, 25000L),
        createActor(db, "l123r4_mate", "RaidMate", 68, 22000L),
        createActor(db, "l123r4_fullbag", "FullBagMate", 65, 18000L));
  }

  private static Actor createActor(Database db, String login, String name, int level, long cp) throws Exception {
    var acc = new AccountDao(db).findOrCreate(login, "");
    var ch = new CharacterDao(db).create(acc.id(), 0, name, 11);
    int charId = Math.toIntExact(ch.id());
    try (Connection conn = db.open();
        PreparedStatement up = conn.prepareStatement("UPDATE game_character SET level=?, gold=0, dia=0 WHERE id=?");
        PreparedStatement rank = conn.prepareStatement(
            "INSERT INTO rank_combat_power VALUES(?,?,?,?,?,?,?)")) {
      up.setInt(1, level);
      up.setInt(2, charId);
      up.executeUpdate();
      rank.setInt(1, charId);
      rank.setString(2, name);
      rank.setInt(3, 11);
      rank.setInt(4, level);
      rank.setString(5, "L123Guild");
      rank.setLong(6, cp);
      rank.setLong(7, System.currentTimeMillis());
      rank.executeUpdate();
    }
    return new Actor(login, acc.id(), charId, name);
  }

  private static void fillConsumeTab(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) VALUES(?,?,?,?,0,'FillerItem',205,'LOW',0,1,0,1)")) {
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

  private static TcpClient connectAndSelect(GameContext ctx, int port, Actor actor) throws Exception {
    Session ticket = new Session("ticket-" + actor.login(), null, Stage.GATEWAY);
    ticket.account(actor.login());
    PacketReader reader = new PacketReader(ctx.loginFrames().allowSwitchChannel(ticket).body());
    reader.u32();
    String channelId = readWideString(reader);
    String account = readWideString(reader);
    String key = readWideString(reader);
    TcpClient client = new TcpClient("127.0.0.1", port);
    client.handshake();
    client.send(OP_SWITCH_CHANNEL, new PacketWriter()
        .bytes(RoleListBuilder.wstr(channelId))
        .bytes(RoleListBuilder.wstr(account))
        .bytes(RoleListBuilder.wstr(key)).toByteArray());
    client.send(OP_SELECT_PLAYER, encodeSelectName(actor.name()));
    waitForCharacterSelected(ctx, actor.charId());
    client.drainAvailable(40);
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

  private static int[] parseCreateRaidHeader(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    int cond = (int) r.u32();
    r.u16();
    r.u16();
    return new int[] {result, cond, (int) r.u32()};
  }

  private static GameContext openGameContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void disconnectTestActors(Database db, Actors actors) {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    for (Actor a : List.of(actors.lowLvl(), actors.lowCp(), actors.leader(), actors.mate(), actors.fullBag())) {
      RaidInstanceService.onDisconnect(dao, a.charId());
    }
  }

  private static byte[] encodeCreateRaidBody(String title, String regionId, boolean isRecruit) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title)).bytes(RoleListBuilder.wstr(regionId))
        .u8(isRecruit ? 1 : 0).toByteArray();
  }

  private static byte[] encodeSelectName(String name) {
    byte[] utf16 = name.getBytes(StandardCharsets.UTF_16LE);
    return ByteBuffer.allocate(2 + utf16.length).order(ByteOrder.LITTLE_ENDIAN)
        .putShort((short) name.length()).put(utf16).array();
  }

  private static String readWideString(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Map<String, Object> decodeReply(int c2sOpcode, Packet reply) {
    var schema = P12BinaryWireCodec.route(c2sOpcode);
    check(schema != null && reply.opcode() == schema.s2cOpcode(), "unexpected reply opcode " + reply.opcode());
    return P12BinaryWireCodec.decodeReply(schema, reply.body());
  }

  private static RaidInstanceService.RaidLootGrant findGrant(
      List<RaidInstanceService.RaidLootGrant> grants, int charId) {
    return grants.stream().filter(g -> g.characterId() == charId).findFirst()
        .orElseThrow(() -> new AssertionError("Missing loot grant for characterId=" + charId));
  }

  private static long asLong(Object val) {
    check(val instanceof Number, "expected numeric field but got " + val);
    return ((Number) val).longValue();
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection c = dao.database().open(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static Map<String, String> captureProperties(String... keys) {
    Map<String, String> saved = new LinkedHashMap<>();
    for (String key : keys) {
      saved.put(key, System.getProperty(key));
    }
    return saved;
  }

  private static void restoreProperties(Map<String, String> saved) {
    for (var entry : saved.entrySet()) {
      if (entry.getValue() == null) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
  }

  private static void cleanupDirectory(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("R4 RAID WIRE CONTRACT FAILED: " + message);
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
        // Peer already closed the TCP connection.
      }
    }
  }
}
