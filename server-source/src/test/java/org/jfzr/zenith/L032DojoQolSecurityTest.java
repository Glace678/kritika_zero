/* 【模块职责】验证 DojoAndQolService 的重开时钟窗口、正时长 DPS 聚合与有界配装预设安全校验。
 * 【上游入口与下游输出】独立回归测试入口，覆盖边界拒绝与合法持久化/空列表反序列化契约。
 * 【线程模型与不变量】单线程执行，临时 SQLite 数据库创建在系统临时目录并在结束时清理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅追加断言与边界用例，绝不放宽既有非法输入拒绝契约。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jfzr.feature.zenith.DojoAndQolService;

public final class L032DojoQolSecurityTest {
  private L032DojoQolSecurityTest() {}

  public static void main(String[] args) throws Exception {
    verifyRestartClockWindowAndStageIdBounds();
    verifyAggregateDojoBoundsAndPositiveDuration();
    verifyPresetValidationAndSqliteRoundTrip();
    System.out.println("L032_DOJO_QOL_SECURITY_TEST_PASSED");
  }

  private static void verifyRestartClockWindowAndStageIdBounds() {
    var dojo = new DojoAndQolService();
    long now = System.nanoTime();

    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart("Stage_01", now + 1_000_000_000L),
        "未来时间戳必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart("Stage_01", Long.MIN_VALUE),
        "Long.MIN_VALUE 溢出时间戳必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart("Stage_01", Long.MAX_VALUE),
        "Long.MAX_VALUE 未来时间戳必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart(
            "Stage_01", now - DojoAndQolService.MAX_RESTART_ELAPSED_NANOS - 1_000_000L),
        "超过 60 秒窗口的过期时间戳必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.issueZeroReloadRestart("S".repeat(DojoAndQolService.MAX_STAGE_ID_LENGTH + 1), now),
        "超过 64 字符的 stageId 必须被拒绝");

    String maxStageId = "S".repeat(DojoAndQolService.MAX_STAGE_ID_LENGTH);
    var tokMax = dojo.issueZeroReloadRestart("  " + maxStageId + "  ", System.nanoTime() - 50_000L);
    check(maxStageId.equals(tokMax.stageId()) && tokMax.resetLatencyMicros() >= 1L,
        "64 字符合法 stageId 与近期单调时间戳应正常签发令牌");

    var tokImmediate = dojo.issueZeroReloadRestart("Stage_01", System.nanoTime());
    check("Stage_01".equals(tokImmediate.stageId()) && tokImmediate.resetLatencyMicros() >= 1L,
        "当前单调时间戳应正常签发至少 1us 的令牌");
  }

  private static void verifyAggregateDojoBoundsAndPositiveDuration() {
    var dojo = new DojoAndQolService();

    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(1_000_000L), 0, 0.0),
        "durationSec == 0.0 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(1_000_000L), 0, -0.0),
        "durationSec == -0.0 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(1_000_000L), 0, -1.0),
        "负 durationSec 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(1_000_000L), -1, 1.0),
        "superArmorBreaks == -1 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(List.of(1_000_000L), -5, 1.0),
        "负 superArmorBreaks 必须被拒绝");

    List<Long> oversizedHits = Collections.nCopies(DojoAndQolService.MAX_DOJO_HITS + 1, 10L);
    checkThrows(IllegalArgumentException.class,
        () -> dojo.aggregateDojo(oversizedHits, 0, 1.0),
        "超过 MAX_DOJO_HITS 的 hitDamages 列表必须被拒绝");

    List<Long> boundaryHits = Collections.nCopies(DojoAndQolService.MAX_DOJO_HITS, 2L);
    var boundaryTelemetry = dojo.aggregateDojo(boundaryHits, 3, 2.0);
    check(boundaryTelemetry.totalDamage() == 200_000L
            && boundaryTelemetry.hitCount() == DojoAndQolService.MAX_DOJO_HITS
            && boundaryTelemetry.superArmorBreaks() == 3
            && Double.compare(boundaryTelemetry.dps(), 100_000.0) == 0,
        "刚好达到上限的合法命中列表应正确汇总 DPS");

    var normal = dojo.aggregateDojo(List.of(12000L, 18000L, 30000L), 2, 2.0);
    check(normal.totalDamage() == 60000L
            && normal.hitCount() == 3
            && normal.superArmorBreaks() == 2
            && Double.compare(normal.dps(), 30000.0) == 0,
        "既有正常正时长聚合契约应保持不变");
  }

  private static void verifyPresetValidationAndSqliteRoundTrip() throws Exception {
    var dojo = new DojoAndQolService();
    String tooLongName = "N".repeat(DojoAndQolService.MAX_PRESET_NAME_LENGTH + 1);

    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, tooLongName, List.of(1L), List.of(1)),
        "超过 64 字符的预设名必须被拒绝");

    List<Long> tooManyItems = buildLongRange(1L, DojoAndQolService.MAX_PRESET_ITEMS + 1);
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "Valid", tooManyItems, List.of(1)),
        "超过 MAX_PRESET_ITEMS 的装备列表必须被拒绝");

    List<Integer> tooManySkills = buildIntRange(1, DojoAndQolService.MAX_PRESET_SKILLS + 1);
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "Valid", List.of(1L), tooManySkills),
        "超过 MAX_PRESET_SKILLS 的技能列表必须被拒绝");

    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "ZeroUid", List.of(0L), List.of(1)),
        "装备 UID 为 0 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "NegUid", List.of(-7L), List.of(1)),
        "负数装备 UID 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "DupUid", List.of(10L, 10L), List.of(1)),
        "重复装备 UID 必须被拒绝");

    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "ZeroSkill", List.of(1L), List.of(0)),
        "技能 ID 为 0 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "NegSkill", List.of(1L), List.of(-3)),
        "负数技能 ID 必须被拒绝");
    checkThrows(IllegalArgumentException.class,
        () -> dojo.savePreset(1001L, 0, "DupSkill", List.of(1L), List.of(5, 5)),
        "重复技能 ID 必须被拒绝");

    verifySqlitePersistenceAndEmptyDecode();
  }

  private static void verifySqlitePersistenceAndEmptyDecode() throws Exception {
    Path tempDir = Files.createTempDirectory("l032-dojo-qol-test-");
    Path dbPath = tempDir.resolve("dojo_security.db");
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try {
      String maxName = "P".repeat(DojoAndQolService.MAX_PRESET_NAME_LENGTH);
      List<Long> maxItems = buildLongRange(100L, DojoAndQolService.MAX_PRESET_ITEMS);
      List<Integer> maxSkills = buildIntRange(10, DojoAndQolService.MAX_PRESET_SKILLS);

      var writer = new DojoAndQolService();
      try (Connection conn = DriverManager.getConnection(url)) {
        var savedFull = writer.savePreset(conn, 2001L, 0, " " + maxName + " ", maxItems, maxSkills, 1000L);
        check(maxName.equals(savedFull.name())
                && savedFull.equippedItemUids().equals(maxItems)
                && savedFull.skillIds().equals(maxSkills),
            "达到长度与数量上限的合法预设应正常持久化");

        var savedEmpty = writer.savePreset(conn, 2001L, 1, "EmptySlot", List.of(), List.of(), 2000L);
        check(savedEmpty.equippedItemUids().isEmpty() && savedEmpty.skillIds().isEmpty(),
            "空装备与空技能列表应允许保存");
      }

      var reader = new DojoAndQolService();
      try (Connection conn = DriverManager.getConnection(url)) {
        var loadedFull = reader.swapPreset(conn, 2001L, 0);
        check(maxName.equals(loadedFull.name())
                && loadedFull.equippedItemUids().equals(maxItems)
                && loadedFull.skillIds().equals(maxSkills),
            "边界合法预设重开连接后应完整恢复");

        var loadedEmpty = reader.swapPreset(conn, 2001L, 1);
        check("EmptySlot".equals(loadedEmpty.name())
                && loadedEmpty.equippedItemUids().isEmpty()
                && loadedEmpty.skillIds().isEmpty(),
            "空字符串历史数据反序列化必须保持兼容并返回空列表");
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static List<Long> buildLongRange(long start, int count) {
    List<Long> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(start + i);
    }
    return out;
  }

  private static List<Integer> buildIntRange(int start, int count) {
    List<Integer> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(start + i);
    }
    return out;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void checkThrows(Class<? extends Throwable> expected, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + message + "] but got " + t, t);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + message + "]");
  }
}
