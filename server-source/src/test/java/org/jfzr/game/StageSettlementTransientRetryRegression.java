// 【模块职责】无头回归验证普通副本翻牌开局瞬态锁冲突分类、占位释放有界重试与不可重试错误隔离。
// 【上游入口与下游输出】通过独立临时 SQLite、EmbeddedChannel 驱动 StageSettlementSync 与 CombatActionRouter.sendStageClearSettlement。
// 【线程模型与不变量】在 EmbeddedChannel 虚拟时钟事件循环内顺序验证，不依赖真实 sleep，结束后清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持瞬态重试恢复、配置缺失不重试、普通中止不重试、有界耗尽与跨代次失效断言完整。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageSettlementTransientRetryRegression {
  private static final String STAGE = "TransientRetryStage01";
  private static final String STAGE_NO_RULE = "TransientNoRuleStage01";
  private static final String BOSS_SECTOR = "Sector02";
  private static final long CHAR_ID = 1L;

  private StageSettlementTransientRetryRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("settlement-transient-retry-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    GameContext ctx = null;
    Database db = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedMinimalDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      GameHandler gameHandler = new GameHandler(ctx);
      StageSettlementSync sync = new StageSettlementSync(ctx);
      Session session = createBossSession(ctx, channel);

      verifyTransientBusyRetryRecovers(gameHandler, sync, session, channel, db);
      verifyRewardConfigErrorDoesNotRetry(gameHandler, sync, session, channel, db);
      verifyNonTransientTriggerAbortDoesNotRetry(gameHandler, sync, session, channel, db);
      verifyBoundedRetryExhaustion(gameHandler, session, channel, db);
      verifyStaleEpochCancelsScheduledRetry(gameHandler, session, channel, db);
      System.out.println("PASS StageSettlementTransientRetryRegression all scenarios verified");
    } finally {
      channel.finishAndReleaseAll();
      NpcClassifier.bindDatabase(null);
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyTransientBusyRetryRecovers(
      GameHandler game, StageSettlementSync sync, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    resetAndPublishBoss(session.stageRoom().combat(), channel);
    session.currentStage(STAGE);
    session.dungeonRunId("run-transient-recover-01");
    execSql(db, "CREATE TRIGGER busy_once BEFORE INSERT ON stage_settlement_run "
        + "BEGIN SELECT RAISE(ABORT,'SQLITE_BUSY: database is locked'); END");
    try {
      var directOutcome = sync.open(session);
      require(directOutcome == StageSettlementSync.OpenOutcome.TRANSIENT_FAILURE,
          "direct open must return TRANSIENT_FAILURE, got " + directOutcome);
      require(drainOpcodes(channel).isEmpty(), "transient failure must not emit packets");

      invokeSendStageClearSettlement(game, session);
      channel.runPendingTasks();
      List<Integer> firstOps = drainOpcodes(channel);
      require(!firstOps.contains(StageSettlementCodec.CLEAR) && !firstOps.contains(3695),
          "first router attempt must not emit CLEAR or 3695 on busy, got " + firstOps);
      require(isSettlementPending(session.stageRoom().combat()),
          "transient failure must release single-flight claim (pending=true)");
      require(countRows(db, "stage_settlement_run") == 0, "no board row before retry succeeds");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS busy_once");
    }

    channel.advanceTimeBy(150L, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();

    List<Integer> ops = drainOpcodes(channel);
    require(ops.contains(StageSettlementCodec.CLEAR),
        "delayed retry after lock release must emit CLEAR, got " + ops);
    require(!ops.contains(3695), "recovered retry must not emit 3695");
    require(!isSettlementPending(session.stageRoom().combat()),
        "recovered settlement must consume pending claim");
    require(countRows(db, "stage_settlement_run") == 1, "exactly 1 board row after recovery");
    require(scalar(db, "SELECT sum(count) FROM p4_daily_counter") == 1,
        "daily mission counter must increment once after recovery");

    var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-transient-recover-01", 0);
    require(claim.ok() && !claim.replay(),
        "player must be able to claim card after transient retry recovery, got " + claim.code());
  }

  private static void verifyRewardConfigErrorDoesNotRetry(
      GameHandler game, StageSettlementSync sync, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    resetAndPublishBoss(session.stageRoom().combat(), channel);
    session.currentStage(STAGE_NO_RULE);
    session.dungeonRunId("run-config-error-01");

    var directOutcome = sync.open(session);
    require(directOutcome == StageSettlementSync.OpenOutcome.CONFIG_ERROR,
        "missing reward config must return CONFIG_ERROR, got " + directOutcome);
    List<Integer> directOps = drainOpcodes(channel);
    require(directOps.contains(3695) && !directOps.contains(StageSettlementCodec.CLEAR),
        "direct config error must send 3695 only");

    long epochBefore = session.stageRoom().combat().settlementEpoch();
    invokeSendStageClearSettlement(game, session);
    channel.runPendingTasks();
    List<Integer> firstOps = drainOpcodes(channel);
    require(firstOps.contains(3695) && !firstOps.contains(StageSettlementCodec.CLEAR),
        "router config error must send 3695 once, got " + firstOps);
    require(!isSettlementPending(session.stageRoom().combat()),
        "config error must NOT release settlement claim");

    advanceAndDrain(channel, 2000L);
    require(drainOpcodes(channel).isEmpty(), "config error must NOT schedule retries");
    require(session.stageRoom().combat().settlementEpoch() == epochBefore + 1,
        "config error must reserve claim exactly once");
    session.currentStage(STAGE);
  }

  private static void verifyNonTransientTriggerAbortDoesNotRetry(
      GameHandler game, StageSettlementSync sync, Session session,
      EmbeddedChannel channel, Database db) throws Exception {
    resetAndPublishBoss(session.stageRoom().combat(), channel);
    session.currentStage(STAGE);
    session.dungeonRunId("run-trigger-abort-01");
    execSql(db, "CREATE TRIGGER abort_clear BEFORE INSERT ON character_stage_clear "
        + "BEGIN SELECT RAISE(ABORT,'injected license failure'); END");
    try {
      var directOutcome = sync.open(session);
      require(directOutcome == StageSettlementSync.OpenOutcome.FAILED,
          "non-transient trigger abort must return FAILED, got " + directOutcome);
      require(drainOpcodes(channel).isEmpty(), "FAILED must not emit 3695 or CLEAR");

      long epochBefore = session.stageRoom().combat().settlementEpoch();
      invokeSendStageClearSettlement(game, session);
      channel.runPendingTasks();
      List<Integer> abortOps = drainOpcodes(channel);
      require(!abortOps.contains(StageSettlementCodec.CLEAR) && !abortOps.contains(3695),
          "router FAILED must not emit 3695 or CLEAR, got " + abortOps);
      require(!isSettlementPending(session.stageRoom().combat()),
          "non-transient FAILED must NOT release settlement claim");

      advanceAndDrain(channel, 2000L);
      require(drainOpcodes(channel).isEmpty(), "non-transient FAILED must NOT schedule retries");
      require(session.stageRoom().combat().settlementEpoch() == epochBefore + 1,
          "non-transient FAILED must reserve claim exactly once");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS abort_clear");
    }
  }

  private static void verifyBoundedRetryExhaustion(
      GameHandler game, Session session, EmbeddedChannel channel, Database db) throws Exception {
    resetAndPublishBoss(session.stageRoom().combat(), channel);
    session.currentStage(STAGE);
    session.dungeonRunId("run-exhaustion-01");
    long epochBefore = session.stageRoom().combat().settlementEpoch();
    execSql(db, "CREATE TRIGGER busy_forever BEFORE INSERT ON stage_settlement_run "
        + "BEGIN SELECT RAISE(ABORT,'SQLITE_LOCKED: persistent lock'); END");
    try {
      invokeSendStageClearSettlement(game, session);
      channel.runPendingTasks();
      advanceAndDrain(channel, 150L);
      advanceAndDrain(channel, 300L);
      advanceAndDrain(channel, 600L);
      long epochAfterExhaustion = session.stageRoom().combat().settlementEpoch();
      require(epochAfterExhaustion == epochBefore + 4,
          "expected 1 initial + 3 bounded retries (4 claims), got "
              + (epochAfterExhaustion - epochBefore));
      require(!isSettlementPending(session.stageRoom().combat()),
          "exhausted retries must stop releasing claim");

      advanceAndDrain(channel, 5000L);
      require(session.stageRoom().combat().settlementEpoch() == epochAfterExhaustion,
          "no further retries may execute after exhaustion");
      List<Integer> exhaustedOps = drainOpcodes(channel);
      require(!exhaustedOps.contains(StageSettlementCodec.CLEAR) && !exhaustedOps.contains(3695),
          "exhausted retries must not emit CLEAR or 3695, got " + exhaustedOps);
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS busy_forever");
    }
  }

  private static void verifyStaleEpochCancelsScheduledRetry(
      GameHandler game, Session session, EmbeddedChannel channel, Database db) throws Exception {
    resetAndPublishBoss(session.stageRoom().combat(), channel);
    session.currentStage(STAGE);
    session.dungeonRunId("run-stale-epoch-01");
    execSql(db, "CREATE TRIGGER busy_stale BEFORE INSERT ON stage_settlement_run "
        + "BEGIN SELECT RAISE(ABORT,'SQLITE_BUSY: transient lock'); END");
    try {
      invokeSendStageClearSettlement(game, session);
      channel.runPendingTasks();
      drainOpcodes(channel);
      require(isSettlementPending(session.stageRoom().combat()),
          "first attempt must release claim and schedule retry");
    } finally {
      execSql(db, "DROP TRIGGER IF EXISTS busy_stale");
    }

    resetSettlementOnly(session.stageRoom().combat(), channel);
    advanceAndDrain(channel, 500L);
    require(drainOpcodes(channel).isEmpty(), "stale retry after room reset must emit nothing");
    require(countWhere(db, "stage_settlement_run", "run_id='run-stale-epoch-01'") == 0,
        "stale retry after room reset must not create settlement row");
  }

  private static void advanceAndDrain(EmbeddedChannel channel, long millis) {
    channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
  }

  private static void invokeSendStageClearSettlement(GameHandler game, Session session)
      throws Exception {
    Method method = CombatActionRouter.class.getDeclaredMethod(
        "sendStageClearSettlement", GameHandler.class, Session.class);
    method.setAccessible(true);
    method.invoke(null, game, session);
  }

  private static boolean isSettlementPending(StageCombatState combat) throws Exception {
    Object settlement = settlementObject(combat);
    Method read = settlement.getClass().getDeclaredMethod("read");
    read.setAccessible(true);
    Object snapshot = read.invoke(settlement);
    Method pending = snapshot.getClass().getDeclaredMethod("pending");
    pending.setAccessible(true);
    return (boolean) pending.invoke(snapshot);
  }

  private static void resetSettlementOnly(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        Object settlement = settlementObject(combat);
        Method reset = settlement.getClass().getDeclaredMethod("reset");
        reset.setAccessible(true);
        reset.invoke(settlement);
      } catch (Exception failure) {
        throw new AssertionError("Unable to reset settlement", failure);
      }
    });
    channel.runPendingTasks();
  }

  private static void resetAndPublishBoss(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        Object settlement = settlementObject(combat);
        Method reset = settlement.getClass().getDeclaredMethod("reset");
        reset.setAccessible(true);
        reset.invoke(settlement);
        combat.setBossSerial(9901);
        Method markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        Method publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception failure) {
        throw new AssertionError("Unable to publish boss settlement", failure);
      }
    });
    channel.runPendingTasks();
  }

  private static Object settlementObject(StageCombatState combat) throws Exception {
    Field field = StageCombatState.class.getDeclaredField("settlement");
    field.setAccessible(true);
    return field.get(combat);
  }

  private static Session createBossSession(GameContext ctx, EmbeddedChannel channel) {
    Session session = new Session("transient-retry-test", channel, Stage.GAME);
    session.account("retryUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(CHAR_ID);
    require(role != null, "seeded character missing");
    session.selectCharacter(role);
    session.villageEntry(false);
    session.currentStage(STAGE);
    session.combatSector(BOSS_SECTOR);
    session.combatBossSector(true);
    session.dungeonDifficulty(1);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5000L);
    return session;
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int off = 0; off + 6 <= bytes.length; ) {
            int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
            if (len < 6 || len > bytes.length - off) {
              break;
            }
            opcodes.add((bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8));
            off += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("DailyTodo"));
    Files.createDirectories(resources.resolve("Common/Script/Formula"));
    Files.writeString(
        resources.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
    String dailyXml = """
        <allm><DailyTodoInfo><item><Id value="Retry_Daily_Clear"/><MissionType value="REPEAT"/>
        <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
        <ExcludeCondition><Enable value="false"/></ExcludeCondition>
        <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
        <StageConditions><item><key value="TransientRetryStage01"/><value><ClearCount value="1"/></value></item>
        </StageConditions></CompleteCondition><CompleteReward><Gold value="1"/></CompleteReward>
        </item></DailyTodoInfo></allm>
        """;
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo.xml"), dailyXml);
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
  }

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      seedSchemaTables(s);
      seedDataRows(s);
    }
  }

  private static void seedSchemaTables(Statement s) throws Exception {
    StageSettlementMigration.createSettlementTables(s);
    for (String sql : List.of(
        "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
        "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
        "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)",
        "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, NpcId TEXT)",
        "CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)",
        "CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)",
        "CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)",
        "CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)",
        "CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Visible TEXT)",
        "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at TEXT, submitted_at TEXT, archived_at TEXT)",
        "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, title_id TEXT, source_quest TEXT)",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_reward_ext(character_id INTEGER, reward_key TEXT, reward_payload TEXT)",
        "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))",
        "CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, target TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY(owner, mission, period, target))",
        "CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))",
        "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
      s.execute(sql);
    }
  }

  private static void seedDataRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
    s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'CHALLENGE','0','0')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','RuleRetry','(8,12)','','','(18,0,0)')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + STAGE_NO_RULE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','MissingRule','(8,12)','','','(18,0,0)')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector02','(20,0,0)','/Test/S2','true','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector02','(20,0,0)','/Test/S2','true','')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE + "','NORMAL'),('" + STAGE + "','CHALLENGE'),('" + STAGE_NO_RULE + "','NORMAL')");
    String goldRuleXml = """
        <Reward><RandomDropInfo><DropCount value="1"/><DropNothingProbability value="0"/>
        <Gold><Probability value="1"/><AmountRange value="(25,25)"/></Gold>
        <Equipable><Probability value="0"/></Equipable><DropInfos/></RandomDropInfo></Reward>
        """;
    for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
      s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleRetry','NORMAL','"
          + rank + "','" + goldRuleXml + "','test')");
    }
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
    s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
    s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'retryUser','x',0,0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroRetry',1,10,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE + "','NORMAL',1,0,'TEST'),(1,'" + STAGE_NO_RULE + "','NORMAL',2,0,'TEST')");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static long countRows(Database db, String table) throws Exception {
    return scalar(db, "SELECT count(*) FROM " + table);
  }

  private static long countWhere(Database db, String table, String where) throws Exception {
    return scalar(db, "SELECT count(*) FROM " + table + " WHERE " + where);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
