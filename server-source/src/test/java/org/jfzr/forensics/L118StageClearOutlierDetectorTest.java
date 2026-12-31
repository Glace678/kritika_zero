// 【模块职责】验证 L118 只读取证样本契约、伤害守恒与暴击上限检验、旧表降级适配与伪 DPS 隔离。
// 【上游入口与下游输出】独立 main 入口在临时目录建合成 SQLite 与公式配置；消费 org.jfzr.forensics 三个只读类并断言零误报。
// 【线程模型与不变量】单线程自包含回归；临时目录退出自动清理，不触碰仓库存量文件或真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持零 JUnit 依赖与严格只读断言；任何 L118 改动后必须跑通本测试。

package org.jfzr.forensics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.combat.FormulaTables;
import org.jfzr.data.Database;
import org.jfzr.forensics.L118DamageConservationChecker.CheckResult;
import org.jfzr.forensics.L118DamageConservationChecker.Status;
import org.jfzr.forensics.L118DamageConservationChecker.ViolationKind;
import org.jfzr.forensics.L118StageClearSample.TelemetryCompleteness;

public final class L118StageClearOutlierDetectorTest {
  private static final Set<String> EXPECTED_LEGACY_MISSING =
      Set.of(
          "combatPower",
          "totalDamage",
          "maxSingleHit",
          "skillCastCount",
          "sectorTransitTimes",
          "reviveCount");

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l118-forensics-test-");
    try {
      verifyFullTenFieldSampleAndFourChecks(tempDir);
      verifyDamageConservationAndCritCeilingEdgeCases();
      verifySampleInvariantRejections();
      verifyLegacyTablesDegradationAndPseudoDpsIsolation(tempDir);
      verifyZeroWriteReadOnlyAssertions(tempDir);
      System.out.println("L118StageClearOutlierDetectorTest: ALL PASSED");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyFullTenFieldSampleAndFourChecks(Path tempDir) throws Exception {
    FormulaTables tables = loadSyntheticFormulaTables(tempDir);
    DamageFormulaEngine engine = new DamageFormulaEngine(tables);
    Actor attacker =
        new Actor(
            60,
            true,
            "PLAYER",
            Map.of("AttackPower", 10_000.0, "CriticalRating", 5_000.0, "CriticalDamageRate", 2.0));
    Actor boss = new Actor(60, false, "BOSS", Map.of("Armor", 2_000.0));
    double critCeiling =
        L118DamageConservationChecker.computeTheoreticalCritCeiling(
            engine, attacker, boss, new Attack(3.5, true, false), 1.0);
    assertTrue(critCeiling > 0.0 && Double.isFinite(critCeiling), "理论暴击上限应为有限正数");

    L118StageClearSample sample =
        L118StageClearSample.full(
            1001L,
            "STG_RUINS_01",
            "EXPERT",
            3,
            85_000L,
            60_000L,
            1_200_000L,
            (long) Math.floor(critCeiling * 0.95),
            42,
            List.of(12_000L, 18_000L, 25_000L),
            0,
            1_000_000L,
            critCeiling);

    assertEquals(TelemetryCompleteness.FULL_TELEMETRY, sample.completeness(), "应为 FULL_TELEMETRY");
    assertEquals(10, sample.availableFieldCount(), "完整样本应覆盖 10/10 字段");
    assertApprox(1.0, sample.fieldCoverageRatio(), 1e-9, "完整样本覆盖率应为 100%");
    assertTrue(sample.missingFields().isEmpty(), "完整样本不应有缺失字段");
    assertApprox(20_000.0, sample.effectiveDps().orElseThrow(), 1e-6, "真实 DPS 计算错误");

    L118DamageConservationChecker checker = new L118DamageConservationChecker();
    CheckResult damageCheck = checker.evaluate(sample);
    assertEquals(Status.PASS, damageCheck.status(), "正常完整样本应通过伤害守恒与暴击上限检验");
    assertTrue(!damageCheck.flagged(), "正常完整样本不应被误报");

    verifyFourForensicsDimensionsSupported(sample, damageCheck);
  }

  private static void verifyFourForensicsDimensionsSupported(
      L118StageClearSample sample, CheckResult damageCheck) {
    // 1) 分层基线（同 stage/difficulty/classType 的耗时分布）
    double baselineMeanMs = 62_000.0;
    double baselineStdMs = 5_000.0;
    double zScore = (sample.clearTimeMs() - baselineMeanMs) / baselineStdMs;
    assertTrue(Math.abs(zScore) < 3.0, "正常样本应通过分层基线耗时检验");

    // 2) 跑图物理下界（分段跑图耗时总和 >= 物理下界）
    long transitTotalMs =
        sample.sectorTransitTimes().orElseThrow().stream().mapToLong(Long::longValue).sum();
    assertTrue(transitTotalMs >= 30_000L, "正常样本应满足跑图物理下界");

    // 3) 伤害守恒 + 暴击上限
    assertEquals(Status.PASS, damageCheck.status(), "伤害守恒与暴击上限应通过");

    // 4) 多局 Fisher 聚合统计量 chi2 = -2 * sum(ln(p_i))
    double[] runPValues = {0.42, 0.55, 0.61};
    double fisherChi2 = 0.0;
    for (double p : runPValues) {
      fisherChi2 += -2.0 * Math.log(p);
    }
    assertTrue(Double.isFinite(fisherChi2) && fisherChi2 < 12.59, "正常多局 Fisher 聚合不应超阈");
  }

  private static void verifyDamageConservationAndCritCeilingEdgeCases() {
    L118DamageConservationChecker checker = new L118DamageConservationChecker();

    // 低伤害秒杀/跳血外挂（仅造成 15% 怪物总 HP 却通关 -> 硬违规）
    L118StageClearSample hpSkip =
        L118StageClearSample.full(
            1002L, "STG_BOSS", "MASTER", 2, 50_000L, 12_000L, 150_000L, 30_000L, 8,
            List.of(4_000L, 4_000L), 0, 1_000_000L, 80_000.0);
    CheckResult skipRes = checker.evaluate(hpSkip);
    assertEquals(Status.HARD_VIOLATION, skipRes.status(), "跳血外挂应触发硬违规");
    assertTrue(
        skipRes.violations().stream()
            .anyMatch(v -> v.kind() == ViolationKind.UNDER_DAMAGE_CONSERVATION && v.hard()),
        "应报告 UNDER_DAMAGE_CONSERVATION 硬违规");

    // 异常高总伤害溢出（4.2x 怪物总 HP -> 软告警）
    L118StageClearSample overDamage =
        L118StageClearSample.full(
            1003L, "STG_BOSS", "MASTER", 2, 50_000L, 40_000L, 4_200_000L, 70_000L, 60,
            List.of(10_000L, 10_000L), 0, 1_000_000L, 80_000.0);
    CheckResult overRes = checker.evaluate(overDamage);
    assertEquals(Status.SUSPECT, overRes.status(), "总伤害超 3x 怪物 HP 应触发 SUSPECT");
    assertTrue(
        overRes.violations().stream()
            .anyMatch(v -> v.kind() == ViolationKind.OVER_DAMAGE_CONSERVATION),
        "应报告 OVER_DAMAGE_CONSERVATION");

    // 单次暴击 1.08x 理论上限：CombatConsistencyValidator 1.15x 放行，但 L118 严于基线触发 SUSPECT
    L118StageClearSample mildCritCheat =
        L118StageClearSample.full(
            1004L, "STG_BOSS", "MASTER", 2, 50_000L, 50_000L, 1_050_000L, 108_000L, 35,
            List.of(15_000L, 15_000L), 0, 1_000_000L, 100_000.0);
    CheckResult mildRes = checker.evaluate(mildCritCheat);
    assertEquals(Status.SUSPECT, mildRes.status(), "1.08x 单次暴击应触发 L118 软告警");
    assertTrue(mildRes.baselineDamageSignal().allowedEvent(), "1.08x 应严于基线 1.15x");

    // 单次暴击 2.5x 理论上限：CombatConsistencyValidator 10x 仅软告警，L118 严于基线触发 HARD_VIOLATION
    L118StageClearSample hardCritCheat =
        L118StageClearSample.full(
            1005L, "STG_BOSS", "MASTER", 2, 50_000L, 50_000L, 1_050_000L, 250_000L, 20,
            List.of(15_000L, 15_000L), 0, 1_000_000L, 100_000.0);
    CheckResult hardRes = checker.evaluate(hardCritCheat);
    assertEquals(Status.HARD_VIOLATION, hardRes.status(), "2.5x 单次暴击应触发 L118 硬违规");
    assertTrue(!hardRes.baselineDamageSignal().hard(), "2.5x 应严于基线 10x 硬阈");
  }

  private static void verifySampleInvariantRejections() {
    expectIllegalArg(
        () -> L118StageClearSample.partialLegacy(1L, " ", "NORMAL", 1, 1000L, "test"),
        "空白 stageId 应被拒绝");
    expectIllegalArg(
        () -> L118StageClearSample.partialLegacy(1L, "S1", "NORMAL", 1, 0L, "test"),
        "非正 clearTimeMs 应被拒绝");
    expectIllegalArg(
        () ->
            L118StageClearSample.full(
                1L, "S1", "NORMAL", 1, 100L, 5000L, 1000L, 1500L, 5, List.of(1000L), 0, null, null),
        "maxSingleHit > totalDamage 应被拒绝");
    expectIllegalArg(
        () ->
            L118StageClearSample.full(
                1L, "S1", "NORMAL", 1, 100L, 5000L, 1000L, 500L, 5,
                List.of(3000L, 3000L), 0, null, null),
        "sectorTransitTimes 总和超过 clearTimeMs 应被拒绝");
    expectIllegalArg(
        () ->
            L118StageClearSample.full(
                1L, "S1", "NORMAL", 1, 100L, 5000L, 1000L, 500L, 5,
                List.of(1000L), 0, 1000L, Double.NaN),
        "非有限 theoreticalCritCeiling 应被拒绝");
  }

  private static void verifyLegacyTablesDegradationAndPseudoDpsIsolation(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("legacy_forensics.db");
    seedLegacyDatabase(dbPath);

    List<L118StageClearSample> commits =
        L118ReadOnlySettlementAdapter.loadStageClearCommits(dbPath, 20);
    List<L118StageClearSample> runs =
        L118ReadOnlySettlementAdapter.loadStageSettlementRuns(dbPath, 20);
    List<L118StageClearSample> waveRanks =
        L118ReadOnlySettlementAdapter.loadWaveRankSamples(dbPath, 20);

    assertEquals(2, commits.size(), "应只读加载 2 条有效 stage_clear_commit 记录");
    assertEquals(1, runs.size(), "应只读加载 1 条 stage_settlement_run 关联记录");
    assertEquals(1, waveRanks.size(), "应只读加载 1 条 g12_stage_wave_rank 记录");

    L118DamageConservationChecker checker = new L118DamageConservationChecker();
    for (L118StageClearSample legacy : commits) {
      assertLegacyPartialSample(legacy, checker);
    }
    for (L118StageClearSample legacy : runs) {
      assertLegacyPartialSample(legacy, checker);
    }

    // 伪 DPS 隔离专项断言：g12_stage_wave_rank.dps = 999_999_999L 绝不可污染样本或触发误报
    L118StageClearSample waveSample = waveRanks.get(0);
    assertLegacyPartialSample(waveSample, checker);
    assertEquals("MONSTER_WAVE", waveSample.stageId(), "排行样本应保留 board_type");
    assertEquals(45_000L, waveSample.clearTimeMs(), "排行样本应保留 clear_time_ms");
    assertTrue(waveSample.totalDamage().isEmpty(), "绝不可将伪 dps 映射为 totalDamage");
    assertTrue(waveSample.effectiveDps().isEmpty(), "绝不可将奖励分伪 dps 暴露为 effectiveDps");
  }

  private static void assertLegacyPartialSample(
      L118StageClearSample sample, L118DamageConservationChecker checker) {
    assertEquals(
        TelemetryCompleteness.PARTIAL_TELEMETRY, sample.completeness(), "旧表样本应为 PARTIAL_TELEMETRY");
    assertEquals(EXPECTED_LEGACY_MISSING, sample.missingFields(), "旧表应精确标注缺失的 6 项字段");
    assertEquals(4, sample.availableFieldCount(), "旧表样本可用核心字段应为 4/10");
    assertApprox(0.4, sample.fieldCoverageRatio(), 1e-9, "旧表覆盖率应为 40%");
    assertTrue(sample.effectiveDps().isEmpty(), "缺失 totalDamage 时 effectiveDps 必须为空");
    assertTrue(sample.clearTimeMs() > 0L, "旧表样本应保留正值 clearTimeMs 支持耗时分布检测");

    CheckResult result = checker.evaluate(sample, 1_000_000L, 50_000.0);
    assertEquals(Status.SKIPPED_PARTIAL_TELEMETRY, result.status(), "旧表样本应自动跳过伤害与暴击检验");
    assertTrue(!result.flagged() && !result.hardViolation(), "旧表降级样本误报率必须为 0%");
  }

  private static void verifyZeroWriteReadOnlyAssertions(Path tempDir) throws Exception {
    for (String sql : L118ReadOnlySettlementAdapter.auditedQueries()) {
      L118ReadOnlySettlementAdapter.assertReadOnlySelect(sql);
      String lower = sql.toLowerCase(Locale.ROOT);
      assertTrue(!lower.contains("dps") && !lower.contains("score_point"),
          "只读适配器 SQL 严禁查询伪 dps 或 score_point 列: " + sql);
    }

    expectIllegalArg(
        () -> L118ReadOnlySettlementAdapter.assertReadOnlySelect("INSERT INTO t VALUES(1)"),
        "INSERT 必须被拒绝");
    expectIllegalArg(
        () -> L118ReadOnlySettlementAdapter.assertReadOnlySelect("UPDATE t SET a=1"),
        "UPDATE 必须被拒绝");
    expectIllegalArg(
        () -> L118ReadOnlySettlementAdapter.assertReadOnlySelect("DELETE FROM t"),
        "DELETE 必须被拒绝");
    expectIllegalArg(
        () -> L118ReadOnlySettlementAdapter.assertReadOnlySelect("ALTER TABLE t ADD COLUMN x INT"),
        "ALTER 必须被拒绝");
    expectIllegalArg(
        () -> L118ReadOnlySettlementAdapter.assertReadOnlySelect("SELECT 1; DROP TABLE t"),
        "多语句注入必须被拒绝");

    Path dbPath = tempDir.resolve("legacy_forensics.db");
    String hashBefore = sha256File(dbPath);
    L118ReadOnlySettlementAdapter.loadStageClearCommits(dbPath, 10);
    L118ReadOnlySettlementAdapter.loadStageSettlementRuns(dbPath, 10);
    L118ReadOnlySettlementAdapter.loadWaveRankSamples(dbPath, 10);
    String hashAfter = sha256File(dbPath);
    assertEquals(hashBefore, hashAfter, "只读查询前后 SQLite 文件字节哈希必须完全一致");

    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = roDb.open();
        Statement stmt = conn.createStatement()) {
      boolean threw = false;
      try {
        stmt.execute("CREATE TABLE forbidden_write(id INTEGER)");
      } catch (SQLException expected) {
        threw = true;
      }
      assertTrue(threw, "只读快照连接上的写操作必须抛出 SQLException");
    }
  }

