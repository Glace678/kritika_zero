// 【模块职责】WearSync 已吊销会话拦截与发布前空值/归属复检回归测试。
// 【上游入口与下游输出】使用独立临时 SQLite 与最小上下文表，验证 WearSync.selected 与 WearSync.publish。
// 【线程模型与不变量】隔离临时库与系统属性，结束时回收 P12 批处理引擎与通道，不污染仓库目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 WearSync 守卫或发包顺序时同步验证空参、吊销、软删与正常活跃路径。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class WearSyncRevokedSessionRegression {
  private static int checks;

  private WearSyncRevokedSessionRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("wear-sync-revoked-reg-");
    String prevDbPath = System.getProperty("jfzr.db.path");
    String prevResRoot = System.getProperty("jfzr.resource.root");
    String prevKeepalive = System.getProperty("jfzr.keepalive.enabled");
    try {
      runAllCases(work.resolve("wear-sync-revoked.db"));
      System.out.println("PASS WearSyncRevokedSessionRegression checks=" + checks);
    } finally {
      restoreProp("jfzr.db.path", prevDbPath);
      restoreProp("jfzr.resource.root", prevResRoot);
      restoreProp("jfzr.keepalive.enabled", prevKeepalive);
      deleteTree(work);
    }
  }

  private static void runAllCases(Path dbPath) throws Exception {
    Path resRoot = resolveResourceRoot();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalContextTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        try {
          verifyCases(db, ctx);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    }
  }

  private static void verifyCases(Database db, GameContext ctx) throws Exception {
    AccountDao accounts = new AccountDao(db);
    var accActive = accounts.findOrCreate("wear_revoked_active_acc", "");
    var accOther = accounts.findOrCreate("wear_revoked_other_acc", "");
    CharacterDao dao = ctx.characters();
    var activeRole = dao.create(accActive.id(), 0, "WearRevActive", 11);
    var deletedRole = dao.create(accActive.id(), 1, "WearRevDeleted", 11);
    var otherRole = dao.create(accOther.id(), 0, "WearRevOther", 11);
    require(activeRole != null && deletedRole != null && otherRole != null, "seed roles created");
    require(dao.markDeleted("wear_revoked_active_acc", "WearRevDeleted"), "soft-delete role");

    verifyNullGuards(ctx, activeRole);
    verifyActiveSessions(ctx, activeRole);
    verifyRevokedSessionBlocked(ctx, activeRole);
    verifySoftDeletedAndOtherAccountBlocked(ctx, dao, deletedRole, otherRole);
    verifyHardDeletedRoleBlocked(db, ctx, dao, activeRole);
  }

  private static void verifyNullGuards(GameContext ctx, CharacterDao.Character activeRole) {
    Session session = new Session("wear-null-guard", null, Stage.GAME);
    session.account("wear_revoked_active_acc");
    session.characterId((int) activeRole.id());

    require(!WearSync.selected(null, session), "null GameContext returns false");
    require(!WearSync.selected(ctx, null), "null Session returns false");
    require(!WearSync.selected(null, null), "both null returns false");
    expectNoOwnedCharacter(() -> WearSync.publish(null, session), "publish null GameContext");
    expectNoOwnedCharacter(() -> WearSync.publish(ctx, null), "publish null Session");
  }

  private static void verifyActiveSessions(GameContext ctx, CharacterDao.Character activeRole) {
    Session channelLess = new Session("wear-channelless", null, Stage.GAME);
    channelLess.account("wear_revoked_active_acc");
    channelLess.characterId((int) activeRole.id());
    require(WearSync.selected(ctx, channelLess), "channel-less active session selected");
    channelLess.revoke();
    require(!WearSync.selected(ctx, channelLess), "channel-less revoked session rejected");

    Session connected = new Session("wear-connected", new EmbeddedChannel(), Stage.GAME);
    try {
      connected.account("wear_revoked_active_acc");
      connected.characterId((int) activeRole.id());
      require(WearSync.selected(ctx, connected), "connected active session selected");
      WearSync.publish(ctx, connected);
      require(
          connected.equipmentSnapshot() != null
              && connected.equipmentSnapshot().characterId() == activeRole.id(),
          "connected active session updates equipmentSnapshot");
      List<Integer> opcodes = drainPackets(connected).stream().map(Packet::opcode).toList();
      require(
          opcodes.equals(List.of(56648, 48117, 16326)),
          "connected active session receives appearance frames: " + opcodes);
    } finally {
      closeSession(connected);
    }
  }

  private static void verifyRevokedSessionBlocked(
      GameContext ctx, CharacterDao.Character activeRole) {
    Session revoked = new Session("wear-revoked", new EmbeddedChannel(), Stage.GAME);
    try {
      revoked.account("wear_revoked_active_acc");
      revoked.characterId((int) activeRole.id());
      require(WearSync.selected(ctx, revoked), "session selected before revoke");

      revoked.revoke();
      require(revoked.isRevoked(), "session marked revoked");
      require(
          "wear_revoked_active_acc".equals(revoked.account())
              && revoked.characterId() == (int) activeRole.id(),
          "Session.revoke preserves account and characterId contract");
      require(!WearSync.selected(ctx, revoked), "revoked session rejected by selected");
      expectNoOwnedCharacter(() -> WearSync.publish(ctx, revoked), "revoked session publish");
      require(
          revoked.equipmentSnapshot() == null,
          "revoked session does not update equipmentSnapshot");
      require(
          drainPackets(revoked).isEmpty(), "revoked session receives no appearance frames");
    } finally {
      closeSession(revoked);
    }
  }

  private static void verifySoftDeletedAndOtherAccountBlocked(
      GameContext ctx,
      CharacterDao dao,
      CharacterDao.Character deletedRole,
      CharacterDao.Character otherRole) {
    Session session = new Session("wear-soft-other", new EmbeddedChannel(), Stage.GAME);
    try {
      session.account("wear_revoked_active_acc");
      session.characterId((int) deletedRole.id());
      require(!WearSync.selected(ctx, session), "soft-deleted role rejected by selected");
      expectNoOwnedCharacter(() -> WearSync.publish(ctx, session), "soft-deleted role publish");
      require(session.equipmentSnapshot() == null, "soft-deleted role leaves snapshot null");
      require(drainPackets(session).isEmpty(), "soft-deleted role sends no packets");

      session.characterId((int) otherRole.id());
      require(!WearSync.selected(ctx, session), "other-account role rejected by selected");
      expectNoOwnedCharacter(() -> WearSync.publish(ctx, session), "other-account role publish");
      require(session.equipmentSnapshot() == null, "other-account role leaves snapshot null");
      require(drainPackets(session).isEmpty(), "other-account role sends no packets");

      require(
          dao.findById(deletedRole.id()) != null,
          "CharacterDao.findById preserves soft-deleted lookup contract");
    } finally {
      closeSession(session);
    }
  }

  private static void verifyHardDeletedRoleBlocked(
      Database db, GameContext ctx, CharacterDao dao, CharacterDao.Character activeRole)
      throws Exception {
    sql(db, "DELETE FROM game_character WHERE id = " + activeRole.id());
    require(dao.findById(activeRole.id()) == null, "hard-deleted role findById returns null");

    Session session = new Session("wear-hard-deleted", new EmbeddedChannel(), Stage.GAME);
    try {
      session.account("wear_revoked_active_acc");
      session.characterId((int) activeRole.id());
      require(!WearSync.selected(ctx, session), "hard-deleted role rejected by selected");
      expectNoOwnedCharacter(() -> WearSync.publish(ctx, session), "hard-deleted role publish");
      require(session.equipmentSnapshot() == null, "hard-deleted role leaves snapshot null");
      require(drainPackets(session).isEmpty(), "hard-deleted role sends no packets");
    } finally {
      closeSession(session);
    }
  }

  private static void expectNoOwnedCharacter(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(
          "No owned character".equals(expected.getMessage()),
          label + " message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static Path resolveResourceRoot() {
    if (Files.isDirectory(Path.of("resource-minimal"))) {
      return Path.of("resource-minimal").toAbsolutePath();
    }
    return Path.of("../resource-minimal").toAbsolutePath();
  }

  private static void bootstrapMinimalContextTables(Database db) throws Exception {
    bootstrapCoreMetadataTables(db);
    bootstrapEquipmentAndProjectionTables(db);
  }

  private static void bootstrapCoreMetadataTables(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " ClassType INTEGER, DefaultStage TEXT, ActionListId TEXT,"
            + " StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
            + " DefaultCustomizing_SelectedSkinColorIndex INTEGER, Scale TEXT,"
            + " EquipCategories TEXT DEFAULT 'SWORD', BaseStatusId TEXT DEFAULT '')",
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, DefaultStage, ActionListId,"
            + " StageDefaultActionId, VillageDefaultActionId,"
            + " DefaultCustomizing_SelectedSkinColorIndex, Scale, EquipCategories, BaseStatusId)"
            + " VALUES(1, 'WARRIOR', 11, 'FixtureStage', 'ACT_WARRIOR', 'IDLE', 'V_IDLE',"
            + " 0, '(1,1,1)', 'SWORD', '')",
        "CREATE TABLE IF NOT EXISTS StageInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
            + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)",
        "CREATE TABLE IF NOT EXISTS Quest("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "INSERT OR IGNORE INTO gameplay_setting(key, value)"
            + " VALUES ('default_village', 'FixtureVillage')",
        "CREATE TABLE IF NOT EXISTS class_skill("
            + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)",
        "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY,"
            + " base_max INTEGER NOT NULL DEFAULT 70, membership_max INTEGER NOT NULL DEFAULT 30,"
            + " reset_time TEXT NOT NULL DEFAULT '06:00')",
        "INSERT OR IGNORE INTO fatigue_rule VALUES(1, 70, 30, '06:00')",
        "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
            + " business_day TEXT DEFAULT '', base_spent INTEGER NOT NULL DEFAULT 0,"
            + " membership_spent INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,"
            + " vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)",
        "ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''",
        "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
  }

  private static void bootstrapEquipmentAndProjectionTables(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL,"
            + " slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + " item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL,"
            + " item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW',"
            + " durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
            + " equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + " created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
            + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT,"
            + " equip_id INTEGER, instance_id INTEGER, source TEXT,"
            + " PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT,"
            + " tab_index INTEGER, slot_index INTEGER, inventory_tab TEXT, enabled INTEGER,"
            + " required_unlock TEXT)",
        "INSERT OR IGNORE INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL)",
        "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
            + " slot INTEGER NOT NULL, instance INTEGER NOT NULL, visible INTEGER NOT NULL"
            + " DEFAULT 1, PRIMARY KEY(character_id, tab, slot))",
        "CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL,"
            + " tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, tab, slot))",
        "CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL,"
            + " selector INTEGER NOT NULL, hidden INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, selector))",
        "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL,"
            + " color INTEGER NOT NULL, PRIMARY KEY(instance, channel))",
        "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
            + " revision INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER,"
            + " equip_part TEXT, PRIMARY KEY(character_id, equip_part))",
        "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT,"
            + " factor REAL)",
        "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,"
            + " attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,"
            + " panel_attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT,"
            + " status_key TEXT, value REAL, source TEXT)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT,"
            + " item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT,"
            + " StatusType TEXT, Range TEXT)",
        "INSERT OR IGNORE INTO DefaultStatusData VALUES"
            + "(1,'MaxHp','Int64',''),(2,'MaxMp','Int',''),(3,'AttackPower','Float','')");
    bootstrapProtocolTables(db);
  }

  private static void bootstrapProtocolTables(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER,"
            + " status_key TEXT, status_value REAL)",
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER,"
            + " tier TEXT, sub INTEGER)",
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)",
        "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','99'),('novice_join_level','99')",
        "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,"
            + " state TEXT DEFAULT 'NONE', left_at TEXT)",
        "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
            + " guild_id INTEGER, grade TEXT DEFAULT 'UNKNOWN')",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
            + " status_key TEXT, value REAL)",
        "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
            + " definition_xml TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
            + " UNIQUE(character_id, title_id))",
        "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
            + " slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER NOT NULL,"
            + " skill_id TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, skill_id))",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " Dyeable TEXT, EquipInfo_EquipPart TEXT, EquipInfo_PetInfoId TEXT,"
            + " EquipInfo_EquipmentSetInfo TEXT, EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
            + " EquipInfo_Status_key TEXT DEFAULT '', EquipInfo_Status_value TEXT DEFAULT '',"
            + " EquipInfo_BaseStatusId TEXT DEFAULT '', EquipInfo_MaxDurability REAL DEFAULT 100,"
            + " EquipInfo_EquipCategory TEXT DEFAULT '', EquipInfo_LimitLevel TEXT DEFAULT '1',"
            + " src_file TEXT DEFAULT '')");
    bootstrapRoleProjectionTables(db);
  }

  private static void bootstrapRoleProjectionTables(Database db) throws Exception {
    sql(
        db,
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,"
            + " skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,"
            + " tutorial_id TEXT NOT NULL, reported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + " PRIMARY KEY(character_id, tutorial_id))",
        "CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,"
            + " enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL DEFAULT 'test')",
        "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY,"
            + " suppress_notice INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'test')",
        "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " OwnerClassType TEXT, UsableClassTypeList TEXT DEFAULT '',"
            + " SkillDetailInfo_MinLevelToLearn TEXT DEFAULT '1')",
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY,"
            + " player_serial INTEGER, source TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER,"
            + " part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER,"
            + " source TEXT, PRIMARY KEY(character_id, part_type))",
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER"
            + " PRIMARY KEY, skin_index INTEGER, source TEXT)",
        "CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT,"
            + " value_type TEXT, value TEXT, PRIMARY KEY(scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_protocol_value(scope TEXT, character_id INTEGER,"
            + " field_path TEXT, value_type TEXT, value TEXT,"
            + " PRIMARY KEY(scope, character_id, field_path))",
        "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY,"
            + " slot_count INTEGER)",
        "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(0,22),(1,15),(2,15),(3,20)",
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,"
            + " status_type TEXT)",
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY"
            + " KEY, status_type TEXT, value TEXT)",
        "CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT,"
            + " status_type TEXT, value TEXT, PRIMARY KEY(class_id, status_key))",
        "CREATE TABLE IF NOT EXISTS equipment_slot_index(slot_name TEXT PRIMARY KEY,"
            + " slot_index INTEGER)",
        "INSERT OR IGNORE INTO equipment_slot_index VALUES('MAIN_WEAPON', 0)",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY"
            + " KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER,"
            + " SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drainPackets(Session session) {
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        decodeFrames(buf, packets);
      }
    }
    return packets;
  }

  private static void decodeFrames(ByteBuf buf, List<Packet> packets) {
    try {
      byte[] raw = new byte[buf.readableBytes()];
      buf.readBytes(raw);
      int offset = 0;
      while (offset + FrameCodec.HEADER_LEN <= raw.length) {
        int totalLen = (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
        int opcode = (raw[offset + 4] & 0xFF) | ((raw[offset + 5] & 0xFF) << 8);
        byte[] body = new byte[totalLen - FrameCodec.HEADER_LEN];
        System.arraycopy(raw, offset + FrameCodec.HEADER_LEN, body, 0, body.length);
        packets.add(new Packet(opcode, body));
        offset += totalLen;
      }
    } finally {
      buf.release();
    }
  }

  private static void closeSession(Session session) {
    if (session != null && session.channel() instanceof EmbeddedChannel embedded) {
      embedded.finishAndReleaseAll();
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
