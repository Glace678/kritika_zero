// 【模块职责】回归验证 SoloRaidDirector 显式 resourceRoot 重载不受全局 defaultResourceRoot 覆盖。
// 【上游入口与下游输出】在独立临时 SQLite 库与两套临时 RaidInfo_CN.xml 目录中验证 5 参/6 参显式重载与默认 5 参重载契约。
// 【线程模型与不变量】单线程顺序执行，finally 中复位 defaultResourceRoot(null) 并清理临时目录，不触碰正式库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SoloRaidDirector.startRun 委托路径或目录解析后运行本回归类。

package org.jfzr.feature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class SoloRaidCustomRootOverrideRegression {
  private static int assertions;

  private SoloRaidCustomRootOverrideRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void expectRejectCode(Runnable op, String expectedCode, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check(
          expectedCode.equals(ex.getMessage()),
          msg + " (expected=" + expectedCode + ", actual=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException(" + expectedCode + "): " + msg);
  }

  private static void expectIllegalArg(Runnable op, String expectedMsg, String msg) {
    try {
      op.run();
    } catch (IllegalArgumentException ex) {
      check(
          expectedMsg.equals(ex.getMessage()),
          msg + " (expected=" + expectedMsg + ", actual=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException(" + expectedMsg + "): " + msg);
  }

  private static String buildRegionXml(String regionId, int stepCount) {
    StringBuilder sb = new StringBuilder();
    sb.append("<item><key value=\"").append(regionId).append("\"/><value><MaxMemberSize value=\"8\"/><StepInfos>");
    for (int step = 1; step <= stepCount; step++) {
      sb.append("<item><key value=\"").append(step).append("\"/><value><ClearLimitSeconds value=\"600\"/><StageInfos>")
          .append("<item><key value=\"").append(regionId).append("_St0").append(step).append("\"/></item>")
          .append("</StageInfos></value></item>");
    }
    sb.append("</StepInfos></value></item>");
    return sb.toString();
  }

  private static void writeRaidInfo(Path root, String regionEntries) throws IOException {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    String xml = "<allm><RaidInfo><RegionInfos>" + regionEntries + "</RegionInfos></RaidInfo></allm>";
    Files.writeString(dbDir.resolve("RaidInfo_CN.xml"), xml);
  }

  private static void deleteTree(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    java.util.List<Path> paths;
    try (Stream<Path> walk = Files.walk(dir)) {
      paths = walk.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path path : paths) {
      Files.deleteIfExists(path);
    }
  }

  private static void verifyExplicitRootSuccess(P12WaveStateDao dao, Path rootB) {
    // 显式 5 参重载：rootB 的新区域 RgCustom (4 阶段) 与更高阶段数 RgRd01 (3 阶段) 均应成功
    var custom5 = SoloRaidDirector.startRun(dao, 101L, "RgCustom", "2026-W30", rootB);
    check(custom5.maxPhases() == 4 && custom5.currentPhase() == 1 && "IN_PROGRESS".equals(custom5.status()),
        "explicit 5-arg startRun starts rootB RgCustom with maxPhases=4");
    var persistedCustom5 = SoloRaidDirector.queryRunState(dao, 101L, "RgCustom", "2026-W30");
    check(persistedCustom5 != null && persistedCustom5.maxPhases() == 4,
        "explicit 5-arg startRun persists maxPhases=4 for RgCustom");

    var rd01Five = SoloRaidDirector.startRun(dao, 102L, "RgRd01", "2026-W30", rootB);
    check(rd01Five.maxPhases() == 3 && rd01Five.currentPhase() == 1,
        "explicit 5-arg startRun starts rootB RgRd01 with maxPhases=3 despite rootA maxPhases=2");
    var persistedRd01Five = SoloRaidDirector.queryRunState(dao, 102L, "RgRd01", "2026-W30");
    check(persistedRd01Five != null && persistedRd01Five.maxPhases() == 3,
        "explicit 5-arg startRun persists maxPhases=3 for RgRd01");

    // 显式 6 参重载：匹配 rootB 阶段数时成功
    var custom6 = SoloRaidDirector.startRun(dao, 103L, "RgCustom", 4, "2026-W30", rootB);
    check(custom6.maxPhases() == 4 && custom6.currentPhase() == 1,
        "explicit 6-arg startRun starts rootB RgCustom with maxPhases=4");
    var persistedCustom6 = SoloRaidDirector.queryRunState(dao, 103L, "RgCustom", "2026-W30");
    check(persistedCustom6 != null && persistedCustom6.maxPhases() == 4,
        "explicit 6-arg startRun persists maxPhases=4 for RgCustom");

    var rd01Six = SoloRaidDirector.startRun(dao, 104L, "RgRd01", 3, "2026-W30", rootB);
    check(rd01Six.maxPhases() == 3 && rd01Six.currentPhase() == 1,
        "explicit 6-arg startRun starts rootB RgRd01 with maxPhases=3 despite rootA maxPhases=2");
    var persistedRd01Six = SoloRaidDirector.queryRunState(dao, 104L, "RgRd01", "2026-W30");
    check(persistedRd01Six != null && persistedRd01Six.maxPhases() == 3,
        "explicit 6-arg startRun persists maxPhases=3 for RgRd01");
  }

  private static void verifyExplicitRootRejections(
      P12WaveStateDao dao, Path rootB, Path emptyRoot) {
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgRd01", 2, "2026-W30", rootB),
        "solo_raid_phases_mismatch",
        "explicit 6-arg startRun rejects mismatched maxPhases=2 against rootB maxPhases=3");
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgMissing", 2, "2026-W30", rootB),
        "unknown_solo_raid_region",
        "explicit 6-arg startRun rejects region absent from rootB");
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgMissing", "2026-W30", rootB),
        "unknown_solo_raid_region",
        "explicit 5-arg startRun rejects region absent from rootB");
    expectIllegalArg(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgRd01", "2026-W30", null),
        "resourceRoot required",
        "explicit 5-arg startRun rejects null resourceRoot");
    expectIllegalArg(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgRd01", 2, "2026-W30", null),
        "resourceRoot required",
        "explicit 6-arg startRun rejects null resourceRoot");
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 105L, "RgRd01", "2026-W30", emptyRoot),
        "unknown_solo_raid_region",
        "explicit 5-arg startRun rejects root without RaidInfo_CN.xml");
  }

  private static void verifyDefaultOverloadStillConstrainedByGlobalRoot(P12WaveStateDao dao) {
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 201L, "RgCustom", 4, "2026-W30"),
        "unknown_solo_raid_region",
        "default 5-arg startRun rejects RgCustom absent from global rootA");
    expectRejectCode(
        () -> SoloRaidDirector.startRun(dao, 201L, "RgRd01", 3, "2026-W30"),
        "solo_raid_phases_mismatch",
        "default 5-arg startRun rejects RgRd01 maxPhases=3 exceeding global rootA maxPhases=2");
    var okDefault = SoloRaidDirector.startRun(dao, 201L, "RgRd01", 2, "2026-W30");
    check(okDefault.maxPhases() == 2 && okDefault.currentPhase() == 1,
        "default 5-arg startRun accepts RgRd01 maxPhases=2 matching global rootA");
    var persistedDefault = SoloRaidDirector.queryRunState(dao, 201L, "RgRd01", "2026-W30");
    check(persistedDefault != null && persistedDefault.maxPhases() == 2,
        "default 5-arg startRun persists maxPhases=2 for RgRd01");
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("solo-raid-custom-root-reg-");
    Path rootA = tempRoot.resolve("rootA");
    Path rootB = tempRoot.resolve("rootB");
    Path emptyRoot = Files.createDirectories(tempRoot.resolve("emptyRoot"));
    Path dbPath = tempRoot.resolve("test.db");
    try {
      writeRaidInfo(rootA, buildRegionXml("RgRd01", 2));
      writeRaidInfo(rootB, buildRegionXml("RgRd01", 3) + buildRegionXml("RgCustom", 4));
      SoloRaidDirector.setDefaultResourceRoot(rootA);
      try (Database db = new Database(dbPath.toString())) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyExplicitRootSuccess(dao, rootB);
        verifyExplicitRootRejections(dao, rootB, emptyRoot);
        verifyDefaultOverloadStillConstrainedByGlobalRoot(dao);
      }
      System.out.println("SoloRaidCustomRootOverrideRegression PASSED (" + assertions + " assertions)");
    } finally {
      SoloRaidDirector.setDefaultResourceRoot(null);
      deleteTree(tempRoot);
    }
  }
}
