/* 【模块职责】红队 L063 回归与模糊套件，验证城镇战力纯只读守卫绝不污染会话同步游标且保留 0.0 归零键集。
 * 【上游入口与下游输出】在隔离临时 SQLite 与最小公式目录中驱动 L063_TownCombatPowerReadOnlyGuard 与 ActorEquipmentStatusSync。
 * 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server-source 后用 javac + java 执行本类 main，全项 PASS 方可交付。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L063_TownCombatPowerReadOnlyGuard;
import org.jfzr.session.Session;

public final class L063_EquipmentSwapStatFuzzTest_PR1151 {
  private static final long EXPECTED_BASE_POWER = 246L;
  private static final String WEAPON_ID = "Weapon_L063_DamagePlus";
  private static final String STAGE_VILLAGE = "Ep01Village01";

  private L063_EquipmentSwapStatFuzzTest_PR1151() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L063 regression failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l063-readonly-guard-");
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
        seedFixtureData(ctx);
        testExploit3UnequipPreservesCursorAndZerosDamagePlus(ctx);
        testNullSessionAndFailClosedEdges(ctx);
        testRepeatedSwapFuzzNeverMutatesSession(ctx);
      }
      System.out.println("L063_EQUIPMENT_SWAP_STAT_FUZZ_TEST OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testExploit3UnequipPreservesCursorAndZerosDamagePlus(GameContext ctx)
      throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    String classCode = ctx.classCodeOf(character.classId());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1L, channel);
      equipDamagePlusWeapon(ctx, 1L, 250.0, 120.0);
      EquipmentSnapshot equippedSnapshot = ctx.equipment().snapshot(1L);
      session.equipmentSnapshot(equippedSnapshot);
      ActorEquipmentStatusSync.publish(ctx, session);

      List<Packet> initialPackets = drainStatusPackets(channel);
      check(initialPackets.size() == 1, "initial publish must emit 1 0x221A packet");
      String oldRevision = session.actorStatusPublishedRevision();
      check(oldRevision != null && !oldRevision.isBlank(), "oldRevision must be populated");
      check(
          Double.valueOf(250.0).equals(session.actorStatusValues().get("DamagePlus")),
          "equipped session snapshot must carry DamagePlus=250.0");
      check(
          Double.valueOf(120.0).equals(session.actorStatusValues().get("DamagePlusToBossMonster")),
          "equipped session snapshot must carry DamagePlusToBossMonster=120.0");

      unequipWeapon(ctx, 1L);
      EquipmentSnapshot unequippedSnapshot = ctx.equipment().snapshot(1L);
      session.equipmentSnapshot(unequippedSnapshot);

      OptionalLong purePower =
          L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
              ctx.database(),
              ctx.playerStatuses(),
              session,
              classCode,
              character.level(),
              unequippedSnapshot);
      check(
          purePower.isPresent() && purePower.getAsLong() == EXPECTED_BASE_POWER,
          "expected pure combat power " + EXPECTED_BASE_POWER + ", got " + purePower);
      check(
          oldRevision.equals(session.actorStatusPublishedRevision()),
          "computePureCombatPower must NOT mutate session.actorStatusPublishedRevision");
      check(
          Double.valueOf(250.0).equals(session.actorStatusValues().get("DamagePlus")),
          "computePureCombatPower must preserve DamagePlus=250.0 in old session snapshot");
      check(
          session.actorStatusValues().containsKey("DamagePlusToBossMonster"),
          "computePureCombatPower must preserve disappearing stat key in old session snapshot");

      ActorEquipmentStatusSync.publish(ctx, session);
      List<Packet> unequipPackets = drainStatusPackets(channel);
      check(
          unequipPackets.size() == 1,
          "ActorEquipmentStatusSync.publish must emit 0x221A after read-only combat power query");
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(unequipPackets.get(0).body());
      int damagePlusKey = StatusBundleCodec.statusKey("DamagePlus");
      int bossDamageKey = StatusBundleCodec.statusKey("DamagePlusToBossMonster");
      check(
          Double.valueOf(0.0).equals(bundle.values().get(damagePlusKey)),
          "0x221A must zero DamagePlus to 0.0, got " + bundle.values().get(damagePlusKey));
      check(
          Double.valueOf(0.0).equals(bundle.values().get(bossDamageKey)),
          "0x221A must zero disappeared key to 0.0, got " + bundle.values().get(bossDamageKey));
      check(
          !oldRevision.equals(session.actorStatusPublishedRevision()),
          "ActorEquipmentStatusSync.publish must advance actorStatusPublishedRevision");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testNullSessionAndFailClosedEdges(GameContext ctx) throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    String classCode = ctx.classCodeOf(character.classId());
    unequipWeapon(ctx, 1L);
    EquipmentSnapshot snapshot = ctx.equipment().snapshot(1L);

    OptionalLong nullSessionPower =
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
            ctx.database(), ctx.playerStatuses(), null, classCode, character.level(), snapshot);
    check(
        nullSessionPower.isPresent() && nullSessionPower.getAsLong() == EXPECTED_BASE_POWER,
        "null session must compute exact combat power 246, got " + nullSessionPower);

    check(
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
                null, ctx.playerStatuses(), null, classCode, 60, snapshot)
            .isEmpty(),
        "null database must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
                ctx.database(), null, null, classCode, 60, snapshot)
            .isEmpty(),
        "null calculator must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
                ctx.database(), ctx.playerStatuses(), null, classCode, 60, null)
            .isEmpty(),
        "null snapshot must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
                ctx.database(), ctx.playerStatuses(), null, classCode, 0, snapshot)
            .isEmpty(),
        "level < 1 must fail closed");

    check(
        L063_TownCombatPowerReadOnlyGuard.validateCombatPower(Float.NaN).isEmpty(),
        "NaN combat power must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.validateCombatPower(Float.POSITIVE_INFINITY).isEmpty(),
        "+Infinity combat power must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.validateCombatPower(Float.NEGATIVE_INFINITY).isEmpty(),
        "-Infinity combat power must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.validateCombatPower(-0.01F).isEmpty(),
        "negative combat power must fail closed");
    check(
        L063_TownCombatPowerReadOnlyGuard.validateCombatPower(246.0F).equals(OptionalLong.of(246L)),
        "finite non-negative combat power 246.0F must succeed");
  }

  private static void testRepeatedSwapFuzzNeverMutatesSession(GameContext ctx) throws Exception {
    CharacterDao.Character character = ctx.characters().findById(1L);
    check(character != null, "character 1 must exist");
    String classCode = ctx.classCodeOf(character.classId());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, 1L, channel);
      equipDamagePlusWeapon(ctx, 1L, 250.0, 80.0);
      session.equipmentSnapshot(ctx.equipment().snapshot(1L));
      ActorEquipmentStatusSync.publish(ctx, session);
      drainStatusPackets(channel);

      String anchorRevision = session.actorStatusPublishedRevision();
      Map<String, Double> anchorValues = Map.copyOf(session.actorStatusValues());

      for (int round = 0; round < 50; round++) {
        if ((round & 1) == 0) {
          unequipWeapon(ctx, 1L);
        } else {
          equipDamagePlusWeapon(ctx, 1L, 250.0 + round * 10.0, 80.0 + round);
        }
        EquipmentSnapshot latest = ctx.equipment().snapshot(1L);
        OptionalLong power =
            L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
                ctx.database(), ctx.playerStatuses(), session, classCode, character.level(), latest);
        check(
            power.isPresent() && power.getAsLong() == EXPECTED_BASE_POWER,
            "fuzz round " + round + " expected 246, got " + power);
        check(
            anchorRevision.equals(session.actorStatusPublishedRevision()),
            "fuzz round " + round + " mutated actorStatusPublishedRevision");
        check(
            anchorValues.equals(session.actorStatusValues()),
            "fuzz round " + round + " mutated actorStatusValues");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void equipDamagePlusWeapon(
      GameContext ctx, long characterId, double damagePlus, double bossDamagePlus)
      throws Exception {
    execSql(
        ctx,
        "DELETE FROM equipment_instance_status WHERE instance_id IN"
            + " (SELECT id FROM character_inventory WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "')",
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "DELETE FROM character_inventory WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "'",
        "INSERT INTO character_inventory(character_id, slot_key, slot_index, tab, item_id,"
            + " item_row_id, stack_count, equipped, item_serial, item_serial_hi)"
            + " VALUES("
            + characterId
            + ", 0, 1, 0, '"
            + WEAPON_ID
            + "', 1001, 1, 1, 777, 0)",
        "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id)"
            + " SELECT "
            + characterId
            + ", 'MAIN_WEAPON', 1001, id FROM character_inventory"
            + " WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'DamagePlus', "
            + damagePlus
            + ", 'fixture' FROM character_inventory"
            + " WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "' LIMIT 1",
        "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source)"
            + " SELECT id, 'STATUS', 'DamagePlusToBossMonster', "
            + bossDamagePlus
            + ", 'fixture' FROM character_inventory"
            + " WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "' LIMIT 1");
  }

  private static void unequipWeapon(GameContext ctx, long characterId) throws Exception {
    execSql(
        ctx,
        "DELETE FROM character_equipment WHERE character_id=" + characterId,
        "UPDATE character_inventory SET equipped=0 WHERE character_id="
            + characterId
            + " AND item_id='"
            + WEAPON_ID
            + "'");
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
    Session s = new Session("l063-" + charId, ch, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 100);
    s.account("u" + charId);
    s.currentStage(STAGE_VILLAGE);
    s.villageEntry(true);
    return s;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(false, 0, 0, 0, 1, 1, 0));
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
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(
        dbDir.resolve("Item_Weapon_L063.xml"),
        "<allm><Item><item type=\"Apple::Sdb::ItemInfo\">"
            + "<Id value=\""
            + WEAPON_ID
            + "\"/>"
            + "<IncreaseStatus type=\"associative_array\"/>"
            + "</item></Item></allm>");
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT,"
              + " BaseStatusId TEXT, ActionListId TEXT)");
      st.execute(
          "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT,"
              + " StatusType TEXT, Range TEXT)");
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
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,"
              + " wire_value INTEGER UNIQUE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
              + " PRIMARY KEY(stage_id, difficulty))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
              + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail("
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
          "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config("
              + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL,"
              + " source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY,"
              + " min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE',"
              + " sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER,"
              + " status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,"
              + " vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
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
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(
        ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, 10, 'WARRIOR', 'Strength')",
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
        "INSERT OR REPLACE INTO stage_combat_power_critical_requirement(level, required_rating)"
            + " VALUES(60, 1791.95)",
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
            + " (14,'MaxMp','Int','(1, 999999999)'),"
            + " (15,'DamagePlusToBossMonster','Int','(0, 999999999)')",
        "INSERT INTO ItemInfo(row_id, Id, src_file, EquipPosition, Grade, LimitLevel,"
            + " EquipInfo_Status_key, EquipInfo_Status_value, EquipInfo_BaseStatusId,"
            + " EquipInfo_MaxDurability)"
            + " VALUES(1001, '"
            + WEAPON_ID
            + "', 'Item_Weapon_L063.xml', 'MAIN_WEAPON', 'LEGEND', '1',"
            + " NULL, NULL, 'Strength', '100')",
        "INSERT INTO item_detail(equip_id, item_def_id, item_level, grade, equip_category,"
            + " equip_part, base_status_id, attack_power, src_file)"
            + " VALUES(1001, '"
            + WEAPON_ID
            + "', 60, 'LEGEND', 'WEAPON', 'MAIN_WEAPON', 'Strength', 0.0, 'Item_Weapon_L063.xml')",
        "INSERT INTO EquipSlotIndex(slot_name, slot_index) VALUES('MAIN_WEAPON', 0)",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo VALUES"
            + " (1,'Ep01Village01','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath)"
            + " VALUES(1,'StageInfo','1','0','Sector01','0,0,0','v.sec')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT INTO account(id, login, password_hash) VALUES(1,'u1','h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(1,1,0,'HeroL063',10,60,500)");
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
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
