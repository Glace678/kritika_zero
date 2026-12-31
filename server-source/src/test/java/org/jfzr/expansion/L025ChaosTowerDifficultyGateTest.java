package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate;
import org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.SelectionVerdict;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Verification suite for {@link L025ChaosTowerDifficultyGate} covering:
 * 1) 0x2438 selection consumed deterministically at entry when requested=0 or 1;
 * 2) Locked high tier blocked by chaos_tower_max_difficulty even with character_stage_license;
 * 3) Negative, 0, oversized, and missing-XML 1..10 non-stock enums 100% rejected;
 * 4) Resolved entry difficulty strictly consistent with session and settlement difficulty.
 */
public final class L025ChaosTowerDifficultyGateTest {
  private static final String TEMPLATE_STAGE = "Ep01Stage01";
  private static final String TEMPLATE_SECTOR = "Sector01";

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l025-chaos-gate-test-");
    Path resDir = work.resolve("resources");
    Path missingResDir = work.resolve("missing-xml-resources");
    Path dbPath = work.resolve("test.sqlite");
    Files.createDirectories(missingResDir);
    seedStockResources(resDir);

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
      ctx.accounts().findOrCreate("l025_user", "");
      var role = ctx.characters().create("l025_user", 0, "L025Tester", 1, 60, null, null);
      int charId = (int) role.id();
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testMissingXmlWhitelistAndFailClosedEntry(db, dao, missingResDir, charId);
      testNewCharacterDefaultEntryFallsBackToMinTier(db, dao, resDir, charId);
      testDowngradedCharacterDefaultEntryFallsBackToMinTier(db, dao, resDir, charId);
      testLockedTierBlockedDespiteStageLicense(ctx, dao, resDir, charId);
      testPersistedSelectionConsumedOnDefaultEntry(db, dao, resDir, charId);
      testInvalidInputsRejectedWithoutDirtyState(db, dao, resDir, charId);
      testResolvedDifficultyConsistentWithSettlement(ctx, dao, resDir, charId);

      System.out.println("L025_CHAOS_TOWER_DIFFICULTY_GATE_TEST OK");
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

