/* 【模块职责】验证选角、删角、恢复与建角入口对删除冷静期及已到期角色的门禁与惰性清理。
 * 【上游入口与下游输出】在临时隔离 SQLite 库上通过 GameContext 与 GameHandler 直接调用包内入口。
 * 【线程模型与不变量】仅使用临时库与 EmbeddedChannel，不触碰真实存档或网络监听端口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展删除状态机门禁时同步补充正反场景断言并保持零残留。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import java.sql.SQLException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class CharacterDeleteGuardsRegression {
  private static final int OP_CREATE_REPLY = 1230;
  private static final int OP_DELETE_REPLY = 43570;
  private static final int OP_RESTORE_REPLY = 11629;

  private CharacterDeleteGuardsRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--legacy-name-migration".equals(args[0])) {
      verifyLegacyCaseConflictMigrationSafety(Path.of(args[1]));
      return;
    }
    Path workDir = Files.createTempDirectory("character-delete-guards-");
    Path dbPath = workDir.resolve("guards.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
      GameHandler game = new GameHandler(ctx);
      verifySelectionAndLifecycleGuards(ctx, game);
      verifyLazyPurgeInCreationAndRoleList(ctx, game);
      verifyCreateClassValidation(ctx, game);
      verifyCreateGenderAndCustomizingValidation(ctx, game);
      verifyCreateNameValidation(ctx, game);
      verifyCrossAccountActiveNameUniqueness(ctx, game);
      verifyCaseInsensitiveUniquenessAndRestore(ctx, game);
      verifyLegacyCaseConflictMigrationSafety(workDir);
      verifyConcurrentCrossAccountCreationRace(ctx);
      verifySameAccountCooldownRejectionAndShadowingHandlers(ctx, game);
      verifyDeleteEscrowGuardAndPurgeFlow(ctx, game);
      System.out.println(
          "CHARACTER_DELETE_GUARDS_OK: select-pending, select-expired, delete-expired, restore-expired, create-purge, rolelist-purge, create-class-validation, create-gender-customizing-validation, create-name-validation, cross-account-unique-name, case-insensitive-unique-restore, legacy-case-conflict-migration, concurrent-create-race, same-account-cooldown-shadowing, escrow-guard-and-mail-purge");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static GameContext openMinimalContext(ServerConfig config) throws Exception {
    Database database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var connection = database.open();
          var schema = connection.createStatement()) {
        require(input != null, "missing /gameplay_defaults.sql");
        schema.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        seedClassInfoFixture(schema);
      }
      org.jfzr.data.EquipmentMigration.apply(database, config.resourceRoot());
      var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      constructor.setAccessible(true);
      return constructor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void verifySelectionAndLifecycleGuards(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    dao.create(accountId, 0, "PendingHero", 1);
    dao.create(accountId, 1, "ExpiredHero", 1);
    String future = LocalDateTime.now().plusHours(48).toString();
    String past = LocalDateTime.now().minusHours(2).toString();
    setDeleteAt(ctx.database(), login, "PendingHero", future);
    setDeleteAt(ctx.database(), login, "ExpiredHero", past);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("guard-session", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. SelectPlayer must reject DELETE_PENDING and DELETE_EXPIRED without selecting character
      RoleSelection.onSelectPlayer(game, session, new Packet(0, wstrPacket("PendingHero")));
      require(session.characterId() == -1, "DELETE_PENDING character must not be selected");

      RoleSelection.onSelectPlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      require(session.characterId() == -1, "DELETE_EXPIRED character must not be selected");

      // 2. DeletePlayer on DELETE_EXPIRED must reply NG (result=1) and preserve past delete_at
      drainPackets(channel);
      CharacterLifecycle.onDeletePlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      List<Packet> deleteReplies = drainPackets(channel);
      require(
          hasReplyCode(deleteReplies, OP_DELETE_REPLY, 1),
          "DeletePlayer on expired character must reply NG (1)");
      require(
          past.equals(rawDeleteAt(ctx.database(), login, "ExpiredHero")),
          "DeletePlayer on expired character must not extend delete_at");

      // 3. RestorePlayer on DELETE_EXPIRED must reply NG (result=1) and keep delete_at unchanged
      drainPackets(channel);
      CharacterLifecycle.onRestorePlayer(game, session, new Packet(0, wstrPacket("ExpiredHero")));
      List<Packet> restoreReplies = drainPackets(channel);
      require(
          hasReplyCode(restoreReplies, OP_RESTORE_REPLY, 1),
          "RestorePlayer on expired character must reply NG (1)");
      require(
          past.equals(rawDeleteAt(ctx.database(), login, "ExpiredHero")),
          "RestorePlayer on expired character must not clear delete_at");
      require(
          restoreReplies.size() == 1,
          "RestorePlayer on expired character must not push role list");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyLazyPurgeInCreationAndRoleList(GameContext ctx, GameHandler game)
      throws Exception {
    String createLogin = "full_expired_create";
    long createAccId = ctx.accounts().findOrCreate(createLogin, "").id();
    CharacterDao dao = ctx.characters();
    String past = LocalDateTime.now().minusHours(5).toString();
    for (int slot = 0; slot < CharacterDao.MAX_ROLE_PER_ACCOUNT; slot++) {
      String name = "OldChar" + slot;
      dao.create(createAccId, slot, name, 1);
      setDeleteAt(ctx.database(), createLogin, name, past);
    }
    require(dao.nextFreeSlot(createLogin) == -1, "all 8 slots must be occupied before purge");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("create-purge-session", channel, Stage.GAME);
      session.account(createLogin);
      session.accountId(createAccId);

      int slot = CharacterLifecycle.availableCreationSlot(game, session, createLogin, "OldChar0", 1);
      require(slot == 0, "availableCreationSlot must lazily purge expired rows and return slot 0, got " + slot);
      require(dao.listByLogin(createLogin).isEmpty(), "all 8 expired rows must be physically purged");
    } finally {
      channel.finishAndReleaseAll();
    }

    String listLogin = "expired_rolelist_acc";
    long listAccId = ctx.accounts().findOrCreate(listLogin, "").id();
    dao.create(listAccId, 0, "PurgeMe", 1);
    setDeleteAt(ctx.database(), listLogin, "PurgeMe", past);

    EmbeddedChannel listChannel = new EmbeddedChannel();
    try {
      Session session = new Session("list-purge-session", listChannel, Stage.GAME);
      session.account(listLogin);
      session.accountId(listAccId);
      SessionGatewayRouter.pushRoleList(game, session, listLogin);
      require(
          dao.findByName(listLogin, "PurgeMe") == null,
          "pushRoleList must lazily purge expired characters");
      require(
          dao.nextFreeSlot(listLogin) == 0,
          "pushRoleList must reclaim slot 0 after purging expired character");
    } finally {
      listChannel.finishAndReleaseAll();
    }
  }

  private static void seedClassInfoFixture(java.sql.Statement schema) throws Exception {
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, IsCreateableClass TEXT,"
            + " BaseStatusId TEXT, ActionListId TEXT, StageDefaultActionId TEXT,"
            + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
            + " DefaultQuest TEXT, DefaultEquipment_key TEXT, DefaultEquipment_value_key TEXT,"
            + " DefaultEquipment_value_value TEXT)");
    schema.executeUpdate(
        "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
    schema.executeUpdate(
        "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
    schema.executeUpdate(
        "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
    schema.executeUpdate("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
    schema.executeUpdate("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS role_protocol_default("
            + "scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL,"
            + " value TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(scope, field_path))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_protocol_value("
            + "character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL,"
            + " value_type TEXT NOT NULL, value TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, scope, field_path))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group("
            + "tab_index INTEGER PRIMARY KEY CHECK(tab_index >= 0),"
            + " slot_count INTEGER NOT NULL CHECK(slot_count >= 0), source TEXT NOT NULL)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES"
            + "(0, 22, 'test'), (1, 15, 'test'), (2, 15, 'test'), (3, 20, 'test')");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group("
            + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL)");
    for (int tab = 0; tab < 13; tab++) {
      schema.executeUpdate(
          "INSERT OR IGNORE INTO role_protocol_inventory_group VALUES(" + tab + ", 0)");
    }
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipInfo_Status_key TEXT,"
            + " EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT,"
            + " EquipInfo_MaxDurability TEXT, EquipInfo_EquipPart TEXT, EquipInfo_LimitLevel TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
            + "level INTEGER, required_rating REAL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_level_rule("
            + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
            + "character_id INTEGER, status_key TEXT, value INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
            + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL,"
            + " source_quest TEXT NOT NULL, PRIMARY KEY(character_id, equip_part))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
            + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL, source TEXT NOT NULL)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(1, 100.0)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO stage_combat_power_setting VALUES"
            + "('percent', '100'), ('attack_factor', '1'), ('primary_step', '1'),"
            + "('primary_step_bonus', '0'), ('primary_linear', '0'),"
            + "('critical_BaseProbability', '0'), ('critical_DeltaPerValueDiff', '0'),"
            + "('critical_Min', '0'), ('critical_Max', '1')");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS Skill("
            + "Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT,"
            + " SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT,"
            + " SkillDetailInfo_MaxLevel TEXT, SkillDetailInfo_AutoLearnSkillLevel TEXT,"
            + " SkillDetailInfo_LimitedLevel TEXT, SkillDetailInfo_SpToLearn TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule("
            + "skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quick_slot_state("
            + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1,"
            + " manually_changed INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
            + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
            + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, skill_tab, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
            + "class_id TEXT NOT NULL, slot INTEGER NOT NULL, skill_id TEXT NOT NULL,"
            + " source TEXT NOT NULL, PRIMARY KEY(class_id, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_fatigue("
            + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL,"
            + " base_spent INTEGER NOT NULL DEFAULT 0 CHECK(base_spent >= 0),"
            + " membership_spent INTEGER NOT NULL DEFAULT 0 CHECK(membership_spent >= 0))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS fatigue_rule("
            + "id INTEGER PRIMARY KEY CHECK(id = 1), base_max INTEGER NOT NULL,"
            + " source TEXT NOT NULL)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO fatigue_rule VALUES(1, 70, 'test')");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_fatigue_rule("
            + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL, bonus INTEGER NOT NULL,"
            + " source TEXT NOT NULL, PRIMARY KEY(vip_step, step_level))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
            + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS Quest("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS quest_rule_definition("
            + "quest_id TEXT PRIMARY KEY, category TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS StageInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
            + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_progression("
            + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0,"
            + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_protocol_identity("
            + "character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE"
            + " CHECK(player_serial > 0), source TEXT NOT NULL,"
            + " created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing("
            + "character_id INTEGER NOT NULL, part_type TEXT NOT NULL,"
            + " mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL,"
            + " color2_index INTEGER NOT NULL, source TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, part_type))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state("
            + "character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL,"
            + " source TEXT NOT NULL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS p4_selected_title("
            + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quest_title("
            + "oid INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, title_id TEXT NOT NULL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS p4_account_collection("
            + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id, category, collection_id))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS p3_worn("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, tab, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
            + "character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, selector))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS game_guild("
            + "id INTEGER PRIMARY KEY, guild_id, promotion, master_character_id,"
            + " level, capacity, novice, hidden, notice_title, notice_content,"
            + " notice_writer, notice_time)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS guild_member("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT,"
            + " title TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '',"
            + " joined_at INTEGER NOT NULL DEFAULT 0, contribution INTEGER NOT NULL DEFAULT 0,"
            + " coin INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_novice_guild("
            + "character_id INTEGER PRIMARY KEY, state, updated_at)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO guild_rule VALUES"
            + "('novice_leave_level', '0', 'test'), ('novice_join_level', '99', 'test')");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS Skill("
            + "Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT,"
            + " SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT,"
            + " SkillDetailInfo_MaxLevel TEXT, SkillDetailInfo_AutoLearnSkillLevel TEXT,"
            + " SkillDetailInfo_LimitedLevel TEXT, SkillDetailInfo_SpToLearn TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
            + "class_id TEXT, slot INTEGER, skill_id TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
            + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
            + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, skill_tab, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quick_slot_state("
            + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1,"
            + " manually_changed INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass) VALUES "
            + "(1, 'WARRIOR', '1', 'true'),"
            + "(2, 'BERSERKER', '2', 'false'),"
            + "(3, 'SHADOW_MAGE', '3', '0'),"
            + "(25, 'F_SCYTHE_00', '25', '1')");
  }

  private static void verifyCreateClassValidation(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "create_class_guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("create-class-guard", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);

      assertCreateRejected(game, session, channel, dao, login, "GhostClass", 29, expectedNg);
      assertCreateRejected(game, session, channel, dao, login, "EarlyPromoted", 2, expectedNg);
      assertCreateRejected(game, session, channel, dao, login, "ZeroFlagClass", 3, expectedNg);

      drainPackets(channel);
      int warriorSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "BaseWarrior", 1);
      require(warriorSlot == 0, "creatable base class (true) must be accepted, got " + warriorSlot);
      int sideClassSlot = CharacterLifecycle.availableCreationSlot(game, session, login, "SideScythe", 25);
      require(sideClassSlot == 0, "creatable base class (1) must be accepted, got " + sideClassSlot);
      require(drainPackets(channel).isEmpty(), "valid base classes must not emit NG replies");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void assertCreateRejected(
      GameHandler game,
      Session session,
      EmbeddedChannel channel,
      CharacterDao dao,
      String login,
      String name,
      int classType,
      byte[] expectedNg) {
    drainPackets(channel);
    CharacterLifecycle.onCreatePlayer(game, session, new Packet(0, buildCreatePacketBody(name, classType)));
    List<Packet> replies = drainPackets(channel);
    require(
        replies.size() == 1
            && replies.get(0).opcode() == OP_CREATE_REPLY
            && Arrays.equals(replies.get(0).body(), expectedNg),
        "invalid classType=" + classType + " must reply with CreateReplyBuilder.buildNg(6)");
    require(
        dao.findByName(login, name) == null && dao.listByLogin(login).isEmpty(),
        "rejected classType=" + classType + " must not persist to game_character");
  }

  private static byte[] buildCreatePacketBody(String name, int classType) {
    return buildCreatePacketBody(name, 0, classType, 0, List.of(new PartSpec("HEAD", 0, 0, 0)));
  }

  private record PartSpec(String partType, int mesh, int color1, int color2) {}

  private static byte[] buildCreatePacketBody(
      String name, int genderWire, int classType, int skinIndex, List<PartSpec> parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(128);
    out.writeBytes(RoleListBuilder.wstr(name));
    CharacterLifecycle.writeU32(out, genderWire);
    CharacterLifecycle.writeU32(out, classType);
    writeU16(out, OpcodeHash.hash16("CustomizingData"));
    writeU16(out, OpcodeHash.hash16("Apple::CustomizingData"));
    writeU16(out, OpcodeHash.hash16("CustomizingPartDatas"));
    writeU16(out, 14652);
    CharacterLifecycle.writeU32(out, parts.size());
    for (int i = 0; i < parts.size(); i++) {
      PartSpec part = parts.get(i);
      writeU16(out, OpcodeHash.hash16("item_" + i));
      writeU16(out, OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData"));
      out.writeBytes(RoleListBuilder.wstr(part.partType()));
      out.write(part.mesh() & 0xFF);
      out.write(part.color1() & 0xFF);
      out.write(part.color2() & 0xFF);
    }
    CharacterLifecycle.writeU32(out, skinIndex);
    return out.toByteArray();
  }

  private static void verifyCreateGenderAndCustomizingValidation(
      GameContext ctx, GameHandler game) throws Exception {
    verifyAppearanceWireCheckRules();
    String login = "create_appearance_guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    List<PartSpec> validParts =
        List.of(new PartSpec("HEAD", 1, 2, 3), new PartSpec("EYE", 0, 1, 0));

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("create-appearance-guard", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);

      // 1. 非法性别 wire=99（解析为 playerGender=0）搭配合法部件必须被拒绝
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "BadGenderHero",
          buildCreatePacketBody("BadGenderHero", 99, 1, 0, validParts),
          expectedNg,
          "invalid genderWire=99");

      // 2. 合法性别搭配高位字节（0xFF/0xFE/0xFD -> -1/-2/-3）必须被拒绝
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "NegIndexHero",
          buildCreatePacketBody(
              "NegIndexHero", 0, 1, 0, List.of(new PartSpec("HEAD", 0xFF, 0xFE, 0xFD))),
          expectedNg,
          "negative mesh/color indices");

      // 3. 合法性别搭配越界 skinIndex（-9999 / 777777）必须被拒绝
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "NegSkinHero",
          buildCreatePacketBody("NegSkinHero", 0, 1, -9999, validParts),
          expectedNg,
          "negative skinIndex=-9999");
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "HugeSkinHero",
          buildCreatePacketBody("HugeSkinHero", 0, 1, 777777, validParts),
          expectedNg,
          "out-of-range skinIndex=777777");

      // 4. 合法性别搭配 0 部件列表必须被拒绝
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "EmptyPartsHero",
          buildCreatePacketBody("EmptyPartsHero", 0, 1, 0, List.of()),
          expectedNg,
          "empty parts list");
      assertCreatePayloadRejected(
          game,
          session,
          channel,
          dao,
          login,
          "EmptyPartsHugeSkin",
          buildCreatePacketBody("EmptyPartsHugeSkin", 0, 1, 777777, List.of()),
          expectedNg,
          "empty parts list with out-of-range skinIndex");

      // 5. 合法男性（wire=0 -> gender=1）与合法女性（wire=1 -> gender=2）建角放行并准确落库
      assertValidCreatePersisted(
          ctx, game, session, channel, dao, login, "ValidMaleHero", 0, 1, 7, validParts);
      assertValidCreatePersisted(
          ctx, game, session, channel, dao, login, "ValidFemaleHero", 1, 2, 7, validParts);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAppearanceWireCheckRules() {
    require(!AppearanceWireCheck.isValidCreateGender(0), "gender 0 must be invalid");
    require(AppearanceWireCheck.isValidCreateGender(1), "gender 1 must be valid");
    require(AppearanceWireCheck.isValidCreateGender(2), "gender 2 must be valid");
    require(!AppearanceWireCheck.isValidCreateGender(3), "gender 3 must be invalid");

    Map<String, Object> validHead =
        Map.of(
            "PartType", "HEAD",
            "SelectedMeshInfoIndex", 0L,
            "SelectedPart1ColorIndex", 127L,
            "SelectedPart2ColorIndex", 64L);
    require(!AppearanceWireCheck.isValidCreateCustomizing(null), "null customizing must fail");
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(new PlayerManagement.Customizing(List.of(), 0)),
        "empty parts must fail");
    require(
        AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(validHead), 63)),
        "boundary values mesh=0, color1=127, skin=63 must pass");
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(validHead), 64)),
        "skinIndex=64 must fail");
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(validHead), -1)),
        "skinIndex=-1 must fail");
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(validHead, validHead), 0)),
        "duplicate PartType must fail");
    Map<String, Object> badSlot =
        Map.of(
            "PartType", "WING",
            "SelectedMeshInfoIndex", 0L,
            "SelectedPart1ColorIndex", 0L,
            "SelectedPart2ColorIndex", 0L);
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(badSlot), 0)),
        "unknown PartType must fail");
    Map<String, Object> overflowIndex =
        Map.of(
            "PartType", "HEAD",
            "SelectedMeshInfoIndex", 128L,
            "SelectedPart1ColorIndex", 0L,
            "SelectedPart2ColorIndex", 0L);
    require(
        !AppearanceWireCheck.isValidCreateCustomizing(
            new PlayerManagement.Customizing(List.of(overflowIndex), 0)),
        "mesh index 128 must fail");
  }

  private static void assertCreatePayloadRejected(
      GameHandler game,
      Session session,
      EmbeddedChannel channel,
      CharacterDao dao,
      String login,
      String name,
      byte[] body,
      byte[] expectedNg,
      String caseLabel) {
    drainPackets(channel);
    CharacterLifecycle.onCreatePlayer(game, session, new Packet(0, body));
    List<Packet> replies = drainPackets(channel);
    require(
        replies.size() == 1
            && replies.get(0).opcode() == OP_CREATE_REPLY
            && Arrays.equals(replies.get(0).body(), expectedNg),
        caseLabel + " must reply with OP_CREATE_REPLY + CreateReplyBuilder.buildNg(6)");
    require(
        dao.findByName(login, name) == null && dao.listByLogin(login).isEmpty(),
        caseLabel + " must not persist to game_character");
  }

  private static void assertValidCreatePersisted(
      GameContext ctx,
      GameHandler game,
      Session session,
      EmbeddedChannel channel,
      CharacterDao dao,
      String login,
      String name,
      int genderWire,
      int expectedGender,
      int expectedSkin,
      List<PartSpec> parts)
      throws Exception {
    drainPackets(channel);
    byte[] body = buildCreatePacketBody(name, genderWire, 1, expectedSkin, parts);
    CharacterLifecycle.onCreatePlayer(game, session, new Packet(0, body));
    List<Packet> replies = drainPackets(channel);
    require(!replies.isEmpty(), "valid create for " + name + " must emit reply packets");

    CharacterDao.Character created = dao.findByName(login, name);
    require(created != null, "valid create must persist character " + name);
    int storedGender = queryCharacterGender(ctx.database(), created.id());
    require(
        storedGender == expectedGender,
        "character " + name + " must store gender=" + expectedGender + ", got " + storedGender);
    int storedSkin = queryCustomizingSkinIndex(ctx.database(), created.id());
    require(
        storedSkin == expectedSkin,
        "character " + name + " must store skin_index=" + expectedSkin + ", got " + storedSkin);
    Map<String, int[]> storedParts = queryCustomizingParts(ctx.database(), created.id());
    require(
        storedParts.size() == parts.size(),
        "character " + name + " customizing part count mismatch: " + storedParts.size());
    for (PartSpec part : parts) {
      int[] row = storedParts.get(part.partType());
      require(
          row != null
              && row[0] == part.mesh()
              && row[1] == part.color1()
              && row[2] == part.color2(),
          "character " + name + " part " + part.partType() + " mismatch");
    }
  }

  private static int queryCharacterGender(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gender FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int queryCustomizingSkinIndex(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : Integer.MIN_VALUE;
      }
    }
  }

  private static Map<String, int[]> queryCustomizingParts(Database db, long characterId)
      throws Exception {
    Map<String, int[]> result = new java.util.HashMap<>();
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT part_type, mesh_index, color1_index, color2_index"
                    + " FROM character_protocol_customizing WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          result.put(
              rs.getString(1), new int[] {rs.getInt(2), rs.getInt(3), rs.getInt(4)});
        }
      }
    }
    return result;
  }

  private static void writeU16(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >>> 8) & 0xFF);
  }

  private static byte[] wstrPacket(String value) {
    return RoleListBuilder.wstr(value);
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE(); // flags
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(Math.max(0, totalLen - 6), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static boolean hasReplyCode(List<Packet> packets, int opcode, int expectedResult) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && packet.body().length >= 4) {
        int result = RoleSelection.readU32(packet.body(), 0);
        if (result == expectedResult) {
          return true;
        }
      }
    }
    return false;
  }

  private static void setDeleteAt(Database db, String login, String name, String value)
      throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE game_character SET delete_at = ? WHERE name = ? "
                    + "AND account_id = (SELECT id FROM account WHERE login = ?)")) {
      ps.setString(1, value);
      ps.setString(2, name);
      ps.setString(3, login);
      ps.executeUpdate();
    }
  }

  private static String rawDeleteAt(Database db, String login, String name) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT ch.delete_at FROM game_character ch JOIN account a ON a.id = ch.account_id "
                    + "WHERE a.login = ? AND ch.name = ?")) {
      ps.setString(1, login);
      ps.setString(2, name);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void verifyCrossAccountActiveNameUniqueness(GameContext ctx, GameHandler game)
      throws Exception {
    String loginA = "dup_acc_a";
    String loginB = "dup_acc_b";
    String loginC = "dup_acc_c";
    long accAId = ctx.accounts().findOrCreate(loginA, "").id();
    long accBId = ctx.accounts().findOrCreate(loginB, "").id();
    long accCId = ctx.accounts().findOrCreate(loginC, "").id();
    CharacterDao dao = ctx.characters();

    CharacterDao.Character heroA = dao.create(loginA, 0, "SharedHero", 1, 1, null, null);
    require(heroA != null, "account A must create SharedHero");
    require(dao.nameExists("SharedHero"), "global nameExists must see active SharedHero");
    require(dao.nameExists(loginB, "SharedHero"), "2-arg nameExists must see other account active SharedHero");

    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chA = new EmbeddedChannel();
    try {
      Session sessionB = new Session("dup-b-session", chB, Stage.GAME);
      sessionB.account(loginB);
      sessionB.accountId(accBId);
      int slotB = CharacterLifecycle.availableCreationSlot(game, sessionB, loginB, "SharedHero", 1);
      require(slotB == -1, "account B availableCreationSlot must reject duplicate active name");
      List<Packet> createReplies = drainPackets(chB);
      require(
          hasExactPayload(createReplies, OP_CREATE_REPLY, CreateReplyBuilder.buildNg(6)),
          "account B duplicate name must reply OP_CREATE_REPLY with buildNg(6)");

      require(
          dao.create(accBId, 0, "SharedHero", 1) == null,
          "CharacterDao.create(long) must reject cross-account duplicate active name");
      require(
          dao.create(loginB, 0, "SharedHero", 1, 1, null, null) == null,
          "CharacterDao.create(login) must reject cross-account duplicate active name");
      require(
          countActiveByName(ctx.database(), "SharedHero") == 1,
          "active SharedHero row count must remain 1");
      assertRawDuplicateActiveInsertFails(ctx.database(), accBId, "SharedHero");

      // Account A enters 72h delete cooldown -> Account B can create SharedHero -> Account A restore must fail cleanly
      require(dao.markDeleted(loginA, "SharedHero"), "account A markDeleted must succeed");
      require(!dao.nameExists("SharedHero"), "pending-delete character must not block active nameExists");
      CharacterDao.Character heroB = dao.create(loginB, 0, "SharedHero", 1, 1, null, null);
      require(heroB != null, "account B must be able to create SharedHero while A is pending delete");
      require(countActiveByName(ctx.database(), "SharedHero") == 1, "active SharedHero count must stay 1");

      Session sessionA = new Session("dup-a-session", chA, Stage.GAME);
      sessionA.account(loginA);
      sessionA.accountId(accAId);
      drainPackets(chA);
      CharacterLifecycle.onRestorePlayer(game, sessionA, new Packet(0, wstrPacket("SharedHero")));
      List<Packet> restoreConflictReplies = drainPackets(chA);
      require(
          hasReplyCode(restoreConflictReplies, OP_RESTORE_REPLY, 1),
          "RestorePlayer with active name conflict must reply NG (1)");
      require(
          restoreConflictReplies.size() == 1,
          "RestorePlayer with active name conflict must not push role list");
      require(
          rawDeleteAt(ctx.database(), loginA, "SharedHero") != null,
          "conflicted restore must keep account A delete_at intact");

      // After account B expires and is purged, account A can restore; after A expires and is purged, account C can create
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(ctx.database(), loginB, "SharedHero", past);
      require(dao.purgeExpiredByLogin(loginB) == 1, "expired account B character must be purged");
      require(
          dao.restore(loginA, "SharedHero"),
          "CharacterDao.restore must succeed once conflicting active character is purged");
      require(
          rawDeleteAt(ctx.database(), loginA, "SharedHero") == null
              && countActiveByName(ctx.database(), "SharedHero") == 1,
          "restored account A character must be the single active SharedHero");

      setDeleteAt(ctx.database(), loginA, "SharedHero", past);
      require(dao.purgeExpiredByLogin(loginA) == 1, "expired account A character must be purged");
      CharacterDao.Character heroC = dao.create(accCId, 0, "SharedHero", 1);
      require(heroC != null && countActiveByName(ctx.database(), "SharedHero") == 1,
          "account C must be able to reuse SharedHero after full purge");
    } finally {
      chB.finishAndReleaseAll();
      chA.finishAndReleaseAll();
    }
  }

  private static void verifyConcurrentCrossAccountCreationRace(GameContext ctx) throws Exception {
    int threads = 6;
    String[] logins = new String[threads];
    for (int i = 0; i < threads; i++) {
      logins[i] = "race_acc_" + i;
      ctx.accounts().findOrCreate(logins[i], "");
    }
    CharacterDao dao = ctx.characters();
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger successes = new AtomicInteger();
    AtomicReference<Throwable> unexpected = new AtomicReference<>();
    Thread[] workers = new Thread[threads];
    for (int i = 0; i < threads; i++) {
      final String login = logins[i];
      workers[i] =
          new Thread(
              () -> {
                try {
                  barrier.await();
                  CharacterDao.Character created =
                      dao.create(login, 0, "RaceHero", 1, 1, null, null);
                  if (created != null) {
                    successes.incrementAndGet();
                  }
                } catch (Throwable failure) {
                  unexpected.compareAndSet(null, failure);
                }
              });
      workers[i].start();
    }
    for (Thread worker : workers) {
      worker.join(10_000L);
      require(!worker.isAlive(), "concurrent creation worker timed out");
    }
    if (unexpected.get() != null) {
      throw new AssertionError("concurrent creation threw unexpected error", unexpected.get());
    }
    require(successes.get() == 1, "exactly 1 concurrent creation must succeed, got " + successes.get());
    require(
        countActiveByName(ctx.database(), "RaceHero") == 1,
        "concurrent creation must leave exactly 1 active RaceHero row");
  }

  private static void verifySameAccountCooldownRejectionAndShadowingHandlers(
      GameContext ctx, GameHandler game) throws Exception {
    String login = "same_acc_shadow";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    CharacterDao.Character oldHero = dao.create(accountId, 0, "Hero", 1);
    require(oldHero != null, "seed Hero failed");
    require(dao.markDeleted(login, "Hero"), "markDeleted Hero must succeed");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("same-acc-shadow-session", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. 同一账号在冷静期内重建同名角色必须被 CharacterLifecycle 明确拒绝
      drainPackets(channel);
      int slot = CharacterLifecycle.availableCreationSlot(game, session, login, "Hero", 1);
      require(slot == -1, "同账号软删冷静期内 availableCreationSlot 必须拒绝重名 Hero");
      require(
          hasExactPayload(drainPackets(channel), OP_CREATE_REPLY, CreateReplyBuilder.buildNg(6)),
          "同账号软删冷静期重名建角必须返回 buildNg(6)");
      require(dao.listByLogin(login).size() == 1, "拒绝重名建角后不得产生第二行记录");

      // 2. 手工构造历史同账号同名（slot=0 软删 Hero + slot=1 活跃 Hero），验证选角/恢复/pushRoleList 消歧
      long activeId = insertRawActiveCharacter(ctx.database(), accountId, 1, "Hero");
      game.onPacket(session, new Packet(OpcodeCatalog.OP_SELECT_PLAYER, wstrPacket("Hero")));
      require(
          session.characterId() == activeId,
          "历史同名数据下 SelectPlayer 必须选中活跃角色 id=" + activeId + "，实际=" + session.characterId());

      // 恢复请求在活跃同名存在时必须针对待删行校验并拒绝，避免破坏活跃行
      drainPackets(channel);
      CharacterLifecycle.onRestorePlayer(game, session, new Packet(0, wstrPacket("Hero")));
      List<Packet> restoreReplies = drainPackets(channel);
      require(
          hasReplyCode(restoreReplies, OP_RESTORE_REPLY, 1),
          "历史同名数据下 RestorePlayer 在活跃行存在时必须返回 NG (1)");

      // 旧软删行跨过到期时间后，按 ID 判定仅旧行过期，pushRoleList 仅清理旧软删行而不误清理新活跃角色
      String past = LocalDateTime.now().minusMinutes(5).toString();
      setDeleteAtById(ctx.database(), oldHero.id(), past);
      require(dao.isDeleteExpiredById(oldHero.id()), "旧软删行到期后按 ID 判定必须为已过期");
      require(!dao.isDeleteExpiredById(activeId), "旧软删行到期时新活跃角色按 ID 判定不得为已过期");
      drainPackets(channel);
      game.onPacket(session, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
      require(dao.findById(oldHero.id()) == null, "旧软删行到期后应被 pushRoleList 清理");
      CharacterDao.Character remainingActive = dao.findById(activeId);
      require(
          remainingActive != null && "Hero".equals(remainingActive.name()),
          "旧软删行到期后新活跃角色必须完整保留");
      require(
          !dao.isDeletePendingById(activeId) && !dao.isDeleteExpiredById(activeId),
          "新活跃角色状态必须保持活跃");

      // 3. 历史同名数据下 DeletePlayer 必须定位并软删活跃行，而非命中旧软删行走幂等跳过
      CharacterDao.Character oldHero2 = dao.create(accountId, 2, "HeroDel", 1);
      require(oldHero2 != null && dao.markDeletedById(oldHero2.id()), "seed HeroDel pending failed");
      long activeId2 = insertRawActiveCharacter(ctx.database(), accountId, 3, "HeroDel");
      drainPackets(channel);
      game.onPacket(session, new Packet(OpcodeCatalog.OP_DELETE_PLAYER, wstrPacket("HeroDel")));
      require(
          hasReplyCode(drainPackets(channel), OP_DELETE_REPLY, 0),
          "历史同名数据下 DeletePlayer 必须返回 OK (0)");
      require(
          dao.isDeletePendingById(activeId2),
          "历史同名数据下 DeletePlayer 必须将活跃角色 id=" + activeId2 + " 标记为待删");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static long insertRawActiveCharacter(
      Database db, long accountId, int slot, String name) throws SQLException {
    String sql =
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia)"
            + " VALUES (?, ?, ?, 1, 1, 0, 0, 0) RETURNING id";
    try (var conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, slot);
      ps.setString(3, name);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "insertRawActiveCharacter failed");
        return rs.getLong(1);
      }
    }
  }

  private static void setDeleteAtById(Database db, long characterId, String value)
      throws SQLException {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, value);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  private static boolean hasExactPayload(List<Packet> packets, int opcode, byte[] expected) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode && Arrays.equals(packet.body(), expected)) {
        return true;
      }
    }
    return false;
  }

  private static int countActiveByName(Database db, String name) throws Exception {
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM game_character WHERE name = ? AND delete_at IS NULL")) {
      ps.setString(1, name);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void assertRawDuplicateActiveInsertFails(Database db, long accountId, String name)
      throws Exception {
    boolean rejected = false;
    try (var conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(account_id, slot_index, name) VALUES(?, 0, ?)")) {
      ps.setLong(1, accountId);
      ps.setString(2, name);
      ps.executeUpdate();
    } catch (SQLException expected) {
      rejected = true;
    }
    require(rejected, "idx_character_active_name must reject raw duplicate active insert");
  }

  private static void verifyCreateNameValidation(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "name_guard_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    CharacterDao dao = ctx.characters();
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    String[] invalidNames = {
      "Hero\nFAKE LOG",
      "Hero\rFAKE",
      "Hero\tTab",
      "Hero\u001B[31mRed",
      "Hero\u200B",
      "Hero\u202Eabc",
      " Hero",
      "Hero ",
      " Hero ",
      "A",
      "12345678901234567",
      "Hero!@#",
      "Hero Name"
    };
    String[] validNames = {
      "Hero_01",
      "Hero-99",
      "剑魂01",
      "ヒーロー",
      "영웅1",
      "Ab",
      "1234567890123456"
    };
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("name-guard-session", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);

      for (String bad : invalidNames) {
        require(!CharacterLifecycle.isValidCharacterName(bad), "expected invalid name: " + bad);
        assertCreateRejected(game, session, channel, dao, login, bad, 1, expectedNg);
      }
      require(
          !CharacterLifecycle.sanitizeForLog("Hero\nFAKE\u001B\u200B").contains("\n"),
          "sanitizeForLog must escape newlines");

      for (String good : validNames) {
        require(CharacterLifecycle.isValidCharacterName(good), "expected valid name: " + good);
        drainPackets(channel);
        int slot = CharacterLifecycle.availableCreationSlot(game, session, login, good, 1);
        require(slot == 0, "valid name must be accepted: " + good + ", got slot " + slot);
        require(drainPackets(channel).isEmpty(), "valid name must not emit NG reply: " + good);
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCaseInsensitiveUniquenessAndRestore(GameContext ctx, GameHandler game)
      throws Exception {
    String loginA = "nocase_acc_a";
    String loginB = "nocase_acc_b";
    long accAId = ctx.accounts().findOrCreate(loginA, "").id();
    long accBId = ctx.accounts().findOrCreate(loginB, "").id();
    CharacterDao dao = ctx.characters();

    CharacterDao.Character heroA = dao.create(loginA, 0, "Hero", 1, 1, null, null);
    require(heroA != null, "account A must create Hero");
    require(dao.nameExists("hero"), "nameExists must detect lowercase hero");
    require(dao.nameExists("HERO"), "nameExists must detect uppercase HERO");
    require(
        dao.create(accBId, 0, "hero", 1) == null,
        "CharacterDao.create(long) must reject lowercase hero");
    require(
        dao.create(loginB, 0, "HERO", 1, 1, null, null) == null,
        "CharacterDao.create(login) must reject uppercase HERO");
    assertRawDuplicateActiveInsertFails(ctx.database(), accBId, "hero");
    assertRawDuplicateActiveInsertFails(ctx.database(), accBId, "HERO");

    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chA = new EmbeddedChannel();
    try {
      Session sessionB = new Session("nocase-b-session", chB, Stage.GAME);
      sessionB.account(loginB);
      sessionB.accountId(accBId);
      int slotLower = CharacterLifecycle.availableCreationSlot(game, sessionB, loginB, "hero", 1);
      require(slotLower == -1, "availableCreationSlot must reject lowercase hero");
      require(
          hasExactPayload(drainPackets(chB), OP_CREATE_REPLY, CreateReplyBuilder.buildNg(6)),
          "lowercase hero creation must reply NG(6)");

      // Account B creates soft-deleted "hero" while A is soft-deleted, then A restores "Hero":
      // B restoring "hero" must be rejected while active "Hero" exists.
      require(dao.markDeleted(loginA, "Hero"), "account A markDeleted Hero must succeed");
      CharacterDao.Character heroB = dao.create(loginB, 0, "hero", 1, 1, null, null);
      require(heroB != null, "account B must create hero while Hero is soft-deleted");
      require(dao.markDeleted(loginB, "hero"), "account B markDeleted hero must succeed");
      require(dao.restore(loginA, "Hero"), "account A restore Hero must succeed");

      require(
          !dao.restore(loginB, "hero"),
          "CharacterDao.restore(hero) must fail when active Hero exists");
      Session sessionB2 = new Session("nocase-b-restore", chA, Stage.GAME);
      sessionB2.account(loginB);
      sessionB2.accountId(accBId);
      drainPackets(chA);
      CharacterLifecycle.onRestorePlayer(game, sessionB2, new Packet(0, wstrPacket("hero")));
      List<Packet> restoreReplies = drainPackets(chA);
      require(
          hasReplyCode(restoreReplies, OP_RESTORE_REPLY, 1),
          "RestorePlayer for soft-deleted hero must reply NG(1) when active Hero exists");
      require(
          rawDeleteAt(ctx.database(), loginB, "hero") != null,
          "rejected case-conflict restore must keep delete_at intact");
    } finally {
      chB.finishAndReleaseAll();
      chA.finishAndReleaseAll();
    }
  }

  private static void verifyLegacyCaseConflictMigrationSafety(Path workDir) throws Exception {
    Path legacyDbPath = workDir.resolve("legacy-case-conflict.db");
    try (Database db = new Database(legacyDbPath.toString())) {
      try (var conn = db.open();
          var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE account (id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT NOT NULL UNIQUE,"
                + " password_hash TEXT NOT NULL DEFAULT '', publisher TEXT NOT NULL DEFAULT 'tencent',"
                + " banned INTEGER NOT NULL DEFAULT 0, cash_point INTEGER NOT NULL DEFAULT 0,"
                + " created_at TEXT NOT NULL DEFAULT (datetime('now')), last_login_at TEXT)");
        stmt.execute(
            "CREATE TABLE game_character (id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,"
                + " slot_index INTEGER NOT NULL, name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 0,"
                + " level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0,"
                + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, raw_blob BLOB,"
                + " part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0,"
                + " part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0,"
                + " part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0,"
                + " part_eye INTEGER NOT NULL DEFAULT 0, color_head INTEGER NOT NULL DEFAULT 0,"
                + " color_upper INTEGER NOT NULL DEFAULT 0, color_lower INTEGER NOT NULL DEFAULT 0,"
                + " color_hand INTEGER NOT NULL DEFAULT 0, color_foot INTEGER NOT NULL DEFAULT 0,"
                + " color_face INTEGER NOT NULL DEFAULT 0, color_eye INTEGER NOT NULL DEFAULT 0,"
                + " gender INTEGER NOT NULL DEFAULT 0, delete_at TEXT,"
                + " created_at TEXT NOT NULL DEFAULT (datetime('now')),"
                + " updated_at TEXT NOT NULL DEFAULT (datetime('now')),"
                + " UNIQUE(account_id, slot_index))");
        stmt.execute("INSERT INTO account(id, login) VALUES (1, 'legacy_a'), (2, 'legacy_b'), (3, 'legacy_c')");
        stmt.execute("INSERT INTO game_character(account_id, slot_index, name) VALUES (1, 0, 'LegacyDup')");
        stmt.execute("INSERT INTO game_character(account_id, slot_index, name) VALUES (2, 0, 'legacydup')");
      }

      // Must not throw even with existing case-variant duplicates.
      db.applySchema();

      try (var conn = db.open();
          var ps =
              conn.prepareStatement(
                  "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'idx_character_active_name_nocase'");
          var rs = ps.executeQuery()) {
        require(!rs.next(), "nocase unique index must be skipped when legacy conflicts exist");
      }

      CharacterDao dao = new CharacterDao(db);
      require(dao.nameExists("LEGACYDUP"), "nameExists must still block new case variant");
      require(
          dao.create(3L, 0, "LEGACYDUP", 1) == null,
          "CharacterDao.create must still block new case variant on legacy conflict DB");
    } finally {
      Files.deleteIfExists(legacyDbPath);
      Files.deleteIfExists(Path.of(legacyDbPath + "-wal"));
      Files.deleteIfExists(Path.of(legacyDbPath + "-shm"));
    }
  }

  private static void verifyDeleteEscrowGuardAndPurgeFlow(GameContext ctx, GameHandler game)
      throws Exception {
    Database db = ctx.database();
    CharacterDao dao = ctx.characters();
    var mailSvc = new org.jfzr.economy.MailService(db);
    var waveDao = new org.jfzr.data.dao.P12WaveStateDao(db);
    try (var conn = db.open(); var st = conn.createStatement()) {
      waveDao.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }

    String aliceLogin = "escrow_alice";
    String bobLogin = "escrow_bob";
    String bobMultiLogin = "escrow_bob_multi";
    long aliceAccId = ctx.accounts().findOrCreate(aliceLogin, "").id();
    long bobAccId = ctx.accounts().findOrCreate(bobLogin, "").id();
    long bobMultiAccId = ctx.accounts().findOrCreate(bobMultiLogin, "").id();
    CharacterDao.Character alice = dao.create(aliceAccId, 0, "EscrowAlice", 1);
    CharacterDao.Character bob = dao.create(bobAccId, 0, "EscrowBob", 1);
    CharacterDao.Character bobMulti = dao.create(bobMultiAccId, 0, "EscrowBobMulti", 1);
    CharacterDao.Character bobAlt = dao.create(bobMultiAccId, 1, "EscrowBobAlt", 1);
    require(
        alice != null && bob != null && bobMulti != null && bobAlt != null,
        "seed escrow characters failed");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("UPDATE game_character SET gold = 1000 WHERE id = " + alice.id());
    }
    mailSvc.sendMail(alice.id(), "EscrowBob", "OneGoldDos", "1g", 1L, 0L, 0L, List.of());
    mailSvc.sendMail(alice.id(), "EscrowBobMulti", "OneGoldDos2", "1g", 1L, 0L, 0L, List.of());

    EmbeddedChannel bobChannel = new EmbeddedChannel();
    try {
      Session bobSession = new Session("escrow-bob-session", bobChannel, Stage.GAME);
      bobSession.account(bobLogin);
      bobSession.accountId(bobAccId);
      ctx.sessions().add(bobSession);
      ctx.sessions().claimAccountOwnership(bobSession);

      // 1. DeletePlayer on character holding unclaimed 1-gold mail replies NG (result=1) and keeps delete_at NULL
      drainPackets(bobChannel);
      CharacterLifecycle.onDeletePlayer(game, bobSession, new Packet(0, wstrPacket("EscrowBob")));
      List<Packet> replies = drainPackets(bobChannel);
      require(
          hasReplyCode(replies, OP_DELETE_REPLY, 1),
          "DeletePlayer with unclaimed mail must reply NG (1)");
      require(
          replies.size() == 1,
          "Rejected DeletePlayer must not push role list");
      require(
          rawDeleteAt(db, bobLogin, "EscrowBob") == null,
          "Rejected DeletePlayer must keep delete_at NULL");

      // 2. Expired Bob with 1-gold mail: pushRoleList must not throw, purges Bob, returns 1g to Alice
      String past = LocalDateTime.now().minusHours(2).toString();
      setDeleteAt(db, bobLogin, "EscrowBob", past);
      drainPackets(bobChannel);
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(dao.findByName(bobLogin, "EscrowBob") == null, "pushRoleList must purge expired Bob after mail return");
      require(dao.nextFreeSlot(bobLogin) == 0, "pushRoleList must free slot 0 after purging Bob");

      // 2b. Multi-role account: expired BobMulti purged while surviving BobAlt stays intact
      setDeleteAt(db, bobMultiLogin, "EscrowBobMulti", past);
      require(dao.purgeExpiredByLogin(bobMultiLogin) == 1, "purgeExpiredByLogin must purge BobMulti");
      require(dao.findByName(bobMultiLogin, "EscrowBobMulti") == null, "BobMulti must be physically deleted");
      require(dao.findByName(bobMultiLogin, "EscrowBobAlt") != null, "surviving BobAlt must be retained");
      var aliceReturn = mailSvc.listDetailed(alice.id());
      require(
          aliceReturn.size() == 2
              && aliceReturn.stream().allMatch(m -> "MAIL_RETURN".equals(m.mailKind())),
          "Alice must receive 2 MAIL_RETURN messages after Bob and BobMulti purge");

      // 3. Expired role with active p12_trade_escrow: pushRoleList skips purge, hides role, selection rejects;
      // once settled, next pushRoleList purges it and frees slot 0
      CharacterDao.Character skipRole = dao.create(bobAccId, 0, "EscrowSkip", 1);
      require(skipRole != null, "seed EscrowSkip failed");
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate(
            "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,gold_a,gold_b,dia_a,dia_b,"
                + "items_a,items_b,state,updated_at) VALUES('p12-handler-skip',"
                + skipRole.id() + "," + alice.id() + ",50,0,0,0,'','','OPEN',1000)");
      }
      setDeleteAt(db, bobLogin, "EscrowSkip", past);
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(
          dao.findByName(bobLogin, "EscrowSkip") != null,
          "pushRoleList must skip purging expired character with active non-mail escrow");
      RoleSelection.onSelectPlayer(game, bobSession, new Packet(0, wstrPacket("EscrowSkip")));
      require(
          bobSession.characterId() == -1,
          "skipped expired character must still be rejected by SelectPlayer");

      try (var conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate(
            "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='p12-handler-skip'");
      }
      SessionGatewayRouter.pushRoleList(game, bobSession, bobLogin);
      require(
          dao.findByName(bobLogin, "EscrowSkip") == null && dao.nextFreeSlot(bobLogin) == 0,
          "pushRoleList must purge expired character once non-mail escrow settles");
    } finally {
      bobChannel.finishAndReleaseAll();
    }
  }
}
