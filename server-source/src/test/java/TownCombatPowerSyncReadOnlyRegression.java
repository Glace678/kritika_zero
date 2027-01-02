/* 【模块职责】端到端回归验证 TownCombatPowerSync 严格只读契约、DungeonEntry 拒绝过期快照及 ActorEquipmentStatusSync 完整同步。
 * 【上游入口与下游输出】在隔离临时 SQLite 与资源目录驱动 TownCombatPowerSync、DungeonEntry、ActorEquipmentStatusSync 与 L063 守卫。
 * 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录并恢复系统属性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server-source 后用 javac + java 执行本类 main，全项 PASS 方可交付。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.DailyGrants;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L063_TownCombatPowerReadOnlyGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownCombatPowerSyncReadOnlyRegression {
  private static final String STAGE_VILLAGE = "Ep01Village01";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final String WEAPON_ID = "Weapon_ReadOnly_Probe";

  private TownCombatPowerSyncReadOnlyRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("TownCombatPowerSync read-only regression failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("town-cp-readonly-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    try {
      prepareResources(resRoot);
      System.setProperty("jfzr.resourceRoot", resRoot.toString());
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
        seedFixtureData(ctx);
        testReadOnlyQueryDungeonDenyAndPublishSync(ctx);
        testMissingTableFailsClosed(ctx);
      }
      System.out.println("TOWN_COMBAT_POWER_SYNC_READONLY_REGRESSION OK");
    } finally {
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
      deleteRecursive(tempRoot);
    }
  }

  private static void testReadOnlyQueryDungeonDenyAndPublishSync(GameContext ctx)
      throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    String classCode = ctx.classCodeOf(character.classId());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1L, channel);
      ctx.sessions().claimAccountOwnership(session);

      // 1. Equip weapon (+8000 AttackPower, +5000 MaxHp, +250 DamagePlus) and publish.
      equipWeapon(ctx, 1L);
      session.equipmentSnapshot(ctx.equipment().snapshot(1L));
      ActorEquipmentStatusSync.publish(ctx, session);

      List<Packet> initialStatus = drainStatusPackets(channel);
      check(initialStatus.size() == 1, "initial publish must send 1 0x221A packet");
      String oldRevision = session.actorStatusPublishedRevision();
      Map<String, Double> oldValues = Map.copyOf(session.actorStatusValues());
      double highMaxHp = oldValues.getOrDefault("MaxHp", 0.0);
      check(oldRevision != null && !oldRevision.isBlank(), "oldRevision must be populated");
      check(
          Double.valueOf(250.0).equals(oldValues.get("DamagePlus")),
          "equipped snapshot must include DamagePlus=250.0");
      check(
          Math.abs(session.combatPlayerHp() - highMaxHp) < 0.001,
          "initial combatPlayerHp must match equipped MaxHp " + highMaxHp);
      long highPower =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, character).orElse(0L);
      check(highPower >= 5000L, "equipped highPower must be >= 5000, got " + highPower);

      // 2. Unequip weapon and query both TownCombatPowerSync overloads (plus null session).
      unequipWeapon(ctx, 1L);
      EquipmentSnapshot unequipped = ctx.equipment().snapshot(1L);
      session.equipmentSnapshot(unequipped);

      OptionalLong guardPower =
          L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
              ctx.database(), ctx.playerStatuses(), session, classCode, character.level(), unequipped);
      OptionalLong ctxPower =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, character);
      OptionalLong dbPower =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx.database(), session, 1);
      OptionalLong nullSessionPower =
          TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, null, character);

      check(guardPower.isPresent(), "guard combat power must be present");
      check(ctxPower.equals(guardPower), "GameContext overload must match guard: " + ctxPower);
      check(dbPower.equals(guardPower), "Database overload must match guard: " + dbPower);
      check(nullSessionPower.equals(guardPower), "null session query must match guard");
      check(ctxPower.getAsLong() < highPower, "unequipped power must drop below equipped power");
      check(drainStatusPackets(channel).isEmpty(), "read-only queries must send 0 0x221A packets");
      check(
          oldRevision.equals(session.actorStatusPublishedRevision()),
          "read-only queries must not mutate actorStatusPublishedRevision");
      check(
          oldValues.equals(session.actorStatusValues()),
          "read-only queries must not mutate actorStatusValues");

      // 3. DungeonEntry.authorize must reject stale snapshot without mutating cursor or currency.
      StartStagePacket.Result highMazeReq = stageReq(STAGE_MAZE, 2);
      var denied = DungeonEntry.authorize(ctx, session, highMazeReq);
      check(denied == null, "stale high-power session must be denied for maze step 2");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 500, "gold untouched");
      check(
          queryInt(
                  ctx,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='"
                      + TICKET_ID
                      + "'")
              == 2,
          "maze tickets untouched");
      check(
          oldRevision.equals(session.actorStatusPublishedRevision()),
          "DungeonEntry rejection must not mutate actorStatusPublishedRevision");
      check(
          oldValues.equals(session.actorStatusValues()),
          "DungeonEntry rejection must not mutate actorStatusValues");
      drainAllPackets(channel);

      // 4. Subsequent ActorEquipmentStatusSync.publish must send 0x221A, zero DamagePlus, clamp HP.
      ActorEquipmentStatusSync.publish(ctx, session);
      List<Packet> syncPackets = drainStatusPackets(channel);
      check(syncPackets.size() == 1, "publish after read-only queries must send 1 0x221A packet");
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(syncPackets.get(0).body());
      int damagePlusKey = StatusBundleCodec.statusKey("DamagePlus");
      check(
          Double.valueOf(0.0).equals(bundle.values().get(damagePlusKey)),
          "0x221A must zero removed DamagePlus to 0.0, got " + bundle.values().get(damagePlusKey));
      double newMaxHp = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
      check(
          highMaxHp - newMaxHp >= 4999.0,
          "unequipped MaxHp must drop by 5000, old=" + highMaxHp + " new=" + newMaxHp);
      check(
          Math.abs(session.combatPlayerHp() - newMaxHp) < 0.001,
          "combatPlayerHp must clamp to new MaxHp=" + newMaxHp + ", got " + session.combatPlayerHp());
      check(
          !oldRevision.equals(session.actorStatusPublishedRevision()),
          "publish must advance actorStatusPublishedRevision");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testMissingTableFailsClosed(GameContext ctx) throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    execSql(ctx, "DROP TABLE stage_combat_power_critical_requirement");
    OptionalLong ctxMissing =
        TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, null, character);
    OptionalLong dbMissing =
        TownCombatPowerSync.computeAuthoritativeCombatPower(ctx.database(), null, 1);
    check(ctxMissing.isEmpty(), "missing table must return empty from GameContext overload");
    check(dbMissing.isEmpty(), "missing table must return empty from Database overload");
  }

  private static void equipWeapon(GameContext ctx, long characterId) throws Exception {
    execSql(
        ctx,
        "DELETE FROM equipment_instance_status WHERE instance_id IN"
            + " (SELECT id FROM character_inventory WHERE character_id=" + characterId
            + " AND item_id='" + WEAPON_ID + "')",
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "DELETE FROM character_inventory WHERE character_id=" + characterId
            + " AND item_id='" + WEAPON_ID + "'",
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id,"
            + " item_row_id, stack_count, equipped, item_serial, item_serial_hi)"
            + " VALUES(" + characterId + ", 0, 1, 0, '" + WEAPON_ID + "', 1001, 1, 1, 777, 0)",
        "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id)"
            + " SELECT " + characterId + ", 'MAIN_WEAPON', 1001, id FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='" + WEAPON_ID + "' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'AttackPower', 8000.0, 'fixture' FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='" + WEAPON_ID + "' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'MaxHp', 5000.0, 'fixture' FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='" + WEAPON_ID + "' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'DamagePlus', 250.0, 'fixture' FROM character_inventory"
            + " WHERE character_id=" + characterId + " AND item_id='" + WEAPON_ID + "' LIMIT 1");
  }

  private static void unequipWeapon(GameContext ctx, long characterId) throws Exception {
    execSql(
        ctx,
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "UPDATE character_inventory SET equipped=0 WHERE character_id=" + characterId
            + " AND item_id='" + WEAPON_ID + "'");
  }

  private static List<Packet> drainStatusPackets(EmbeddedChannel channel) {
    List<Packet> result = new ArrayList<>();
    Packet pkt;
    while ((pkt = readOutboundPacket(channel)) != null) {
      if (pkt.opcode() == StatusBundleCodec.OPCODE) {
        result.add(pkt);
      }
    }
    return result;
  }

  private static void drainAllPackets(EmbeddedChannel channel) {
    while (readOutboundPacket(channel) != null) {
      // Drain non-status outbound packets (e.g. dungeon rejection notice).
    }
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
      buf.readUnsignedShortLE();
      int opcode = buf.readUnsignedShortLE();
      byte[] body = new byte[Math.max(0, Math.min(buf.readableBytes(), totalLen - 6))];
      buf.readBytes(body);
      return new Packet(opcode, body);
    } finally {
      buf.release();
    }
  }

  private static Session makeSession(int charId, long accountId, EmbeddedChannel ch) {
    Session s = new Session("readonly-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 100);
    s.account("u" + charId);
    s.currentStage(STAGE_VILLAGE);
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

    Path repoFormulaDir =
        Path.of("resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoFormulaDir)) {
      repoFormulaDir =
          Path.of("../resource-minimal/Common/Script/Formula").toAbsolutePath().normalize();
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
    Files.writeString(
        dbDir.resolve("Item_Weapon_ReadOnly.xml"),
        "<allm><Item><item type=\"Apple::Sdb::ItemInfo\">"
            + "<Id value=\"" + WEAPON_ID + "\"/>"
            + "<IncreaseStatus type=\"associative_array\"/>"
            + "</item></Item></allm>");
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
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipPosition TEXT, Grade TEXT, LimitLevel TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE EquipSlotIndex(slot_name TEXT PRIMARY KEY, slot_index INTEGER NOT NULL)");
      st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT, MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT)");
      st.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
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
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT, name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT, equip_category TEXT, equip_part TEXT, base_status_id TEXT, drop_model_category TEXT, attack_power REAL, uid_lo INTEGER, uid_mid INTEGER, uid_hi INTEGER, src_file TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL, source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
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
      st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot), UNIQUE(character_id, oid))");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress(character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL, period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, mode, content_id, period))");
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(
        ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 10, 'Warrior', 'Strength')",
        "INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
            + " ('percent', 100.0), ('primary_step', 20.0), ('primary_linear', 0.0005),"
            + " ('primary_step_bonus', 0.03), ('attack_factor', 1.0),"
            + " ('critical_BaseProbability', 1.0), ('critical_DeltaPerValueDiff', 1.0),"
            + " ('critical_Min', 0.0), ('critical_Max', 6.0)",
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
            + " VALUES(1001, '" + WEAPON_ID + "', 'Item_Weapon_ReadOnly.xml', 'MAIN_WEAPON', 'LEGEND', '1',"
            + " NULL, NULL, 'Strength', '100')",
        "INSERT INTO item_detail(equip_id, item_def_id, item_level, grade, equip_category, equip_part,"
            + " base_status_id, attack_power, src_file)"
            + " VALUES(1001, '" + WEAPON_ID + "', 60, 'LEGEND', 'WEAPON', 'MAIN_WEAPON', 'Strength', 0.0, 'Item_Weapon_ReadOnly.xml')",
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
        "INSERT INTO account(id, login, password_hash) VALUES(1,'u1','h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(1,1,0,'HeroReadOnly',10,60,500)",
        "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
            + " VALUES(1,'" + DailyGrants.businessDay() + "',0,0)",
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id, stack_count, equipped)"
            + " VALUES(1, 0, 0, 0, '" + TICKET_ID + "', 2, 0)");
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
