// 【模块职责】验证混沌之塔选难度原子写、副本内拦截、资源目录无过期缓存、进塔同步锁、结算外置 DDL 与多等级增益键。
// 【上游入口与下游输出】在独立临时 SQLite 与资源目录中调用 ChaosTowerPlanFiles、StageLobbyStateStore、StageCombatState、TowerSettlement 与 TowerBuffs。
// 【线程模型与不变量】单 JVM 隔离临时目录，测试结束恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更混沌之塔选难度、进塔同步、结算 DDL 或增益解析后运行本回归与 L025ChaosTowerRankServiceTest。

package org.jfzr.combat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ChaosTowerHardeningRegression {
  private static final String TEMPLATE_STAGE = "Ep01Stage01";
  private static final String TEMPLATE_SECTOR = "Sector01";

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("chaos-tower-hardening-");
    Path resDirA = work.resolve("resources-a");
    Path resDirB = work.resolve("resources-b");
    Path missingDir = work.resolve("resources-missing");
    Path dbPath = work.resolve("test.sqlite");
    Files.createDirectories(missingDir);
    seedTowerResources(resDirA, new int[] {1, 2, 3});
    seedTowerResources(resDirB, new int[] {1, 2, 3, 4, 5});

    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resourceRoot");
    String prevResDot = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resourceRoot", resDirA.toString());
    System.setProperty("jfzr.resource.root", resDirA.toString());

    try {
      testConfigureEntryTowerSynchronized();
      testMultiResourceDirectorySwitchHasNoStaleCache(resDirA, resDirB, missingDir);
      testMultiLevelTowerBuffsDoNotOverwrite(work);

      ServerConfig config = ServerConfig.load();
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      seedDatabase(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testSelectChaosDifficultyAtomicityDungeonGateAndResourceRoot(db, dao, resDirA, resDirB);
      testSettlementDdlOutsideTransaction(config, db, resDirA);

      System.out.println("CHAOS_TOWER_HARDENING_REGRESSION OK");
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resourceRoot", prevRes);
      restoreProperty("jfzr.resource.root", prevResDot);
      deleteRecursively(work);
    }
  }

  private static void testConfigureEntryTowerSynchronized() throws Exception {
    Method method =
        StageCombatState.class.getMethod("configureEntryTower", Session.class, ChaosTower.class);
    check(
        Modifier.isSynchronized(method.getModifiers()),
        "StageCombatState.configureEntryTower must be synchronized");
  }

  private static void testMultiResourceDirectorySwitchHasNoStaleCache(
      Path resDirA, Path resDirB, Path missingDir) {
    NavigableSet<Integer> tiersA = ChaosTowerPlanFiles.validDifficulties(resDirA);
    check(tiersA.equals(Set.of(1, 2, 3)), "resDirA tiers must be [1,2,3], got " + tiersA);

    NavigableSet<Integer> tiersB = ChaosTowerPlanFiles.validDifficulties(resDirB);
    check(tiersB.equals(Set.of(1, 2, 3, 4, 5)), "resDirB tiers must be [1..5], got " + tiersB);

    String prevRes = System.getProperty("jfzr.resourceRoot");
    String prevResDot = System.getProperty("jfzr.resource.root");
    try {
      System.setProperty("jfzr.resourceRoot", missingDir.toString());
      System.setProperty("jfzr.resource.root", missingDir.toString());
      NavigableSet<Integer> missing = ChaosTowerPlanFiles.validDifficulties();
      check(
          missing.isEmpty(),
          "switching to missing resource root must return empty set, not stale cache: " + missing);
    } finally {
      restoreProperty("jfzr.resourceRoot", prevRes);
      restoreProperty("jfzr.resource.root", prevResDot);
    }
  }

  private static void testMultiLevelTowerBuffsDoNotOverwrite(Path work) throws Exception {
    Path dir = work.resolve("buffs-multi-level");
    Path buffDir = Files.createDirectories(dir.resolve("Common/Database/Buff"));
    String stageBuffXml =
        "<Root><Buffs>"
            + "<item><Id value='BUFF_MULTI'/><StateId value='Buff_SetStatusDelta'/><Levels>"
            + "<item><Level value='1'/><Params>"
            + "<item><key value='StatusId'/><value value='AttackPower'/></item>"
            + "<item><key value='StatusDeltaValue'/><value value='10'/></item>"
            + "</Params></item>"
            + "<item><Level value='2'/><Params>"
            + "<item><key value='StatusId'/><value value='AttackPower'/></item>"
            + "<item><key value='StatusDeltaValue'/><value value='25'/></item>"
            + "</Params></item>"
            + "</Levels></item>"
            + "</Buffs></Root>";
    Files.writeString(buffDir.resolve("StageBuff.xml"), stageBuffXml, StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve("Common/Database/StatusDeltaInfo.xml"),
        "<Root><List/></Root>",
        StandardCharsets.UTF_8);

    String cfgXml =
        "<Cfg>"
            + "<SelectBuffListOnFloor>"
            + "<item><key value='1'/><value><item value='BUFF_MULTI'/></value></item>"
            + "</SelectBuffListOnFloor>"
            + "<BuffTable>"
            + "<item><ConditionFunc value=''/><StartTime value='0'/>"
            + "<BuffId value='BUFF_MULTI'/><Level value='1'/><Duration value='-1'/></item>"
            + "<item><ConditionFunc value=''/><StartTime value='0'/>"
            + "<BuffId value='BUFF_MULTI'/><Level value='2'/><Duration value='60'/></item>"
            + "</BuffTable>"
            + "</Cfg>";
    var cfg = CombatXml.parseBytes(cfgXml.getBytes(StandardCharsets.UTF_8));
    TowerBuffs buffs = new TowerBuffs(dir, cfg);

    TowerBuffs.Effect lv1 = buffs.effect("BUFF_MULTI", "1");
    TowerBuffs.Effect lv2 = buffs.effect("BUFF_MULTI", "2");
    check(lv1 != null && lv1.values().get("AttackPower") == 10.0, "Level 1 effect must be retained");
    check(lv2 != null && lv2.values().get("AttackPower") == 25.0, "Level 2 effect must be retained");
    check(
        buffs.levelsFor("BUFF_MULTI").size() == 2,
        "levelsFor(BUFF_MULTI) must contain both Level 1 and Level 2");

    boolean sawLv1 = false;
    boolean sawLv2 = false;
    Random rng = new Random(42);
    for (int trial = 0; trial < 40; trial++) {
      CombatModifiers mods = new CombatModifiers();
      Set<Integer> claimed = new HashSet<>();
      check(buffs.claim(1, claimed, mods, 1_000L, rng), "claim must succeed");
      double atk = mods.apply(Map.of("AttackPower", 100.0), 1_000L).get("AttackPower");
      if (Math.abs(atk - 110.0) < 1e-6) {
        sawLv1 = true;
      } else if (Math.abs(atk - 125.0) < 1e-6) {
        sawLv2 = true;
      }
    }
    check(sawLv1 && sawLv2, "claim must be able to draw both Level 1 and Level 2 entries");
  }

  private static void testSelectChaosDifficultyAtomicityDungeonGateAndResourceRoot(
      Database db, P12WaveStateDao dao, Path resDirA, Path resDirB) throws Exception {
    Method handleMethod =
        StageLobbyStateStore.class.getDeclaredMethod(
            "handleSelectChaosDifficulty",
            P12WaveStateDao.class,
            int.class,
            Session.class,
            Path.class,
            Packet.class);
    handleMethod.setAccessible(true);

    int charId = 7001;
    dao.upsertProgressionState(charId, "chaos_tower_max_difficulty", "5", 5);

    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("hardening-select", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(7001);

      // 1) Explicit resourceRoot selects tier 5 on resDirB, rejected on resDirA
      handleMethod.invoke(null, dao, charId, session, resDirA, difficultyPacket(5));
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 0,
          "tier 5 must be rejected under resDirA [1..3]");

      handleMethod.invoke(null, dao, charId, session, resDirB, difficultyPacket(5));
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 5
              && "5".equals(dao.getPreference(charId, "chaos_tower_difficulty", "")),
          "tier 5 must persist to both preference and progression under resDirB [1..5]");

      // 2) In-dungeon session must reject difficulty mutation
      session.currentStage(ChaosTower.ID);
      handleMethod.invoke(null, dao, charId, session, resDirB, difficultyPacket(2));
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 5
              && "5".equals(dao.getPreference(charId, "chaos_tower_difficulty", "")),
          "in-dungeon session must reject chaos difficulty change");

      // 3) Atomicity: aborting progression write must roll back preference write too
      session.currentStage("");
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER fail_chaos_prog_write BEFORE UPDATE ON p12_progression_state "
                + "WHEN NEW.state_key = 'chaos_tower_difficulty' AND NEW.level_value = 3 "
                + "BEGIN SELECT RAISE(ABORT, 'injected progression failure'); END");
      }
      boolean threw = false;
      try {
        handleMethod.invoke(null, dao, charId, session, resDirB, difficultyPacket(3));
      } catch (java.lang.reflect.InvocationTargetException ex) {
        threw = true;
      } finally {
        try (Connection conn = db.open();
            Statement st = conn.createStatement()) {
          st.execute("DROP TRIGGER IF EXISTS fail_chaos_prog_write");
        }
      }
      check(threw, "injected progression write failure must abort atomic transaction");
      check(
          "5".equals(dao.getPreference(charId, "chaos_tower_difficulty", ""))
              && dao.loadProgressionLevel(charId, "chaos_tower_difficulty", 0) == 5,
          "rolled-back atomic transaction must leave preference and progression unchanged at 5");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSettlementDdlOutsideTransaction(
      ServerConfig config, Database db, Path resDirA) throws Exception {
    // Drop p12_progression_state so TowerSettlement must create it before BEGIN IMMEDIATE
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DROP TABLE IF EXISTS p12_progression_state");
    }
    check(!tableExists(db, "p12_progression_state"), "precondition: table dropped");

    GameContext ctx = constructContext(config, db);
    var channel = new EmbeddedChannel();
    try {
      // Unknown owner (999999) causes persistEarnedRun to fail and ROLLBACK after BEGIN IMMEDIATE.
      // Because DDL runs BEFORE BEGIN IMMEDIATE, p12_progression_state must still exist after rollback.
      Session badSession = new Session("ddl-rollback-check", channel, Stage.GAME);
      badSession.characterId(999999);
      badSession.playerSerial(9999);
      badSession.currentStage(ChaosTower.ID);
      badSession.dungeonDifficulty(1);
      badSession.dungeonRunId("run-unknown-owner");
      publishSettlement(badSession);

      boolean rollbackFailed = false;
      try {
        TowerSettlement.prepare(
            ctx,
            badSession,
            "R1",
            List.of(new TowerSettlement.Reward("TowerRewardItem", 2)),
            60,
            1);
      } catch (IllegalStateException expected) {
        check(
            "Unknown tower owner".equals(expected.getMessage()),
            "expected rollback from Unknown tower owner, got: " + expected + " cause=" + expected.getCause());
        rollbackFailed = true;
      }
      check(rollbackFailed, "unknown owner settlement must fail and roll back");
      check(
          tableExists(db, "p12_progression_state"),
          "p12_progression_state DDL must be committed outside BEGIN IMMEDIATE transaction");

      // Now verify normal settlement unlocks next tier cleanly
      ctx.accounts().findOrCreate("ddl_user", "");
      var role = ctx.characters().create("ddl_user", 0, "DdlTester", 1, 60, null, null);
      int charId = (int) role.id();
      Session goodSession = new Session("ddl-ok-check", channel, Stage.GAME);
      goodSession.characterId(charId);
      goodSession.playerSerial(8888);
      goodSession.currentStage(ChaosTower.ID);
      goodSession.dungeonDifficulty(1);
      goodSession.dungeonRunId("run-ddl-ok");
      publishSettlement(goodSession);

      TowerSettlement.prepare(
          ctx,
          goodSession,
          "R1",
          List.of(new TowerSettlement.Reward("TowerRewardItem", 2)),
          60,
          1);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(
          dao.loadProgressionLevel(charId, "chaos_tower_max_difficulty", 0) == 2,
          "normal settlement must advance chaos_tower_max_difficulty to 2");
    } finally {
      channel.finishAndReleaseAll();
      ctx.close();
    }
  }

  private static void publishSettlement(Session session) throws Exception {
    var combat = session.stageRoom().combat();
    var field = combat.getClass().getDeclaredField("settlement");
    field.setAccessible(true);
    Object settlement = field.get(combat);
    var publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    publish.invoke(settlement);
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Packet difficultyPacket(int difficulty) {
    return new Packet(0x2438, new PacketWriter().u32(difficulty).toByteArray());
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedTowerResources(Path resDir, int[] tiers) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));
    Files.writeString(
        buffDir.resolve("StageBuff.xml"), "<Root><Buffs/></Root>", StandardCharsets.UTF_8);
    Files.writeString(
        dbDir.resolve("StatusDeltaInfo.xml"), "<Root><List/></Root>", StandardCharsets.UTF_8);

    StringBuilder floorInfos = new StringBuilder();
    for (int tier : tiers) {
      floorInfos.append("<item><key value=\"").append(tier).append("\"/><value>");
      for (int f = 1; f <= 20; f++) {
        floorInfos
            .append("<item><key value=\"")
            .append(f)
            .append("\"/><value><NpcStatusBonus>")
            .append("<item><key value=\"AttackPower\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("<item><key value=\"MaxHp\"/><value value=\"")
            .append(tier)
            .append("\"/></item>")
            .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
      }
      floorInfos.append("</value></item>");
    }

    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\""
            + ChaosTower.ID
            + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\""
            + TEMPLATE_STAGE
            + "\"/><value value=\""
            + TEMPLATE_SECTOR
            + "\"/></item></CandidateStageInfos>"
            + "<FloorInfos>"
            + floorInfos
            + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item>"
            + "</value></item></RewardTable>"
            + "<SelectBuffListOnFloor/>"
            + "<BuffTable/>"
            + "</ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml, StandardCharsets.UTF_8);
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo (row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id) VALUES (1, 1, 'Warrior')");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum (wire_value INTEGER PRIMARY KEY, name TEXT NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_enum(wire_value, name) VALUES "
              + "(1,'NORMAL'),(2,'HARD'),(3,'VERY_HARD')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, "
              + "PRIMARY KEY(stage_id, difficulty))");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) VALUES "
              + "('"
              + ChaosTower.ID
              + "','NORMAL'),('"
              + ChaosTower.ID
              + "','HARD'),('"
              + ChaosTower.ID
              + "','VERY_HARD')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, "
              + "vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
              + "ItemLevel TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, Grade, ItemLevel) "
              + "VALUES (1, 'TowerRewardItem', 'NORMAL', '60')");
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
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ChaosTowerHardeningRegression failed: " + message);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
