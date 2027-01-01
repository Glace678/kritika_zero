/* 【模块职责】覆盖双技能页生产解锁、独立 SP 池与 GameSps 投影、跨页同技能洗点、0xE5F2 S2C 实时刷新推送与转职重置回归。
 * 【上游入口与下游输出】由 SkillTabSwitchRegression.run 调用，创建独立临时 SQLite 库验证真实生产 DAO 与 P12WaveRouter 链路。
 * 【线程模型与不变量】所有测试在临时隔离库单线程执行，退出前关闭批写引擎与 GameContext，不污染外部存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 SkillTabSnapshotStore、SkillLearningDao、P12StockSyncSender 后运行 SkillTabSwitchRegression。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12ProgressionMiscService.SkillTabState;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SkillTabSnapshotStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class SkillTabSpLedgerScenarios {
  private static final long ACCOUNT_ID = 2001L;
  private static final int CHAR_UNLOCK_ENTITLEMENT = 301;
  private static final int CHAR_UNLOCK_CONSUMABLE = 302;
  private static final int CHAR_SP_AND_RESET = 303;
  private static final int CHAR_PROMOTION = 304;
  private static final int OP_CHANGE_SKILL_TAB = P12ProgressionMiscService.OP_CHANGE_SKILL_TAB;

  private final AtomicInteger checks;

  SkillTabSpLedgerScenarios(AtomicInteger checks) {
    this.checks = checks;
  }

  void runAll(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("sp-ledger.db");
    Database db = new Database(dbPath.toString());
    try {
      seedFullLedgerDatabase(db);
      verifyProductionUnlockEntryPoints(db);
      verifyIndependentSpPoolLevelUpAndProjection(db, dbPath);
      verifyCrossTabSameSkillResetAndLedgerIsolation(db);
      verifyLiveTabSwitchS2cRefreshFrames(db, dbPath);
      verifyPromotionClearsAllSnapshotsAndResetsTabIndex(db);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private void verifyProductionUnlockEntryPoints(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session lockedSession = townSession(CHAR_UNLOCK_ENTITLEMENT, ACCOUNT_ID, "ProdUser");

    // 未解锁前切页 1 必须拒绝
    dispatchOffline(db, lockedSession, u16(1));
    dao.flush();
    SkillTabState before = readTabState(db, CHAR_UNLOCK_ENTITLEMENT);
    check(
        before.selectedTabIndex() == 0 && !before.extendSkillTab(),
        "locked char 301 switching to tab 1 must remain (0, false)");

    // 1) 通过生产商城权益核销入口 P12WaveStateDao.grantEntitlement 解锁
    int qty = dao.grantEntitlement(CHAR_UNLOCK_ENTITLEMENT, "extend_skill_tab", 1, 0L);
    check(qty == 1, "grantEntitlement must return quantity 1");
    SkillTabState afterEnt = readTabState(db, CHAR_UNLOCK_ENTITLEMENT);
    check(
        afterEnt.selectedTabIndex() == 0 && afterEnt.extendSkillTab(),
        "grantEntitlement(extend_skill_tab) must call grantExtendSkillTab and persist unlocked state");
    check(
        dao.loadProgressionLevel(
                CHAR_UNLOCK_ENTITLEMENT, P12ProgressionMiscService.STATE_EXTEND_SKILL_TAB, 0)
            == 1,
        "p12_progression_state(extend_skill_tab) must be persisted as 1");

    // 2) 通过生产消耗品核销入口 ConsumableUseDao.use(EXTEND_SKILL_TAB) 解锁
    SkillTabState beforeCons = readTabState(db, CHAR_UNLOCK_CONSUMABLE);
    check(!beforeCons.extendSkillTab(), "char 302 must start locked before consumable use");
    ConsumableUseDao.Outcome outcome =
        new ConsumableUseDao(db).use(CHAR_UNLOCK_CONSUMABLE, 1, 0, true, false);
    check(
        outcome.ok() && "EXTEND_SKILL_TAB".equals(outcome.effect()),
        "EXTEND_SKILL_TAB consumable must succeed, got " + outcome.code());
    SkillTabState afterCons = readTabState(db, CHAR_UNLOCK_CONSUMABLE);
    check(
        afterCons.selectedTabIndex() == 0 && afterCons.extendSkillTab(),
        "EXTEND_SKILL_TAB consumable must unlock extendSkillTab");
    ConsumableUseDao.Outcome duplicate =
        new ConsumableUseDao(db).use(CHAR_UNLOCK_CONSUMABLE, 1, 1, true, false);
    check(
        !duplicate.ok() && "SKILL_TAB_ALREADY_EXTENDED".equals(duplicate.code()),
        "second EXTEND_SKILL_TAB consumable must be rejected without consuming");
  }

  private void verifyIndependentSpPoolLevelUpAndProjection(Database db, Path dbPath)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.grantEntitlement(CHAR_SP_AND_RESET, "extend_skill_tab:perm", 1, 0L);
    SkillLearningDao learner = new SkillLearningDao(db);
    Session session = townSession(CHAR_SP_AND_RESET, ACCOUNT_ID, "ProdUser");

    // 页 0 初始 100 SP，学习 Skill_Shared 到 3 级（每级 10 SP -> 花费 30 SP，剩 70 SP）
    int sharedHash = SkillInstanceDao.hash("Skill_Shared");
    SkillLearningDao.Change learnTab0 =
        learner.learn(
            CHAR_SP_AND_RESET,
            new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(sharedHash, 3, 0))));
    check(
        learnTab0.oldSp() == 100 && learnTab0.newSp() == 70,
        "tab 0 learn must spend 30 SP (100 -> 70), got " + learnTab0);

    // 停留在页 0 时请求学习页 1 必须拒绝
    boolean wrongTabRejected = false;
    try {
      learner.learn(
          CHAR_SP_AND_RESET,
          new SkillActionCodec.Request(1, List.of(new SkillActionCodec.Target(sharedHash, 4, 0))));
    } catch (SkillLearningDao.Rejected expected) {
      wrongTabRejected = expected.result == 4;
    }
    check(wrongTabRejected, "learning on inactive tab 1 while on tab 0 must be rejected");

    // 切到页 1：页 1 初始 SP 应为 100 SP（70 + 30）
    dispatchOffline(db, session, u16(1));
    dao.flush();
    check(
        readProgressionSp(db, CHAR_SP_AND_RESET) == 100,
        "first switch to tab 1 must initialize SP to 100, got "
            + readProgressionSp(db, CHAR_SP_AND_RESET));

    // 在页 1 学习同一技能 Skill_Shared 到 2 级（花费 20 SP，剩 80 SP）
    SkillLearningDao.Change learnTab1 =
        learner.learn(
            CHAR_SP_AND_RESET,
            new SkillActionCodec.Request(1, List.of(new SkillActionCodec.Target(sharedHash, 2, 0))));
    check(
        learnTab1.oldSp() == 100 && learnTab1.newSp() == 80 && learnTab1.tab() == 1,
        "tab 1 learn must spend 20 SP (100 -> 80), got " + learnTab1);

    // RoleSaveProjection.GameSps 必须输出 [70, 80]
    List<Long> gameSpsBeforeLevelUp = readProjectedGameSps(dbPath, CHAR_SP_AND_RESET, 20);
    check(
        List.of(70L, 80L).equals(gameSpsBeforeLevelUp),
        "RoleSaveProjection GameSps must be [70, 80], got " + gameSpsBeforeLevelUp);

    // 角色升级新增 10 SP -> 两页分别变为 80 与 90 SP
    CharacterProgressionDao.Change levelUp =
        new CharacterProgressionDao(db)
            .grant(CHAR_SP_AND_RESET, "level-up-sp-test", 1000L, "TEST_LEVEL_UP");
    check(
        levelUp.applied()
            && levelUp.after().level() == 21
            && levelUp.after().skillPoints() == 90,
        "level up must grant +10 SP to active tab 1 (80 -> 90), got " + levelUp);
    List<Long> gameSpsAfterLevelUp = readProjectedGameSps(dbPath, CHAR_SP_AND_RESET, 21);
    check(
        List.of(80L, 90L).equals(gameSpsAfterLevelUp),
        "after +10 SP level up, GameSps must be [80, 90], got " + gameSpsAfterLevelUp);
  }

  private void verifyCrossTabSameSkillResetAndLedgerIsolation(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session session = townSession(CHAR_SP_AND_RESET, ACCOUNT_ID, "ProdUser");
    session.villageEntry(true);
    session.combatPlayerHp(100.0);

    int spendingCountBeforeReset = queryInt(db, "SELECT COUNT(*) FROM character_skill_spending WHERE character_id = " + CHAR_SP_AND_RESET);

    // 当前在页 1（Skill_Shared=2, SP=90, 本页花费 20），执行洗点
    Object tab1Reset = invokeApplyIfReset(db, session, new ConsumableUseCodec.Request(1, 0));
    check(tab1Reset != null, "tab 1 skill reset must succeed without Ambiguous/OutsidePaid error");
    check(
        (int) invokeAccessor(tab1Reset, "oldSp") == 90
            && (int) invokeAccessor(tab1Reset, "newSp") == 110,
        "tab 1 reset must refund 20 SP (90 -> 110)");
    check(
        querySkillLevel(db, CHAR_SP_AND_RESET, "Skill_Shared") == 0,
        "tab 1 Skill_Shared must be reset to 0");

    // 切回页 0：页 0 的 Skill_Shared=3 与 SP=80 完整保留
    dispatchOffline(db, session, u16(0));
    dao.flush();
    check(
        querySkillLevel(db, CHAR_SP_AND_RESET, "Skill_Shared") == 3,
        "switching back to tab 0 must preserve Skill_Shared level 3");
    check(
        readProgressionSp(db, CHAR_SP_AND_RESET) == 80,
        "switching back to tab 0 must preserve tab 0 SP 80");

    // 在页 0 独立执行洗点：精准返还页 0 花费的 30 SP（80 -> 110）
    Object tab0Reset = invokeApplyIfReset(db, session, new ConsumableUseCodec.Request(1, 0));
    check(tab0Reset != null, "tab 0 independent skill reset must succeed");
    check(
        (int) invokeAccessor(tab0Reset, "oldSp") == 80
            && (int) invokeAccessor(tab0Reset, "newSp") == 110,
        "tab 0 reset must refund 30 SP (80 -> 110)");
    check(
        querySkillLevel(db, CHAR_SP_AND_RESET, "Skill_Shared") == 0,
        "tab 0 Skill_Shared must be reset to 0");

    // 历史已结算审计行未被删除（单调不减）
    int spendingCountAfterReset =
        queryInt(
            db,
            "SELECT COUNT(*) FROM character_skill_spending WHERE character_id = "
                + CHAR_SP_AND_RESET);
    check(
        spendingCountAfterReset >= spendingCountBeforeReset,
        "historical character_skill_spending audit rows must not be deleted");
  }

  private void verifyLiveTabSwitchS2cRefreshFrames(Database db, Path dbPath) throws Exception {
    // 准备角色 303：当前在页 0（SP=110），学习 Skill_Shared(1级, 槽位 1) 后切到页 1
    SkillLearningDao learner = new SkillLearningDao(db);
    int sharedHash = SkillInstanceDao.hash("Skill_Shared");
    learner.learn(
        CHAR_SP_AND_RESET,
        new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(sharedHash, 1, 0))));
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE character_skill SET slot_order = 1 WHERE character_id = ? AND skill_id = 'Skill_Shared'")) {
      ps.setInt(1, CHAR_SP_AND_RESET);
      ps.executeUpdate();
    }

    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database liveDb = new Database(dbPath.toString());
        GameContext ctx = ctor.newInstance(config, liveDb)) {
      Session liveSession = new Session("live-tab-sync", channel, Stage.GAME);
      liveSession.account("ProdUser");
      liveSession.accountId(ACCOUNT_ID);
      liveSession.characterId(CHAR_SP_AND_RESET);
      liveSession.playerSerial(8801);
      liveSession.villageEntry(true);
      ctx.sessions().add(liveSession);
      ctx.sessions().claimAccountOwnership(liveSession);

      byte[] envelope = SkillTabSwitchRegression.wrapNativeEnvelopePublic(OP_CHANGE_SKILL_TAB, u16(1), 5);
      boolean handled =
          P12WaveRouter.tryHandle(ctx, liveSession, new Packet(OP_CHANGE_SKILL_TAB, envelope));
      check(handled, "live 0xE5F2 via P12WaveRouter.tryHandle must be handled");

      List<Packet> outbound = drainOutboundFrames(channel);
      long count6821 = outbound.stream().filter(p -> p.opcode() == 6821).count();
      long count6267 = outbound.stream().filter(p -> p.opcode() == 6267).count();
      long count9317 = outbound.stream().filter(p -> p.opcode() == 9317).count();
      check(
          count6821 >= 1,
          "live 0xE5F2 must emit 6821 skill level refresh frames, got " + count6821);
      check(
          count6267 >= 1,
          "live 0xE5F2 must emit 6267 quick slot refresh frames, got " + count6267);
      check(
          count9317 == 1,
          "live 0xE5F2 must emit 9317 SP sync frame, got " + count9317);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void verifyPromotionClearsAllSnapshotsAndResetsTabIndex(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.grantEntitlement(CHAR_PROMOTION, "extend_skill_tab", 1, 0L);
    SkillLearningDao learner = new SkillLearningDao(db);
    int sharedHash = SkillInstanceDao.hash("Skill_Shared");
    learner.learn(
        CHAR_PROMOTION,
        new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(sharedHash, 2, 0))));
    Session session = townSession(CHAR_PROMOTION, ACCOUNT_ID, "ProdUser");
    dispatchOffline(db, session, u16(1));
    dao.flush();
    check(
        readTabState(db, CHAR_PROMOTION).selectedTabIndex() == 1,
        "char 304 must be on tab 1 before promotion");
    check(
        queryInt(db, "SELECT COUNT(*) FROM p12_character_skill_tab_meta WHERE character_id = " + CHAR_PROMOTION) > 0,
        "char 304 must have meta snapshot before promotion");
    check(
        queryInt(db, "SELECT COUNT(*) FROM p12_character_skill_tab_spending_snapshot WHERE character_id = " + CHAR_PROMOTION) > 0,
        "char 304 must have spending snapshot before promotion");

    // 调用 CharacterPromotionDao.commitPromotionState 执行真实转职清理
    Method commitPromotion =
        CharacterPromotionDao.class.getDeclaredMethod(
            "commitPromotionState",
            Connection.class,
            long.class,
            QuestRulesDao.Rule.class,
            String.class,
            String.class,
            int.class,
            int.class,
            int.class);
    commitPromotion.setAccessible(true);
    QuestRulesDao.Rule promoRule =
        new QuestRulesDao.Rule(
            "Q_PROMO_WARRIOR",
            "PROMOTION",
            15,
            QuestRulesDao.parse("<Quest><Id>Q_PROMO_WARRIOR</Id></Quest>"));
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      commitPromotion.invoke(
          null, conn, (long) CHAR_PROMOTION, promoRule, "WARRIOR_PRO", "WARRIOR", 1, 2, 120);
      conn.commit();
    }

    check(
        queryInt(db, "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id = " + CHAR_PROMOTION) == 0,
        "promotion must clear p12_character_skill_tab_snapshot");
    check(
        queryInt(db, "SELECT COUNT(*) FROM p12_character_skill_tab_meta WHERE character_id = " + CHAR_PROMOTION) == 0,
        "promotion must clear p12_character_skill_tab_meta");
    check(
        queryInt(db, "SELECT COUNT(*) FROM p12_character_skill_tab_spending_snapshot WHERE character_id = " + CHAR_PROMOTION) == 0,
        "promotion must clear p12_character_skill_tab_spending_snapshot");
    check(
        readTabState(db, CHAR_PROMOTION).selectedTabIndex() == 0,
        "promotion must reset p12_progression_state(skill_tab_index) to 0");
  }

  private void seedFullLedgerDatabase(Database db) throws Exception {
    db.applySchema();
    new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      String[] ddls = {
        "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT)",
        "INSERT OR IGNORE INTO ClassInfo VALUES (1, 'WARRIOR', '1', ''), (2, 'WARRIOR_PRO', '2', '')",
        "CREATE TABLE IF NOT EXISTS Skill ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT,"
            + " SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER,"
            + " SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_LimitedLevel INTEGER,"
            + " SkillDetailInfo_SpToLearn INTEGER, IncompatibleSkills TEXT, BeAwakenToLearn TEXT,"
            + " IsAwakeningSkill TEXT, IsDeadlySkill TEXT, IsOvercome TEXT,"
            + " SkillDetailInfo_AwakeningPointToLearn INTEGER, SkillDetailInfo_TierAttackPowerToLearn INTEGER,"
            + " SkillType TEXT, SkillDetailInfo_AutoLearnSkillLevel INTEGER,"
            + " IsCatalapisSkill TEXT DEFAULT 'false', UseEventOptionInPvp TEXT DEFAULT 'false')",
        "INSERT OR IGNORE INTO Skill(row_id, Id, OwnerClassType, UsableClassTypeList,"
            + " SkillDetailInfo_MaxLevel, SkillDetailInfo_MinLevelToLearn, SkillDetailInfo_LearnInterval,"
            + " SkillDetailInfo_LimitedLevel, SkillDetailInfo_SpToLearn, IncompatibleSkills,"
            + " BeAwakenToLearn, IsAwakeningSkill, IsDeadlySkill, IsOvercome,"
            + " SkillDetailInfo_AwakeningPointToLearn, SkillDetailInfo_TierAttackPowerToLearn,"
            + " SkillType, SkillDetailInfo_AutoLearnSkillLevel) VALUES"
            + " (1, 'Skill_Base', 'WARRIOR', '', 10, 1, 1, 0, 10, '', 'false', 'false', 'false', 'false', 0, 0, 'ACTIVE', 0),"
            + " (2, 'Skill_Shared', 'WARRIOR', '', 10, 1, 1, 0, 10, '', 'false', 'false', 'false', 'false', 0, 0, 'ACTIVE', 0)",
        "CREATE TABLE IF NOT EXISTS EventOptionInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT, Id TEXT)",
        "CREATE TABLE IF NOT EXISTS character_protocol_skill (oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, bonus_point INTEGER DEFAULT 0, bonus_cooldown REAL DEFAULT 0, catalapis_consume_count INTEGER, overclock_point INTEGER DEFAULT 0, UNIQUE(character_id, skill_id))",
        "CREATE TABLE IF NOT EXISTS OverrideSkillInfo (_parent_table TEXT, _parent_row_id TEXT, row_id INTEGER, SkillLevelRange TEXT, SpToLearn TEXT)",
        "CREATE TABLE IF NOT EXISTS PrecedingSkill (_parent_table TEXT, _parent_row_id TEXT, row_id INTEGER, SkillId TEXT, Level INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_progression (character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "CREATE TABLE IF NOT EXISTS character_exp_event ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, event_key TEXT NOT NULL,"
            + " amount INTEGER NOT NULL, source TEXT NOT NULL, old_level INTEGER, new_level INTEGER,"
            + " old_exp INTEGER, new_exp INTEGER, old_sp INTEGER, new_sp INTEGER,"
            + " base_amount INTEGER, multiplier INTEGER, UNIQUE(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS character_exp_curve (level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "INSERT OR IGNORE INTO character_exp_curve VALUES (20, 3000), (21, 5000), (22, 7000)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL, note TEXT)",
        "INSERT OR IGNORE INTO gameplay_setting VALUES"
            + " ('progression.max_level', '70', 'test'),"
            + " ('experience.multiplier', '1', 'test'),"
            + " ('inventory.default_expand_level', '0', 'test'),"
            + " ('fatigue.daily_base', '100', 'test'),"
            + " ('fatigue.vip_bonus', '0', 'test'),"
            + " ('fatigue.reset_hour', '6', 'test')",
        "CREATE TABLE IF NOT EXISTS SkillPointInfo (row_id INTEGER PRIMARY KEY, Id TEXT)",
        "INSERT OR IGNORE INTO SkillPointInfo VALUES (1, 'WARRIOR')",
        "CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo (row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)",
        "INSERT OR IGNORE INTO SkillPointPerLevelInfo VALUES (1, 'SkillPointInfo', '1', '(2, 70)', 10)",
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule (skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE IF NOT EXISTS character_skill_growth_event (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)",
        "INSERT OR IGNORE INTO ItemInfo VALUES"
            + " (10, 'Item_ResetSkill', 'CONSUME_TAB', 'RESET_SKILLS'),"
            + " (11, 'Item_ExtendTab', 'CONSUME_TAB', 'EXTEND_SKILL_TAB')",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)",
        "INSERT OR IGNORE INTO inventory_tab_map VALUES (1, 'CONSUME_TAB', 'ROLE')",
        "CREATE TABLE IF NOT EXISTS consumable_item_definition (item_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
        "INSERT OR IGNORE INTO consumable_item_definition VALUES"
            + " ('Item_ResetSkill', '<item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/><CooldownCategory value=\"NONE\"/><LimitLevel value=\"(0,0)\"/><CanUseInVillage value=\"true\"/></UsableInfo></item>'),"
            + " ('Item_ExtendTab', '<item><UsableInfo><UseEffect value=\"EXTEND_SKILL_TAB\"/><CooldownCategory value=\"NONE\"/><LimitLevel value=\"(0,0)\"/><CanUseInVillage value=\"true\"/></UsableInfo></item>')",
        "CREATE TABLE IF NOT EXISTS character_item_use_event (event_id TEXT PRIMARY KEY, character_id INTEGER, item_id TEXT, inventory_id INTEGER, effect TEXT, result_detail TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS character_item_cooldown (character_id INTEGER, category TEXT, expires_ms INTEGER, PRIMARY KEY(character_id, category))",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion (character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo (ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)",
        "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES (0, 48, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot (class_id TEXT, skill_id TEXT, slot INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_class_change (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, quest_id TEXT, old_class TEXT, new_class TEXT, created_at TEXT DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS role_protocol_default (scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (scope, field_path))",
        "CREATE TABLE IF NOT EXISTS character_protocol_value (character_id INTEGER NOT NULL, scope TEXT NOT NULL, field_path TEXT NOT NULL, value_type TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY (character_id, scope, field_path))",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default (status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type (status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL)",
        "INSERT OR IGNORE INTO role_protocol_status_type VALUES ('MaxHp','Float'),('MaxMp','Float')",
        "CREATE TABLE IF NOT EXISTS class_actor_status_default (class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)",
        "CREATE TABLE IF NOT EXISTS vip_scene_step_enum (tier TEXT PRIMARY KEY, wire_value INTEGER)",
        "INSERT OR IGNORE INTO vip_scene_step_enum VALUES ('NONE', 0)",
        "CREATE TABLE IF NOT EXISTS character_title_slot (character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS fatigue_rule (id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 100)",
        "INSERT OR IGNORE INTO fatigue_rule VALUES (1, 100)",
        "CREATE TABLE IF NOT EXISTS character_fatigue (character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '', base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0, updated_at TEXT)",
        "CREATE TABLE IF NOT EXISTS guild_rule (key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)",
        "INSERT OR IGNORE INTO guild_rule VALUES ('novice_leave_level','15','test'),('novice_join_level','1','test')",
        "CREATE TABLE IF NOT EXISTS game_guild (id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id INTEGER, name TEXT, master_character_id INTEGER, level INTEGER DEFAULT 1, hidden INTEGER DEFAULT 0, novice INTEGER DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS guild_member (character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, grade TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_novice_guild (character_id INTEGER PRIMARY KEY, state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')), updated_at INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS stage_combat_power_setting (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "INSERT INTO account(id, login) VALUES (" + ACCOUNT_ID + ", 'ProdUser')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, delete_at) VALUES"
            + " (" + CHAR_UNLOCK_ENTITLEMENT + ", " + ACCOUNT_ID + ", 0, 'EntHero', 1, 10, 0, NULL),"
            + " (" + CHAR_UNLOCK_CONSUMABLE + ", " + ACCOUNT_ID + ", 1, 'ConsHero', 1, 10, 0, NULL),"
            + " (" + CHAR_SP_AND_RESET + ", " + ACCOUNT_ID + ", 2, 'SpHero', 1, 20, 0, NULL),"
            + " (" + CHAR_PROMOTION + ", " + ACCOUNT_ID + ", 3, 'PromoHero', 1, 15, 0, NULL)",
        "INSERT INTO character_progression(character_id, skill_points, updated_at) VALUES"
            + " (" + CHAR_UNLOCK_ENTITLEMENT + ", 100, ''),"
            + " (" + CHAR_UNLOCK_CONSUMABLE + ", 100, ''),"
            + " (" + CHAR_SP_AND_RESET + ", 100, ''),"
            + " (" + CHAR_PROMOTION + ", 100, '')",
        "INSERT INTO character_fatigue(character_id, base_spent, membership_spent) VALUES (" + CHAR_SP_AND_RESET + ", 0, 0)",
        "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) VALUES"
            + " (" + CHAR_SP_AND_RESET + ", 'Skill_Base', 1, 'initial', 2),"
            + " (" + CHAR_PROMOTION + ", 'Skill_Base', 1, 'initial', 2)",
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
            + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
            + " equipped INTEGER NOT NULL DEFAULT 0, option_choice INTEGER NOT NULL DEFAULT 0,"
            + " expire_time TEXT DEFAULT '')",
        "INSERT INTO character_inventory(id, character_id, tab, slot_index, item_row_id, item_id, stack_count, equipped) VALUES"
            + " (601, " + CHAR_UNLOCK_CONSUMABLE + ", 1, 0, 11, 'Item_ExtendTab', 1, 0),"
            + " (602, " + CHAR_UNLOCK_CONSUMABLE + ", 1, 1, 11, 'Item_ExtendTab', 1, 0),"
            + " (603, " + CHAR_SP_AND_RESET + ", 1, 0, 10, 'Item_ResetSkill', 3, 0)"
      };
      for (String ddl : ddls) {
        st.execute(ddl);
      }
    }
    SkillActionsMigration.apply(db);
  }

  @SuppressWarnings("unchecked")
  private List<Long> readProjectedGameSps(Path dbPath, int characterId, int level) throws Exception {
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    try (Database projDb = new Database(dbPath.toString());
        GameContext ctx = ctor.newInstance(config, projDb)) {
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      var savesField = RoleBusinessFrames.class.getDeclaredField("saves");
      savesField.setAccessible(true);
      Object saves = savesField.get(frames);
      Method dynamicValues =
          saves.getClass().getDeclaredMethod(
              "dynamicValues",
              Connection.class,
              CharacterDao.Character.class,
              String.class,
              Map.class,
              Map.class,
              VipEffectsDao.Active.class);
      dynamicValues.setAccessible(true);
      CharacterDao.Character ch =
          new CharacterDao.Character(
              characterId, ACCOUNT_ID, 2, "SpHero", 1, level, 0L, 0L, 0L, new int[0], new int[0]);
      Map<String, Object> metadata =
          Map.of(
              "revive_stone", 0L,
              "revive_stone_daily", 0L,
              "revive_stone_pccafe", 0L,
              "daily_time", "",
              "updated_at", "");
      Map<String, Object> dynamic;
      try (Connection conn = projDb.open()) {
        dynamic =
            (Map<String, Object>)
                dynamicValues.invoke(
                    saves,
                    conn,
                    ch,
                    "WARRIOR",
                    Map.of("MaxHp", 1000.0, "MaxMp", 500.0),
                    metadata,
                    new VipEffectsDao.Active(0, "NONE", false, Map.of()));
      }
      List<Map<String, Object>> sps = (List<Map<String, Object>>) dynamic.get("GameSps");
      List<Long> values = new ArrayList<>();
      for (Map<String, Object> entry : sps) {
        values.add(((Number) entry.get("Value")).longValue());
      }
      return values;
    }
  }

  private Object invokeApplyIfReset(
      Database db, Session session, ConsumableUseCodec.Request req) throws Exception {
    Class<?> syncClass = Class.forName("org.jfzr.feature.SkillResetSync");
    Method method =
        syncClass.getDeclaredMethod(
            "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    method.setAccessible(true);
    try (Connection conn = db.open()) {
      return method.invoke(null, conn, session, req);
    }
  }

  private Object invokeAccessor(Object target, String name) throws Exception {
    Method m = target.getClass().getDeclaredMethod(name);
    m.setAccessible(true);
    return m.invoke(target);
  }

  private List<Packet> drainOutboundFrames(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int total = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            if (total < FrameCodec.HEADER_LEN || pos + total > raw.length) {
              break;
            }
            int opcode = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[total - FrameCodec.HEADER_LEN];
            System.arraycopy(raw, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            packets.add(new Packet(opcode, body));
            pos += total;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private void dispatchOffline(Database db, Session session, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(db, session, new Packet(OP_CHANGE_SKILL_TAB, body), emitted::add);
    check(handled, "0xE5F2 offline dispatch must be handled");
  }

  private SkillTabState readTabState(Database db, int characterId) throws Exception {
    try (Connection conn = db.open()) {
      return P12ProgressionMiscService.loadSkillTabState(conn, characterId);
    }
  }

  private int readProgressionSp(Database db, int characterId) throws Exception {
    return queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id = " + characterId);
  }

  private int querySkillLevel(Database db, int characterId, String skillId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT level FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static Session townSession(int characterId, long accountId, String login) {
    Session s = new Session("sp-tab-" + characterId, null, Stage.GAME);
    s.characterId(characterId);
    s.accountId(accountId);
    s.account(login);
    s.villageEntry(true);
    return s;
  }

  private static byte[] u16(int value) {
    return new PacketWriter().u16(value).toByteArray();
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("SkillTabSpLedgerScenarios failed: " + message);
    }
    checks.incrementAndGet();
  }
}
