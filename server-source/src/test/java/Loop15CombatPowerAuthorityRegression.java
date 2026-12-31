// 【模块职责】端到端回归验证 Loop 15 城镇战力 0x140C 防伪造与平行迷宫进本修订版本强制校验。
// 【上游入口与下游输出】在隔离临时 SQLite 与资源目录驱动 TownCombatPowerSync、StageLobbyStateStore、PlayerStatusCalculator 与 DungeonEntry。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，全项 PASS 方可交付。

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

public final class Loop15CombatPowerAuthorityRegression {
  private static final String STAGE_VILLAGE = "Ep01Village01";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final long SPOOFED_DPS = 9_999_999_999L;

  private Loop15CombatPowerAuthorityRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Loop15 combat power authority regression failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("loop15-cp-authority-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      var ctor =
          GameContext.class.getDeclaredConstructor(
              ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db, view)) {
        try {
          seedFixtureData(ctx);
          testSpoofedVillageDpsBlocked(ctx);
          testUnreadyCharacterPreservesExistingPeak(ctx);
          testStaleSessionSnapshotMazeBypassBlockedAndLegitReequipAllowed(ctx);
          testUnavailableAuthoritativePowerDegradesSafelyInOnlineSyncAndAfterPacket(ctx);
        } finally {
          P12WaveRouter.shutdownBatchEngine(ctx.database());
        }
      }
      System.out.println("LOOP15_COMBAT_POWER_AUTHORITY_REGRESSION OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testSpoofedVillageDpsBlocked(GameContext ctx) throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1L, STAGE_VILLAGE, channel);
      ctx.sessions().claimAccountOwnership(session);
      OptionalLong authOpt =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, character);
      check(authOpt.isPresent() && authOpt.getAsLong() > 0L,
          "authoritative combat power must be positive, got " + authOpt);
      long authoritativePower = authOpt.getAsLong();

      Packet spoofed =
          new Packet(
              P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
              new PacketWriter().u64(SPOOFED_DPS).toByteArray());
      boolean handled = P12WaveRouter.tryHandle(ctx, session, spoofed);
      check(handled, "0x140C must be handled by P12WaveRouter.tryHandle");
      P12WaveRouter.flushBatchEngine(ctx.database());

