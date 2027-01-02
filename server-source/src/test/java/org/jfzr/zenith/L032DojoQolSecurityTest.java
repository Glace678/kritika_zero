/* 【模块职责】验证 DojoAndQolService 的重开时钟窗口、正时长 DPS 聚合与有界配装预设安全校验。
 * 【上游入口与下游输出】独立回归测试入口，覆盖边界拒绝与合法持久化/空列表反序列化契约。
 * 【线程模型与不变量】单线程执行，临时 SQLite 数据库创建在系统临时目录并在结束时清理。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅追加断言与边界用例，绝不放宽既有非法输入拒绝契约。
 */

package org.jfzr.zenith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.feature.WriteTxn;
import org.jfzr.feature.zenith.DojoAndQolService;

public final class L032DojoQolSecurityTest {
  private L032DojoQolSecurityTest() {}

  public static void main(String[] args) throws Exception {
    verifyRestartClockWindowAndStageIdBounds();
    verifyAggregateDojoBoundsAndPositiveDuration();
    verifyPresetValidationAndSqliteRoundTrip();
    verifyOuterTransactionCommitAndRollback();
    verifyDirtyRowReadBackRejectedWithoutCachePollution();
    verifyConcurrentEvictAndSaveNotClobberedBySwap();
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

  private static void verifyOuterTransactionCommitAndRollback() throws Exception {
    Path tempDir = Files.createTempDirectory("l032-dojo-outer-txn-");
    Path dbPath = tempDir.resolve("dojo_outer_txn.db");
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try {
      var dojo = new DojoAndQolService();
      try (Connection conn = DriverManager.getConnection(url)) {
        dojo.ensureSchema(conn);
        try (var outer = WriteTxn.withFiveSecondWait(conn)) {
          dojo.savePreset(conn, 3001L, 0, "WriteTxnCommitted", List.of(11L, 12L), List.of(1, 2), 1000L);
          outer.commit();
        }
        try (var outerRollback = WriteTxn.withFiveSecondWait(conn)) {
          dojo.savePreset(conn, 3001L, 1, "WriteTxnRolledBack", List.of(21L), List.of(3), 1100L);
          outerRollback.rollback();
        }
        checkThrows(IllegalArgumentException.class,
            () -> dojo.swapPreset(3001L, 1),
            "外层 WriteTxn 回滚后未提交预设不得残留于内存缓存");

        conn.setAutoCommit(false);
        dojo.savePreset(conn, 3002L, 0, "JdbcCommitted", List.of(31L), List.of(4), 1200L);
        conn.commit();
        dojo.savePreset(conn, 3002L, 1, "JdbcRolledBack", List.of(41L), List.of(5), 1300L);
        conn.rollback();
        conn.setAutoCommit(true);
        checkThrows(IllegalArgumentException.class,
            () -> dojo.swapPreset(3002L, 1),
            "外层 JDBC autoCommit=false 回滚后未提交预设不得残留于内存缓存");
      }

      var verifier = new DojoAndQolService();
      try (Connection reopened = DriverManager.getConnection(url)) {
        var committedWriteTxn = verifier.swapPreset(reopened, 3001L, 0);
        check("WriteTxnCommitted".equals(committedWriteTxn.name())
                && committedWriteTxn.equippedItemUids().equals(List.of(11L, 12L)),
            "外层 WriteTxn 提交的预设应持久化");
        checkThrows(IllegalArgumentException.class,
            () -> swapChecked(verifier, reopened, 3001L, 1),
            "外层 WriteTxn 回滚的预设不得落库");

        var committedJdbc = verifier.swapPreset(reopened, 3002L, 0);
        check("JdbcCommitted".equals(committedJdbc.name())
                && committedJdbc.equippedItemUids().equals(List.of(31L)),
            "外层 JDBC 事务提交的预设应持久化");
        checkThrows(IllegalArgumentException.class,
            () -> swapChecked(verifier, reopened, 3002L, 1),
            "外层 JDBC 事务回滚的预设不得落库");
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyDirtyRowReadBackRejectedWithoutCachePollution() throws Exception {
    Path tempDir = Files.createTempDirectory("l032-dojo-dirty-row-");
    Path dbPath = tempDir.resolve("dojo_dirty.db");
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try {
      var dojo = new DojoAndQolService();
      try (Connection conn = DriverManager.getConnection(url);
          var st = conn.createStatement()) {
        dojo.ensureSchema(conn);
        String oversizedItems = String.join(",",
            buildLongRange(1L, DojoAndQolService.MAX_PRESET_ITEMS + 1).stream().map(String::valueOf).toList());
        st.execute("INSERT INTO p14_dojo_loadout_preset VALUES "
            + "(4001, 0, '   ', '1,2', '1', 1000),"
            + "(4001, 1, 'DupItem', '10,10', '1', 1000),"
            + "(4001, 2, 'ZeroItem', '0', '1', 1000),"
            + "(4001, 3, 'NegSkill', '1', '-3', 1000),"
            + "(4001, 4, 'DupSkill', '1', '7,7', 1000),"
            + "(4001, 5, 'TooManyItems', '" + oversizedItems + "', '1', 1000)");

        for (int slot = 0; slot <= 5; slot++) {
          int currentSlot = slot;
          checkThrows(IllegalArgumentException.class,
              () -> swapChecked(dojo, conn, 4001L, currentSlot),
              "脏行 slot=" + currentSlot + " 必须在 swapPreset(conn) 读回边界被拒绝");
          checkThrows(IllegalArgumentException.class,
              () -> dojo.swapPreset(4001L, currentSlot),
              "被拒绝的脏行 slot=" + currentSlot + " 绝不得污染内存缓存");
        }
        checkThrows(IllegalArgumentException.class,
            () -> listChecked(dojo, conn, 4001L),
            "包含脏行的 listPresets(conn) 必须抛出 IllegalArgumentException");
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyConcurrentEvictAndSaveNotClobberedBySwap() throws Exception {
    Path tempDir = Files.createTempDirectory("l032-dojo-race-");
    Path dbPath = tempDir.resolve("dojo_race.db");
    String url = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    try {
      var dojo = new DojoAndQolService();
      try (Connection conn = DriverManager.getConnection(url)) {
        dojo.savePreset(conn, 5001L, 0, "OldPreset", List.of(101L), List.of(11), 1000L);

        AtomicBoolean evictedDuringRead = new AtomicBoolean(false);
        Connection evictOnSelect = interceptPresetSelect(conn, () -> {
          if (evictedDuringRead.compareAndSet(false, true)) {
            dojo.evictCharacter(5001L);
          }
        });
        var loaded = dojo.swapPreset(evictOnSelect, 5001L, 0);
        check("OldPreset".equals(loaded.name()) && evictedDuringRead.get(),
            "拦截代理应触发并发驱逐并返回读回结果");
        checkThrows(IllegalArgumentException.class,
            () -> dojo.swapPreset(5001L, 0),
            "并发 evictCharacter 后旧 swapPreset(conn) 绝不得将角色复活回内存缓存");

        AtomicBoolean savedDuringRead = new AtomicBoolean(false);
        Connection saveOnSelect = interceptPresetSelect(conn, () -> {
          if (savedDuringRead.compareAndSet(false, true)) {
            dojo.savePreset(5001L, 0, "FreshPreset", List.of(999L), List.of(99));
          }
        });
        var staleRead = dojo.swapPreset(saveOnSelect, 5001L, 0);
        check("OldPreset".equals(staleRead.name()) && savedDuringRead.get(),
            "拦截代理应触发并发 savePreset");
        var cached = dojo.swapPreset(5001L, 0);
        check("FreshPreset".equals(cached.name()) && cached.equippedItemUids().equals(List.of(999L)),
            "并发 savePreset 写入的新缓存绝不得被旧 swapPreset(conn) 回填覆盖");
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static Connection interceptPresetSelect(Connection delegate, Runnable onPresetSelect) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())
              && args != null
              && args.length > 0
              && args[0] instanceof String sql
              && sql.contains("SELECT name, equipped_item_uids, skill_ids")) {
            onPresetSelect.run();
          }
          return method.invoke(delegate, args);
        });
  }

  private static void swapChecked(DojoAndQolService dojo, Connection conn, long charId, int slot) {
    try {
      dojo.swapPreset(conn, charId, slot);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static void listChecked(DojoAndQolService dojo, Connection conn, long charId) {
    try {
      dojo.listPresets(conn, charId);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(e);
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
