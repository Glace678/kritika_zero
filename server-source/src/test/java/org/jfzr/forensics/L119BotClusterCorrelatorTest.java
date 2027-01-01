/* 【模块职责】验证 L119BehaviorFingerprintExtractor 单账号时序指纹算法与 L119ReadOnlySnapshotReader 只读快照适配契约。
 * 【上游入口与下游输出】独立回归测试入口，构造合成时序样本与临时 SQLite 只读快照验证 FFT、熵值、3-gram、热力向量与缺表降级。
 * 【线程模型与不变量】所有临时 SQLite 文件在系统临时目录隔离创建并在 finally 中清理，不依赖仓库外部数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L119 取证组件后必须运行本测试并保持 0 退出码。
 */

package org.jfzr.forensics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.forensics.L119BehaviorFingerprintExtractor.ActionEvent;
import org.jfzr.forensics.L119BehaviorFingerprintExtractor.BehaviorFingerprint;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.AccountTelemetry;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.SnapshotData;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.TransferEdge;

public final class L119BotClusterCorrelatorTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testMacro500msFingerprint();
    testMacro1000msFingerprint();
    testHumanHighEntropyFingerprint();
    testTrigramSimilarityAndHourlyHeatmap();
    testEdgeCasesEmptySingleAndWrapAround();
    testSparseHumanZeroFftGate();
    testMultiDaySingleLoginDoesNotFoldContinuousHours();
    testReadOnlySnapshotRejectsWritableConnection();
    testReadOnlySnapshotFullAndDegradedReads();
    System.out.println("PASS L119BotClusterCorrelatorTest (" + assertions + " assertions)");
  }

  private static void testMacro500msFingerprint() {
    long baseMs = 1_760_000_000_000L;
    List<ActionEvent> events = new ArrayList<>();
    for (int i = 0; i < 60; i++) {
      String code =
          (i % 2 == 0)
              ? L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER
              : L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE;
      events.add(new ActionEvent(baseMs + i * 500L, code));
    }
    BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(1001L, events);
    assertTrue(
        Math.abs(fp.fftPeak().dominantFrequencyHz() - 2.0) <= 0.1,
        "500ms 宏脚本 FFT 主频应落在 2.0 ± 0.1 Hz，实际: " + fp.fftPeak().dominantFrequencyHz());
    assertTrue(
        fp.fftPeak().peakToAverageRatio() > 5.0,
        "500ms 宏脚本 FFT 峰均比应 > 5.0，实际: " + fp.fftPeak().peakToAverageRatio());
    assertTrue(
        fp.iaiEntropyBits() < 1.8,
        "500ms 宏脚本 IAI 熵应 < 1.8 bit，实际: " + fp.iaiEntropyBits());
    assertTrue(
        Math.abs(fp.iaiMeanMs() - 500.0) < 1e-6,
        "500ms 宏脚本 IAI 均值应为 500ms，实际: " + fp.iaiMeanMs());
  }

  private static void testMacro1000msFingerprint() {
    long baseMs = 1_760_000_000_000L;
    List<ActionEvent> events = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      events.add(
          new ActionEvent(baseMs + i * 1000L, L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT));
    }
    BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(1002L, events);
    assertTrue(
        Math.abs(fp.fftPeak().dominantFrequencyHz() - 1.0) <= 0.1,
        "1000ms 宏脚本 FFT 主频应落在 1.0 ± 0.1 Hz，实际: " + fp.fftPeak().dominantFrequencyHz());
    assertTrue(
        fp.fftPeak().peakToAverageRatio() > 5.0,
        "1000ms 宏脚本 FFT 峰均比应 > 5.0，实际: " + fp.fftPeak().peakToAverageRatio());
    assertTrue(
        fp.iaiEntropyBits() < 1.8,
        "1000ms 宏脚本 IAI 熵应 < 1.8 bit，实际: " + fp.iaiEntropyBits());
  }

  private static void testHumanHighEntropyFingerprint() {
    Random random = new Random(20261230L);
    long nowMs = 1_760_000_000_000L;
    List<ActionEvent> events = new ArrayList<>();
    String[] codes = {
      L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER,
      L119BehaviorFingerprintExtractor.ACTION_DUNGEON_EXIT,
      L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT,
      L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT,
      L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE
    };
    for (int i = 0; i < 200; i++) {
      nowMs += 50L + random.nextInt(4950);
      events.add(new ActionEvent(nowMs, codes[random.nextInt(codes.length)]));
    }
    BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(2001L, events);
    assertTrue(
        fp.iaiEntropyBits() > 4.0,
        "正常人类高熵操作序列熵值应 > 4.0 bit，实际: " + fp.iaiEntropyBits());
    assertTrue(fp.iaiVarianceMs() > 100_000.0, "人类操作间隔方差应显著大于 0");
  }

  private static void testTrigramSimilarityAndHourlyHeatmap() {
    long dayStartMs = 1_760_054_400_000L; // 2025-10-10T00:00:00Z
    List<ActionEvent> botA = buildAllDayRoutine(dayStartMs);
    List<ActionEvent> botB = buildAllDayRoutine(dayStartMs + 5000L);
    List<ActionEvent> casual = new ArrayList<>();
    for (int h = 19; h < 22; h++) {
      casual.add(
          new ActionEvent(
              dayStartMs + h * 3_600_000L, L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT));
      casual.add(
          new ActionEvent(
              dayStartMs + h * 3_600_000L + 60_000L,
              L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT));
    }

    BehaviorFingerprint fpA = L119BehaviorFingerprintExtractor.extract(3001L, botA);
    BehaviorFingerprint fpB = L119BehaviorFingerprintExtractor.extract(3002L, botB);
    BehaviorFingerprint fpCasual = L119BehaviorFingerprintExtractor.extract(3003L, casual);

    double sameRoutineSim =
        L119BehaviorFingerprintExtractor.trigramCosineSimilarity(
            fpA.trigramCounts(), fpB.trigramCounts());
    double diffRoutineSim =
        L119BehaviorFingerprintExtractor.trigramCosineSimilarity(
            fpA.trigramCounts(), fpCasual.trigramCounts());

    assertTrue(sameRoutineSim > 0.99, "同脚本 3-gram 余弦相似度应接近 1.0，实际: " + sameRoutineSim);
    assertTrue(diffRoutineSim < 0.2, "不同行为模式 3-gram 余弦相似度应较低，实际: " + diffRoutineSim);
    assertTrue(
        Math.abs(fpA.continuousActiveHourRatio() - 1.0) < 1e-9,
        "24 小时全天候脚本连续活跃占比应为 1.0，实际: " + fpA.continuousActiveHourRatio());
    assertTrue(
        Math.abs(fpCasual.continuousActiveHourRatio() - (3.0 / 24.0)) < 1e-9,
        "3 小时活跃玩家连续活跃占比应为 3/24，实际: " + fpCasual.continuousActiveHourRatio());
  }

  private static List<ActionEvent> buildAllDayRoutine(long dayStartMs) {
    List<ActionEvent> events = new ArrayList<>();
    for (int h = 0; h < 24; h++) {
      long base = dayStartMs + h * 3_600_000L;
      events.add(new ActionEvent(base, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER));
      events.add(new ActionEvent(base + 120_000L, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_EXIT));
      events.add(
          new ActionEvent(base + 150_000L, L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE));
    }
    return events;
  }

  private static void testEdgeCasesEmptySingleAndWrapAround() {
    BehaviorFingerprint emptyFp = L119BehaviorFingerprintExtractor.extract(4001L, List.of());
    assertTrue(emptyFp.eventCount() == 0 && emptyFp.iaiEntropyBits() == 0.0, "空序列应返回零指纹");

    long dayStartMs = 1_760_054_400_000L; // 2025-10-10T00:00:00Z
    List<ActionEvent> wrapEvents = new ArrayList<>();
    wrapEvents.add(
        new ActionEvent(dayStartMs + 22 * 3_600_000L, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER));
    wrapEvents.add(
        new ActionEvent(dayStartMs + 23 * 3_600_000L, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_EXIT));
    wrapEvents.add(
        new ActionEvent(dayStartMs + 24 * 3_600_000L, L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT));
    wrapEvents.add(
        new ActionEvent(dayStartMs + 25 * 3_600_000L, L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT));
    Collections.reverse(wrapEvents);
    BehaviorFingerprint wrapFp = L119BehaviorFingerprintExtractor.extract(4002L, wrapEvents);
    assertTrue(
        Math.abs(wrapFp.continuousActiveHourRatio() - (4.0 / 24.0)) < 1e-9,
        "跨零点连续 4 小时活跃（22,23,0,1）应正确回绕计算为 4/24，实际: " + wrapFp.continuousActiveHourRatio());
    assertTrue(wrapFp.trigramCounts().size() == 2, "乱序输入排序后应提取 2 个 3-gram");
  }

  private static void testSparseHumanZeroFftGate() {
    long baseMs = 1_760_000_000_000L;
    List<ActionEvent> twoEvents5Min =
        List.of(
            new ActionEvent(baseMs, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER),
            new ActionEvent(baseMs + 300_000L, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER));
    BehaviorFingerprint fp5Min = L119BehaviorFingerprintExtractor.extract(4101L, twoEvents5Min);
    assertTrue(
        fp5Min.fftPeak().peakToAverageRatio() == 0.0 && fp5Min.fftPeak().dominantBin() == 0,
        "2 事件相隔 5 分钟应被门控为零峰，实际: " + fp5Min.fftPeak());

    List<ActionEvent> twoEvents0Ms =
        List.of(
            new ActionEvent(baseMs, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER),
            new ActionEvent(baseMs, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_EXIT));
    BehaviorFingerprint fp0Ms = L119BehaviorFingerprintExtractor.extract(4102L, twoEvents0Ms);
    assertTrue(
        fp0Ms.fftPeak().peakToAverageRatio() == 0.0 && fp0Ms.fftPeak().dominantBin() == 0,
        "2 事件 0ms 间隔应被门控为零峰，实际: " + fp0Ms.fftPeak());

    Random rng = new Random(20261231L);
    List<ActionEvent> twentyEventsSparse = new ArrayList<>(20);
    long ts = baseMs;
    for (int i = 0; i < 20; i++) {
      twentyEventsSparse.add(
          new ActionEvent(ts, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER));
      ts += 180_000L + rng.nextInt(300_001);
    }
    BehaviorFingerprint fpSparse =
        L119BehaviorFingerprintExtractor.extract(4103L, twentyEventsSparse);
    assertTrue(
        fpSparse.fftPeak().peakToAverageRatio() == 0.0 && fpSparse.fftPeak().dominantBin() == 0,
        "20 事件 3-8 分钟间隔稀疏人类应被门控为零峰，实际: " + fpSparse.fftPeak());
  }

  private static void testMultiDaySingleLoginDoesNotFoldContinuousHours() {
    long dayStartMs = 1_760_054_400_000L; // 2025-10-10T00:00:00Z
    List<ActionEvent> events = new ArrayList<>(24);
    for (int day = 0; day < 24; day++) {
      long ts = dayStartMs + day * 24L * 3_600_000L + day * 3_600_000L;
      events.add(new ActionEvent(ts, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER));
    }
    BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(4104L, events);
    assertTrue(
        Math.abs(fp.continuousActiveHourRatio() - (1.0 / 24.0)) < 1e-9,
        "24 天每天 1 次顺延 1 小时登录的连续活跃占比应为 1/24，实际: "
            + fp.continuousActiveHourRatio());
  }

  private static void testReadOnlySnapshotRejectsWritableConnection() throws Exception {
    Path workDir = Files.createTempDirectory("l119-ro-reject-");
    try {
      Path dbPath = workDir.resolve("writable.db");
      try (Database writableDb = new Database(dbPath.toString());
          Connection conn = writableDb.open()) {
        boolean rejected = false;
        try {
          L119ReadOnlySnapshotReader.readSnapshot(conn);
        } catch (IllegalStateException expected) {
          rejected = true;
        }
        assertTrue(rejected, "非只读连接必须被 L119ReadOnlySnapshotReader 抛出 IllegalStateException 拒绝");
      }
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testReadOnlySnapshotFullAndDegradedReads() throws Exception {
    Path workDir = Files.createTempDirectory("l119-ro-snapshot-");
    try {
      Path fullDbPath = workDir.resolve("full.db");
      seedFullSnapshotDb(fullDbPath);
      try (Database roDb = Database.readOnlySnapshot(fullDbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData data = L119ReadOnlySnapshotReader.readSnapshot(conn);
        assertTrue(data.accountTelemetry().size() == 2, "完整库应读取到 2 个账号的遥测序列");
        AccountTelemetry acc10 = data.accountTelemetry().get(10L);
        assertTrue(acc10 != null && acc10.events().size() == 5, "账号 10 应包含 5 条动作事件");
        BehaviorFingerprint fp10 =
            L119BehaviorFingerprintExtractor.extract(acc10.accountId(), acc10.events());
        assertTrue(fp10.eventCount() == 5 && fp10.trigramCounts().size() == 3, "快照遥测应可直接抽取指纹与 3-gram");
        assertTrue(data.transferEdges().size() == 1, "完整库应读取到 1 条已结算交易货币流转边");
        TransferEdge edge = data.transferEdges().get(0);
        assertTrue(
            edge.fromAccountId() == 10L
                && edge.toAccountId() == 20L
                && "GOLD".equals(edge.asset())
                && edge.amount() == 500_000L,
            "交易流转边应准确映射账号 10 -> 账号 20 的 500000 GOLD");
      }

      Path minimalDbPath = workDir.resolve("minimal.db");
      seedMinimalDegradedDb(minimalDbPath);
      try (Database roDb = Database.readOnlySnapshot(minimalDbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData degraded = L119ReadOnlySnapshotReader.readSnapshot(conn);
        assertTrue(degraded.accountTelemetry().size() == 1, "缺表精简库应安全降级读取 1 个账号");
        assertTrue(
            degraded.accountTelemetry().get(99L).events().size() == 2,
            "缺表精简库应从仅存的 character_dungeon_entry 读取 2 条进图记录");
        assertTrue(degraded.transferEdges().isEmpty(), "缺失交易表时 transferEdges 应安全降级为空");
      }

      Path emptyDbPath = workDir.resolve("empty.db");
      try (Database initEmpty = new Database(emptyDbPath.toString())) {
        // 仅初始化空 SQLite 文件以验证缺失 game_character 时的安全降级。
      }
      try (Database roDb = Database.readOnlySnapshot(emptyDbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData emptyData = L119ReadOnlySnapshotReader.readSnapshot(conn);
        assertTrue(
            emptyData.accountTelemetry().isEmpty() && emptyData.transferEdges().isEmpty(),
            "缺失 game_character 的空库应安全返回空快照");
      }
    } finally {
      deleteTree(workDir);
    }
  }

  private static void seedFullSnapshotDb(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT NOT NULL, entered_at TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE character_quest_history("
              + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, "
              + "accepted_at TEXT, completed_at TEXT, submitted_at TEXT)");
      stmt.execute(
          "CREATE TABLE track2_merchant_sale("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
              + "vendor TEXT NOT NULL, created_at TEXT)");
      stmt.execute(
          "CREATE TABLE trade_sessions("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
              + "partner_id INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      stmt.execute(
          "CREATE TABLE trade_escrow_currency("
              + "trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL, "
              + "asset TEXT NOT NULL, amount INTEGER NOT NULL, state TEXT NOT NULL)");

      stmt.execute("INSERT INTO game_character VALUES(101, 10, 'BotA')");
      stmt.execute("INSERT INTO game_character VALUES(201, 20, 'MuleB')");
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(101, 'Stg01', '2026-10-15 10:00:00')");
      stmt.execute(
          "INSERT INTO character_quest_history(character_id, quest_id, accepted_at, completed_at, submitted_at) "
              + "VALUES(101, 'Q01', '2026-10-15 10:00:05', '2026-10-15 10:01:00', '2026-10-15 10:01:05')");
      stmt.execute(
          "INSERT INTO track2_merchant_sale(owner, vendor, created_at) "
              + "VALUES(101, 'NpcShop', '2026-10-15 10:02:00')");
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(201, 'Stg02', '2026-10-15 10:03:00')");
      stmt.execute(
          "INSERT INTO trade_sessions VALUES('tr-1', 101, 201, 'COMMITTED', 1760522580)");
      stmt.execute(
          "INSERT INTO trade_escrow_currency VALUES('tr-1', 101, 'GOLD', 500000, 'SETTLED')");
      stmt.execute(
          "INSERT INTO trade_sessions VALUES('tr-2', 101, 201, 'ROLLED_BACK', 1760522600)");
      stmt.execute(
          "INSERT INTO trade_escrow_currency VALUES('tr-2', 101, 'GOLD', 100000, 'RETURNED')");
    }
  }

  private static void seedMinimalDegradedDb(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "stage_id TEXT NOT NULL, entered_at TEXT NOT NULL)");
      stmt.execute("INSERT INTO game_character VALUES(901, 99, 'SparseBot')");
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(901, 'Stg01', '2026-10-15 11:00:00')");
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(901, 'Stg01', '2026-10-15 11:00:01')");
    }
  }

  private static void assertTrue(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException failure) {
          throw new UncheckedIOException("Failed to clean temporary test path: " + path, failure);
        }
      });
    }
  }
}