      Packet reply = readOutboundPacket(channel);
      check(reply != null, "0x140C reply packet must be sent");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS),
              reply.body());
      long replyValue = ((Number) decoded.get("Value")).longValue();
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      long persistedPeak = P12CombatStageService.peakVillageDps(dao, 1);

      check(replyValue != SPOOFED_DPS, "reply Value must not echo spoofed DPS");
      check(replyValue == authoritativePower,
          "reply Value must equal authoritative power " + authoritativePower + ", got " + replyValue);
      check(persistedPeak != SPOOFED_DPS, "persisted village_dps_peak must not store spoofed DPS");
      check(persistedPeak == authoritativePower,
          "persisted village_dps_peak must equal authoritative power "
              + authoritativePower
              + ", got "
              + persistedPeak);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testUnreadyCharacterPreservesExistingPeak(GameContext ctx) {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    int missingCharId = 9999;
    dao.upsertProgressionState(missingCharId, "village_dps_peak", "1234", 1234);

    Session unready = new Session("loop15-unready", null, null);
    unready.characterId(missingCharId);
    unready.accountId(9999L);
    unready.playerSerial(99990);
    unready.account("ghost");
    unready.currentStage(STAGE_VILLAGE);

    List<Packet> sink = new ArrayList<>();
    Packet spoofed =
        new Packet(
            P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
            new PacketWriter().u64(SPOOFED_DPS).toByteArray());
    P12WaveRouter.dispatch(ctx.database(), unready, spoofed, sink::add);
    P12WaveRouter.flushBatchEngine(ctx.database());

    check(sink.size() == 1, "unready character should receive 1 reply");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS),
            sink.get(0).body());
    long replyValue = ((Number) decoded.get("Value")).longValue();
    long persistedPeak = P12CombatStageService.peakVillageDps(dao, missingCharId);

    check(replyValue == 1234L, "unready reply Value must preserve existing peak 1234, got " + replyValue);
    check(persistedPeak == 1234L, "unready DB peak must remain 1234, got " + persistedPeak);
  }

  private static void testStaleSessionSnapshotMazeBypassBlockedAndLegitReequipAllowed(GameContext ctx)
      throws Exception {
    CharacterDao.Character character = ctx.characters().findById(2L);
    check(character != null, "character 2 must exist");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, 2L, STAGE_VILLAGE, channel);
      ctx.sessions().claimAccountOwnership(session);

      // 1. Equip high-power weapon in DB and compute authoritative high combat power.
      equipWeapon(ctx, 2L);
      String classCode = ctx.classCodeOf(character.classId());
      PlayerStatusCalculator.Result highStatus =
          ctx.playerStatuses()
              .calculate(classCode, character.level(), ctx.equipment().snapshot(2L));
      session.actorStatusValues(highStatus.values());
      session.actorStatusPublishedRevision(highStatus.revision());
      long highPower =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, character).orElse(0L);
      check(highPower >= 5000L, "equipped weapon should yield highPower >= 5000, got " + highPower);

      // 2. Unequip weapon in DB while leaving STALE high stats and old revision in Session!
      unequipWeapon(ctx, 2L);
      check(highStatus.revision().equals(session.actorStatusPublishedRevision()),
          "session must still hold stale high-power revision before maze entry");

      StartStagePacket.Result highMazeReq = stageReq(STAGE_MAZE, 2);
      var denied = DungeonEntry.authorize(ctx, session, highMazeReq);
      check(denied == null,
          "stale high-power session snapshot must be rejected after unequipping gear");
      check(!highStatus.revision().equals(session.actorStatusPublishedRevision()),
          "DungeonEntry must refresh stale actorStatusPublishedRevision on mismatch");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=2") == 500,
          "rejected maze entry must not deduct gold");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=2 AND item_id='"
              + TICKET_ID + "'") == 2,
          "rejected maze entry must not deduct maze ticket");

      // 3. Re-equip high-power weapon -> both 0x140C peak and Parallel Maze step 2 succeed.
      while (readOutboundPacket(channel) != null) {
        // Drain rejection notice emitted by denied DungeonEntry.authorize above.
      }
      equipWeapon(ctx, 2L);
      Packet villageReq =
          new Packet(
              P12CombatStageService.OP_CHANGE_VILLAGE_DPS,
              new PacketWriter().u64(SPOOFED_DPS).toByteArray());
      check(P12WaveRouter.tryHandle(ctx, session, villageReq), "0x140C after re-equip must succeed");
      P12WaveRouter.flushBatchEngine(ctx.database());
      Packet reply = readOutboundPacket(channel);
      check(reply != null, "re-equipped 0x140C reply packet must be sent");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS),
              reply.body());
      long replyVal = ((Number) decoded.get("Value")).longValue();
      P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
      long peak = P12CombatStageService.peakVillageDps(dao, 2);
      check(replyVal == highPower && peak == highPower,
          "re-equipped 0x140C must record authoritative highPower=" + highPower
              + ", got reply=" + replyVal + " peak=" + peak);

      var allowed = DungeonEntry.authorize(ctx, session, highMazeReq);
      check(allowed != null, "legitimate re-equipped character must be allowed into Parallel Maze step 2");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testUnavailableAuthoritativePowerDegradesSafelyInOnlineSyncAndAfterPacket(
      GameContext ctx) throws Exception {
    // 1. 缺失 ClassInfo 职业记录：在线计算返回 empty，afterPacket 与 sendPacket 不抛未捕获异常且不发 0x140C
    execSql(
        ctx,
        "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(3,'u3','h')",
        "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(3,3,0,'MissingClassHero',999,60,500)");
    CharacterDao.Character missingClassChar = ctx.characters().findById(3L);
    check(missingClassChar != null, "character 3 with missing ClassInfo must exist");

    EmbeddedChannel missingClassChannel = new EmbeddedChannel();
    try {
      Session session = makeSession(3, 3L, STAGE_VILLAGE, missingClassChannel);
      session.actorStatusValues(Map.of("AttackPower", 1000.0, "AttackSpeed", 1.0));
      OptionalLong powerOpt =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, missingClassChar);
      check(
          powerOpt.isEmpty(),
          "missing ClassInfo must return OptionalLong.empty() instead of throwing, got " + powerOpt);

      Packet statusPacket =
          new Packet(
              StatusBundleCodec.OPCODE,
              StatusBundleCodec.build(session.playerSerial(), Map.of("AttackPower", 1000.0)));
      TownCombatPowerSync.afterPacket(ctx, session, statusPacket);
      check(
          readOutboundPacket(missingClassChannel) == null,
          "afterPacket must skip 0x140C when ClassInfo is missing");

      ctx.sendPacket(session, statusPacket);
      List<Packet> sentPackets = drainOutboundPackets(missingClassChannel);
      check(
          sentPackets.size() == 1 && sentPackets.get(0).opcode() == StatusBundleCodec.OPCODE,
          "GameContext.sendPacket must complete without throwing and without emitting 0x140C, got "
              + sentPackets.size());
    } finally {
      missingClassChannel.finishAndReleaseAll();
    }

    // 2. 缺失战力配置表键：在线计算返回 empty，afterPacket 与 sendPacket 安全跳过，同时进本门槛仍 fail-closed 拒绝
    CharacterDao.Character validChar = ctx.characters().findById(2L);
    check(validChar != null, "character 2 must exist");
    EmbeddedChannel missingTableChannel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, 2L, STAGE_VILLAGE, missingTableChannel);
      ctx.sessions().claimAccountOwnership(session);
      session.actorStatusValues(Map.of("AttackPower", 8000.0, "AttackSpeed", 1.2));
      execSql(ctx, "DELETE FROM stage_combat_power_setting WHERE key='attack_factor'");
      try {
        OptionalLong powerOpt =
            TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, validChar);
        check(
            powerOpt.isEmpty(),
            "missing combat power setting must return OptionalLong.empty(), got " + powerOpt);

        Packet statusPacket =
            new Packet(
                StatusBundleCodec.OPCODE,
                StatusBundleCodec.build(session.playerSerial(), Map.of("AttackPower", 8000.0)));
        TownCombatPowerSync.afterPacket(ctx, session, statusPacket);
        check(
            readOutboundPacket(missingTableChannel) == null,
            "afterPacket must skip 0x140C when combat power setting table is incomplete");

        ctx.sendPacket(session, statusPacket);
        List<Packet> sentPackets = drainOutboundPackets(missingTableChannel);
        check(
            sentPackets.size() == 1 && sentPackets.get(0).opcode() == StatusBundleCodec.OPCODE,
            "sendPacket must not throw or emit 0x140C when combat power setting is missing");

        var deniedMaze = DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 2));
        check(
            deniedMaze == null,
            "maze entry gate must remain fail-closed when authoritative combat power is empty");
      } finally {
        execSql(
            ctx,
            "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES('attack_factor', 1.0)");
      }
    } finally {
      missingTableChannel.finishAndReleaseAll();
    }

    // 3. 溢出与超过 (float) Long.MAX_VALUE 的属性：afterPacket 必须安全跳过，禁止饱和下发 Long.MAX_VALUE
    EmbeddedChannel overflowChannel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, 2L, STAGE_VILLAGE, overflowChannel);
      // 3a. 超过 Float.MAX_VALUE 触发 clamped=true
      session.actorStatusValues(Map.of("AttackPower", 1.0E38, "AttackSpeed", 100.0));
      Packet statusPacket =
          new Packet(
              StatusBundleCodec.OPCODE,
              StatusBundleCodec.build(session.playerSerial(), Map.of("AttackPower", 1000.0)));
      TownCombatPowerSync.afterPacket(ctx, session, statusPacket);
      check(
          readOutboundPacket(overflowChannel) == null,
          "afterPacket must skip 0x140C when authoritative combat power is clamped");

      // 3b. 有限但 >= (float) Long.MAX_VALUE（会触发 float 转 long 饱和为 Long.MAX_VALUE）
      session.actorStatusValues(
          Map.of("AttackPower", 1.0E20, "AttackSpeed", 100.0, "CriticalDamageRate", 1.5));
      TownCombatPowerSync.afterPacket(ctx, session, statusPacket);
      check(
          readOutboundPacket(overflowChannel) == null,
          "afterPacket must skip 0x140C when combat power >= (float) Long.MAX_VALUE");
    } finally {
      overflowChannel.finishAndReleaseAll();
    }
  }

  private static List<Packet> drainOutboundPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Packet next;
    while ((next = readOutboundPacket(channel)) != null) {
      packets.add(next);
    }
    return packets;
  }

  private static void equipWeapon(GameContext ctx, long characterId) throws Exception {
    execSql(
        ctx,
        "DELETE FROM equipment_instance_status WHERE instance_id IN"
            + " (SELECT id FROM character_inventory WHERE character_id=" + characterId + " AND item_id='Weapon_High_Power')",
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "DELETE FROM character_inventory WHERE character_id=" + characterId + " AND item_id='Weapon_High_Power'",
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id, item_row_id, stack_count, equipped, item_serial, item_serial_hi)"
            + " VALUES(" + characterId + ", 0, 1, 0, 'Weapon_High_Power', 1001, 1, 1, 777, 0)",
        "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id)"
            + " SELECT " + characterId + ", 'MAIN_WEAPON', 1001, id FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='Weapon_High_Power' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'AttackPower', 8000.0, 'fixture' FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='Weapon_High_Power' LIMIT 1");
  }

  private static void unequipWeapon(GameContext ctx, long characterId) throws Exception {
    execSql(
        ctx,
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "UPDATE character_inventory SET equipped=0 WHERE character_id=" + characterId
            + " AND item_id='Weapon_High_Power'");
  }

  private static Packet readOutboundPacket(EmbeddedChannel channel) {
    Object msg = channel.readOutbound();
    if (msg == null) {
      return null;
    }
    if (msg instanceof Packet p) {
      return p;
    }
    ByteBuf buf = (ByteBuf) msg;
    try {
      int totalLen = buf.readUnsignedShortLE();
      buf.readUnsignedShortLE(); // header flags
      int opcode = buf.readUnsignedShortLE();
      byte[] body = new byte[Math.max(0, Math.min(buf.readableBytes(), totalLen - 6))];
      buf.readBytes(body);
      return new Packet(opcode, body);
    } finally {
      buf.release();
    }
  }

  private static Session makeSession(int charId, long accountId, String stage, EmbeddedChannel ch) {
    Session s = new Session("loop15-" + charId, ch, org.jfzr.session.Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 100);
    s.account("u" + charId);
    s.currentStage(stage);
    s.villageEntry(true);
    return s;
  }

  private static StartStagePacket.Result stageReq(String stageId, int mazeStep) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, false, false, true, false, mazeStep, 0);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));

    Path repoFormulaDir = Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoFormulaDir)) {
      repoFormulaDir = Path.of("../resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    }
    try (var stream = Files.list(repoFormulaDir)) {
      for (Path src : stream.toList()) {
        if (Files.isRegularFile(src)) {
          Files.copy(src, formulaDir.resolve(src.getFileName()));
        }
      }
    }

    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), minimalStageXml(STAGE_MAZE));
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), minimalMazeXml());
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), minimalChaosTowerXml());
    Files.writeString(
        dbDir.resolve("Item_Weapon_Test.xml"),
        "<allm><Item><item type=\"Apple::Sdb::ItemInfo\">"
            + "<Id value=\"Weapon_High_Power\"/>"
            + "<IncreaseStatus type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"8000\"/></item>"
            + "</IncreaseStatus>"
            + "</item></Item></allm>");
  }

  private static String minimalChaosTowerXml() {
    return "<allm><ChaosTowerInfo>"
        + "<StageId value=\"ChaosTower_Rank\"/><Enable value=\"true\"/><NpcLevel value=\"10\"/>"
        + "<CandidateStageInfos><item><key value=\"TestStageMaze\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
        + "<FloorInfos><item><key value=\"1\"/><value>"
        + "<item><key value=\"1\"/><value><NpcStatusBonus/><RewardId value=\"R1\"/></value></item>"
        + "</value></item></FloorInfos>"
        + "<RewardTable><item><key value=\"R1\"/><value><item><key value=\"Gold\"/><value value=\"10\"/></item></value></item></RewardTable>"
        + "<SelectBuffListOnFloor/><BuffTable/>"
        + "</ChaosTowerInfo></allm>";
  }

  private static String minimalStageXml(String stageId) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="%s"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="m.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="mb.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """.formatted(stageId);
  }

  private static String minimalMazeXml() {
    return """
        <allm><ParallelMazeInfo>
          <StageId value="TestStageMaze"/>
          <StageClearLimitMinutes value="10"/>
          <BossSectorOpenPoint value="100"/>
          <NpcPopValueRange value="(1, 2)"/>
          <NpcPopCountPerSector value="(1, 2)"/>
          <NpcPopCombineRadius value="5.0"/>
          <TimeOverRewardRate value="0.5"/>
          <DefaultClearStep value="1"/>
          <BonusStepCount value="1"/>
          <AbilityInfo><WithinTimeLimitClearPoint value="1"/><TimeoutClearPoint value="1"/><MaxPointLimit value="10"/></AbilityInfo>
          <SpecialBuffIds/>
          <StepInfos>
            <item><key value="1"/><value>
              <NpcLevel value="10"/><StageClearExp value="100"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="2"/><value>
              <NpcLevel value="60"/><StageClearExp value="500"/><BossItemBundleId value=""/>
              <RequiredDPS value="5000"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 10)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="B1"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="TestStageMaze"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
          </CandidateStageInfos>
        </ParallelMazeInfo></allm>
        """;
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT, BaseStatusId TEXT, ActionListId TEXT)");
      st.execute("CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
              + " EquipPosition TEXT, Grade TEXT, LimitLevel TEXT,"
              + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
              + " EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE EquipSlotIndex(slot_name TEXT PRIMARY KEY, slot_index INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      st.execute("CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment ("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
              + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail ("
              + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT,"
              + " name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT,"
              + " equip_category TEXT, equip_part TEXT, base_status_id TEXT,"
              + " drop_model_category TEXT, attack_power REAL, uid_lo INTEGER, uid_mid INTEGER,"
              + " uid_hi INTEGER, src_file TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
              + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW',"
              + " durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
              + " equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
              + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL,"
              + " status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL,"
              + " PRIMARY KEY(instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status("
              + "level INTEGER NOT NULL, status_key TEXT NOT NULL,"
              + " factor REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_status_by_level("
              + "level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config("
              + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL,"
              + " source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + " oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot), UNIQUE(character_id, oid))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
              + " value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress("
              + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL,"
              + " period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, mode, content_id, period))");
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    String today = LocalDate.now().toString();
    execSql(
        ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 10, 'Warrior', 'Strength')",
        "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
            + " ('percent', 100.0),"
            + " ('primary_step', 20.0),"
            + " ('primary_linear', 0.0005),"
            + " ('primary_step_bonus', 0.03),"
            + " ('attack_factor', 1.0),"
            + " ('critical_BaseProbability', 1.0),"
            + " ('critical_DeltaPerValueDiff', 1.0),"
            + " ('critical_Min', 0.0),"
            + " ('critical_Max', 6.0)",
        "INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(60, 1791.95)",
        "INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
            + " (1,'AttackPower','Int','(0, 999999999)'),"
            + " (2,'AttackSpeed','Float','(0, 1000)'),"
            + " (3,'Strength','Int','(0, 999999)'),"
            + " (4,'CriticalRating','Int','(0, 999999)'),"
            + " (5,'CriticalDamageRate','Float','(0, 100)'),"
            + " (6,'CriticalDamageRatePlusToMonster','Float','(0, 100)'),"
            + " (7,'CriticalBonusRate','Float','(0, 100)'),"
            + " (8,'DamagePlusRate','Float','(0, 100)'),"
            + " (9,'DamagePlus','Int','(0, 999999999)'),"
            + " (10,'DamageMinusRate','Float','(0, 100)'),"
            + " (11,'DamageMinus','Int','(0, 999999999)'),"
            + " (12,'TierAttackPower','Int','(0, 999999999)'),"
            + " (13,'MaxHp','Int','(1, 999999999)'),"
            + " (14,'MaxMp','Int','(1, 999999999)')",
        "INSERT INTO ItemInfo(row_id, Id, src_file, EquipPosition, Grade, LimitLevel,"
            + " EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId, EquipInfo_MaxDurability)"
            + " VALUES(1001, 'Weapon_High_Power', 'Item_Weapon_Test.xml', 'MAIN_WEAPON', 'LEGEND', '1',"
            + " 'AttackPower', '8000', 'Strength', '100')",
        "INSERT INTO item_detail(equip_id, item_def_id, item_level, grade, equip_category, equip_part,"
            + " base_status_id, attack_power, src_file)"
            + " VALUES(1001, 'Weapon_High_Power', 60, 'LEGEND', 'WEAPON', 'MAIN_WEAPON', 'Strength', 8000.0, 'Item_Weapon_Test.xml')",
        "INSERT INTO EquipSlotIndex(slot_name, slot_index) VALUES('MAIN_WEAPON', 0)",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo VALUES"
            + " (1,'Ep01Village01','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'TestStageMaze','STAGE','1','true','10','false','(1,99)','0','false','m.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),"
            + " (2,'StageInfo','2','0','Sector01','0,0,0','m.sec'),"
            + " (3,'StageInfo','2','1','SectorBoss','0,0,0','mb.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')",
        "INSERT INTO account(id, login, password_hash) VALUES(1,'u1','h'),(2,'u2','h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(1,1,0,'Hero1',10,60,500),(2,2,0,'Hero2',10,60,500)",
        "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
            + " VALUES(1,'" + DailyGrants.businessDay() + "',0,0),(2,'" + DailyGrants.businessDay() + "',0,0)",
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id, stack_count, equipped)"
            + " VALUES(2, 0, 0, 0, '" + TICKET_ID + "', 2, 0)");
    // Ensure today variable is used only if needed; businessDay already seeded above.
    check(!today.isBlank(), "date valid");
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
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
