// 【模块职责】32 线程实弹竞态压测套件，复现并对照验证 L089 提交后发布乱序、装备快照倒退与技能实例写锁放大。
// 【上游入口与下游输出】独立 main 入口运行；直接调用 L089_CharacterStatePublishGuard、Session、EquipmentSnapshot 与 SkillInstanceDao。
// 【线程模型与不变量】32 线程并发压测使用临时 SQLite 数据库并在结束时清理，不修改任何存量业务文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后使用 JDK 21 javac 编译并运行 main 入口，退出码 0 表示全部通过。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.redteam.guards.L089_CharacterStatePublishGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L089_ClassChangeSkillResetRaceTest_PR1229 {
  private static final int THREADS = 32;
  private static final int PUBLISH_ROUNDS_PER_THREAD = 6;
  private static final int SNAPSHOT_ROUNDS_PER_THREAD = 10;
  private static final int BATCH_SKILL_COUNT = 12;
  private static final long TARGET_CHARACTER_ID = 89001L;

  private static final int[] PROMOTION_OPCODES = {6821, 9317, 6821, 6267, 9317};
  private static final int[] SKILL_LEARN_OPCODES = {6821, 9317, 16799};
  private static final int[] SKILL_RESET_OPCODES = {60812, 6821, 6267, 9317, 0xFE35, 0x3725};

  private record FrameEvent(long publishId, String flow, int stepIndex, int stepTotal, int opcode) {}

  public static void main(String[] args) throws Exception {
    System.out.println("=== L089 32-Thread Live Concurrency Race Suite ===");
    verifyPostCommitPublishOrderingRace();
    verifyEquipmentSnapshotTearingAndRollbackRace();
    verifySkillInstanceBatchWriteTxnRace();
    System.out.println("PASS L089_ClassChangeSkillResetRaceTest: all 3 live 32-thread scenarios verified.");
  }

  private static void verifyPostCommitPublishOrderingRace() throws Exception {
    int unprotectedInterleavings = runPublishOrderingScenario(false);
    int guardedInterleavings = runPublishOrderingScenario(true);

    System.out.printf(
        "[Scenario 1 - Post-Commit Publish Ordering] threads=%d unprotectedInterleavings=%d"
            + " guardedInterleavings=%d%n",
        THREADS, unprotectedInterleavings, guardedInterleavings);

    require(
        unprotectedInterleavings > 0,
        "Expected unprotected 32-thread publish race to exhibit frame interleaving");
    require(
        guardedInterleavings == 0,
        "Expected guarded 32-thread publish path to have 0 frame interleavings, got "
            + guardedInterleavings);
  }

  private static int runPublishOrderingScenario(boolean guarded) throws Exception {
    var guard = new L089_CharacterStatePublishGuard();
    Queue<FrameEvent> wireLog = new ConcurrentLinkedQueue<>();
    AtomicLong unprotectedSeq = new AtomicLong(0L);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(THREADS);

    try {
      for (int t = 0; t < THREADS; t++) {
        final int threadIdx = t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  for (int r = 0; r < PUBLISH_ROUNDS_PER_THREAD; r++) {
                    int flowType = (threadIdx + r) % 3;
                    if (guarded) {
                      guard.publishSerialized(
                          TARGET_CHARACTER_ID,
                          version -> emitFlowFrames(wireLog, version, flowType));
                    } else {
                      long publishId = unprotectedSeq.incrementAndGet();
                      emitFlowFrames(wireLog, publishId, flowType);
                    }
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    List<FrameEvent> events = new ArrayList<>(wireLog);
    int totalPublishes = THREADS * PUBLISH_ROUNDS_PER_THREAD;
    if (guarded) {
      return verifyStrictGroupedFrames(events, totalPublishes);
    }
    return countFrameInterleavings(events);
  }

  private static void emitFlowFrames(Queue<FrameEvent> wireLog, long publishId, int flowType) {
    String flowName;
    int[] opcodes;
    if (flowType == 0) {
      flowName = "CLASS_PROMOTION";
      opcodes = PROMOTION_OPCODES;
    } else if (flowType == 1) {
      flowName = "SKILL_LEARN";
      opcodes = SKILL_LEARN_OPCODES;
    } else {
      flowName = "SKILL_RESET";
      opcodes = SKILL_RESET_OPCODES;
    }
    for (int i = 0; i < opcodes.length; i++) {
      wireLog.add(new FrameEvent(publishId, flowName, i, opcodes.length, opcodes[i]));
      Thread.yield();
    }
  }

  private static int countFrameInterleavings(List<FrameEvent> events) {
    int interleavings = 0;
    long activePublish = -1L;
    int expectedStep = 0;
    int expectedTotal = 0;
    for (FrameEvent event : events) {
      if (activePublish == -1L) {
        if (event.stepIndex() != 0) {
          interleavings++;
        }
        activePublish = event.publishId();
        expectedStep = event.stepIndex() + 1;
        expectedTotal = event.stepTotal();
      } else if (event.publishId() != activePublish || event.stepIndex() != expectedStep) {
        interleavings++;
        activePublish = event.publishId();
        expectedStep = event.stepIndex() + 1;
        expectedTotal = event.stepTotal();
      } else {
        expectedStep++;
      }
      if (expectedStep >= expectedTotal) {
        activePublish = -1L;
        expectedStep = 0;
      }
    }
    return interleavings;
  }

  private static int verifyStrictGroupedFrames(List<FrameEvent> events, int expectedPublishes) {
    int cursor = 0;
    long lastVersion = 0L;
    int completedGroups = 0;
    while (cursor < events.size()) {
      FrameEvent first = events.get(cursor);
      require(first.stepIndex() == 0, "Group must start at step 0, got " + first);
      require(
          first.publishId() == lastVersion + 1,
          "Publish version must be strictly monotonic: expected "
              + (lastVersion + 1)
              + " got "
              + first.publishId());
      for (int step = 0; step < first.stepTotal(); step++) {
        FrameEvent current = events.get(cursor + step);
        require(
            current.publishId() == first.publishId() && current.stepIndex() == step,
            "Interleaved frame detected inside guarded group: " + current);
      }
      lastVersion = first.publishId();
      cursor += first.stepTotal();
      completedGroups++;
    }
    require(
        completedGroups == expectedPublishes,
        "Expected " + expectedPublishes + " complete publish groups, got " + completedGroups);
    return 0;
  }

  private static void verifyEquipmentSnapshotTearingAndRollbackRace() throws Exception {
    int unprotectedAnomalies = runUnprotectedEquipmentRace();
    int guardedAnomalies = runGuardedEquipmentRace();

    System.out.printf(
        "[Scenario 2 - Equipment Snapshot Tearing & Rollback] threads=%d unprotectedAnomalies=%d"
            + " guardedAnomalies=%d%n",
        THREADS, unprotectedAnomalies, guardedAnomalies);

    require(
        unprotectedAnomalies > 0,
        "Expected unprotected 32-thread equipment snapshot race to show rollback or mismatch");
    require(
        guardedAnomalies == 0,
        "Expected guarded 32-thread equipment snapshot publish to have 0 anomalies, got "
            + guardedAnomalies);
  }

  private static int runUnprotectedEquipmentRace() throws Exception {
    Session session = new Session("l089-unprotected", null, Stage.GAME);
    AtomicInteger anomalies = new AtomicInteger(0);
    AtomicBoolean done = new AtomicBoolean(false);
    AtomicLong highestObserved = new AtomicLong(0L);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS + 1);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(THREADS + 1);

    try {
      futures.add(
          pool.submit(
              () -> {
                while (!done.get()) {
                  EquipmentSnapshot snap = session.equipmentSnapshot();
                  String rev = session.equipmentPublishedRevision();
                  if (snap != null && rev != null && !Objects.equals(snap.revision(), rev)) {
                    anomalies.incrementAndGet();
                  }
                  if (rev != null) {
                    long parsed = parseRevisionNumber(rev);
                    long prev = highestObserved.get();
                    if (parsed < prev) {
                      anomalies.incrementAndGet();
                    } else if (parsed > prev) {
                      highestObserved.compareAndSet(prev, parsed);
                    }
                  }
                }
              }));

      for (int t = 0; t < THREADS; t++) {
        final int threadIdx = t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  for (int r = 0; r < SNAPSHOT_ROUNDS_PER_THREAD; r++) {
                    long version = (long) r * THREADS + (THREADS - threadIdx);
                    EquipmentSnapshot snapshot = buildSnapshot(TARGET_CHARACTER_ID, version);
                    session.equipmentSnapshot(snapshot);
                    Thread.yield();
                    session.equipmentPublishedRevision(snapshot.revision());
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (int i = 1; i < futures.size(); i++) {
        futures.get(i).get();
      }
      done.set(true);
      futures.get(0).get();
    } finally {
      pool.shutdownNow();
    }
    return anomalies.get();
  }

  private static int runGuardedEquipmentRace() throws Exception {
    var guard = new L089_CharacterStatePublishGuard();
    Session session = new Session("l089-guarded", null, Stage.GAME);
    AtomicInteger anomalies = new AtomicInteger(0);
    AtomicInteger acceptedCount = new AtomicInteger(0);
    AtomicInteger rejectedStaleCount = new AtomicInteger(0);
    AtomicBoolean done = new AtomicBoolean(false);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS + 1);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(THREADS + 1);
    long maxVersion = (long) SNAPSHOT_ROUNDS_PER_THREAD * THREADS;

    try {
      futures.add(
          pool.submit(
              () -> {
                long lastSeenVersion = 0L;
                while (!done.get()) {
                  var state = guard.readEquipmentState(session, TARGET_CHARACTER_ID);
                  if (state.snapshot() == null && state.publishedRevision() == null) {
                    continue;
                  }
                  if (state.snapshot() == null
                      || !Objects.equals(state.snapshot().revision(), state.publishedRevision())) {
                    anomalies.incrementAndGet();
                  }
                  if (state.publishedVersion() < lastSeenVersion) {
                    anomalies.incrementAndGet();
                  }
                  lastSeenVersion = state.publishedVersion();
                }
              }));

      for (int t = 0; t < THREADS; t++) {
        final int threadIdx = t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  for (int r = 0; r < SNAPSHOT_ROUNDS_PER_THREAD; r++) {
                    long version = (long) r * THREADS + (THREADS - threadIdx);
                    EquipmentSnapshot snapshot = buildSnapshot(TARGET_CHARACTER_ID, version);
                    boolean published =
                        guard.publishEquipmentSnapshot(
                            session,
                            TARGET_CHARACTER_ID,
                            version,
                            snapshot,
                            Thread::yield);
                    if (published) {
                      acceptedCount.incrementAndGet();
                    } else {
                      rejectedStaleCount.incrementAndGet();
                    }
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (int i = 1; i < futures.size(); i++) {
        futures.get(i).get();
      }
      done.set(true);
      futures.get(0).get();
    } finally {
      pool.shutdownNow();
    }

    var finalState = guard.readEquipmentState(session, TARGET_CHARACTER_ID);
    require(finalState.snapshot() != null, "Final guarded equipment snapshot must not be null");
    require(
        Objects.equals(finalState.snapshot().revision(), finalState.publishedRevision()),
        "Final snapshot revision must match equipmentPublishedRevision");
    require(
        finalState.publishedVersion() == maxVersion,
        "Final guarded version must equal max version "
            + maxVersion
            + ", got "
            + finalState.publishedVersion());
    require(
        acceptedCount.get() + rejectedStaleCount.get() == THREADS * SNAPSHOT_ROUNDS_PER_THREAD,
        "Accepted + rejected stale counts must equal total attempts");
    return anomalies.get();
  }

  private static void verifySkillInstanceBatchWriteTxnRace() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-skill-batch-race-");
    Path baselineDbPath = tempDir.resolve("baseline.db");
    Path guardedDbPath = tempDir.resolve("guarded.db");
    Path singleTxnDbPath = tempDir.resolve("single_txn_proof.db");

    try (Database baselineDb = new Database(baselineDbPath.toString());
        Database guardedDb = new Database(guardedDbPath.toString());
        Database singleTxnDb = new Database(singleTxnDbPath.toString())) {
      initSkillSchemaAndCatalog(baselineDb);
      initSkillSchemaAndCatalog(guardedDb);
      initSkillSchemaAndCatalog(singleTxnDb);

      Map<String, Integer> skillLevels = buildSkillLevelMap();
      verifySingleTxnCommitProof(singleTxnDb, skillLevels);

      BatchRaceMetrics baseline = runUnprotectedSkillLoopRace(baselineDb, skillLevels);
      BatchRaceMetrics guarded = runGuardedSkillBatchRace(guardedDb, skillLevels);

      System.out.printf(
          "[Scenario 3 - SkillInstanceDao Batch WriteTxn] threads=%d skillsPerBatch=%d"
              + " baselineWriteTxns=%d baselineBusyErrors=%d baselineMs=%d"
              + " guardedWriteTxns=%d guardedBusyErrors=%d guardedMs=%d%n",
          THREADS,
          BATCH_SKILL_COUNT,
          baseline.writeTxnCount(),
          baseline.busyErrors(),
          baseline.elapsedMs(),
          guarded.writeTxnCount(),
          guarded.busyErrors(),
          guarded.elapsedMs());

      require(
          baseline.writeTxnCount() == THREADS * BATCH_SKILL_COUNT,
          "Baseline must open N WriteTxns per thread");
      require(
          guarded.writeTxnCount() == THREADS,
          "Guarded batch must open exactly 1 WriteTxn per thread, got " + guarded.writeTxnCount());
      require(
          guarded.busyErrors() == 0,
          "Guarded batch must have 0 uncaught SQLITE_BUSY errors, got " + guarded.busyErrors());
      require(
          guarded.persistedSkillRows() == THREADS * BATCH_SKILL_COUNT,
          "Guarded DB must persist all character_protocol_skill rows");
      require(
          guarded.persistedEventRows() == THREADS * (BATCH_SKILL_COUNT / 2),
          "Guarded DB must persist all character_skill_event rows");
      verifyBatchMatchesSingleDaoOutput(baselineDb, guardedDb, skillLevels);
    } finally {
      deleteTempTree(tempDir);
    }
  }

  private record BatchRaceMetrics(
      long writeTxnCount,
      int busyErrors,
      long elapsedMs,
      int persistedSkillRows,
      int persistedEventRows) {}

  private static void verifySingleTxnCommitProof(Database db, Map<String, Integer> skillLevels)
      throws Exception {
    var guard = new L089_CharacterStatePublishGuard();
    try (Connection observer = db.open()) {
      long versionBefore = queryDataVersion(observer);
      Map<String, Map<String, Object>> batchResult =
          guard.resolveSkillInstancesBatch(db, TARGET_CHARACTER_ID, skillLevels);
      long versionAfter = queryDataVersion(observer);
      require(
          guard.batchWriteTxnCount() == 1L,
          "Single batch call must open exactly 1 WriteTxn, got " + guard.batchWriteTxnCount());
      require(
          versionAfter == versionBefore + 1L,
          "SQLite PRAGMA data_version must advance by 1 for single WriteTxn commit: before="
              + versionBefore
              + " after="
              + versionAfter);
      require(
          batchResult.size() == BATCH_SKILL_COUNT,
          "Batch result size mismatch: " + batchResult.size());
    }
  }

  private static BatchRaceMetrics runUnprotectedSkillLoopRace(
      Database db, Map<String, Integer> skillLevels) throws Exception {
    AtomicLong writeTxns = new AtomicLong(0L);
    AtomicInteger busyErrors = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(THREADS);

    long beginNs = System.nanoTime();
    try {
      for (int t = 0; t < THREADS; t++) {
        final long charId = 1000L + t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  SkillInstanceDao dao = new SkillInstanceDao(db);
                  for (Map.Entry<String, Integer> entry : skillLevels.entrySet()) {
                    writeTxns.incrementAndGet();
                    try {
                      dao.value(charId, entry.getKey(), entry.getValue());
                    } catch (RuntimeException ex) {
                      busyErrors.incrementAndGet();
                    }
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    long elapsedMs = (System.nanoTime() - beginNs) / 1_000_000L;
    return new BatchRaceMetrics(
        writeTxns.get(),
        busyErrors.get(),
        elapsedMs,
        countRows(db, "character_protocol_skill"),
        countRows(db, "character_skill_event"));
  }

  private static BatchRaceMetrics runGuardedSkillBatchRace(
      Database db, Map<String, Integer> skillLevels) throws Exception {
    var guard = new L089_CharacterStatePublishGuard();
    AtomicInteger busyErrors = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(THREADS);

    long beginNs = System.nanoTime();
    try {
      for (int t = 0; t < THREADS; t++) {
        final long charId = 1000L + t;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  try {
                    Map<String, Map<String, Object>> resolved =
                        guard.resolveSkillInstancesBatch(db, charId, skillLevels);
                    require(
                        resolved.size() == skillLevels.size(),
                        "Resolved batch size mismatch for char=" + charId);
                  } catch (RuntimeException ex) {
                    busyErrors.incrementAndGet();
                    throw ex;
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    long elapsedMs = (System.nanoTime() - beginNs) / 1_000_000L;
    return new BatchRaceMetrics(
        guard.batchWriteTxnCount(),
        busyErrors.get(),
        elapsedMs,
        countRows(db, "character_protocol_skill"),
        countRows(db, "character_skill_event"));
  }

  private static void verifyBatchMatchesSingleDaoOutput(
      Database baselineDb, Database guardedDb, Map<String, Integer> skillLevels) {
    long sampleCharId = 1000L;
    SkillInstanceDao singleDao = new SkillInstanceDao(baselineDb);
    var guard = new L089_CharacterStatePublishGuard();
    Map<String, Map<String, Object>> batchOutput =
        guard.resolveSkillInstancesBatch(guardedDb, sampleCharId, skillLevels);

    for (Map.Entry<String, Integer> entry : skillLevels.entrySet()) {
      String skillId = entry.getKey();
      Map<String, Object> expected = singleDao.value(sampleCharId, skillId, entry.getValue());
      Map<String, Object> actual = batchOutput.get(skillId);
      require(actual != null, "Missing skill in batch output: " + skillId);
      require(
          expected.keySet().equals(actual.keySet()),
          "Field key mismatch for " + skillId + ": " + expected.keySet() + " vs " + actual.keySet());
      for (String key : List.of("Id", "Level", "BonusPoint", "BonusCooldown",
          "CatalapisConsumeCount", "UseOverClockPoint")) {
        require(
            Objects.equals(expected.get(key), actual.get(key)),
            "Field " + key + " mismatch for " + skillId);
      }
      require(
          ((Number) actual.get("OidSkill")).longValue() > 0L,
          "OidSkill must be positive for " + skillId);
      List<?> expectedEvents = (List<?>) expected.get("EventOptions");
      List<?> actualEvents = (List<?>) actual.get("EventOptions");
      require(
          expectedEvents.size() == actualEvents.size(),
          "EventOptions size mismatch for " + skillId);
    }
  }

  private static void initSkillSchemaAndCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT,"
              + " UseEventOptionInPvp TEXT)");
      sql.execute(
          "CREATE TABLE EventOptionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT, Id TEXT)");
      sql.execute(
          "CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, skill_id TEXT NOT NULL,"
              + " bonus_point INTEGER NOT NULL DEFAULT 0,"
              + " bonus_cooldown REAL NOT NULL DEFAULT 0,"
              + " catalapis_consume_count INTEGER NOT NULL DEFAULT 0,"
              + " overclock_point INTEGER NOT NULL DEFAULT 0,"
              + " UNIQUE(character_id, skill_id))");
      sql.execute(
          "CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, event_id TEXT NOT NULL,"
              + " UNIQUE(character_id, skill_id, event_id))");

      for (int i = 1; i <= BATCH_SKILL_COUNT; i++) {
        String skillId = "L089_Skill_" + i;
        String catalapis = (i % 3 == 0) ? "true" : "false";
        sql.execute(
            "INSERT INTO Skill(row_id, Id, IsCatalapisSkill, UseEventOptionInPvp) VALUES("
                + i
                + ", '"
                + skillId
                + "', '"
                + catalapis
                + "', 'true')");
        if (i % 2 == 0) {
          String eventId = "L089_Event_" + i;
          sql.execute(
              "INSERT INTO EventOptionInfo(row_id, _parent_table, _parent_row_id,"
                  + " SkillLevelRange, EventOptionIds, Id) VALUES("
                  + i
                  + ", 'Skill', '"
                  + i
                  + "', '(1,20)', '"
                  + eventId
                  + "', '"
                  + eventId
                  + "')");
        }
      }
    }
  }

  private static Map<String, Integer> buildSkillLevelMap() {
    var map = new LinkedHashMap<String, Integer>(BATCH_SKILL_COUNT);
    for (int i = 1; i <= BATCH_SKILL_COUNT; i++) {
      map.put("L089_Skill_" + i, (i % 5) + 1);
    }
    return map;
  }

  private static EquipmentSnapshot buildSnapshot(long characterId, long version) {
    return new EquipmentSnapshot(
        characterId,
        List.of(),
        String.format("rev-%06d", version),
        Map.of("MAIN_WEAPON", 0));
  }

  private static long parseRevisionNumber(String revision) {
    return Long.parseLong(revision.substring("rev-".length()));
  }

  private static long queryDataVersion(Connection connection) throws Exception {
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA data_version")) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static int countRows(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT count(*) FROM " + tableName)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteTempTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory in finally block.
        }
      });
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Test worker interrupted", interrupted);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
