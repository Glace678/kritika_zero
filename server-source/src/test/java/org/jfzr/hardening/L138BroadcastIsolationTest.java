// 【模块职责】回归验证同城玩家同步（TownServiceRouter）与进本下马广播（StageLifecycleRouter）的逐目标异常隔离与空通道守卫。
// 【上游入口与下游输出】独立临时 SQLite + EmbeddedChannel + 真实 GameHandler / TownServiceRouter / StageLifecycleRouter。
// 【线程模型与不变量】同 EventLoop 同步发包抛 RuntimeException 不中断后续健康玩家与尾部 3872/StageData 下发；空通道静默跳过。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 org.jfzr.hardening.L138BroadcastIsolationTest 与 RouteExceptionIsolationRegression。
package org.jfzr.hardening;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L138BroadcastIsolationTest {
  private static final String VILLAGE = "Ep01Village01";
  private static final String SECTOR = "Sector01";
  private static final String DUNGEON = "ReentryStage01";
  private static final String BIKE_ID = "Vehicle_Perm_Bike";
  private static final int OP_OTHER_PLAYER = 24299;
  private static final int OP_VILLAGE_POSITIONS = 3872;
  private static final int OP_STAGE_ENTER_MID = 0xD20F;
  private static final int OP_STAGE_START = 36249;

  private static int assertions;

  private L138BroadcastIsolationTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.setProperty("jfzr.p9.aoi", "false");
    Path root = Files.createTempDirectory("l138-broadcast-iso-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      verifyTownOtherPlayersIsolation(ctx, handler, channels);
      verifyDismountBroadcastIsolationAndStageData(ctx, handler, channels);
      System.out.println("L138_BROADCAST_ISOLATION PASS assertions=" + assertions);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyTownOtherPlayersIsolation(
      GameContext ctx, GameHandler handler, List<EmbeddedChannel> channels) throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      EmbeddedChannel viewerCh = newChannel(channels);
      EmbeddedChannel healthyACh = newChannel(channels);
      EmbeddedChannel brokenCh = newChannel(channels);
      EmbeddedChannel healthyBCh = newChannel(channels);

      Session viewer = registerTownSession(ctx, handler, viewerCh, 1L, 1001, "user1");
      registerTownSession(ctx, handler, healthyACh, 2L, 1002, "user2");
      // Null-channel peer must be silently skipped by isVisibleOtherPlayer without NPE or warn log.
      registerTownSession(ctx, handler, null, 3L, 1003, "user3");
      // Blank-account peer triggers IllegalArgumentException in RoleBusinessFrames.snapshot().
      Session broken = registerTownSession(ctx, handler, brokenCh, 4L, 1004, "user4");
      broken.account("");
      registerTownSession(ctx, handler, healthyBCh, 5L, 1005, "user5");

      Method sendActualOtherPlayers =
          Class.forName("org.jfzr.handler.TownServiceRouter")
              .getDeclaredMethod("sendActualOtherPlayers", GameHandler.class, Session.class);
      sendActualOtherPlayers.setAccessible(true);
      sendActualOtherPlayers.invoke(null, handler, viewer);

      List<Packet> outbound = drainAll(viewerCh);
      long otherPlayerFrames =
          outbound.stream().filter(p -> p.opcode() == OP_OTHER_PLAYER).count();
      long positionFrames =
          outbound.stream().filter(p -> p.opcode() == OP_VILLAGE_POSITIONS).count();

      check(
          otherPlayerFrames == 2L,
          "viewer must receive 2 healthy other-player frames (24299), got "
              + otherPlayerFrames
              + " warns="
              + appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
      check(
          positionFrames == 1L,
          "viewer must receive trailing 3872 position frame, got " + positionFrames);
      check(
          outbound.get(outbound.size() - 1).opcode() == OP_VILLAGE_POSITIONS,
          "trailing packet must be 3872 position sync");

      long brokenWarns =
          appender.list.stream()
              .filter(e -> e.getLevel() == Level.WARN)
              .map(ILoggingEvent::getFormattedMessage)
              .filter(
                  m ->
                      m.contains("failed to sync other player")
                          && m.contains("peer=" + broken.id())
                          && m.contains("characterId=4"))
              .count();
      long nullChannelWarns =
          appender.list.stream()
              .filter(e -> e.getLevel() == Level.WARN)
              .map(ILoggingEvent::getFormattedMessage)
              .filter(m -> m.contains("characterId=3"))
              .count();
      check(brokenWarns == 1L, "expected 1 warn log for broken peer, got " + brokenWarns);
      check(nullChannelWarns == 0L, "null-channel peer must not emit warn log, got " + nullChannelWarns);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      clearSessions(ctx, channels);
    }
  }

  private static void verifyDismountBroadcastIsolationAndStageData(
      GameContext ctx, GameHandler handler, List<EmbeddedChannel> channels) throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
      EmbeddedChannel riderCh = newChannel(channels);
      EmbeddedChannel healthyPeerACh = newChannel(channels);
      EmbeddedChannel failingPeerCh = new FailingWriteChannel();
      channels.add(failingPeerCh);
      EmbeddedChannel healthyPeerBCh = newChannel(channels);

      Session rider = registerTownSession(ctx, handler, riderCh, 1L, 1001, "user1");
      registerTownSession(ctx, handler, healthyPeerACh, 2L, 1002, "user2");
      Session failingPeer = registerTownSession(ctx, handler, failingPeerCh, 3L, 1003, "user3");
      registerTownSession(ctx, handler, healthyPeerBCh, 4L, 1004, "user4");

      // Mount rider in town before entering dungeon.
      var mountOutcome = VehicleValidationService.validateAndBuild(ctx.database(), 1L, 1001, bikeHash);
      check(mountOutcome.allowed(), "rider must mount vehicle before dungeon entry");

      // Enter dungeon via StageLifecycleRouter (0xD20F) -> deliverCommittedEntry -> dismount + StageData.
      dispatch(handler, rider, riderCh, startStage(DUNGEON, 1, true, false));

      check(!rider.villageEntry() && DUNGEON.equals(rider.currentStage()), "rider transitioned to dungeon");
      check(riderCh.isOpen() && riderCh.isActive(), "rider channel stayed open after peer broadcast failure");

      List<Packet> riderPackets = drainAll(riderCh);
      List<Packet> riderDismounts =
          riderPackets.stream().filter(p -> p.opcode() == VehicleValidationService.OP_RIDE_VEHICLE).toList();
      boolean riderGotStageData =
          riderPackets.stream().anyMatch(p -> p.opcode() == OP_STAGE_START);

      List<Packet> peerADismounts = drainRidePackets(healthyPeerACh);
      List<Packet> peerBDismounts = drainRidePackets(healthyPeerBCh);

      check(riderDismounts.size() == 1, "rider must receive 0x1089 dismount frame");
      checkRidePacket(riderDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "rider dismount");
      check(riderGotStageData, "rider must still receive StageData (36249) after peer broadcast exception");
      check(peerADismounts.size() == 1, "healthy town peer A must receive 0x1089 dismount");
      check(peerBDismounts.size() == 1, "healthy town peer B must receive 0x1089 dismount");
      checkRidePacket(peerADismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "peer A dismount");
      checkRidePacket(peerBDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "peer B dismount");

      long broadcastWarns =
          appender.list.stream()
              .filter(e -> e.getLevel() == Level.WARN)
              .map(ILoggingEvent::getFormattedMessage)
              .filter(
                  m ->
                      m.contains("failed to broadcast dismount")
                          && m.contains("clientSession=" + rider.id())
                          && m.contains("peer=" + failingPeer.id())
                          && m.contains("stage=" + VILLAGE))
              .count();
      check(broadcastWarns == 1L, "expected 1 warn log for failing dismount peer, got " + broadcastWarns);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      clearSessions(ctx, channels);
    }
  }

  private static final class FailingWriteChannel extends EmbeddedChannel {
    @Override
    public ChannelFuture writeAndFlush(Object msg) {
      ReferenceCountUtil.release(msg);
      throw new IllegalStateException("simulated same-eventloop sendPacket failure");
    }
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static Session registerTownSession(
      GameContext ctx, GameHandler handler, EmbeddedChannel channel, long charId, int serial, String account)
      throws Exception {
    Session session = new Session("l138-" + charId + "-" + serial, channel, Stage.GAME);
    session.account(account);
    session.accountId(charId);
    var role = ctx.characters().findById(charId);
    check(role != null, "character must exist: " + charId);
    session.selectCharacter(role);
    session.playerSerial(serial);
    session.villageEntry(true);
    session.identityFrameSent(true);
    session.currentStage(VILLAGE);
    session.combatSector(SECTOR);
    session.combatPlayerHp(1000.0);
    float[] pos = new float[] {1.0f * charId, 0.0f, 2.0f * charId};
    float[] dir = new float[] {0.0f, 0.0f, 1.0f};
    session.sceneIdentity(
        new RoleBusinessFrames.Scene(
            serial, 1, 0, "PLAYER", pos[0], pos[1], pos[2], dir[0], dir[1], dir[2], 1.0f, 1.0f, 1.0f, 0, true, true));
    session.scenePosition(pos);
    session.sceneDirection(dir);
    ctx.sessions().add(session);
    if (channel != null) {
      ctx.sessions().claimAccountOwnership(session);
    }
    var aoiField = GameHandler.class.getDeclaredField("aoi");
    aoiField.setAccessible(true);
    var aoi = (org.jfzr.net.aoi.SpatialAoiGrid.Scenes) aoiField.get(handler);
    if (aoi != null) {
      aoi.update(session);
    }
    return session;
  }

  private static void clearSessions(GameContext ctx, List<EmbeddedChannel> channels) {
    for (Session s : List.copyOf(ctx.sessions().byStage(Stage.GAME))) {
      ctx.sessions().remove(s);
    }
    for (EmbeddedChannel ch : channels) {
      drainAll(ch);
    }
  }

  private static Packet startStage(String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        OP_STAGE_ENTER_MID,
        new PacketWriter()
            .u32(ItemHash.of(stageId))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static void dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
  }

  private static List<Packet> drainRidePackets(EmbeddedChannel channel) {
    return drainAll(channel).stream()
        .filter(p -> p.opcode() == VehicleValidationService.OP_RIDE_VEHICLE)
        .toList();
  }

  private static List<Packet> drainAll(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        check(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        packets.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return packets;
  }

  private static void checkRidePacket(
      Packet packet, int expectedResult, int expectedSerial, int expectedHash, String label) {
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " 12-byte body");
    check(result == expectedResult, label + " result=" + result);
    check(serial == expectedSerial, label + " serial=" + serial);
    check(hash == expectedHash, label + " hash=" + hash);
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(
        dbDir.resolve("Stage/ReentryStage01.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"ReentryStage01\"/><StageType value=\"Normal\"/><StartingSectorId value=\"Sector01\"/>"
            + "<StartingPosition value=\"(0,0)\"/><Level value=\"1\"/>"
            + "<Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
            + "<IsBossSector value=\"true\"/>"
            + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\">"
            + "<NpcId value=\"TestMob\"/><Position value=\"(10,0)\"/><Direction value=\"(0,0,1)\"/>"
            + "</item></PopInfos></item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate></item>"
            + "</StageDifficultySettings></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/ReentryStage01.xml\"/></StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"1\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path formulaDst = resources.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDst);
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (!Files.isDirectory(formulaSrc)) {
      formulaSrc = Path.of("../resource-minimal/Common/Script/Formula");
    }
    if (Files.isDirectory(formulaSrc)) {
      try (var files = Files.list(formulaSrc)) {
        for (Path src : files.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formulaDst.resolve(src.getFileName()));
          }
        }
      }
    } else {
      Files.writeString(
          formulaDst.resolve("ScoreFomula.lua"),
          "function CalculateScore(avgChainkill, avgMultikill)\n"
              + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
              + "end\n",
          java.nio.charset.StandardCharsets.ISO_8859_1);
    }
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement s = conn.createStatement()) {
      VehicleValidationService.ensureSchema(conn);
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
      s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(row_id INTEGER PRIMARY KEY, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL, reset_time TEXT DEFAULT '06:00:00')");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER DEFAULT 1,pet TEXT DEFAULT '')");
      s.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER,PRIMARY KEY(character_id,tab,slot))");
      s.execute("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER,selector INTEGER,hidden INTEGER,PRIMARY KEY(character_id,selector))");
      s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,tutorial_id TEXT NOT NULL,PRIMARY KEY(character_id,tutorial_id))");
      s.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY,suppress_notice INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER, membership_expire TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER, part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER, source TEXT, PRIMARY KEY(character_id, part_type))");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(scope, field_path))");
      s.execute("CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL)");
      var groupSlots = org.jfzr.protocol.RoleProtocolDefaults.equipmentGroupSlots();
      for (int idx = 0; idx < groupSlots.size(); idx++) {
        s.execute("INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(" + idx + "," + groupSlots.get(idx) + ")");
      }
      s.execute("CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER, scope TEXT, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(character_id, scope, field_path))");
      s.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('capture_stage','ReentryStage01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,1,48,0,'GeneralInfo_CN.xml')");
      s.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1,150,'06:00:00')");
      s.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE',0),('',0),('BRONZE',0)");
      s.execute("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','50','test'),('novice_join_level','99','test'),('novice_id','NOVICE','test'),('novice_level','1','test'),('novice_capacity','100','test')");
      s.execute("INSERT OR IGNORE INTO protocol_frame_sequence VALUES('village.data',0,345)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'ReentryStage01','STAGE','Sector01','(0,0)','(0,0,4,4)','100','200','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','/Test/V1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','Sector01','(0,0,0)','/Test/S1','true')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','3','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','Strength','WARRIOR_ACT','Stand','Stand',0,'(1,1,1)')");
      s.execute("INSERT OR IGNORE INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),(2,'CriticalRating','Float',''),(3,'Strength','Float',''),(4,'MaxHp','Float',''),(5,'MaxMp','Float',''),(6,'Defense','Float','')");
      s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('ReentryStage01','NORMAL')");

      for (int i = 1; i <= 5; i++) {
        s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(" + i + ",'user" + i + "','x',0,0)");
        s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(" + i + "," + i + ",0,'Hero" + i + "',1,10,0,100)");
        s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(" + i + ",1,'Ep01Village01')");
        s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(" + i + ",10)");
      }
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'ReentryStage01','NORMAL',1,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES(1,'" + BIKE_ID + "',9001)");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
