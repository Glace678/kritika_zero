// 【模块职责】验证转职任务按目标职业校验自选奖励、系统邮件 ItemsToGiveMail 真实入箱与 BuffsToGive 持久化同步。
// 【上游入口与下游输出】隔离临时 SQLite 库调用 QuestRuntimeDao、MailService、QuestAuxiliaryDao 与 QuestAuxiliarySync。
// 【线程模型与不变量】单线程串行验证；非法选择、未知职业或未知 Buff 必须完整回滚，重复提交不得二次发信。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建服务端后编译并运行本类，覆盖单交/批交、领邮、重登同步与回滚路径。
package org.jfzr.data.dao;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PromotionRewardDeliveryRegression {
  private static final long CHAR_SINGLE = 201L;
  private static final long CHAR_BATCH = 202L;
  private static final long CHAR_MAIL_BUFF = 203L;
  private static final long CHAR_BAD_TARGET = 204L;
  private static final long CHAR_BAD_BUFF = 205L;

  private PromotionRewardDeliveryRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("promotion-reward-delivery-");
    Path file = dir.resolve("fixture.db");
    try (var db = new Database(file.toString())) {
      seedDatabase(db);
      var runtime = new QuestRuntimeDao(db);
      verifySinglePromotionSelectionAndThirdClassRollback(db, runtime);
      verifyBatchPromotionAutoSelection(db, runtime);
      verifyMailAndBuffDeliveryAndIdempotency(db, runtime);
      verifyUnknownTargetClassRollback(db, runtime);
      verifyUnknownBuffRollback(db, runtime);
      verifySyncOnlineDedupReloginAndExpiry(db);
      System.out.println("PASS PromotionRewardDeliveryRegression");
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(dir.resolve("fixture.db" + suffix));
      }
      Files.deleteIfExists(dir);
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      seedTables(sql);
      seedCatalog(sql);
      seedCharactersAndQuests(sql);
    }
  }

  private static void seedTables(Statement sql) throws Exception {
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
        + "ActionListId TEXT, IsCreateableClass TEXT, EquipCategories TEXT, DefaultSkills TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_EquipCategory TEXT, BindType TEXT)");
    sql.execute("CREATE TABLE BuffList(row_id INTEGER PRIMARY KEY, Id TEXT, MaxDuration REAL)");
    sql.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, "
        + "scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
        + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, "
        + "category TEXT, level INTEGER, definition_xml TEXT, source TEXT DEFAULT 'test')");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_reward_by_level(level INTEGER PRIMARY KEY, "
        + "exp INTEGER, gold INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER, "
        + "quest_id TEXT, event TEXT, cycle TEXT, selected_item TEXT DEFAULT '', "
        + "PRIMARY KEY(character_id, quest_id, event, cycle))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER, "
        + "quest_id TEXT, kind TEXT, target TEXT, required_count INTEGER, remaining_count INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, "
        + "required_exp INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, "
        + "skill_points INTEGER, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, "
        + "amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, "
        + "new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier INTEGER, "
        + "PRIMARY KEY(character_id, event_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
        + "CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    sql.execute("CREATE TABLE Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
        + "SkillType TEXT, SkillDetailInfo_SpToLearn TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, "
        + "SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, "
        + "SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_skill(character_id INTEGER NOT NULL,"
        + "skill_id TEXT NOT NULL,level INTEGER NOT NULL DEFAULT 1,source TEXT DEFAULT '',"
        + "slot_order INTEGER,created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
        + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,skill_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_class_change(character_id INTEGER NOT NULL,"
        + "quest_id TEXT NOT NULL,old_class TEXT NOT NULL,new_class TEXT NOT NULL,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,quest_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_promotion_skill_backup("
        + "character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,skill_id TEXT NOT NULL,"
        + "level INTEGER NOT NULL,source TEXT NOT NULL,slot_order INTEGER,"
        + "PRIMARY KEY(character_id,quest_id,skill_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_promotion_sp_backup("
        + "character_id INTEGER NOT NULL,quest_id TEXT NOT NULL,before_sp INTEGER NOT NULL,"
        + "after_sp INTEGER NOT NULL,PRIMARY KEY(character_id,quest_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
        + "class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL,"
        + "source TEXT NOT NULL,PRIMARY KEY(class_id,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_item_quick_slot("
        + "character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,"
        + "slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
        + "UNIQUE(character_id,title_id))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
        + "character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL,"
        + "PRIMARY KEY(character_id,status_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
        + "character_id INTEGER NOT NULL,equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,"
        + "PRIMARY KEY(character_id,equip_part))");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INT)");
  }

  private static void seedCatalog(Statement sql) throws Exception {
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo VALUES"
        + "(1,'WARRIOR','1','WARRIOR','true','HEAVYARMOR|LONGSWORD',''),"
        + "(2,'BERSERKER','2','WARRIOR','false','HEAVYARMOR|BERSERKER_GS',''),"
        + "(3,'MAGE','3','MAGE','true','CLOTHARMOR|STAFF','')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'berserker_gs','EQUIP',1,0,'RARE',100.0,'BERSERKER_GS','BIND_ON_PICKUP'),"
        + "(2,'mage_staff','EQUIP',1,0,'RARE',100.0,'STAFF','BIND_ON_PICKUP'),"
        + "(3,'promo_avatar_box','CONSUME',99,0,'RARE',0.0,'','BIND_ON_PICKUP'),"
        + "(4,'promo_celebration_scroll','CONSUME',99,0,'COMMON',0.0,'','')");
    sql.execute("INSERT INTO BuffList VALUES"
        + "(1,'BUFF_PROMO_CELEBRATE',3600.0),"
        + "(2,'BUFF_PROMO_PERM',-1.0)");
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗','')");
    sql.execute("INSERT OR IGNORE INTO quest_reward_by_level VALUES(15,100,500)");
    sql.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('MAIN','主线'),('CLASS','转职')");
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(15,10000),(20,20000)");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting(key,value) VALUES"
        + "('progression.max_level','70'),('quest.batch_main_level_gap','3')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES"
        + "(1,'SkillPointInfo','1','(1, 70)',1),"
        + "(2,'SkillPointInfo','2','(1, 70)',1)");
  }

  private static void seedCharactersAndQuests(Statement sql) throws Exception {
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'promo_tester','x')");
    for (int i = 0; i < 5; i++) {
      long id = 201L + i;
      int level = id == CHAR_BATCH ? 20 : 15;
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
          + "VALUES(" + id + ",1," + i + ",'Hero" + id + "',1," + level + ",0,1000)");
      sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + id + ",5)");
    }

    insertRule(sql, "Q_PROMO_SELECT", "CLASS", 15, """
        <Quest>
          <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
          <CompleteReward>
            <ChangeClass value="BERSERKER"/>
            <SelectableItems>
              <item type="pair"><key value="mage_staff"/><value value="1"/></item>
              <item type="pair"><key value="berserker_gs"/><value value="1"/></item>
            </SelectableItems>
          </CompleteReward>
        </Quest>""");
    insertRule(sql, "Q_PROMO_BATCH", "MAIN", 15, """
        <Quest>
          <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
          <CompleteReward>
            <ChangeClass value="BERSERKER"/>
            <SelectableItems>
              <item type="pair"><key value="mage_staff"/><value value="1"/></item>
              <item type="pair"><key value="berserker_gs"/><value value="1"/></item>
            </SelectableItems>
          </CompleteReward>
        </Quest>""");
    insertRule(sql, "Q_PROMO_MAIL_BUFF", "CLASS", 15, """
        <Quest>
          <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
          <CompleteReward>
            <ChangeClass value="BERSERKER"/>
            <ItemsToGiveMail type="associative_array">
              <item type="pair"><key value="promo_avatar_box"/><value value="1"/></item>
              <item type="pair"><key value="promo_celebration_scroll"/><value value="2"/></item>
            </ItemsToGiveMail>
            <BuffsToGive type="associative_array">
              <item type="pair"><key value="BUFF_PROMO_CELEBRATE"/><value value="1"/></item>
            </BuffsToGive>
          </CompleteReward>
        </Quest>""");
    insertRule(sql, "Q_PROMO_BAD_TARGET", "CLASS", 15, """
        <Quest>
          <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
          <CompleteReward>
            <ChangeClass value="NON_EXISTENT_CLASS"/>
            <SelectableItems>
              <item type="pair"><key value="berserker_gs"/><value value="1"/></item>
            </SelectableItems>
            <ItemsToGiveMail type="associative_array">
              <item type="pair"><key value="promo_avatar_box"/><value value="1"/></item>
            </ItemsToGiveMail>
          </CompleteReward>
        </Quest>""");
    insertRule(sql, "Q_PROMO_BAD_BUFF", "CLASS", 15, """
        <Quest>
          <AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
          <CompleteReward>
            <ChangeClass value="BERSERKER"/>
            <ItemsToGiveMail type="associative_array">
              <item type="pair"><key value="promo_avatar_box"/><value value="1"/></item>
            </ItemsToGiveMail>
            <BuffsToGive type="associative_array">
              <item type="pair"><key value="BUFF_NOT_IN_SDB"/><value value="1"/></item>
            </BuffsToGive>
          </CompleteReward>
        </Quest>""");

    activateQuest(sql, CHAR_SINGLE, "Q_PROMO_SELECT", "CLASS");
    activateQuest(sql, CHAR_BATCH, "Q_PROMO_BATCH", "MAIN");
    activateQuest(sql, CHAR_MAIL_BUFF, "Q_PROMO_MAIL_BUFF", "CLASS");
    activateQuest(sql, CHAR_BAD_TARGET, "Q_PROMO_BAD_TARGET", "CLASS");
    activateQuest(sql, CHAR_BAD_BUFF, "Q_PROMO_BAD_BUFF", "CLASS");
  }

  private static void insertRule(Statement sql, String id, String cat, int level, String xml)
      throws Exception {
    sql.execute("INSERT INTO Quest VALUES(NULL,'" + id + "','" + cat + "','Quest/Quest_CN.xml')");
    sql.execute("INSERT INTO quest_rule_definition(quest_id,category,level,definition_xml) VALUES('"
        + id + "','" + cat + "'," + level + ",'" + xml.replace("'", "''") + "')");
  }

  private static void activateQuest(Statement sql, long charId, String questId, String cat)
      throws Exception {
    sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,quest_type) "
        + "VALUES(" + charId + ",'" + questId + "','COMPLETABLE',1,'" + cat + "')");
  }

  private static void verifySinglePromotionSelectionAndThirdClassRollback(
      Database db, QuestRuntimeDao runtime) throws Exception {
    var rejected = runtime.complete(CHAR_SINGLE, "Q_PROMO_SELECT", "mage_staff", false);
    check(!rejected.ok() && "INVALID_SELECTION".equals(rejected.code()),
        "third-class equip on promotion must fail with INVALID_SELECTION");
    try (var conn = db.open()) {
      check(classId(conn, CHAR_SINGLE) == 1, "rejected promotion must keep old class");
      check(RewardInventory.count(conn, CHAR_SINGLE, "mage_staff") == 0, "mage_staff not granted");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=" + CHAR_SINGLE) == 0,
          "rejected promotion must not archive");
    }

    var ok = runtime.complete(CHAR_SINGLE, "Q_PROMO_SELECT", "berserker_gs", false);
    check(ok.ok() && ok.changed() && ok.promotion() != null,
        "target-class exclusive weapon on promotion must succeed: " + ok.code());
    try (var conn = db.open()) {
      check(classId(conn, CHAR_SINGLE) == 2, "class_id must change to BERSERKER(2)");
      check(RewardInventory.count(conn, CHAR_SINGLE, "berserker_gs") == 1,
          "berserker_gs must be in character_inventory");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE character_id="
          + CHAR_SINGLE + " AND quest_id='Q_PROMO_SELECT' AND reward='berserker_gs'") == 1,
          "promotion quest must archive with berserker_gs");
    }
  }

  private static void verifyBatchPromotionAutoSelection(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var ok = runtime.complete(CHAR_BATCH, "Q_PROMO_BATCH", "", true);
    check(ok.ok() && ok.changed() && ok.promotion() != null,
        "batch promotion must auto-select target-class weapon: " + ok.code());
    try (var conn = db.open()) {
      check(classId(conn, CHAR_BATCH) == 2, "batch promotion must update class_id to 2");
      check(RewardInventory.count(conn, CHAR_BATCH, "berserker_gs") == 1,
          "batch promotion must grant berserker_gs");
      check(RewardInventory.count(conn, CHAR_BATCH, "mage_staff") == 0,
          "batch promotion must not grant mage_staff");
    }
  }

  private static void verifyMailAndBuffDeliveryAndIdempotency(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var ok = runtime.complete(CHAR_MAIL_BUFF, "Q_PROMO_MAIL_BUFF", "", false);
    check(ok.ok() && ok.changed(), "mail+buff promotion must succeed: " + ok.code());

    var mailService = new MailService(db);
    var mails = mailService.listDetailed(CHAR_MAIL_BUFF);
    check(mails.size() == 2, "expected 2 system mails in track2_mail, got " + mails.size());
    for (var detail : mails) {
      check("SYSTEM".equals(detail.mailKind()), "mail_kind must be SYSTEM");
      check("冒险者协会".equals(detail.senderName()), "sender must be default system sender");
      mailService.claim(CHAR_MAIL_BUFF, detail.message().id());
    }
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, CHAR_MAIL_BUFF, "promo_avatar_box") == 1,
          "claimed mail must grant promo_avatar_box");
      check(RewardInventory.count(conn, CHAR_MAIL_BUFF, "promo_celebration_scroll") == 2,
          "claimed mail must grant 2 promo_celebration_scroll");
    }

    var aux = new QuestAuxiliaryDao(db);
    var buffs = aux.activeBuffs(CHAR_MAIL_BUFF);
    check(buffs.size() == 1 && "BUFF_PROMO_CELEBRATE".equals(buffs.getFirst().buffId())
        && buffs.getFirst().expiresAt() > System.currentTimeMillis() / 1000L,
        "validated buff must be persisted with positive expiry");

    // Simulate replay with character_quest_reward_event already recorded: must NOT send duplicate mail.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_quest_history WHERE character_id=" + CHAR_MAIL_BUFF
          + " AND quest_id='Q_PROMO_MAIL_BUFF'");
      activateQuest(st, CHAR_MAIL_BUFF, "Q_PROMO_MAIL_BUFF", "CLASS");
    }
    var replay = runtime.complete(CHAR_MAIL_BUFF, "Q_PROMO_MAIL_BUFF", "", false);
    check(!replay.ok() && "QUEST_CYCLE_COMPLETED".equals(replay.code()),
        "replayed completion must be rejected by reward event idempotency: " + replay.code());
    check(mailService.listDetailed(CHAR_MAIL_BUFF).size() == 2,
        "replayed completion must not send duplicate system mails");
  }

  private static void verifySyncOnlineDedupReloginAndExpiry(Database db) throws Exception {
    // Re-mark one mail unread so 0xC154 MailArrived is exercised on sync.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE track2_mail SET is_read=0 WHERE owner=" + CHAR_MAIL_BUFF);
    }
    var config = ServerConfig.load();
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    var ctx = ctor.newInstance(config, db);
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    var ch3 = new EmbeddedChannel();
    try {
      Session first = new Session("promo-sync-1", ch1, Stage.GAME);
      first.characterId((int) CHAR_MAIL_BUFF);
      first.playerSerial(9001);
      QuestAuxiliarySync.publish(ctx, first);
      List<Integer> firstOpcodes = drainOpcodes(ch1);
      check(firstOpcodes.contains(6758), "online sync must push 0x1A66 buff packet");
      check(firstOpcodes.contains(49492), "online sync must push 0xC154 MailArrived packet");

      QuestAuxiliarySync.publish(ctx, first);
      List<Integer> repeatOpcodes = drainOpcodes(ch1);
      check(!repeatOpcodes.contains(6758) && !repeatOpcodes.contains(49492),
          "same-session repeat publish must deduplicate buff and mail arrival");

      Session relogin = new Session("promo-sync-2", ch2, Stage.GAME);
      relogin.characterId((int) CHAR_MAIL_BUFF);
      relogin.playerSerial(9002);
      QuestAuxiliarySync.publish(ctx, relogin);
      List<Integer> reloginOpcodes = drainOpcodes(ch2);
      check(reloginOpcodes.contains(6758), "relogin sync must re-push unexpired buff");
      check(reloginOpcodes.contains(49492), "relogin sync must re-push unread mail red dot");

      // Expire the buff and mark mail read -> relogin should not push either.
      try (var conn = db.open(); var st = conn.createStatement()) {
        st.execute("UPDATE character_quest_buff SET expires_at=1 WHERE character_id=" + CHAR_MAIL_BUFF);
        st.execute("UPDATE track2_mail SET is_read=1 WHERE owner=" + CHAR_MAIL_BUFF);
      }
      Session afterExpiry = new Session("promo-sync-3", ch3, Stage.GAME);
      afterExpiry.characterId((int) CHAR_MAIL_BUFF);
      afterExpiry.playerSerial(9003);
      QuestAuxiliarySync.publish(ctx, afterExpiry);
      List<Integer> expiredOpcodes = drainOpcodes(ch3);
      check(!expiredOpcodes.contains(6758), "expired buff must not be pushed on relogin");
      check(!expiredOpcodes.contains(49492), "read mail must not trigger MailArrived");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
      ctx.close();
    }
  }

  private static void verifyUnknownTargetClassRollback(Database db, QuestRuntimeDao runtime)
      throws Exception {
    boolean threw = false;
    try {
      runtime.complete(CHAR_BAD_TARGET, "Q_PROMO_BAD_TARGET", "berserker_gs", false);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "missing target class in ClassInfo must fail and roll back");
    try (var conn = db.open()) {
      check(classId(conn, CHAR_BAD_TARGET) == 1, "bad target class must keep old class");
      check(RewardInventory.count(conn, CHAR_BAD_TARGET, "berserker_gs") == 0, "no bag write");
      check(count(conn, "SELECT COUNT(*) FROM track2_mail WHERE owner=" + CHAR_BAD_TARGET) == 0,
          "no mail write on rollback");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE character_id="
          + CHAR_BAD_TARGET) == 0, "no archive on rollback");
    }
  }

  private static void verifyUnknownBuffRollback(Database db, QuestRuntimeDao runtime)
      throws Exception {
    boolean threw = false;
    try {
      runtime.complete(CHAR_BAD_BUFF, "Q_PROMO_BAD_BUFF", "", false);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "unknown BuffsToGive id not in BuffList must fail and roll back");
    try (var conn = db.open()) {
      check(classId(conn, CHAR_BAD_BUFF) == 1, "bad buff must roll back class change");
      check(count(conn, "SELECT COUNT(*) FROM track2_mail WHERE owner=" + CHAR_BAD_BUFF) == 0,
          "bad buff must roll back mail write");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_buff WHERE character_id="
          + CHAR_BAD_BUFF) == 0, "bad buff must not persist");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE character_id="
          + CHAR_BAD_BUFF) == 0, "bad buff must not archive quest");
    }
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    var opcodes = new ArrayList<Integer>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            opcodes.add(buf.getUnsignedShortLE(4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static long classId(Connection conn, long charId) throws Exception {
    return QuestEligibilityRules.number(conn, "SELECT class_id FROM game_character WHERE id=?", charId);
  }

  private static long count(Connection conn, String sql) throws Exception {
    return QuestEligibilityRules.number(conn, sql);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
