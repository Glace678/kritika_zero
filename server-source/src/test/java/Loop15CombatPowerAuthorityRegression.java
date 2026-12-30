// 【模块职责】回归验证 Loop 15 服务端权威战力闭环（INV-8 防伪造 0x140C 与平行迷宫进本修订版本强制校验）。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 与最小资源目录，驱动 TownCombatPowerSync、PlayerStatusCalculator、P12WaveRouter 与 DungeonEntry。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 执行，验证 INV-8、脱装陈旧快照拦截与正常换装峰值流程。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;

public final class Loop15CombatPowerAuthorityRegression {
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final long SPOOFED_DPS = 9_999_999_999L;

  private Loop15CombatPowerAuthorityRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("Loop15 regression failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("loop15-combat-power-authority-");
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
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db, view)) {
        seedFixtureData(ctx);
        testInv8VillageDpsAntiSpoofAndMonotonicPeak(ctx);
        testParallelMazeStaleSessionSnapshotRejected(ctx);
        testUnavailableAuthoritativePowerPreservesPeak(ctx);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
      System.out.println("LOOP15_COMBAT_POWER_AUTHORITY_REGRESSION OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testInv8VillageDpsAntiSpoofAndMonotonicPeak(GameContext ctx) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    CharacterDao.Character hero = ctx.characters().findById(1L);
    check(hero != null, "seed character 1 must exist");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1L, STAGE_VILLAGE, channel);
      long basePower = TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, hero);
      check(basePower > 0L && basePower < SPOOFED_DPS, "base authoritative power must be positive: " + basePower);

      // (a) INV-8: spoofed 0x140C(9999999999) via P12WaveHandlers with GameContext must be overridden
      var route = P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS);
      Packet spoofPacket = new Packet(
          P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(SPOOFED_DPS).toByteArray());
      Map<String, Object> overrides = P12WaveHandlers.applyBusinessLogic(ctx, dao, session, route, spoofPacket);
      long replyVal = ((Number) overrides.get("Value")).longValue();
      long persistedPeak = P12CombatStageService.peakVillageDps(dao, 1);
      check(replyVal == basePower && replyVal != SPOOFED_DPS,
          "reply Value must equal server authoritative power (" + basePower + "), got " + replyVal);
      check(persistedPeak == basePower && persistedPeak != SPOOFED_DPS,
          "persisted village_dps_peak must equal server authoritative power (" + basePower + "), got " + persistedPeak);

      // Also verify live P12WaveRouter.tryHandle path never writes spoofed value
      check(P12WaveRouter.tryHandle(ctx, session, spoofPacket), "P12WaveRouter.tryHandle must handle 0x140C");
      P12WaveRouter.flushBatchEngine(ctx.database());
      check(P12CombatStageService.peakVillageDps(dao, 1) == basePower,
          "P12WaveRouter.tryHandle must not persist spoofed 0x140C value");

      // (c) Normal town gear upgrade: equip high-attack weapon, verify authoritative power rises & peak updates
      equipHighPowerWeapon(ctx, 1L);
      long equippedPower = TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, hero);
      check(equippedPower > basePower,
          "equipped weapon must increase authoritative combat power: base=" + basePower + " equipped=" + equippedPower);

      // Even if client sends a tiny value (1L), server computes equippedPower and updates peak
      Packet lowClientPacket = new Packet(
          P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(1L).toByteArray());
      Map<String, Object> equippedOverrides = P12WaveHandlers.applyBusinessLogic(ctx, dao, session, route, lowClientPacket);
      check(((Number) equippedOverrides.get("Value")).longValue() == equippedPower,
          "reply Value must equal equipped authoritative power");
      check(P12CombatStageService.peakVillageDps(dao, 1) == equippedPower,
          "village_dps_peak must update monotonically to equippedPower");

      // Unequip weapon and send spoofed 9999999999 again: peak stays at equippedPower, reply drops to basePower
      unequipHighPowerWeapon(ctx, 1L);
      Map<String, Object> unequippedOverrides = P12WaveHandlers.applyBusinessLogic(ctx, dao, session, route, spoofPacket);
      check(((Number) unequippedOverrides.get("Value")).longValue() == basePower,
          "after unequip, reply Value must reflect current unequipped authoritative power");
      check(P12CombatStageService.peakVillageDps(dao, 1) == equippedPower,
          "after unequip, village_dps_peak must preserve higher legitimate peak");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testParallelMazeStaleSessionSnapshotRejected(GameContext ctx) throws Exception {
    CharacterDao.Character hero = ctx.characters().findById(2L);
    check(hero != null, "seed character 2 must exist");

    // Equip high-power weapon on character 2 so authoritative power exceeds Step 5 RequiredDPS (2000)
    equipHighPowerWeapon(ctx, 2L);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, 2L, STAGE_VILLAGE, channel);
      long highPower = TownCombatPowerSync.computeAuthoritativeCombatPower(ctx, session, hero);
      check(highPower >= 2000L, "equipped character 2 must exceed maze step 5 requiredDps=2000, got " + highPower);
      String equippedRevision = session.actorStatusPublishedRevision();
      Map<String, Double> staleHighStats = session.actorStatusValues();
      check(equippedRevision != null && !equippedRevision.isBlank() && !staleHighStats.isEmpty(),
          "session must hold equipped revision and status values");

      // Verify PlayerStatusCalculator.freshStatus reuses session values when revision matches
      var snapEquipped = ctx.equipment().snapshot(2L);
      PlayerStatusCalculator.Result matched = ctx.playerStatuses().freshStatus(
          ctx.classCodeOf(hero.classId()), hero.level(), snapEquipped, equippedRevision, staleHighStats);
      check(equippedRevision.equals(matched.revision()), "matching revision should preserve revision");

      // Now unequip weapon in DB WITHOUT refreshing session.actorStatusValues / actorStatusPublishedRevision!
      unequipHighPowerWeapon(ctx, 2L);
      // Confirm session still holds stale high-power values before DungeonEntry check
      check(equippedRevision.equals(session.actorStatusPublishedRevision()),
          "precondition: session still has stale revision before maze entry");

      // (b) Attempt to enter Step 5 parallel maze with stale high-power session snapshot -> MUST BE REJECTED
      var mazeReq = new StartStagePacket.Result(
          ItemHash.of(STAGE_MAZE), true, "", 1, false, false, true, false, 5, 0);
      var denied = DungeonEntry.authorize(ctx, session, mazeReq);
      check(denied == null, "unequipped character with stale high-power session snapshot must be rejected from maze step 5");

      // Verify session status & revision were forcibly refreshed to the new low-power DB state
      check(!equippedRevision.equals(session.actorStatusPublishedRevision()),
          "DungeonEntry must refresh stale session.actorStatusPublishedRevision");
      double refreshedAtk = session.actorStatusValues().getOrDefault("AttackPower", 0.0);
      double staleAtk = staleHighStats.getOrDefault("AttackPower", 0.0);
      check(refreshedAtk < staleAtk,
          "DungeonEntry must refresh session.actorStatusValues to lower unequipped AttackPower: "
              + refreshedAtk + " vs " + staleAtk);

      // (c) Re-equip qualifying weapon -> DungeonEntry must now ALLOW Step 5 parallel maze entry
      equipHighPowerWeapon(ctx, 2L);
      var allowed = DungeonEntry.authorize(ctx, session, mazeReq);
      check(allowed != null, "re-equipped character meeting requiredDps must be allowed into maze step 5");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testUnavailableAuthoritativePowerPreservesPeak(GameContext ctx) {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    // Seed a legitimate existing peak for nonexistent character 999
    dao.upsertProgressionState(999, "village_dps_peak", "1234", 1234);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session ghost = makeSession(999, 999L, STAGE_VILLAGE, channel);
      var route = P12BinaryWireCodec.route(P12CombatStageService.OP_CHANGE_VILLAGE_DPS);
      Packet spoofPacket = new Packet(
          P12CombatStageService.OP_CHANGE_VILLAGE_DPS, new PacketWriter().u64(SPOOFED_DPS).toByteArray());
      Map<String, Object> overrides = P12WaveHandlers.applyBusinessLogic(ctx, dao, ghost, route, spoofPacket);
      check(((Number) overrides.get("Value")).longValue() == 1234L,
          "unavailable authoritative status must reply with existingPeak");
      check(P12CombatStageService.peakVillageDps(dao, 999) == 1234L,
          "unavailable authoritative status must preserve existingPeak and reject spoofed value");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void equipHighPowerWeapon(GameContext ctx, long charId) throws Exception {
    execSql(ctx,
        "UPDATE character_inventory SET equipped=1 WHERE character_id=" + charId + " AND item_id='Item_Test_Sword_High'",
        "INSERT OR REPLACE INTO character_equipment(character_id, slot, equip_id, instance_id)"
            + " SELECT " + charId + ", 'MAIN_WEAPON', 9001, id FROM character_inventory"
            + " WHERE character_id=" + charId + " AND item_id='Item_Test_Sword_High' LIMIT 1",
        "UPDATE p3_status_revision SET revision=revision+1 WHERE character_id=" + charId);
  }

  private static void unequipHighPowerWeapon(GameContext ctx, long charId) throws Exception {
    execSql(ctx,
        "DELETE FROM character_equipment WHERE character_id=" + charId + " AND slot='MAIN_WEAPON'",
        "UPDATE character_inventory SET equipped=0 WHERE character_id=" + charId + " AND item_id='Item_Test_Sword_High'",
        "UPDATE p3_status_revision SET revision=revision+1 WHERE character_id=" + charId);
  }

  private static Session makeSession(int charId, long accountId, String stage, EmbeddedChannel channel) {
    Session s = new Session("loop15-" + charId, channel, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 100);
    s.account("u" + accountId);
    s.currentStage(stage);
    s.villageEntry(STAGE_VILLAGE.equals(stage));
    return s;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39048, 39046, 39045,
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
    Path repoFormulas = Path.of("resource-minimal/Common/Script/Formula");
    Files.copy(repoFormulas.resolve("PlayerStatus.lua"), formulaDir.resolve("PlayerStatus.lua"));
    Files.copy(repoFormulas.resolve("UpdateStatus.lua"), formulaDir.resolve("UpdateStatus.lua"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 1.0 + avgMultikill * 1.0; end\n");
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
            <item><key value="5"/><value>
              <NpcLevel value="70"/><StageClearExp value="500"/><BossItemBundleId value=""/>
              <RequiredDPS value="2000"/><EntranceFee value="100"/>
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
              + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
              + " EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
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
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, item_level INTEGER NOT NULL DEFAULT 1, grade TEXT DEFAULT 'LEGEND', attack_power REAL, src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL, PRIMARY KEY(level, status_key))");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LEGEND', durability REAL NOT NULL DEFAULT 100.0, enhance_level INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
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
      st.execute("CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress(character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL, period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, mode, content_id, period))");
      st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
      st.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL, status_key TEXT NOT NULL, value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, status_key))");
      org.jfzr.data.dao.QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId, ActionListId) VALUES(1, 10, 'WARRIOR', 'Strength', 'WARRIOR')",
        "INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
            + " (1,'AttackPower','Int','(0, 99999999)'),"
            + " (2,'MaxHp','Int','(1, 99999999)'),"
            + " (3,'MaxMp','Int','(0, 99999999)'),"
            + " (4,'Strength','Int','(0, 99999999)'),"
            + " (5,'AttackSpeed','Float','(0, 1000)'),"
            + " (6,'CriticalRating','Float','(0, 99999999)'),"
            + " (7,'CriticalBonusRate','Float','(0, 10)'),"
            + " (8,'CriticalDamageRate','Float','(0, 100)'),"
            + " (9,'CriticalDamageRatePlusToMonster','Float','(0, 100)'),"
            + " (10,'DamagePlusRate','Float','(0, 100)'),"
            + " (11,'DamagePlus','Float','(0, 99999999)'),"
            + " (12,'DamageMinusRate','Float','(0, 100)'),"
            + " (13,'DamageMinus','Float','(0, 99999999)'),"
            + " (14,'TierAttackPower','Float','(0, 99999999)')",
        "INSERT INTO ItemInfo(row_id, Id, src_file, EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId, EquipInfo_MaxDurability)"
            + " VALUES(1, 'Item_Test_Sword_High', '', 'AttackPower', '5000', '', '100')",
        "INSERT INTO item_detail(equip_id, item_def_id, item_level, grade, attack_power, src_file)"
            + " VALUES(9001, 'Item_Test_Sword_High', 70, 'LEGEND', 5000.0, '')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo VALUES"
            + " (1,'TestVillage','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'TestStageMaze','STAGE','1','true','10','false','(1,99)','0','false','m.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),"
            + " (2,'StageInfo','2','0','Sector01','0,0,0','m.sec'),"
            + " (3,'StageInfo','2','1','SectorBoss','0,0,0','mb.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT INTO stage_difficulty_rule(stage_id, difficulty) VALUES('TestVillage','NORMAL'),('TestStageMaze','NORMAL')",
        "INSERT INTO account(id, login, password_hash) VALUES(1,'u1','h'),(2,'u2','h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES"
            + " (1, 1, 0, 'TownHero', 10, 10, 10000),"
            + " (2, 2, 0, 'MazeHero', 10, 10, 10000)",
        "INSERT INTO p3_status_revision(character_id, revision) VALUES(1, 1),(2, 1)",
        "INSERT INTO character_stage_license(character_id, stage_id, difficulty, oid, license_type, source) VALUES"
            + " (1,'TestStageMaze','NORMAL',101,'STAGE','seed'),"
            + " (2,'TestStageMaze','NORMAL',102,'STAGE','seed')",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, item_row_id, item_serial, stack_count, equipped) VALUES"
            + " (1, 0, 0, 'Item_Test_Sword_High', 9001, 1001, 1, 0),"
            + " (2, 0, 0, 'Item_Test_Sword_High', 9001, 2001, 1, 0),"
            + " (2, 0, 1, '" + TICKET_ID + "', 0, 2002, 5, 0)");
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
