/* 【模块职责】验证双技能页洗点清快照、跨页消费账本核对、外部篡改拦截、非0页签推包及转职全页快捷栏清理。
 * 【上游入口与下游输出】创建隔离 SQLite 与 GameContext，调用真实 SkillActions、P12WaveRouter、SkillResetSync 与 CharacterPromotionDao。
 * 【线程模型与不变量】单线程临时库隔离执行，退出前关闭批写引擎并清理临时目录；SP 与技能等级严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整洗点、技能页快照或转职快捷栏清理逻辑后重新编译并运行本类 main。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SkillResetDualTabRegression {
  private static final int CHAR_A = 301;
  private static final int CHAR_B = 302;
  private static final int CHAR_TAMPER = 303;
  private static final int RESET_TAB = 1;
  private static final int RESET_SLOT = 3;
  private static int assertions;

  private SkillResetDualTabRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("skill-reset-dual-tab-reg-");
    Path dbPath = tmp.resolve("dual-tab-reset.db");
    try (GameContext ctx = openContext(dbPath)) {
      try {
        verifyInitialSkillUpgradeNoResurrection(ctx);
        verifyCrossTabLearnAndResetPublishesRealTab(ctx);
        verifyExternalTamperStillRejected(ctx);
        verifyPromotionClearsConflictingItemQuickSlotsAcrossAllTabs(ctx.database());
        System.out.println("PASS SkillResetDualTabRegression assertions=" + assertions);
      } finally {
        P12WaveRouter.shutdownBatchEngine(ctx.database());
      }
    } finally {
      deleteRecursive(tmp);
    }
  }

  /** 路径 1：初始技能升级至 3 级 -> 切 Tab 1 -> 切回 Tab 0 洗点 -> 再切 Tab 1 验证不复活且快照已清空。 */
  private static void verifyInitialSkillUpgradeNoResurrection(GameContext ctx) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, CHAR_A, 31001, "owner_acc");
      SkillActions actions = new SkillActions(ctx);
      unlockDualTab(ctx.database(), CHAR_A);

      // Tab 0 初始技能 BaseSlash(source='initial', level=1) 升级到 3 级（2 + 2 = 4 SP）
      learnSkill(actions, session, channel, "BaseSlash");
      learnSkill(actions, session, channel, "BaseSlash");
      check(skillLevel(ctx.database(), CHAR_A, "BaseSlash") == 3, "BaseSlash upgraded to 3 on tab 0");
      check(skillPoints(ctx.database(), CHAR_A) == 16, "SP deducted 20 -> 16 on tab 0");

      // 切至 Tab 1（保留升级后的初始技能快照），再切回 Tab 0
      switchSkillTab(ctx.database(), CHAR_A, 1);
      check(skillLevel(ctx.database(), CHAR_A, "BaseSlash") == 3, "Tab 1 initialized with BaseSlash=3");
      switchSkillTab(ctx.database(), CHAR_A, 0);
      check(snapshotCount(ctx.database(), CHAR_A) > 0, "snapshots populated before reset");

      // 在 Tab 0 执行洗点
      check(SkillResetSync.handle(ctx, session, useItemPacket(RESET_TAB, RESET_SLOT)),
          "Tab 0 skill reset handled");
      List<Packet> frames = drainFrames(channel);
      check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("OK"), "Tab 0 reset returned OK");
      check(skillLevel(ctx.database(), CHAR_A, "BaseSlash") == 1, "Tab 0 BaseSlash reset to 1");
      check(skillPoints(ctx.database(), CHAR_A) == 20, "Tab 0 reset refunded SP back to 20");
      check(snapshotCount(ctx.database(), CHAR_A) == 0,
          "p12_character_skill_tab_snapshot must be cleared by reset");

      // 再切回 Tab 1：不得复活 3 级技能，必须保持初始 1 级
      switchSkillTab(ctx.database(), CHAR_A, 1);
      check(skillLevel(ctx.database(), CHAR_A, "BaseSlash") == 1,
          "switching to Tab 1 after reset must keep BaseSlash at level 1 (no resurrection)");
      check(skillPoints(ctx.database(), CHAR_A) == 20, "SP conserved at 20 after tab switch");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 路径 2 & 4a：Tab 0 与 Tab 1 各学技后在 Tab 1 洗点成功退还全部 SP，且 6821 / 0xFE35 携带真实 skillTabIndex=1。 */
  private static void verifyCrossTabLearnAndResetPublishesRealTab(GameContext ctx) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, CHAR_B, 31002, "owner_acc");
      SkillActions actions = new SkillActions(ctx);
      unlockDualTab(ctx.database(), CHAR_B);

      // Tab 0 学习 SkillTabA（消耗 3 SP）
      learnSkill(actions, session, channel, "SkillTabA");
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabA") == 1, "SkillTabA learned on Tab 0");
      check(skillPoints(ctx.database(), CHAR_B) == 17, "SP 20 -> 17 after SkillTabA");

      // 切至 Tab 1 学习 SkillTabB（消耗 4 SP）
      switchSkillTab(ctx.database(), CHAR_B, 1);
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabA") == 0, "SkillTabA absent on Tab 1");
      learnSkill(actions, session, channel, "SkillTabB");
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabB") == 1, "SkillTabB learned on Tab 1");
      check(skillPoints(ctx.database(), CHAR_B) == 13, "SP 17 -> 13 after SkillTabB");

      // 在 Tab 1 执行洗点：不应因跨页账本抛出 Skill changed outside paid history
      check(SkillResetSync.handle(ctx, session, useItemPacket(RESET_TAB, RESET_SLOT)),
          "Tab 1 cross-tab skill reset handled");
      List<Packet> frames = drainFrames(channel);
      check(firstU32(frames, 0x3725) == ConsumableUseCodec.result("OK"),
          "Tab 1 cross-tab reset must succeed with OK");
      check(skillPoints(ctx.database(), CHAR_B) == 20,
          "cross-tab reset must refund all unreset SP (13 + 3 + 4 = 20)");
      check(snapshotCount(ctx.database(), CHAR_B) == 0,
          "cross-tab reset must clear all skill tab snapshots");
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabB") == 0, "SkillTabB removed on Tab 1");

      // 校验 6821 与 0xFE35 推包携带真实 skillTabIndex=1
      List<Packet> skillPackets = frames.stream().filter(p -> p.opcode() == 6821).toList();
      check(skillPackets.size() >= 2, "expected 6821 packets for both cross-tab skills");
      for (Packet pkt : skillPackets) {
        Map<String, Object> decoded = ActorInventoryNativeCodec.decode(6821, pkt.body()).values();
        check(Long.valueOf(1L).equals(decoded.get("SkillTabIndex")),
            "6821 SkillTabIndex must be 1 on Tab 1 reset, got " + decoded.get("SkillTabIndex"));
      }
      Packet fe35 = frames.stream().filter(p -> p.opcode() == 0xFE35).findFirst().orElseThrow();
      ByteBuffer buf = ByteBuffer.wrap(fe35.body()).order(ByteOrder.LITTLE_ENDIAN);
      int fe35Result = buf.getInt();
      int fe35Tab = buf.getInt();
      int fe35Serial = buf.getInt();
      check(fe35Result == 0, "0xFE35 result must be 0");
      check(fe35Tab == 1, "0xFE35 skillTabIndex must be 1, got " + fe35Tab);
      check(fe35Serial == 31002, "0xFE35 actorSerial must match session serial");

      // 切回 Tab 0 验证 SkillTabA 也不再复活
      switchSkillTab(ctx.database(), CHAR_B, 0);
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabA") == 0,
          "SkillTabA must remain 0 after switching back to Tab 0");
      check(skillLevel(ctx.database(), CHAR_B, "SkillTabB") == 0,
          "SkillTabB must remain 0 after switching back to Tab 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 路径 3：外部直接改写 character_skill.level 后洗点仍抛出 Skill changed outside paid history 阻断。 */
  private static void verifyExternalTamperStillRejected(GameContext ctx) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = createSession(ctx, channel, CHAR_TAMPER, 31003, "owner_acc");
      SkillActions actions = new SkillActions(ctx);
      unlockDualTab(ctx.database(), CHAR_TAMPER);

      learnSkill(actions, session, channel, "BaseSlash");
      check(skillLevel(ctx.database(), CHAR_TAMPER, "BaseSlash") == 2, "BaseSlash upgraded to 2");
      // 外部直接改写 character_skill.level（单页篡改）
      execSql(ctx.database(),
          "UPDATE character_skill SET level=5 WHERE character_id=" + CHAR_TAMPER
              + " AND skill_id='BaseSlash'");
      assertResetRejectedOutsideHistory(ctx.database(), session, "single-tab upward tamper");

      // 即使存在合法快照，活跃页向上篡改也必须拒绝
      execSql(ctx.database(),
          "UPDATE character_skill SET level=2 WHERE character_id=" + CHAR_TAMPER
              + " AND skill_id='BaseSlash'");
      switchSkillTab(ctx.database(), CHAR_TAMPER, 1);
      execSql(ctx.database(),
          "UPDATE character_skill SET level=6 WHERE character_id=" + CHAR_TAMPER
              + " AND skill_id='BaseSlash'");
      assertResetRejectedOutsideHistory(ctx.database(), session, "dual-tab active upward tamper");
      check(skillPoints(ctx.database(), CHAR_TAMPER) == 18, "SP unchanged after tampered resets");
      check(scalar(ctx.database(),
          "SELECT stack_count FROM character_inventory WHERE character_id=" + CHAR_TAMPER) == 2,
          "reset stone unchanged after tampered resets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 路径 4b：转职清理所有 skill_tab 上与新职业默认快捷栏冲突的道具快捷栏。 */
  private static void verifyPromotionClearsConflictingItemQuickSlotsAcrossAllTabs(Database db)
      throws Exception {
    execSql(db, "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
        + "character_id INTEGER, skill_tab INTEGER, slot INTEGER, item_id TEXT, "
        + "PRIMARY KEY(character_id, skill_tab, slot))");
    execSql(db, "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
        + "class_id TEXT, slot INTEGER, skill_id TEXT, PRIMARY KEY(class_id, slot))");
    execSql(db, "INSERT OR REPLACE INTO promotion_default_quick_slot VALUES('WARRIOR_ADV', 2, 'AdvSkill')");
    execSql(db, "INSERT OR REPLACE INTO character_item_quick_slot VALUES"
        + "(301, 0, 2, 'PotionA'),"
        + "(301, 1, 2, 'PotionB'),"
        + "(301, 1, 5, 'PotionKeep'),"
        + "(302, 1, 2, 'OtherCharPotion')");

    Method clearMethod =
        CharacterPromotionDao.class.getDeclaredMethod(
            "clearConflictingItemQuickSlots", Connection.class, long.class, String.class);
    clearMethod.setAccessible(true);
    try (Connection conn = db.open()) {
      clearMethod.invoke(null, conn, 301L, "WARRIOR_ADV");
    }
    check(scalar(db,
        "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=301 AND slot=2") == 0,
        "conflicting item quick slots must be cleared on BOTH skill_tab=0 and skill_tab=1");
    check(scalar(db,
        "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=301 AND skill_tab=1 AND slot=5") == 1,
        "non-conflicting item quick slot on skill_tab=1 must be preserved");
    check(scalar(db,
        "SELECT COUNT(*) FROM character_item_quick_slot WHERE character_id=302 AND skill_tab=1 AND slot=2") == 1,
        "other character item quick slot must be untouched");
  }

  private static void assertResetRejectedOutsideHistory(
      Database db, Session session, String label) throws Exception {
    boolean caught = false;
    try (Connection conn = db.open()) {
      SkillResetSync.applyIfReset(conn, session, new ConsumableUseCodec.Request(RESET_TAB, RESET_SLOT));
    } catch (IllegalArgumentException expected) {
      caught = "Skill changed outside paid history".equals(expected.getMessage());
    }
    check(caught, label + ": expected IllegalArgumentException('Skill changed outside paid history')");
  }

  private static void unlockDualTab(Database db, int characterId) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          P12ProgressionMiscService.grantExtendSkillTab(conn, characterId, System.currentTimeMillis());
          return null;
        });
  }

  private static void switchSkillTab(Database db, int characterId, int targetTab) throws Exception {
    Session offline = new Session("offline-" + characterId, null, null);
    offline.characterId(characterId);
    offline.accountId(1L);
    offline.account("owner_acc");
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    byte[] payload = new PacketWriter().u16(targetTab).toByteArray();
    boolean handled =
        P12WaveRouter.dispatch(
            db, offline, new Packet(P12ProgressionMiscService.OP_CHANGE_SKILL_TAB, payload), p -> {});
    dao.flush();
    check(handled, "switchSkillTab(" + targetTab + ") must be handled");
  }

  private static void learnSkill(
      SkillActions actions, Session session, EmbeddedChannel channel, String skillId) {
    int hash = SkillInstanceDao.hash(skillId);
    byte[] body = new PacketWriter().u32(Integer.toUnsignedLong(hash)).bytes(new byte[3]).toByteArray();
    check(actions.onPacket(session, new Packet(SkillActionCodec.LEARN, body)),
        "learnSkill(" + skillId + ") handled");
    List<Packet> frames = drainFrames(channel);
    check(firstU32(frames, SkillActionCodec.LEARN_RESULT) == 0,
        "learnSkill(" + skillId + ") returned OK");
  }

  private static GameContext openContext(Path dbPath) throws Exception {
    Path cfgPath = dbPath.resolveSibling("dual-tab.properties");
    Properties props = new Properties();
    props.setProperty("db.path", dbPath.toString());
    try (var out = Files.newOutputStream(cfgPath)) {
      props.store(out, "skill reset dual tab regression");
    }
    String previous = System.getProperty("jfzr.config");
    ServerConfig config;
    try {
      System.setProperty("jfzr.config", cfgPath.toString());
      config = ServerConfig.load();
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.config");
      } else {
        System.setProperty("jfzr.config", previous);
      }
    }
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    seedSchemaAndData(db);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedSchemaAndData(Database db) throws Exception {
    for (String sql :
        List.of(
            "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,"
                + "skill_points INTEGER DEFAULT 0, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)",
            "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)",
            "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER)",
            "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT,"
                + "UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn INTEGER,"
                + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER,"
                + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER,"
                + "SkillDetailInfo_LimitedLevel INTEGER, IsCatalapisSkill TEXT,"
                + "IncompatibleSkills TEXT, BeAwakenToLearn TEXT, IsAwakeningSkill TEXT,"
                + "IsDeadlySkill TEXT, IsOvercome TEXT, SkillDetailInfo_AwakeningPointToLearn INTEGER,"
                + "SkillDetailInfo_TierAttackPowerToLearn INTEGER, UseEventOptionInPvp TEXT)",
            "CREATE TABLE IF NOT EXISTS PrecedingSkill(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
                + "_parent_row_id TEXT, SkillId TEXT, Level INTEGER)",
            "CREATE TABLE IF NOT EXISTS OverrideSkillInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
                + "_parent_row_id TEXT, SkillLevelRange TEXT, SpToLearn INTEGER)",
            "CREATE TABLE IF NOT EXISTS EventOptionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
                + "_parent_row_id TEXT, Id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT)",
            "CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER, skill_id TEXT, event_id TEXT, UNIQUE(character_id, skill_id, event_id))",
            "CREATE TABLE IF NOT EXISTS character_skill_growth_event(character_id INTEGER, skill_id TEXT,"
                + "old_level INTEGER, new_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER, sp_cost INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_skill_reset_mark(character_id INTEGER PRIMARY KEY, last_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER, skill_id TEXT, bonus_point INTEGER DEFAULT 0,"
                + "bonus_cooldown REAL DEFAULT 0, catalapis_consume_count INTEGER DEFAULT 0,"
                + "overclock_point INTEGER DEFAULT 0, UNIQUE(character_id, skill_id))",
            "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,"
                + "revision INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER NOT NULL,"
                + "category TEXT NOT NULL, collection_id TEXT NOT NULL,"
                + "PRIMARY KEY(account_id, category, collection_id))",
            "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,"
                + "character_id INTEGER, title_id TEXT, expire_time TEXT)",
            "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,"
                + "definition_xml TEXT)",
            "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
                + "slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))",
            "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT,"
                + "StatusType TEXT, Range TEXT)",
            "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY,"
                + "attack_power REAL DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,"
                + "kind TEXT DEFAULT '', status_key TEXT DEFAULT '',"
                + "value REAL DEFAULT 0, source TEXT DEFAULT '')",
            "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER, channel INTEGER, color INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT,"
                + "equip_id INTEGER, instance_id INTEGER)",
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,"
                + "status_key TEXT, value INTEGER)",
            "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire TEXT,"
                + "vip_point INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL,"
                + "vip_step TEXT, step_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT,"
                + "sub INTEGER)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL)",
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
                + "level INT PRIMARY KEY, required_rating REAL)",
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
                + "item_row_id INTEGER DEFAULT 0, item_id TEXT, stack_count INTEGER,"
                + "option_choice TEXT DEFAULT '', expire_time TEXT DEFAULT '0',"
                + "tab INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0,"
                + "item_serial INTEGER DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
                + "grade INTEGER DEFAULT 0, durability INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0)",
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER, Id TEXT, InventoryTab TEXT,"
                + "UsableInfo_UseEffect TEXT, EquipInfo_MaxDurability INTEGER DEFAULT 0,"
                + "ItemLevel INTEGER DEFAULT 0, EquipInfo_EquipPart TEXT DEFAULT '',"
                + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '',"
                + "EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_BaseStatusId TEXT DEFAULT '')",
            "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)",
            "CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT, definition_xml TEXT)",
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER, paid_expand_level INTEGER)",
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER,"
                + "SlotSize INTEGER, CashInventoryNumber INTEGER)",
            "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT, source TEXT)",
            "INSERT OR IGNORE INTO gameplay_setting VALUES('promotion.skill_tab_index','0','test')",
            "INSERT INTO account(id, login) VALUES(1, 'owner_acc')",
            "INSERT INTO ClassInfo(row_id, Id, ClassType) VALUES(1, 'Warrior', 3)",
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES"
                + "(301, 1, 0, 'DualA', 3, 20, 0),"
                + "(302, 1, 1, 'DualB', 3, 20, 0),"
                + "(303, 1, 2, 'DualTamper', 3, 20, 0)",
            "INSERT INTO character_progression(character_id, skill_points) VALUES(301, 20), (302, 20), (303, 20)",
            "INSERT INTO Skill VALUES"
                + "(1,'BaseSlash','Warrior','','ACTIVE',2,1,1,10,0,0,'false','','false','false','false','false',0,0,'true'),"
                + "(2,'SkillTabA','Warrior','','ACTIVE',3,1,1,10,0,0,'false','','false','false','false','false',0,0,'true'),"
                + "(3,'SkillTabB','Warrior','','ACTIVE',4,1,1,10,0,0,'false','','false','false','false','false',0,0,'true')",
            "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) VALUES"
                + "(301, 'BaseSlash', 1, 'initial', 1),"
                + "(302, 'BaseSlash', 1, 'initial', 1),"
                + "(303, 'BaseSlash', 1, 'initial', 1)",
            "INSERT INTO inventory_tab_map VALUES(1, 'OWNED_CONSUMABLES', 'ROLE')",
            "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 16, 0)",
            "INSERT INTO ItemInfo(row_id, Id, InventoryTab, UsableInfo_UseEffect) "
                + "VALUES(101, 'own-reset', 'OWNED_CONSUMABLES', 'RESET_SKILLS')",
            "INSERT INTO consumable_item_definition VALUES('own-reset',"
                + "'<item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/></UsableInfo></item>')",
            "INSERT INTO character_inventory(id, character_id, item_row_id, item_id, stack_count,"
                + "option_choice, expire_time, tab, slot_index, equipped) VALUES"
                + "(601, 301, 101, 'own-reset', 2, '', '1900-01-01 00:00:00', 1, 3, 0),"
                + "(602, 302, 101, 'own-reset', 2, '', '1900-01-01 00:00:00', 1, 3, 0),"
                + "(603, 303, 101, 'own-reset', 2, '', '1900-01-01 00:00:00', 1, 3, 0)")) {
      execSql(db, sql);
    }
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, int characterId, int serial, String account) {
    Session session = new Session("dual-reset-" + characterId, channel, Stage.GAME);
    session.account(account);
    session.accountId(1L);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.villageEntry(true);
    session.combatPlayerHp(500.0);
    ctx.sessions().add(session);
    return session;
  }

  private static Packet useItemPacket(int tab, int slot) {
    return new Packet(0xBBC1, new PacketWriter().u32(tab).u16(slot).toByteArray());
  }

  private static List<Packet> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    for (Object out = channel.readOutbound(); out != null; out = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) out;
      try {
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        int opcode = (frame[4] & 255) | ((frame[5] & 255) << 8);
        packets.add(new Packet(opcode, Arrays.copyOfRange(frame, 6, frame.length)));
      } finally {
        buf.release();
      }
    }
    return packets;
  }

  private static int firstU32(List<Packet> packets, int opcode) {
    Packet found =
        packets.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
    return ByteBuffer.wrap(found.body(), 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static int skillLevel(Database db, int characterId, String skillId) throws Exception {
    return (int)
        scalarOrZero(
            db,
            "SELECT level FROM character_skill WHERE character_id="
                + characterId
                + " AND skill_id='"
                + skillId
                + "'");
  }

  private static int skillPoints(Database db, int characterId) throws Exception {
    return (int)
        scalar(db, "SELECT skill_points FROM character_progression WHERE character_id=" + characterId);
  }

  private static int snapshotCount(Database db, int characterId) throws Exception {
    return (int)
        scalar(
            db,
            "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id=" + characterId);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "scalar row exists: " + sql);
      return rs.getLong(1);
    }
  }

  private static long scalarOrZero(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("SkillResetDualTabRegression failed: " + message);
    }
    assertions++;
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
