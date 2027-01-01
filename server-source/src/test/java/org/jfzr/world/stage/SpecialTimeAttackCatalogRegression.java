/* 【模块职责】定向回归验证 SpecialTimeAttackCatalog 加载状态、禁空通配、规则构造不变量与非关卡任务校验。
 * 【上游入口与下游输出】独立 CLI 回归入口；直接构造并调用 SpecialTimeAttackCatalog、Condition 与 Rule。
 * 【线程模型与不变量】单线程临时目录夹具运行；执行结束后清理临时目录，不触碰生产数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 SpecialTimeAttackCatalog 校验语义后必须同步运行本回归与基线测试。
 */

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Condition;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.LoadStatus;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Mission;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

public final class SpecialTimeAttackCatalogRegression {
  private SpecialTimeAttackCatalogRegression() {}

  public static void main(String[] args) throws Exception {
    verifyLoadStatusAndStrict();
    verifyConditionConstructionAndMatchesStage();
    verifyRuleConstructionInvariants();
    verifyMatchesActivity();
    verifyMalformedXmlRejected();
    System.out.println("SPECIAL_TIME_ATTACK_CATALOG_REGRESSION OK");
  }

  private static void verifyLoadStatusAndStrict() throws Exception {
    Path tempDir = Files.createTempDirectory("sta-catalog-reg-");
    try {
      StageXml parser = new StageXml();
      SpecialTimeAttackCatalog missing = SpecialTimeAttackCatalog.load(tempDir, null, parser);
      require(!missing.loaded(), "空目录 load 应返回 loaded() == false");
      require(!missing.hasLoadedSources(), "空目录 hasLoadedSources() 应与 loaded() 一致为 false");
      require(missing.loadStatus() == LoadStatus.MISSING_SOURCES, "空目录 loadStatus 应为 MISSING_SOURCES");
      require(missing.rules().isEmpty() && missing.xmlRows() == 0 && missing.binaryRows() == 0,
          "空目录应返回 0 规则");
      expectThrows(IllegalStateException.class,
          missing::requireLoadedSources,
          "空目录调用 requireLoadedSources 必须抛出 IllegalStateException");

      expectThrows(IllegalStateException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null),
          "空目录调用 loadStrict(root, stageList) 必须抛出 IllegalStateException");
      expectThrows(IllegalStateException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null, parser),
          "空目录调用 loadStrict(root, stageList, parser) 必须抛出 IllegalStateException");

      Path preventLeave = Files.createDirectories(tempDir.resolve("PreventLeave"));
      Files.writeString(preventLeave.resolve("SpecialTimeAttackInfo.xml"), minimalXml());
      SpecialTimeAttackCatalog xmlOnly = SpecialTimeAttackCatalog.load(tempDir, null, parser);
      require(xmlOnly.loaded() && xmlOnly.hasLoadedSources(), "XML 存在时 loaded() 与 hasLoadedSources() 应为 true");
      require(xmlOnly.loadStatus() == LoadStatus.XML_ONLY, "仅 XML 存在时 loadStatus 应为 XML_ONLY");
      require(xmlOnly.xmlRows() == 1 && xmlOnly.binaryRows() == 0, "XML 行数统计应为 1");
      xmlOnly.requireLoadedSources();