  private static void testMissingXmlWhitelistAndFailClosedEntry(
      Database db, P12WaveStateDao dao, Path missingResDir, int charId) {
    NavigableSet<Integer> fallback = L025ChaosTowerDifficultyGate.validDifficulties(missingResDir);
    check(
        fallback.equals(Set.of(4, 109, 1009)),
        "missing XML must fallback to stock {4, 109, 1009}, got " + fallback);

    // Non-stock 1..10 values (except stock 4) must be 100% rejected when XML is missing
    for (int nonStock : new int[] {-100, -1, 0, 1, 2, 3, 5, 6, 7, 8, 9, 10, 999999, Integer.MAX_VALUE}) {
      SelectionVerdict verdict =
          L025ChaosTowerDifficultyGate.validateSelection(db, missingResDir, charId, nonStock);
      check(!verdict.allowed(), "missing XML must reject selection tier=" + nonStock);
    }

    // Stock base tier 4 is valid for selection when XML is missing, while locked 109/1009 are rejected
    check(
        L025ChaosTowerDifficultyGate.validateSelection(db, missingResDir, charId, 4).allowed(),
        "stock base tier 4 must pass selection validation");
    check(
        !L025ChaosTowerDifficultyGate.validateSelection(db, missingResDir, charId, 109).allowed(),
        "locked stock tier 109 must be rejected when max unlocked is default 4");

    // Entry with missing XML must strictly fail-closed even for stock tier 4
    expectFailure(
        () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, missingResDir, charId, 4, new Random(1)),
        IllegalStateException.class,
        "missing XML must fail-closed on entry for tier 4");
    expectFailure(
        () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, missingResDir, charId, 1, new Random(2)),
        IllegalStateException.class,
        "missing XML must fail-closed on entry for tier 1");

    // Also verify no-arg validDifficulties / 3-arg validateSelection when resourceRoot points to missing XML
    String savedRoot = System.getProperty("jfzr.resourceRoot");
    String savedRootDot = System.getProperty("jfzr.resource.root");
    try {
      System.setProperty("jfzr.resourceRoot", missingResDir.toString());
      System.setProperty("jfzr.resource.root", missingResDir.toString());
      check(
          L025ChaosTowerDifficultyGate.validDifficulties().equals(Set.of(4, 109, 1009)),
          "no-arg validDifficulties() must return {4, 109, 1009} when XML is missing");
      check(
          !L025ChaosTowerDifficultyGate.validateSelection(db, charId, 2).allowed(),
          "3-arg validateSelection must reject non-stock tier 2 when XML is missing");
      check(
          L025ChaosTowerDifficultyGate.validateSelection(db, charId, 4).allowed(),
          "3-arg validateSelection must accept stock base tier 4 when XML is missing");
    } finally {
      restoreProperty("jfzr.resourceRoot", savedRoot);
      restoreProperty("jfzr.resource.root", savedRootDot);
    }
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, 0) == 0,
        "failed validations must not write chaos_tower_difficulty");
  }

  private static void testLockedTierBlockedDespiteStageLicense(
      GameContext ctx, P12WaveStateDao dao, Path resDir, int charId) throws Exception {
    Database db = ctx.database();
    // Grant character_stage_license for all difficulties of ChaosTower_Rank
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO character_stage_license(character_id, stage_id, difficulty) VALUES "
              + "(" + charId + ", '" + ChaosTower.ID + "', 'NORMAL'),"
              + "(" + charId + ", '" + ChaosTower.ID + "', 'HARD'),"
              + "(" + charId + ", '" + ChaosTower.ID + "', 'VERY_HARD')");
      try (var rs = st.executeQuery(
          "SELECT COUNT(*) FROM character_stage_license WHERE character_id=" + charId
              + " AND stage_id='" + ChaosTower.ID + "'")) {
        check(rs.next() && rs.getInt(1) == 3,
            "precondition: character_stage_license grants all 3 difficulties on ChaosTower_Rank");
      }
    }
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, "4", 4);

    // Direct entry to locked tier 109 or 1009 must be blocked despite holding stage license
    expectFailure(
        () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 109, new Random(10)),
        IllegalArgumentException.class,
        "locked tier 109 must be rejected despite character_stage_license");
    expectFailure(
        () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 1009, new Random(11)),
        IllegalArgumentException.class,
        "locked tier 1009 must be rejected despite character_stage_license");

    // 陈旧超限选档 1009 在 maxUnlocked=4 时发默认入塔 0/1 必须安全回退至最低合法档 4，绝不放行 1009
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "1009", 1009);
    ChaosTower fallbackZero =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 0, new Random(12));
    check(
        fallbackZero.difficulty() == 4,
        "stale locked persisted tier 1009 must fall back to min tier 4 on requested=0");
    ChaosTower fallbackOne =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 1, new Random(13));
    check(
        fallbackOne.difficulty() == 4,
        "stale locked persisted tier 1009 must fall back to min tier 4 on requested=1");

    // Reset persisted selection back to clean state
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "0", 0);
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0) == 4,
        "rejected entries must not mutate chaos_tower_max_difficulty");
  }

  private static void testPersistedSelectionConsumedOnDefaultEntry(
      Database db, P12WaveStateDao dao, Path resDir, int charId) {
    // Unlock tier 109 and select it through real 0x2438 packet flow
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, "109", 109);
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("l025-select", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(5001);

      check(
          L025ChaosTowerDifficultyGate.validateSelection(db, resDir, charId, 109).allowed(),
          "unlocked tier 109 must pass validateSelection");
      sendSelectDifficulty(db, session, 109);
      check(
          dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, 0) == 109,
          "0x2438 must persist tier 109");

      ChaosTower fromZero =
          L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 0, new Random(20));
      check(fromZero.difficulty() == 109, "requested=0 must resolve to persisted tier 109");
      check(
          Math.abs(fromZero.rule().attack() - 2.0) < 1e-6,
          "tier 109 floor attack multiplier (2.0) must be applied");

      ChaosTower fromOne =
          L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 1, new Random(21));
      check(fromOne.difficulty() == 109, "requested=1 must resolve to persisted tier 109");

      int synced = L025ChaosTowerDifficultyGate.syncSessionDifficulty(session, fromOne);
      check(synced == 109 && session.dungeonDifficulty() == 109,
          "session.dungeonDifficulty must sync to resolved tier 109");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testInvalidInputsRejectedWithoutDirtyState(
      Database db, P12WaveStateDao dao, Path resDir, int charId) {
    int beforeSelected =
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, 0);
    int beforeMax =
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0);

    // Negative, oversized, and non-stock enums must be rejected even when persisted selection exists
    for (int bad : new int[] {Integer.MIN_VALUE, -1, 2, 3, 5, 6, 7, 8, 9, 10, 99999, Integer.MAX_VALUE}) {
      check(
          !L025ChaosTowerDifficultyGate.validateSelection(db, resDir, charId, bad).allowed(),
          "validateSelection must reject invalid tier " + bad);
      expectFailure(
          () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, bad, new Random(30)),
          IllegalArgumentException.class,
          "resolveAndAuthorizeEntry must reject invalid tier " + bad);
    }

    // 非默认显式非法值绝不触发回退，且校验失败不得污染数据库状态
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, 0) == beforeSelected,
        "invalid inputs must never mutate chaos_tower_difficulty");
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0) == beforeMax,
        "invalid inputs must never mutate chaos_tower_max_difficulty");
  }

  private static void testNewCharacterDefaultEntryFallsBackToMinTier(
      Database db, P12WaveStateDao dao, Path resDir, int charId) {
    // 新角色未选档（persistedSelection == 0）且默认上限为 4
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "0", 0);
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, "4", 4);

    ChaosTower fromZero =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 0, new Random(50));
    check(
        fromZero.difficulty() == 4,
        "新角色发送 requested=0 必须回退并授权原版最低合法档 4，实际=" + fromZero.difficulty());
    check(
        Math.abs(fromZero.rule().attack() - 1.0) < 1e-6,
        "新角色回退档位 4 必须应用 1.0 攻击倍率");

    ChaosTower fromOne =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 1, new Random(51));
    check(
        fromOne.difficulty() == 4,
        "新角色发送 requested=1 必须回退并授权原版最低合法档 4，实际=" + fromOne.difficulty());
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0) == 4,
        "新角色默认入塔不得篡改 chaos_tower_max_difficulty");
  }

  private static void testDowngradedCharacterDefaultEntryFallsBackToMinTier(
      Database db, P12WaveStateDao dao, Path resDir, int charId) {
    // 降档角色：历史选档为 109，但当前最大解锁档已重置为 4
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, "4", 4);
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "109", 109);

    ChaosTower fromZero =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 0, new Random(60));
    check(
        fromZero.difficulty() == 4,
        "降档角色发送默认请求 0 必须安全回退至 4，实际=" + fromZero.difficulty());

    ChaosTower fromOne =
        L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 1, new Random(61));
    check(
        fromOne.difficulty() == 4,
        "降档角色发送默认请求 1 必须安全回退至 4，实际=" + fromOne.difficulty());

    // 显式请求未解锁的 109 仍必须被拒绝且不污染数据库状态
    expectFailure(
        () -> L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(db, resDir, charId, 109, new Random(62)),
        IllegalArgumentException.class,
        "降档角色显式请求未解锁档位 109 必须被拒绝");
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, 0) == 109,
        "显式拒绝不得篡改原有 chaos_tower_difficulty");
    check(
        dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0) == 4,
        "显式拒绝不得篡改原有 chaos_tower_max_difficulty");

    // 清理选档恢复默认状态
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "0", 0);
  }

  private static void testResolvedDifficultyConsistentWithSettlement(
      GameContext ctx, P12WaveStateDao dao, Path resDir, int charId) throws Exception {
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, "109", 109);
    dao.upsertProgressionState(charId, L025ChaosTowerDifficultyGate.STATE_KEY_SELECTED, "109", 109);

    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("l025-settle", channel, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(6001);
      session.currentStage(ChaosTower.ID);
      session.dungeonRunId("l025-run-109");
      session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 8_000L);
      // Simulate raw default difficulty 0 from 0xD20F before gate sync
      session.dungeonDifficulty(0);

      ChaosTower tower =
          L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(
              ctx.database(), resDir, charId, 0, new Random(40));
      L025ChaosTowerDifficultyGate.syncSessionDifficulty(session, tower);
      check(
          tower.difficulty() == 109 && session.dungeonDifficulty() == 109,
          "tower and session difficulty must match at 109");

      advanceToLastFloor(tower);
      var combat = session.stageRoom().combat();
      var settlementField = combat.getClass().getDeclaredField("settlement");
      settlementField.setAccessible(true);
      Object settlement = settlementField.get(combat);
      var publish = settlement.getClass().getDeclaredMethod("publish");
      publish.setAccessible(true);
      publish.invoke(settlement);

      tower.prepareSettlement(ctx, session);

      // Clearing tier 109 must unlock stock tier 1009 and record HARD in stage_settlement_run
      check(
          dao.loadProgressionLevel(charId, L025ChaosTowerDifficultyGate.STATE_KEY_MAX_UNLOCKED, 0) == 1009,
          "clearing tier 109 must unlock tier 1009");
      try (Connection conn = ctx.database().open();
          Statement st = conn.createStatement();
          var rs = st.executeQuery(
              "SELECT stage_id, difficulty FROM stage_settlement_run WHERE character_id=" + charId
                  + " AND run_id='l025-run-109'")) {
        check(rs.next(), "stage_settlement_run row must exist for l025-run-109");
        check(ChaosTower.ID.equals(rs.getString(1)), "settlement stage_id must be ChaosTower_Rank");
        check("HARD".equals(rs.getString(2)),
            "settlement run must record difficulty=HARD matching synced tier 109, got " + rs.getString(2));
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void sendSelectDifficulty(Database db, Session session, int difficulty) {
    byte[] body = new PacketWriter().u32(difficulty).toByteArray();
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, body), p -> {});
    check(handled, "OP_SELECT_CHAOS_DIFFICULTY must be dispatched");
  }

  private static void advanceToLastFloor(ChaosTower tower) throws Exception {
    var indexField = ChaosTower.class.getDeclaredField("index");
    indexField.setAccessible(true);
    indexField.setInt(tower, 19);
  }

  private static void expectFailure(
      Runnable action, Class<? extends Throwable> expectedType, String message) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          message + " (expected " + expectedType.getSimpleName() + ", got " + caught + ")", caught);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void seedStockResources(Path resDir) throws Exception {
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(resDir.resolve("Common/Database/Stage"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));

    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("Npc.xml"), "<Root/>");
    Path repoMinimal = Path.of("../resource-minimal").toAbsolutePath().normalize();
    if (!Files.isDirectory(repoMinimal)) {
      repoMinimal = Path.of("resource-minimal").toAbsolutePath().normalize();
    }
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/NpcStatus.lua"),
        formulaDir.resolve("NpcStatus.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/RequiredValueTable.lua"),
        formulaDir.resolve("RequiredValueTable.lua"));
    Files.copy(
        repoMinimal.resolve("Common/Script/Formula/ScoreFomula.lua"),
        formulaDir.resolve("ScoreFomula.lua"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    Files.writeString(
        buffDir.resolve("StageBuff.xml"),
        "<Root><StageBuff><item><Id value=\"BUFF_VALID_ATK\"/><StateId value=\"Buff_SetStatusDelta\"/>"
            + "<StatusDeltaInfoId value=\"\"/><Levels><item><Level value=\"1\"/><Params>"
            + "<item><key value=\"StatusId\"/><value value=\"AttackPower\"/></item>"
            + "<item><key value=\"StatusDeltaValue\"/><value value=\"250\"/></item>"
            + "</Params></item></Levels></item></StageBuff></Root>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root><StatusDeltaInfo/></Root>");

    int[] tiers = {4, 109, 1009};
    double[] mults = {1.0, 2.0, 3.0};
    StringBuilder floorInfos = new StringBuilder();
    for (int i = 0; i < tiers.length; i++) {
      floorInfos.append("<item><key value=\"").append(tiers[i]).append("\"/><value>");
      for (int f = 1; f <= 20; f++) {
        floorInfos
            .append("<item><key value=\"")
            .append(f)
            .append("\"/><value><NpcStatusBonus>")
            .append("<item><key value=\"AttackPower\"/><value value=\"")
            .append(mults[i])
            .append("\"/></item>")
            .append("<item><key value=\"MaxHp\"/><value value=\"")
            .append(mults[i])
            .append("\"/></item>")
            .append("</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
      }
      floorInfos.append("</value></item>");
    }

    String xml =
        "<Root><ChaosTowerInfo>"
            + "<StageId value=\"" + ChaosTower.ID + "\"/>"
            + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
            + "<CandidateStageInfos><item><key value=\"" + TEMPLATE_STAGE
            + "\"/><value value=\"" + TEMPLATE_SECTOR + "\"/></item></CandidateStageInfos>"
            + "<FloorInfos>" + floorInfos + "</FloorInfos>"
            + "<RewardTable><item><key value=\"R1\"/><value>"
            + "<item><key value=\"TowerRewardItem\"/><value value=\"2\"/></item>"
            + "</value></item></RewardTable>"
            + "<SelectBuffListOnFloor><item><key value=\"1\"/><value>"
            + "<item value=\"BUFF_VALID_ATK\"/></value></item></SelectBuffListOnFloor>"
            + "<BuffTable><item><BuffId value=\"BUFF_VALID_ATK\"/><Level value=\"1\"/>"
            + "<ConditionFunc value=\"\"/><StartTime value=\"0\"/><Duration value=\"-1\"/></item>"
            + "</BuffTable></ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT, "
              + "Enable TEXT, EnterLevels TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector (row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
              + "_parent_row_id TEXT, Id TEXT, SectorCenterPosition TEXT, SectorRebirthPosition TEXT, "
              + "OverrideQuickServiceNpcPosition TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS PopInfo (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, NpcId TEXT, "
              + "Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS WarpGate (row_id INTEGER PRIMARY KEY, _ordinal INTEGER, "
              + "_parent_table TEXT, _parent_type TEXT, _parent_row_id TEXT, Id TEXT, "
              + "Position TEXT, Direction TEXT, Radius TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Npc (row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
              + "Rank TEXT, Level TEXT, DeltaLevel TEXT, RaceId TEXT, src_file TEXT, "
              + "Unhitable TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT, _parent_type TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS NamedNpc (row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "BaseNpcId TEXT, Rank TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS RaceInfo (row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_default (npc_id TEXT PRIMARY KEY, "
              + "absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS npc_vital_race (race_id TEXT PRIMARY KEY, hp_rate REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
              + "ItemLevel TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip (account_id INTEGER PRIMARY KEY, "
              + "membership_expire TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id,Id,Type,Enable,EnterLevels) VALUES "
              + "(1,'" + TEMPLATE_STAGE + "','STAGE','true','(1,70)'),"
              + "(2,'" + ChaosTower.ID + "','STAGE','true','(1,70)')");
      st.execute(
          "INSERT OR REPLACE INTO Sector(row_id,_parent_table,_parent_row_id,Id,"
              + "SectorCenterPosition,SectorRebirthPosition) VALUES "
              + "(10,'StageInfo','1','" + TEMPLATE_SECTOR + "','(0,0,0)','(0,0,0)')");
      st.execute(
          "INSERT OR REPLACE INTO PopInfo(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,NpcId,Position,Direction,LocationId,TeamId) "
              + "VALUES (100,0,'Sector','Apple::Sdb::Sector','10','TestMob_01',"
              + "'(10,0,10)','(0,0,1)','','MONSTER')");
      st.execute(
          "INSERT OR REPLACE INTO WarpGate(row_id,_ordinal,_parent_table,_parent_type,"
              + "_parent_row_id,Id,Position,Direction,Radius) "
              + "VALUES (200,0,'Sector','Apple::Sdb::Sector','10','Gate1','(20,0,20)','(0,0,1)','5')");
      st.execute(
          "INSERT OR REPLACE INTO Npc(row_id,Id,ClassType,Rank,Level,DeltaLevel,RaceId,"
              + "src_file,Unhitable,Ignorable,AiScript,HpGaugeLine,_parent_type) "
              + "VALUES (1,'TestMob_01','WARRIOR','NORMAL','60','0','HUMAN','Npc.xml','0','false','AI_Test','1','')");
      st.execute(
          "INSERT OR REPLACE INTO npc_vital_default(npc_id,absolute_hp,hp_rate,little_hp) "
              + "VALUES ('TestMob_01',1000.0,1.0,0)");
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
          "CREATE TABLE IF NOT EXISTS character_stage_license ("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, "
              + "PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute(
          "INSERT OR REPLACE INTO stage_difficulty_enum(wire_value,name) VALUES "
              + "(4,'NORMAL'),(109,'HARD'),(1009,'VERY_HARD')");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,Grade,ItemLevel) "
              + "VALUES (1,'TowerRewardItem','RARE','60')");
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
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
