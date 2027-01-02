// 【模块职责】验证混沌之塔结算入口的空白局号拦截、单一 clearedTier 难度标签推导与幂等重放空安全。
// 【上游入口与下游输出】独立回归测试入口；构造隔离 SQLite 与最小资源目录，直接调用 TowerSettlement.prepare 验证落库状态。
// 【线程模型与不变量】单线程临时目录隔离执行，结束后释放 GameContext、恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖 TowerSettlement 结算边界，不修改真实存档与数据库迁移契约。

package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TowerSettlementValidationRegression {
  private static final List<TowerSettlement.Reward> DEFAULT_REWARDS =
      List.of(new TowerSettlement.Reward("TowerRewardItem", 2));

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("tower-settlement-validation-");
    Path resDir = work.resolve("resources");
    Path dbPath = work.resolve("test.sqlite");
    seedResources(resDir);

    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resourceRoot");
    String prevResDot = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());

    GameContext ctx = null;
    try {
      ServerConfig config = ServerConfig.load();
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      seedDatabase(db);
      ctx = constructContext(config, db);
      ctx.accounts().findOrCreate("tower_settle_user", "");
      var role = ctx.characters().create("tower_settle_user", 0, "TowerSettleTester", 1, 60, null, null);
      int charId = (int) role.id();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testRejectBlankRunIdAndRuleId(ctx, charId);
      testUnmappedDifficultyFailClosedAndNoNpe(ctx, charId);
      testClearedTierAuthoritativeOverSessionDifficulty(ctx, dao, charId);
      testNormalSettlementIdempotencyAndConflictRejection(ctx, charId);

      System.out.println("TOWER_SETTLEMENT_VALIDATION_REGRESSION OK");
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resourceRoot", prevRes);
      restoreProperty("jfzr.resource.root", prevResDot);
      deleteRecursively(work);
    }
  }

  private static void testRejectBlankRunIdAndRuleId(GameContext ctx, int charId) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = settledSession(channel, charId, "valid-run", 4);
      for (String blankRun : new String[] {null, "", "   ", "\t\n"}) {
        session.dungeonRunId(blankRun);
        IllegalStateException ex =
            expectIllegalState(
                () -> TowerSettlement.prepare(ctx, session, "R_TOWER_4", DEFAULT_REWARDS, 60, 4),
                "空白或空 run_id 必须抛出 IllegalStateException: [" + blankRun + "]");
        check(
            !(ex.getCause() instanceof SQLException),
            "空白 run_id 应在事务前拦截，不应触达 SQLite");
      }

      session.dungeonRunId("run-blank-rule");
      for (String blankRule : new String[] {null, "", "   ", "\t"}) {
        expectIllegalState(
            () -> TowerSettlement.prepare(ctx, session, blankRule, DEFAULT_REWARDS, 60, 4),
            "空白或空 rule_id 必须抛出 IllegalStateException: [" + blankRule + "]");
      }

      check(
          countRows(ctx.database(), "stage_settlement_run", charId) == 0,
          "被拦截的空白 run_id/rule_id 不得在 stage_settlement_run 写入任何行");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testUnmappedDifficultyFailClosedAndNoNpe(GameContext ctx, int charId)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = settledSession(channel, charId, "run-unmapped-999", 4);
      IllegalStateException unmappedTierEx =
          expectIllegalState(
              () -> TowerSettlement.prepare(ctx, session, "R_TOWER_999", DEFAULT_REWARDS, 60, 999),
              "未映射 clearedTier=999 必须 fail-closed 抛出 IllegalStateException");
      check(
          !(unmappedTierEx.getCause() instanceof SQLException),
          "未映射 clearedTier 应在落库前拦截，不得触发 SQLITE_CONSTRAINT_NOTNULL");
      check(
          countRows(ctx.database(), "stage_settlement_run", charId) == 0,
          "未映射 clearedTier 不得写入 stage_settlement_run");

      session.dungeonDifficulty(999);
      expectIllegalState(
          () -> TowerSettlement.prepare(ctx, session, "R_TOWER_999", DEFAULT_REWARDS, 60, 0),
          "回退到未映射 session.dungeonDifficulty=999 时同样必须 fail-closed");

      session.dungeonRunId("run-replay-null-guard");
      session.dungeonDifficulty(4);
      TowerSettlement.prepare(ctx, session, "R_TOWER_109", DEFAULT_REWARDS, 60, 109);

      expectIllegalState(
          () -> TowerSettlement.prepare(ctx, session, "R_TOWER_109", DEFAULT_REWARDS, 60, 999),
          "已有结算记录时以未映射档位重放应抛 IllegalStateException 而非 NPE");

      verifyCommitExistingRunNullSafe(ctx.database(), charId, "run-replay-null-guard", null, "R_TOWER_109");
      verifyCommitExistingRunNullSafe(ctx.database(), charId, "run-replay-null-guard", "INFINITE_10", null);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyCommitExistingRunNullSafe(
      Database db, int owner, String runId, String difficulty, String ruleId) throws Exception {
    var method =
        TowerSettlement.class.getDeclaredMethod(
            "commitExistingRun",
            Connection.class,
            Statement.class,
            int.class,
            String.class,
            String.class,
            String.class);
    method.setAccessible(true);
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        method.invoke(null, conn, tx, owner, runId, difficulty, ruleId);
        throw new AssertionError("commitExistingRun 对空 difficulty/ruleId 应抛出身份冲突异常");
      } catch (InvocationTargetException wrapped) {
        Throwable cause = wrapped.getCause();
        check(
            cause instanceof IllegalStateException,
            "commitExistingRun 应抛出 IllegalStateException 而非 " + cause);
      } finally {
        tx.execute("ROLLBACK");
      }
    }
  }

  private static void testClearedTierAuthoritativeOverSessionDifficulty(
      GameContext ctx, P12WaveStateDao dao, int charId) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = settledSession(channel, charId, "run-tier-109", 4);
      TowerSettlement.prepare(ctx, session, "R_TOWER_109", DEFAULT_REWARDS, 60, 109);

      String persisted = queryDifficulty(ctx.database(), charId, "run-tier-109");
      check(
          "INFINITE_10".equals(persisted),
          "clearedTier=109 与 session=4 冲突时必须写入 INFINITE_10，实际为 " + persisted);
      check(
          countRewards(ctx.database(), charId, "run-tier-109") == 4,
          "单奖励配置应精确写入 4 张翻牌奖励");
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 1009,
          "通关 109 档应解锁下一档 1009");

      session.dungeonDifficulty(4);
      TowerSettlement.prepare(ctx, session, "R_TOWER_109", DEFAULT_REWARDS, 60, 109);
      session.dungeonDifficulty(1);
      TowerSettlement.prepare(ctx, session, "R_TOWER_109", DEFAULT_REWARDS, 60, 109);

      check(
          "INFINITE_10".equals(queryDifficulty(ctx.database(), charId, "run-tier-109")),
          "重放后 difficulty 标签必须保持 INFINITE_10");
      check(
          countRewards(ctx.database(), charId, "run-tier-109") == 4,
          "幂等重放不得增发奖励行");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testNormalSettlementIdempotencyAndConflictRejection(
      GameContext ctx, int charId) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = settledSession(channel, charId, "run-normal-4", 4);
      TowerSettlement.prepare(ctx, session, "R_TOWER_4", DEFAULT_REWARDS, 60, 4);
      TowerSettlement.prepare(ctx, session, "R_TOWER_4", DEFAULT_REWARDS, 60, 4);

      check(
          "HELL".equals(queryDifficulty(ctx.database(), charId, "run-normal-4")),
          "正常 4 档结算应记录 HELL");
      check(
          countRewards(ctx.database(), charId, "run-normal-4") == 4,
          "正常单次结算与同参数幂等重放必须精确产出 4 条奖励");

      expectIllegalState(
          () -> TowerSettlement.prepare(ctx, session, "R_CONFLICT", DEFAULT_REWARDS, 60, 4),
          "冲突 rule_id 重放必须抛出 IllegalStateException");
      expectIllegalState(
          () -> TowerSettlement.prepare(ctx, session, "R_TOWER_4", DEFAULT_REWARDS, 60, 109),
          "冲突 clearedTier 重放必须抛出 IllegalStateException");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session settledSession(
      EmbeddedChannel channel, int charId, String runId, int sessionDifficulty) throws Exception {
    Session session = new Session("tower-settle-test", channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(7001);
    session.currentStage(ChaosTower.ID);
    session.dungeonDifficulty(sessionDifficulty);
    session.dungeonRunId(runId);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5_000L);
    var combat = session.stageRoom().combat();
    var settlementField = combat.getClass().getDeclaredField("settlement");
    settlementField.setAccessible(true);
    Object settlement = settlementField.get(combat);
    var publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    publish.invoke(settlement);
    return session;
  }

  private static int countRows(Database db, String table, int charId) throws Exception {
    String sql = "SELECT COUNT(*) FROM " + table + " WHERE character_id=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countRewards(Database db, int charId, String runId) throws Exception {
    String sql = "SELECT COUNT(*) FROM stage_settlement_reward WHERE character_id=? AND run_id=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryDifficulty(Database db, int charId, String runId) throws Exception {
    String sql = "SELECT difficulty FROM stage_settlement_run WHERE character_id=? AND run_id=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, runId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static IllegalStateException expectIllegalState(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return expected;
    } catch (Throwable other) {
      throw new AssertionError(message + "（实际抛出 " + other + "）", other);
    }
    throw new AssertionError(message + "（未抛出异常）");
  }

  private static void seedResources(Path resDir) throws Exception {
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<Root><StageBuff/></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");
    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));
    StringBuilder floorInfos = new StringBuilder();
    for (int tier : new int[] {4, 109, 1009}) {
      floorInfos.append("<item><key value=\"").append(tier).append("\"/><value>");
      for (int f = 1; f <= 20; f++) {
        floorInfos
            .append("<item><key value=\"")
            .append(f)
            .append("\"/><value><NpcStatusBonus>")
            .append("<item><key value=\"AttackPower\"/><value value=\"1\"/></item>")
            .append("<item><key value=\"MaxHp\"/><value value=\"1\"/></item>")
            .append("</NpcStatusBonus><RewardId value=\"R_TOWER_")
            .append(tier)
            .append("\"/></value></item>");
      }
      floorInfos.append("</value></item>");
    }
    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\"Ep01Stage01\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
            + "<FloorInfos>" + floorInfos + "</FloorInfos>"
            + "<RewardTable>"
            + "<item><key value=\"R_TOWER_4\"/><value><item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item></value></item>"
            + "<item><key value=\"R_TOWER_109\"/><value><item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item></value></item>"
            + "<item><key value=\"R_TOWER_1009\"/><value><item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item></value></item>"
            + "</RewardTable>"
            + "<SelectBuffListOnFloor/><BuffTable/>"
            + "</ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id) VALUES (1, 1, 'Warrior')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id, Id, Grade, ItemLevel) VALUES (1, 'TowerRewardItem', 'RARE', '60')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_policy(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO stage_settlement_policy(key, value, source) VALUES ('default_clear_rank', 'SS', 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_run(character_id INTEGER NOT NULL,run_id "
              + "TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,clear_rank TEXT "
              + "NOT NULL,rule_id TEXT NOT NULL,stage_level INTEGER NOT NULL,vip_active INTEGER "
              + "NOT NULL,reward_count INTEGER NOT NULL,card_count INTEGER NOT NULL,chosen_index "
              + "INTEGER,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,claimed_at "
              + "TEXT,PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_reward(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,card_index INTEGER NOT NULL,reward_index INTEGER NOT NULL,"
              + "reward_type INTEGER NOT NULL,kind TEXT NOT NULL,item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
              + "grade TEXT NOT NULL,item_level INTEGER NOT NULL,inventory_id INTEGER,"
              + "PRIMARY KEY(character_id,run_id,card_index,reward_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS solo_run_performance(character_id INTEGER NOT NULL,"
              + "run_id TEXT NOT NULL,kills INTEGER NOT NULL,hits INTEGER NOT NULL,"
              + "deaths INTEGER NOT NULL,score INTEGER NOT NULL,tier TEXT NOT NULL,"
              + "PRIMARY KEY(character_id,run_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum (wire_value INTEGER PRIMARY KEY, name TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_enum(wire_value, name) VALUES "
              + "(1,'NORMAL'),(2,'CHALLENGE'),(3,'MASTER'),(4,'HELL'),(109,'INFINITE_10'),(1009,'INFINITE_MYTH_10')");
    }
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 测试清理阶段忽略临时文件删除失败
        }
      });
    } catch (Exception ignored) {
      // 测试清理阶段忽略临时目录遍历失败
    }
  }
}
