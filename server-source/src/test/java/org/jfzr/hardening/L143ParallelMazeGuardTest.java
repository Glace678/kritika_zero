// 【模块职责】硬化验证平行迷宫入场校验重载与资源事务分支 Route 透传契约。
// 【上游入口与下游输出】独立 main 入口直接覆盖 ParallelMazeRules.verifyEntry 与 StageEntryResourceTxn.execute。
// 【线程模型与不变量】仅使用临时 SQLite 与合成双分支资源，测试结束清理目录，不触碰生产库或锁外文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更迷宫入场规则或分支校验后复跑本测试，不得放宽任何拒绝断言。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;

public final class L143ParallelMazeGuardTest {
  private static final String MAZE_STAGE = "TestStageMaze";
  private static final String NORMAL_STAGE = "TestStageNormal";
  private static final String BRANCH_A = "BranchStageA";
  private static final String BRANCH_B = "BranchStageB";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";

  private L143ParallelMazeGuardTest() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    StageReferences.Maze syntheticMaze = buildSyntheticMaze();
    testUnlockStepEnforcement(syntheticMaze);
    testExplicitRejectionOfAffixAndIntrusion(syntheticMaze);
    testNullAndMismatchedMazeDefaultDeny(syntheticMaze);
    testDynamicBranchVerificationAndRoutePassthrough();
    System.out.println("L143_PARALLEL_MAZE_GUARD_TEST OK");
  }

  private static StageReferences.Maze buildSyntheticMaze() {
    var step1 = new ParallelMazeRules.Step(
        10, 100, "", 0L, 100L, Map.of(TICKET_ID, 1), Map.of());
    var step2 = new ParallelMazeRules.Step(
        30, 200, "", 5000L, 200L, Map.of(TICKET_ID, 1), Map.of());
    var step5 = new ParallelMazeRules.Step(
        70, 500, "", 9_999_999L, 500L, Map.of(TICKET_ID, 2), Map.of());
    var rank = new ParallelMazeRules.Rank(
        "NORMAL", 1, 100, new ParallelMazeRules.Range(0, 0), 0.0, "B1", null, Map.of());
    var rules = new ParallelMazeRules(
        Map.of(1, step1, 2, step2, 5, step5),
        Map.of(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 10), 1)),
        Map.of("NORMAL", rank),
        new ParallelMazeRules.Range(1, 2),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        List.of(),
        0.5,
        1,
        1,
        1,
        1,
        10);
    var branchA = new StageReferences.Branch(BRANCH_A, "SectorBoss", List.of("Sector01"), Set.of());
    var branchB = new StageReferences.Branch(BRANCH_B, "SectorBoss", List.of("Sector01"), Set.of());
    return new StageReferences.Maze(
        MAZE_STAGE, 600, 100, List.of(branchA, branchB), Set.of(1, 2, 5), rules);
  }

  private static void testUnlockStepEnforcement(StageReferences.Maze maze) {
    var skipAttempt = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 1, 2, 0, false, 10_000L);
    check(!skipAttempt.allowed(), "超过最高解锁层请求必须被拒绝");

    var zeroUnlocked = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 0, 1, 0, false, 10_000L);
    check(!zeroUnlocked.allowed(), "maxUnlockedStep < 1 时必须拒绝迷宫入场");

    var negativeUnlocked = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, -3, 1, 0, false, 10_000L);
    check(!negativeUnlocked.allowed(), "负值 maxUnlockedStep 必须拒绝迷宫入场");

    var lowDps = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 5, 5, 0, false, 1000L);
    check(!lowDps.allowed(), "已解锁但战力不足仍必须拒绝");

    var valid = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 2, 2, 0, false, 5000L);
    check(valid.allowed() && valid.verifiedStep() == 2 && valid.step() != null,
        "已解锁且战力达标的合法迷宫层应放行");
    check(valid.verifiedAffixLevel() == 0 && !valid.verifiedIntrusionItem(),
        "合法入场返回的词缀与入侵标记应保持 0/false");
  }

  private static void testExplicitRejectionOfAffixAndIntrusion(StageReferences.Maze maze) {
    // 8 参权威重载：迷宫与非迷宫场景均显式拒绝正词缀、负词缀与入侵道具
    check(!ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 5, 1, 1, false, 10_000L).allowed(),
        "8参迷宫正词缀等级必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 5, 1, -1, false, 10_000L).allowed(),
        "8参迷宫负词缀等级必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 5, 1, 0, true, 10_000L).allowed(),
        "8参迷宫入侵道具参数必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, false, 5, 0, 3, false, 0L).allowed(),
        "8参非迷宫正词缀等级必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, false, 5, 0, 0, true, 0L).allowed(),
        "8参非迷宫入侵道具参数必须显式拒绝");

    // 6 参兼容重载：同样显式拒绝非零词缀与入侵道具，仅非迷宫且参数全 0 时放行
    check(!ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, 1, 2, false, 10_000L).allowed(),
        "6参迷宫正词缀等级必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, 1, 0, true, 10_000L).allowed(),
        "6参迷宫入侵道具参数必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, 0, 2, false, 0L).allowed(),
        "6参非迷宫正词缀等级必须显式拒绝");
    check(!ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, 0, 0, true, 0L).allowed(),
        "6参非迷宫入侵道具参数必须显式拒绝");

    var legacyNonMaze = ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, 0, 0, false, 0L);
    check(legacyNonMaze.allowed() && legacyNonMaze.step() == null && legacyNonMaze.verifiedStep() == 0,
        "6参明确非迷宫且参数全0时应放行");
    var legacyMaze = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, 1, 0, false, 10_000L);
    check(legacyMaze.allowed() && legacyMaze.verifiedStep() == 1,
        "6参兼容重载合法迷宫请求应保持编译与基础放行兼容");
  }

  private static void testNullAndMismatchedMazeDefaultDeny(StageReferences.Maze maze) {
    var nullExpectedStep0 = ParallelMazeRules.verifyEntry(null, MAZE_STAGE, true, 5, 0, 0, false, 0L);
    check(!nullExpectedStep0.allowed(), "迷宫目标图配置为空且请求0层时必须默认拒绝");

    var nullExpectedStep1 = ParallelMazeRules.verifyEntry(null, MAZE_STAGE, true, 5, 1, 0, false, 10_000L);
    check(!nullExpectedStep1.allowed(), "迷宫目标图配置为空且请求正层时必须默认拒绝");

    var mismatchExpected = ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, true, 5, 0, 0, false, 0L);
    check(!mismatchExpected.allowed(), "预期迷宫但 stageId 与配置不匹配时必须拒绝");

    var nullNonMazeStep1 = ParallelMazeRules.verifyEntry(null, NORMAL_STAGE, false, 0, 1, 0, false, 0L);
    check(!nullNonMazeStep1.allowed(), "非迷宫且配置为空但请求非0层时必须拒绝");

    var nullNonMazeClean = ParallelMazeRules.verifyEntry(null, NORMAL_STAGE, false, 0, 0, 0, false, 0L);
    check(nullNonMazeClean.allowed(), "明确非迷宫且参数全0时即使迷宫配置为空仍可放行");
  }

  private static void testDynamicBranchVerificationAndRoutePassthrough() throws Exception {
    Path tempRoot = Files.createTempDirectory("l143-maze-guard-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareDatabase(dbPath);
      Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 1, 0));
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(resRoot.toString());
      StageInfoDao stageInfos = new StageInfoDao(db, view);
      StageReferences.Maze maze = stageInfos.catalog().references().maze();
      check(maze != null && maze.branches().size() == 2, "测试固件必须加载 2 个迷宫分支");

      var validCheck = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 2, 1, 0, false, 10_000L);
      check(validCheck.allowed(), "固件迷宫1层校验应通过");

      // 1. 兼容 13 参构造器默认校验分支 0 并透传 Route
      var defaultReq = new StageEntryResourceTxn.Request(
          1L, MAZE_STAGE, "NORMAL", "Village01", null, LocalDate.of(2026, 12, 30),
          0, null, 0, null, resRoot.toString(), maze, validCheck);
      StageEntryResourceTxn.Outcome out0 = StageEntryResourceTxn.execute(db, stageInfos, defaultReq);
      check(out0 != null && out0.mazeRoute() != null, "默认分支 0 事务成功后必须透传非空 Route");
      check(BRANCH_A.equals(out0.mazeRoute().stage()),
          "默认分支 0 应指向 BranchStageA，实际=" + out0.mazeRoute().stage());
      check(out0.mazeRoute().step() == 1, "透传 Route.step 必须等于 verifiedStep");
      check(TICKET_ID.equals(out0.ticketId()) && out0.usedPlayCountTicket(), "应扣减迷宫门票");

      // 2. 14 参构造器显式指定分支 1，校验并透传分支 1 Route
      var branch1Req = new StageEntryResourceTxn.Request(
          1L, MAZE_STAGE, "NORMAL", "Village01", null, LocalDate.of(2026, 12, 30),
          0, null, 0, null, resRoot.toString(), maze, validCheck, 1);
      StageEntryResourceTxn.Outcome out1 = StageEntryResourceTxn.execute(db, stageInfos, branch1Req);
      check(out1 != null && out1.mazeRoute() != null, "分支 1 事务成功后必须透传非空 Route");
      check(BRANCH_B.equals(out1.mazeRoute().stage()),
          "分支 1 应指向 BranchStageB，实际=" + out1.mazeRoute().stage());
      check(out1.mazeRoute().step() == 1, "分支 1 透传 Route.step 必须等于 verifiedStep");

      // 3. 越界分支索引必须拒绝且回滚（金币与门票不扣减）
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long ticketBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE character_id=1");
      var negBranchReq = new StageEntryResourceTxn.Request(
          1L, MAZE_STAGE, "NORMAL", "Village01", null, LocalDate.of(2026, 12, 30),
          0, null, 0, null, resRoot.toString(), maze, validCheck, -1);
      var overflowBranchReq = new StageEntryResourceTxn.Request(
          1L, MAZE_STAGE, "NORMAL", "Village01", null, LocalDate.of(2026, 12, 30),
          0, null, 0, null, resRoot.toString(), maze, validCheck, 2);
      check(StageEntryResourceTxn.execute(db, stageInfos, negBranchReq) == null,
          "负值 branchIndex 必须被事务拒绝");
      check(StageEntryResourceTxn.execute(db, stageInfos, overflowBranchReq) == null,
          "越界 branchIndex 必须被事务拒绝");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "越界分支拒绝后不得扣减金币");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE character_id=1") == ticketBefore,
          "越界分支拒绝后不得扣减门票");

      // 4. 兼容 6 参 Outcome 构造器保持 mazeRoute == null
      var legacyOutcome = new StageEntryResourceTxn.Outcome(false, false, 0, "", false, false);
      check(legacyOutcome.mazeRoute() == null, "6参兼容 Outcome 构造器应默认 mazeRoute 为 null");

      // 5. 迷宫关卡与非迷宫 EntryCheck 交叉拒止与整笔回滚验证
      testMazeStageCrossCheckGuards(db, stageInfos, resRoot, maze, validCheck);
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testMazeStageCrossCheckGuards(
      Database db,
      StageInfoDao stageInfos,
      Path resRoot,
      StageReferences.Maze maze,
      ParallelMazeRules.EntryCheck validCheck)
      throws Exception {
    LocalDate day = LocalDate.of(2026, 12, 30);
    var vip = new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
    var nonMazeCheck =
        ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, false, 0, 0, 0, false, 0L);
    check(nonMazeCheck.allowed() && nonMazeCheck.step() == null, "非迷宫 EntryCheck 应为 allowed=true, step=null");

    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long ticketBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE character_id=1");
    long dailyBefore = queryLong(db, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1");
    long fatigueBefore = queryLong(db, "SELECT COALESCE(MAX(base_spent), 0) FROM character_fatigue WHERE character_id=1");

    // 5a. 迷宫关卡传入 allowed=true, step=null 必须被拒并完整回滚疲劳、日限与金币/门票
    var forgedNonMazeForMazeStage = new StageEntryResourceTxn.Request(
        1L, MAZE_STAGE, "NORMAL", "Village01", null, day,
        5, vip, 3, null, resRoot.toString(), maze, nonMazeCheck);
    assertRejectedWithFullRollback(
        db, stageInfos, forgedNonMazeForMazeStage,
        goldBefore, ticketBefore, dailyBefore, fatigueBefore, "迷宫关卡传入 step=null");

    // 5b. 普通非迷宫关卡错配迷宫 Step（step != null）必须被拒并完整回滚
    var mismatchedMazeStepForNormalStage = new StageEntryResourceTxn.Request(
        1L, NORMAL_STAGE, "NORMAL", "Village01", null, day,
        5, vip, 3, null, resRoot.toString(), maze, validCheck);
    assertRejectedWithFullRollback(
        db, stageInfos, mismatchedMazeStepForNormalStage,
        goldBefore, ticketBefore, dailyBefore, fatigueBefore, "非迷宫关卡错配迷宫 step!=null");

    // 5c. maze 为 null 却传入迷宫 Step（step != null）必须被拒并完整回滚
    var nullMazeWithStep = new StageEntryResourceTxn.Request(
        1L, MAZE_STAGE, "NORMAL", "Village01", null, day,
        5, vip, 3, null, resRoot.toString(), null, validCheck);
    assertRejectedWithFullRollback(
        db, stageInfos, nullMazeWithStep,
        goldBefore, ticketBefore, dailyBefore, fatigueBefore, "maze=null 且 step!=null");

    // 5d. 普通非迷宫关卡传入 step=null 应正常放行，不扣迷宫金币/门票，正常记录日限与疲劳
    var normalReq = new StageEntryResourceTxn.Request(
        1L, NORMAL_STAGE, "NORMAL", "Village01", null, day,
        5, vip, 3, null, resRoot.toString(), maze, nonMazeCheck);
    StageEntryResourceTxn.Outcome normalOut = StageEntryResourceTxn.execute(db, stageInfos, normalReq);
    check(normalOut != null, "普通非迷宫关卡传入 step=null 应正常放行");
    check(normalOut.mazeRoute() == null && normalOut.ticketId().isEmpty() && !normalOut.usedPlayCountTicket(),
        "普通非迷宫关卡不得产生迷宫 Route 或扣减迷宫门票");
    check(normalOut.entryRecorded() && normalOut.remainingDailyCount() == 2,
        "普通非迷宫关卡应正常记录日限次数");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "普通非迷宫关卡不得扣减迷宫金币");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE character_id=1") == ticketBefore,
        "普通非迷宫关卡不得扣减迷宫门票");
    check(queryLong(db, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == dailyBefore + 1,
        "普通非迷宫关卡应提交 1 条日限入场记录");
    check(queryLong(db, "SELECT COALESCE(MAX(base_spent), 0) FROM character_fatigue WHERE character_id=1") == fatigueBefore + 5,
        "普通非迷宫关卡应提交疲劳扣减");
  }

  private static void assertRejectedWithFullRollback(
      Database db,
      StageInfoDao stageInfos,
      StageEntryResourceTxn.Request req,
      long goldBefore,
      long ticketBefore,
      long dailyBefore,
      long fatigueBefore,
      String label)
      throws Exception {
    var beforeCommitCalls = new AtomicInteger();
    StageEntryResourceTxn.Outcome out =
        StageEntryResourceTxn.execute(db, stageInfos, req, (conn, recorded) -> beforeCommitCalls.incrementAndGet());
    check(out == null, label + " 必须被事务拒绝");
    check(beforeCommitCalls.get() == 0, label + " 拒绝时不得触发 beforeCommit");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        label + " 拒绝后金币不得变化");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE character_id=1") == ticketBefore,
        label + " 拒绝后门票不得变化");
    check(queryLong(db, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == dailyBefore,
        label + " 拒绝后日限入场记录必须完全回滚");
    check(queryLong(db, "SELECT COALESCE(MAX(base_spent), 0) FROM character_fatigue WHERE character_id=1") == fatigueBefore,
        label + " 拒绝后疲劳扣减必须完全回滚");
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(stageDir.resolve(BRANCH_A + ".xml"), minimalStageXml(BRANCH_A, "a.sec", "ab.sec"));
    Files.writeString(stageDir.resolve(BRANCH_B + ".xml"), minimalStageXml(BRANCH_B, "b.sec", "bb.sec"));
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), twoBranchMazeXml());
  }

  private static String minimalStageXml(String stageId, String sectorPath, String bossPath) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="%s"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="%s"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="%s"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """.formatted(stageId, sectorPath, bossPath);
  }

  private static String twoBranchMazeXml() {
    return """
        <allm><ParallelMazeInfo>
          <StageId value="TestStageMaze"/>
          <StageClearLimitMinutes value="10"/>
          <BossSectorOpenPoint value="100"/>
          <NpcPopValueRange value="(1, 2)"/>
          <NpcPopCountPerSector value="(1, 2)"/>
          <NpcPopCombineRadius value="5.0"/>
          <TimeOverRewardRate value="0.5"/>
          <DefaultClearStep value="1"/>
          <BonusStepCount value="1"/>
          <AbilityInfo><WithinTimeLimitClearPoint value="1"/><TimeoutClearPoint value="1"/><MaxPointLimit value="10"/></AbilityInfo>
          <SpecialBuffIds/>
          <StepInfos>
            <item><key value="1"/><value>
              <NpcLevel value="10"/><StageClearExp value="100"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="2"/><value>
              <NpcLevel value="30"/><StageClearExp value="200"/><BossItemBundleId value=""/>
              <RequiredDPS value="5000"/><EntranceFee value="200"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 10)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="B1"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="BranchStageA"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
            <item><StageId value="BranchStageB"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
          </CandidateStageInfos>
        </ParallelMazeInfo></allm>
        """;
  }

  private static void prepareDatabase(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT)");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT)");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute(
          "CREATE TABLE vip_fatigue_rule("
              + "vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute(
          "CREATE TABLE character_fatigue("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL,"
              + " base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT,"
              + " origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
              + " entered_at TEXT NOT NULL)");

      seedBranchStage(st, 1, BRANCH_A, 10, "a.sec", "ab.sec");
      seedBranchStage(st, 2, BRANCH_B, 20, "b.sec", "bb.sec");
      st.execute("INSERT INTO game_character(id, gold) VALUES(1, 1000)");
      st.execute(
          "INSERT INTO character_inventory(character_id, item_id, stack_count, equipped)"
              + " VALUES(1, '" + TICKET_ID + "', 5, 0)");
    }
  }

  private static void seedBranchStage(
      Statement st, int stageRowId, String stageId, int baseSectorId, String secPath, String bossPath)
      throws Exception {
    st.execute("INSERT INTO StageInfo(row_id, Id, StageType) VALUES(" + stageRowId + ", '" + stageId + "', 'STAGE')");
    st.execute(
        "INSERT INTO Sector(row_id, _parent_table, _parent_row_id, _ordinal, Id, StartingPosition, SectorPath)"
            + " VALUES(" + baseSectorId + ", 'StageInfo', '" + stageRowId + "', '0', 'Sector01', '(0, 0, 0)', '"
            + secPath + "')");
    st.execute(
        "INSERT INTO Sector(row_id, _parent_table, _parent_row_id, _ordinal, Id, StartingPosition, SectorPath)"
            + " VALUES(" + (baseSectorId + 1) + ", 'StageInfo', '" + stageRowId + "', '1', 'SectorBoss', '(0, 0, 0)', '"
            + bossPath + "')");
    st.execute(
        "INSERT INTO PopInfo(row_id, _parent_table, _parent_row_id, _parent_type, _ordinal, NpcId, Position,"
            + " Direction, DefaultActionId, LocationId, TeamId)"
            + " VALUES(" + (baseSectorId * 10) + ", 'Sector', '" + baseSectorId
            + "', 'Apple::Sdb::Sector', '0', 'Mob01', '(0, 0, 0)', '(0, 0, 1)', '', 'Loc1', 'Enemy')");
    st.execute(
        "INSERT INTO PopInfo(row_id, _parent_table, _parent_row_id, _parent_type, _ordinal, NpcId, Position,"
            + " Direction, DefaultActionId, LocationId, TeamId)"
            + " VALUES(" + (baseSectorId * 10 + 1) + ", 'Sector', '" + (baseSectorId + 1)
            + "', 'Apple::Sdb::Sector', '0', 'Mob01', '(0, 0, 0)', '(0, 0, 1)', '', 'Loc1', 'Enemy')");
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
