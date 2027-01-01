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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
import org.jfzr.forensics.L119ReadOnlySnapshotReader.SnapshotReadConfig;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.TimestampResolution;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.TransferEdge;

public final class L119BotClusterCorrelatorTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testMacro500msFingerprint();
    testMacro1000msFingerprint();
    testHumanHighEntropyFingerprint();
    testTrigramSimilarityAndHourlyHeatmap();
    testEdgeCasesEmptySingleAndWrapAround();
    testReadOnlySnapshotRejectsWritableConnection();
    testReadOnlySnapshotFullAndDegradedReads();
    testTimezoneNormalizationAndQuestDedup();
    testMerchantSaleFilteringAndLegacyOptIn();
    testTimestampOverflowAndArbitraryFractionalSeconds();
    testSecondLevelResolutionDegradationOnMacroAndHuman();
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
        assertTrue(
            data.resolution() == TimestampResolution.SECOND_LEVEL,
            "SQLite 快照默认分辨率应为 SECOND_LEVEL");
        assertTrue(data.accountTelemetry().size() == 2, "完整库应读取到 2 个账号的遥测序列");
        AccountTelemetry acc10 = data.accountTelemetry().get(10L);
        assertTrue(
            acc10 != null && acc10.events().size() == 4,
            "默认过滤卖店旧时间后，账号 10 应包含 4 条动作事件，实际: "
                + (acc10 == null ? "null" : acc10.events().size()));
        assertTrue(
            acc10.resolution() == TimestampResolution.SECOND_LEVEL,
            "AccountTelemetry 分辨率应为 SECOND_LEVEL");
        assertTrue(
            L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER.equals(
                    acc10.events().get(0).actionCode())
                && L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT.equals(
                    acc10.events().get(1).actionCode())
                && L119BehaviorFingerprintExtractor.ACTION_QUEST_COMPLETE.equals(
                    acc10.events().get(2).actionCode())
                && L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT.equals(
                    acc10.events().get(3).actionCode()),
            "UTC+8 进图与 UTC 任务归一化后事件顺序应为 DUNGEON_ENTER -> QUEST_ACCEPT -> QUEST_COMPLETE -> QUEST_SUBMIT");
        assertTrue(
            data.diagnostics().skippedMerchantSaleRows() == 1L,
            "默认配置应跳过 1 条 track2_merchant_sale 记录");
        BehaviorFingerprint fp10 = L119BehaviorFingerprintExtractor.extract(acc10);
        assertTrue(
            fp10.eventCount() == 4
                && fp10.trigramCounts().size() == 2
                && fp10.resolution() == TimestampResolution.SECOND_LEVEL
                && !fp10.subSecondMetricsAvailable()
                && Double.isNaN(fp10.iaiEntropyBits())
                && fp10.fftPeak().dominantFrequencyHz() == 0.0,
            "SECOND_LEVEL 快照抽取指纹应禁用亚秒熵与 FFT 并保留 3-gram");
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
      // 生产库 character_dungeon_entry.entered_at 为 UTC+8，18:00:00 对应 10:00:00 UTC。
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(101, 'Stg01', '2026-10-15 18:00:00')");
      stmt.execute(
          "INSERT INTO character_quest_history(character_id, quest_id, accepted_at, completed_at, submitted_at) "
              + "VALUES(101, 'Q01', '2026-10-15 10:00:05', '2026-10-15 10:01:00', '2026-10-15 10:01:05')");
      stmt.execute(
          "INSERT INTO track2_merchant_sale(owner, vendor, created_at) "
              + "VALUES(101, 'NpcShop', '2026-10-12 08:00:00')");
      stmt.execute(
          "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
              + "VALUES(201, 'Stg02', '2026-10-15 18:03:00')");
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

  private static void testTimezoneNormalizationAndQuestDedup() throws Exception {
    Path workDir = Files.createTempDirectory("l119-tz-dedup-");
    try {
      Path dbPath = workDir.resolve("probe3a.db");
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
        stmt.execute("INSERT INTO game_character VALUES(301, 30, 'Probe3a')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(301, 'Stg01', '2026-10-15 18:00:00')");
        stmt.execute(
            "INSERT INTO character_quest_history(character_id, quest_id, accepted_at, completed_at, submitted_at) "
                + "VALUES(301, 'Q3a', '2026-10-15 10:00:05', '2026-10-15 10:00:10', '2026-10-15 10:00:10')");
      }
      try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData data = L119ReadOnlySnapshotReader.readSnapshot(conn);
        AccountTelemetry acc30 = data.accountTelemetry().get(30L);
        assertTrue(
            acc30 != null && acc30.events().size() == 3,
            "时区归一化与重复任务完成去重后应为 3 条事件，实际: "
                + (acc30 == null ? "null" : acc30.events().size()));
        assertTrue(
            L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER.equals(
                    acc30.events().get(0).actionCode())
                && L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT.equals(
                    acc30.events().get(1).actionCode())
                && L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT.equals(
                    acc30.events().get(2).actionCode()),
            "归一化排序后必须为 DUNGEON_ENTER -> QUEST_ACCEPT -> QUEST_SUBMIT");
        long t0 = Instant.parse("2026-10-15T10:00:00Z").toEpochMilli();
        assertTrue(
            acc30.events().get(0).timestampMs() == t0
                && acc30.events().get(1).timestampMs() == t0 + 5_000L
                && acc30.events().get(2).timestampMs() == t0 + 10_000L,
            "时间戳必须零漂移对齐到 10:00:00Z / 10:00:05Z / 10:00:10Z");
        assertTrue(
            data.diagnostics().deduplicatedQuestCompleteEvents() == 1L,
            "completed_at == submitted_at 应记录 1 次任务完成去重");
        BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(acc30);
        assertTrue(
            Math.abs(fp.iaiMeanMs() - 5_000.0) < 1e-6,
            "真实 10s 序列平均间隔应恢复为 5000.0 ms，实际: " + fp.iaiMeanMs());
        assertTrue(
            fp.trigramCounts().getOrDefault("DUNGEON_ENTER->QUEST_ACCEPT->QUEST_SUBMIT", 0) == 1,
            "3-gram 必须准确反映 DUNGEON_ENTER->QUEST_ACCEPT->QUEST_SUBMIT");
      }
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testMerchantSaleFilteringAndLegacyOptIn() throws Exception {
    Path workDir = Files.createTempDirectory("l119-merchant-filter-");
    try {
      Path dbPath = workDir.resolve("merchant.db");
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
            "CREATE TABLE track2_merchant_sale("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, "
                + "vendor TEXT NOT NULL, created_at TEXT)");
        stmt.execute("INSERT INTO game_character VALUES(401, 40, 'Seller')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(401, 'Stg01', '2026-10-15 18:00:00')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(401, 'Stg01', '2026-10-15 18:00:10')");
        stmt.execute(
            "INSERT INTO track2_merchant_sale(owner, vendor, created_at) "
                + "VALUES(401, 'NpcShop', '2026-10-12 10:00:00')");
      }
      try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData defaultData = L119ReadOnlySnapshotReader.readSnapshot(conn);
        AccountTelemetry acc40 = defaultData.accountTelemetry().get(40L);
        assertTrue(acc40 != null && acc40.events().size() == 2, "默认配置应过滤卖店旧时间");
        assertTrue(
            acc40.events().stream()
                .noneMatch(
                    e -> L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE.equals(e.actionCode())),
            "默认配置下行为事件不得包含 ACTION_MERCHANT_SALE");
        assertTrue(
            defaultData.diagnostics().skippedMerchantSaleRows() == 1L,
            "diagnostics.skippedMerchantSaleRows 应为 1");
        BehaviorFingerprint fp = L119BehaviorFingerprintExtractor.extract(acc40);
        assertTrue(
            Math.abs(fp.iaiMeanMs() - 10_000.0) < 1e-6,
            "过滤卖店旧时间后 iaiMeanMs 不应被拉大，实际: " + fp.iaiMeanMs());

        SnapshotReadConfig legacyOptIn =
            new SnapshotReadConfig(ZoneOffset.ofHours(8), ZoneOffset.UTC, ZoneOffset.UTC, true, true);
        SnapshotData legacyData = L119ReadOnlySnapshotReader.readSnapshot(conn, legacyOptIn);
        AccountTelemetry legacyAcc40 = legacyData.accountTelemetry().get(40L);
        assertTrue(
            legacyAcc40.events().stream()
                .anyMatch(
                    e ->
                        L119ReadOnlySnapshotReader.ACTION_ITEM_ACQUIRED_LEGACY.equals(
                            e.actionCode())),
            "显式开启回溯开关时应使用隔离标签 ITEM_ACQUIRED_LEGACY");
        assertTrue(
            legacyAcc40.events().stream()
                .noneMatch(
                    e -> L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE.equals(e.actionCode())),
            "显式开启回溯开关时仍不得冒充 ACTION_MERCHANT_SALE");
      }
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testTimestampOverflowAndArbitraryFractionalSeconds() throws Exception {
    Path workDir = Files.createTempDirectory("l119-ts-parse-");
    try {
      Path dbPath = workDir.resolve("dirty-ts.db");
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
        stmt.execute("INSERT INTO game_character VALUES(501, 50, 'DirtyTs')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(501, 'Stg01', '99999999999999999999')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(501, 'Stg01', '9999999999999999999')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(501, 'Stg01', '2026-10-15 18:00:01.5')");
        stmt.execute(
            "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                + "VALUES(501, 'Stg01', '2026-10-15 18:00:02.123456')");
      }
      try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData data = L119ReadOnlySnapshotReader.readSnapshot(conn);
        assertTrue(
            data.diagnostics().skippedInvalidTimestamps() == 2L,
            "20 位与超 Long.MAX_VALUE 的 19 位数字应安全跳过并计入 skippedInvalidTimestamps == 2，实际: "
                + data.diagnostics().skippedInvalidTimestamps());
        AccountTelemetry acc50 = data.accountTelemetry().get(50L);
        assertTrue(acc50 != null && acc50.events().size() == 2, "有效小数秒记录应解析出 2 条事件");
        long expectedHalfSec = Instant.parse("2026-10-15T10:00:01.500Z").toEpochMilli();
        long expectedMicros = Instant.parse("2026-10-15T10:00:02.123Z").toEpochMilli();
        assertTrue(
            acc50.events().get(0).timestampMs() == expectedHalfSec
                && acc50.events().get(1).timestampMs() == expectedMicros,
            "任意小数秒 .5 与 .123456 应准确解析为毫秒时间戳");
      }

      assertTrue(
          L119ReadOnlySnapshotReader.parseTimestampMs("-1760522580", ZoneOffset.UTC) == -1L,
          "负值数字时间戳必须返回 -1L");
      assertTrue(
          L119ReadOnlySnapshotReader.parseTimestampMs("2026-10-15 10:00:02.123456789", ZoneOffset.UTC)
              == Instant.parse("2026-10-15T10:00:02.123Z").toEpochMilli(),
          "9 位纳秒小数应准确截断为毫秒时间戳");
      assertTrue(
          L119ReadOnlySnapshotReader.parseTimestampMs(
                  "2026-10-15T18:00:00+08:00", ZoneOffset.ofHours(-5))
              == Instant.parse("2026-10-15T10:00:00Z").toEpochMilli(),
          "带显式时区偏移的 ISO-8601 字符串不得被 naiveOffset 覆盖");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void testSecondLevelResolutionDegradationOnMacroAndHuman() throws Exception {
    Path workDir = Files.createTempDirectory("l119-sec-degrade-");
    DateTimeFormatter sqliteUtc8 =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.ofHours(8));
    try {
      Path dbPath = workDir.resolve("probe2.db");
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
            "CREATE TABLE trade_sessions("
                + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
                + "partner_id INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        stmt.execute(
            "CREATE TABLE trade_escrow_currency("
                + "trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL, "
                + "asset TEXT NOT NULL, amount INTEGER NOT NULL, state TEXT NOT NULL)");
        stmt.execute("INSERT INTO game_character VALUES(601, 60, 'Macro500ms')");
        stmt.execute("INSERT INTO game_character VALUES(602, 61, 'Human200')");

        long baseMs = 1_760_000_000_000L;
        for (int i = 0; i < 60; i++) {
          String ts = sqliteUtc8.format(Instant.ofEpochMilli(baseMs + i * 500L));
          stmt.execute(
              "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                  + "VALUES(601, 'Stg01', '" + ts + "')");
        }
        Random random = new Random(20261230L);
        long nowMs = baseMs;
        for (int i = 0; i < 200; i++) {
          nowMs += 50L + random.nextInt(4950);
          String ts = sqliteUtc8.format(Instant.ofEpochMilli(nowMs));
          stmt.execute(
              "INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) "
                  + "VALUES(602, 'Stg01', '" + ts + "')");
        }
        stmt.execute(
            "INSERT INTO trade_sessions VALUES('tr-sec', 601, 602, 'COMMITTED', 1760000100)");
        stmt.execute(
            "INSERT INTO trade_escrow_currency VALUES('tr-sec', 601, 'GOLD', 250000, 'SETTLED')");
      }
      try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
          Connection conn = roDb.open()) {
        SnapshotData data = L119ReadOnlySnapshotReader.readSnapshot(conn);
        BehaviorFingerprint macroFp =
            L119BehaviorFingerprintExtractor.extract(data.accountTelemetry().get(60L));
        BehaviorFingerprint humanFp =
            L119BehaviorFingerprintExtractor.extract(data.accountTelemetry().get(61L));
        assertTrue(
            macroFp.resolution() == TimestampResolution.SECOND_LEVEL
                && !macroFp.subSecondMetricsAvailable()
                && macroFp.fftPeak().dominantFrequencyHz() == 0.0
                && Double.isNaN(macroFp.iaiEntropyBits()),
            "1 秒精度 500ms 宏快照必须降级禁用 FFT（不得报 1.0156 Hz 混叠峰）与 50ms IAI 细桶熵");
        assertTrue(
            humanFp.resolution() == TimestampResolution.SECOND_LEVEL
                && !humanFp.subSecondMetricsAvailable()
                && humanFp.fftPeak().dominantFrequencyHz() == 0.0
                && Double.isNaN(humanFp.iaiEntropyBits()),
            "1 秒精度 200 条人类快照必须降级禁用 50ms IAI 细桶熵（不得触发 < 4.0 bit 假低熵）");
        assertTrue(
            !macroFp.trigramCounts().isEmpty()
                && !humanFp.trigramCounts().isEmpty()
                && humanFp.continuousActiveHourRatio() > 0.0
                && data.transferEdges().size() == 1,
            "降级模式下 trigramCounts、hourlyActivity 与 transferEdges 必须正常产出");
      }
    } finally {
      deleteTree(workDir);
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