      SpecialTimeAttackCatalog strictLoaded = SpecialTimeAttackCatalog.loadStrict(tempDir, null, parser);
      require(strictLoaded.loaded() && strictLoaded.hasLoadedSources()
          && strictLoaded.loadStatus() == LoadStatus.XML_ONLY,
          "XML 存在时 loadStrict(root, stageList, parser) 应正常返回");
      SpecialTimeAttackCatalog strictPublic = SpecialTimeAttackCatalog.loadStrict(tempDir, null);
      require(strictPublic.loaded() && strictPublic.hasLoadedSources()
          && strictPublic.loadStatus() == LoadStatus.XML_ONLY,
          "XML 存在时 loadStrict(root, stageList) 应正常返回");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyConditionConstructionAndMatchesStage() {
    expectThrows(IllegalArgumentException.class,
        () -> new Condition(null, List.of("S01"), List.of(), 0, 1, 1, 1, 70),
        "mission 为 null 必须拒绝");
    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.CLEAR_STAGE, List.of("   "), List.of(), 0, 1, 1, 1, 70),
        "stages 含空白元素必须拒绝");
    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.CLEAR_STAGE, List.of(), List.of(""), 0, 1, 1, 1, 70),
        "tabs 含空白元素必须拒绝");

    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.CLEAR_STAGE, List.of(), List.of(), 0, 2, 1, 10, 60),
        "CLEAR_STAGE 空 stages 且空 tabs 构造 Condition 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.START_STAGE, List.of(), List.of(), 0, 2, 1, 10, 60),
        "START_STAGE 空 stages 且空 tabs 构造 Condition 必须抛 IllegalArgumentException");

    StageGraph stageA = dummyStage("StageA");
    StageGraph stageB = dummyStage("StageB");

    Condition stageOnly = new Condition(Mission.CLEAR_STAGE, List.of("StageA"), List.of(), 0, 2, 1, 10, 60);
    require(stageOnly.matchesStage(Mission.CLEAR_STAGE, stageA, null, 20, 0), "显式 stages 应正常匹配目标关卡");
    require(!stageOnly.matchesStage(Mission.CLEAR_STAGE, stageB, null, 20, 0), "显式 stages 应拒绝其他关卡");

    Condition tabOnly = new Condition(Mission.START_STAGE, List.of(), List.of("TAB_1"), 0, 2, 1, 10, 60);
    require(tabOnly.matchesStage(Mission.START_STAGE, stageA, "TAB_1", 20, 0), "显式 tabs 应匹配已证实页签");
    require(!tabOnly.matchesStage(Mission.START_STAGE, stageA, null, 20, 0), "显式 tabs 应拒绝 null 页签");
    require(!tabOnly.matchesStage(Mission.START_STAGE, stageA, "TAB_2", 20, 0), "显式 tabs 应拒绝未匹配页签");

    Condition both = new Condition(Mission.CLEAR_STAGE, List.of("StageA"), List.of("TAB_1"), 0, 2, 1, 10, 60);
    require(both.matchesStage(Mission.CLEAR_STAGE, stageA, "TAB_1", 20, 0), "stages 与 tabs 均匹配应返回 true");
    require(!both.matchesStage(Mission.CLEAR_STAGE, stageA, "TAB_2", 20, 0), "tabs 不匹配应返回 false");
    require(!both.matchesStage(Mission.CLEAR_STAGE, stageB, "TAB_1", 20, 0), "stages 不匹配应返回 false");
  }

  private static void verifyRuleConstructionInvariants() {
    Condition validCond = new Condition(Mission.FATIGUE, List.of(), List.of(), 10, 2, 1, 10, 60);
    List<Award> emptyAwards = List.of();

    expectThrows(IllegalArgumentException.class,
        () -> new Rule("  ", "Name", "Desc", "Group1", List.of(), validCond, emptyAwards, emptyAwards),
        "空白 id 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule(null, "Name", "Desc", "Group1", List.of(), validCond, emptyAwards, emptyAwards),
        "null id 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", "  ", List.of(), validCond, emptyAwards, emptyAwards),
        "空白 group 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", null, List.of(), validCond, emptyAwards, emptyAwards),
        "null group 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", "Group1", List.of(), null, emptyAwards, emptyAwards),
        "null condition 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", null, "Desc", "Group1", List.of(), validCond, emptyAwards, emptyAwards),
        "null name 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", null, "Group1", List.of(), validCond, emptyAwards, emptyAwards),
        "null description 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", "Group1", List.of(" "), validCond, emptyAwards, emptyAwards),
        "next 含空白 ID 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", "Group1", List.of("R2", "R2"), validCond, emptyAwards, emptyAwards),
        "next 含重复 ID 构造 Rule 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Rule("R1", "Name", "Desc", "Group1", List.of("R2", "R3", "R2"), validCond, emptyAwards, emptyAwards),
        "next 含非相邻重复 ID 构造 Rule 必须抛 IllegalArgumentException");

    Rule valid = new Rule("R1", "Name", "Desc", "Group1", List.of("R2", "R3"), validCond, emptyAwards, emptyAwards);
    require("R1".equals(valid.id()) && "Group1".equals(valid.group()) && valid.next().size() == 2,
        "合法 Rule 应正常构造");
  }

  private static void verifyMatchesActivity() {
    long twoHours = TimeUnit.HOURS.toNanos(2);
    Condition fatigue = new Condition(Mission.FATIGUE, List.of(), List.of(), 20, 2, 1, 10, 50);
    require(!fatigue.matchesActivity(Mission.FATIGUE, 19, 20, 0), "FATIGUE 低于阈值应拒绝");
    require(fatigue.matchesActivity(Mission.FATIGUE, 20, 20, 0), "FATIGUE 达到阈值应匹配");
    require(fatigue.matchesActivity(Mission.FATIGUE, 35, 20, twoHours - 1), "FATIGUE 高于阈值且在窗内应匹配");
    require(!fatigue.matchesActivity(Mission.FATIGUE, -1, 20, 0), "负数疲劳必须拒绝");
    require(!fatigue.matchesActivity(Mission.FATIGUE, 20, 9, 0), "低于最小等级应拒绝");
    require(!fatigue.matchesActivity(Mission.FATIGUE, 20, 51, 0), "高于最大等级应拒绝");
    require(!fatigue.matchesActivity(Mission.FATIGUE, 20, 20, -1), "负时间应拒绝");
    require(!fatigue.matchesActivity(Mission.FATIGUE, 20, 20, twoHours), "达到上限时间窗口应拒绝");
    require(!fatigue.matchesActivity(null, 20, 20, 0), "null action 应拒绝");

    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.FATIGUE, List.of(), List.of(), 0, 2, 1, 10, 50),
        "FATIGUE 配置 spentFatigue == 0 构造 Condition 必须抛 IllegalArgumentException");
    expectThrows(IllegalArgumentException.class,
        () -> new Condition(Mission.FATIGUE, List.of(), List.of(), -5, 2, 1, 10, 50),
        "FATIGUE 配置 spentFatigue < 0 构造 Condition 必须抛 IllegalArgumentException");

    for (Mission nonStage : List.of(Mission.ENHANCE, Mission.MARKET, Mission.FISHING, Mission.AUTOHUNTING)) {
      Condition noCost = new Condition(nonStage, List.of(), List.of(), 0, 1, 1, 1, 70);
      require(noCost.matchesActivity(nonStage, 0, 1, 0), nonStage + " 无疲劳门槛应正常匹配");
      require(!noCost.matchesActivity(nonStage, -1, 1, 0), nonStage + " 负数疲劳应拒绝");
      require(!noCost.matchesActivity(Mission.FATIGUE, 10, 1, 0), nonStage + " 不匹配任务类型应拒绝");

      Condition withCost = new Condition(nonStage, List.of(), List.of(), 5, 1, 1, 1, 70);
      require(!withCost.matchesActivity(nonStage, 4, 1, 0), nonStage + " 低于配置疲劳阈值应拒绝");
      require(withCost.matchesActivity(nonStage, 5, 1, 0), nonStage + " 达到配置疲劳阈值应匹配");
    }

    Condition startStage = new Condition(Mission.START_STAGE, List.of("StageA"), List.of(), 0, 1, 1, 1, 70);
    Condition clearStage = new Condition(Mission.CLEAR_STAGE, List.of("StageA"), List.of(), 0, 1, 1, 1, 70);
    require(!startStage.matchesActivity(Mission.START_STAGE, 0, 10, 0), "START_STAGE 必须被 matchesActivity 拒绝");
    require(!clearStage.matchesActivity(Mission.CLEAR_STAGE, 0, 10, 0), "CLEAR_STAGE 必须被 matchesActivity 拒绝");
  }

  private static void verifyMalformedXmlRejected() throws Exception {
    Path tempDir = Files.createTempDirectory("sta-catalog-bad-xml-");
    try {
      Path preventLeave = Files.createDirectories(tempDir.resolve("PreventLeave"));
      Path xmlFile = preventLeave.resolve("SpecialTimeAttackInfo.xml");

      Files.writeString(xmlFile, xmlWith("CLEAR_STAGE", "", "", "0", ""));
      expectThrows(IllegalArgumentException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null),
          "XML 中 CLEAR_STAGE 空 StageIds+空 StageTabTypes 必须被拒绝");

      Files.writeString(xmlFile, xmlWith("START_STAGE", "", "", "0", ""));
      expectThrows(IllegalArgumentException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null),
          "XML 中 START_STAGE 空 StageIds+空 StageTabTypes 必须被拒绝");

      Files.writeString(xmlFile, xmlWith("FATIGUE", "", "", "0", ""));
      expectThrows(IllegalArgumentException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null),
          "XML 中 FATIGUE SpentFatigue==0 必须被拒绝");

      Files.writeString(xmlFile, xmlWith("FATIGUE", "", "", "10", "<item value=\"TA_2\"/><item value=\"TA_2\"/>"));
      expectThrows(IllegalArgumentException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(tempDir, null),
          "XML 中重复 NextTimeAttackList ID 必须被拒绝");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static String xmlWith(
      String missionType, String stages, String tabs, String fatigue, String nextItems) {
    return """
        <allm>
          <SpecialTimeAttackInfo>
            <item>
              <Id value="TA_BAD_1"/>
              <Name value="Bad Mission"/>
              <Desc value="Malformed"/>
              <TimeAttackGroup value="GROUP_A"/>
              <NextTimeAttackList>%s</NextTimeAttackList>
              <Condition>
                <MissionType value="%s"/>
                <StageIds>%s</StageIds>
                <StageTabTypes>%s</StageTabTypes>
                <SpentFatigue value="%s"/>
                <LimitHour value="2"/>
                <TimeAttackLevel value="1"/>
                <LevelRange value="(10,60)"/>
              </Condition>
              <Reward>
                <RewardBuffs/>
                <RewardItems/>
              </Reward>
            </item>
          </SpecialTimeAttackInfo>
        </allm>
        """.formatted(nextItems, missionType, stages, tabs, fatigue);
  }

  private static StageGraph dummyStage(String id) {
    return new StageGraph(
        "test", id, "NORMAL", "DUNGEON", 10, "Sector01", 0, 10, 0, 0.0, 0,
        Set.of(), Map.of(), Map.of(), Set.of("NORMAL"), Map.of(), List.of());
  }

  private static String minimalXml() {
    return """
        <allm>
          <SpecialTimeAttackInfo>
            <item>
              <Id value="TA_FATIGUE_1"/>
              <Name value="Fatigue Mission"/>
              <Desc value="Spend 10 fatigue"/>
              <TimeAttackGroup value="GROUP_A"/>
              <NextTimeAttackList/>
              <Condition>
                <MissionType value="FATIGUE"/>
                <StageIds/>
                <StageTabTypes/>
                <SpentFatigue value="10"/>
                <LimitHour value="2"/>
                <TimeAttackLevel value="1"/>
                <LevelRange value="(10,60)"/>
              </Condition>
              <Reward>
                <RewardBuffs/>
                <RewardItems/>
              </Reward>
            </item>
          </SpecialTimeAttackInfo>
        </allm>
        """;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectThrows(Class<? extends Throwable> type, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (type.isInstance(caught)) {
        return;
      }
      throw new AssertionError(message + " (unexpected: " + caught + ")", caught);
    }
    throw new AssertionError(message);
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
