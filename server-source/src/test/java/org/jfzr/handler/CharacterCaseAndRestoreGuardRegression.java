/* 【模块职责】验证 CharacterDao 九处大小写归一化缺口与 CharacterLifecycle.handleRestoreWithoutPending 活跃态拦截回归。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上调用 CharacterDao 与 CharacterLifecycle 包内入口，不触碰真实存档或端口。
 * 【线程模型与不变量】独立临时库 + EmbeddedChannel；不依赖 purgeSingleExpiredRow 独立基线缺陷，验证所有九处缺口与恢复门禁。
 * 【安全修改指南（供人类与轻量 AI 阅读）】直接运行 main 验证；不得弱化跨账号 72h 复用、同账号冷静期阻断或 findByName 软删可见性契约。
 */

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CharacterCaseAndRestoreGuardRegression {
  private static final int OP_CREATE_REPLY = 1230;
  private static final int OP_RESTORE_REPLY = 11629;

  private CharacterCaseAndRestoreGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("char-case-restore-guard-");
    Path dbPath = workDir.resolve("case_guard.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
      GameHandler game = new GameHandler(ctx);
      verifyCaseInsensitiveNameChecksAndLegacyRestore(ctx, game, workDir);
      verifyMixedCaseLoginSixDaoEntriesAndPlan(ctx);
      verifyRestoreMixedCaseExpiredAndWithoutPendingGuard(ctx, game);
      verifyAdjacentSoftDeleteVisibilityAndActivePriority(ctx);
      System.out.println("CHARACTER_CASE_AND_RESTORE_GUARD_OK");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      deleteDbFiles(dbPath);
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyCaseInsensitiveNameChecksAndLegacyRestore(
      GameContext ctx, GameHandler game, Path workDir) throws Exception {
    long accA = ctx.accounts().findOrCreate("CaseAccA", "pw").id();
    long accB = ctx.accounts().findOrCreate("CaseAccB", "pw").id();
    CharacterDao dao = ctx.characters();

    CharacterDao.Character hero = dao.create(accA, 0, "Hero", 1);
    require(hero != null, "seed Hero failed");

    // 1. Active character blocks case-variant name across accounts and in availableCreationSlot
    require(dao.nameExists("CaseAccB", "hErO"), "nameExists(loginB, hErO) must be true");
    require(dao.nameExistsForAccount(accB, "hErO"), "nameExistsForAccount(accB, hErO) must be true");

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session sessionB = new Session("case-b", ch, Stage.GAME);
      sessionB.account("caseaccb");
      sessionB.accountId(accB);
      int slot = CharacterLifecycle.availableCreationSlot(game, sessionB, "caseaccb", "hErO", 1);
      require(slot == -1, "availableCreationSlot must reject case-variant duplicate hErO, got " + slot);
      List<Packet> replies = drainPackets(ch);
      require(hasReplyCode(replies, OP_CREATE_REPLY, 6), "availableCreationSlot rejection must send NG(6)");
    } finally {
      ch.finishAndReleaseAll();
    }

    // 2. Soft-deleted Hero blocks same-account case-variant, allows cross-account 72h reuse
    require(dao.markDeleted("caseacca", "Hero"), "markDeleted Hero must succeed");
    require(dao.nameExists("caseacca", "hErO"), "same-account cooldown must block nameExists(loginA, hErO)");
    require(
        dao.nameExistsForAccount(accA, "hErO"),
        "same-account cooldown must block nameExistsForAccount(accA, hErO)");
    require(!dao.nameExists("CaseAccB", "hErO"), "72h cross-account reuse: nameExists(loginB, hErO) must be false");
    require(
        !dao.nameExistsForAccount(accB, "hErO"),
        "72h cross-account reuse: nameExistsForAccount(accB, hErO) must be false");

    // 3. Legacy DB without idx_character_active_name_nocase must still block applyRestore on case-variant active
    Path legacyPath = workDir.resolve("legacy_no_idx.db");
    try (Database legacyDb = new Database(legacyPath.toString())) {
      legacyDb.applySchema();
      try (var conn = legacyDb.open(); var st = conn.createStatement()) {
        st.executeUpdate("DROP INDEX IF EXISTS idx_character_active_name_nocase");
      }
      var accDao = new org.jfzr.data.dao.AccountDao(legacyDb);
      long legA = accDao.findOrCreate("LegacyA", "pw").id();
      long legB = accDao.findOrCreate("LegacyB", "pw").id();
      CharacterDao legacyCharDao = new CharacterDao(legacyDb);

      CharacterDao.Character softHero = legacyCharDao.create(legA, 0, "Hero", 1);
      require(softHero != null, "legacy seed Hero failed");
      require(legacyCharDao.markDeleted("legacya", "Hero"), "legacy markDeleted Hero failed");
      String beforeDeleteAt = rawDeleteAt(legacyDb, softHero.id());
      require(beforeDeleteAt != null && !beforeDeleteAt.isBlank(), "legacy Hero delete_at must be set");

      CharacterDao.Character activeVariant = legacyCharDao.create(legB, 0, "hErO", 1);
      require(activeVariant != null, "cross-account create hErO during cooldown must succeed");

      require(
          !legacyCharDao.restore("legacya", "Hero"),
          "legacy restore(Hero) must fail when active hErO exists even without nocase index");
      require(
          beforeDeleteAt.equals(rawDeleteAt(legacyDb, softHero.id())),
          "legacy failed restore must preserve delete_at");

      // Also verify blank delete_at active row blocks applyRestore
      setDeleteAt(legacyDb, activeVariant.id(), "   ");
      require(
          !legacyCharDao.restore("legacya", "Hero"),
          "legacy restore(Hero) must fail when active hErO has blank delete_at");
    } finally {
      deleteDbFiles(legacyPath);
    }
  }

  private static void verifyMixedCaseLoginSixDaoEntriesAndPlan(GameContext ctx) throws Exception {
    long accId = ctx.accounts().findOrCreate("MixedCaseAcc", "pw").id();
    CharacterDao dao = ctx.characters();
    CharacterDao.Character active = dao.create(accId, 0, "MixedOne", 1);
    CharacterDao.Character blankActive = dao.create(accId, 1, "MixedBlank", 1);
    require(active != null && blankActive != null, "seed MixedOne / MixedBlank failed");
    setDeleteAt(ctx.database(), blankActive.id(), "   ");

    try (var conn = ctx.database().open(); var st = conn.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement("
              + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, quantity INTEGER NOT NULL)");
      st.executeUpdate(
          "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity) VALUES("
              + active.id()
              + ", 'premium_player_slot', 3)");
    }

    String[] variants = {"mixedcaseacc", "MIXEDCASEACC", "  mIxEdCaSeAcC  "};
    for (String login : variants) {
      require(dao.isActiveOwned(login, active.id()), "isActiveOwned(active) failed for " + login);
      require(dao.isActiveOwned(login, blankActive.id()), "isActiveOwned(blank) failed for " + login);
      require(
          dao.maxCharacterSlots(login) == CharacterDao.MAX_ROLE_PER_ACCOUNT + 3,
          "maxCharacterSlots failed for " + login);
    }

    require(dao.markDeleted("  MIXEDCASEACC  ", "MixedOne"), "markDeleted failed for mixed-case login");
    for (String login : variants) {
      require(!dao.isActiveOwned(login, active.id()), "isActiveOwned must be false after soft delete");
      CharacterDao.Character pending = dao.findPendingDeletedByLoginAndName(login, "MixedOne");
      require(pending != null && pending.id() == active.id(), "findPendingDeletedByLoginAndName failed for " + login);
      require(
          dao.findPendingDeletedByLoginAndName(login, "mixedone") == null,
          "findPendingDeletedByLoginAndName must keep ch.name case-sensitive");
      require(dao.nameExists(login, "mIxEdOnE"), "nameExists(login, mIxEdOnE) must hit own pending character");
    }

    require(dao.restore("mixedcaseacc", "MixedOne"), "restore failed for mixed-case login");
    require(dao.isActiveOwned("MIXEDCASEACC", active.id()), "isActiveOwned must be true after restore");

    // Verify EXPLAIN QUERY PLAN hits idx_account_login_nocase
    String plan =
        explainPlan(
            ctx.database(),
            "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id WHERE LOWER(a.login) = LOWER(?)",
            "mixedcaseacc");
    require(
        plan.contains("idx_account_login_nocase"),
        "EXPLAIN QUERY PLAN must use idx_account_login_nocase, got: " + plan);
  }

  private static void verifyRestoreMixedCaseExpiredAndWithoutPendingGuard(
      GameContext ctx, GameHandler game) throws Exception {
    long accId = ctx.accounts().findOrCreate("MixedRestoreAcc", "pw").id();
    CharacterDao dao = ctx.characters();
    CharacterDao.Character expiredHero = dao.create(accId, 0, "MixedHero", 1);
    CharacterDao.Character pendingHero = dao.create(accId, 1, "PendingDirect", 1);
    CharacterDao.Character corruptHero = dao.create(accId, 2, "CorruptDirect", 1);
    CharacterDao.Character activeHero = dao.create(accId, 3, "ActiveHero", 1);
    CharacterDao.Character blankActiveHero = dao.create(accId, 4, "BlankActiveHero", 1);
    require(
        expiredHero != null
            && pendingHero != null
            && corruptHero != null
            && activeHero != null
            && blankActiveHero != null,
        "seed restore guard heroes failed");

    String past = LocalDateTime.now().minusHours(3).toString();
    String future = LocalDateTime.now().plusHours(48).toString();
    setDeleteAt(ctx.database(), expiredHero.id(), past);
    setDeleteAt(ctx.database(), pendingHero.id(), future);
    setDeleteAt(ctx.database(), corruptHero.id(), "not-a-timestamp");
    setDeleteAt(ctx.database(), blankActiveHero.id(), "   ");

    Method handleWithoutPending =
        CharacterLifecycle.class.getDeclaredMethod(
            "handleRestoreWithoutPending", GameHandler.class, Session.class, String.class, String.class);
    handleWithoutPending.setAccessible(true);

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session session = new Session("mixed-restore-session", ch, Stage.GAME);
      session.account("mixedrestoreacc");
      session.accountId(accId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);

      // 1. onRestorePlayer for mixed-case account with expired soft-deleted character -> NG(1), no role list
      drainPackets(ch);
      CharacterLifecycle.onRestorePlayer(game, session, new Packet(0, wstrPacket("MixedHero")));
      List<Packet> expiredReplies = drainPackets(ch);
      require(
          hasReplyCode(expiredReplies, OP_RESTORE_REPLY, 1),
          "onRestorePlayer on expired MixedHero must reply NG(1)");
      require(
          expiredReplies.size() == 1,
          "onRestorePlayer on expired MixedHero must not push role list, got " + expiredReplies.size());
      require(
          past.equals(rawDeleteAt(ctx.database(), expiredHero.id())),
          "onRestorePlayer on expired MixedHero must preserve delete_at");

      // 2. Direct handleRestoreWithoutPending when findByName hits expired / pending / corrupted delete_at
      for (Object[] tc :
          new Object[][] {
            {"MixedHero", expiredHero.id(), past},
            {"PendingDirect", pendingHero.id(), future},
            {"CorruptDirect", corruptHero.id(), "not-a-timestamp"}
          }) {
        String name = (String) tc[0];
        long charId = (Long) tc[1];
        String expectedDeleteAt = (String) tc[2];
        drainPackets(ch);
        handleWithoutPending.invoke(null, game, session, "mixedrestoreacc", name);
        List<Packet> replies = drainPackets(ch);
        require(
            hasReplyCode(replies, OP_RESTORE_REPLY, 1),
            "handleRestoreWithoutPending on soft-deleted " + name + " must reply NG(1)");
        require(
            replies.size() == 1,
            "handleRestoreWithoutPending on soft-deleted " + name + " must not push role list");
        require(
            expectedDeleteAt.equals(rawDeleteAt(ctx.database(), charId)),
            "handleRestoreWithoutPending must not alter delete_at for " + name);
      }

      // 3. Truly active (NULL or blank delete_at) on a clean mixed-case account still gets idempotent OK(0) + role list push
      long cleanAccId = ctx.accounts().findOrCreate("MixedActiveAcc", "pw").id();
      CharacterDao.Character cleanActive = dao.create(cleanAccId, 0, "CleanActiveHero", 1);
      CharacterDao.Character cleanBlank = dao.create(cleanAccId, 1, "CleanBlankHero", 1);
      require(cleanActive != null && cleanBlank != null, "seed clean active heroes failed");
      setDeleteAt(ctx.database(), cleanBlank.id(), "   ");
      session.account("mixedactiveacc");
      session.accountId(cleanAccId);
      for (String activeName : new String[] {"CleanActiveHero", "CleanBlankHero"}) {
        drainPackets(ch);
        CharacterLifecycle.onRestorePlayer(game, session, new Packet(0, wstrPacket(activeName)));
        List<Packet> replies = drainPackets(ch);
        require(
            hasReplyCode(replies, OP_RESTORE_REPLY, 0),
            "onRestorePlayer on active " + activeName + " must keep idempotent OK(0)");
        require(
            replies.size() > 1,
            "onRestorePlayer on active " + activeName + " must push role list");
      }
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyAdjacentSoftDeleteVisibilityAndActivePriority(GameContext ctx)
      throws Exception {
    long accId = ctx.accounts().findOrCreate("AdjacentAcc", "pw").id();
    CharacterDao dao = ctx.characters();
    CharacterDao.Character soft = dao.create(accId, 0, "DualName", 1);
    require(soft != null, "seed DualName failed");
    require(dao.markDeleted("adjacentacc", "DualName"), "markDeleted DualName failed");

    // Soft-deleted visibility for findById and findByName
    require(dao.findById(soft.id()) != null, "findById must still return soft-deleted character");
    CharacterDao.Character foundSoft = dao.findByName("adjacentacc", "DualName");
    require(foundSoft != null && foundSoft.id() == soft.id(), "findByName must still return soft-deleted character");

    // Coexisting active row must be prioritized by findByName
    long activeId = insertRawActiveRow(ctx.database(), accId, 1, "DualName");
    CharacterDao.Character foundActive = dao.findByName("ADJACENTACC", "DualName");
    require(
        foundActive != null && foundActive.id() == activeId,
        "findByName must prioritize active row over soft-deleted row");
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
        seedMinimalTables(schema);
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

  private static void seedMinimalTables(java.sql.Statement schema) throws Exception {
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, IsCreateableClass TEXT,"
            + " BaseStatusId TEXT, ActionListId TEXT, StageDefaultActionId TEXT,"
            + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
            + " DefaultQuest TEXT, DefaultEquipment_key TEXT, DefaultEquipment_value_key TEXT,"
            + " DefaultEquipment_value_value TEXT)");
    schema.executeUpdate(
        "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass)"
            + " VALUES(1, 'WARRIOR', '1', 'true')");
    schema.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
    schema.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
    schema.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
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
      schema.executeUpdate("INSERT OR IGNORE INTO role_protocol_inventory_group VALUES(" + tab + ", 0)");
    }
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipInfo_Status_key TEXT,"
            + " EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT,"
            + " EquipInfo_MaxDurability TEXT, EquipInfo_EquipPart TEXT, EquipInfo_LimitLevel TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
            + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, source_quest TEXT NOT NULL, PRIMARY KEY(character_id, equip_part))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL, source TEXT NOT NULL)");
    schema.executeUpdate("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(1, 100.0)");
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
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_quick_slot_state(character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1, manually_changed INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id, skill_tab, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot(class_id TEXT NOT NULL, slot INTEGER NOT NULL, skill_id TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(class_id, slot))");
    schema.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id = 1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
    schema.executeUpdate("INSERT OR IGNORE INTO fatigue_rule VALUES(1, 70, 'test')");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL, step_level INTEGER NOT NULL, bonus INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(vip_step, step_level))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    schema.executeUpdate("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER NOT NULL UNIQUE, source TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL, part_type TEXT NOT NULL, mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL, color2_index INTEGER NOT NULL, source TEXT NOT NULL, PRIMARY KEY(character_id, part_type))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL, source TEXT NOT NULL)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, title_id TEXT NOT NULL)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL, PRIMARY KEY(account_id, category, collection_id))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL, visible INTEGER NOT NULL DEFAULT 1, PRIMARY KEY(character_id, tab, slot))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER NOT NULL, selector INTEGER NOT NULL, hidden INTEGER NOT NULL, PRIMARY KEY(character_id, selector))");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY, guild_id, promotion, master_character_id, level, capacity, novice, hidden, notice_title, notice_content, notice_writer, notice_time)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER, grade TEXT, title TEXT NOT NULL DEFAULT '', memo TEXT NOT NULL DEFAULT '', joined_at INTEGER NOT NULL DEFAULT 0, contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY, state, updated_at)");
    schema.executeUpdate("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT, source TEXT)");
    schema.executeUpdate("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level', '0', 'test'), ('novice_join_level', '99', 'test')");
  }

  private static long insertRawActiveRow(Database db, long accId, int slot, String name)
      throws SQLException {
    String sql =
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia)"
            + " VALUES (?, ?, ?, 1, 1, 0, 0, 0) RETURNING id";
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accId);
      ps.setInt(2, slot);
      ps.setString(3, name);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "insertRawActiveRow failed");
        return rs.getLong(1);
      }
    }
  }

  private static void setDeleteAt(Database db, long charId, String deleteAt) throws SQLException {
    try (var conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET delete_at = ? WHERE id = ?")) {
      ps.setString(1, deleteAt);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static String rawDeleteAt(Database db, long charId) throws SQLException {
    try (var conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String explainPlan(Database db, String sql, String param) throws SQLException {
    StringBuilder plan = new StringBuilder();
    try (var conn = db.open(); var ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setString(1, param);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString(4)).append('\n');
        }
      }
    }
    return plan.toString();
  }

  private static byte[] wstrPacket(String value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(RoleListBuilder.wstr(value));
    return out.toByteArray();
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof Packet pkt) {
        out.add(pkt);
      } else if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE(); // flags
            int op = buf.readUnsignedShortLE();
            int bodyLen = Math.min(Math.max(0, totalLen - 6), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            out.add(new Packet(op, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static boolean hasReplyCode(List<Packet> packets, int expectedOp, int expectedCode) {
    for (Packet pkt : packets) {
      if (pkt.opcode() == expectedOp && pkt.body().length >= 4) {
        byte[] b = pkt.body();
        int code = (b[0] & 0xFF) | ((b[1] & 0xFF) << 8) | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 24);
        if (code == expectedCode) {
          return true;
        }
      }
    }
    return false;
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void restoreProp(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
