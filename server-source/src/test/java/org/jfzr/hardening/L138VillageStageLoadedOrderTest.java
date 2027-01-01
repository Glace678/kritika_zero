// 【模块职责】无头回归测试：验证主城 StageLoaded(0x9033/0x8D5C) 强制校验 villageASent 顺序门禁。
// 【上游入口与下游输出】基于 EmbeddedChannel 与临时 SQLite 库，通过 GameHandler.onPacket 驱动真实加载分发链路。
// 【线程模型与不变量】校验乱序拦截保持 LoadingGate 与 ENTRY_IN_PROGRESS、补发 0xFE97 后顺序恢复、重复尾包幂等拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageLoadRouter 主城加载顺序或门禁后须同步运行本测试与 LoadingGatePolicyRegression。
package org.jfzr.hardening;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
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
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L138VillageStageLoadedOrderTest {
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  private static final int OP_ACTORS_LOADED = 0x9033;
  private static final int OP_STAGE_LOAD_REPORT = 0x8D5C;
  private static final int OP_CREATE_PLAYER_ACTOR = 0x1DD9;
  private static final int OP_VILLAGE_LOAD_END = 0x305A;
  private static final int OP_SHOP = 0x2878;
  private static final int OP_ENHANCE = 0xE61E;

  private static int checks;

  private L138VillageStageLoadedOrderTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-village-order-");
    ServerConfig config = buildConfig(dir.resolve("test.db"), dir.toString());
    Database db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db, dir.toString());
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      testOutOfOrderBlockedThenRecoversAndDeduplicates(handler, ctx, channel);
      testNormalOrderWithStageLoadReport8D5C(handler, ctx, channel);

      System.out.println("PASS L138VillageStageLoadedOrderTest checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testOutOfOrderBlockedThenRecoversAndDeduplicates(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newVillageEntrySession(ctx, channel, "village-order-1");
    Logger logger = (Logger) LoggerFactory.getLogger(GameHandler.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      verifyOutOfOrderRejected(handler, session, channel, appender);
      verifyRecoveryAfterOutOfOrder(handler, session, channel);
      verifyDuplicateStageLoadedBlocked(handler, session, channel);
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      clearEntryInProgress(session);
    }
  }

  private static void verifyOutOfOrderRejected(
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      ListAppender<ILoggingEvent> appender)
      throws Exception {
    List<Integer> ops9033 =
        dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    List<Integer> ops8D5C =
        dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REPORT, new byte[0]));

    check(ops9033.isEmpty(), "out-of-order 0x9033 emits zero frames: " + ops9033);
    check(ops8D5C.isEmpty(), "out-of-order 0x8D5C emits zero frames: " + ops8D5C);
    check(session.gate().isOpen(), "out-of-order 0x9033/0x8D5C keeps LoadingGate open");
    check(isEntryInProgress(session), "out-of-order 0x9033/0x8D5C keeps ENTRY_IN_PROGRESS");
    check(!session.villageASent(), "out-of-order 0x9033/0x8D5C keeps villageASent=false");
    check(!session.villageCSent(), "out-of-order 0x9033/0x8D5C keeps villageCSent=false");
    check(!session.identityFrameSent(), "out-of-order 0x9033/0x8D5C keeps identityFrameSent=false");
    check(!ops9033.contains(OP_VILLAGE_LOAD_END) && !ops8D5C.contains(OP_VILLAGE_LOAD_END),
        "out-of-order 0x9033/0x8D5C does not emit 0x305A");

    long warn9033 = countWarnLogs(appender, "9033", "VillageUnlocked");
    long warn8D5C = countWarnLogs(appender, "8D5C", "VillageUnlocked");
    check(warn9033 >= 1L, "expected WARN log for out-of-order 0x9033");
    check(warn8D5C >= 1L, "expected WARN log for out-of-order 0x8D5C");

    long hitsBefore = blockedHits(handler);
    List<Integer> shopOps = dispatch(handler, session, channel, new Packet(OP_SHOP, new byte[0]));
    List<Integer> enhanceOps =
        dispatch(handler, session, channel, new Packet(OP_ENHANCE, new byte[0]));
    long hitsAfter = blockedHits(handler);
    check(hitsAfter == hitsBefore + 2L,
        "LoadingGate still blocks shop/enhance after out-of-order 0x9033/0x8D5C");
    check(shopOps.isEmpty() && enhanceOps.isEmpty(),
        "blocked shop/enhance emit zero frames while gate stays open");
  }

  private static void verifyRecoveryAfterOutOfOrder(
      GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    List<Integer> loadReqOps =
        dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
    check(session.villageASent(), "0xFE97 sets villageASent=true");
    check(session.identityFrameSent(), "0xFE97 sets identityFrameSent=true");
    check(loadReqOps.contains(OP_CREATE_PLAYER_ACTOR),
        "0xFE97 emits identity frame 0x1DD9: " + loadReqOps);
    check(!loadReqOps.contains(OP_VILLAGE_LOAD_END),
        "0xFE97 does not emit 0x305A before 0x9033: " + loadReqOps);
    check(!session.gate().isOpen(), "0xFE97 closes LoadingGate");
    check(!isEntryInProgress(session), "0xFE97 releases ENTRY_IN_PROGRESS after village A-segment");
    check(!session.villageCSent(), "0xFE97 keeps villageCSent=false until 0x9033");

    List<Integer> loadedOps =
        dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    check(session.villageCSent(), "0x9033 after 0xFE97 sets villageCSent=true");
    check(countOpcode(loadedOps, OP_VILLAGE_LOAD_END) == 1,
        "0x9033 after 0xFE97 emits 0x305A once: " + loadedOps);
  }

  private static void verifyDuplicateStageLoadedBlocked(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    List<Integer> dup9033 =
        dispatch(handler, session, channel, new Packet(OP_ACTORS_LOADED, new byte[0]));
    List<Integer> dup8D5C =
        dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REPORT, new byte[0]));
    check(dup9033.isEmpty(), "duplicate 0x9033 emits zero frames: " + dup9033);
    check(dup8D5C.isEmpty(), "duplicate 0x8D5C emits zero frames: " + dup8D5C);
    check(session.villageCSent(), "villageCSent remains true after duplicate 0x9033/0x8D5C");
  }

  private static void testNormalOrderWithStageLoadReport8D5C(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel) throws Exception {
    Session session = newVillageEntrySession(ctx, channel, "village-order-8d5c");
    try {
      List<Integer> loadReqOps =
          dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
      check(session.villageASent() && session.identityFrameSent(),
          "0xFE97 initializes village A-segment before 0x8D5C");
      check(loadReqOps.contains(OP_CREATE_PLAYER_ACTOR),
          "0xFE97 emits 0x1DD9 before 0x8D5C: " + loadReqOps);

      List<Integer> loadedOps =
          dispatch(handler, session, channel, new Packet(OP_STAGE_LOAD_REPORT, new byte[0]));
      check(session.villageCSent(), "0x8D5C after 0xFE97 sets villageCSent=true");
      check(countOpcode(loadedOps, OP_VILLAGE_LOAD_END) == 1,
          "0x8D5C after 0xFE97 emits 0x305A once: " + loadedOps);
    } finally {
      clearEntryInProgress(session);
    }
  }

  private static Session newVillageEntrySession(
      GameContext ctx, EmbeddedChannel channel, String id) throws Exception {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("l138OrderUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(1L);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.currentStage("VillageUnlocked");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.villageASent(false);
    session.villageCSent(false);
    session.identityFrameSent(false);
    check(session.gate().open("village-entry-init"), "precondition: LoadingGate open");
    check(tryAcquireEntry(session), "precondition: ENTRY_IN_PROGRESS acquired");
    return session;
  }

  private static long countWarnLogs(
      ListAppender<ILoggingEvent> appender, String opcodeHex, String stage) {
    return appender.list.stream()
        .filter(e -> e.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .filter(m -> m.contains(opcodeHex) && m.contains(stage))
        .count();
  }

  private static int countOpcode(List<Integer> opcodes, int target) {
    int count = 0;
    for (int op : opcodes) {
      if (op == target) {
        count++;
      }
    }
    return count;
  }

  private static boolean tryAcquireEntry(Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = router.getDeclaredMethod("tryAcquireEntry", Session.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session);
  }

  private static boolean isEntryInProgress(Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = router.getDeclaredMethod("isEntryInProgress", Session.class);
    m.setAccessible(true);
    return (boolean) m.invoke(null, session);
  }

  private static void clearEntryInProgress(Session session) throws Exception {
    Class<?> router = Class.forName("org.jfzr.handler.StageLifecycleRouter");
    Method m = router.getDeclaredMethod("clearEntryInProgress", Session.class);
    m.setAccessible(true);
    m.invoke(null, session);
  }

  private static long blockedHits(GameHandler handler) throws Exception {
    Method m = GameHandler.class.getDeclaredMethod("loadingGateBlockedHits");
    m.setAccessible(true);
    return (long) m.invoke(handler);
  }

  private static List<Integer> dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    return drainOpcodes(channel);
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void seedTempDb(Database db, String resourceRoot) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      s.execute("ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT");
      s.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, DefaultStage TEXT, DefaultQuest TEXT, Scale TEXT, ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER, item_def_id TEXT, item_level INTEGER, grade INTEGER, attack_power INTEGER, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER, panel_attack_power INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL, PRIMARY KEY(account_id, category, collection_id))");
      s.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER, sp INTEGER, skill TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY, threshold INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT, promotion TEXT, master_character_id INTEGER, capacity INTEGER, level INTEGER DEFAULT 1, exp INTEGER DEFAULT 0, hidden INTEGER DEFAULT 0, novice INTEGER DEFAULT 0, notice_title TEXT, notice_content TEXT, notice_time TEXT, notice_writer TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT, title TEXT, memo TEXT, joined_at INTEGER, contribution INTEGER DEFAULT 0, attendance_day TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state TEXT, updated_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER, source TEXT, PRIMARY KEY(vip_step, step_level))");
      s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT, base_spent INTEGER DEFAULT 0, membership_spent INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(row_id INTEGER PRIMARY KEY, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_index INTEGER PRIMARY KEY, tab_name TEXT, base_slots INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0, updated_at TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 1)");
      s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
      s.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");

      s.execute("INSERT OR IGNORE INTO stage_combat_power_setting(key, value) VALUES('percent',100.0),('attack_factor',1.0),('primary_step',20.0),('primary_step_bonus',0.03),('primary_linear',0.0005),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
      s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(1,1000.0),(5,1050.0),(10,1120.8)");
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false'),('promotion.skill_tab_index','0')");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseStatusId, DefaultStage, DefaultQuest, Scale, ActionListId, StageDefaultActionId, VillageDefaultActionId, DefaultCustomizing_SelectedSkinColorIndex) VALUES(1,'WARRIOR','1','','','','(1,1,1)','WARRIOR_ACTION','Stand','Stand',0)");
      s.execute("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','1','test'),('novice_join_level','1','test')");
      s.execute("INSERT OR IGNORE INTO character_novice_guild VALUES(1,'LEFT',0)");
      s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1,100)");
      s.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE',0),('BRONZE',0),('',0)");
      s.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,1,32,0,'GeneralInfo_CN.xml')");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','sector_1','false')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'l138OrderUser','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroOrder',1,5,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
    }
    org.jfzr.data.RoleProtocolMigration.apply(db, resourceRoot);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (!Files.isDirectory(formulaSrc)) {
      formulaSrc = Path.of("../resource-minimal/Common/Script/Formula");
    }
    if (Files.isDirectory(formulaSrc)) {
      for (String name : List.of("PlayerStatus.lua", "UpdateStatus.lua", "NpcStatus.lua", "RequiredValueTable.lua")) {
        Path src = formulaSrc.resolve(name);
        if (Files.isRegularFile(src)) {
          Files.copy(src, formulaDir.resolve(name));
        }
      }
      return;
    }
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ex) {
          throw new java.io.UncheckedIOException(ex);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
