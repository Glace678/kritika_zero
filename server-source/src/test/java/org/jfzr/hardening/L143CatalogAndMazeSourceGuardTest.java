/* 【模块职责】无头回归验证 StageReferences.link 严格/宽松模式切换与 SpecialTimeAttackCatalog 四态加载一致性。
 * 【上游入口与下游输出】独立 main 入口直接驱动 UniversalStageCatalog、StageReferences 与 SpecialTimeAttackCatalog。
 * 【线程模型与不变量】全部临时 XML 与 SQLite 夹具隔离在 /tmp 下并在 finally 清理，不触碰生产库或锁外文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更目录加载或限时任务/迷宫积分守卫后重跑本测试与全部 L143*Test。
 */

package org.jfzr.hardening;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Comparator;
import java.util.List;
import org.jfzr.protocol.ItemHash;
import org.jfzr.world.stage.SpecialTimeAttackCatalog;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.LoadStatus;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L143CatalogAndMazeSourceGuardTest {
  private static int checks;

  private L143CatalogAndMazeSourceGuardTest() {}

  public static void main(String[] args) throws Exception {
    testSpecialTimeAttackLoadedConsistencyAcrossAllStatuses();
    testStageReferencesStrictAndLenientLink();
    System.out.println("PASS L143CatalogAndMazeSourceGuardTest checks=" + checks);
  }

  private static void testSpecialTimeAttackLoadedConsistencyAcrossAllStatuses() throws Exception {
    Path dbDir = Files.createTempDirectory("l143-sta-4status-");
    try {
      // 1. MISSING_SOURCES
      var missing = SpecialTimeAttackCatalog.load(dbDir, null);
      assertStatusAndLoaded(missing, LoadStatus.MISSING_SOURCES, false, 0, 0);
      expectThrows(IllegalStateException.class, missing::requireLoadedSources,
          "MISSING_SOURCES 下 requireLoadedSources 必须抛 IllegalStateException");
      expectThrows(IllegalStateException.class, () -> SpecialTimeAttackCatalog.loadStrict(dbDir, null),
          "MISSING_SOURCES 下 loadStrict 必须抛 IllegalStateException");

      // 2. XML_ONLY
      Path xmlPath = dbDir.resolve("PreventLeave/SpecialTimeAttackInfo.xml");
      Files.createDirectories(xmlPath.getParent());
      Files.writeString(xmlPath, specialTimeAttackXml(), StandardCharsets.UTF_8);
      var xmlOnly = SpecialTimeAttackCatalog.loadStrict(dbDir, null);
      assertStatusAndLoaded(xmlOnly, LoadStatus.XML_ONLY, true, 1, 0);

      // 3. BINARY_ONLY
      Files.delete(xmlPath);
      Path sdbPath = dbDir.resolve("Sdb/SpecialTimeAttackInfo.db");
      Files.createDirectories(sdbPath.getParent());
      writeSpecialTimeAttackDb(sdbPath);
      var binaryOnly = SpecialTimeAttackCatalog.loadStrict(dbDir, null);
      assertStatusAndLoaded(binaryOnly, LoadStatus.BINARY_ONLY, true, 0, 1);

      // 4. VERIFIED_BOTH
      Files.writeString(xmlPath, specialTimeAttackXml(), StandardCharsets.UTF_8);
      var both = SpecialTimeAttackCatalog.loadStrict(dbDir, null);
      assertStatusAndLoaded(both, LoadStatus.VERIFIED_BOTH, true, 1, 1);
    } finally {
      deleteTempDir(dbDir);
    }
  }

  private static void assertStatusAndLoaded(
      SpecialTimeAttackCatalog catalog, LoadStatus expectedStatus, boolean expectedLoaded,
      int expectedXml, int expectedBinary) {
    check(catalog.loadStatus() == expectedStatus,
        "loadStatus 应为 " + expectedStatus + "，实际=" + catalog.loadStatus());
    check(catalog.loaded() == expectedLoaded,
        expectedStatus + " 下 loaded() 应为 " + expectedLoaded);
    check(catalog.hasLoadedSources() == expectedLoaded,
        expectedStatus + " 下 hasLoadedSources() 应为 " + expectedLoaded);
    check(catalog.loaded() == catalog.hasLoadedSources(),
        expectedStatus + " 下 loaded() 与 hasLoadedSources() 必须严格一致");
    check(catalog.xmlRows() == expectedXml && catalog.binaryRows() == expectedBinary,
        expectedStatus + " 行数统计不匹配");
    if (expectedLoaded) {
      catalog.requireLoadedSources();
    }
  }

  private static void testStageReferencesStrictAndLenientLink() throws Exception {
    Path resRoot = Files.createTempDirectory("l143-stage-ref-strict-");
    Path emptyRoot = Files.createTempDirectory("l143-stage-ref-empty-");
    try {
      // 空资源目录：strict=false 保持兼容，strict=true 抛 IllegalStateException
      var emptyLenient = UniversalStageCatalog.load(emptyRoot, null, false);
      check(emptyLenient.activeStages().isEmpty(), "空目录宽松加载应返回空目录");
      expectThrows(IllegalStateException.class,
          () -> UniversalStageCatalog.load(emptyRoot, null, true),
          "空目录严格加载必须抛出 IllegalStateException");

      Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
      Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
      Files.writeString(stageDir.resolve("BranchStageA.xml"), minimalStageXml(), StandardCharsets.UTF_8);
      Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), minimalMazeXml(), StandardCharsets.UTF_8);

      // A. 缺限时任务源 + 缺迷宫积分源：strict=false 兼容，strict=true 立即抛 IllegalStateException
      var lenientA = UniversalStageCatalog.load(resRoot, null, false);
      check(!lenientA.references().missions().loaded()
          && !lenientA.references().missions().hasLoadedSources(),
          "宽松模式缺限时任务源应保持最小夹具兼容");
      check(lenientA.references().maze() != null, "宽松模式应加载最小迷宫夹具");
      assertStrictFailsWithCause(
          () -> UniversalStageCatalog.load(resRoot, null, true),
          "SpecialTimeAttackInfo",
          "strict=true 缺少限时任务源必须立即抛出 IllegalStateException");
      assertStrictFailsWithCause(
          () -> UniversalStageCatalog.loadStrict(resRoot),
          "SpecialTimeAttackInfo",
          "loadStrict 缺少限时任务源必须立即抛出 IllegalStateException");

      // B. 补齐限时任务源，仍缺迷宫积分源：strict=false 兼容，strict=true 立即抛 IllegalStateException
      Path preventLeave = Files.createDirectories(dbDir.resolve("PreventLeave"));
      Files.writeString(preventLeave.resolve("SpecialTimeAttackInfo.xml"),
          specialTimeAttackXml(), StandardCharsets.UTF_8);
      var lenientB = UniversalStageCatalog.load(resRoot, null, false);
      check(lenientB.references().missions().loaded(), "补齐限时任务 XML 后宽松模式应加载任务");
      check(lenientB.references().maze().rules().ranks().get("NORMAL").points() == null,
          "宽松模式缺积分源时 points 应为空");
      assertStrictFailsWithCause(
          () -> UniversalStageCatalog.load(resRoot, null, true),
          "ParallelMaze point sources",
          "strict=true 缺少迷宫积分源必须立即抛出 IllegalStateException");

      // C. 仅补齐 Consume_CN.xml，缺 ItemBundleDropInfo.xml：strict=true 仍应拒绝
      Path itemDir = Files.createDirectories(dbDir.resolve("Item"));
      Files.writeString(itemDir.resolve("Consume_CN.xml"), consumeXml(), StandardCharsets.UTF_8);
      assertStrictFailsWithCause(
          () -> UniversalStageCatalog.load(resRoot, null, true),
          "ParallelMaze point sources",
          "strict=true 仅存在部分积分源仍必须抛出 IllegalStateException");

      // D. 补齐全部必填源：strict=true 与 loadStrict 均应成功
      Files.writeString(itemDir.resolve("ItemBundleDropInfo.xml"), bundleDropXml(), StandardCharsets.UTF_8);
      var strictOk = UniversalStageCatalog.load(resRoot, null, true);
      check(strictOk.references().missions().loaded()
          && strictOk.references().missions().hasLoadedSources(),
          "完整资源严格加载后限时任务应已加载");
      check(strictOk.references().maze().rules().ranks().get("NORMAL").points().value() == 10,
          "完整资源严格加载后迷宫积分映射应生效");
      var loadStrictOk = UniversalStageCatalog.loadStrict(resRoot);
      check(loadStrictOk.references().maze().rules().ranks().get("NORMAL").points().value() == 10,
          "loadStrict 完整资源应成功加载");
    } finally {
      deleteTempDir(resRoot);
      deleteTempDir(emptyRoot);
    }
  }

  private static void assertStrictFailsWithCause(
      ThrowingRunnable action, String expectedCauseFragment, String message) {
    try {
      action.run();
    } catch (IllegalStateException thrown) {
      Throwable cause = thrown.getCause();
      check(cause instanceof IllegalStateException
              && cause.getMessage() != null
              && cause.getMessage().contains(expectedCauseFragment),
          message + " (cause=" + cause + ")");
      return;
    } catch (Throwable other) {
      throw new AssertionError(message + " (unexpected " + other + ")", other);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  private static void writeSpecialTimeAttackDb(Path dbPath) throws Exception {
    byte[] blob = encodeSpecialTimeAttackRule();
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        var st = conn.createStatement()) {
      st.execute("CREATE TABLE SpecialTimeAttackInfo(Hash INTEGER, SerializedBinary BLOB)");
      try (var ps = conn.prepareStatement(
          "INSERT INTO SpecialTimeAttackInfo(Hash, SerializedBinary) VALUES(?, ?)")) {
        ps.setLong(1, ItemHash.of("STA_01"));
        ps.setBytes(2, blob);
        ps.executeUpdate();
      }
    }
  }

  private static byte[] encodeSpecialTimeAttackRule() {
    var out = new ByteArrayOutputStream();
    writeUtf16(out, "STA_01");
    writeUtf16(out, "TestMission");
    writeUtf16(out, "TestDesc");
    writeUtf16(out, "GroupA");
    writeStringList(out, List.of());
    writeUtf16(out, "CLEAR_STAGE");
    writeStringList(out, List.of());
    writeStringList(out, List.of());
    writeInt(out, 0);
    writeInt(out, 2);
    writeInt(out, 1);
    writeInt(out, 1);
    writeInt(out, 70);
    writeInt(out, 0);
    writeInt(out, 0);
    return out.toByteArray();
  }

  private static void writeStringList(ByteArrayOutputStream out, List<String> items) {
    writeInt(out, items.size());
    for (String item : items) {
      writeUtf16(out, item);
    }
  }

  private static void writeUtf16(ByteArrayOutputStream out, String value) {
    writeInt(out, value.length() + 1);
    byte[] bytes = value.getBytes(StandardCharsets.UTF_16LE);
    out.write(bytes, 0, bytes.length);
    out.write(0);
    out.write(0);
  }

  private static void writeInt(ByteArrayOutputStream out, int value) {
    byte[] buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
    out.write(buf, 0, buf.length);
  }

  private static String minimalStageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="BranchStageA"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="a.sec"/>
              <StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="ab.sec"/>
              <StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
            </item>
          </Sectors>
        </item></Stage></allm>
        """;
  }

  private static String minimalMazeXml() {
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
              <RequiredDPS value="0"/><EntranceFee value="100"/><RequireItems/>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 10)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="BundlePoint10"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="BranchStageA"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
          </CandidateStageInfos>
        </ParallelMazeInfo></allm>
        """;
  }

  private static String consumeXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Consume><item>
          <Id value="PointItem10"/>
          <AutoPickUp value="true"/>
          <AutoUseWhenPickUp value="true"/>
          <UsableInfo>
            <UseEffect value="PARALLEL_MAZE_POINT"/>
            <Params><item><key value="Value"/><value value="10"/></item></Params>
          </UsableInfo>
        </item></Consume></allm>
        """;
  }

  private static String bundleDropXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><ItemBundleDropInfo><item>
          <Id value="BundlePoint10"/>
          <ItemDrop>
            <DropCount value="1"/>
            <DropNothingProbability value="0"/>
            <SurelyDropItems><item><ItemId value="PointItem10"/></item></SurelyDropItems>
          </ItemDrop>
        </item></ItemBundleDropInfo></allm>
        """;
  }

  private static String specialTimeAttackXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><SpecialTimeAttackInfo><item>
          <Id value="STA_01"/>
          <Name value="TestMission"/>
          <Desc value="TestDesc"/>
          <TimeAttackGroup value="GroupA"/>
          <Condition>
            <MissionType value="CLEAR_STAGE"/>
            <LevelRange value="(1,70)"/>
            <SpentFatigue value="0"/>
            <LimitHour value="2"/>
            <TimeAttackLevel value="1"/>
          </Condition>
          <Reward/>
        </item></SpecialTimeAttackInfo></allm>
        """;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        checks++;
        return;
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + thrown + ")", thrown);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ", got none)");
  }

  private static void deleteTempDir(Path dir) throws Exception {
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
