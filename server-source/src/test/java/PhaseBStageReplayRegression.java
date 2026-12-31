// 【模块职责】Phase B2 回归测试：无回放动态发帧、跨图门、0x75AA、0x3BBF 幂等结算与战斗上报监听。
// 【上游入口与下游输出】独立临时 SQLite 库 + EmbeddedChannel + 真实 GameHandler 分派链路验证。
// 【线程模型与不变量】所有状态均落在临时库与内存频道中，结束后清理，不触碰正式数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例需保持临时库隔离并核对幂等与失败回滚路径。
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PhaseBStageReplayRegression {
  private static int checks;

  private PhaseBStageReplayRegression() {}

  static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("phase-b-stage-replay-");
    String resourceRoot;
    if (args.length == 1 && args[0].startsWith("--ordinary-quest-death-")
        && System.getProperty("jfzr.test.resources") == null) {
      Path owned = dir.resolve("owned-stage-resources");
      org.jfzr.handler.CrossStageTransferRegression.prepareResources(owned);
      resourceRoot = owned.toString();
    } else {
      resourceRoot = resolveResourceRoot();
    }
    var config = buildConfig(dir.resolve("test.db"), resourceRoot);
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      Session session = new Session("phase-b2-test", channel, Stage.GAME);
      session.account("b2user");
      session.accountId(1L);
      ctx.sessions().claimAccountOwnership(session);
      session.playerSerial(1001);
      var role = ctx.characters().findById(1L);
      check(role != null, "seeded character exists");
      session.selectCharacter(role);
      if (args.length == 1 && PhaseBOrdinaryCases.runTargeted(args[0], ctx, handler, session, channel, db)) {
        return;
      }
      testDynamicFrames(ctx, handler, session, channel);
      ctx.sessions().claimAccountOwnership(session);
      session.selectCharacter(role);
      StageWarpPresenceCases.testStepInWarpGate(handler, session, channel, db);
      testCrossMapWarpGate(handler, session, channel, db);
      StageClearPublicationCases.verify(handler, session, channel, db);
      testCombatReportListener(handler, session, channel);
      testDeathHpResetAndTownSelfHeal(ctx, handler, session, channel, db);
      System.out.println("PASS PhaseBStageReplayRegression checks=" + checks);
    } finally {
      CombatActionRouter.clearCombatReportListener();
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static boolean runTargeted(String mode, GameContext ctx, GameHandler handler,
      Session session, EmbeddedChannel channel, Database db) throws Exception {
    if (mode.equals("--ordinary-quest-death-batch") || mode.startsWith("--ordinary-quest-death-mixed-")) {
      copyStaticTables(db,
          List.of("NpcCondition", "quest_category_zh", "character_quest_counter",
              "AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo"), false);
      if (mode.equals("--ordinary-quest-death-batch")) {
        org.jfzr.game.QuestDeathBatchRegression.run(ctx, session, db);
      } else {
        org.jfzr.game.QuestDeathBatchRegression.mixed(ctx, session, db, mode.substring("--ordinary-quest-death-mixed-".length()));
      }
      return true;
    }
    if (mode.startsWith("--ordinary-wardrobe-")) {
      org.jfzr.feature.WardrobeCommitRegression.run(mode, ctx, session, channel, db);
      return true;
    }
    if ("--ordinary-guild-application".equals(mode)) {
      copyStaticTables(db, List.of("guild_application", "guild_invitation"), false);
      org.jfzr.game.ZenithGuildStageRegression.applicationRoute(
          ctx, handler, session, db, () -> drainOpcodes(channel));
      return true;
    }
    if ("--ordinary-clear-read-retry".equals(mode)) {
      StageClearPublicationCases.verify(handler, session, channel, db);
      System.out.println("PASS ordinary role-read failure, credit, and replay; checks=" + checks);
      return true;
    }
    if (mode.startsWith("--ordinary-warp-")) {
      StageWarpPresenceCases.testStepInWarpGate(handler, session, channel, db);
      if ("--ordinary-warp-order".equals(mode)) {
        StageWarpPresenceCases.gateExitOrder(handler, session, channel);
      } else if ("--ordinary-warp-retry".equals(mode)) {
        StageWarpPresenceCases.gatePersistenceRetry(handler, session, channel, db);
      } else if ("--ordinary-warp-cross".equals(mode)) {
        testCrossMapWarpGate(handler, session, channel, db);
      } else {
        throw new IllegalArgumentException("unknown ordinary gate check");
      }
      System.out.println("PASS ordinary warp state checks=" + checks);
      return true;
    }
    if ("--ordinary-combat-hp-reset".equals(mode)) {
      testDeathHpResetAndTownSelfHeal(ctx, handler, session, channel, db);
      System.out.println("PASS ordinary combat HP reset & town self-heal checks=" + checks);
      return true;
    }
    return false;
  }

  static int checkCount() {
    return checks;
  }

  private static String resolveResourceRoot() {
    String explicit = System.getProperty("jfzr.test.resources");
    Path candidate = Path.of(explicit == null ? "E:/疾风之刃/Resource" : explicit);
    if (Files.isDirectory(candidate.resolve("Common/Database/Stage"))) {
      return candidate.toString();
    }
    if (explicit != null) {
      throw new IllegalArgumentException("Missing stage resources: " + candidate);
    }
    Path fallback = Path.of("..", "..", "Resource").toAbsolutePath().normalize();
    if (Files.isDirectory(fallback.resolve("Common/Script/Formula"))) {
      return fallback.toString();
    }
    Path minimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(minimal.resolve("Common/Script/Formula"))) {
      return minimal.toString();
    }
    return fallback.toString();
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
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        appendOpcodes(buf, opcodes);
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void appendOpcodes(ByteBuf buffer, List<Integer> opcodes) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      if (length < 6 || length > bytes.length - offset) {
        return;
      }
      opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
      offset += length;
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    // Only the private createTempDirectory tree passed by this test is removed.
    try (var paths = Files.walk(dir)) {
      for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      s.execute("ALTER TABLE account ADD COLUMN daily_time TEXT");
      for (String col : List.of("revive_stone INTEGER NOT NULL DEFAULT 0", "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT", "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0", "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ChannelProperty(row_id INTEGER PRIMARY KEY, Id TEXT, LevelRanges TEXT, RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY)");
      s.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
    copyStaticTables(db, List.of(
        "DefaultStatusData", "ClassInfo", "class_actor_status_default", "role_protocol_default", "inventory_tab_map",
        "role_protocol_actor_status_default", "role_protocol_equipment_group", "role_protocol_scene_rule",
        "role_protocol_status_type", "guild_rule", "p3_guild_level", "p3_guild_rule",
        "stage_combat_power_setting", "stage_combat_power_critical_requirement", "InventoryExtendLevelInfo",
        "vip_level_rule", "vip_fatigue_rule", "vip_scene_step_enum", "fatigue_rule", "ui_tutorial_notice_policy",
        "quest_equip_part_enum", "skill_level_growth_rule", "direct_purchase_product",
        "direct_purchase_catalog_entry", "direct_purchase_package", "direct_purchase_relation"), true);
    copyStaticTables(db, List.of(
        "account_login_profile", "Skill", "Npc", "Quest", "ItemInfo", "FixedNpc", "FixedNpcByQuest", "PopInfo",
        "stage_default_license", "quest_stage_license_reward", "character_stage_clear",
        "character_dungeon_entry", "character_skill_growth_event", "character_progression",
        "character_exp_event", "account_item_package_fever", "account_secondary_password_state",
        "character_quest", "character_quest_history", "character_equipment", "character_inventory",
        "stage_frame_segment", "sector_frame_segment", "quest_frame_segment", "p3_status_revision", "p3_worn",
        "p3_dye", "AvatarDyePaletteInfo", "p4_avatar_visibility", "p4_hidden_equipment",
        "p4_daily_mission", "p4_daily_counter",
        "p4_daily_evidence", "account_protocol_option", "account_event_nominee",
        "account_login_attendance", "account_login_card", "account_login_redraw_card", "character_vip_reward",
        "character_fatigue", "character_quest_title", "p4_selected_title", "account_vip",
        "vip_effect_status", "character_quest_permanent_stat", "character_tutorial_state",
        "tutorial_progress_marker", "character_protocol_identity", "character_protocol_customizing",
        "character_protocol_customizing_state", "character_protocol_skill", "character_protocol_value",
        "game_guild", "guild_member", "p3_guild_xp", "character_novice_guild",
        "character_class_change", "character_item_quick_slot", "character_quick_slot_state",
        "character_quest_equip_unlock", "character_status", "character_vip",
        "character_inventory_expansion", "inventory_expansion_product", "quest_rule_definition",
        "equipment_slot_map", "p4_account_collection"), false);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseClass TEXT, BaseStatusId TEXT)");
      try {
        s.execute("ALTER TABLE ClassInfo ADD COLUMN BaseClass TEXT");
      } catch (java.sql.SQLException ignored) {
      }
      try {
        s.execute("ALTER TABLE ClassInfo ADD COLUMN BaseStatusId TEXT");
      } catch (java.sql.SQLException ignored) {
      }
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot_name TEXT, group_name TEXT, slot_index INTEGER, equip_part INTEGER, tab_name TEXT, enabled INTEGER, note TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
      s.execute("INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, BaseClass) VALUES(1,'WARRIOR','1','')");
      s.execute("INSERT OR IGNORE INTO equipment_slot_map VALUES('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL)");
      s.execute("INSERT OR IGNORE INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,Position,Direction,LocationId,TeamId,DefaultActionId) VALUES(1,'Sector','3','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
      seedWorldAndAccountRows(s);
    }
  }

  static void copyStaticTables(Database target, List<String> tables, boolean copyRows) throws Exception {
    String explicit = System.getProperty("jfzr.test.staticDb");
    Path srcPath = Path.of(explicit == null ? "E:/疾风之刃/kritika_test/ser/data/jfzr.db" : explicit);
    if (!Files.isRegularFile(srcPath)) {
      if (explicit != null) throw new java.nio.file.NoSuchFileException(srcPath.toString());
      return;
    }
    String url = "jdbc:sqlite:" + srcPath.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (Connection src = java.sql.DriverManager.getConnection(url);
        Connection dst = target.open();
        Statement dstStmt = dst.createStatement()) {
      for (String table : tables) {
        copyTable(src, dst, dstStmt, table, copyRows);
      }
    }
  }

  private static void copyTable(Connection src, Connection dst, Statement dstStmt, String table, boolean copyRows) throws Exception {
    String ddl = null;
    try (var ps = src.prepareStatement("SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) { ddl = rs.next() ? rs.getString(1) : null; }
    }
    if (ddl == null) return;
    dstStmt.execute("DROP TABLE IF EXISTS \"" + table + "\"");
    dstStmt.execute(ddl);
    if (!copyRows) return;
    try (Statement srcStmt = src.createStatement(); ResultSet rs = srcStmt.executeQuery("SELECT * FROM \"" + table + "\"")) {
      int cols = rs.getMetaData().getColumnCount();
      String ph = String.join(",", java.util.Collections.nCopies(cols, "?"));
      try (var ins = dst.prepareStatement("INSERT INTO \"" + table + "\" VALUES(" + ph + ")")) {
        while (rs.next()) {
          for (int i = 1; i <= cols; i++) ins.setObject(i, rs.getObject(i));
          ins.addBatch();
        }
        ins.executeBatch();
      }
    }
  }

  private static void seedWorldAndAccountRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default.channel.id','local-game'),('default_village','Ep01Village01'),('capture_stage','Ep01Stage01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false'),('progression.max_level','60'),('progression.experience_multiplier','1')");
    s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','Channel 1',1,100,0,9999,'cp1',20,80)");
    s.execute("INSERT OR IGNORE INTO ChannelProperty VALUES(1,'cp1','(1,70)','', '1.0', 'Ep01Village01', '1')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','-0.49','0')");
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('promotion.skill_tab_index','0')");
    s.execute("INSERT OR IGNORE INTO SkillPointInfo VALUES(1,'WARRIOR')");
    s.execute("INSERT OR IGNORE INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1,70)','1')");
    s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000,'test'),(2,2000,'test')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'Ep02Village02','VILLAGE','Sector01','(5,6)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'Ep01Stage01','STAGE','Sector01','(0,0)','(0,0,4,4)','240','500','1','false','false','0','1','false','','','Ep01Stage02')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','village1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(5,0,6)','village2','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','Sector01','(0,0,0)','stage1','true')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','1','0')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'WarpGateLinkInfo','1','0','WarpGate01','(1,2)','(0,0,1)','Ep01Village01','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(2,'WarpGateLinkInfo','1','0','WarpGate01','(5,6)','(0,0,1)','Ep02Village02','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(3,'Sector','2','0','WarpGate01','(5,6)','(0,0,1)','Ep02Village02','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(6,'Sector','1','1','WarpGate02','(2,2)','(0,0,1)','Ep01Village01','Sector01','WarpGate02')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(7,'Sector','2','1','OtherStageGate','(6,6)','(0,0,1)','Ep02Village02','Sector01','OtherStageGate')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(2,'StageInfo','1','1')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(4,'WarpGateLinkInfo','2','0','LockedStageGate','(1,2)','(0,0,1)','Ep01Village01','Sector01','LockedStageGate')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(5,'WarpGateLinkInfo','2','1','LockedStageGate','(0,0)','(0,0,1)','Ep01Stage01','Sector01','LockedStageGate')");
    s.execute("INSERT OR IGNORE INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','Ep01Village01_Loc01','ENTER_LOCATION','0')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('Ep01Stage01','NORMAL'),('Ep01Stage01','CHALLENGE')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'b2user','x',50,25)");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(2,'b2user_sw','x',0,0)");
    s.execute("INSERT OR IGNORE INTO account_login_profile(account_id) VALUES(1)");
    s.execute("INSERT OR IGNORE INTO account_dye_point VALUES(1,12)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroB2',1,1,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'Ep01Stage01','NORMAL',1,0,'TEST')");
  }

  private static void testDynamicFrames(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    check(!Boolean.parseBoolean(System.getProperty("jfzr.replay.legacyFallback", "false")), "legacy fallback defaults false");
    EmbeddedChannel swCh = new EmbeddedChannel();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    try {
      Session gwSession = new Session("phase-b2-gw", gwCh, Stage.GATEWAY);
      gwSession.account("b2user_sw");
      Packet allow = ctx.loginFrames().allowSwitchChannel(gwSession);
      var r = new org.jfzr.protocol.PacketReader(allow.body());
      r.u32();
      int chUnits = r.u16();
      String chId = new String(r.bytes(chUnits * 2), 0, Math.max(0, chUnits * 2 - 2), java.nio.charset.StandardCharsets.UTF_16LE);
      int acctUnits = r.u16();
      String acctId = new String(r.bytes(acctUnits * 2), 0, Math.max(0, acctUnits * 2 - 2), java.nio.charset.StandardCharsets.UTF_16LE);
      int tokUnits = r.u16();
      String tok = new String(r.bytes(tokUnits * 2), 0, Math.max(0, tokUnits * 2 - 2), java.nio.charset.StandardCharsets.UTF_16LE);
      Session swSession = new Session("phase-b2-sw", swCh, Stage.GAME);
      ctx.sessions().add(swSession);
      byte[] swBody = new org.jfzr.protocol.PacketWriter()
          .bytes(RoleListBuilder.wstr(chId))
          .bytes(RoleListBuilder.wstr(acctId))
          .bytes(RoleListBuilder.wstr(tok))
          .toByteArray();
      dispatch(handler, swSession, 46725, swBody);
      List<Integer> sw = drainOpcodes(swCh);
      check(sw.contains(49034), "dynamic SwitchChannel 0xBF8A emitted");
      ctx.sessions().remove(swSession);
    } finally {
      swCh.finishAndReleaseAll();
      gwCh.finishAndReleaseAll();
    }
    ctx.sessions().claimAccountOwnership(session);
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);

    dispatch(handler, session, 48859, new byte[0]);
    check(drainOpcodes(channel).contains(61336), "dynamic SecondPassword 0xEF98 emitted");

    dispatch(handler, session, 58300, new byte[0]);
    List<Integer> roleOps = drainOpcodes(channel);
    check(roleOps.containsAll(List.of(61256, 39954, 51473, 17682, 36974, 56335, 62132, 50624, 20597, 64614, 6623)),
        "dynamic role list & login tail emitted: " + roleOps);
    check(roleOps.containsAll(List.of(15240, 15724, 56648, 16326, 48117)), "role five frames emitted");

    dispatch(handler, session, 30099, new byte[0]);
    List<Integer> cashOps = drainOpcodes(channel);
    check(cashOps.contains(46965) && cashOps.contains(44858), "dynamic cash catalog & dye change emitted: " + cashOps);

    Method sendVillageRefs = Class.forName("org.jfzr.handler.TownServiceRouter")
        .getDeclaredMethod("sendVillageReferences", GameHandler.class, Session.class);
    sendVillageRefs.setAccessible(true);
    sendVillageRefs.invoke(null, handler, session);
    List<Integer> villageOps = drainOpcodes(channel);
    check(villageOps.containsAll(List.of(55654, 27309, 8730, 32185)),
        "dynamic village tail emitted: " + villageOps);

    Method sendStageData = Class.forName("org.jfzr.handler.StagePresentationFrames")
        .getDeclaredMethod("sendStageData", GameHandler.class, Session.class,
            org.jfzr.protocol.StartStagePacket.Result.class, org.jfzr.game.DungeonEntry.FrameInput.class);
    sendStageData.setAccessible(true);
    session.currentStage("Ep01Stage01");
    session.combatSector("Sector01");
    session.villageEntry(false);
    sendStageData.invoke(null, handler, session, null, null);
    List<Integer> stageOps = drainOpcodes(channel);
    check(stageOps.containsAll(List.of(36249, 7263, 60229, 20024, 30236, 36220, 11186, 33899, 36917)),
        "dynamic stage entry frames emitted: " + stageOps);

    Method stageSeg = Class.forName("org.jfzr.handler.StagePresentationFrames")
        .getDeclaredMethod("stageSegment", GameHandler.class, Session.class, String.class);
    stageSeg.setAccessible(true);
    int[] dataSeg = (int[]) stageSeg.invoke(null, handler, session, "data");
    int[] actorSeg = (int[]) stageSeg.invoke(null, handler, session, "actor");
    check(dataSeg.length == 3 && actorSeg.length == 4, "dynamic synthesized stage segments returned");
  }

  static void testCrossMapWarpGate(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");
    session.villageEntry(true);
    session.dungeonDifficulty(2); // CHALLENGE: unlicensed for Ep01Stage01
    dispatch(handler, session, 0xD753, buildChangeSectorBody("LockedStageGate"));
    drainOpcodes(channel);
    check("Ep01Village01".equals(session.currentStage()), "unlicensed cross-stage warp rejected");

    session.dungeonDifficulty(1);
    byte[] preWarpStep = new org.jfzr.protocol.PacketWriter()
        .bytes(RoleListBuilder.wstr("HeroB2")).u8(1).bytes(RoleListBuilder.wstr("WarpGate01")).toByteArray();
    dispatch(handler, session, 0x75AA, preWarpStep);
    drainOpcodes(channel);
    check(queryInt(db, "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=1") == 1,
        "warp gate state persisted before cross-village warp");
    dispatch(handler, session, 0xD753, buildChangeSectorBody("WarpGate01"));
    List<Integer> ops = drainOpcodes(channel);
    check("Ep02Village02".equals(session.currentStage()) && session.villageEntry(),
        "cross-village warp transitioned session to Ep02Village02");
    check(ops.contains(42021) && ops.contains(60229), "cross-village warp emitted JoinVillage & clock: " + ops);
    check(org.jfzr.handler.StageSectorRouter.activeWarpGateState(1L, "Ep01Village01", "Sector01") == null,
        "cross-village warp cleared active warp gate state");
    check(queryInt(db, "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=1") == 0,
        "cross-village warp cleared persisted warp gate rows");
    check("Ep02Village02".equals(queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1")),
        "cross-village warp persisted in character_warp_transition");
    check("Ep02Village02".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
        "cross-village warp updated character_progress.current_village");
  }

  private static void testCombatReportListener(
      GameHandler handler, Session session, EmbeddedChannel channel) {
    List<Integer> seen = new ArrayList<>();
    CombatActionRouter.setCombatReportListener((ctx, s, p) -> {
      if (s == session && ctx != null) {
        seen.add(p.opcode());
      }
    });
    dispatch(handler, session, 2522, new byte[4]);
    dispatch(handler, session, 16108, new byte[4]);
    dispatch(handler, session, 18750, new byte[18]);
    drainOpcodes(channel);
    check(seen.equals(List.of(2522, 16108, 18750)), "CombatReportListener received forwarded reports: " + seen);
  }

  private static void testDeathHpResetAndTownSelfHeal(
      GameContext ctx, GameHandler handler, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    var ep01Graph = ctx.stageInfos().catalog().stage("Ep01Stage01");
    if (ep01Graph != null && !ep01Graph.sectors().isEmpty()) {
      try (Connection c = db.open()) {
        int nextRowId = 100;
        int ordinal = 0;
        for (var entry : ep01Graph.sectors().entrySet()) {
          String sectorId = entry.getKey();
          var area = entry.getValue();
          int rowId = "Sector01".equals(sectorId) ? 3 : ++nextRowId;
          try (var upsert = c.prepareStatement(
              "INSERT OR REPLACE INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,"
                  + "SectorCenterPosition,SectorPath,IsBossSector) "
                  + "VALUES(?,'StageInfo','3',?,?,'(0,0,0)',?,?)")) {
            upsert.setInt(1, rowId);
            upsert.setString(2, Integer.toString(ordinal++));
            upsert.setString(3, sectorId);
            upsert.setString(4, area.map());
            upsert.setString(5, Boolean.toString(area.boss()));
            upsert.executeUpdate();
          }
          try (var del = c.prepareStatement(
              "DELETE FROM PopInfo WHERE _parent_table='Sector' AND _parent_row_id=?")) {
            del.setString(1, Integer.toString(rowId));
            del.executeUpdate();
          }
          try (var ins = c.prepareStatement(
              "INSERT INTO PopInfo(_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
                  + "Position,Direction,LocationId,TeamId,DefaultActionId) "
                  + "VALUES('Sector',?,'Apple::Sdb::Sector',?,?,?,?,?,?,?)")) {
            for (var actor : area.initial()) {
              ins.setString(1, Integer.toString(rowId));
              ins.setString(2, Integer.toString(actor.ordinal()));
              ins.setString(3, actor.npc());
              ins.setString(4, actor.sourcePosition());
              ins.setString(5, actor.sourceDirection());
              ins.setString(6, actor.location());
              ins.setString(7, actor.team());
              ins.setString(8, actor.action());
              ins.addBatch();
            }
            ins.executeBatch();
          }
        }
      }
    }
    session.equipmentSnapshot(new EquipmentSnapshot(1L, List.of(), "rev-b2-hp-test"));
    session.villageEntry(true);
    session.currentStage("Ep01Village01");
    session.combatSector("Sector01");

    // Enter dungeon Ep01Stage01, complete stage load (0xFE97 -> 0x9033), and simulate death.
    dispatch(handler, session, 0xD20F, buildStartStageBody("Ep01Stage01", 1, true, false));
    drainOpcodes(channel);
    check(!session.villageEntry(), "entered dungeon sets villageEntry=false");
    dispatch(handler, session, 0xFE97, new byte[0]);
    drainOpcodes(channel);
    dispatch(handler, session, 0x9033, new byte[0]);
    drainOpcodes(channel);
    session.combatPlayerHp(0.0);
    session.combatHits(21);

    // 1) In-dungeon 0.0 HP must NOT be silently healed by ActorEquipmentStatusSync.publish.
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    drainOpcodes(channel);
    Double maxHp = session.actorStatusValues().get("MaxHp");
    check(maxHp != null && Double.isFinite(maxHp) && maxHp > 0.0, "MaxHp published > 0: " + maxHp);
    check(session.combatPlayerHp() == 0.0, "in-dungeon 0.0 HP preserved after status publish");

    // 2) Death restart via 0xD20F resets combatPlayerHp(-1.0) & combatHits(0), then publish refills MaxHp.
    dispatch(handler, session, 0xD20F, buildStartStageBody("Ep01Stage01", 1, false, true));
    drainOpcodes(channel);
    check(session.combatPlayerHp() == -1.0, "death restart resets combatPlayerHp to -1.0");
    check(session.combatHits() == 0, "death restart resets combatHits to 0");
    dispatch(handler, session, 0xFE97, new byte[0]);
    drainOpcodes(channel);
    dispatch(handler, session, 0x9033, new byte[0]);
    drainOpcodes(channel);
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    drainOpcodes(channel);
    check(session.combatPlayerHp() == maxHp, "publish after death restart refills MaxHp");

    // 3) Rejected 0x943F ReturnVillage preserves 0.0 HP and combatHits.
    session.combatPlayerHp(0.0);
    session.combatHits(9);
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("DELETE FROM character_stage_clear WHERE character_id=1 AND stage_id='Ep01Stage01'");
      s.execute("UPDATE character_progress SET tutorial_done=0, tutorial_stage='Ep01Stage01' WHERE character_id=1");
    }
    try {
      dispatch(handler, session, 0x943F, new byte[0]);
      List<Integer> rejectedOps = drainOpcodes(channel);
      check(rejectedOps.contains(3695) && !rejectedOps.contains(11111),
          "rejected ReturnVillage emits notice without ack: " + rejectedOps);
      check(!session.villageEntry(), "rejected ReturnVillage keeps villageEntry=false");
      check(session.combatPlayerHp() == 0.0, "rejected ReturnVillage preserves 0.0 HP");
      check(session.combatHits() == 9, "rejected ReturnVillage preserves combatHits");
    } finally {
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute("UPDATE character_progress SET tutorial_done=1, tutorial_stage=NULL WHERE character_id=1");
      }
    }

    // 4) Allowed 0x943F ReturnVillage resets HP/hits; legacy village 0.0 HP self-heals on publish.
    dispatch(handler, session, 0x943F, new byte[0]);
    List<Integer> returnOps = drainOpcodes(channel);
    check(returnOps.contains(11111), "allowed ReturnVillage emits 0x2B67 ack: " + returnOps);
    check(session.villageEntry(), "allowed ReturnVillage sets villageEntry=true");
    check(session.combatPlayerHp() == -1.0, "allowed ReturnVillage resets combatPlayerHp to -1.0");
    check(session.combatHits() == 0, "allowed ReturnVillage resets combatHits to 0");
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    drainOpcodes(channel);
    check(session.combatPlayerHp() == maxHp, "publish after death return-village refills MaxHp");

    session.combatPlayerHp(0.0);
    session.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, session);
    drainOpcodes(channel);
    check(session.combatPlayerHp() == maxHp, "village 0.0 HP self-heals to MaxHp on publish");
  }

  private static byte[] buildStartStageBody(
      String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new PacketWriter()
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
        .toByteArray();
  }

  static void dispatch(GameHandler handler, Session session, int opcode, byte[] body) {
    handler.onPacket(session, new Packet(opcode, body));
  }

  static byte[] buildChangeSectorBody(String gateId) {
    byte[] payload = RoleListBuilder.wstr(gateId);
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int opcode = 0xD753;
    int crc = 0;
    for (int b : new int[] {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF,
        opcode & 0xFF, (opcode >>> 8) & 0xFF}) {
      crc = crcStep(crc, b);
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i] & 0xFF);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int crc, int input) {
    int value = ((crc >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((crc << 8) & 0xFFFF) ^ value;
  }

  static int queryInt(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getInt(1) : -1;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      return rows.next() ? rows.getString(1) : null;
    }
  }
}