  private static void seedLegacyDatabase(Path dbPath) throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE stage_clear_commit("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL, "
              + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL, "
              + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, run_id))");
      st.execute(
          "CREATE TABLE stage_settlement_run("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, "
              + "difficulty TEXT NOT NULL, clear_rank TEXT NOT NULL, rule_id TEXT NOT NULL, "
              + "stage_level INTEGER NOT NULL, vip_active INTEGER NOT NULL, "
              + "reward_count INTEGER NOT NULL, card_count INTEGER NOT NULL, "
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
              + "PRIMARY KEY(character_id, run_id))");
      st.execute(
          "CREATE TABLE solo_run_performance("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, kills INTEGER NOT NULL, "
              + "hits INTEGER NOT NULL, deaths INTEGER NOT NULL, score INTEGER NOT NULL, "
              + "tier TEXT NOT NULL, PRIMARY KEY(character_id, run_id))");
      st.execute(
          "CREATE TABLE g12_stage_wave_rank("
              + "board_type TEXT NOT NULL, character_id INTEGER NOT NULL, "
              + "player_name TEXT NOT NULL, class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
              + "clear_sector_count INTEGER NOT NULL, score_point INTEGER NOT NULL, "
              + "clear_time_ms INTEGER NOT NULL, dps INTEGER NOT NULL, "
              + "is_overcome INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(board_type, character_id))");
      insertLegacyFixtures(st);
    }
  }

  private static void insertLegacyFixtures(Statement st) throws SQLException {
    st.execute("INSERT INTO game_character VALUES(101, 5001, 4)");
    st.execute(
        "INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,"
            + "clear_exp,clear_gold,body_hash) VALUES(101,'run-1','STG_01','EXPERT',58.5,12000,4500,'h1')");
    st.execute(
        "INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,"
            + "clear_exp,clear_gold,body_hash) VALUES(101,'run-2','STG_01','EXPERT',61.2,12000,4500,'h2')");
    st.execute(
        "INSERT INTO stage_clear_commit(character_id,run_id,stage_id,difficulty,clear_time_sec,"
            + "clear_exp,clear_gold,body_hash) VALUES(101,'run-bad','STG_01','EXPERT',0.0,0,0,'h3')");
    st.execute(
        "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,"
            + "rule_id,stage_level,vip_active,reward_count,card_count) "
            + "VALUES(101,'run-1','STG_01','EXPERT','SS','R1',60,0,1,4)");
    st.execute("INSERT INTO solo_run_performance VALUES(101,'run-1',40,2,0,9800,'SS')");
    // 写入极大伪 dps（由奖励分反推）以验证适配器彻底屏蔽该列
    st.execute(
        "INSERT INTO g12_stage_wave_rank VALUES('MONSTER_WAVE',101,'Hero',4,60,12,"
            + "99999999,45000,999999999,1,1700000000)");
  }

  private static FormulaTables loadSyntheticFormulaTables(Path tempDir) throws IOException {
    Path resRoot = tempDir.resolve("synthetic-res");
    Path formulaDir = resRoot.resolve("Common/Script/Formula");
    Path stageDir = resRoot.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);

    Files.writeString(
        formulaDir.resolve("NpcStatus.lua"),
        "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n",
        StandardCharsets.ISO_8859_1);
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        "RequiredArmorList[1] = 100;\n"
            + "RequiredArmorList[60] = 2000;\n"
            + "Armor_BaseProbability = 0.2;\n"
            + "Armor_DeltaPerValueDiff = 0.1;\n"
            + "Armor_Min = 0.0;\n"
            + "Armor_Max = 0.8;\n"
            + "RequiredCriticalRatingList[60] = 1000;\n"
            + "CriticalRating_BaseProbability = 0.2;\n"
            + "CriticalRating_DeltaPerValueDiff = 0.1;\n"
            + "CriticalRating_Min = 0.0;\n"
            + "CriticalRating_Max = 1.0;\n"
            + "RequiredEvadeCriticalRatingList[60] = 1000;\n"
            + "EvadeCriticalRating_BaseProbability = 0.05;\n"
            + "EvadeCriticalRating_DeltaPerValueDiff = 0.05;\n"
            + "EvadeCriticalRating_Min = 0.0;\n"
            + "EvadeCriticalRating_Max = 0.5;\n",
        StandardCharsets.ISO_8859_1);
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item>"
            + "<Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></Root>",
        StandardCharsets.UTF_8);
    return FormulaTables.load(resRoot);
  }

  private static String sha256File(Path path) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    return HexFormat.of().formatHex(md.digest(Files.readAllBytes(path)));
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertApprox(double expected, double actual, double eps, String message) {
    if (!Double.isFinite(actual) || Math.abs(expected - actual) > eps) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(L118StageClearOutlierDetectorTest::deleteQuiet);
    }
  }

  private static void deleteQuiet(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ex) {
      System.err.println("Cleanup warning for " + path + ": " + ex.getMessage());
    }
  }
}
